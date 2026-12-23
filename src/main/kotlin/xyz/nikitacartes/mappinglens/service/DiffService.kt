package xyz.nikitacartes.mappinglens.service

import com.github.javaparser.JavaParser
import com.github.javaparser.ParserConfiguration
import com.github.javaparser.ast.body.CallableDeclaration
import com.github.javaparser.ast.body.TypeDeclaration
import xyz.nikitacartes.mappinglens.config.AppConfig
import xyz.nikitacartes.mappinglens.db.tables.*
import xyz.nikitacartes.mappinglens.ingestion.GitSourceRepository
import xyz.nikitacartes.mappinglens.ingestion.Names
import xyz.nikitacartes.mappinglens.model.*
import org.jetbrains.exposed.sql.*
import org.jetbrains.exposed.sql.SqlExpressionBuilder.eq
import org.jetbrains.exposed.sql.transactions.transaction
import org.objectweb.asm.Opcodes
import org.sqlite.Function
import java.nio.file.Files
import java.nio.file.Paths
import java.util.zip.ZipFile
import kotlin.io.path.exists

class DiffService(private val db: Database, private val config: AppConfig? = null) {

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
        val mappingType = namespace.takeIf { it == "yarn" || it == "mojmap" }
        val sourceCandidates = mappingType?.let {
            loadSourceCandidates(from, to, it, packageFilter?.normalizeDiffPath())
        }

        return transaction(db) {
        val fromId = versionRowId(from)
        val toId = versionRowId(to)
        if (fromId == null || toId == null) return@transaction emptyDiffResponse(from, to, namespace)

        if (sourceCandidates?.available == true && sourceCandidates.files.isEmpty()) {
            return@transaction emptyDiffResponse(from, to, namespace)
        }

        val candidateStableKeys = if (sourceCandidates?.available == true) {
            resolveCandidateStableKeys(fromId, toId, namespace, sourceCandidates.files)
        } else {
            null
        }
        if (sourceCandidates?.available == true && candidateStableKeys != null && candidateStableKeys.isEmpty()) {
            return@transaction emptyDiffResponse(from, to, namespace)
        }

        val memberNameCol = sqlNameColumn(namespace)
        val pairing = pairing(fromId, toId) ?: return@transaction emptyDiffResponse(from, to, namespace)
        diffResponse(
            from, to, namespace, type, changeType, limit,
            classes = diffClasses(pairing, namespace, packageFilter, candidateStableKeys, includeSynthetic),
            methods = diffMembers("methods", pairing, memberNameCol, "method", packageFilter, candidateStableKeys, includeSynthetic),
            fields = diffMembers("fields", pairing, memberNameCol, "field", packageFilter, candidateStableKeys, includeSynthetic),
        )
    }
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
    ): DiffResponse = transaction(db) {
        val fromId = versionRowId(from)
        val toId = versionRowId(to)
        if (fromId == null || toId == null) return@transaction emptyDiffResponse(from, to, namespace)

        val normClass = className.normalizeDiffPath().removeSuffix(".java")
        val fromCid0 = classIdByName(fromId, namespace, normClass)
        val toCid0 = classIdByName(toId, namespace, normClass)
        if (fromCid0 == null && toCid0 == null) return@transaction emptyDiffResponse(from, to, namespace)

        var fromCid = fromCid0
        var toCid = toCid0
        var memberOwner = normClass
        var classAdded = if (fromCid == null && toCid != null) {
            listOf(DiffEntryItem("class", name = normClass, intermediary = classIntermediary(toCid)))
        } else {
            emptyList()
        }
        var classRemoved = if (fromCid != null && toCid == null) {
            listOf(DiffEntryItem("class", name = normClass, intermediary = classIntermediary(fromCid)))
        } else {
            emptyList()
        }
        var classRenamed: List<DiffEntryItem> = emptyList()

        // Class-rename detection: exactly one side matched by display name, so look up the
        // counterpart in the other version by stable key (intermediary, else mojmap). When found,
        // the class was renamed rather than added/removed: diff members across the pair and emit
        // a class rename entry instead.
        if ((fromCid == null) != (toCid == null)) {
            val rename = findClassRename(fromId, toId, namespace, fromCid, toCid)
            if (rename != null) {
                fromCid = rename.fromCid
                toCid = rename.toCid
                memberOwner = rename.memberOwner
                classAdded = emptyList()
                classRemoved = emptyList()
                classRenamed = listOf(rename.entry)
            }
        }

        val pairing = pairing(fromId, toId)
        val classAccessChanged = listOfNotNull(
            accessChange(pairing, classAccess(fromCid), classAccess(toCid), DiffEntryItem("class", name = memberOwner, intermediary = toCid?.let(::classIntermediary))),
        )
        if (!includeSynthetic) {
            classAdded = classAdded.filterNot { Names.isLambda(it.name) }
            classRemoved = classRemoved.filterNot { Names.isLambda(it.name) }
            classRenamed = classRenamed.filterNot { Names.isLambda(it.oldName) || Names.isLambda(it.newName) }
        }
        diffResponse(
            from, to, namespace, type, changeType, limit,
            classes = TypedDiff(classAdded, classRemoved, classRenamed, classAccessChanged),
            methods = memberDiff(MethodTable, pairing, fromCid, toCid, namespace, memberOwner, includeSynthetic),
            fields = memberDiff(FieldTable, pairing, fromCid, toCid, namespace, memberOwner, includeSynthetic),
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

    private data class MemberRec(
        val key: String,
        val name: String?,
        val descriptor: String?,
        val intermediary: String?,
        val access: Int?,
    )

    /** Members of [classId] keyed exactly as [memberKeys], carrying the namespace display name + descriptor. */
    private fun memberRecords(cols: MemberTable, pairing: Pairing?, classId: Int?, namespace: String): List<MemberRec> {
        if (classId == null) return emptyList()
        val nameCol = when (namespace) { "mojmap" -> cols.mojmapName; "intermediary" -> cols.intermediaryName; else -> cols.yarnName }
        return cols.selectAll().where { cols.classId eq classId }.map { row ->
            MemberRec(
                key = memberKey(cols, pairing, row),
                name = row[nameCol],
                descriptor = row[cols.intermediaryDesc],
                intermediary = row[cols.intermediaryName],
                access = row[cols.access],
            )
        }
    }

    /** [entry] with the modifiers of both sides, or null when they agree or the index lacks them. */
    private fun accessChange(pairing: Pairing?, from: Int?, to: Int?, entry: DiffEntryItem): DiffEntryItem? {
        if (pairing == null || from == null || to == null || (from xor to) and Access.COMPARED == 0) return null
        if (pairing.fromObfuscated && !pairing.toObfuscated && Access.widened(from, to)) return null
        if (pairing.toObfuscated && !pairing.fromObfuscated && Access.widened(to, from)) return null
        // The compiler writes a synthetic method, so its modifiers are not a change of the source.
        if ((from or to) and Opcodes.ACC_SYNTHETIC != 0) return null
        return entry.copy(oldAccess = Access.text(from), newAccess = Access.text(to))
    }

    private fun memberDiff(
        cols: MemberTable,
        pairing: Pairing?,
        fromCid: Int?,
        toCid: Int?,
        namespace: String,
        owner: String,
        includeSynthetic: Boolean = true,
    ): TypedDiff {
        val kind = cols.kind
        val from = memberRecords(cols, pairing, fromCid, namespace)
        val to = memberRecords(cols, pairing, toCid, namespace)
        val fromByKey = from.associateBy { it.key }
        val toByKey = to.associateBy { it.key }
        fun item(r: MemberRec) = DiffEntryItem(type = kind, name = r.name, owner = owner, intermediary = r.intermediary, intermediaryDescriptor = r.descriptor)
        val added = (toByKey.keys - fromByKey.keys).map { item(toByKey.getValue(it)) }
        val removed = (fromByKey.keys - toByKey.keys).map { item(fromByKey.getValue(it)) }
        val kept = fromByKey.keys intersect toByKey.keys
        val renamed = kept
            .filter { fromByKey.getValue(it).name != toByKey.getValue(it).name }
            .map {
                val before = fromByKey.getValue(it)
                val after = toByKey.getValue(it)
                DiffEntryItem(type = kind, owner = owner, oldName = before.name, newName = after.name, intermediary = after.intermediary, intermediaryDescriptor = after.descriptor)
            }
        val accessChanged = kept.mapNotNull {
            accessChange(pairing, fromByKey.getValue(it).access, toByKey.getValue(it).access, item(toByKey.getValue(it)))
        }
        val result = TypedDiff(added, removed, renamed, accessChanged)
        return if (includeSynthetic) result else result.withoutSynthetic()
    }

    private data class ClassRename(val fromCid: Int, val toCid: Int, val entry: DiffEntryItem, val memberOwner: String)

    private fun classIntermediary(classId: Int): String? =
        ClassTable.selectAll().where { ClassTable.id eq classId }.singleOrNull()?.get(ClassTable.intermediaryName)

    private fun classAccess(classId: Int?): Int? =
        classId?.let { id -> ClassTable.selectAll().where { ClassTable.id eq id }.singleOrNull()?.get(ClassTable.access) }

    /**
     * Counterpart of a class that matched by display name on exactly one side, looked up in the
     * other version by stable key. Null when the pair shares no stable column, the existing row
     * carries no key, or the other version has no such class (a true add/remove).
     */
    private fun findClassRename(fromId: Int, toId: Int, namespace: String, fromCid: Int?, toCid: Int?): ClassRename? {
        if ((fromCid == null) == (toCid == null)) return null
        val keyColName = stableIdentityColumn(fromId, toId) ?: return null
        if (keyColName == sqlNameColumn(namespace)) return null
        val keyCol = if (keyColName == "mojmap_name") ClassTable.mojmapName else ClassTable.intermediaryName
        val existingCid = toCid ?: fromCid ?: return null
        val existingRow = ClassTable.selectAll().where { ClassTable.id eq existingCid }.singleOrNull() ?: return null
        val stableKey = existingRow[keyCol] ?: return null
        val missingVersionId = if (fromCid == null) fromId else toId
        val counterpartRow = ClassTable.selectAll()
            .where { (ClassTable.versionId eq missingVersionId) and (keyCol eq stableKey) }
            .singleOrNull() ?: return null
        val counterpartCid = counterpartRow[ClassTable.id].value
        val nameCol = classNameColumn(namespace)
        val fromRow = if (fromCid == null) counterpartRow else existingRow
        val toRow = if (fromCid == null) existingRow else counterpartRow
        val effFromCid = if (fromCid == null) counterpartCid else existingCid
        val effToCid = if (fromCid == null) existingCid else counterpartCid
        val fromName = fromRow[nameCol]
        val toName = toRow[nameCol]
        val intermediary = toRow[ClassTable.intermediaryName] ?: fromRow[ClassTable.intermediaryName]
        return ClassRename(
            fromCid = effFromCid,
            toCid = effToCid,
            entry = DiffEntryItem(type = "class", intermediary = intermediary, oldName = fromName, newName = toName),
            memberOwner = toName ?: fromName ?: existingRow[nameCol] ?: "",
        )
    }

    private fun TypedDiff.withoutSynthetic(): TypedDiff = TypedDiff(
        added = added.filterNot { Names.isLambda(it.name) },
        removed = removed.filterNot { Names.isLambda(it.name) },
        renamed = renamed.filterNot { Names.isLambda(it.oldName) || Names.isLambda(it.newName) },
        accessChanged = accessChanged,
    )

    fun diffFiles(from: String, to: String, namespace: String, pathPrefix: String?): FileDiffResponse = transaction(db) {
        val fromId = versionRowId(from)
        val toId = versionRowId(to)
        if (fromId == null || toId == null) {
            return@transaction FileDiffResponse(from, to, namespace, FileDiff(emptyList(), emptyList(), emptyList()))
        }
        val mappingType = if (namespace == "mojmap") "mojmap" else "yarn"

        val fromFiles = SourceFileTable.selectAll()
            .where { (SourceFileTable.versionId eq fromId) and (SourceFileTable.mappingType eq mappingType) }
            .associateBy { it[SourceFileTable.relativePath] }
        val toFiles = SourceFileTable.selectAll()
            .where { (SourceFileTable.versionId eq toId) and (SourceFileTable.mappingType eq mappingType) }
            .associateBy { it[SourceFileTable.relativePath] }

        val pairing = pairing(fromId, toId)
        val filterFn: (String) -> Boolean = if (pathPrefix.isNullOrBlank()) { _ -> true } else { p -> p.startsWith(pathPrefix) }
        val added = (toFiles.keys - fromFiles.keys).filter(filterFn).sorted()
        val removed = (fromFiles.keys - toFiles.keys).filter(filterFn).sorted()
        val modified = (fromFiles.keys intersect toFiles.keys)
            .filter(filterFn)
            .filter { fromFiles.getValue(it)[SourceFileTable.contentHash] != toFiles.getValue(it)[SourceFileTable.contentHash] }
            .sorted()
            .map { path -> fileChangeWithMemberCounts(path, pairing, fromId, toId, namespace, fromFiles.getValue(path), toFiles.getValue(path)) }

        FileDiffResponse(from, to, namespace, FileDiff(added, removed, modified))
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
        val candidates = indexedSourceCandidates(from, to, mappingType, normalizedPath).orEmpty()
        val selectedFiles = candidates.take(limit)
        val patches = mutableListOf<String>()
        val patchFiles = mutableListOf<PatchFileChange>()

        // Open each decompiled source JAR once for the whole iteration to avoid re-opening
        // ZipFile per file (a single diff/patch call can touch hundreds of files).
        SourceJarReader(config, from, mappingType).use { fromReader ->
            SourceJarReader(config, to, mappingType).use { toReader ->
                for (file in selectedFiles) {
                    val oldSource = if (file.changeType == "added") null else readSource(fromReader, from, mappingType, file.path)
                    val newSource = if (file.changeType == "removed") null else readSource(toReader, to, mappingType, file.path)
                    if ((file.changeType != "added" && oldSource == null) ||
                        (file.changeType != "removed" && newSource == null)
                    ) {
                        continue
                    }

                    val filePatch = buildFilePatch(
                        path = file.path,
                        changeType = file.changeType,
                        oldSource = oldSource.orEmpty(),
                        newSource = newSource.orEmpty(),
                        functionName = normalizedFunction,
                        contextLines = contextLines,
                        ignoreWhitespace = ignoreWhitespace,
                    )
                    if (filePatch.isNotBlank()) {
                        patchFiles += PatchFileChange(file.path, file.changeType)
                        patches += filePatch
                    }
                }
            }
        }

        return PatchDiffResponse(
            from = from,
            to = to,
            namespace = mappingType,
            path = normalizedPath,
            function = normalizedFunction,
            files = patchFiles,
            fileCount = patchFiles.size,
            truncated = candidates.size > selectedFiles.size,
            patch = patches.joinToString("\n"),
        )
    }

    private fun versionRowId(versionId: String): Int? =
        VersionTable.selectAll().where { VersionTable.versionId eq versionId }.singleOrNull()?.get(VersionTable.id)?.value

    private data class SourcePatchFile(val path: String, val changeType: String)

    private data class SourceCandidateSet(
        val available: Boolean,
        val files: List<SourcePatchFile>,
    )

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

    /** Class name column of [namespace]; anything else reads as yarn, as every diff query does. */
    private fun classNameColumn(namespace: String): Column<String?> = when (namespace) {
        "mojmap" -> ClassTable.mojmapName
        "intermediary" -> ClassTable.intermediaryName
        else -> ClassTable.yarnName
    }

    /** The same choice as [classNameColumn] in raw SQL; classes, methods and fields share the names. */
    private fun sqlNameColumn(namespace: String): String = when (namespace) {
        "mojmap" -> "mojmap_name"
        "intermediary" -> "intermediary_name"
        else -> "yarn_name"
    }

    private fun emptyDiffResponse(from: String, to: String, namespace: String): DiffResponse = DiffResponse(
        from = from,
        to = to,
        namespace = namespace,
        changes = DiffChanges(emptyList(), emptyList(), emptyList()),
        summary = DiffSummary(),
    )

    private fun loadSourceCandidates(from: String, to: String, mappingType: String, pathPrefix: String?): SourceCandidateSet {
        gitSourceCandidates(from, to, mappingType, pathPrefix)?.let {
            return SourceCandidateSet(available = true, files = it)
        }
        val files = indexedSourceCandidates(from, to, mappingType, pathPrefix)
            ?: return SourceCandidateSet(available = false, files = emptyList())
        return SourceCandidateSet(available = true, files = files)
    }

    /**
     * Changed source files of the two versions as the index records them (content hash per path).
     * Null when either version is unknown or has no indexed sources, which is what tells the diff
     * to fall back to the mapping tables alone.
     */
    private fun indexedSourceCandidates(
        from: String,
        to: String,
        mappingType: String,
        pathPrefix: String?,
    ): List<SourcePatchFile>? = transaction(db) {
        val fromId = versionRowId(from) ?: return@transaction null
        val toId = versionRowId(to) ?: return@transaction null

        val fromFiles = SourceFileTable.selectAll()
            .where { (SourceFileTable.versionId eq fromId) and (SourceFileTable.mappingType eq mappingType) }
            .associate { it[SourceFileTable.relativePath] to it[SourceFileTable.contentHash] }
        val toFiles = SourceFileTable.selectAll()
            .where { (SourceFileTable.versionId eq toId) and (SourceFileTable.mappingType eq mappingType) }
            .associate { it[SourceFileTable.relativePath] to it[SourceFileTable.contentHash] }
        if (fromFiles.isEmpty() || toFiles.isEmpty()) return@transaction null

        fun keep(path: String): Boolean = pathPrefix.isNullOrBlank() || path.startsWith(pathPrefix)
        buildList {
            addAll((toFiles.keys - fromFiles.keys).filter(::keep).map { SourcePatchFile(it, "added") })
            addAll((fromFiles.keys - toFiles.keys).filter(::keep).map { SourcePatchFile(it, "removed") })
            addAll(
                (fromFiles.keys intersect toFiles.keys)
                    .filter(::keep)
                    .filter { fromFiles.getValue(it) != toFiles.getValue(it) }
                    .map { SourcePatchFile(it, "modified") },
            )
        }.sortedWith(compareBy<SourcePatchFile> { it.path }.thenBy { it.changeType })
    }

    private fun gitSourceCandidates(from: String, to: String, mappingType: String, pathPrefix: String?): List<SourcePatchFile>? {
        val appConfig = config ?: return null
        val repoRoot = Paths.get(if (mappingType == "mojmap") appConfig.sources.mojmapRepo else appConfig.sources.yarnRepo)
        val repo = GitSourceRepository(repoRoot)
        return repo.diff(from, to, pathPrefix)?.map { SourcePatchFile(it.relativePath, it.changeType) }
    }

    private fun resolveCandidateStableKeys(
        fromId: Int,
        toId: Int,
        namespace: String,
        sourceCandidates: List<SourcePatchFile>,
    ): Set<String>? {
        val candidatePrefixes = sourceCandidates.asSequence()
            .map { it.path.removeSuffix(".java") }
            .filter { it.isNotBlank() }
            .toSet()
        if (candidatePrefixes.isEmpty()) return emptySet()

        val stableKeyColumn = stableIdentityColumn(fromId, toId) ?: return null
        val stableColumn = if (stableKeyColumn == "mojmap_name") ClassTable.mojmapName else ClassTable.intermediaryName
        val namespaceColumn = classNameColumn(namespace)

        return ClassTable.selectAll()
            .where { ClassTable.versionId inList listOf(fromId, toId) }
            .mapNotNull { row ->
                val stableKey = row[stableColumn]
                val className = row[namespaceColumn]
                if (stableKey == null || className == null) return@mapNotNull null
                stableKey.takeIf { className.substringBefore('$') in candidatePrefixes }
            }
            .toSet()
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
                ?: buildLineDiff(old.lines, new.lines, old.startLine, new.startLine)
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
     * The trace keeps one V snapshot per edit-distance round, so its memory is `D · (2·(n+m)+1)`
     * ints. [maxD] is derived from [MYERS_TRACE_BUDGET_INTS] to bound that at ~64 MB regardless of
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
            trace += v.copyOf()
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
            val prevK = if (k == -d || (k != d && vPrev[offset + k - 1] < vPrev[offset + k + 1])) k + 1 else k - 1
            val prevX = vPrev[offset + prevK]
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

    private fun diffClasses(
        pairing: Pairing,
        namespace: String,
        packageFilter: String?,
        candidateStableKeys: Set<String>?,
        includeSynthetic: Boolean = true,
    ): TypedDiff {
        val nameCol = sqlNameColumn(namespace)
        val addedPackageSql = packageCondition("c2", nameCol, packageFilter)
        val removedPackageSql = packageCondition("c1", nameCol, packageFilter)
        val renamedPackageSql = packageConditionEither("c1", "c2", nameCol, packageFilter)

        val added = mutableListOf<DiffEntryItem>()
        val removed = mutableListOf<DiffEntryItem>()
        val renamed = mutableListOf<DiffEntryItem>()

        val conn = org.jetbrains.exposed.sql.transactions.TransactionManager.current().connection
            .connection as java.sql.Connection
        val fromId = pairing.fromId
        val toId = pairing.toId
        val keyCol = pairing.keyCol
        val accessChanged = mutableListOf<DiffEntryItem>()
        val addedCandidateSql = stableKeyCondition("c2", keyCol, candidateStableKeys)
        val removedCandidateSql = stableKeyCondition("c1", keyCol, candidateStableKeys)
        val renamedCandidateSql = stableKeyCondition("c1", keyCol, candidateStableKeys)
        // Added/removed as a set difference on the stable key, scoped to each version. A direct
        // self-join on $keyCol uses the version-agnostic name index and fans out across every
        // indexed version (~500), turning a 7.6k-class diff into a 26s scan; NOT IN against the
        // single-version key set keeps it sub-second. NULL key = no stable identity → per-row
        // sentinel so it always counts as added/removed (matching join NULL semantics).
        val keyOrUnique = "CASE WHEN c2.$keyCol IS NULL THEN char(2)||c2.id ELSE c2.$keyCol END"
        val keyOrUniqueFrom = "CASE WHEN c1.$keyCol IS NULL THEN char(2)||c1.id ELSE c1.$keyCol END"
        conn.createStatement().use { st ->
            st.executeQuery(
                """
                SELECT c2.id, c2.intermediary_name, c2.$nameCol AS name FROM classes c2
                WHERE c2.version_id = $toId
                  AND $keyOrUnique NOT IN (
                    SELECT c1.$keyCol FROM classes c1 WHERE c1.version_id = $fromId AND c1.$keyCol IS NOT NULL
                  )
                  $addedPackageSql $addedCandidateSql
                """.trimIndent()
            ).use { rs ->
                while (rs.next()) added += DiffEntryItem(
                    type = "class",
                    name = rs.getString("name"),
                    intermediary = rs.getString("intermediary_name"),
                )
            }
            st.executeQuery(
                """
                SELECT c1.id, c1.intermediary_name, c1.$nameCol AS name FROM classes c1
                WHERE c1.version_id = $fromId
                  AND $keyOrUniqueFrom NOT IN (
                    SELECT c2.$keyCol FROM classes c2 WHERE c2.version_id = $toId AND c2.$keyCol IS NOT NULL
                  )
                  $removedPackageSql $removedCandidateSql
                """.trimIndent()
            ).use { rs ->
                while (rs.next()) removed += DiffEntryItem(
                    type = "class",
                    name = rs.getString("name"),
                    intermediary = rs.getString("intermediary_name"),
                )
            }
            // keyCol == nameCol (unobfuscated) ⇒ a rename is undetectable; skip the scan.
            if (keyCol != nameCol) st.executeQuery(
                """
                SELECT c1.intermediary_name, c1.$nameCol AS old_name, c2.$nameCol AS new_name
                FROM classes c1
                JOIN classes c2 ON c1.$keyCol = c2.$keyCol
                WHERE c1.version_id = $fromId AND c2.version_id = $toId
                  AND c1.$keyCol IS NOT NULL
                  AND IFNULL(c1.$nameCol,'') != IFNULL(c2.$nameCol,'')
                                    $renamedPackageSql $renamedCandidateSql
                """.trimIndent()
            ).use { rs ->
                while (rs.next()) renamed += DiffEntryItem(
                    type = "class",
                    intermediary = rs.getString("intermediary_name"),
                    oldName = rs.getString("old_name"),
                    newName = rs.getString("new_name"),
                )
            }
            st.executeQuery(
                """
                WITH c2 AS MATERIALIZED (SELECT * FROM classes WHERE version_id = $toId)
                SELECT c2.intermediary_name, c2.$nameCol AS name, c1.access AS old_access, c2.access AS new_access
                FROM classes c1 JOIN c2 ON c2.$keyCol = c1.$keyCol
                WHERE c1.version_id = $fromId
                  AND c1.access & ${Access.COMPARED} != c2.access & ${Access.COMPARED}
                  $addedPackageSql $removedCandidateSql
                """.trimIndent()
            ).use { rs ->
                while (rs.next()) accessChange(
                    pairing, rs.getInt("old_access"), rs.getInt("new_access"),
                    DiffEntryItem(type = "class", name = rs.getString("name"), intermediary = rs.getString("intermediary_name")),
                )?.let(accessChanged::add)
            }
        }
        val classResult = TypedDiff(added, removed, renamed, accessChanged)
        return if (includeSynthetic) classResult else classResult.withoutSynthetic()
    }

    /**
     * Returns the column name that uniquely identifies a class/member across the two given
     * versions: `intermediary_name` (the indexed default) when both versions carry intermediary
     * mappings, `mojmap_name` when one of them does not (Mojang's unobfuscated releases have no
     * intermediary), or null when the two versions share no namespace and cannot be diffed.
     */
    private fun stableIdentityColumn(fromId: Int, toId: Int): String? {
        val rows = VersionTable.selectAll().where { VersionTable.id inList listOf(fromId, toId) }
            .associate { it[VersionTable.id].value to Pair(it[VersionTable.hasIntermediary], it[VersionTable.hasMojmap]) }
        val (fromIntermediary, fromMojmap) = rows[fromId] ?: Pair(false, false)
        val (toIntermediary, toMojmap) = rows[toId] ?: Pair(false, false)
        return when {
            fromIntermediary && toIntermediary -> "intermediary_name"
            fromMojmap && toMojmap -> "mojmap_name"
            else -> null
        }
    }

    /** How the classes and the members of two versions are matched. */
    private class Pairing(
        val fromId: Int,
        val toId: Int,
        /** The column of [stableIdentityColumn]. */
        val keyCol: String,
        /**
         * The mojmap class name of each official one, for a version whose `stable_desc` does not name
         * the classes as the other version does. That is the version with intermediary names, in a
         * pair where the other one has none.
         */
        val mojmapClassNames: Map<Int, Map<String, String>>,
        val fromObfuscated: Boolean,
        val toObfuscated: Boolean,
    )

    private fun pairing(fromId: Int, toId: Int): Pairing? {
        val keyCol = stableIdentityColumn(fromId, toId) ?: return null
        val withIntermediary = VersionTable.selectAll()
            .where { (VersionTable.id inList listOf(fromId, toId)) and (VersionTable.hasIntermediary eq true) }
            .map { it[VersionTable.id].value }
        val names = if (keyCol != MOJMAP_KEY) emptyMap() else withIntermediary.associateWith { id ->
            ClassTable.selectAll().where { ClassTable.versionId eq id }
                .mapNotNull { row -> row[ClassTable.mojmapName]?.let { (row[ClassTable.obfName] ?: it) to it } }.toMap()
        }
        return Pairing(fromId, toId, keyCol, names, isObfuscated(fromId), isObfuscated(toId))
    }

    /** Whether the official names are not the mojmap ones. A version without mojmap is obfuscated. */
    private fun isObfuscated(versionId: Int): Boolean = !ClassTable.selectAll()
        .where {
            (ClassTable.versionId eq versionId) and
                (ClassTable.mojmapName.isNull() or (ClassTable.obfName neq ClassTable.mojmapName))
        }
        .limit(1).empty()

    private fun fileChangeWithMemberCounts(
        path: String,
        pairing: Pairing?,
        fromId: Int,
        toId: Int,
        namespace: String,
        fromRow: ResultRow,
        toRow: ResultRow,
    ): FileChange {
        val className = path.removeSuffix(".java")
        val fromClassId = fromRow[SourceFileTable.classId]?.value ?: classIdByName(fromId, namespace, className)
        val toClassId = toRow[SourceFileTable.classId]?.value ?: classIdByName(toId, namespace, className)
        if (fromClassId == null || toClassId == null) return FileChange(path = path)

        val fromMethods = memberKeys(MethodTable, pairing, fromClassId)
        val toMethods = memberKeys(MethodTable, pairing, toClassId)
        val fromFields = memberKeys(FieldTable, pairing, fromClassId)
        val toFields = memberKeys(FieldTable, pairing, toClassId)
        return FileChange(
            path = path,
            methodsAdded = (toMethods - fromMethods).size,
            methodsRemoved = (fromMethods - toMethods).size,
            fieldsAdded = (toFields - fromFields).size,
            fieldsRemoved = (fromFields - toFields).size,
        )
    }

    private fun classIdByName(versionRowId: Int, namespace: String, className: String): Int? {
        val nameCol = classNameColumn(namespace)
        return ClassTable.selectAll()
            .where { (ClassTable.versionId eq versionRowId) and (nameCol eq className) }
            .singleOrNull()
            ?.get(ClassTable.id)
            ?.value
    }

    private fun memberKeys(cols: MemberTable, pairing: Pairing?, classId: Int): Set<String> =
        cols.selectAll().where { cols.classId eq classId }.mapTo(HashSet()) { memberKey(cols, pairing, it) }

    /** The identity of a member within its class, as [diffMembers] spells it in SQL. */
    private fun memberKey(cols: MemberTable, pairing: Pairing?, row: ResultRow): String {
        val classNames = pairing?.mojmapClassNames?.get(row[cols.versionId].value)
        val desc = if (classNames == null) row[cols.stableDesc] ?: row[cols.obfDesc]
        else row[cols.obfDesc]?.let { d -> Descriptors.mapTypes(d) { classNames[it] } }
        val intermediary = row[cols.intermediaryName].takeIf { pairing?.keyCol != MOJMAP_KEY }
        return "${intermediary ?: row[cols.mojmapName] ?: row[cols.obfName].orEmpty()}#${desc.orEmpty()}"
    }

    private fun diffMembers(
        table: String,
        pairing: Pairing,
        nameCol: String,
        kind: String,
        packageFilter: String?,
        candidateStableKeys: Set<String>?,
        includeSynthetic: Boolean = true,
    ): TypedDiff {
        val added = mutableListOf<DiffEntryItem>()
        val removed = mutableListOf<DiffEntryItem>()
        val renamed = mutableListOf<DiffEntryItem>()
        val addedPackageSql = packageCondition("c2", nameCol, packageFilter)
        val removedPackageSql = packageCondition("c1", nameCol, packageFilter)
        val renamedPackageSql = packageConditionEither("c1", "c2", nameCol, packageFilter)
        val fromId = pairing.fromId
        val toId = pairing.toId
        val keyCol = pairing.keyCol
        val accessChanged = mutableListOf<DiffEntryItem>()
        val conn = org.jetbrains.exposed.sql.transactions.TransactionManager.current().connection
            .connection as java.sql.Connection
        // `stable_desc` is the same descriptor in both versions. `obf_desc` covers a member without
        // one. The version with intermediary names spells `stable_desc` in them, so in a pair whose
        // other version has none, the descriptor is mapped to the mojmap class names here.
        for ((versionId, classNames) in pairing.mojmapClassNames) {
            Function.create(conn, "mojmap_desc_$versionId", object : Function() {
                override fun xFunc() = result(value_text(0)?.let { d -> Descriptors.mapTypes(d) { classNames[it] } })
            })
        }
        fun keyDesc(m: String): String {
            val versionId = if (m == "m1") fromId else toId
            return if (versionId in pairing.mojmapClassNames) "mojmap_desc_$versionId($m.obf_desc)" else stableMemberDesc("$m.")
        }
        // A member without an intermediary name is matched by its mojmap name, then by its official
        // one. Classes keep plain [keyCol]; only members fall back.
        fun memberKey(m: String) =
            if (keyCol == MOJMAP_KEY) "$m.mojmap_name" else stableMemberName("$m.")
        val addedCandidateSql = stableKeyCondition("c2", keyCol, candidateStableKeys)
        val removedCandidateSql = stableKeyCondition("c1", keyCol, candidateStableKeys)
        val renamedCandidateSql = stableKeyCondition("c1", keyCol, candidateStableKeys)
        // Member identity across versions = (owner class key, member key, member desc). Encoded as a
        // single string so added/removed reduce to a set difference instead of a self-join: with a
        // non-unique fallback key (mojmap_name+obf_desc on unobfuscated 26.x) a join explodes into a
        // many-to-many cartesian and took minutes. A NULL in any key part means "no stable identity",
        // so that row can never match — `keyOrUnique` gives it a per-row sentinel (always added/removed)
        // and `keyNotNull` drops it from the lookup set, exactly replicating SQL join NULL semantics.
        fun key(c: String, m: String) = "$c.$keyCol||char(1)||${memberKey(m)}||char(1)||${keyDesc(m)}"
        fun keyOrUnique(c: String, m: String) =
            "CASE WHEN ${memberKey(m)} IS NULL OR $c.$keyCol IS NULL OR ${keyDesc(m)} IS NULL " +
                "THEN char(2)||$m.id ELSE ${key(c, m)} END"
        fun keyNotNull(c: String, m: String) =
            "${memberKey(m)} IS NOT NULL AND $c.$keyCol IS NOT NULL AND ${keyDesc(m)} IS NOT NULL"
        conn.createStatement().use { st ->
            // Added = members in `to` whose (owner class, member, desc) identity is absent from `from`.
            st.executeQuery(
                """
                SELECT m2.intermediary_name, m2.$nameCol AS name,
                       c2.$nameCol AS owner, m2.intermediary_desc AS intermediary_desc
                FROM $table m2
                JOIN classes c2 ON c2.id = m2.class_id
                WHERE m2.version_id = $toId
                  AND ${keyOrUnique("c2", "m2")} NOT IN (
                    SELECT ${key("c1", "m1")} FROM $table m1 JOIN classes c1 ON c1.id = m1.class_id
                    WHERE m1.version_id = $fromId AND ${keyNotNull("c1", "m1")}
                  )
                  $addedPackageSql $addedCandidateSql
                """.trimIndent()
            ).use { rs ->
                while (rs.next()) added += DiffEntryItem(
                    type = kind,
                    name = rs.getString("name"),
                    intermediary = rs.getString("intermediary_name"),
                    owner = rs.getString("owner"),
                    intermediaryDescriptor = rs.getString("intermediary_desc"),
                )
            }
            st.executeQuery(
                """
                SELECT m1.intermediary_name, m1.$nameCol AS name,
                       c1.$nameCol AS owner, m1.intermediary_desc AS intermediary_desc
                FROM $table m1
                JOIN classes c1 ON c1.id = m1.class_id
                WHERE m1.version_id = $fromId
                  AND ${keyOrUnique("c1", "m1")} NOT IN (
                    SELECT ${key("c2", "m2")} FROM $table m2 JOIN classes c2 ON c2.id = m2.class_id
                    WHERE m2.version_id = $toId AND ${keyNotNull("c2", "m2")}
                  )
                  $removedPackageSql $removedCandidateSql
                """.trimIndent()
            ).use { rs ->
                while (rs.next()) removed += DiffEntryItem(
                    type = kind,
                    name = rs.getString("name"),
                    intermediary = rs.getString("intermediary_name"),
                    owner = rs.getString("owner"),
                    intermediaryDescriptor = rs.getString("intermediary_desc"),
                )
            }
            // A rename is "same stable key, different display name", and an access change is "same
            // stable key, different modifiers", so one walk over the matched pairs finds both.
            // The class pair drives the join, and `CROSS JOIN` pins that order: SQLite otherwise
            // starts from the member and pairs it by name across the whole version, which reads
            // every member row of both versions and took 50s where this takes 0.4s. The members
            // carry no `version_id` condition on purpose — a member belongs to the version of its
            // class, so the condition is redundant, and adding it moves the member lookup off
            // `${table}_class_id` and onto `${table}_version_id`, back to the 50s plan.
            // A rename needs a name on both sides. Comparing them as `IFNULL(name,'')` instead read
            // a constructor as renamed on the pair of versions where yarn started naming it, from
            // nothing to `<init>`, 98 times on one pair.
            val renamedSql = "m1.$nameCol IS NOT NULL AND m2.$nameCol IS NOT NULL AND m1.$nameCol != m2.$nameCol"
            st.executeQuery(
                """
                WITH c2 AS MATERIALIZED (SELECT * FROM classes WHERE version_id = $toId)
                SELECT m1.intermediary_name,
                       m1.$nameCol AS old_name,
                       m2.$nameCol AS new_name,
                       c2.$nameCol AS owner,
                       m2.intermediary_desc AS intermediary_desc,
                       $renamedSql AS is_renamed, m1.access AS old_access, m2.access AS new_access
                FROM classes c1
                CROSS JOIN c2 ON c2.$keyCol = c1.$keyCol
                CROSS JOIN $table m1 ON m1.class_id = c1.id
                CROSS JOIN $table m2 ON m2.class_id = c2.id
                    AND ${memberKey("m2")} = ${memberKey("m1")} AND ${keyDesc("m2")} = ${keyDesc("m1")}
                WHERE c1.version_id = $fromId
                  AND c1.$keyCol IS NOT NULL
                  AND ($renamedSql OR m1.access & ${Access.COMPARED} != m2.access & ${Access.COMPARED})
                  $renamedPackageSql $renamedCandidateSql
                """.trimIndent()
            ).use { rs ->
                while (rs.next()) {
                    val member = DiffEntryItem(
                        type = kind,
                        intermediary = rs.getString("intermediary_name"),
                        owner = rs.getString("owner"),
                        intermediaryDescriptor = rs.getString("intermediary_desc"),
                    )
                    val newName = rs.getString("new_name")
                    if (rs.getBoolean("is_renamed")) renamed += member.copy(oldName = rs.getString("old_name"), newName = newName)
                    val oldAccess = rs.getInt("old_access").takeUnless { rs.wasNull() }
                    val newAccess = rs.getInt("new_access").takeUnless { rs.wasNull() }
                    accessChange(pairing, oldAccess, newAccess, member.copy(name = newName))?.let(accessChanged::add)
                }
            }
        }
        val memberResult = TypedDiff(added, removed, renamed, accessChanged)
        return if (includeSynthetic) memberResult else memberResult.withoutSynthetic()
    }

    /**
     * `AND` clause keeping only classes under [packageFilter], in the namespace the caller asked
     * about. The indexed `package_path` cannot serve this: it is cut from the yarn name, so a
     * mojmap package matched nothing and the whole diff came back empty. The class name column of
     * the namespace carries the package the caller means, and the trailing slash keeps a class name
     * from passing as a package of the same spelling.
     */
    private fun packageCondition(alias: String, nameCol: String, packageFilter: String?): String {
        val prefix = packagePrefix(packageFilter) ?: return ""
        return "AND $alias.$nameCol LIKE '$prefix'"
    }

    private fun packageConditionEither(leftAlias: String, rightAlias: String, nameCol: String, packageFilter: String?): String {
        val prefix = packagePrefix(packageFilter) ?: return ""
        return "AND ($leftAlias.$nameCol LIKE '$prefix' OR $rightAlias.$nameCol LIKE '$prefix')"
    }

    private fun packagePrefix(packageFilter: String?): String? {
        if (packageFilter.isNullOrBlank()) return null
        return packageFilter.trimEnd('/').replace("'", "''") + "/%"
    }

    private fun stableKeyCondition(alias: String, keyCol: String, candidateStableKeys: Set<String>?): String {
        if (candidateStableKeys == null) return ""
        if (candidateStableKeys.isEmpty()) return "AND 1=0"
        val inList = candidateStableKeys.joinToString(",") { sqlStringLiteral(it) }
        return "AND $alias.$keyCol IN ($inList)"
    }

    private fun sqlStringLiteral(value: String): String = "'" + value.replace("'", "''") + "'"

    private companion object {
        /** The key column of a pair in which one version has no intermediary names. */
        const val MOJMAP_KEY = "mojmap_name"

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
