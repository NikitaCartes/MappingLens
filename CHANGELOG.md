# Changelog

Notable, externally-visible changes to the MappingLens API. Format follows
[Keep a Changelog](https://keepachangelog.com/).

## [16.7]

The index is the same, so no reindex is needed.

### Added
- `POST /api/v1/feedback` stores a wish or a bug report: `{feature, reason, explanation, example}`. The entries go to
  `feedback.jsonl` beside the request log. One client can send 5 an hour, and all clients together 100 a day.
- The skill tells an agent to look back after the work, and to send what was missing when the user agrees.

## [16.6]

The format of the index is the same. The sources need a new build with GitCraft from `21w11a` on, see below.

### Changed
- The sources name the constants, from `21w11a` on: `Block.UPDATE_ALL` in the place of `3`. The names come from the
  unpick definitions of Yarn, for Mojmap too. Where Yarn has no definition, the number stays. A comparison over the
  border at `21w11a`, `/history/source` and the blame show the change from numbers to names.
- The container builds the Mojmap sources of a new version two times: at once, and again with the names when Yarn
  for this version is published.

### Upgrade
- The container builds only the versions that come out after the update. For the older ones, run GitCraft with the
  presets and `--no-repo --only-version=<versions>` in another store. Then move the new jars of `decompiled/` into
  the store of the container, and write the versions into `state/mojmap.stale` and `state/yarn.stale`, one on each
  line. The files with the versions must be older than the jars. The next cycle does the rest.

## [16.5]

The index is the same, so no reindex is needed.

### Fixed
- `/history/source` finds the file of a renamed class in a version without intermediary names. Before, the class
  was "removed" in `1.16_combat-1` and "added" again in `1.16_combat-3`.

## [16.4]

The index is the same, so no reindex is needed.

### Added
- `/overrides/{version}/{className}` gives the methods that each method of a class overrides and the methods that
  override it.
- `overrides=true` on `/references` adds the calls of every method that a target overrides or that overrides it.
- `/history/source` lists the versions with another source file of a class, each with the version before it.
- `lines=true` on `/diff/files` counts the added and the removed lines of each changed file.
- The explorer, source view: arrows next to the methods that override another one or that have an override, a list
  of the methods and the fields (Ctrl+F12), and the type and the class of a name under the pointer. A number under
  the pointer shows its hexadecimal form and its color.
- The explorer, Compare: the next and the previous change over the borders of the files (F7, Shift+F7), the changed
  lines of each file, a view in one column, and buttons for the last releases and the last snapshots.
- The explorer, History: the versions that changed the source of the class. A row opens the comparison.

### Changed
- A file in Compare opens at its first change.

## [16.3]

The API and the indexes are the same, so no reindex is needed.

### Added
- `serve` writes one line for each request into a file for each day: the time, the milliseconds, the status, the
  endpoint, the URL with the parameters, and the start of the body. `MAPPINGLENS_REQUEST_LOG` names the folder,
  and an empty value writes no files. In the container the folder is `/data/requests`.
- `/opt/top-requests.sh` in the container shows the endpoints by their total time, the slowest requests and the
  most frequent ones.

### Changed
- The log of the server has the parameters of each request too, and it leaves out the health check.

## [16.2]

The API and the indexes are the same, so no reindex is needed.

### Fixed
- A build of the image takes the last commit of GitCraft. Before, the build cache of Docker kept the old one.

### Changed
- The image holds the two intermediary repositories without a checkout, and the indexer reads the files out of
  git. GitCraft needs the commit `a78ba3b` or a later one for this.

## [16.1]

Only the explorer changed. The API and the indexes are the same, and the old links to the explorer still work.

### Added
- A start page with examples of a search and with the functions of the source view, which were hidden in the
  context menu.
- "/" and Ctrl+K go to the search from every page. The arrow keys walk through the results, and Enter opens
  the first one.
- Buttons for the references, the hierarchy and the history of the open class.
- A filter over the list of the changed files in Compare.

### Changed
- The header has one switch for the mappings, Compare and the resources. Compare takes the full width.
- The controls of the sidebar take a third of the height that they took, so more results fit. The list of the
  results scrolls below them. The numbers of a version are behind the "i" button.
- A long name loses its start and not its end, so the name of the class or the member stays readable.
- Results and references show the types of a method as `(Component, float): void`, not as a descriptor. The
  descriptor is in the tooltip.
- A release is compared with the release before it, and not with the last snapshot.
- The list of 6,600 changed files needs a third of the time for its layout.

## [16.0]

No reindex is needed. The first `index` run rewrites the tables `decls` and `refs` in place, which takes about
a minute for 555 versions, and the server answers meanwhile. After that run, a program before 16.0 cannot read
the index. To go back, build the index again.

### Changed
- The index of 555 versions takes 0.8 GB, where it took 1.9 GB. Most texts in `decls` and `refs` hold only
  the differences to the text that the class had before.
- `mappinglens-jars.db` takes 1.4 GB for 555 versions, where it took 4.1 GB. A changed class holds only the
  differences too, and the official classes lie there with their intermediary names. The answers are the same.
- The index of the resources is a tenth smaller, because four indexes that no query used are gone.

### Upgrading
- Delete `mappinglens-jars.db` before the first run when 15.0 or 15.1 made it. The new program cannot read the old
  pack. Do this only when the artifact store still holds its files.

## [15.1]

The indexes are the same, so no reindex is needed.

### Fixed
- One `/references` call about many common classes over all versions filled the memory and stopped the
  server. A call that finds more than 500,000 references for each GB of memory now gets a 400.
- A 404 for an unknown path under `/api/v1` told the browser to keep the answer for an hour.
- The `ETag` of a resource file had no quotes.

### Changed
- The explorer loads 280 KB before the first page shows, where it loaded 1.5 MB. The editor loads after that.
- Compare opens with the list of the changed files. The patch of all files is up to 40 MB, so the patch loads
  after a click on "Whole patch". The lists of the changed symbols load when their tab opens.
- After a refresh, a tab of the explorer loads when it first comes to the front.
- nginx sends answers that are 14 % to 22 % smaller, and browsers keep the files of the explorer.
- The server loads the compiler, the words of the names and the resource index right after the start. The first
  requests took up to 0.4 s because of that work, and they now take about 0.05 s.
- `/diff/patch?function=` reads only the files that can declare the function. Common names take half the CPU time.
- `index-resources` takes about a third of the time.
- A new resource index needs no restart of the server.
- The image has no checkouts of yarn, because the container needs only the refs of the two repositories.

## [15.0]

The indexes are the same, so no reindex is needed. Nothing changes until `KEEP_FILES_DAYS` is set.

### Added
- The `pack` command copies what the program reads out of the artifact store into two files beside the
  index: `mappinglens-jars.db` and `mappinglens-mappings.db`. The packs hold equal files of different
  versions one time. The server and the indexer read a file from the packs when the store does not hold it.
  The answers are the same.
- `pack -delete-after=<days>` deletes the files of the store that are older than that. A file goes away
  only after `pack` read its copy back and found no difference.
- The container does both when `KEEP_FILES_DAYS` is set. The default keeps every file and makes no packs.

### Changed
- When a version gets a new yarn build, GitCraft builds that version alone. Before, GitCraft built and
  committed every later version again. The commits of the yarn repository get the same ids as before.
- The container puts the clone of mcmeta into one git pack after an update. The clone shrinks from 3.6 GB
  to 2.2 GB.

## [14.3]

An update of the image builds the resource index again, so no step is needed.

### Fixed
- `index-resources` read the known versions from the `mappinglens.db` of 13.x. A version that came after
  the update to 14.0 got no `versionId` in `/resources/versions`. Without the old file, no version got one.

## [14.2]

The indexes are the same, so no reindex is needed.

### Changed
- `/resources/tree` and `/resources/diff` answer about 5 times as fast, because the server keeps the
  list of the files in memory. The list takes about 30 MB.
- `/source`, `/bytecode`, `/bodyhash`, `/validate` and `/search/source` need half of the CPU time. The
  server keeps the entry lists of the last jars, so a request does not read the list of a jar again.
  `cache.open-jars` (`CACHE_OPEN_JARS`) limits the number of the lists.

## [14.1]

The index is the same as in 14.0, so no reindex is needed.

### Changed
- `/tokens` resolves the names with the compiler of the JDK instead of JavaParser. The largest classes
  answer about 10 times as fast: the slowest of the test took 0.07 seconds instead of 0.65. The answer has
  tokens for names in lambdas, `switch` labels and record headers, which were missing before.
- The descriptor of a token follows the compiler as well. `BlockState.setValue` takes a `Comparable`, where
  the old answer had an `Object`.
- `/diff/patch` of a package answers up to 4 times as fast, and many of them run at the same time. Before,
  the whole server compared one pair of very different files at a time. The patch of a file with more
  than 256 changed lines can pair other equal lines than before. The number of changed lines is the same.
- `/diff` answers about twice as fast, because it skips the classes that two versions have in common.
- A mixed load of 32 clients on a desktop computer got 900 answers a second instead of 600.
- `cache.class-jars` (`CACHE_CLASS_JARS`) replaces `cache.symbol-solvers` (`CACHE_SYMBOL_SOLVERS`).
- The server needs a JDK. A JRE has no compiler. The container image has a JDK.

### Fixed
- `ignoreWhitespace` of `/diff/patch` had no effect on two files with little in common.

## [14.0]

The index has a new format in one new file, `mappinglens-index.db`. The first `index` run builds the file
from all versions, and the container starts that run after the update. The run took 7 minutes for 555
versions on one server. The container answers after the end of the run.

The run does not change the files of 13.x, so a return to 13.10 needs no reindex. When the new server
answers, delete `mappinglens.db`, `mappinglens-search.db`, `mappinglens-sources.db`,
`mappinglens-refs.db` and `mappinglens-decl.db`. `mappinglens-resources.db` stays in use.

### Changed
- The index of 555 versions takes 1.9 GB instead of 50 GB. Each content is stored one time, because two
  versions share nearly all of their classes.
- Most endpoints answer 2 to 10 times as fast. On one server with 555 versions, a `/diff` with
  `limit=5000` took 0.1 seconds instead of 1.1, and the `/history` of a member 24 milliseconds instead of
  283. A mixed load of 32 clients on a desktop computer got 600 answers a second instead of 183.
- `SERVE_MEMORY` sets the heap of the server in the container. The default is `8g`, and `1g` is enough
  for all versions. The entry limits of the caches follow the heap. `SERVE_JAVA_OPTS` still works, and an
  `-Xmx` in it wins.
- The JSON answers have no line breaks and no indentation. The fields and the values are the same.
- `/hierarchy` lists the subtypes of a class in the order of their names. Before, the order was that of
  the files in the jar.
- `/health` answers from memory.

### Removed
- `dev/migrate-intermediary-flag.sql` and `dev/migrate-version-counts.sql`, which changed tables that the
  index does not have any more.

## [13.10]

The index is the same, so no reindex is needed.

### Fixed
- `/tokens` does not lose identifiers after a garbage collection. Before, a call of an overloaded
  method with an enum or an interface among its parameters could stay without a token, and the cache
  kept that answer.
- `/tokens` has no token for a member that an anonymous class declares. Before, `className` held a made-up
  name with a random part, such as `ServerPlayer$Anonymous-0c338ec9-096b-4033-9f26-10e3defe0219`.
- `totalFiles` of `/search/source` without `version` leaves out the files that only an `_unobfuscated`
  variant holds. The results never listed those files, so a page could be shorter than `limit`.

## [13.9]

The index format is the same, so no reindex is needed. The first `index` run replaces four indexes of
the class table, which took 15 seconds for 555 versions on a desktop computer. The container starts that
run after the update.

### Changed
- `index` is about 3.5 times as fast. Ten versions took 20 seconds instead of 73. The command reads the
  files of the next versions on four threads. It writes the rows, the names and the sources at the same
  time.
- `/diff` and `/diff/files` answer 2 to 7 times as fast. A diff of `25w45a_unobfuscated` against 26.2
  took 0.5 seconds instead of 2.9.
- The first `/tokens` answer of a large class is up to 10 times as fast. `Zombie` in 1.21.10 took 0.24
  seconds instead of 2.3, and `VanillaBlockLoot` 8 seconds instead of 17.
- `/exists`, `/validate` and `/bodyhash` read the versions of a range at the same time.
- The classes in the lists of `/diff` have a defined order: the intermediary name, or the order of the
  index for a pair without intermediary names. Before, the order depended on the query plan of SQLite.

### Fixed
- `/search/source` compared every matching text with every version. In a test with 555 versions, a
  common phrase took 24 seconds, and now takes 0.03 seconds.
- A slow request does not hold back other requests. Before, a few threads served all connections, and
  one source search could stop the answers of the whole server.
- The explorer scrolls to the line of a source search result. Before, the sticky lines at the top of the
  editor could cover that line.

## [13.8]

Every version has to be read again. An `index` run finds those versions by itself, and the container
starts the run after the update. The run took two hours for 555 versions on one server, and
continues after an interruption. The server answers from the old rows until the run has read a version.
A comparison between two versions is not reliable before the end of the run. `index -versions=<...>`
limits a manual run. The main index grows by about 6%, and the search index by about 7%. The new
`mappinglens-sources.db` takes about 0.8 GB, estimated from ten versions.

### Added
- `GET /api/v1/search/source` finds text in the decompiled sources, in one version or in all of them.
  Each result names the versions whose copy of the file matches. The explorer has the same search under
  the type "Source text".
- `/diff` lists the declarations with other modifiers in `accessChanged`, with `oldAccess` and
  `newAccess`. `summary` counts them, and `changeType=access` keeps that list alone. A mixin or an
  access widener can break on such a change, although the name and the descriptor stay the same.
- `/compare` carries `access`, the modifiers of the class and of each member.
- `/versions` carries `dataVersion`, `resourcePackVersion`, `dataPackVersion` and `javaVersion`. The
  explorer shows them under the version.
- `/health` carries `version`, the version of the program. The specification carries the same number.

### Changed
- `index` records the files that it read for each version. A later run reads a version again when a new
  yarn build, a new jar or a new intermediary file appears, so `-force` is not needed for that.
- The container runs both indexers once after an update of the image, and also when a jar or an
  intermediary file of the store changes.
- `serve` adds the columns that an index of an earlier version lacks. Before, every request failed
  until the next `index` run.
- A patch without `limit` holds every changed file. Before, the default of 5000 files cut a patch
  between distant versions.
- In a version range, `/exists` answers a version without a named jar with empty `results` and
  `reason: "no-jar"`. Before, one such version made the whole request answer `404`.
- `/resources/search` answers `404 version_not_found` for an unknown version.
- The names in `/exists`, `/references`, `/validate`, `/bodyhash`, `/translate`, `/compare` and
  `/diff` can have dots: `net.minecraft.core.BlockPos.MutableBlockPos` works as copied from Java source.

### Fixed
- A method that overrides another one has its Yarn and Intermediary names. Before, the index had no
  names for `LivingEntity#tick`, because the mapping files name a method only where the method is
  declared first.
- `/diff` between an obfuscated version and an unobfuscated version pairs the members. Before, `25w45a`
  against `25w45a_unobfuscated` reported 49,346 added and 49,395 removed methods. Now the answer is 3
  removed classes and 4 methods with other modifiers.
- Classes and members that keep their official name have that name in Yarn and Intermediary as well.
  Classes that only the jar lists are in the index, for example `GpuQuery` in 1.21.11.
- `/search?type=class` finds a nested class by `Outer.Inner`, and `type=all` lists that class first.
- `/translate` answers an intermediary method name with the class that declares the method.
- A jar that lands after the start of the server is found without a restart.
- The explorer shows a version that has no Mojmap in Yarn. Before, the tree of 1.14 listed Intermediary
  names, and a comparison with 1.14 failed.
- The symbol changes in the explorer show the class of each member and the total of each list, with
  one page each for classes, methods and fields. Before, the first 500 entries hid the rest.

## [13.7]

The index format is the same, so no reindex is needed.

### Added
- Each site of `/references` carries `via`: the subtype that the call instruction names as the owner.
  `via` is null when the instruction names the class that declares the member. An `@At` target has to
  name the owner that the instruction names.

### Changed
- `/references` and `/diff/references` answer a member key for the declaring class and for every
  subtype that inherits the member. A subtype that declares the member again keeps its own callers. In
  26.2 `Entity:getId:()I` answers with 112 sites instead of 59.
- One calling method can appear more than once in `references`, with one entry for each owner that its
  instructions name. `count` counts the instructions of one entry.
- `/references` answers `resolved: true` for a member that its class declares and nothing calls.
  `candidates` lists the declared overloads as well.

### Fixed
- `/references` with the key of a subclass finds the calls that name the subclass. Since 13.4 such a
  key read only the calls that name the declaring class, so no key reached the other calls.
- `/validate` compares the calls that name the owner of `at.target`. Since 13.4 `movedTo` stayed null
  for an owner that only inherits the member.

## [13.6]

This version reads the index files of the previous version, so no reindex is needed. The next `index`
run compares the declaration and reference rows with their jars once. The run rebuilds only the rows
that an older yarn build left behind.

### Added
- The explorer keeps its state in the address: the version, the search, the open tab with its line,
  the compared pair and the resource. A copied link opens the same view, and a refresh keeps the tabs.
- The source view opens the declaration of a symbol with F12 or Ctrl+Click. A member in the search
  results or in the references opens at its line.
- The explorer shows `/history` and `/validate` in tabs of their own. The context menu of the source
  view opens both. The resource explorer lists the versions in which the selected file changed.
- `GET /health` answers JSON with `status`, `versions`, `latestRelease` and `indexedAt`. The answer is
  `503 unhealthy` when the index is not readable.
- The API image has a `HEALTHCHECK`, and the entrypoint starts `serve` again after a crash.
- `/tokens` resolves the names in imports and annotations and the class before a static member.
- GitHub Actions runs the tests and the frontend build. A synthetic store of three small versions
  runs the pipeline from the jars to the HTTP answers without Minecraft data.

### Changed
- `/search`, `/diff`, `/diff/files` and `/diff/patch` answer `404 version_not_found` for an unknown
  version. Before, the answer was `200` with an empty result.
- `/diff/files` and `/diff/patch` answer `422 namespace_unavailable` when one version lacks the
  namespace. Before, every file of the other version read as added or removed.
- `GET` answers under `/api/v1` are cached for an hour instead of a month. An index run changes them,
  and a browser kept the old answer. `/resources/file` keeps the month.
- The rate limit counts each client address on its own. A proxy names the client in `X-Real-IP`, which
  the server reads from a private address alone.
- `index` exits with code 1 when a version failed. The container then tries that version again in the
  next cycle.

### Fixed
- A version id that starts with `-` no longer reaches `git` as an option in the source and diff
  endpoints. `--output=<path>` could write a file on the server.
- A new yarn build of an indexed version replaces its rows in `mappinglens-decl.db` and
  `mappinglens-refs.db`. Before, `/exists`, `/hierarchy`, `/references` and `/validate` kept the names
  of the old build.
- `/search` finds `Entity#tick` among hundreds of methods of that name, accepts a dotted name of a
  class or a nested class, and neither repeats nor drops a row between pages.
- `function` on the patch endpoints selects the declaration of the method. Before, a call of that name
  selected its hunk as well.
- `index` adds the columns that an index of an older schema lacks. Before, the run stopped at the
  first insert.
- `index-resources` builds the new index beside the old one and replaces it at the end. A failed build
  leaves the old index in place.
- `serve` releases the memory of the JavaParser symbol solvers after every 200 resolved classes.
- The explorer copies text on a page served over plain HTTP, shows all supertypes in the hierarchy,
  and folds and validates JSON files.
- The resource explorer opens a search hit in a version that has the file, reports a failed request,
  and stops the spinner of a cleared search.

## [13.5]

### Fixed
- The resource explorer indexes the fetched mcmeta branches. Before, the first branch of
  `MCMETA_BRANCHES` (`assets` by default) stayed at the commit of the first clone, so newer
  versions had no textures, models, sounds or language files.

## [13.4]

### Added
- `POST /api/v1/validate` takes `collapse` (`verdict` by default, `status`). `status` merges
  spans on the status alone and clears `atCount`, so differing counts no longer split a span.
- `ValidateSpan` carries `reason`: why `movedTo` is null on `call_moved` (`no-baseline`,
  `at-without-descriptor`, `no-named-jar`, `unpaired`), or why a `missing` target resolves
  nowhere (`unknown-owner`, `unknown-target`).
- `HistoryMember` carries `mojmapDescriptor`, the obf descriptor rewritten through that
  version's classes, so a signature change reads in named terms without a second lookup.
- `GET /api/v1/diff` takes `includeSynthetic` (default `true`). `false` drops display-name
  `lambda$` rows from added/removed/renamed, mirroring `/search` with the opposite default.
- `POST /api/v1/exists/{version}` takes `to` (plus `releasesOnly`, `includeVariants`) and then
  answers one `ExistsResponse` per version, oldest first, instead of one object.
- `POST /api/v1/bodyhash` (with `QUERY` accepted on the same path) takes a `BodyHashRequest`
  body for up to 2000 queries. `targets` is accepted as an alias for `queries`, and `from`/`to`
  fall back to the query parameters when absent.
- `/api/v1/search` matches `simple_name` alongside the namespace column, so `Block` finds
  `net/minecraft/block/Block` under `namespace=yarn`.
- `/api/v1/search` falls back to `LIKE` when FTS5 answers nothing, so a mid-token substring
  still matches.
- `/api/v1/search` expands an `owner#member` query with the owner's supertypes, so an inherited
  member stays visible under the subclass a caller holds.

### Changed
- `/api/v1/references` normalizes a member key to its declaring supertype before reading the
  reverse index, so callers of an inherited member are still found. Such a group answers
  `resolved: false` with the normalized key in `candidates`.
- `GET /api/v1/diff?class=` detects a class rename through the stable key and answers a class
  `renamed` entry with members diffed across the pair, instead of an add plus a remove.
- `/history` answers an unknown class with `type: "unknown"` and one absent span over the
  walked range, instead of an empty span list.
- `/history` breaks a span on the stable descriptor, so a signature change splits spans even
  where the intermediary descriptor is null.
- Bad-request messages carry indices: `targets[i]`, `keys[i]`, `members[i]`, `queries[i]`,
  `q[i]`, and `targets[i].at.*` name the failing entry.

### Fixed
- `/api/v1/diff` no longer falls back to the obf descriptor for `intermediaryDescriptor`.
  Versions whose tiny files omit it now report null instead of an obfuscated string.
- `/history` no longer splits a span when a yarn placeholder name (`method_123`, `field_456`)
  is re-indexed. Placeholders read as null.
- `/history` resolves a slash-separated inner class (`Outer/Inner`) through `$`
  (`Outer$Inner`), so dotted FQNs of nested classes match.
- `/api/v1/search` cuts the page after the owner filter, so later pages of `owner#member`
  queries are no longer starved by the offset.

### Documentation
- The skill documents the vanilla scope: MappingLens answers vanilla Mojang declarations only.
  Loader-patched members, loader APIs, `@Slice`/LDC anchors and `fabric.mod.json` constraints
  are out of scope. A descriptor key with `exists: false` and empty `candidates[]` means absent
  from the vanilla jar.
- The skill documents search recall (prefix-on-token FTS, simple-name and `namespace=all`
  retries, declaring-class lookup for inherited members) and that span `versions`
  (`/history`, `/bodyhash`, `/validate`) counts the versions in the span.

## [13.3]

### Added
- `GET /api/v1/versions` takes `releasesOnly`, `releaseType` and `idPrefix`, combined with
  AND, and `GET /api/v1/versions/latest` returns the newest indexed release as one object.
- `GET /api/v1/diff` answers `truncated` when `limit` cut a bucket, and `class=` repeats up
  to 25 times to diff several classes at once, merged with summed summaries.
- `POST /api/v1/validate` accepts a descriptor-less `at.target` (`owner:name`), which
  matches every overload of the name. A call that left the class then stays unpaired
  (`movedTo: null`).

## [13.2]

### Added
- `index` builds `mappinglens-decl.db`, a prebuilt declaration index. `/exists` and `/hierarchy`
  read it instead of scanning the jar. `-decl=all` (default), `releases` or `none`.
- A `mappinglens.cache` config block (`CACHE_*` in the environment) bounds everything held between
  requests. `symbol-solvers` bounds the entry count only; JavaParser never releases one.

### Changed
- `/exists` and `/hierarchy` answer identically but no longer keep a whole version's declarations in
  memory once the declaration index covers that version.

## [13.1]

### Added
- Fixed wrongly detected updates for Yarn 19w04b, 19w08a and 19w12b

## [13.0]

### Added
- Resource explorer at `/api/v1/resources`, over a clone of
  [`misode/mcmeta`](https://github.com/misode/mcmeta):  every Minecraft resource of every version from 1.14 on.
- `mappinglens.resources.repo` (`MAPPINGLENS_MCMETA_REPO`) turns the feature on. Empty by default,
  and every resource endpoint then answers `404 resources_disabled`.
- `index-resources`, a third command, builds `mappinglens-resources.db` beside the main index.
- The frontend gained a resource explorer beside the mappings one: file tree, viewer, changes panel
  and search panel.
- The container clones four mcmeta branches and builds the resource index without configuration.
  `MCMETA_BRANCHES` narrows the set, and an empty value turns the feature off.

## [12.2]

### Added
- Every `/api/v1/references` group carries `resolved` and `candidates`, so an unresolvable key no
  longer reads as "nothing calls this".
- `/api/v1/exists` answers a key without a descriptor with `candidates`: every declaration under
  `owner:name`, in key form.
- `/api/v1/search` results carry `synthetic`, and the endpoint takes `includeSynthetic`.
- `/api/v1/exists` reports `reason: "kind"` when the owner declares the name as a field where a
  method was asked for, or the other way round.

### Changed
- `/api/v1/search` leaves javac lambda bodies out unless `includeSynthetic=true`.
- `/api/v1/exists` prefers a candidate of the same kind for `closest`, so `reason: "descriptor"`
  means what it says.
- `score` on `/api/v1/search` is now higher-is-better, in `[0, 1)`. A row that read `0.089` now
  reads `0.911`.
- The agent skill is three files: `SKILL.md`, `reference/endpoints.md`, `reference/responses.md`.

### Removed
- `GET /skill.md`. The skill is read from `.github/skills/mappinglens/`.

## [12.1]

### Added
- `indexing.mappings` (env `MAPPINGS`) names the mappings `index` reads: `yarn`, `mojmap` or both.
  `/versions` reports a mapping left out as an absent namespace.
- `indexing.only-releases` (env `ONLY_RELEASES`) restricts `index` to the versions Mojang types as
  a release.

### Changed
- The container passes `-refs=all`, so the reverse-reference index covers every indexed version.
  `REFS` takes `all`, `releases` or `none`.

## [12]

### Added
- `GET /api/v1/diff/references?from=&to=&q=` reports how the sites using a class or member changed
  between two versions, as `{changes: {added, removed, moved}}`.
- `/api/v1/references` takes `depth` (1 to 5) and then carries `paths`, the caller chains reaching
  the target, at most 200 of them.
- Each referencing site carries `count`, the number of instructions in it that hit the target,
  which is what `@At(ordinal = N)` numbers `0 .. count-1`.
- Each referencing site carries `synthetic`, the javac lambda body the call sits in, while `member`
  names the method that lambda is written in.
- `index` builds `mappinglens-refs.db`, a prebuilt reverse-reference index. A cold `/references` on
  26.2 drops from 770ms to 27ms. Releases by default; `-refs=all` covers every version, `-refs=none`
  skips the step.
- `/search` reports `yarnDescriptor` and `mojmapDescriptor` beside `intermediaryDescriptor`, so a
  key built out of a search row posts to `/exists` unchanged.
- `/history` tells an inherited member from a missing one: `reason: "inherited"` names the declaring
  supertype in `declaredIn`.
- `GET /api/v1/bodyhash` hashes one method's body for each version of a range and collapses equal
  neighbours into spans. `normalize=intermediary` keeps a class rename from moving the hash.
- `POST /api/v1/validate?from=&to=` checks a set of mixin targets against every version of a range,
  answering `ok`, `renamed`, `inherited`, `call_moved` or `missing` per span.
- `/api/v1/references` takes `releasesOnly`.
- `POST /api/v1/references/{version}` carries up to 2000 targets in a body, and `QUERY` (RFC 10008)
  is accepted on the same path. `GET` keeps its limit of 25.

### Fixed
- `/history` returned `type: "unknown"` with an empty span list for a member it could not find,
  which read like a malformed query. It now answers with spans over the range.

### Changed
- `/references` caps how many versions of the range the prebuilt index does not cover, at 25,
  instead of capping the range itself.
- The reverse index records calls made inside the calling class, and follows method references
  (`Foo::bar`) through their `invokedynamic`. Without the second, 22472 edges of 26.2 were missing.
- The reverse index keeps eight (version, namespace) entries, and builds without holding every
  class file of the jar in memory at once.

## [11.2]

### Changed
- `/api/v1/search` answers a prefix query over one version instead of over all 526 at once. `q=get`
  went from 1214ms to 47ms, `q=a` from 3739ms to 48ms.
- Names are searched through a second file, `mappinglens-search.db`, holding one contentless FTS5
  table for each version. `serve` needs both files and exits at startup without it.
- `index` builds the search table of any indexed version that has none, so one ordinary run fills an
  existing index without re-indexing the mappings.

## [11.2]

### Fixed
- `/api/v1/diff` still reported the same member as added and removed at once everywhere but
  `class=`. A package diff of 1.21.10 to 1.21.11 dropped from 4627 additions to 323.
- `/api/v1/diff` read a constructor as renamed from nothing on the version where yarn started
  naming it.

### Changed
- `/api/v1/diff` pairs members inside a class pair to find a rename. A whole-index diff of 1.21.11
  to 26.1 went from 66s to 0.5s, and the answer is unchanged.
- The index carries `methods_stable_ident` and `fields_stable_ident`. One indexer run builds them
  over an existing index, so no re-index is needed.

## [11.0]

### Fixed
- `/api/v1/diff` reported the same member as added and removed at once.
- `/api/v1/diff?package=` answered an empty diff for a package named in any namespace but yarn.
- `/api/v1/blame` attributed lines to `_unobfuscated` variants.

## [10.0]

### Fixed
- The index held no overriding method of an unobfuscated release.

### Added
- `POST /api/v1/translate/{version}` translates a batch of keys between namespaces, descriptors
  included, so a result posts to `/exists/{version}` unchanged.
- `GET /api/v1/references/{version}` accepts a repeatable `q` (up to 25) and a `to` version. It
  answered only the first `q` before, silently.
- `POST /api/v1/exists/{version}` reports the nearest declaration for a key that missed, as
  `closest` and `reason` (`inherited` or `descriptor`).
- `GET /api/v1/history` takes `releasesOnly` and `includeVariants`.

### Changed
- Variants (`<id>_unobfuscated`) are left out of `/versions`, of the `/history` walk and of the
  default-version choice. `includeVariants=true` brings them back. This adds the column
  `versions.variant_of`; an index built before it makes `serve` fail, and `index` adds it.
- `SearchResultEntry.descriptor` and `DiffEntryItem.descriptor` are now `intermediaryDescriptor`.
- `GET /api/v1/references/{version}` returns `{namespace, results[]}`, one group per
  (version, target).
- `ExistsResult.renamedTo` is gone; `closest` answers the question it was a placeholder for.
- `VersionInfo` carries `variantOf`.

### Documentation
- `/history`: `present: false` with a non-null `owner` means the index holds no member of that name
  under the class, which is not the same as the member being gone from the game.
- The skill document carries one response example per endpoint.

## [9.9.1]

### Fixed
- `GET /api/v1/versions` listed every weekly snapshot and `3D Shareware v1.34` above the newest
  version. GitCraft wrote `semver-cache-mojang-launcher.json` to its working directory instead of
  the artifact store, so 217 of 525 versions ranked as "unknown semver, sorts as if newest".

### Changed
- The `index` command rewrites the sort index of every version, not only of the versions it
  ingests, so one plain run reorders an existing index.

## [9.9]

### Changed
- `GET /api/v1/versions` no longer counts the class, method and field rows of every version on the
  first request after a server start. This adds `versions.class_count`, `method_count` and
  `field_count`; `dev/migrate-version-counts.sql` fills them on an existing index.

## [9.8.1]

### Added
- The code view shows the version of the open class next to its name.

### Fixed
- `GET /api/v1/versions` ranked every `_unobfuscated` variant one slot above the version it derives
  from. The parser dropped the `+unobfuscated` build metadata, so the tie fell back to raw id
  comparison, which ranks the longer id as newest.

## [9.8]

### Added
- A click on a version in the Blame column opens the file at that version.
- The class tree opens `net/minecraft` by default.

### Fixed
- `GET /api/v1/versions` ranked the variant ids (`_unobfuscated`, `_combat-N`,
  `_experimental-snapshot-N`, `1.14 Pre-Release N`) as the newest versions.
- Two versions were listed twice, as `1_16_combat-0`/`1.16_combat-0` and
  `1_15_combat-6`/`1.15_combat-6`.

## [9.7.5]

### Fixed
- `protocolVersion` was always null, because no command wrote the column. The indexer now reads the
  number from the `version.json` in the Minecraft jar. Versions before 18w47b carry no such file
  and stay null.

### Removed
- The config keys `mappinglens.indexing.poll-interval-seconds` and `indexing.index-on-startup`.
  Neither was read by any command, and an `application.conf` that still sets them keeps working.

## [9.7.3]

### Fixed
- `GET /api/v1/versions` answered with `Cache-Control: max-age=2592000, immutable`. The catalog now
  answers with `max-age=3600`.
- The frontend turned Blame off in every class opened after the one it was switched on in.

## [9.7.2]

### Added
- `GET /skill.md` serves the agent skill document from the jar.

## [9.7]

### Fixed
- Mojang's unobfuscated releases came out of the indexer with yarn names alone and `hasMojmap`
  false. The indexer now reads the mojmap namespace from the `official` namespace of the yarn tiny
  file.
- `check_minecraft` ran the index only when the mojmap build exited 0, so one unbuildable version
  kept every built version out of the index.
- A version indexed before its mojmap landed stayed without mojmap, because later runs skipped it
  as already indexed.
- Indexing no longer follows a build. The entrypoint keeps a listing of the artifact store in
  `state/store.files` and indexes from that, so a restart between a build and its index run loses
  nothing.

## [9.6.1]

### Fixed
- `GITCRAFT_JAVA_OPTS` had no effect on the heap of a GitCraft run. The entrypoint now passes the
  options in `_JAVA_OPTIONS`, which the JVM reads after GitCraft's own `-Xmx12G`.

## [9.6]

### Fixed
- The Blame button annotated no line. The decorations now set `showIfCollapsed` and
  `inlineClassNameAffectsLetterSpacing`.
- The Blame button kept a loading indicator forever in the bytecode view. Blame applies to source
  only.

## [9.5.2]

### Fixed
- `docker/entrypoint.sh` never built yarn on an artifact store that held no yarn mappings. The
  two-file joins in `check_yarn` now test `FILENAME == ARGV[1]` instead of `NR == FNR`, which is
  wrong when the first file is empty.

## [9.5]

### Added
- A second compose service, `frontend`: the built bundle served by nginx on host port 3000.

## [9.4]

### Added
- `docker/` builds an image that serves the API and keeps its own data current: the fat jar,
  GitCraft, the four mapping checkouts, and one volume for the store, the repositories and the
  index. `SERVICE.md` documents the layout, the variables and the presets.

## [9.3]

### Added
- `index -versions=1.21.4,26.2` builds only the versions given, overriding
  `indexing.initial-versions`. Rebuilding an indexed version also takes `-force`.

## [9.2]

### Added
- `GET /api/v1/blame/{version}/{className}` reports the version that last changed each line of a
  class source. One `git blame` answers the whole file. A version with no source repository gives
  a `404`.

## [9.1]

### Added
- `GET /api/v1/history?q={key}` reports one class or member across every indexed version, with
  consecutive versions that share an answer collapsed into one span. `q` is repeatable (up to 50);
  a class is followed by intermediary name, so a rename stays one history.
- `mappinglens.sources.unobfuscated-intermediary-mappings` names a directory of `<version>.tiny`
  intermediary mappings for Mojang's unobfuscated releases. Once those versions are re-indexed,
  `/history` follows a class across the 1.21.11 boundary, `/diff` reports renames between two
  unobfuscated versions, and `translate?to=intermediary` answers instead of `422`.

## [9.0]

### Fixed
- `versions.has_intermediary` is now set for every version that has yarn mappings. The flag was set
  only when a standalone intermediary tiny file existed, which made
  `translate?to=intermediary` answer `422` on every modern version and made `/diff` fall back to
  `mojmap_name` and miss every rename. `dev/migrate-intermediary-flag.sql` corrects an existing
  index.
- `GET /api/v1/diff` now falls back to `mojmap_name` whenever the two versions do not both carry
  intermediary, instead of only when neither does.

### Added
- `format=text` on `GET /api/v1/source/{version}/{className}` and on `/tokens`.
- `GET /api/v1/source/{version}/{className}` resolves a bare simple name (`ZombifiedPiglin`) to the
  one class of that version with that name; an ambiguous name gives a `404` listing the candidates.

## [8]

### Added
- `POST /api/v1/exists/{version}` batch-checks whether classes or members exist in a version.
  Descriptors are matched against the version's named jar, so they need no remapping.
- `GET /api/v1/diff?class={classInternalName}` diffs exactly one class, listing added, removed and
  renamed members with `owner` and JVM `descriptor`.
- `ignoreWhitespace` on `/diff/patch` and `/diff/files?format=patch` collapses hunks that differ
  only in decompiler cosmetics.

### Changed
- Source patches use a Myers O(ND) diff instead of a bounded-LCS matrix, so a class with a few real
  changes no longer degrades into a full-file rewrite.

## [7.1]

### Fixed
- `GET /api/v1/tokens/{version}/{className}` dropped identifiers whose type comes from a Minecraft
  library. The symbol solver's classpath now includes the version's declared library jars.
- Web frontend: the layout no longer collapses to the top of the screen.
- Web frontend: switching between open editor tabs no longer resets each tab's scroll position and
  its toggles.

## [7]

### Added
- `GET /api/v1/hierarchy/{version}/{className}` returns the class inheritance hierarchy as a
  node/edge graph.
- `GET /api/v1/references/{version}?q={key}` finds all references to a class or member.
- `GET /api/v1/tokens/{version}/{className}` returns decompiled source plus one token per
  identifier, resolved to owner, name and descriptor.
- Frontend right-click actions: Find All References, View Inheritance Hierarchy, and Copy Class
  Tweaker/Access Widener, Access Transformer and Mixin Target.
- Successful `/api/v1` responses carry `Cache-Control: public, max-age=2592000, immutable`.

## [6.3]

### Added
- The full patch between two versions can be shown and downloaded.

## [6.2]

### Changed
- `mojmap` is the default `namespace` for the source, bytecode and diff endpoints.
- `/source` with no `namespace` returns `mojmap` and falls back to `yarn`, which fixes
  `404 Source not found` on mojmap-only versions.

### Added
- Source and bytecode endpoints accept dot-separated fully-qualified class names.

## [6]

### Changed
- `GET /api/v1/versions` and `GET /api/v1/search` are faster on a full multi-version index:
  per-version counts are cached, and search scopes its FTS match to one version's rows.
- The index database applies read-tuned SQLite pragmas (mmap, larger cache, in-memory temp store).

## [5]

### Added
- New web frontend: class tree browser, side-by-side source viewer, and a yarn/mojmap
  member-correspondence compare view.
- `GET /api/v1/versions/{version}/classes` lists every class of a version.

### Changed
- `GET /api/v1/versions` returns versions newest-first.

### Fixed
- Source and bytecode lookup for nested classes (`Outer$Inner`) now finds the outer class's `.java`
  file instead of answering `404`.

## [4.2]

### Added
- `index -force` fully rebuilds the database. Without it, indexed versions are skipped, so an
  interrupted run resumes where it left off.

## [4]

### Added
- Initial web frontend: search bar, results list, and a version/namespace sidebar.

## [3]

### Added
- `GET /api/v1/compare/{version}/{className}` returns the yarn/mojmap member-correspondence table
  for a class.
- `GET /openapi.json`, a JSON form of the OpenAPI spec.

### Changed
- Split into two subcommands: `index` (offline, writes the database) and `serve` (stateless, reads
  it). The server no longer indexes on startup.
- Versions are ordered by parsed semver instead of lexicographically, which fixes `1.9` sorting
  after `1.10`.
- Mojmap mappings are merged from separate client and server tiny files, so members present in only
  one of them are not dropped.

## [2]

### Changed
- `GET /api/v1/diff` narrows its class and member scan using the underlying git source diff, which
  is faster and excludes classes whose source did not change.
