package xyz.nikitacartes.mappinglens.service

import com.github.javaparser.JavaParser
import com.github.javaparser.ParserConfiguration
import com.github.javaparser.ast.body.CallableDeclaration
import com.github.javaparser.ast.body.TypeDeclaration
import org.objectweb.asm.Opcodes
import xyz.nikitacartes.mappinglens.config.AppConfig
import xyz.nikitacartes.mappinglens.db.ClassContents
import xyz.nikitacartes.mappinglens.db.ClassRow
import xyz.nikitacartes.mappinglens.db.IndexFile
import xyz.nikitacartes.mappinglens.db.MappingIndex
import xyz.nikitacartes.mappinglens.db.MemberRow
import xyz.nikitacartes.mappinglens.db.VersionNames
import xyz.nikitacartes.mappinglens.ingestion.GitSourceRepository
import xyz.nikitacartes.mappinglens.ingestion.Names
import xyz.nikitacartes.mappinglens.model.*
import java.nio.file.Files
import java.nio.file.Paths
import java.util.BitSet
import java.util.zip.ZipFile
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

    fun diffFiles(from: String, to: String, namespace: String, pathPrefix: String?): FileDiffResponse {
        val index = file.index()
        val pairing = pairing(index, from, to)
            ?: return FileDiffResponse(from, to, namespace, FileDiff(emptyList(), emptyList(), emptyList()))
        val mappingType = if (namespace == "mojmap") "mojmap" else "yarn"
        val changes = changedSources(index, from, to, mappingType, pathPrefix, orNull = false).orEmpty()
        fun paths(changeType: String) = changes.filter { it.changeType == changeType }.map { it.path }
        return FileDiffResponse(
            from, to, namespace,
            FileDiff(paths("added"), paths("removed"), paths("modified").map { fileChange(it, pairing, mappingType) }),
        )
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
        // Open each decompiled source JAR once for the whole iteration to avoid re-opening
        // ZipFile per file (a single diff/patch call can touch hundreds of files).
        val patches = SourceJarReader(config, from, mappingType).use { fromReader ->
            SourceJarReader(config, to, mappingType).use { toReader ->
                selectedFiles.parallelStream().map { file ->
                    val oldSource = if (file.changeType == "added") "" else readSource(fromReader, from, mappingType, file.path)
                    val newSource = if (file.changeType == "removed") "" else readSource(toReader, to, mappingType, file.path)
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
            }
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
        if (gitSource.isGitWorkTree()) return gitSource.read(versionId, relativePath)

        val sourceRoot = GitSourceRepository.filesystemSourceRoot(rootPath) ?: return null
        val file = sourceRoot.resolve(GitSourceRepository.normalizeRelativePath(relativePath))
        if (!Files.isRegularFile(file)) return null
        return runCatching { Files.readString(file) }.getOrNull()
    }

    /** Holds an opened decompiled-source ZipFile for the lifetime of a single diff/patch call. */
    private class SourceJarReader(config: AppConfig?, versionId: String, mappingType: String) : AutoCloseable {
        private val zip: ZipFile? = config?.sources?.decompiledSourceJar(versionId, mappingType)
            ?.let { runCatching { ZipFile(it.toFile()) }.getOrNull() }

        fun read(relativePath: String): String? {
            val zip = zip ?: return null
            val entry = zip.getEntry(relativePath) ?: return null
            return runCatching {
                zip.getInputStream(entry).bufferedReader().use { it.readText() }
            }.getOrNull()
        }

        override fun close() {
            zip?.runCatching { close() }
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
        // Primary engine is Myers O(ND): it yields the minimal (optimal) edit script in memory
        // proportional to the *edit distance*, so a big class with a handful of real changes stays
        // a handful of hunks. The old prefix/suffix + LCS path (buildLineDiff) allocates an O(n·m)
        // matrix and, once past MAX_LCS_CELLS, dumps the whole file as one -/+ block (a 4k-line
        // class → a 240 KB "everything changed" patch). It survives only as the fallback for
        // pathologically dissimilar files where Myers' distance blows the memory budget.
        // `ignoreWhitespace` is just a normalizing equality; the algorithm is otherwise identical.
        val norm: (String) -> String = if (ignoreWhitespace) ::normalizeWhitespace else { s -> s }
        val diffs = slices.map { (old, new) ->
            myersLineDiff(old.lines, new.lines, old.startLine, new.startLine, norm)
                // One at a time: the matrix takes up to 160 MB, and [diffPatch] diffs many files at once.
                ?: synchronized(this) { buildLineDiff(old.lines, new.lines, old.startLine, new.startLine) }
        }
        return formatFilePatch(path, changeType, diffs, contextLines.coerceIn(0, 20))
    }

    private fun wholeFile(source: String): SourceSlice {
        val lines = splitSourceLines(source)
        return SourceSlice(lines, if (lines.isEmpty()) 0 else 1)
    }

    private fun normalizeWhitespace(line: String): String = line.trim().replace(WS_RUN, " ")

    /** Test seam: the raw diff engine ("±text" per line), exercising Myers-primary + fallback without a DB. */
    internal fun diffLinesForTest(old: List<String>, new: List<String>, ignoreWhitespace: Boolean): List<String> {
        val norm: (String) -> String = if (ignoreWhitespace) ::normalizeWhitespace else { s -> s }
        val lines = myersLineDiff(old, new, 1, 1, norm) ?: buildLineDiff(old, new, 1, 1)
        return lines.map { (if (it.kind == DiffLineKind.OLD) "-" else if (it.kind == DiffLineKind.NEW) "+" else " ") + it.text }
    }

    /**
     * Myers O(ND) diff (Eugene Myers, 1986) producing the same [DiffLine] stream the patch formatter
     * consumes. Lines are compared through [norm] so callers can ignore whitespace. Returns null when
     * the edit distance would exceed the memory budget (two genuinely dissimilar files, e.g. a full
     * reformat) so the caller can fall back to the LCS path. SAME lines carry the new-side text so
     * context reads coherently against the `+++ b/` file.
     *
     * The trace keeps the part of V that a round of the edit distance can read, which is `2·d+1` ints
     * for round `d` and at most `D · (2·(n+m)+1)` ints in all. [maxD] is derived from [MYERS_TRACE_BUDGET_INTS] to bound that at ~64 MB regardless of
     * file size — for a typical class this permits hundreds of scattered changes before falling back.
     */
    private fun myersLineDiff(
        old: List<String>,
        new: List<String>,
        oldStartLine: Int,
        newStartLine: Int,
        norm: (String) -> String,
    ): List<DiffLine>? {
        val a = old.map(norm)
        val b = new.map(norm)
        val n = a.size
        val m = b.size
        val max = n + m
        if (max == 0) return emptyList()
        val offset = max
        val maxD = minOf(max, (MYERS_TRACE_BUDGET_INTS / (2L * max + 1)).toInt())
        val v = IntArray(2 * max + 1)
        val trace = ArrayList<IntArray>(minOf(max, maxD) + 1)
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
                edits.addFirst(DiffLine(DiffLineKind.SAME, new[y - 1], oldStartLine + x - 1, newStartLine + y - 1))
                x--; y--
            }
            if (x == prevX) {
                edits.addFirst(DiffLine(DiffLineKind.NEW, new[y - 1], null, newStartLine + y - 1))
                y--
            } else {
                edits.addFirst(DiffLine(DiffLineKind.OLD, old[x - 1], oldStartLine + x - 1, null))
                x--
            }
        }
        while (x > 0 && y > 0) {
            edits.addFirst(DiffLine(DiffLineKind.SAME, new[y - 1], oldStartLine + x - 1, newStartLine + y - 1))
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
        // A parse costs milliseconds per file, so a file that does not hold the name is not parsed.
        if (functionName !in source) return emptyMap()
        val unit = JavaParser(PARSER_CONFIG).parse(source).result.orElse(null) ?: return emptyMap()
        val lines = splitSourceLines(source)
        val seen = HashMap<String, Int>()
        return unit.findAll(CallableDeclaration::class.java)
            .filter { it.nameAsString == functionName && it.range.isPresent }
            .associate { declaration ->
                val owner = declaration.findAncestor(TypeDeclaration::class.java).map { it.nameAsString }.orElse("")
                val signature = "$owner#${declaration.signature.asString()}"
                // Two anonymous classes of one owner can declare the same signature.
                val occurrence = seen.merge(signature, 1, Int::plus)
                val range = declaration.range.get()
                "$signature#$occurrence" to SourceSlice(lines.subList(range.begin.line - 1, range.end.line), range.begin.line)
            }
    }

    private fun buildLineDiff(oldLines: List<String>, newLines: List<String>, oldStartLine: Int, newStartLine: Int): List<DiffLine> {
        var prefix = 0
        val commonLimit = minOf(oldLines.size, newLines.size)
        while (prefix < commonLimit && oldLines[prefix] == newLines[prefix]) prefix++

        var suffix = 0
        while (
            suffix < oldLines.size - prefix &&
            suffix < newLines.size - prefix &&
            oldLines[oldLines.lastIndex - suffix] == newLines[newLines.lastIndex - suffix]
        ) {
            suffix++
        }

        val result = mutableListOf<DiffLine>()
        for (idx in 0 until prefix) {
            result += DiffLine(DiffLineKind.SAME, oldLines[idx], oldStartLine + idx, newStartLine + idx)
        }

        val oldMiddleEnd = oldLines.size - suffix
        val newMiddleEnd = newLines.size - suffix
        result += buildMiddleLineDiff(
            oldMiddle = oldLines.subList(prefix, oldMiddleEnd),
            newMiddle = newLines.subList(prefix, newMiddleEnd),
            oldStartLine = oldStartLine + prefix,
            newStartLine = newStartLine + prefix,
        )

        for (idx in oldMiddleEnd until oldLines.size) {
            val newIdx = newMiddleEnd + (idx - oldMiddleEnd)
            result += DiffLine(DiffLineKind.SAME, oldLines[idx], oldStartLine + idx, newStartLine + newIdx)
        }
        return result
    }

    private fun buildMiddleLineDiff(
        oldMiddle: List<String>,
        newMiddle: List<String>,
        oldStartLine: Int,
        newStartLine: Int,
    ): List<DiffLine> {
        if (oldMiddle.isEmpty()) {
            return newMiddle.mapIndexed { idx, line -> DiffLine(DiffLineKind.NEW, line, null, newStartLine + idx) }
        }
        if (newMiddle.isEmpty()) {
            return oldMiddle.mapIndexed { idx, line -> DiffLine(DiffLineKind.OLD, line, oldStartLine + idx, null) }
        }

        val cellCount = oldMiddle.size.toLong() * newMiddle.size.toLong()
        if (cellCount > MAX_LCS_CELLS) {
            return oldMiddle.mapIndexed { idx, line -> DiffLine(DiffLineKind.OLD, line, oldStartLine + idx, null) } +
                newMiddle.mapIndexed { idx, line -> DiffLine(DiffLineKind.NEW, line, null, newStartLine + idx) }
        }

        val dp = Array(oldMiddle.size + 1) { IntArray(newMiddle.size + 1) }
        for (i in oldMiddle.lastIndex downTo 0) {
            for (j in newMiddle.lastIndex downTo 0) {
                dp[i][j] = if (oldMiddle[i] == newMiddle[j]) {
                    dp[i + 1][j + 1] + 1
                } else {
                    maxOf(dp[i + 1][j], dp[i][j + 1])
                }
            }
        }

        val result = mutableListOf<DiffLine>()
        var i = 0
        var j = 0
        while (i < oldMiddle.size && j < newMiddle.size) {
            when {
                oldMiddle[i] == newMiddle[j] -> {
                    result += DiffLine(DiffLineKind.SAME, oldMiddle[i], oldStartLine + i, newStartLine + j)
                    i++
                    j++
                }
                dp[i + 1][j] >= dp[i][j + 1] -> {
                    result += DiffLine(DiffLineKind.OLD, oldMiddle[i], oldStartLine + i, null)
                    i++
                }
                else -> {
                    result += DiffLine(DiffLineKind.NEW, newMiddle[j], null, newStartLine + j)
                    j++
                }
            }
        }
        while (i < oldMiddle.size) {
            result += DiffLine(DiffLineKind.OLD, oldMiddle[i], oldStartLine + i, null)
            i++
        }
        while (j < newMiddle.size) {
            result += DiffLine(DiffLineKind.NEW, newMiddle[j], null, newStartLine + j)
            j++
        }
        return result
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
    )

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
        val matchedFrom = HashMap<Int, BitSet>()
        val matchedTo = HashMap<Int, BitSet>()
        for ((before, after) in scope.pairs) {
            val older = before.range(methods)
            val newer = after.range(methods)
            if (older.isEmpty() || newer.isEmpty()) continue
            val newerIds = LongArray(newer.last + 1) { if (it in newer) pairing.to.identity(after, it) else 0 }
            val foundOlder = matchedFrom.getOrPut(before.position, ::BitSet)
            val foundNewer = matchedTo.getOrPut(after.position, ::BitSet)
            for (at in older) {
                val id = pairing.from.identity(before, at)
                // A member without a descriptor matches nothing.
                if (id.toInt() == 0) continue
                for (other in newer) {
                    if (newerIds[other] != id) continue
                    foundOlder.set(at)
                    foundNewer.set(other)
                    val oldName = before.column(at, nameColumn)
                    val newName = after.column(other, nameColumn)
                    // A rename needs a name on both sides. Without that, a constructor reads as renamed
                    // on the pair of versions where yarn started to name it.
                    val isRenamed = oldName != 0 && newName != 0 && oldName != newName
                    if (!isRenamed && before.column(at, ClassContents.FLAGS) == after.column(other, ClassContents.FLAGS)) continue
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
        // LCS fallback matrix cap. Only reached when Myers bails (a near-total reformat); raised from
        // 4M so the fallback still produces a real diff for the largest MC classes (~5k×5k = 25M)
        // before the last-resort whole-file -/+ dump. 40M ints ≈ 160 MB transient, GC'd per call.
        const val MAX_LCS_CELLS = 40_000_000L
        // Memory budget for the Myers trace (ints). ~64 MB caps how many edit rounds we keep before
        // giving up and falling back — comfortably covers every realistic semantic diff.
        const val MYERS_TRACE_BUDGET_INTS = 16_000_000L
        val WS_RUN = Regex("\\s+")

        // RAW accepts all the syntax the parser knows. The sources are decompiler output, so there is
        // no language level to hold them to.
        val PARSER_CONFIG: ParserConfiguration = ParserConfiguration()
            .setLanguageLevel(ParserConfiguration.LanguageLevel.RAW)
            .setAttributeComments(false)
    }
}
