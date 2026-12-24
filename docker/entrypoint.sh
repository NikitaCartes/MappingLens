#!/bin/sh
# Serves the MappingLens API and keeps the GitCraft artifact store, the decompiled repositories
# and the search index in step with upstream.
#
# One cycle:
#   1. Update the two intermediary repositories.
#   2. New Minecraft version -> build mojmap, without waiting for yarn.
#   3. Yarn missing or older than the published build -> build yarn. Then give the names of the constants
#      to the mojmap sources that were built before yarn was published.
#   4. Index what the artifact store gained or changed since the last successful index. An update of
#      the image counts as a change, because a new indexer can read more from the same files.
#   5. Restart serve if the main index changed.
#   6. Pack the store and delete its old files, when KEEP_FILES_DAYS is set. Then sleep.
#
# Steps 2 and 3 only build. Step 4 is the only step that indexes, and it compares the store against
# a snapshot on disk rather than reading the exit code of a build, so a container restart between a
# build and its index run loses nothing.
set -u

JAR=/opt/mappinglens/mappinglens.jar
CONF=/data/config/application.conf
STATE=/data/state
CHECKOUTS="/opt/mappings/intermediary /opt/mappings/relativity-intermediary"
YARN_REPOS="https://github.com/FabricMC/yarn https://github.com/RelativityMC/yarn"
MC_MANIFEST=https://piston-meta.mojang.com/mc/game/version_manifest_v2.json
YARN_META=https://meta.fabricmc.net/v2/versions/yarn
MODERN_YARN_META=https://repo.codemc.io/repository/relativitymc/org/relativitymc/modern-yarn/maven-metadata.xml
# Builds GitCraft fetches on purpose although newer ones are published: every build after the pinned
# one is broken, so GitCraft takes the pinned one (yarnBrokenBuildOverride in GitCraftQuirks.java).
# "<version> <build>" pairs. Keep in step with that map: a version whose store copy already holds the
# pinned build is current here too.
YARN_BROKEN_BUILD_PINS="19w04b 8 19w08a 5 19w12b 6"

# The index of the names, beside the path that the program is given.
INDEX="${MAPPINGLENS_DB_PATH%.db}-index.db"

serve_pid=
child=

log() { echo "[mappinglens] $*"; }

# MAPPINGS names the mappings to build and to index: "mojmap", "yarn" or both, separated by a space
# or a comma. ONLY_RELEASES builds and indexes Mojang's stable releases alone. The indexer reads the
# same two variables through its HOCON config, so the two halves of a cycle cannot disagree.
MAPPINGS=$(printf '%s' "${MAPPINGS:-mojmap yarn}" | tr ',' ' ')
ONLY_RELEASES=${ONLY_RELEASES:-false}
has_mapping() { case " $MAPPINGS " in *" $1 "*) return 0 ;; *) return 1 ;; esac; }

# The preset that builds a version the store does not hold yet. Mojmap is the one to run when it is
# enabled: it needs neither intermediary nor yarn, so a new version reaches the store the day it is
# published. With mojmap off, yarn takes that job and the store waits for the yarn build instead.
if has_mapping mojmap; then
	PRIMARY_PRESET=mojmap
elif has_mapping yarn; then
	PRIMARY_PRESET=yarn
else
	log "MAPPINGS must name mojmap, yarn or both, but is '$MAPPINGS'"
	exit 1
fi

# REFS is the scope of the prebuilt references: "all", "releases" or "none". The container builds
# every version, where the index command on its own builds the releases. A version that the index
# does not cover is answered by a scan of its named jar, which costs 0.4s to 0.8s.
REFS=${REFS:-all}
case "$REFS" in
	all | releases | none) ;;
	*) log "REFS must be all, releases or none, but is '$REFS'"; exit 1 ;;
esac

# DECL is the same choice for the prebuilt declarations, which exists and hierarchy read. A version
# that the index does not cover is answered by a scan of its named jar, which costs 227 to 318ms.
DECL=${DECL:-all}
case "$DECL" in
	all | releases | none) ;;
	*) log "DECL must be all, releases or none, but is '$DECL'"; exit 1 ;;
esac

# SERVE is "false" on a computer that only builds the data for other servers. See `mappinglens export`.
SERVE=${SERVE:-true}

# KEEP_FILES_DAYS is the number of days that the files of GitCraft stay in the artifact store. After
# that the packs beside the index hold what the program reads, and the files go away. An empty value
# keeps every file and makes no packs.
KEEP_FILES_DAYS=${KEEP_FILES_DAYS:-}
case "$KEEP_FILES_DAYS" in
	*[!0-9]*) log "KEEP_FILES_DAYS must be a number of days or empty, but is '$KEEP_FILES_DAYS'"; exit 1 ;;
esac
# The names and the sizes of the packed files, in the format of store_state.
PACKED=$STATE/packed.files

# MCMETA_BRANCHES names the mcmeta branches the resource explorer indexes, separated by a space or
# a comma. All four are the default, and an empty value turns the feature off. The default is
# expanded with "-" and not with ":-", so that an empty value keeps its meaning and is not read as
# a request for the default. MCMETA_FTS is the scope of the full-text tables: "all" indexes the file
# contents and the translations, "content" the contents alone, "none" neither.
MCMETA_BRANCHES=$(printf '%s' "${MCMETA_BRANCHES-assets diff registries atlas}" | tr ',' ' ')
MCMETA_FTS=${MCMETA_FTS:-all}
MCMETA_URL=${MCMETA_URL:-https://github.com/misode/mcmeta}
MAPPINGLENS_MCMETA_REPO=${MAPPINGLENS_MCMETA_REPO:-/data/mcmeta}
case "$MCMETA_FTS" in
	all | content | none) ;;
	*) log "MCMETA_FTS must be all, content or none, but is '$MCMETA_FTS'"; exit 1 ;;
esac

if [ "$ONLY_RELEASES" = "true" ]; then
	GITCRAFT_VERSION_FILTER=--only-stable
	# A new snapshot must not write the marker of a build that produces nothing.
	LATEST_FILTER=.latest.release
else
	GITCRAFT_VERSION_FILTER=
	LATEST_FILTER=.latest
fi

# Every child runs in the background so that a GitCraft run lasting hours does not delay SIGTERM.
run() { "$@" & child=$!; wait "$child"; }

shutdown() {
	log "stop requested"
	[ -n "$child" ] && kill "$child" 2>/dev/null
	[ -n "$serve_pid" ] && kill "$serve_pid" 2>/dev/null
	exit 0
}
trap shutdown INT TERM

serve_start() {
	[ "$SERVE" = "true" ] || return
	if [ ! -f "$INDEX" ]; then
		log "no index at $INDEX, serve starts after the first index build"
		return
	fi
	serve_loop &
	serve_pid=$!
	# The health check of the image answers for serve once this file exists.
	touch /tmp/serve.started
	log "serve runs under pid $serve_pid on port $PORT"
}

# Runs serve and starts it again when it exits. A cycle can last hours, so a server that died would
# otherwise stay down until the end of it. A TERM to this loop stops serve as well.
serve_loop() {
	java_pid=
	trap '[ -n "$java_pid" ] && kill "$java_pid" 2>/dev/null && wait "$java_pid" 2>/dev/null; exit 0' INT TERM
	while true; do
		# A server that ran out of memory keeps its port open and answers with errors, so it exits.
		java -XX:+ExitOnOutOfMemoryError "-Xmx$SERVE_MEMORY" $SERVE_JAVA_OPTS -jar "$JAR" serve -config="$CONF" &
		java_pid=$!
		wait "$java_pid"
		log "serve exited with code $?, starting it again in 5s"
		java_pid=
		sleep 5
	done
}

# The server memoizes resolved tokens and jar paths, so a rebuilt index becomes visible in full only
# after a restart.
serve_restart() {
	if [ -n "$serve_pid" ]; then
		kill "$serve_pid" 2>/dev/null
		wait "$serve_pid" 2>/dev/null
		serve_pid=
	fi
	serve_start
}

# The repositories have no working tree: GitCraft and the indexer read the files out of the last commit.
update_checkout() {
	git -C "$1" fetch --quiet --depth 1 origin "+HEAD:$(git -C "$1" symbolic-ref HEAD)" 2>/dev/null || log "fetch failed for $1"
}

# One hash over the branches of the four mapping repositories. Any commit in them can unblock a version
# whose yarn build failed, and a commit on a version branch never moves HEAD, so the branches are read
# with ls-remote.
checkout_fingerprint() {
	{
		for checkout in $CHECKOUTS; do git -C "$checkout" ls-remote --heads origin; done
		for repo in $YARN_REPOS; do git ls-remote --heads "$repo"; done
	} 2>/dev/null | sha1sum | cut -d' ' -f1
}

run_gitcraft() {
	preset=$1
	shift
	log "gitcraft $preset $*"
	# GitCraft puts -Xmx12G on the command line of the run task, through applicationDefaultJvmArgs.
	# The JVM reads JAVA_TOOL_OPTIONS before the command line, so the command line wins and the
	# options given here are lost. The JVM reads _JAVA_OPTIONS after the command line, so the
	# options given here win.
	run env _JAVA_OPTIONS="$GITCRAFT_JAVA_OPTS" ./gradlew --no-daemon run --args="--preset=/opt/presets/$preset.args $GITCRAFT_VERSION_FILTER $*"
}

# The indexer records the files it read for each version. A plain run reads the versions that are not
# in the database, the versions whose files changed, and the versions that an indexer with another row
# format wrote. An empty database means every version in the store.
reindex() { run java $INDEX_JAVA_OPTS -jar "$JAR" index -config="$CONF" -refs="$REFS" -decl="$DECL"; }

# Changes with every build of the image, so an update of the image runs each indexer once.
JAR_SUM=$(sha1sum "$JAR" | cut -d' ' -f1)

# Everything a plain run depends on: the program, and the name and the size of the mappings and the
# jars. The listing takes a few seconds, against the start of a JVM in every cycle. A file that lies in
# a pack counts like a file on the disk, so the deletion of a packed file is not a change.
store_state() {
	echo "$JAR_SUM"
	{
		cat "$PACKED" 2>/dev/null
		find -H "$MAPPINGLENS_ARTIFACT_STORE/mappings" "$MAPPINGLENS_ARTIFACT_STORE/mc-versions" \
			"$MAPPINGLENS_ARTIFACT_STORE/decompiled" "$MAPPINGLENS_ARTIFACT_STORE/remapped-mc" \
			-type f \( -name '*.tiny' -o -name '*.jar' \) -printf '%p %s\n' 2>/dev/null
		for checkout in $CHECKOUTS; do
			git -C "$checkout" ls-tree -l HEAD mappings/ |
				awk -F'\t' -v root="$checkout" '{ n = split($1, field, " "); print root "/" $2 " " field[n] }'
		done
	} | sort -u
}

# The only step that indexes. A build writes files into the store, and this compares the store
# against the snapshot of the last successful index, so what reaches the index never depends on the
# exit code of a build or on the container staying up between the two. The index command exits with
# an error when a version failed. The snapshot then stays as it was, so the next cycle tries again.
sync_index() {
	store_state > /tmp/store.now
	if ! grep -q "^$MAPPINGLENS_ARTIFACT_STORE/mappings/" /tmp/store.now; then
		log "artifact store holds no mappings, nothing to index"
		return 1
	fi
	# Nothing landed since the last successful index, and the database is where it was left.
	[ -f "$INDEX" ] && cmp -s "$STATE/store.files" /tmp/store.now && return 1

	log "the store or the image changed, indexing"
	if reindex; then
		cp /tmp/store.now "$STATE/store.files"
	else
		log "index run incomplete, retrying next cycle"
	fi
	# The versions that did not fail are in the index, so serve restarts either way.
	return 0
}

# Copies the files of GitCraft into the packs and deletes the old ones. Runs after a change of the store,
# and else one time a day, because the files grow old without a change.
pack_store() {
	[ -n "$KEEP_FILES_DAYS" ] || return
	today=$(date +%F)
	[ "$1" = changed ] || [ "$(cat "$STATE/packed.day" 2>/dev/null)" != "$today" ] || return

	store_state > /tmp/store.now
	synced=false
	cmp -s "$STATE/store.files" /tmp/store.now && synced=true
	log "packing the store, files older than $KEEP_FILES_DAYS days go away"
	if run java $INDEX_JAVA_OPTS -jar "$JAR" pack -config="$CONF" -delete-after="$KEEP_FILES_DAYS" -list="$PACKED"; then
		printf '%s\n' "$today" > "$STATE/packed.day"
	else
		log "pack run incomplete, retrying next cycle"
	fi
	# What differs now are files that no index reads.
	[ "$synced" = true ] && store_state > "$STATE/store.files"
}

# The resource explorer, which reads a clone of misode/mcmeta. MCMETA_BRANCHES names the branches
# to clone, and an empty value turns the feature off: no clone is made and no index is built.
# The clone carries no working tree, because every read goes through git plumbing.
# The index is rebuilt whole whenever a branch tip moves or the image is updated, which takes under
# a minute.
sync_resources() {
	[ -n "$MCMETA_BRANCHES" ] || return 1

	if [ ! -d "$MAPPINGLENS_MCMETA_REPO/.git" ]; then
		first=${MCMETA_BRANCHES%% *}
		rest=${MCMETA_BRANCHES#"$first"}
		log "cloning mcmeta branches: $MCMETA_BRANCHES"
		run git clone --no-checkout --no-tags --single-branch --branch "$first" \
			"$MCMETA_URL" "$MAPPINGLENS_MCMETA_REPO" || return 1
		# The clone sets a fetch refspec for the one branch it took; the rest are added to it.
		[ -n "$rest" ] && git -C "$MAPPINGLENS_MCMETA_REPO" remote set-branches --add origin $rest
	fi
	run git -C "$MAPPINGLENS_MCMETA_REPO" fetch --no-tags --quiet origin || log "mcmeta fetch failed"

	tips=$({
		echo "$JAR_SUM"
		git -C "$MAPPINGLENS_MCMETA_REPO" for-each-ref \
			--format='%(objectname) %(refname)' refs/remotes/origin refs/heads
	} | sha1sum | cut -d' ' -f1)
	[ "$tips" = "$(cat "$STATE/mcmeta.tips" 2>/dev/null)" ] && return 1

	# Every fetch adds a pack, and the packs of two branches hold many files twice. One pack takes 2.2 GB
	# where the first clone and 17 fetches took 3.6 GB. The repack takes half a minute.
	run git -C "$MAPPINGLENS_MCMETA_REPO" repack -a -d -q || log "mcmeta repack failed"

	log "mcmeta or the image changed, rebuilding the resource index"
	run java $INDEX_JAVA_OPTS -jar "$JAR" index-resources -config="$CONF" -fts="$MCMETA_FTS" || return 1
	printf '%s\n' "$tips" > "$STATE/mcmeta.tips"
}

# Latest release/snapshot ids, the same manifest GitCraft reads. See LATEST_FILTER.
mc_latest() { curl -fsSL "$MC_MANIFEST" | jq -c "$LATEST_FILTER"; }

# Published yarn as "<version><tab><latest build>", from both publishers: Fabric up to 1.21.11,
# RelativityMC's modern yarn after it. Modern yarn has no meta service, and its build number is the
# Jenkins build counter, so the builds are read from the maven metadata, as GitCraft reads them.
yarn_upstream() {
	{
		curl -fsSL "$YARN_META" | jq -r 'group_by(.gameVersion)[] | "\(.[0].gameVersion)\t\(map(.build) | max)"'
		curl -fsSL "$MODERN_YARN_META" \
			| grep -o '<version>[^<]*</version>' \
			| sed 's/<[^>]*>//g' \
			| awk -F'[+]build[.]' 'NF == 2 && $2 ~ /^[0-9]+$/ { print $1 "\t" $2 }'
	} | awk -F'\t' '{ if ($2 + 0 > b[$1]) b[$1] = $2 + 0 } END { for (v in b) print v "\t" b[v] }' | sort
}

# The yarn build each version was built from, taken from the artifact store file names. This is the
# same choice the indexer makes, which takes the highest build of a version.
yarn_local() {
	{
		ls "$MAPPINGLENS_ARTIFACT_STORE/mappings" 2>/dev/null
		sed -n 's/^.*\/mappings\/\(.*\) [0-9]*$/\1/p' "$PACKED" 2>/dev/null
	} | sed -n 's/^\(.*\)-yarn-build\.\([0-9]*\)\.tiny$/\1\t\2/p' \
		| awk -F'\t' '{ if ($2 + 0 > b[$1]) b[$1] = $2 + 0 } END { for (v in b) print v "\t" b[v] }' | sort
}

check_minecraft() {
	latest=$(mc_latest)
	if [ -z "$latest" ]; then
		log "version manifest unavailable"
		return
	fi
	[ "$latest" = "$(cat "$STATE/mc.latest" 2>/dev/null)" ] && return

	log "new Minecraft version: $latest"
	# The run is not restricted to the new version: GitCraft builds every version the store lacks,
	# which is also what fills an empty store. The preset is the one PRIMARY_PRESET names: mojmap
	# needs neither intermediary nor yarn, so a new version reaches the store in this cycle, and
	# sync_index indexes it in this cycle too.
	# GitCraft stops at the first version it cannot build, and the marker stays unwritten then, which
	# is what makes the next cycle build again. What did land is indexed either way.
	if run_gitcraft "$PRIMARY_PRESET"; then
		printf '%s\n' "$latest" > "$STATE/mc.latest"
	else
		log "$PRIMARY_PRESET build incomplete, retrying next cycle"
	fi
}

# rebuild <mapping> <versions>: builds versions that the repository of the mapping already holds. GitCraft
# would build and commit every later version again, from files that the store does not keep. So GitCraft
# builds the files of these versions alone, and recommit.sh writes them into the repository. The list stays
# on the disk until the commits are written, so a stop of the container between the two loses nothing.
rebuild() {
	printf '%s\n' "$2" | grep -v ' ' > "$STATE/$1.stale"
	stale_list=$(paste -sd, "$STATE/$1.stale")
	run_gitcraft "$1" --no-repo --only-version="$stale_list" --refresh-only-version="$stale_list"
	recommit "$1"
}

recommit() {
	[ -f "$STATE/$1.stale" ] || return
	case "$1" in yarn) repo=$MAPPINGLENS_YARN_REPO ;; *) repo=$MAPPINGLENS_MOJMAP_REPO ;; esac
	rm -rf /tmp/recommit
	mkdir /tmp/recommit
	while read -r version; do
		# A version that GitCraft failed to build has no jar that is newer than the list.
		source_jar=$(find "$MAPPINGLENS_ARTIFACT_STORE/decompiled/$version" -name "merged-map_$1*.jar" -newer "$STATE/$1.stale" 2>/dev/null)
		[ -n "$source_jar" ] || { log "no new $1 sources for $version"; continue; }
		mkdir -p "/tmp/recommit/$version/minecraft/src"
		(cd "/tmp/recommit/$version/minecraft/src" && jar xf "$source_jar") || {
			log "cannot read $source_jar"
			rm -rf "/tmp/recommit/$version" "$source_jar"
			continue
		}
		# A jar without the names of the constants has another name than a jar with them. The program reads
		# the first jar of a version, so the old one goes away.
		find "$MAPPINGLENS_ARTIFACT_STORE/decompiled/$version" -name "merged-map_$1*.jar" ! -newer "$STATE/$1.stale" -delete
	done < "$STATE/$1.stale"
	if /opt/recommit.sh "$repo" /tmp/recommit; then
		rm "$STATE/$1.stale"
	else
		log "the new $1 sources are not in the repository, retrying next cycle"
	fi
	rm -rf /tmp/recommit
}

check_yarn() {
	has_mapping yarn || return
	recommit yarn
	yarn_upstream > /tmp/yarn.upstream
	if [ ! -s /tmp/yarn.upstream ]; then
		log "yarn metadata unavailable"
		return
	fi
	yarn_local > /tmp/yarn.local

	# Versions whose store copy is older than the published build. GitCraft rebuilds a version it
	# already has only when the version is named explicitly.
	# A version whose store copy holds the build GitCraft pins is current, although a higher build is
	# published, so such a version never counts as stale.
	# The two-file joins below test FILENAME, not NR == FNR: an empty first file is never read, so
	# NR == FNR would stay true over the second file and swallow every record.
	stale=$(awk -F'\t' -v pins="$YARN_BROKEN_BUILD_PINS" '
		# split needs the explicit " " here: -F'\t' above would make it split on tabs.
	BEGIN { n = split(pins, p, " "); for (i = 1; i < n; i += 2) pin[p[i]] = p[i + 1] }
		FILENAME == ARGV[1] { local[$1] = $2; next }
		($1 in local) && local[$1] + 0 < $2 + 0 &&
			(!(($1) in pin) || local[$1] + 0 != pin[$1] + 0) { print $1 }
	' /tmp/yarn.local /tmp/yarn.upstream)
	# Versions with published yarn and nothing in the store: yarn released after the Minecraft
	# version lands here. A version the store does not know is skipped, because GitCraft rejects a
	# version name that its manifest does not contain.
	missing=$(awk -F'\t' 'FILENAME == ARGV[1] { local[$1]; next } !($1 in local) { print $1 }' \
		/tmp/yarn.local /tmp/yarn.upstream \
		| while read -r version; do
			[ -d "$MAPPINGLENS_ARTIFACT_STORE/mc-versions/$version" ] && printf '%s\n' "$version"
		done)
	# GitCraft takes its options as one whitespace-split string, so a version name containing a
	# space (the old pre-releases) cannot be named on the command line.
	pending=$(printf '%s\n%s\n' "$stale" "$missing" | grep -v '^$' | grep -v ' ' | sort -u)
	[ -z "$pending" ] && return
	fingerprint=$(checkout_fingerprint)

	# The same set failed before and no mapping repository has moved since: the missing mappings are
	# not published yet, so a rerun would fail the same way.
	if [ "$pending" = "$(cat "$STATE/yarn.pending" 2>/dev/null)" ] &&
		[ "$fingerprint" = "$(cat "$STATE/checkouts" 2>/dev/null)" ]; then
		return
	fi

	log "yarn to build: $(printf '%s' "$pending" | paste -sd' ' -)"
	printf '%s' "$stale" | grep -qv ' ' && rebuild yarn "$stale"
	[ -n "$missing" ] && run_gitcraft yarn
	printf '%s\n' "$pending" > "$STATE/yarn.pending"
	printf '%s\n' "$fingerprint" > "$STATE/checkouts"
	# What the run produced is not read here. A version whose mappings are still unpublished writes
	# no file, and sync_index indexes the files that appeared, whichever versions those are.
}

# The names of the constants come from yarn, and mojmap is built before yarn is published. GitCraft writes
# un_yarn into the name of a jar with these names, and un_none into the name of a jar without them. So a
# version with un_yarn for yarn alone gets its mojmap sources again.
# ponytail: without yarn in MAPPINGS nothing shows that the names exist now, so the newest versions keep
# the numbers. A read of the yarn metadata would lift this limit.
check_constants() {
	has_mapping mojmap || return
	recommit mojmap
	unnamed=$({
		find "$MAPPINGLENS_ARTIFACT_STORE/decompiled" -name '*.jar'
		cat "$PACKED"
	} 2>/dev/null | sed -n 's/^.*\/decompiled\/\([^\/]*\)\/merged-map_\([a-z]*\)-un_\([a-z]*\)-.*$/\1\t\2 \3/p' | awk -F'\t' '
		{ versions[$1]; jars[$1, $2] }
		END { for (v in versions) if ((v, "yarn yarn") in jars && (v, "mojmap none") in jars && !((v, "mojmap yarn") in jars)) print v }
	' | grep -v ' ' | sort)
	[ -z "$unnamed" ] && return
	log "mojmap to build with the names of the constants: $(printf '%s' "$unnamed" | paste -sd' ' -)"
	rebuild mojmap "$unnamed"
}

cycle() {
	for checkout in $CHECKOUTS; do
		update_checkout "$checkout"
	done

	check_minecraft
	check_yarn
	check_constants

	store=unchanged
	sync_index && store=changed
	# The server reads a new resource index without a restart.
	sync_resources

	if [ "$store" = changed ]; then
		serve_restart
	elif [ -z "$serve_pid" ] || ! kill -0 "$serve_pid" 2>/dev/null; then
		serve_pid=
		serve_start
	fi
	pack_store "$store"
}

mkdir -p "$STATE" /data/config /data/index /data/repos "$MAPPINGLENS_ARTIFACT_STORE"
# GitCraft keeps the semver cache in the artifact store, and both GitCraft and the indexer read it
# from there. A store built before the cache moved into it carries no copy, so seed the store from
# the checkout: -n keeps the copy GitCraft wrote. Without the file the indexer gives no semver to
# every id that the cache alone carries one for (18w43b, 25w46a, 3D Shareware v1.34), and those ids
# sort as if they were the newest version. GitCraft itself would rebuild the file over the network.
cp -n /opt/gitcraft/semver-cache-mojang-launcher.json "$MAPPINGLENS_ARTIFACT_STORE/" 2>/dev/null
log "starting, mappings '$MAPPINGS', only-releases $ONLY_RELEASES, refs $REFS, mcmeta '$MCMETA_BRANCHES', update interval ${UPDATE_INTERVAL_SECONDS}s"
serve_start
while true; do
	cycle
	log "sleeping ${UPDATE_INTERVAL_SECONDS}s"
	run sleep "$UPDATE_INTERVAL_SECONDS"
done
