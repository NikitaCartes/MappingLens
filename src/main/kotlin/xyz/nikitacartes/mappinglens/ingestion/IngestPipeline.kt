package xyz.nikitacartes.mappinglens.ingestion

import xyz.nikitacartes.mappinglens.config.AppConfig
import xyz.nikitacartes.mappinglens.data.GitCraftStore
import xyz.nikitacartes.mappinglens.db.DeclarationIndexStore
import xyz.nikitacartes.mappinglens.db.JarStamps
import xyz.nikitacartes.mappinglens.db.ReferenceIndexStore
import xyz.nikitacartes.mappinglens.db.SearchIndex
import xyz.nikitacartes.mappinglens.db.SourceSearchStore
import xyz.nikitacartes.mappinglens.service.ReferenceService
import xyz.nikitacartes.mappinglens.db.tables.*
import org.jetbrains.exposed.sql.*
import org.jetbrains.exposed.sql.SqlExpressionBuilder.eq
import org.jetbrains.exposed.sql.statements.UpdateBuilder
import org.jetbrains.exposed.sql.transactions.TransactionManager
import org.jetbrains.exposed.sql.transactions.transaction
import org.slf4j.LoggerFactory
import java.nio.file.Path
import java.nio.file.Paths
import java.time.Instant
import java.util.concurrent.Callable
import java.util.concurrent.CompletableFuture
import java.util.concurrent.Executors
import java.util.concurrent.Future
import xyz.nikitacartes.mappinglens.service.Descriptors

/**
 * Offline indexer: enumerates versions from the [GitCraftStore], joins their mappings by obfuscated
 * name and writes the read-only SQLite index (versions + classes/methods/fields + FTS5). This is the
 * single writer of the index; the server only ever reads it. Re-running is idempotent (per-version
 * replace), so it can simply be re-run when the GitCraft data is refreshed.
 */
class IngestPipeline(private val config: AppConfig) {
    private val log = LoggerFactory.getLogger(IngestPipeline::class.java)

    private val store = GitCraftStore(
        artifactStore = Paths.get(config.sources.artifactStore),
        intermediaryMappingsDir = Paths.get(config.sources.intermediaryMappings),
        unobfuscatedIntermediaryDir = config.sources.unobfuscatedIntermediaryMappings
            .takeIf { it.isNotBlank() }?.let { Paths.get(it) },
        mappings = config.mappings,
    )

    /**
     * [only] restricts the run to the given version ids, overriding `indexing.initial-versions`.
     * [references] is the scope of the prebuilt reverse-reference index: `releases`, `all` or `none`.
     * [declarations] is the same choice for the prebuilt declaration index.
     *
     * Returns the versions that failed. One bad version does not stop the run, so the caller has to
     * look at the result to know that the index is not complete.
     */
    fun run(
        force: Boolean = false,
        only: List<String> = emptyList(),
        references: String = "releases",
        declarations: String = "all",
    ): List<String> {
        val allSorted = store.versionIds()
        val rankOf = allSorted.withIndex().associate { (i, v) -> v to i }
        val filterList = (only.takeIf { it.isNotEmpty() } ?: config.initialVersions)
            .takeIf { it.isNotEmpty() }?.toSet()
        filterList?.minus(allSorted.toSet())?.takeIf { it.isNotEmpty() }
            ?.let { log.warn("Requested versions are not in the store: {}", it.joinToString()) }
        var targets = allSorted.filter { filterList == null || it in filterList }

        if (config.onlyReleases) {
            val before = targets.size
            targets = targets.filter(::isStableRelease)
            if (before != targets.size) log.info("Skipping {} versions that are not stable releases", before - targets.size)
        }

        if (!force) {
            // Resume: skip the versions that were read from the files the store holds now. A version
            // whose run did not finish has no recorded inputs, and neither has one that an earlier
            // release indexed. Re-run with -force to rebuild everything.
            val indexed = transaction {
                VersionTable.selectAll().associate { it[VersionTable.versionId] to it[VersionTable.inputs]?.lines().orEmpty().toSet() }
            }
            val before = targets.size
            targets = targets.filter { version -> indexed[version]?.containsAll(store.inputs(version)) != true }
            if (before != targets.size) log.info("Skipping {} already-indexed versions", before - targets.size)
        }

        log.info("Indexing {} of {} versions", targets.size, allSorted.size)

        val known = allSorted.toSet()
        val failed = mutableListOf<String>()
        SearchIndex.openWritable(config.databasePath).use { search ->
            SourceSearchStore.openWritable(config.databasePath).use { sources ->
                readAhead(targets, ::read) { version, data ->
                    try {
                        ingestVersion(version, data.getOrThrow(), rankOf[version], variantBase(version, known), search, sources)
                    } catch (e: Exception) {
                        search.rollback()
                        sources.rollback()
                        log.error("Failed to index version {}: {}", version, e.message, e)
                        failed += version
                    }
                }
            }
            backfillSearchIndex(search)
        }

        syncSortIndex(rankOf)
        val forced = if (force) targets.toSet() else emptySet()
        val declarationStamps = buildDeclarationIndex(declarations, forced)
        buildReferenceIndex(references, forced, declarationStamps)
        return failed
    }

    /**
     * Reads [items] on other threads and hands each result to [use] in the order of the list. No more
     * than [READERS] results wait, because one of them can hold every source file of a version.
     */
    private fun <T, R> readAhead(items: List<T>, read: (T) -> R, use: (T, Result<R>) -> Unit) {
        val pool = Executors.newFixedThreadPool(READERS)
        try {
            val waiting = ArrayDeque<Future<Result<R>>>()
            val rest = items.iterator()
            for (item in items) {
                while (waiting.size < READERS && rest.hasNext()) {
                    val next = rest.next()
                    waiting += pool.submit(Callable { runCatching { read(next) } })
                }
                use(item, waiting.removeFirst().get())
            }
        } finally {
            pool.shutdownNow()
        }
    }

    /** Runs [side] on another thread next to [main], and waits for it even when [main] fails. */
    private fun <T> alongside(side: () -> Unit, main: () -> T): T {
        val future = CompletableFuture.runAsync(side)
        val result = try {
            main()
        } finally {
            future.handle { _, _ -> }.join()
        }
        future.join()
        return result
    }

    /**
     * The (version, namespace) pairs a prebuilt index has to read again, each with its named jar: the
     * ones it does not hold, the ones whose jar is no longer the one it was built from, and the ones
     * of the [forced] versions. A pair the file already holds stays in step with its jar in every
     * [scope], because the server reads what is there.
     */
    private fun stalePairs(
        versions: List<Pair<String, String>>,
        scope: String,
        forced: Set<String>,
        stamps: Map<Pair<String, String>, String?>,
    ): List<Pair<Pair<String, String>, Path>> = versions
        .flatMap { (version, releaseType) -> config.mappings.map { (version to it) to releaseType } }
        .filter { (pair, releaseType) -> scope == "all" || releaseType == "release" || pair in stamps }
        .mapNotNull { (pair, _) -> config.sources.remappedJar(pair.first, pair.second)?.let { pair to it } }
        .filter { (pair, jar) -> pair.first in forced || stamps[pair] != JarStamps.of(jar) }

    /**
     * Builds the prebuilt declaration index of every version in scope that has none, so the server
     * answers "does this member still exist" and "what extends this class" from a row instead of
     * scanning the whole named jar.
     *
     * All versions by default, where the reference index takes releases only: a (version, namespace)
     * costs 4.2 MB here against the ~200 MB it costs there, so all 526 versions in both namespaces
     * cost 4.3 GB and 7 minutes. Variants are included — a direct lookup by id answers for them, so
     * they are asked about like any other version. A pair is skipped while its jar stays the one it
     * was built from.
     *
     * Returns the stamps the file ends with, which tell [buildReferenceIndex] about a pair that was
     * built before the stamps existed. Such a pair is compared with its jar here. The scan costs about
     * 0.3s where a rebuild of both indexes costs a second, and a pair that agrees is only stamped.
     */
    private fun buildDeclarationIndex(scope: String, forced: Set<String>): Map<Pair<String, String>, String?> {
        if (scope == "none") return emptyMap()
        val versions = transaction {
            VersionTable.selectAll().map { it[VersionTable.versionId] to it[VersionTable.releaseType] }
        }
        return DeclarationIndexStore.openWritable(config.databasePath).use { conn ->
            val stamps = JarStamps.read(conn, JarStamps.DECLARATIONS)
            val todo = stalePairs(versions, scope, forced, stamps)
            if (todo.isEmpty()) return stamps
            log.info("Reading the declarations of {} version/namespace pairs", todo.size)
            val started = System.currentTimeMillis()
            var built = 0
            readAhead(todo, { (_, jar) -> DeclarationIndexStore.scan(jar.toFile()) }) { (pair, jar), scan ->
                val (version, namespace) = pair
                val classes = scan.getOrThrow()
                val unstamped = pair in stamps && stamps[pair] == null
                if (!unstamped || !DeclarationIndexStore.holds(conn, version, namespace, classes)) {
                    // The references came from the same old jar. They are unmarked first, so a run that
                    // stops between the two files does not leave them looking current.
                    if (unstamped) ReferenceIndexStore.forget(config.databasePath, version, namespace)
                    DeclarationIndexStore.write(conn, version, namespace, classes)
                    built++
                    log.debug("  declarations of {} ({}) built", version, namespace)
                }
                JarStamps.write(conn, JarStamps.DECLARATIONS, version, namespace, JarStamps.of(jar))
                conn.commit()
            }
            log.info("Built {} of {} pairs in {}s", built, todo.size, (System.currentTimeMillis() - started) / 1000)
            JarStamps.read(conn, JarStamps.DECLARATIONS)
        }
    }

    /**
     * Builds the prebuilt reverse-reference index of every version in scope that has none, so the
     * server answers "who calls this" from a row instead of scanning the whole named jar.
     *
     * Releases by default. All 515 versions would cost 10.3 GB and 11 minutes where the 47 releases
     * cost 0.96 GB and a minute, and a version outside the file still answers, by the scan. A
     * (version, namespace) pair is skipped while its jar stays the one it was built from. A pair built
     * before the stamps is current when [declarationStamps] says that its declarations are.
     */
    private fun buildReferenceIndex(
        scope: String,
        forced: Set<String>,
        declarationStamps: Map<Pair<String, String>, String?>,
    ) {
        if (scope == "none") return
        val versions = transaction {
            VersionTable.selectAll()
                .where { VersionTable.variantOf.isNull() }
                .map { it[VersionTable.versionId] to it[VersionTable.releaseType] }
        }
        ReferenceIndexStore.openWritable(config.databasePath).use { conn ->
            val stamps = JarStamps.read(conn, JarStamps.REFERENCES)
            val todo = stalePairs(versions, scope, forced, stamps)
            if (todo.isEmpty()) return
            log.info("Reading the references of {} version/namespace pairs", todo.size)
            val started = System.currentTimeMillis()
            var built = 0
            readAhead(todo, { (pair, jar) ->
                val stamp = JarStamps.of(jar)
                val current = pair.first !in forced && pair in stamps && stamps[pair] == null && declarationStamps[pair] == stamp
                stamp to if (current) null else ReferenceService.scanJar(jar.toFile())
            }) { (pair, _), scan ->
                val (version, namespace) = pair
                val (stamp, index) = scan.getOrThrow()
                if (index != null) {
                    ReferenceIndexStore.write(conn, version, namespace, index)
                    built++
                    log.debug("  references of {} ({}) built", version, namespace)
                }
                JarStamps.write(conn, JarStamps.REFERENCES, version, namespace, stamp)
                conn.commit()
            }
            log.info("Built {} of {} pairs in {}s", built, todo.size, (System.currentTimeMillis() - started) / 1000)
        }
    }

    /**
     * Builds the search table of every indexed version that has none. The names are read back out of
     * the index, so an index built before the search index moved to a file of its own is filled in
     * minutes instead of being re-read from the GitCraft store. It also repairs a version whose run
     * failed between writing its rows and writing its names, which are separate files and so are
     * written in separate transactions.
     */
    private fun backfillSearchIndex(search: java.sql.Connection) {
        val built = search.createStatement().use { st ->
            st.executeQuery("SELECT name FROM sqlite_master WHERE type='table' AND name LIKE 'search\\_v%' ESCAPE '\\'")
                .use { rs -> buildSet { while (rs.next()) add(rs.getString(1)) } }
        }
        val missing = transaction {
            VersionTable.selectAll()
                .map { it[VersionTable.id].value to it[VersionTable.versionId] }
                .filter { SearchIndex.table(it.first) !in built }
        }
        if (missing.isEmpty()) return
        log.info("Building the search index of {} versions from the index itself", missing.size)
        val started = System.currentTimeMillis()
        var rows = 0L
        missing.forEach { (versionRowId, version) ->
            SearchIndex.createTable(search, versionRowId)
            rows += transaction {
                val conn = TransactionManager.current().connection.connection as java.sql.Connection
                var n = 0L
                SearchIndex.insertStatement(search, versionRowId).use { ps ->
                    n += copyClasses(conn, ps, versionRowId)
                    n += copyMembers(conn, ps, versionRowId, "method")
                    n += copyMembers(conn, ps, versionRowId, "field")
                    ps.executeBatch()
                }
                n
            }
            search.commit()
            search.createStatement().use { st ->
                val table = SearchIndex.table(versionRowId)
                st.execute("INSERT INTO $table($table) VALUES('optimize');")
            }
            log.debug("  search index of {} built", version)
        }
        log.info("Built {} rows in {}s", rows, (System.currentTimeMillis() - started) / 1000)
    }

    private fun copyClasses(conn: java.sql.Connection, ps: java.sql.PreparedStatement, versionRowId: Int): Long {
        var n = 0L
        conn.prepareStatement(
            "SELECT id, yarn_name, mojmap_name, intermediary_name, obf_name, simple_name " +
                "FROM classes WHERE version_id = ?"
        ).use { q ->
            q.setInt(1, versionRowId)
            q.executeQuery().use { rs ->
                while (rs.next()) {
                    SearchIndex.addRow(
                        ps, "class", rs.getInt(1),
                        SearchIndex.Names(rs.getString(2), rs.getString(3), rs.getString(4), rs.getString(5), rs.getString(6)),
                    )
                    n++
                }
            }
        }
        return n
    }

    /** Member names are indexed qualified by their class, exactly as [insertMemberFtsBatch] writes them. */
    private fun copyMembers(
        conn: java.sql.Connection,
        ps: java.sql.PreparedStatement,
        versionRowId: Int,
        elementType: String,
    ): Long {
        var n = 0L
        val intermediary =
            if (elementType == "method") "CASE WHEN m.overrides THEN NULL ELSE m.intermediary_name END" else "m.intermediary_name"
        conn.prepareStatement(
            "SELECT m.id, m.yarn_name, m.mojmap_name, $intermediary, m.obf_name, m.simple_name, " +
                "c.yarn_name, c.mojmap_name, c.intermediary_name " +
                "FROM ${elementType}s m JOIN classes c ON c.id = m.class_id WHERE m.version_id = ?"
        ).use { q ->
            q.setInt(1, versionRowId)
            q.executeQuery().use { rs ->
                while (rs.next()) {
                    fun qualified(member: Int, owner: Int): String? {
                        val m = rs.getString(member) ?: return null
                        val o = rs.getString(owner) ?: return m
                        return "$o#$m"
                    }
                    SearchIndex.addRow(
                        ps, elementType, rs.getInt(1),
                        SearchIndex.Names(
                            yarn = qualified(2, 7),
                            mojmap = qualified(3, 8),
                            intermediary = qualified(4, 9),
                            obf = rs.getString(5),
                            simple = rs.getString(6),
                        ),
                    )
                    n++
                }
            }
        }
        return n
    }

    /**
     * Rewrites the sort index of every version row. A version the store gains in the middle of the
     * order shifts the rank of every version after it, and the loop above writes the rank of the
     * versions it ingested alone, so a plain run repairs the whole column here rather than leaving
     * the order stale until a forced rebuild of all versions.
     */
    private fun syncSortIndex(rankOf: Map<String, Int>) = transaction {
        var changed = 0
        VersionTable.selectAll().forEach { row ->
            val rank = rankOf[row[VersionTable.versionId]]
            if (row[VersionTable.sortIndex] != rank) {
                VersionTable.update({ VersionTable.id eq row[VersionTable.id] }) { it[sortIndex] = rank }
                changed++
            }
        }
        if (changed > 0) log.info("Refreshed the sort index of {} versions", changed)
    }

    /**
     * True for the versions `indexing.only-releases` keeps. Mojang's own release type decides, so
     * everything it types as a snapshot goes with the snapshots: pre-releases, release candidates,
     * April Fools versions and the combat snapshots. A `_unobfuscated` variant duplicates a build
     * that is indexed under its own id, and it inherits that build's release type, so the suffix
     * drops it rather than the type. This is what GitCraft's `--only-stable` selects, apart from the
     * `_unobfuscated` variants, which GitCraft types as `unobfuscated` rather than as a snapshot.
     */
    internal fun isStableRelease(version: String): Boolean =
        !version.endsWith("_unobfuscated") &&
            (store.catalog.get(version)?.releaseType ?: classifyReleaseType(version)) == "release"

    /**
     * The version [version] re-indexes, or null when it stands on its own. GitCraft derives
     * `<id>_unobfuscated` from Mojang's pre-deobfuscated jar for a build it also indexes normally,
     * so the two describe one build. The suffix alone does not make a variant: the base id has to be
     * indexed as well, otherwise the unobfuscated jar is that build's only record.
     */
    private fun variantBase(version: String, known: Set<String>): String? =
        version.removeSuffix("_unobfuscated").takeIf { it != version && it in known }

    /** What the files of one version hold. Reading them needs no database, so it runs ahead of the writes. */
    private class VersionData(
        val src: GitCraftStore.VersionSources,
        val inputs: Set<String>,
        val classes: List<UnifiedClassEntry>,
        val game: GitCraftStore.GameInfo?,
        /** The source files of each namespace, or null where the scan failed. */
        val sources: Map<String, List<SourceFileInfo>?>,
    )

    private fun read(version: String): VersionData {
        val src = store.resolve(version)
        // Listed before they are read, so a file that lands in between counts as new next time.
        val inputs = store.inputs(version)
        if (!src.hasAny) return VersionData(src, inputs, emptyList(), null, emptyMap())
        return VersionData(src, inputs, store.parseUnified(version), store.gameInfo(version), readSources(version))
    }

    private fun ingestVersion(
        version: String,
        data: VersionData,
        sortRank: Int?,
        variantBase: String?,
        search: java.sql.Connection,
        sources: java.sql.Connection,
    ) {
        val src = data.src
        if (!src.hasAny) {
            log.warn("Skipping {} (no resolvable mappings)", version)
            return
        }

        log.info("Indexing {}", version)
        val unified = data.classes
        log.info("  unified classes: {}", unified.size)

        val meta = src.meta
        val now = Instant.now().toString()
        val classifiedType = meta?.releaseType ?: classifyReleaseType(version)
        val release = meta?.releaseTime
        val game = data.game

        val existingId = transaction {
            VersionTable.selectAll().where { VersionTable.versionId eq version }
                .singleOrNull()?.get(VersionTable.id)?.value
        }

        // Recorded on the version row so /versions reads them instead of counting the rows itself.
        val classes = unified.size.toLong()
        val methods = unified.sumOf { it.methods.size }.toLong()
        val fields = unified.sumOf { it.fields.size }.toLong()

        fun describe(row: UpdateBuilder<*>) {
            row[VersionTable.releaseType] = classifiedType
            row[VersionTable.releaseTime] = release
            row[VersionTable.protocolVersion] = game?.protocolVersion
            row[VersionTable.dataVersion] = game?.dataVersion
            row[VersionTable.resourcePackVersion] = game?.resourcePackVersion
            row[VersionTable.dataPackVersion] = game?.dataPackVersion
            row[VersionTable.javaVersion] = game?.javaVersion
            row[VersionTable.indexedAt] = now
            row[VersionTable.sortIndex] = sortRank
            row[VersionTable.hasYarn] = src.hasYarn
            row[VersionTable.hasMojmap] = src.hasMojmap
            row[VersionTable.hasIntermediary] = src.hasIntermediaryNames
            row[VersionTable.variantOf] = variantBase
            row[VersionTable.classCount] = classes
            row[VersionTable.methodCount] = methods
            row[VersionTable.fieldCount] = fields
            row[VersionTable.inputs] = null
        }

        // The names and the sources are files of their own, so each has a thread to write it.
        alongside({ data.sources.forEach { (namespace, files) -> if (files != null) SourceSearchStore.add(sources, namespace, files) } }) {
            val (versionRowId, classIds) = transaction {
                // Replace existing data (idempotent re-index)
                val versionRowId = if (existingId != null) {
                    MethodTable.deleteWhere { MethodTable.versionId eq existingId }
                    FieldTable.deleteWhere { FieldTable.versionId eq existingId }
                    ClassTable.deleteWhere { ClassTable.versionId eq existingId }
                    SourceFileTable.deleteWhere { SourceFileTable.versionId eq existingId }
                    VersionTable.update({ VersionTable.id eq existingId }) { describe(it) }
                    existingId
                } else {
                    VersionTable.insertAndGetId {
                        it[versionId] = version
                        describe(it)
                    }.value
                }

                // The names go to the search index, which is a file of its own, so writing them is not
                // part of this transaction. A version that fails part-way through leaves a search table
                // that does not match its rows; re-indexing that version drops and rebuilds the table.
                SearchIndex.createTable(search, versionRowId)

                // Insert classes (and capture generated ids in order)
                val classIds = ArrayList<Int>(unified.size)
                // Batch insert classes
                ClassTable.batchInsert(unified, shouldReturnGeneratedValues = true) { cls ->
                    this[ClassTable.versionId] = versionRowId
                    this[ClassTable.obfName] = cls.obfName
                    this[ClassTable.intermediaryName] = cls.intermediaryName
                    this[ClassTable.yarnName] = cls.yarnName
                    this[ClassTable.mojmapName] = cls.mojmapName
                    this[ClassTable.presence] = cls.presence
                    this[ClassTable.access] = cls.access
                    val nameForPath = cls.yarnName ?: cls.mojmapName ?: cls.intermediaryName
                    this[ClassTable.packagePath] = Names.packagePath(nameForPath)
                    this[ClassTable.simpleName] = Names.simpleName(nameForPath)
                }.forEach { classIds += it[ClassTable.id].value }

                // Class identity by official name, the same choice the member names make: intermediary
                // first, mojmap where a version carries none. [stableDesc] is built through this map.
                val stableClassName = HashMap<String, String>(unified.size)
                unified.forEach { cls ->
                    val obf = cls.obfName ?: return@forEach
                    val stable = cls.intermediaryName ?: cls.mojmapName ?: return@forEach
                    stableClassName[obf] = stable
                }
                fun stableDesc(obfDesc: String?): String? =
                    obfDesc?.let { desc -> Descriptors.mapTypes(desc) { stableClassName[it] } }

                val conn = TransactionManager.current().connection.connection as java.sql.Connection
                val methods = memberRows(conn, "methods", unified, classIds) { it.methods }
                val fields = memberRows(conn, "fields", unified, classIds) { it.fields }
                // FTS5 writes a segment each time a row id is lower than the one before, so each kind
                // goes to the search table as a whole.
                alongside({
                    insertClassFtsBatch(search, versionRowId, unified, classIds)
                    insertMemberFtsBatch(search, versionRowId, methods, "method")
                    insertMemberFtsBatch(search, versionRowId, fields, "field")
                }) {
                    insertMembers(conn, "methods", versionRowId, methods, ::stableDesc)
                    insertMembers(conn, "fields", versionRowId, fields, ::stableDesc)
                }
                versionRowId to classIds
            }

            search.commit()

            // Source files outside the heavy mapping transaction
            insertSourceFiles(version, versionRowId, data, classIds)
        }
        if (data.sources.values.none { it == null }) {
            transaction {
                VersionTable.update({ VersionTable.versionId eq version }) { it[inputs] = data.inputs.joinToString("\n") }
            }
        }
        log.info("Done indexing {}", version)
    }

    /** A member with the row ids of itself and of its class. */
    private class MemberRow(val id: Int, val classId: Int, val owner: UnifiedClassEntry, val member: UnifiedMemberEntry)

    /**
     * The methods or the fields of a version, each with the row id that it is going to have. The ids
     * are given here and not by SQLite, so that the rows and the names can be written at the same time.
     */
    private fun memberRows(
        conn: java.sql.Connection,
        table: String,
        classes: List<UnifiedClassEntry>,
        classIds: List<Int>,
        members: (UnifiedClassEntry) -> List<UnifiedMemberEntry>,
    ): List<MemberRow> {
        // The last id that the table ever had, so an id is not used a second time.
        var id = conn.createStatement().use { st ->
            st.executeQuery("SELECT IFNULL(MAX(seq), 0) FROM sqlite_sequence WHERE name = '$table'").use { it.next(); it.getInt(1) }
        }
        return classes.flatMapIndexed { idx, cls -> members(cls).map { MemberRow(++id, classIds[idx], cls, it) } }
    }

    /** One statement serves all [rows]. A batch of Exposed prepares one for each class. */
    private fun insertMembers(
        conn: java.sql.Connection,
        table: String,
        versionRowId: Int,
        rows: List<MemberRow>,
        stableDesc: (String?) -> String?,
    ) {
        val isMethod = table == "methods"
        conn.prepareStatement(
            "INSERT INTO $table(id, class_id, version_id, obf_name, obf_desc, intermediary_name, intermediary_desc, stable_desc, " +
                "yarn_name, mojmap_name, simple_name, access${if (isMethod) ", overrides" else ""}) " +
                "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?${if (isMethod) ", ?" else ""})"
        ).use { ps ->
            for (row in rows) {
                val m = row.member
                ps.setInt(1, row.id)
                ps.setInt(2, row.classId)
                ps.setInt(3, versionRowId)
                ps.setString(4, m.obfName)
                ps.setString(5, m.obfDesc)
                ps.setString(6, m.intermediaryName)
                ps.setString(7, m.intermediaryDesc)
                ps.setString(8, stableDesc(m.obfDesc))
                ps.setString(9, m.yarnName)
                ps.setString(10, m.mojmapName)
                ps.setString(11, m.yarnName ?: m.mojmapName ?: m.intermediaryName)
                ps.setObject(12, m.access)
                if (isMethod) ps.setObject(13, if (m.overrides) 1 else null)
                ps.addBatch()
            }
            ps.executeBatch()
        }
    }

    private fun insertClassFtsBatch(
        search: java.sql.Connection,
        versionRowId: Int,
        classes: List<UnifiedClassEntry>,
        classIds: List<Int>,
    ) = SearchIndex.insertRows(search, versionRowId, "class", classIds) { idx ->
        val c = classes[idx]
        SearchIndex.Names(
            yarn = c.yarnName,
            mojmap = c.mojmapName,
            intermediary = c.intermediaryName,
            obf = c.obfName,
            simple = Names.simpleName(c.yarnName ?: c.mojmapName ?: c.intermediaryName),
        )
    }

    /**
     * Method and field rows differ only in [elementType], so one insert serves both. An override is
     * not listed under its intermediary name, because a search for `method_5773` asks for the
     * declaration and not for the hundreds of classes that override it.
     */
    private fun insertMemberFtsBatch(
        search: java.sql.Connection,
        versionRowId: Int,
        rows: List<MemberRow>,
        elementType: String,
    ) = SearchIndex.insertRows(search, versionRowId, elementType, rows.map { it.id }) { idx ->
        val cls = rows[idx].owner
        val m = rows[idx].member
        SearchIndex.Names(
            yarn = if (m.yarnName != null && cls.yarnName != null) "${cls.yarnName}#${m.yarnName}" else m.yarnName,
            mojmap = if (m.mojmapName != null && cls.mojmapName != null) "${cls.mojmapName}#${m.mojmapName}" else m.mojmapName,
            intermediary = when {
                m.overrides -> null
                m.intermediaryName != null && cls.intermediaryName != null -> "${cls.intermediaryName}#${m.intermediaryName}"
                else -> m.intermediaryName
            },
            obf = m.obfName,
            simple = m.yarnName ?: m.mojmapName ?: m.intermediaryName,
        )
    }

    /** The source files of each namespace. A scan that failed gives null, so that the next run reads the version again. */
    private fun readSources(versionId: String): Map<String, List<SourceFileInfo>?> = listOf(
        "yarn" to config.sources.yarnRepo,
        "mojmap" to config.sources.mojmapRepo,
    ).filter { (mappingType, _) -> mappingType in config.mappings }.associate { (mappingType, root) ->
        mappingType to try {
            val sourceJar = store.decompiledJar(versionId, mappingType)
            if (sourceJar != null) SourceScanner.scanJar(sourceJar) else SourceScanner(Paths.get(root)).scan(versionId)
        } catch (e: Exception) {
            log.warn("Source scan failed for {} at {}: {}", mappingType, root, e.message)
            null
        }
    }

    private fun insertSourceFiles(versionId: String, versionRowId: Int, data: VersionData, classIds: List<Int>) {
        for ((mappingType, files) in data.sources) {
            if (files.isNullOrEmpty()) continue
            val classIdsByName = data.classes.withIndex()
                .associate { (idx, cls) -> (if (mappingType == "mojmap") cls.mojmapName else cls.yarnName) to classIds[idx] }
            transaction {
                files.chunked(2000).forEach { chunk ->
                    SourceFileTable.batchInsert(chunk, ignore = true, shouldReturnGeneratedValues = false) { sf ->
                        this[SourceFileTable.versionId] = versionRowId
                        this[SourceFileTable.mappingType] = mappingType
                        classIdsByName[sf.classFqn]?.let { this[SourceFileTable.classId] = it }
                        this[SourceFileTable.relativePath] = sf.relativePath
                        this[SourceFileTable.contentHash] = sf.contentHash
                    }
                }
            }
            log.info("Indexed {} source files ({}) for {}", files.size, mappingType, versionId)
        }
    }

    private fun classifyReleaseType(versionId: String): String {
        return when {
            versionId.contains("rc", ignoreCase = true) -> "release-candidate"
            versionId.contains("pre", ignoreCase = true) -> "pre-release"
            Regex("\\d+w\\d+[a-z]?").matches(versionId) -> "snapshot"
            Regex("\\d+\\.\\d+(\\.\\d+)?").matches(versionId) -> "release"
            else -> "snapshot"
        }
    }

    private companion object {
        /** The threads that read ahead. Each holds the data of one version in memory, so there are few. */
        val READERS = minOf(4, Runtime.getRuntime().availableProcessors())
    }
}
