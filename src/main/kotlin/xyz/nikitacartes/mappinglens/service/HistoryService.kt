package xyz.nikitacartes.mappinglens.service

import xyz.nikitacartes.mappinglens.db.ClassContents
import xyz.nikitacartes.mappinglens.db.DeclarationLookup
import xyz.nikitacartes.mappinglens.db.IndexFile
import xyz.nikitacartes.mappinglens.db.JarContents
import xyz.nikitacartes.mappinglens.db.MappingIndex
import xyz.nikitacartes.mappinglens.db.VersionRow
import xyz.nikitacartes.mappinglens.db.holds
import xyz.nikitacartes.mappinglens.ingestion.Names
import xyz.nikitacartes.mappinglens.model.HistoryEntry
import xyz.nikitacartes.mappinglens.model.HistoryMember
import xyz.nikitacartes.mappinglens.model.HistoryResponse
import xyz.nikitacartes.mappinglens.model.HistorySpan
import xyz.nikitacartes.mappinglens.model.SourceChange
import xyz.nikitacartes.mappinglens.model.SourceChangesResponse
import xyz.nikitacartes.mappinglens.routes.normalizeClassName

/**
 * "Which versions have this, and under what name?" — one class or member tracked across every
 * indexed version, answered from the names alone (no jar or source access).
 *
 * The query is anchored by its name in the requested namespace, then followed by the intermediary
 * name of the newest match. Intermediary names are stable by construction, so a class that was
 * renamed or moved package stays one history instead of splitting into two. Versions with no
 * intermediary at all (Mojang's unobfuscated releases) still match on the name itself.
 *
 * Consecutive versions with the same answer collapse into one span, so a 500-version index answers
 * in a handful of entries.
 */
class HistoryService(private val file: IndexFile, private val jars: JarContents) {

    /** What makes two versions answer alike. Data-class equality decides where a span breaks. */
    private data class SpanKey(
        val present: Boolean,
        val intermediary: String? = null,
        val yarn: String? = null,
        val mojmap: String? = null,
        val owner: String? = null,
        val members: List<HistoryMember> = emptyList(),
        val reason: String? = null,
        val declaredIn: String? = null,
        // The stable descriptor of each matched member, sorted. The intermediary one is null for a
        // member the tiny files do not name, so without this a signature change there would not
        // break the span.
        val sigs: List<String?> = emptyList(),
    )

    private val unmappedYarn = Regex("^(method_|field_)[0-9]+$")

    /** Yarn placeholder names (`method_123`, `field_456`) carry an index that moves between versions. */
    private fun cleanYarn(name: String?): String? =
        if (name != null && unmappedYarn.matches(name)) null else name

    /**
     * One entry per query, in the order given. Returns null when [from] or [to] names a version that
     * is not indexed; either bound may be the older one.
     *
     * [releasesOnly] and [includeVariants] narrow the versions that reach the spans, not the ones
     * the bounds may name: a caller can bound the walk by a snapshot and still read releases. The
     * anchoring below reads the whole index either way, so a narrowed walk follows the same class.
     */
    fun history(
        queries: List<String>,
        namespace: String,
        from: String?,
        to: String?,
        releasesOnly: Boolean = false,
        includeVariants: Boolean = false,
    ): HistoryResponse? {
        val walk = walk(namespace, from, to, releasesOnly, includeVariants) ?: return null
        return HistoryResponse(namespace, queries.map(walk::entry))
    }

    /**
     * The versions with another source file of the class [query] than the version before. The class is
     * followed as [history] follows it. Returns null when [from] or [to] is not indexed.
     */
    fun sourceChanges(
        query: String,
        namespace: String,
        from: String?,
        to: String?,
        releasesOnly: Boolean = false,
        includeVariants: Boolean = false,
    ): SourceChangesResponse? = walk(namespace, from, to, releasesOnly, includeVariants)?.sourceChanges(query)

    private fun walk(namespace: String, from: String?, to: String?, releasesOnly: Boolean, includeVariants: Boolean): Walk? {
        val index = file.index()
        val all = index.versions
        val lo = if (from == null) 0 else all.indexOfFirst { it.versionId == from }
        val hi = if (to == null) all.size - 1 else all.indexOfFirst { it.versionId == to }
        if (from != null && lo < 0 || to != null && hi < 0) return null
        val versions = all.subList(minOf(lo, hi), maxOf(lo, hi) + 1)
            .filter { (includeVariants || it.variantOf == null) && (!releasesOnly || it.releaseType == "release") }
        return Walk(index, if (namespace == "yarn" || namespace == "intermediary") namespace else "mojmap", versions)
    }

    /** A method or a field, as its class [content] and its place [at] in it. */
    private data class Member(val content: Int, val at: Int)

    /** The queries of one request, over [versions] of [index]. */
    private inner class Walk(private val index: MappingIndex, private val namespace: String, private val versions: List<VersionRow>) {
        private val strings = index.strings
        private val classes = index.classes
        private val names = when (namespace) {
            "yarn" -> classes.yarn
            "intermediary" -> classes.intermediary
            else -> classes.mojmap
        }
        private val memberName = when (namespace) {
            "yarn" -> ClassContents.YARN
            "intermediary" -> ClassContents.INTERMEDIARY
            else -> ClassContents.MOJMAP
        }

        private fun holds(version: VersionRow, content: Int) = index.holds(version, MappingIndex.NAMES, content)
        private fun column(member: Member, column: Int) = classes.members[member.content]!![member.at * ClassContents.WIDTH + column]
        private fun text(member: Member, column: Int) = strings[column(member, column)]

        fun entry(query: String): HistoryEntry {
            // `owner`, `owner:name`, or the mcsrc `owner:name:descriptor` key. A third segment is
            // accepted but not matched on, so overloads come back together.
            val parts = query.split(':')
            val member = parts.getOrNull(1).orEmpty()
            val owners = resolveOwners(normalizeClassName(parts[0]))
            if (owners.isEmpty()) {
                // An unknown class still answers over the requested range, the way an unknown member
                // does: one absent span keeps the type while saying the range was walked.
                return HistoryEntry(query, "unknown", collapse(versions) { SpanKey(present = false) })
            }
            if (member.isEmpty()) {
                return HistoryEntry(query, "class", collapse(versions) { v ->
                    val content = owners[v.id] ?: return@collapse SpanKey(present = false)
                    SpanKey(
                        present = true,
                        intermediary = strings[classes.intermediary[content]],
                        yarn = cleanYarn(strings[classes.yarn[content]]),
                        mojmap = strings[classes.mojmap[content]],
                    )
                })
            }
            for (methods in listOf(true, false)) {
                val members = members(owners, member, methods).ifEmpty { continue }
                return HistoryEntry(query, if (methods) "method" else "field", collapse(versions) { v ->
                    val found = members[v.id].orEmpty()
                    SpanKey(
                        present = found.isNotEmpty(),
                        owner = ownerName(owners, v),
                        members = spelled(v, found),
                        sigs = signatures(found),
                    )
                })
            }
            return inherited(query, member, owners)
                ?: HistoryEntry(query, "unknown", collapse(versions) { v ->
                    // Neither the owner nor a supertype declares it. Saying so over the range is the
                    // answer; the empty history this used to return read like the query was malformed.
                    SpanKey(present = false, owner = ownerName(owners, v))
                })
        }

        fun sourceChanges(query: String): SourceChangesResponse {
            val kind = "sources-$namespace"
            val owners = resolveOwners(normalizeClassName(query))
            // A version without a source text says nothing about the class.
            val withSources = index.sets[kind].orEmpty().filterNotNull().fold(LongArray(index.versions.maxOf { it.id } / 64 + 1)) { all, set ->
                all.also { set.forEachIndexed { at, bits -> if (at < all.size) all[at] = all[at] or bits } }
            }
            val compared = versions.filter { withSources.holds(it.id) }
            // The index gives each distinct text of a file a number, so two versions with the same number have the same file.
            val textsOf = HashMap<String, List<Int>>()
            fun texts(path: String) = textsOf.getOrPut(path) {
                val id = strings.find(path)
                if (id <= 0) emptyList() else index.textPaths.indices.filter { index.textPaths[it] == id }
            }
            val paths = compared.map { version -> ownerName(owners, version)?.let { "${it.substringBefore('$')}.java" } }
            val files = compared.mapIndexed { at, version ->
                // Without intermediary nothing links a version to a renamed class. The file then has one of the other names.
                val candidates = if (paths[at] == null && !version.hasIntermediary) paths.filterNotNull().distinct() else listOfNotNull(paths[at])
                candidates.firstNotNullOfOrNull { path -> texts(path).firstOrNull { index.holds(version, kind, it) }?.let { path to it } }
            }
            val changes = compared.indices.mapNotNull { at ->
                val before = files.getOrNull(at - 1)
                val now = files[at]
                if (before == now) return@mapNotNull null
                val change = if (before == null) "added" else if (now == null) "removed" else if (before.first != now.first) "moved" else "modified"
                SourceChange(compared[at].versionId, compared.getOrNull(at - 1)?.versionId, change, (now ?: before)!!.first)
            }
            return SourceChangesResponse(query, namespace, compared.size, changes)
        }

        private fun ownerName(owners: Map<Int, Int>, version: VersionRow) = owners[version.id]?.let { strings[names[it]] }

        private fun signatures(found: List<Member>) = found.map { text(it, ClassContents.STABLE_DESC) }.sortedBy { it ?: "" }

        private fun spelled(version: VersionRow, found: List<Member>) = found.map {
            HistoryMember(
                intermediary = text(it, ClassContents.INTERMEDIARY),
                yarn = cleanYarn(text(it, ClassContents.YARN)),
                mojmap = text(it, ClassContents.MOJMAP),
                intermediaryDescriptor = text(it, ClassContents.INTERMEDIARY_DESC),
                mojmapDescriptor = if (column(it, ClassContents.MOJMAP) == 0) null else mojmapDesc(version, it),
            )
        }.sortedWith(compareBy({ it.intermediary ?: "" }, { it.intermediaryDescriptor ?: "" }, { it.mojmapDescriptor ?: "" }))

        /**
         * The history of a member the owner does not declare but inherits, or null when no supertype
         * declares it either. `present` stays false, the way `/exists` keeps `exists` false, and
         * `reason` carries the difference a second call to `/exists` used to have to explain.
         *
         * The supertype is found once, on the newest version the owner exists in, and is then followed
         * through the index like any other class, so a supertype renamed later in the range still
         * answers and a span breaks where its declaration changes.
         */
        private fun inherited(query: String, member: String, owners: Map<Int, Int>): HistoryEntry? {
            val supertypes = classesNamed(declaringSupertype(member, owners) ?: return null)
            for (methods in listOf(true, false)) {
                val members = members(supertypes, member, methods).ifEmpty { continue }
                return HistoryEntry(query, if (methods) "method" else "field", collapse(versions) { v ->
                    val found = members[v.id].orEmpty()
                    SpanKey(
                        present = false,
                        owner = ownerName(owners, v),
                        members = spelled(v, found),
                        reason = if (found.isEmpty()) null else "inherited",
                        declaredIn = if (found.isEmpty()) null else ownerName(supertypes, v),
                        sigs = signatures(found),
                    )
                })
            }
            return null
        }

        /**
         * The classes for [name], falling back from slash-separated inner classes to dollar-separated
         * ones. Dotted FQNs arrive here as slashes (`a.b.Outer.Inner` -> `a/b/Outer/Inner`), but the
         * index spells nested classes with `$` (`a/b/Outer$Inner`), so an exact miss retries with the
         * last `/` replaced by `$`, then the one before, and so on.
         */
        private fun resolveOwners(name: String): Map<Int, Int> =
            generateSequence(name) { last ->
                last.lastIndexOf('/').takeIf { it >= 0 }?.let { last.replaceRange(it, it + 1, "$") }
            }.map(::classesNamed).firstOrNull { it.isNotEmpty() }.orEmpty()

        /**
         * The mojmap spelling of the descriptor of [member]. A type that has no mojmap name in
         * [version] has its obfuscated one, and a type of a library stays as it is.
         */
        private fun mojmapDesc(version: VersionRow, member: Member): String? =
            text(member, ClassContents.STABLE_DESC)?.let { desc ->
                Descriptors.mapTypes(desc) { type ->
                    val content = contentsOf(type).firstOrNull { holds(version, it) } ?: return@mapTypes null
                    strings[classes.mojmap[content]]
                        ?: index.names(version).let { all -> all.classes[all.list.contents.indexOf(content)].obfuscated }
                }
            }

        private val contentsOf = HashMap<String, List<Int>>()

        /** The classes with the stable name [type], see [xyz.nikitacartes.mappinglens.db.MemberRow.stableDesc]. */
        private fun contentsOf(type: String): List<Int> = contentsOf.getOrPut(type) {
            val id = strings.find(type)
            if (id <= 0) emptyList()
            else (0 until classes.size).filter { classes.intermediary[it] == id || classes.intermediary[it] == 0 && classes.mojmap[it] == id }
        }

        /**
         * The nearest supertype of the owner that declares [member].
         *
         * The newest version of the range that has both the class and its declarations is the one asked,
         * not the newest of the index: 13 of the 2018-2019 snapshots carry no `sort_index`, which sorts
         * them after everything else and would anchor the whole answer on 19w14b.
         */
        private fun declaringSupertype(member: String, owners: Map<Int, Int>): String? {
            if (namespace == "intermediary") return null
            val name = strings.find(member)
            if (name <= 0) return null
            jars.declarations(namespace).use { reader ->
                for (version in versions.asReversed()) {
                    val start = ownerName(owners, version) ?: continue
                    val declarations = DeclarationLookup(reader, version.versionId)
                    if (!declarations.available) continue
                    return declarations.ancestorsOf(start).firstOrNull { candidate ->
                        val id = strings.find(candidate)
                        id > 0 && (0 until classes.size).any {
                            names[it] == id && holds(version, it) && membersNamed(it, name, 0).isNotEmpty()
                        }
                    }
                }
            }
            return null
        }

        /** The class called [name] in every version that has it, by the number of the version. */
        private fun classesNamed(name: String): Map<Int, Int> {
            val id = strings.find(name)
            // A class that moved without an intermediary name can have the name in no version at all,
            // but then nothing leads to it.
            val byName = if (id <= 0) emptyMap() else held { names[it] == id }
            // The newest match that carries an intermediary name, not simply the newest one: an
            // unobfuscated version has none, and anchoring there would turn the tracking off.
            val intermediary = index.versions.asReversed().firstNotNullOfOrNull { v ->
                byName[v.id]?.let { classes.intermediary[it] }?.takeIf { it != 0 }
            } ?: mappedNeighbourIntermediary(byName, name)
            val found = if (intermediary == 0) byName else held { names[it] == id || classes.intermediary[it] == intermediary }
            return found + movedWithoutIntermediary(name, intermediary, found)
        }

        /** The class that passes [test] in each version that has one. */
        private fun held(test: (Int) -> Boolean): Map<Int, Int> {
            val matching = (0 until classes.size).filter(test)
            val out = HashMap<Int, Int>()
            for (version in index.versions) {
                val found = matching.filter { holds(version, it) }
                // Two classes match when another class has the name in that version. The last one counts.
                if (found.isNotEmpty()) out[version.id] = found.maxByOrNull { if (found.size == 1) 0 else index.lists.getValue(version.id).contents.indexOf(it) }!!
            }
            return out
        }

        /**
         * A name read off an unobfuscated version carries no intermediary, so on its own it can only
         * ever answer for the unobfuscated versions themselves. The same class in the newest mapped
         * version before them does carry one, and a package move keeps the simple name, so one probe
         * there re-anchors the whole history. Gives 0 when there is no such class.
         */
        private fun mappedNeighbourIntermediary(byName: Map<Int, Int>, name: String): Int {
            val oldest = index.versions.indexOfFirst { it.id in byName }
            if (oldest < 0) return 0
            val neighbour = index.versions.subList(0, oldest).lastOrNull { it.hasIntermediary } ?: return 0
            val candidate = index.names(neighbour).classesInAnyPackage(namespace, name.substringAfterLast('/')).singleOrNull() ?: return 0
            // A move means the old name is gone. When the candidate's own name is still in use next to
            // the queried one, the two are unrelated classes that happen to share a simple name, as
            // `util/filefix/virtualfilesystem/Node` and `world/level/pathfinder/Node` do.
            val candidateName = strings.find(candidate.name(namespace))
            val separateClasses = (0 until classes.size).any { names[it] == candidateName && holds(index.versions[oldest], it) }
            return if (separateClasses) 0 else strings.find(candidate.intermediary)
        }

        /**
         * Versions that carry no intermediary for this class (Mojang's unobfuscated releases, and rows
         * that exist in only one mapping set) cannot be followed through a rename by intermediary, so a
         * class that moved package there reads as removed. The one class of that version with the same
         * simple name is the same class, which is the rule `/source` resolves by. Candidates that do
         * carry a different intermediary name are a different class and stay unmatched.
         */
        private fun movedWithoutIntermediary(name: String, intermediary: Int, found: Map<Int, Int>): Map<Int, Int> {
            val simple = name.substringAfterLast('/')
            if ('$' in simple) return emptyMap()
            val matching = (0 until classes.size).filter {
                (classes.intermediary[it] == 0 || classes.intermediary[it] == intermediary) &&
                    strings[names[it]]?.substringAfterLast('/') == simple &&
                    Names.simpleName(strings[classes.yarn[it]] ?: strings[classes.mojmap[it]] ?: strings[classes.intermediary[it]]) == simple
            }
            if (matching.isEmpty()) return emptyMap()
            val candidates = index.versions.filter { it.id !in found }.mapNotNull { v ->
                matching.filter { holds(v, it) }.singleOrNull()?.let { v.id to it }
            }
            val separate = candidates.map { names[it.second] }.distinct().filterTo(HashSet()) { coexistsWithUs(it, found) }
            return candidates.filter { names[it.second] !in separate }.toMap()
        }

        /**
         * True when [candidateName] is alive in a version where our class already answers to a different
         * name. A class carries one name per version, so two names alive at once are two classes:
         * `util/filefix/virtualfilesystem/Node` and `world/level/pathfinder/Node` share a simple name
         * and both exist in 26.1-snapshot-6, and linking them would invent a history.
         */
        private fun coexistsWithUs(candidateName: Int, found: Map<Int, Int>): Boolean {
            val elsewhere = found.filterValues { names[it] != candidateName }.keys
            return elsewhere.isNotEmpty() && (0 until classes.size).any { content ->
                names[content] == candidateName &&
                    index.holders(MappingIndex.NAMES, content).let { holders -> elsewhere.any { holders.holds(it) } }
            }
        }

        /** The methods of [content] when [kind] is 1, its fields when it is 2 and both when it is 0. */
        private fun range(content: Int, kind: Int): IntRange {
            val methods = classes.methods[content]
            return (if (kind == 2) methods else 0) until (if (kind == 1) methods else classes.members[content]!!.size / ClassContents.WIDTH)
        }

        private fun membersNamed(content: Int, name: Int, kind: Int, intermediary: Int = 0): List<Member> =
            range(content, kind).map { Member(content, it) }.filter {
                column(it, memberName) == name || intermediary != 0 && column(it, ClassContents.INTERMEDIARY) == intermediary
            }

        /** One member of [owners] in every version that has it, by the number of the version. Overloads come together. */
        private fun members(owners: Map<Int, Int>, member: String, methods: Boolean): Map<Int, List<Member>> {
            val name = strings.find(member)
            if (name <= 0) return emptyMap()
            val kind = if (methods) 1 else 2
            val byName = owners.values.distinct().associateWith { membersNamed(it, name, kind) }
            val intermediary = strings.find(index.versions.asReversed().firstNotNullOfOrNull { v ->
                owners[v.id]?.let(byName::getValue)?.mapNotNull { text(it, ClassContents.INTERMEDIARY) }?.minOrNull()
            })
            val found = if (intermediary == 0) byName else byName.mapValues { (content, _) -> membersNamed(content, name, kind, intermediary) }
            return owners.mapValues { found.getValue(it.value) }.filterValues { it.isNotEmpty() }
        }
    }

    /** Merges each run of versions with an equal [key] into one span. */
    private fun collapse(versions: List<VersionRow>, key: (VersionRow) -> SpanKey): List<HistorySpan> {
        val spans = ArrayList<HistorySpan>()
        var current: SpanKey? = null
        var from = ""
        var to = ""
        var count = 0
        fun flush() {
            val k = current ?: return
            spans += HistorySpan(
                from, to, count, k.present, k.intermediary, k.yarn, k.mojmap, k.owner, k.members,
                k.reason, k.declaredIn,
            )
        }
        for (v in versions) {
            val k = key(v)
            if (k != current) {
                flush()
                current = k
                from = v.versionId
                count = 0
            }
            to = v.versionId
            count++
        }
        flush()
        return spans
    }
}
