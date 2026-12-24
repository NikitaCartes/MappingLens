package xyz.nikitacartes.mappinglens.service

import xyz.nikitacartes.mappinglens.db.IndexFile
import xyz.nikitacartes.mappinglens.db.MappingIndex
import xyz.nikitacartes.mappinglens.db.VersionRow
import xyz.nikitacartes.mappinglens.model.ClassEntry
import xyz.nikitacartes.mappinglens.model.ClassListResponse
import xyz.nikitacartes.mappinglens.model.HealthResponse
import xyz.nikitacartes.mappinglens.model.VersionInfo
import xyz.nikitacartes.mappinglens.model.VersionListResponse

class VersionService(private val file: IndexFile) {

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
    ): VersionListResponse = VersionListResponse(
        file.index().versions.filter { v ->
            (includeVariants || v.variantOf == null) &&
                (!releasesOnly || v.releaseType == "release") &&
                (releaseType == null || v.releaseType == releaseType) &&
                (idPrefix == null || v.versionId.startsWith(idPrefix))
        }.sortedWith(MappingIndex.NEWEST_FIRST).map(::versionInfo)
    )

    /** The first of [versionIds] the index does not hold, or null when it holds them all. */
    fun firstUnknown(vararg versionIds: String): String? = file.index().let { index -> versionIds.firstOrNull { index.version(it) == null } }

    fun getVersion(versionId: String): VersionInfo? = file.index().version(versionId)?.let(::versionInfo)

    private fun versionInfo(row: VersionRow) = VersionInfo(
        id = row.versionId,
        releaseType = row.releaseType,
        releaseTime = row.releaseTime,
        protocolVersion = row.protocolVersion,
        dataVersion = row.dataVersion,
        resourcePackVersion = row.resourcePackVersion,
        dataPackVersion = row.dataPackVersion,
        javaVersion = row.javaVersion,
        hasYarn = row.hasYarn,
        hasMojmap = row.hasMojmap,
        hasIntermediary = row.hasIntermediary,
        variantOf = row.variantOf,
        classCount = row.classCount.toLong(),
        methodCount = row.methodCount.toLong(),
        fieldCount = row.fieldCount.toLong(),
        indexedAt = row.indexedAt,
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
    ): List<String>? {
        val ordered = file.index().versions
        val lo = ordered.indexOfFirst { it.versionId == from }
        val hi = ordered.indexOfFirst { it.versionId == to }
        if (lo < 0 || hi < 0) return null
        return ordered.subList(minOf(lo, hi), maxOf(lo, hi) + 1)
            .filter { (includeVariants || it.variantOf == null) && (!releasesOnly || it.releaseType == "release") }
            .map { it.versionId }
    }

    /** Every class of one version (names per namespace + presence), for the client-side structure tree. */
    fun listClasses(versionId: String): ClassListResponse? = file.index().names(versionId)?.let { names ->
        ClassListResponse(versionId, names.classes.map { ClassEntry(it.obfuscated, it.intermediary, it.yarn, it.mojmap, it.presence) })
    }

    /**
     * Returns the latest "release" version by semver order (via the persisted sort index),
     * falling back to any version if none. Versions without a sort index fall back to name order.
     * Variants never win the default, because answering for `1.21.11_unobfuscated` when the caller
     * gave no version at all would be answering for a version they cannot have meant.
     */
    fun latestRelease(): String? = file.index().latestRelease?.versionId

    /** The latest release as a full [VersionInfo], or null when the catalog is empty. */
    fun latestReleaseInfo(): VersionInfo? = file.index().latestRelease?.let(::versionInfo)

    /** Asks the index file, so an answer means that the server can serve and not only that it runs. */
    fun health(programVersion: String): HealthResponse {
        val index = file.index()
        return HealthResponse(
            "ok", programVersion, versions = index.versions.size.toLong(),
            latestRelease = latestRelease(), indexedAt = index.versions.maxOfOrNull { it.indexedAt },
        )
    }
}
