package xyz.nikitacartes.mappinglens.ingestion

import org.slf4j.LoggerFactory
import xyz.nikitacartes.mappinglens.config.AppConfig
import xyz.nikitacartes.mappinglens.data.GitCraftStore
import xyz.nikitacartes.mappinglens.db.Declarations
import xyz.nikitacartes.mappinglens.db.IndexWriter
import xyz.nikitacartes.mappinglens.db.Jar
import xyz.nikitacartes.mappinglens.db.References
import xyz.nikitacartes.mappinglens.db.StoreFiles
import xyz.nikitacartes.mappinglens.db.VersionRow
import xyz.nikitacartes.mappinglens.service.ReferenceService
import java.nio.file.Paths
import java.time.Instant
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import java.util.concurrent.Future

/**
 * Offline indexer: enumerates versions from the [GitCraftStore], joins their mappings by obfuscated
 * name and writes the index through the [IndexWriter]. This is the single writer of the index. The
 * server only ever reads it. Re-running is idempotent (per-version replace), so it can simply be
 * re-run when the GitCraft data is refreshed.
 */
class IngestPipeline(private val config: AppConfig) {
    private val log = LoggerFactory.getLogger(IngestPipeline::class.java)

    private val files = StoreFiles(
        config.sources.artifactStorePath(),
        listOf(StoreFiles.jarsPack(config.databasePath), StoreFiles.mappingsPack(config.databasePath)),
    )

    private val store = GitCraftStore(
        artifactStore = config.sources.artifactStorePath(),
        intermediaryMappingsDir = Paths.get(config.sources.intermediaryMappings),
        unobfuscatedIntermediaryDir = config.sources.unobfuscatedIntermediaryMappings
            .takeIf { it.isNotBlank() }?.let { Paths.get(it) },
        mappings = config.mappings,
        files = files,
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

        IndexWriter(config.databasePath).use { index ->
            index.shrinkOldTexts()
            if (!force) {
                // Resume: skip the versions that were read from the files the store holds now. A version
                // with a source scan that failed has no recorded inputs. Re-run with -force to rebuild
                // everything.
                val indexed = index.inputs()
                val before = targets.size
                targets = targets.filter { version -> indexed[version]?.containsAll(store.inputs(version)) != true }
                if (before != targets.size) log.info("Skipping {} already-indexed versions", before - targets.size)
            }

            log.info("Indexing {} of {} versions", targets.size, allSorted.size)

            val known = allSorted.toSet()
            val failed = mutableListOf<String>()
            readAhead(targets, ::read) { version, data ->
                try {
                    ingestVersion(version, data.getOrThrow(), rankOf[version], variantBase(version, known), index)
                } catch (e: Exception) {
                    log.error("Failed to index version {}: {}", version, e.message, e)
                    failed += version
                }
            }

            // A version the store gains in the middle of the order shifts the rank of every version
            // after it, and the loop above writes the rank of the versions it ingested alone.
            val changed = index.writeRanks(rankOf)
            if (changed > 0) log.info("Refreshed the sort index of {} versions", changed)

            val forced = if (force) targets.toSet() else emptySet()
            val versions = index.versions()
            buildFromJars(index, "decls", versions, declarations, forced) { jar -> Declarations.scan(jar).mapValues { Declarations.encode(it.value) } }
            buildFromJars(index, "refs", versions.filter { it.variantOf == null }, references, forced) { jar ->
                ReferenceService.scanJar(jar).mapValues { References.encode(it.value) }
            }
            return failed
        }
    }

    /**
     * Builds the part [table] of every version in [scope] that has none, one for each namespace with
     * a named jar, so the server answers from a row instead of scanning the whole jar:
     *
     *  - `decls` answers "does this member still exist" and "what extends this class". It includes the
     *    variants, because a direct lookup by id answers for them.
     *  - `refs` answers "who calls this". The caller leaves the variants out.
     *
     * A part that the index holds is read again when its jar is no longer the one it was built from,
     * whatever the [scope] is, because the server reads what is there. A version outside the scope
     * still answers, by the scan.
     */
    private fun buildFromJars(
        index: IndexWriter,
        table: String,
        versions: List<VersionRow>,
        scope: String,
        forced: Set<String>,
        scan: (Jar) -> Map<String, ByteArray>,
    ) {
        if (scope == "none") return
        val started = System.currentTimeMillis()
        val todo = config.mappings.flatMap { namespace ->
            val stamps = index.stamps("$table-$namespace")
            versions.filter { scope == "all" || it.releaseType == "release" || it.id in stamps }
                .mapNotNull { version -> store.remappedJar(version.versionId, namespace)?.let { Triple(version, namespace, it) } }
                .filter { (version, _, jar) -> version.versionId in forced || stamps[version.id] != files.stamp(jar) }
        }
        if (todo.isEmpty()) return
        log.info("Reading the {} of {} version/namespace pairs", table, todo.size)
        readAhead(todo, { (_, _, jar) -> files.open(jar).use(scan) }) { (version, namespace, jar), content ->
            index.writeOwners(version.id, table, namespace, files.stamp(jar), content.getOrThrow())
            log.debug("  {} of {} ({}) built", table, version.versionId, namespace)
        }
        log.info("Built them in {}s", (System.currentTimeMillis() - started) / 1000)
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

    private fun ingestVersion(version: String, data: VersionData, sortRank: Int?, variantBase: String?, index: IndexWriter) {
        val src = data.src
        if (!src.hasAny) {
            log.warn("Skipping {} (no resolvable mappings)", version)
            return
        }
        val meta = src.meta
        val game = data.game
        index.writeVersion(
            VersionRow(
                id = 0,
                versionId = version,
                releaseType = meta?.releaseType ?: classifyReleaseType(version),
                releaseTime = meta?.releaseTime,
                protocolVersion = game?.protocolVersion,
                dataVersion = game?.dataVersion,
                resourcePackVersion = game?.resourcePackVersion,
                dataPackVersion = game?.dataPackVersion,
                javaVersion = game?.javaVersion,
                indexedAt = Instant.now().toString(),
                hasYarn = src.hasYarn,
                hasMojmap = src.hasMojmap,
                hasIntermediary = src.hasIntermediaryNames,
                sortIndex = sortRank,
                variantOf = variantBase,
                inputs = data.inputs.joinToString("\n").takeIf { data.sources.values.none { it == null } },
            ),
            data.classes,
            data.sources,
        )
        log.info(
            "Indexed {}: {} classes, {}", version, data.classes.size,
            data.sources.entries.joinToString { (namespace, files) -> "${files?.size ?: "no"} source files ($namespace)" },
        )
    }

    /** The source files of each namespace. A scan that failed gives null, so that the next run reads the version again. */
    private fun readSources(versionId: String): Map<String, List<SourceFileInfo>?> = listOf(
        "yarn" to config.sources.yarnRepo,
        "mojmap" to config.sources.mojmapRepo,
    ).filter { (mappingType, _) -> mappingType in config.mappings }.associate { (mappingType, root) ->
        mappingType to try {
            val sourceJar = store.decompiledJar(versionId, mappingType)
            if (sourceJar != null) files.open(sourceJar).use(SourceScanner::scanJar) else SourceScanner(Paths.get(root)).scan(versionId)
        } catch (e: Exception) {
            log.warn("Source scan failed for {} at {}: {}", mappingType, root, e.message)
            null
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
}

/** The threads that read ahead. Each holds up to 200 MB for one version, so a small heap gets fewer. */
private val READERS = minOf(4, Runtime.getRuntime().availableProcessors(), maxOf(1, (Runtime.getRuntime().maxMemory() shr 29).toInt()))

/**
 * Reads [items] on other threads and hands each result to [use] in the order of the list. No more
 * than [READERS] results wait, because one of them can hold every source file of a version.
 */
internal fun <T, R> readAhead(items: List<T>, read: (T) -> R, use: (T, Result<R>) -> Unit) {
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
