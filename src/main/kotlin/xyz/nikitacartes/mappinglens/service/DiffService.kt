package xyz.nikitacartes.mappinglens.service

import com.sun.source.tree.ClassTree
import com.sun.source.tree.MethodTree
import com.sun.source.util.TreePathScanner
import com.sun.source.util.Trees
import org.objectweb.asm.Opcodes
import xyz.nikitacartes.mappinglens.config.AppConfig
import xyz.nikitacartes.mappinglens.db.ClassContents
import xyz.nikitacartes.mappinglens.db.ClassRow
import xyz.nikitacartes.mappinglens.db.IndexFile
import xyz.nikitacartes.mappinglens.db.Jar
import xyz.nikitacartes.mappinglens.db.MappingIndex
import xyz.nikitacartes.mappinglens.db.MemberRow
import xyz.nikitacartes.mappinglens.db.VersionNames
import xyz.nikitacartes.mappinglens.ingestion.GitSourceRepository
import xyz.nikitacartes.mappinglens.ingestion.Names
import xyz.nikitacartes.mappinglens.model.*
import java.nio.file.Files
import java.nio.file.Paths
import java.util.BitSet
import java.util.concurrent.ConcurrentHashMap
import kotlin.io.path.exists

class DiffService(private val file: IndexFile, private val config: AppConfig? = null) {

    fun diff(
        from: String,
        to: String,
        namespace: String,
        type: String,
        packageFilter: String?,
        changeType: String,
        limit: Int,
        includeSynthetic: Boolean = true,
    ): DiffResponse {
        val index = file.index()
        val pairing = pairing(index, from, to)
        if (pairing?.key == null) return emptyDiffResponse(from, to, namespace)
        val sources = if (namespace != "yarn" && namespace != "mojmap") null
        else changedSources(index, from, to, namespace, packageFilter?.normalizeDiffPath())
        if (sources != null && sources.isEmpty()) return emptyDiffResponse(from, to, namespace)

        val scope = Scope(pairing, classColumn(namespace), packageFilter, sources)
        return diffResponse(
            from, to, namespace, type, changeType, limit,
            classes = diffClasses(scope, includeSynthetic),
            methods = diffMembers(scope, methods = true, includeSynthetic),
            fields = diffMembers(scope, methods = false, includeSynthetic),
        )
    }

    /** One answer out of the changes of the three kinds, cut to [limit] in each list. */
    private fun diffResponse(
        from: String,
        to: String,
        namespace: String,
        type: String,
        changeType: String,
        limit: Int,
        classes: TypedDiff,
        methods: TypedDiff,
        fields: TypedDiff,
    ): DiffResponse {
        val kinds = listOf("class" to classes, "method" to methods, "field" to fields)
            .filter { (kind, _) -> type == "all" || type == kind }.map { it.second }
        fun list(change: String, of: (TypedDiff) -> List<DiffEntryItem>) =
            if (changeType == "all" || changeType == change) kinds.flatMap(of) else emptyList()
        val changes = DiffChanges(
            added = list("added") { it.added },
            removed = list("removed") { it.removed },
            renamed = list("renamed") { it.renamed },
            accessChanged = list("access") { it.accessChanged },
        )
        return DiffResponse(
            from = from, to = to, namespace = namespace,
            changes = changes.take(limit),
            summary = DiffSummary(
                classesAdded = classes.added.size,
                classesRemoved = classes.removed.size,
                classesRenamed = classes.renamed.size,
                classesAccessChanged = classes.accessChanged.size,
                methodsAdded = methods.added.size,
                methodsRemoved = methods.removed.size,
                methodsRenamed = methods.renamed.size,
                methodsAccessChanged = methods.accessChanged.size,
                fieldsAdded = fields.added.size,
                fieldsRemoved = fields.removed.size,
                fieldsRenamed = fields.renamed.size,
                fieldsAccessChanged = fields.accessChanged.size,
            ),
            truncated = changes.exceeds(limit),
        )
    }

    private fun DiffChanges.take(limit: Int) =
        DiffChanges(added.take(limit), removed.take(limit), renamed.take(limit), accessChanged.take(limit))

    private fun DiffChanges.exceeds(limit: Int) =
        maxOf(added.size, removed.size, renamed.size, accessChanged.size) > limit

    /**
     * Diff exactly one class between two versions, listing added/removed/renamed members by name.
     * Member identity uses the same key as [diffFiles]' per-file member counts, so the summary
     * numbers match `/diff/files` for the same class bit-for-bit. Unlike `package=` (a package-path
     * prefix over the whole diff), `class=` targets a single class by its name in [namespace].
     */
    fun diffClass(
        from: String,
        to: String,
        namespace: String,
        className: String,
        type: String,
        changeType: String,
        limit: Int,
        includeSynthetic: Boolean = true,
    ): DiffResponse {
        val pairing = pairing(file.index(), from, to) ?: return emptyDiffResponse(from, to, namespace)
        val column = classColumn(namespace)
        val normClass = className.normalizeDiffPath().removeSuffix(".java")
        var before = pairing.from.names.classesNamed(column, normClass).singleOrNull()
        var after = pairing.to.names.classesNamed(column, normClass).singleOrNull()
        if (before == null && after == null) return emptyDiffResponse(from, to, namespace)

        var memberOwner = normClass
        var classAdded = emptyList<DiffEntryItem>()
        var classRemoved = emptyList<DiffEntryItem>()
        var classRenamed = emptyList<DiffEntryItem>()
        if (before == null || after == null) {
            // Exactly one side has the display name. When the other version has the class under
            // another name, the class was renamed and not added or removed.
            val existing = after ?: before!!
            val counterpart = counterpart(pairing, existing, column)
            if (counterpart != null) {
                if (before == null) before = counterpart else after = counterpart
                val oldName = before.name(column)
                val newName = after!!.name(column)
                memberOwner = newName ?: oldName ?: ""
                classRenamed = listOf(
                    DiffEntryItem("class", intermediary = after.intermediary ?: before.intermediary, oldName = oldName, newName = newName),
                )
            } else {
                val item = listOf(DiffEntryItem("class", name = normClass, intermediary = existing.intermediary))
                if (before == null) classAdded = item else classRemoved = item
            }
        }

        val classAccessChanged = listOfNotNull(
            accessChange(pairing, before?.access, after?.access, DiffEntryItem("class", name = memberOwner, intermediary = after?.intermediary)),
        )
        val classes = TypedDiff(classAdded, classRemoved, classRenamed, classAccessChanged)
        return diffResponse(
            from, to, namespace, type, changeType, limit,
            classes = if (includeSynthetic) classes else classes.withoutSynthetic(),
            methods = memberDiff(pairing, before, after, methods = true, column, memberOwner, includeSynthetic),
            fields = memberDiff(pairing, before, after, methods = false, column, memberOwner, includeSynthetic),
        )
    }

    /**
     * Diff several classes at once, merging one [diffClass] answer per name. Each class is limited
     * first, then the merged buckets are cut to [limit] again, so the flag reads true when either
     * cut dropped an entry. Summaries add up across the classes.
     */
    fun diffClasses(
        from: String,
        to: String,
        namespace: String,
        classNames: List<String>,
        type: String,
        changeType: String,
        limit: Int,
        includeSynthetic: Boolean = true,
    ): DiffResponse {
        val perClass = classNames.map { diffClass(from, to, namespace, it, type, changeType, limit, includeSynthetic) }
        val changes = DiffChanges(
            added = perClass.flatMap { it.changes.added },
            removed = perClass.flatMap { it.changes.removed },
            renamed = perClass.flatMap { it.changes.renamed },
            accessChanged = perClass.flatMap { it.changes.accessChanged },
        )
        fun sumOf(sel: (DiffSummary) -> Int) = perClass.sumOf { sel(it.summary) }
        return DiffResponse(
            from = from, to = to, namespace = namespace,
            changes = changes.take(limit),
            summary = DiffSummary(
                classesAdded = sumOf { it.classesAdded },
                classesRemoved = sumOf { it.classesRemoved },
                classesRenamed = sumOf { it.classesRenamed },
                classesAccessChanged = sumOf { it.classesAccessChanged },
                methodsAdded = sumOf { it.methodsAdded },
                methodsRemoved = sumOf { it.methodsRemoved },
                methodsRenamed = sumOf { it.methodsRenamed },
                methodsAccessChanged = sumOf { it.methodsAccessChanged },
                fieldsAdded = sumOf { it.fieldsAdded },
                fieldsRemoved = sumOf { it.fieldsRemoved },
                fieldsRenamed = sumOf { it.fieldsRenamed },
                fieldsAccessChanged = sumOf { it.fieldsAccessChanged },
            ),
            truncated = perClass.any { it.truncated } || changes.exceeds(limit),
        )
    }

    /** [entry] with the modifiers of both sides, or null when they agree or the index lacks them. */
    private fun accessChange(pairing: Pairing, from: Int?, to: Int?, entry: DiffEntryItem): DiffEntryItem? {
        if (pairing.key == null || from == null || to == null || (from xor to) and Access.COMPARED == 0) return null
        if (pairing.from.obfuscated && !pairing.to.obfuscated && Access.widened(from, to)) return null
        if (pairing.to.obfuscated && !pairing.from.obfuscated && Access.widened(to, from)) return null
        // The compiler writes a synthetic method, so its modifiers are not a change of the source.
        if ((from or to) and Opcodes.ACC_SYNTHETIC != 0) return null
        return entry.copy(oldAccess = Access.text(from), newAccess = Access.text(to))
    }

    private fun memberDiff(
        pairing: Pairing,
        before: ClassRow?,
        after: ClassRow?,
        methods: Boolean,
        column: String,
        owner: String,
        includeSynthetic: Boolean,
    ): TypedDiff {
        val kind = if (methods) "method" else "field"
        fun members(side: Side, cls: ClassRow?): Map<Long, MemberRow> =
            cls?.let { c ->
                c.range(methods).map { it to MemberRow(c, it) }.sortedWith(compareBy(MemberRow.BY_NAME) { it.second })
                    .associate { (at, member) -> side.identity(c, at) to member }
            }.orEmpty()
        val fromByKey = members(pairing.from, before)
        val toByKey = members(pairing.to, after)
        fun item(m: MemberRow) = DiffEntryItem(
            type = kind, name = m.name(column), owner = owner, intermediary = m.intermediary, intermediaryDescriptor = m.intermediaryDesc,
        )
        val added = (toByKey.keys - fromByKey.keys).map { item(toByKey.getValue(it)) }
        val removed = (fromByKey.keys - toByKey.keys).map { item(fromByKey.getValue(it)) }
        val kept = (fromByKey.keys intersect toByKey.keys).map { fromByKey.getValue(it) to toByKey.getValue(it) }
        val renamed = kept.filter { (old, new) -> old.name(column) != new.name(column) }
            .map { (old, new) -> item(new).copy(name = null, oldName = old.name(column), newName = new.name(column)) }
        val accessChanged = kept.mapNotNull { (old, new) -> accessChange(pairing, old.access, new.access, item(new)) }
        val result = TypedDiff(added, removed, renamed, accessChanged)
        return if (includeSynthetic) result else result.withoutSynthetic()
    }

    /** [existing] in the other version of the pair, looked up by the key of the pair, or null when it has no such class. */
    private fun counterpart(pairing: Pairing, existing: ClassRow, column: String): ClassRow? {
        val key = pairing.key?.takeIf { it != column } ?: return null
        val other = if (existing.names === pairing.from.names) pairing.to else pairing.from
        return existing.name(key)?.let { other.names.classesNamed(key, it).singleOrNull() }
    }

    private fun TypedDiff.withoutSynthetic(): TypedDiff = TypedDiff(
        added = added.filterNot { Names.isLambda(it.name) },
        removed = removed.filterNot { Names.isLambda(it.name) },
        renamed = renamed.filterNot { Names.isLambda(it.oldName) || Names.isLambda(it.newName) },
        accessChanged = accessChanged,
    )

    /** The changed source files. [lines] also counts the changed lines of each file, for which it reads the files. */
    fun diffFiles(from: String, to: String, namespace: String, pathPrefix: String?, lines: Boolean = false): FileDiffResponse {
        val index = file.index()
        val pairing = pairing(index, from, to)
            ?: return FileDiffResponse(from, to, namespace, FileDiff(emptyList(), emptyList(), emptyList()))
        val mappingType = if (namespace == "mojmap") "mojmap" else "yarn"
        val changes = changedSources(index, from, to, mappingType, pathPrefix, orNull = false).orEmpty()
        fun paths(changeType: String) = changes.filter { it.changeType == changeType }.map { it.path }
        val modified = paths("modified").map { fileChange(it, pairing, mappingType) }
        val counted = if (!lines) modified else withSources(from, to, mappingType) { read ->
            modified.parallelStream().map { file ->
                val (old, new) = read(file.path, true, true)
                if (old == null || new == null) return@map file
                val diff = lineDiff(wholeFile(old), wholeFile(new)) { it }
                file.copy(linesAdded = diff.count { it.kind == DiffLineKind.NEW }, linesRemoved = diff.count { it.kind == DiffLineKind.OLD })
            }.toList()
        }
        return FileDiffResponse(from, to, namespace, FileDiff(paths("added"), paths("removed"), counted))
    }

    /**
     * Opens the source jars of the two versions one time for all the files that [block] reads. The
     * function that [block] gets takes a path and whether each of the two versions has the file. A
     * file that a version does not have reads as empty, and one that it cannot read as null.
     */
    private fun <T> withSources(
        from: String, to: String, mappingType: String, block: (read: (String, Boolean, Boolean) -> Pair<String?, String?>) -> T,
    ): T = SourceJarReader(config, from, mappingType).use { fromReader ->
        SourceJarReader(config, to, mappingType).use { toReader ->
            block { path, inFrom, inTo ->
                Pair(
                    if (inFrom) readSource(fromReader, from, mappingType, path) else "",
                    if (inTo) readSource(toReader, to, mappingType, path) else "",
                )
            }
        }
    }

    fun diffPatch(
        from: String,
        to: String,
        namespace: String,
        pathPrefix: String?,
        functionFilter: String?,
        contextLines: Int,
        limit: Int,
        ignoreWhitespace: Boolean = false,
    ): PatchDiffResponse {
        val mappingType = if (namespace == "mojmap") "mojmap" else "yarn"
        val normalizedPath = pathPrefix?.normalizeDiffPath()?.takeIf { it.isNotBlank() }
        val normalizedFunction = functionFilter?.normalizeFunctionFilter()?.takeIf { it.isNotBlank() }
        val candidates = changedSources(file.index(), from, to, mappingType, normalizedPath).orEmpty()
        val selectedFiles = candidates.take(limit)
        val patches = withSources(from, to, mappingType) { read ->
            selectedFiles.parallelStream().map { file ->
                val (oldSource, newSource) = read(file.path, file.changeType != "added", file.changeType != "removed")
                PatchFileChange(file.path, file.changeType) to if (oldSource == null || newSource == null) "" else buildFilePatch(
                    path = file.path,
                    changeType = file.changeType,
                    oldSource = oldSource,
                    newSource = newSource,
                    functionName = normalizedFunction,
                    contextLines = contextLines,
                    ignoreWhitespace = ignoreWhitespace,
                )
            }.toList()
        }.filter { (_, patch) -> patch.isNotBlank() }

        return PatchDiffResponse(
            from = from,
            to = to,
            namespace = mappingType,
            path = normalizedPath,
            function = normalizedFunction,
            files = patches.map { it.first },
            fileCount = patches.size,
            truncated = candidates.size > selectedFiles.size,
            patch = patches.joinToString("\n") { it.second },
        )
    }

    private data class SourcePatchFile(val path: String, val changeType: String)

    private data class SourceSlice(val lines: List<String>, val startLine: Int)

    private enum class DiffLineKind { SAME, OLD, NEW }

    private data class DiffLine(
        val kind: DiffLineKind,
        val text: String,
        val oldLine: Int?,
        val newLine: Int?,
    )

    private data class HunkRange(val start: Int, val end: Int)

    private data class TypedDiff(
        val added: List<DiffEntryItem>,
        val removed: List<DiffEntryItem>,
        val renamed: List<DiffEntryItem>,
        val accessChanged: List<DiffEntryItem> = emptyList(),
    )

    /** The namespace that the names of an answer are in. Anything else reads as yarn. */
    private fun classColumn(namespace: String): String = if (namespace == "mojmap" || namespace == "intermediary") namespace else "yarn"

    private fun emptyDiffResponse(from: String, to: String, namespace: String): DiffResponse = DiffResponse(
        from = from,
        to = to,
        namespace = namespace,
        changes = DiffChanges(emptyList(), emptyList(), emptyList()),
        summary = DiffSummary(),
    )

    /**
     * The source files that the two versions do not have in common, by path. When either version is
     * unknown or has no indexed sources, this gives null, which tells the diff to compare all classes.
     */
    private fun changedSources(
        index: MappingIndex, from: String, to: String, mappingType: String, pathPrefix: String?, orNull: Boolean = true,
    ): List<SourcePatchFile>? {
        val older = index.version(from) ?: return null
        val newer = index.version(to) ?: return null
        val kind = "sources-$mappingType"
        val before = BitSet()
        val after = BitSet()
        var hasOlder = false
        var hasNewer = false
        for (text in index.textPaths.indices) {
            val inOlder = index.holds(older, kind, text)
            val inNewer = index.holds(newer, kind, text)
            hasOlder = hasOlder || inOlder
            hasNewer = hasNewer || inNewer
            if (inOlder != inNewer) (if (inOlder) before else after).set(index.textPaths[text])
        }
        if (orNull && !(hasOlder && hasNewer)) return null
        val changed = before.clone() as BitSet
        changed.or(after)
        return changed.stream().toArray().asSequence()
            .map { SourcePatchFile(index.strings[it]!!, if (!before[it]) "added" else if (!after[it]) "removed" else "modified") }
            .filter { pathPrefix.isNullOrBlank() || it.path.startsWith(pathPrefix) }
            .sortedBy { it.path }.toList()
    }

    private fun readSource(reader: SourceJarReader, versionId: String, mappingType: String, relativePath: String): String? {
        reader.read(relativePath)?.let { return it }
        val appConfig = config ?: return null

        val rootPath = Paths.get(if (mappingType == "mojmap") appConfig.sources.mojmapRepo else appConfig.sources.yarnRepo)
        if (!rootPath.exists()) return null
        val gitSource = GitSourceRepository(rootPath)
        if (gitSource.isGitRepository()) return gitSource.read(versionId, relativePath)

        val sourceRoot = GitSourceRepository.filesystemSourceRoot(rootPath) ?: return null
        val file = sourceRoot.resolve(GitSourceRepository.normalizeRelativePath(relativePath))
        if (!Files.isRegularFile(file)) return null
        return runCatching { Files.readString(file) }.getOrNull()
    }

    /**
     * Holds the decompiled-source jar open for the lifetime of a single diff/patch call. Each thread has a
     * [Jar] of its own, because a zip file serves one thread at a time. They share the list of entries.
     */
    private class SourceJarReader(config: AppConfig?, versionId: String, mappingType: String) : AutoCloseable {
        private val sources = config?.sources
        private val jar = sources?.decompiledSourceJar(versionId, mappingType)
        private val open = ConcurrentHashMap<Thread, Jar>()

        fun read(relativePath: String): String? {
            val mine = open[Thread.currentThread()]
                ?: jar?.let { runCatching { sources?.open(it) }.getOrNull() }?.also { open[Thread.currentThread()] = it }
                ?: return null
            return runCatching { mine.read(relativePath)?.decodeToString() }.getOrNull()
        }

        override fun close() {
            open.values.forEach { it.runCatching { close() } }
        }
    }

    private fun buildFilePatch(
        path: String,
        changeType: String,
        oldSource: String,
        newSource: String,
        functionName: String?,
        contextLines: Int,
        ignoreWhitespace: Boolean = false,
    ): String {
        val slices = if (functionName == null) {
            listOf(wholeFile(oldSource) to wholeFile(newSource))
        } else {
            pairedFunctionSlices(oldSource, newSource, functionName)
        }
        // `ignoreWhitespace` is just a normalizing equality; the algorithm is otherwise identical.
        val norm: (String) -> String = if (ignoreWhitespace) ::normalizeWhitespace else { s -> s }
        val diffs = slices.map { (old, new) -> lineDiff(old, new, norm) }
        return formatFilePatch(path, changeType, diffs, contextLines.coerceIn(0, 20))
    }

    private fun wholeFile(source: String): SourceSlice {
        val lines = splitSourceLines(source)
        return SourceSlice(lines, if (lines.isEmpty()) 0 else 1)
    }

    private fun normalizeWhitespace(line: String): String = line.trim().replace(WS_RUN, " ")

    /** Test seam: the raw diff engine ("±text" per line), exercising Myers-primary + fallback without a DB. */
    internal fun diffLinesForTest(old: List<String>, new: List<String>, ignoreWhitespace: Boolean): List<String> {
        val lines = lineDiff(SourceSlice(old, 1), SourceSlice(new, 1), if (ignoreWhitespace) ::normalizeWhitespace else { s -> s })
        return lines.map { (if (it.kind == DiffLineKind.OLD) "-" else if (it.kind == DiffLineKind.NEW) "+" else " ") + it.text }
    }

    /**
     * The lines of [old] and [new] in the order of a patch, compared through [norm] so callers can
     * ignore whitespace. SAME lines carry the new-side text so context reads coherently against the
     * `+++ b/` file.
     *
     * Primary engine is Myers O(ND): its time and memory follow the *edit distance*, so a big class with
     * a handful of real changes is cheap. [lcsLineDiff] takes the files with more than [MAX_EDITS]
     * changed lines. Both leave the most lines possible unchanged.
     */
    private fun lineDiff(old: SourceSlice, new: SourceSlice, norm: (String) -> String): List<DiffLine> {
        // Equal lines have equal numbers, so the engines compare numbers and not text.
        val numbers = HashMap<String, Int>()
        fun number(lines: List<String>) = IntArray(lines.size) { numbers.getOrPut(norm(lines[it])) { numbers.size } }
        val a = number(old.lines)
        val b = number(new.lines)
        return myersLineDiff(old, new, a, b) ?: lcsLineDiff(old, new, a, b)
    }

    /**
     * Myers O(ND) diff (Eugene Myers, 1986) over the numbers [a] and [b] of the lines. Returns null when
     * the edit distance is more than [MAX_EDITS].
     *
     * The trace keeps the part of V that a round of the edit distance can read, which is `2·d+1` ints
     * for round `d`.
     */
    private fun myersLineDiff(old: SourceSlice, new: SourceSlice, a: IntArray, b: IntArray): List<DiffLine>? {
        val n = a.size
        val m = b.size
        val max = n + m
        if (max == 0) return emptyList()
        val offset = max
        val maxD = minOf(max, MAX_EDITS)
        val v = IntArray(2 * max + 1)
        val trace = ArrayList<IntArray>(maxD + 1)
        var dFinal = -1
        for (d in 0..maxD) {
            trace += v.copyOfRange(offset - d, offset + d + 1)
            for (k in -d..d step 2) {
                var x = if (k == -d || (k != d && v[offset + k - 1] < v[offset + k + 1])) {
                    v[offset + k + 1]
                } else {
                    v[offset + k - 1] + 1
                }
                var y = x - k
                while (x < n && y < m && a[x] == b[y]) { x++; y++ }
                v[offset + k] = x
                if (x >= n && y >= m) { dFinal = d; break }
            }
            if (dFinal >= 0) break
        }
        if (dFinal < 0) return null

        val edits = ArrayDeque<DiffLine>()
        var x = n
        var y = m
        for (d in dFinal downTo 1) {
            val vPrev = trace[d]
            val k = x - y
            val prevK = if (k == -d || (k != d && vPrev[d + k - 1] < vPrev[d + k + 1])) k + 1 else k - 1
            val prevX = vPrev[d + prevK]
            val prevY = prevX - prevK
            while (x > prevX && y > prevY) {
                edits.addFirst(DiffLine(DiffLineKind.SAME, new.lines[y - 1], old.startLine + x - 1, new.startLine + y - 1))
                x--; y--
            }
            if (x == prevX) {
                edits.addFirst(DiffLine(DiffLineKind.NEW, new.lines[y - 1], null, new.startLine + y - 1))
                y--
            } else {
                edits.addFirst(DiffLine(DiffLineKind.OLD, old.lines[x - 1], old.startLine + x - 1, null))
                x--
            }
        }
        while (x > 0 && y > 0) {
            edits.addFirst(DiffLine(DiffLineKind.SAME, new.lines[y - 1], old.startLine + x - 1, new.startLine + y - 1))
            x--; y--
        }
        return edits.toList()
    }

    private fun splitSourceLines(source: String): List<String> {
        val normalized = source.replace("\r\n", "\n").replace('\r', '\n')
        if (normalized.isEmpty()) return emptyList()
        val parts = normalized.split('\n')
        return if (normalized.endsWith('\n')) parts.dropLast(1) else parts
    }

    /**
     * The declarations of [functionName] in the two sources, each paired with its counterpart. An
     * overload pairs by signature. Those whose signature changed pair in the order they are declared
     * in, so a new parameter reads as an edit and not as a removal plus an addition.
     */
    private fun pairedFunctionSlices(
        oldSource: String,
        newSource: String,
        functionName: String,
    ): List<Pair<SourceSlice, SourceSlice>> {
        val old = functionSlices(oldSource, functionName)
        val new = functionSlices(newSource, functionName)
        val onlyOld = (old.keys - new.keys).map(old::getValue)
        val onlyNew = (new.keys - old.keys).map(new::getValue)
        val absent = SourceSlice(emptyList(), 0)
        val same = (old.keys intersect new.keys).map { old.getValue(it) to new.getValue(it) }
        val changed = List(maxOf(onlyOld.size, onlyNew.size)) {
            (onlyOld.getOrNull(it) ?: absent) to (onlyNew.getOrNull(it) ?: absent)
        }
        return (same + changed).sortedBy { (o, n) -> if (n.startLine > 0) n.startLine else o.startLine }
    }

    /**
     * Every declaration of [functionName] in [source], keyed by the class that declares it and its
     * signature. The parser separates a declaration from a call of the same name, and it ends a
     * method without a body at its semicolon.
     */
    private fun functionSlices(source: String, functionName: String): Map<String, SourceSlice> {
        // A parse costs milliseconds per file, so a file is parsed only when it can declare the name.
        if (!mayDeclare(source, functionName)) return emptyMap()
        val lines = splitSourceLines(source)
        val slices = LinkedHashMap<String, SourceSlice>()
        val seen = HashMap<String, Int>()
        JavaCompiler.read("Source", source, emptyList()) { task, unit ->
            val positions = Trees.instance(task).sourcePositions
            object : TreePathScanner<Unit, Unit>() {
                override fun visitMethod(node: MethodTree, p: Unit) {
                    val owner = generateSequence(currentPath) { it.parentPath }
                        .firstNotNullOfOrNull { path -> (path.leaf as? ClassTree)?.simpleName?.toString()?.ifEmpty { null } }.orEmpty()
                    val name = node.name.toString()
                    if ((if (name == "<init>") owner else name) == functionName) {
                        val signature = "$owner#$functionName(${node.parameters.joinToString { it.type.toString() }})"
                        // Two anonymous classes of one owner can declare the same signature.
                        val occurrence = seen.merge(signature, 1, Int::plus)
                        val start = unit.lineMap.getLineNumber(positions.getStartPosition(unit, node)).toInt()
                        val end = unit.lineMap.getLineNumber(positions.getEndPosition(unit, node)).toInt()
                        slices["$signature#$occurrence"] = SourceSlice(lines.subList(start - 1, end), start)
                    }
                    super.visitMethod(node, p)
                }
            }.scan(unit, Unit)
        }
        return slices
    }

    /** A dot before the name makes it a call. A compact constructor has a brace and no parentheses after the name. */
    private fun mayDeclare(source: String, name: String): Boolean =
        generateSequence(source.indexOf(name)) { source.indexOf(name, it + 1) }.takeWhile { it in source.indices }.any { at ->
            val before = source.getOrNull(at - 1)
            var next = at + name.length
            while (next < source.length && source[next].isWhitespace()) next++
            before != '.' && (before == null || !before.isJavaIdentifierPart()) && source.getOrNull(next).let { it == '(' || it == '{' }
        }

    /**
     * Longest common subsequence over the numbers [a] and [b] of the lines, for files without much in
     * common. A row of the table takes one bit for each new line, and one addition of two words
     * works out 64 cells (Hyyrö, 2004). Past [MAX_LCS_CELLS] the changed part is one -/+ block.
     */
    private fun lcsLineDiff(old: SourceSlice, new: SourceSlice, a: IntArray, b: IntArray): List<DiffLine> {
        val shorter = minOf(a.size, b.size)
        val prefix = (0 until shorter).firstOrNull { a[it] != b[it] } ?: shorter
        val suffix = (0 until shorter - prefix).firstOrNull { a[a.lastIndex - it] != b[b.lastIndex - it] } ?: (shorter - prefix)
        val oldEnd = a.size - suffix
        val newEnd = b.size - suffix

        val result = ArrayList<DiffLine>(a.size + b.size)
        var i = 0
        var j = 0
        fun same() { result += DiffLine(DiffLineKind.SAME, new.lines[j], old.startLine + i++, new.startLine + j++) }
        fun removed() { result += DiffLine(DiffLineKind.OLD, old.lines[i], old.startLine + i++, null) }
        fun added() { result += DiffLine(DiffLineKind.NEW, new.lines[j], null, new.startLine + j++) }

        while (i < prefix) same()
        if ((oldEnd - prefix).toLong() * (newEnd - prefix) <= MAX_LCS_CELLS) {
            val table = LcsTable(a, b, prefix, oldEnd, newEnd)
            while (i < oldEnd && j < newEnd) {
                if (a[i] == b[j]) same() else if (table.length(i + 1, j) >= table.length(i, j + 1)) removed() else added()
            }
        }
        while (i < oldEnd) removed()
        while (j < newEnd) added()
        while (i < a.size) same()
        return result
    }

    /** The length of the longest common subsequence of the lines from any `i` to [aEnd] and from any `j` to [bEnd]. */
    private class LcsTable(a: IntArray, b: IntArray, private val start: Int, aEnd: Int, private val bEnd: Int) {
        // Bit `t` of row `i` stands for the line `bEnd - 1 - t` of b. A zero says that this line makes the
        // subsequence one longer than the lines after it do.
        private val rows = arrayOfNulls<LongArray>(aEnd - start + 1)

        init {
            val words = (bEnd - start + 63) / 64
            val bits = (start until bEnd).groupBy({ b[it] }, { bEnd - 1 - it })
            var row = LongArray(words) { -1L }
            rows[aEnd - start] = row
            for (i in aEnd - 1 downTo start) {
                val equal = LongArray(words)
                bits[a[i]]?.forEach { equal[it shr 6] = equal[it shr 6] or (1L shl it) }
                var carry = 0L
                // `equal` becomes the new row, word by word.
                for (w in 0 until words) {
                    val before = row[w]
                    val hit = before and equal[w]
                    val sum = before + hit
                    val total = sum + carry
                    carry = if (sum.toULong() < before.toULong() || total.toULong() < sum.toULong()) 1 else 0
                    equal[w] = total or (before and hit.inv())
                }
                row = equal
                rows[i - start] = row
            }
        }

        fun length(i: Int, j: Int): Int {
            val row = rows[i - start]!!
            val size = bEnd - j
            var ones = 0
            for (w in 0 until (size shr 6)) ones += row[w].countOneBits()
            if (size and 63 != 0) ones += (row[size shr 6] and ((1L shl size) - 1)).countOneBits()
            return size - ones
        }
    }

    /** One patch of [path]. Each entry of [diffs] is a run of consecutive lines, so no hunk spans two. */
    private fun formatFilePatch(path: String, changeType: String, diffs: List<List<DiffLine>>, contextLines: Int): String {
        val hunks = diffs.flatMap { lines -> hunkRanges(lines, contextLines).map { formatHunk(lines, it) } }
        if (hunks.isEmpty()) return ""
        return buildString {
            append("diff --git a/").append(path).append(" b/").append(path).append('\n')
            when (changeType) {
                "added" -> {
                    append("new file mode 100644\n")
                    append("--- /dev/null\n")
                    append("+++ b/").append(path).append('\n')
                }
                "removed" -> {
                    append("deleted file mode 100644\n")
                    append("--- a/").append(path).append('\n')
                    append("+++ /dev/null\n")
                }
                else -> {
                    append("--- a/").append(path).append('\n')
                    append("+++ b/").append(path).append('\n')
                }
            }
            for (hunk in hunks) append(hunk)
        }.trimEnd()
    }

    private fun hunkRanges(diffLines: List<DiffLine>, contextLines: Int): List<HunkRange> {
        val changes = diffLines.indices.filter { diffLines[it].kind != DiffLineKind.SAME }
        if (changes.isEmpty()) return emptyList()
        val ranges = mutableListOf<HunkRange>()
        var start = maxOf(0, changes.first() - contextLines)
        var end = minOf(diffLines.lastIndex, changes.first() + contextLines)
        for (change in changes.drop(1)) {
            val nextStart = maxOf(0, change - contextLines)
            val nextEnd = minOf(diffLines.lastIndex, change + contextLines)
            if (nextStart <= end + 1) {
                end = maxOf(end, nextEnd)
            } else {
                ranges += HunkRange(start, end)
                start = nextStart
                end = nextEnd
            }
        }
        ranges += HunkRange(start, end)
        return ranges
    }

    private fun formatHunk(diffLines: List<DiffLine>, hunk: HunkRange): String {
        val lines = diffLines.subList(hunk.start, hunk.end + 1)
        val oldCount = lines.count { it.kind != DiffLineKind.NEW }
        val newCount = lines.count { it.kind != DiffLineKind.OLD }
        val oldStart = lines.firstNotNullOfOrNull { it.oldLine } ?: previousOldLine(diffLines, hunk.start) ?: 0
        val newStart = lines.firstNotNullOfOrNull { it.newLine } ?: previousNewLine(diffLines, hunk.start) ?: 0
        return buildString {
            append("@@ -").append(formatRange(oldStart, oldCount))
                .append(" +").append(formatRange(newStart, newCount))
                .append(" @@\n")
            for (line in lines) {
                append(
                    when (line.kind) {
                        DiffLineKind.SAME -> ' '
                        DiffLineKind.OLD -> '-'
                        DiffLineKind.NEW -> '+'
                    },
                )
                append(line.text).append('\n')
            }
        }
    }

    private fun previousOldLine(diffLines: List<DiffLine>, beforeIndex: Int): Int? =
        (beforeIndex - 1 downTo 0).firstNotNullOfOrNull { diffLines[it].oldLine }

    private fun previousNewLine(diffLines: List<DiffLine>, beforeIndex: Int): Int? =
        (beforeIndex - 1 downTo 0).firstNotNullOfOrNull { diffLines[it].newLine }

    private fun formatRange(start: Int, count: Int): String = if (count == 1) start.toString() else "$start,$count"

    private fun String.normalizeDiffPath(): String = trim().replace('\\', '/').removePrefix("/")

    private fun String.normalizeFunctionFilter(): String = trim()
        .substringAfterLast('#')
        .substringAfterLast('/')
        .substringAfterLast('.')

    /** One version of a [Pairing]. */
    private class Side(val names: VersionNames, private val byMojmap: Boolean, private val numbers: HashMap<String, Int>) {
        private val index = names.index
        private val classes = index.classes

        /**
         * The version with intermediary names spells `stable_desc` in them. In a pair whose other
         * version has none, the descriptor is mapped to the mojmap class names here.
         */
        private val mojmapDescs = if (byMojmap && names.version.hasIntermediary) HashMap<Int, Int>() else null

        /**
         * Whether the official names are not the mojmap ones. A version without mojmap is obfuscated, and
         * one whose names come from its jar has no official names.
         */
        val obfuscated: Boolean = names.list.contents.indices.any {
            val mojmap = classes.mojmap[names.list.contents[it]]
            val official = names.list.official[it]
            mojmap == 0 || (official != 0 && official != mojmap)
        }

        /** The number of the name of the class at [position] in [namespace]. */
        fun name(position: Int, namespace: String): Int = names.column(namespace, names.list.contents[position], position)

        /**
         * What a member is matched by within its class: the numbers of its name and its descriptor. A
         * member without an intermediary name has its mojmap name, then its official one.
         */
        fun identity(cls: ClassRow, member: Int): Long {
            val name = cls.column(member, ClassContents.INTERMEDIARY).takeIf { it != 0 && !byMojmap }
                ?: cls.column(member, ClassContents.MOJMAP).takeIf { it != 0 }
                ?: cls.official(member)
            val stable = cls.column(member, ClassContents.STABLE_DESC)
            val desc = mojmapDescs?.getOrPut(stable) {
                val mojmap = MemberRow(cls, member).desc("mojmap")
                // The descriptor that no version of the index has gets a number below zero.
                index.strings.find(mojmap).let { if (it >= 0) it else numbers.getOrPut(mojmap!!) { -numbers.size - 1 } }
            } ?: stable
            return (name.toLong() shl 32) or (desc.toLong() and 0xffffffffL)
        }

        /** Whether [identity] reads nothing of the class but its contents, which other versions can share. */
        fun onlyContents(cls: ClassRow): Boolean = mojmapDescs == null && (0 until cls.memberCount).all {
            (cls.column(it, ClassContents.INTERMEDIARY) != 0 && !byMojmap || cls.column(it, ClassContents.MOJMAP) != 0) &&
                cls.column(it, ClassContents.STABLE_DESC) != 0
        }
    }

    /** How the classes and the members of two versions are matched. */
    private class Pairing(
        val from: Side,
        val to: Side,
        /**
         * The namespace that names a class the same in both versions: the intermediary one when both
         * versions have it, or the mojmap one, because the unobfuscated releases of Mojang have no
         * intermediary. Null when the two versions share neither, so that they cannot be compared.
         */
        val key: String?,
    ) {
        /** Whether each member of the two classes matches itself, without any change. Most classes of two close versions do. */
        fun sameMembers(before: ClassRow, after: ClassRow): Boolean =
            before.content == after.content && from.onlyContents(before) && to.onlyContents(after)
    }

    private fun pairing(index: MappingIndex, from: String, to: String): Pairing? {
        val older = index.version(from) ?: return null
        val newer = index.version(to) ?: return null
        val key = when {
            older.hasIntermediary && newer.hasIntermediary -> "intermediary"
            older.hasMojmap && newer.hasMojmap -> "mojmap"
            else -> null
        }
        val numbers = HashMap<String, Int>()
        return Pairing(Side(index.names(older), key == "mojmap", numbers), Side(index.names(newer), key == "mojmap", numbers), key)
    }

    /** The classes that a diff looks at, and how it names them. */
    private inner class Scope(val pairing: Pairing, val column: String, packageFilter: String?, sources: List<SourcePatchFile>?) {
        // The trailing slash keeps a class name from passing as a package of the same spelling.
        private val prefix = packageFilter?.takeIf { it.isNotBlank() }?.let { it.trimEnd('/') + "/" }

        /** The keys of the classes with a changed source file, or null when every class counts. */
        private val changed: BitSet? = sources?.let {
            val names = it.mapTo(HashSet()) { file -> file.path.removeSuffix(".java") }
            BitSet().also { keys ->
                for (side in listOf(pairing.from, pairing.to)) for (cls in side.names.classes) {
                    if (cls.name(column)?.substringBefore('$') in names) keys.set(key(side, cls.position))
                }
                keys.clear(0)
            }
        }

        fun key(side: Side, position: Int): Int = side.name(position, pairing.key!!)
        fun inPackage(cls: ClassRow): Boolean = prefix == null || cls.name(column)?.startsWith(prefix, ignoreCase = true) == true

        /** The classes of [side] that are in the package and have a changed source file. */
        fun classes(side: Side): List<ClassRow> =
            side.names.classes.filter { (changed == null || changed[key(side, it.position)]) && inPackage(it) }

        /** The classes that both versions have, where at least one of the two is in the package. */
        val pairs: List<Pair<ClassRow, ClassRow>> = pairing.to.names.positions(pairing.key!!).let { newer ->
            pairing.from.names.classes.mapNotNull { before ->
                val key = key(pairing.from, before.position)
                val at = if (key == 0 || changed != null && !changed[key]) -1 else newer[key]
                if (at < 0) null else before to ClassRow(pairing.to.names, at)
            }.filter { (before, after) -> inPackage(before) || inPackage(after) }
        }

        /** The order of the lists of an answer. The mojmap names give none, so there it is the order of the index. */
        val order: Comparator<ClassRow> =
            if (pairing.key == "mojmap") compareBy { it.position } else compareBy({ it.name(pairing.key!!) }, { it.position })
    }

    private fun diffClasses(scope: Scope, includeSynthetic: Boolean): TypedDiff {
        val pairing = scope.pairing
        val column = scope.column
        fun only(side: Side, other: Side): List<DiffEntryItem> {
            val others = other.names.positions(pairing.key!!)
            return scope.classes(side)
                // A class without a key has no counterpart.
                .filter { cls -> scope.key(side, cls.position).let { it == 0 || others[it] < 0 } }
                .sortedWith(scope.order)
                .map { DiffEntryItem("class", name = it.name(column), intermediary = it.intermediary) }
        }
        // A rename does not show when the names are the key.
        val renamed = if (pairing.key == column) emptyList() else scope.pairs
            .filter { (before, after) -> pairing.from.name(before.position, column) != pairing.to.name(after.position, column) }
            .sortedWith(compareBy(scope.order) { it.first })
            .map { (before, after) ->
                DiffEntryItem("class", intermediary = before.intermediary, oldName = before.name(column), newName = after.name(column))
            }
        val accessChanged = scope.pairs.filter { (before, after) -> before.access != after.access && scope.inPackage(after) }
            .sortedWith(compareBy(scope.order) { it.first })
            .mapNotNull { (before, after) ->
                accessChange(pairing, before.access, after.access, DiffEntryItem("class", name = after.name(column), intermediary = after.intermediary))
            }
        val result = TypedDiff(only(pairing.to, pairing.from), only(pairing.from, pairing.to), renamed, accessChanged)
        return if (includeSynthetic) result else result.withoutSynthetic()
    }

    /** The members of one class after another by [Side.identity], in arrays that all of them use. */
    private class MembersByIdentity {
        private var ids = LongArray(64)
        private var next = IntArray(64)
        private val first = IntArray(256)

        fun fill(members: IntRange, identity: (Int) -> Long) {
            if (members.last >= ids.size) {
                ids = LongArray(members.last * 2)
                next = IntArray(members.last * 2)
            }
            first.fill(-1)
            for (at in members.reversed()) {
                ids[at] = identity(at)
                next[at] = first[slot(ids[at])]
                first[slot(ids[at])] = at
            }
        }

        /** Calls [found] for each member with [id], in the order of the class. */
        inline fun forEach(id: Long, found: (Int) -> Unit) {
            var at = first[slot(id)]
            while (at >= 0) {
                if (ids[at] == id) found(at)
                at = next[at]
            }
        }

        private fun slot(id: Long): Int = ((id xor (id ushr 32)) * 0x9E3779B97F4A7C15uL.toLong() ushr 56).toInt()
    }

    /** What changed in one matched pair of members, of which [before] is the older one. */
    private class MemberChange(val before: MemberRow, val renamed: DiffEntryItem?, val accessChanged: DiffEntryItem?)

    /**
     * One walk over the matched pairs finds everything: a pair with two display names is a rename, a
     * pair with different modifiers is an access change, and a member in no pair is added or removed.
     */
    private fun diffMembers(scope: Scope, methods: Boolean, includeSynthetic: Boolean): TypedDiff {
        val pairing = scope.pairing
        val column = scope.column
        val kind = if (methods) "method" else "field"
        val nameColumn = pairing.from.names.memberColumn(column)
        val changes = ArrayList<MemberChange>()
        val byIdentity = MembersByIdentity()
        val matchedFrom = HashMap<Int, BitSet>()
        val matchedTo = HashMap<Int, BitSet>()
        for ((before, after) in scope.pairs) {
            val older = before.range(methods)
            val newer = after.range(methods)
            if (older.isEmpty() || newer.isEmpty()) continue
            if (pairing.sameMembers(before, after)) {
                matchedFrom[before.position] = BitSet().apply { set(older.first, older.last + 1) }
                matchedTo[after.position] = BitSet().apply { set(newer.first, newer.last + 1) }
                continue
            }
            byIdentity.fill(newer) { pairing.to.identity(after, it) }
            val foundOlder = matchedFrom.getOrPut(before.position, ::BitSet)
            val foundNewer = matchedTo.getOrPut(after.position, ::BitSet)
            for (at in older) {
                val id = pairing.from.identity(before, at)
                // A member without a descriptor matches nothing.
                if (id.toInt() == 0) continue
                byIdentity.forEach(id) { other ->
                    foundOlder.set(at)
                    foundNewer.set(other)
                    val oldName = before.column(at, nameColumn)
                    val newName = after.column(other, nameColumn)
                    // A rename needs a name on both sides. Without that, a constructor reads as renamed
                    // on the pair of versions where yarn started to name it.
                    val isRenamed = oldName != 0 && newName != 0 && oldName != newName
                    if (!isRenamed && before.column(at, ClassContents.FLAGS) == after.column(other, ClassContents.FLAGS)) return@forEach
                    val old = MemberRow(before, at)
                    val new = MemberRow(after, other)
                    val item = DiffEntryItem(
                        type = kind, intermediary = old.intermediary, owner = after.name(column), intermediaryDescriptor = new.intermediaryDesc,
                    )
                    changes += MemberChange(
                        old,
                        if (isRenamed) item.copy(oldName = old.name(column), newName = new.name(column)) else null,
                        accessChange(pairing, old.access, new.access, item.copy(name = new.name(column))),
                    )
                }
            }
        }
        changes.sortWith(
            compareBy<MemberChange, ClassRow>(scope.order) { it.before.owner }.thenBy(MemberRow.BY_NAME) { it.before },
        )
        fun unmatched(side: Side, matched: Map<Int, BitSet>): List<DiffEntryItem> = scope.classes(side).flatMap { cls ->
            val found = matched[cls.position]
            cls.range(methods).filter { found == null || !found[it] }.map {
                val member = MemberRow(cls, it)
                DiffEntryItem(
                    type = kind, name = member.name(column), intermediary = member.intermediary, owner = cls.name(column),
                    intermediaryDescriptor = member.intermediaryDesc,
                )
            }
        }
        val result = TypedDiff(
            unmatched(pairing.to, matchedTo), unmatched(pairing.from, matchedFrom),
            changes.mapNotNull { it.renamed }, changes.mapNotNull { it.accessChanged },
        )
        return if (includeSynthetic) result else result.withoutSynthetic()
    }

    private fun ClassRow.range(methods: Boolean): IntRange = if (methods) 0 until methodCount else methodCount until memberCount

    /** [path] with the number of members that its class gained and lost. */
    private fun fileChange(path: String, pairing: Pairing, mappingType: String): FileChange {
        val name = path.removeSuffix(".java")
        val before = pairing.from.names.classAt(mappingType, name) ?: return FileChange(path = path)
        val after = pairing.to.names.classAt(mappingType, name) ?: return FileChange(path = path)
        fun members(side: Side, cls: ClassRow, methods: Boolean) = cls.range(methods).mapTo(HashSet()) { side.identity(cls, it) }
        val (oldMethods, oldFields) = listOf(true, false).map { members(pairing.from, before, it) }
        val (newMethods, newFields) = listOf(true, false).map { members(pairing.to, after, it) }
        return FileChange(
            path = path,
            methodsAdded = (newMethods - oldMethods).size,
            methodsRemoved = (oldMethods - newMethods).size,
            fieldsAdded = (newFields - oldFields).size,
            fieldsRemoved = (oldFields - newFields).size,
        )
    }

    private companion object {
        // LCS fallback cap. A cell is one bit, so the table takes 50 MB at most, for two files of 20,000 lines.
        const val MAX_LCS_CELLS = 400_000_000L
        // The work of Myers grows with the square of the number of changed lines. The LCS table is faster
        // beyond this point: 1 ms for two files of 5000 lines.
        const val MAX_EDITS = 256
        val WS_RUN = Regex("\\s+")
    }
}
