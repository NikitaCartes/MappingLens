package xyz.nikitacartes.mappinglens.service

import xyz.nikitacartes.mappinglens.db.tables.ClassTable
import xyz.nikitacartes.mappinglens.db.tables.FieldTable
import xyz.nikitacartes.mappinglens.db.tables.MethodTable
import xyz.nikitacartes.mappinglens.db.tables.VersionTable
import xyz.nikitacartes.mappinglens.model.ClassEntry
import xyz.nikitacartes.mappinglens.model.ClassListResponse
import xyz.nikitacartes.mappinglens.model.HealthResponse
import xyz.nikitacartes.mappinglens.model.VersionInfo
import xyz.nikitacartes.mappinglens.model.VersionListResponse
import org.jetbrains.exposed.dao.id.EntityID
import org.jetbrains.exposed.sql.*
import org.jetbrains.exposed.sql.SqlExpressionBuilder.eq
import org.jetbrains.exposed.sql.transactions.transaction

class VersionService(private val db: Database) {

    // The indexer records each version's row counts on the version row, so the catalog is one scan
    // of the ~500-row versions table. An index built before those columns leaves them null, and such
    // rows fall back to three grouped COUNTs over ~51M index rows (~1.6s warm / ~6.5s cold). The
    // index is immutable for the server's lifetime (read-only, sole writer is the offline indexer),
    // so memoize that fallback: only the first request pays it. ponytail: a benign double-compute
    // under a startup race is fine (idempotent over immutable data); no lock needed.
    @Volatile
    private var countsCache: VersionCounts? = null

    private data class VersionCounts(
        val classes: Map<Int, Long>,
        val methods: Map<Int, Long>,
        val fields: Map<Int, Long>,
    ) {
        fun of(versionRowId: Int) = Triple(
            classes[versionRowId] ?: 0,
            methods[versionRowId] ?: 0,
            fields[versionRowId] ?: 0,
        )

        companion object {
            val EMPTY = VersionCounts(emptyMap(), emptyMap(), emptyMap())
        }
    }

    /** Must be called inside a [transaction]; populates and caches the per-version counts once. */
    private fun counts(): VersionCounts = countsCache ?: VersionCounts(
        classes = countsByVersion(ClassTable.versionId),
        methods = countsByVersion(MethodTable.versionId),
        fields = countsByVersion(FieldTable.versionId),
    ).also { countsCache = it }

    /** The counts the indexer recorded, or null on a version row written before those columns. */
    private fun ResultRow.storedCounts(): Triple<Long, Long, Long>? {
        val classes = this[VersionTable.classCount] ?: return null
        val methods = this[VersionTable.methodCount] ?: return null
        val fields = this[VersionTable.fieldCount] ?: return null
        return Triple(classes, methods, fields)
    }

    /**
     * Every indexed version, newest first. Variants are left out unless [includeVariants] is set:
     * `1.21.11_unobfuscated` is the same build as `1.21.11` and listing both makes the version line
     * read as if the game shipped twice. A variant still answers `/versions/{id}` by name.
     */
    fun listVersions(
        includeVariants: Boolean = false,
        releasesOnly: Boolean = false,
        releaseType: String? = null,
        idPrefix: String? = null,
    ): VersionListResponse = transaction(db) {
        val rows = VersionTable.selectAll()
            .apply { if (!includeVariants) andWhere { VersionTable.variantOf.isNull() } }
            .orderBy(VersionTable.sortIndex to SortOrder.DESC_NULLS_LAST, VersionTable.versionId to SortOrder.DESC)
            .toList()
        // One grouped scan serves every row that lacks recorded counts; skip it when none does.
        val scanned = if (rows.any { it.storedCounts() == null }) counts() else VersionCounts.EMPTY
        val versions = rows.map { row ->
            val (classes, methods, fields) = row.storedCounts() ?: scanned.of(row[VersionTable.id].value)
            versionInfo(row, classes, methods, fields)
        }.filter { v ->
            (!releasesOnly || v.releaseType == "release") &&
                (releaseType == null || v.releaseType == releaseType) &&
                (idPrefix == null || v.id.startsWith(idPrefix))
        }
        VersionListResponse(versions)
    }

    /** The first of [versionIds] the index does not hold, or null when it holds them all. */
    fun firstUnknown(vararg versionIds: String): String? = transaction(db) {
        val known = VersionTable.selectAll().where { VersionTable.versionId inList versionIds.toSet() }
            .mapTo(HashSet()) { it[VersionTable.versionId] }
        versionIds.firstOrNull { it !in known }
    }

    fun getVersion(versionId: String): VersionInfo? = transaction(db) {
        val row = VersionTable.selectAll().where { VersionTable.versionId eq versionId }.singleOrNull()
            ?: return@transaction null
        val (classes, methods, fields) = row.storedCounts() ?: countsFor(row[VersionTable.id].value)
        versionInfo(row, classes, methods, fields)
    }

    private fun versionInfo(row: ResultRow, classes: Long, methods: Long, fields: Long) = VersionInfo(
        id = row[VersionTable.versionId],
        releaseType = row[VersionTable.releaseType],
        releaseTime = row[VersionTable.releaseTime],
        protocolVersion = row[VersionTable.protocolVersion],
        dataVersion = row[VersionTable.dataVersion],
        resourcePackVersion = row[VersionTable.resourcePackVersion],
        dataPackVersion = row[VersionTable.dataPackVersion],
        javaVersion = row[VersionTable.javaVersion],
        hasYarn = row[VersionTable.hasYarn],
        hasMojmap = row[VersionTable.hasMojmap],
        hasIntermediary = row[VersionTable.hasIntermediary],
        variantOf = row[VersionTable.variantOf],
        classCount = classes,
        methodCount = methods,
        fieldCount = fields,
        indexedAt = row[VersionTable.indexedAt],
    )

    /**
     * The indexed versions from [from] to [to] inclusive, oldest first. Either bound may be the
     * older one. Returns null when a bound is not indexed. Variants are dropped unless
     * [includeVariants] is set, for the reason given on [listVersions] — but a bound may still name
     * one, so bounding a walk by `1.21.11_unobfuscated` works and simply does not repeat it.
     *
     * [releasesOnly] drops snapshots and pre-releases from the walk, the same way `/history` does.
     * Like [includeVariants] it narrows what the range contains, not what may bound it, so
     * `1.21 .. 26.2` over releases works even though both bounds are asked of the full order.
     */
    fun versionRange(
        from: String,
        to: String,
        includeVariants: Boolean = false,
        releasesOnly: Boolean = false,
    ): List<String>? = transaction(db) {
        val ordered = VersionTable.selectAll()
            .orderBy(VersionTable.sortIndex to SortOrder.ASC_NULLS_LAST, VersionTable.versionId to SortOrder.ASC)
            .map {
                Triple(
                    it[VersionTable.versionId],
                    it[VersionTable.variantOf] != null,
                    it[VersionTable.releaseType],
                )
            }
        val lo = ordered.indexOfFirst { it.first == from }
        val hi = ordered.indexOfFirst { it.first == to }
        if (lo < 0 || hi < 0) return@transaction null
        ordered.subList(minOf(lo, hi), maxOf(lo, hi) + 1)
            .filter { (includeVariants || !it.second) && (!releasesOnly || it.third == "release") }
            .map { it.first }
    }

    /** Every class of one version (names per namespace + presence), for the client-side structure tree. */
    fun listClasses(versionId: String): ClassListResponse? = transaction(db) {
        val versionRowId = VersionTable.selectAll().where { VersionTable.versionId eq versionId }
            .singleOrNull()?.get(VersionTable.id)?.value ?: return@transaction null
        val classes = ClassTable.selectAll()
            .where { ClassTable.versionId eq versionRowId }
            .map { row ->
                ClassEntry(
                    obfuscated = row[ClassTable.obfName],
                    intermediary = row[ClassTable.intermediaryName],
                    yarn = row[ClassTable.yarnName],
                    mojmap = row[ClassTable.mojmapName],
                    presence = row[ClassTable.presence],
                )
            }
        ClassListResponse(versionId, classes)
    }

    /**
     * Returns the latest "release" version by semver order (via the persisted sort index),
     * falling back to any version if none. Versions without a sort index fall back to name order.
     * Variants never win the default, because answering for `1.21.11_unobfuscated` when the caller
     * gave no version at all would be answering for a version they cannot have meant.
     */
    fun latestRelease(): String? = transaction(db) {
        val byRank = listOf(
            VersionTable.sortIndex to SortOrder.DESC_NULLS_LAST,
            VersionTable.versionId to SortOrder.DESC,
        ).toTypedArray()
        VersionTable.selectAll()
            .where { VersionTable.variantOf.isNull() and (VersionTable.releaseType eq "release") }
            .orderBy(*byRank).limit(1).singleOrNull()?.get(VersionTable.versionId)
            ?: VersionTable.selectAll().where { VersionTable.variantOf.isNull() }
                .orderBy(*byRank).limit(1).singleOrNull()?.get(VersionTable.versionId)
    }

    /** The latest release as a full [VersionInfo], or null when the catalog is empty. */
    fun latestReleaseInfo(): VersionInfo? {
        val id = latestRelease() ?: return null
        return getVersion(id)
    }

    /** Reads the index, so an answer means that the server can serve and not only that it runs. */
    fun health(programVersion: String): HealthResponse = transaction(db) {
        val newest = VersionTable.indexedAt.max()
        val count = VersionTable.id.count()
        val row = VersionTable.select(newest, count).single()
        HealthResponse("ok", programVersion, versions = row[count], latestRelease = latestRelease(), indexedAt = row[newest])
    }

    private fun countsFor(versionRowId: Int): Triple<Long, Long, Long> {
        val classCount = ClassTable.selectAll()
            .where { ClassTable.versionId eq versionRowId }.count()
        val methodCount = MethodTable.selectAll()
            .where { MethodTable.versionId eq versionRowId }.count()
        val fieldCount = FieldTable.selectAll()
            .where { FieldTable.versionId eq versionRowId }.count()
        return Triple(classCount, methodCount, fieldCount)
    }

    /** Row count per version_id in a single grouped query (version_id -> count). */
    private fun countsByVersion(versionCol: Column<EntityID<Int>>): Map<Int, Long> {
        val cnt = versionCol.count()
        return versionCol.table.select(versionCol, cnt)
            .groupBy(versionCol)
            .associate { it[versionCol].value to it[cnt] }
    }
}
