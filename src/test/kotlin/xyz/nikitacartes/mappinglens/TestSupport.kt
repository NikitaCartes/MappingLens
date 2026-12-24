package xyz.nikitacartes.mappinglens

import org.junit.jupiter.api.extension.AfterAllCallback
import org.junit.jupiter.api.extension.AfterEachCallback
import org.junit.jupiter.api.extension.ExtensionContext
import org.junit.jupiter.api.TestInstance
import xyz.nikitacartes.mappinglens.config.AppConfig
import xyz.nikitacartes.mappinglens.config.SearchConfig
import xyz.nikitacartes.mappinglens.config.SourcesConfig
import xyz.nikitacartes.mappinglens.db.IndexFile
import xyz.nikitacartes.mappinglens.db.IndexWriter
import xyz.nikitacartes.mappinglens.db.JarContents
import xyz.nikitacartes.mappinglens.db.VersionRow
import xyz.nikitacartes.mappinglens.ingestion.CorrespondenceResolver
import xyz.nikitacartes.mappinglens.ingestion.SourceFileInfo
import xyz.nikitacartes.mappinglens.ingestion.SourceScanner
import xyz.nikitacartes.mappinglens.ingestion.UnifiedClassEntry
import xyz.nikitacartes.mappinglens.ingestion.UnifiedMemberEntry
import java.nio.file.Files
import java.nio.file.Path
import java.time.Instant

/**
 * Small in-memory mappings dataset used across service / route tests.
 *
 * Names are based on real Yarn <-> Mojang <-> Intermediary correspondences
 * for Minecraft 1.21.1, as exposed by https://linkie.shedaniel.dev/.
 * We only keep a handful of entries — enough to drive translation, search and diff.
 */
object Fixtures {
    const val V_1_21_1 = "1.21.1"
    const val V_1_21 = "1.21"

    data class ClassEntry(
        val obf: String?,
        val intermediary: String,
        val yarn: String,
        val mojmap: String,
    )

    data class MemberEntry(
        val obfName: String?,
        val obfDesc: String?,
        val intermediary: String,
        val intermediaryDesc: String,
        val yarn: String,
        val mojmap: String,
    )

    // 1.21.1 (current per linkie at time of writing) — small representative slice
    val blockState_1_21_1 = ClassEntry(
        obf = "dpb",
        intermediary = "net/minecraft/class_2680",
        yarn = "net/minecraft/block/BlockState",
        mojmap = "net/minecraft/world/level/block/state/BlockState",
    )
    val block_1_21_1 = ClassEntry(
        obf = "dnv",
        intermediary = "net/minecraft/class_2248",
        yarn = "net/minecraft/block/Block",
        mojmap = "net/minecraft/world/level/block/Block",
    )

    // Block#getDefaultState (yarn) == Block.defaultBlockState (mojmap)
    val getDefaultState = MemberEntry(
        obfName = "n",
        obfDesc = "()Ldpb;",
        intermediary = "method_9564",
        intermediaryDesc = "()Lnet/minecraft/class_2680;",
        yarn = "getDefaultState",
        mojmap = "defaultBlockState",
    )

    // Block#STATE_IDS field (yarn) == Block.BLOCK_STATE_REGISTRY (mojmap)
    val stateIds = MemberEntry(
        obfName = "j",
        obfDesc = "Lgs;",
        intermediary = "field_10651",
        intermediaryDesc = "Lnet/minecraft/class_2378;",
        yarn = "STATE_IDS",
        mojmap = "BLOCK_STATE_REGISTRY",
    )

    // Slightly different 1.21 data: same intermediary, same class names, but
    //  - one method renamed in yarn vs 1.21.1 (renamed)
    //  - one extra class only present in 1.21.1 (added)
    //  - one extra class only present in 1.21 (removed)
    val onlyIn1_21_1 = ClassEntry(
        obf = "abc",
        intermediary = "net/minecraft/class_9999",
        yarn = "net/minecraft/block/NewBlock",
        mojmap = "net/minecraft/world/level/block/NewBlock",
    )
    val onlyIn1_21 = ClassEntry(
        obf = "xyz",
        intermediary = "net/minecraft/class_8888",
        yarn = "net/minecraft/block/OldBlock",
        mojmap = "net/minecraft/world/level/block/OldBlock",
    )

    private val opened = ArrayList<IndexFile>()

    /** The index of [databasePath], which is made when there is none. [CloseIndexes] closes it after the test. */
    fun openDb(databasePath: String): IndexFile {
        IndexWriter(databasePath).close()
        return IndexFile.open(databasePath).also { opened += it }
    }

    fun newDb(tmp: Path): IndexFile = openDb(tmp.resolve("test-${System.nanoTime()}.db").toString())

    fun closeAll() = opened.onEach { it.close() }.clear()

    /** The folders of [tmp], which hold nothing. */
    fun config(tmp: Path) = AppConfig(
        databasePath = tmp.resolve("db.sqlite").toString(),
        sources = SourcesConfig(tmp.toString(), tmp.toString(), tmp.toString(), tmp.resolve("artifact-store").toString()),
        initialVersions = emptyList(),
        search = SearchConfig(maxResults = 100, defaultResults = 20),
    )

    /** The jars of [config], read without an index of their contents. */
    fun jars(config: AppConfig): JarContents =
        JarContents(config, openDb(Files.createDirectories(Path.of(config.databasePath).toAbsolutePath().parent).resolve("empty.db").toString()))

    fun writer(db: IndexFile) = IndexWriter(db.file.toString().removeSuffix("-index.db") + ".db")

    fun version(
        id: String, type: String = "release", yarn: Boolean = true, mojmap: Boolean = true, intermediary: Boolean = true,
        sort: Int? = null, variantOf: String? = null,
    ) = VersionRow(
        id = 0, versionId = id, releaseType = type, indexedAt = Instant.now().toString(), hasYarn = yarn, hasMojmap = mojmap,
        hasIntermediary = intermediary, sortIndex = sort, variantOf = variantOf,
    )

    fun cls(
        mojmap: String?, intermediary: String? = null, yarn: String? = null, obf: String? = null,
        methods: List<UnifiedMemberEntry> = emptyList(), fields: List<UnifiedMemberEntry> = emptyList(),
    ) = UnifiedClassEntry(obf, intermediary, yarn, mojmap, methods, fields, CorrespondenceResolver.PRESENCE_BOTH)

    fun member(
        mojmap: String?, desc: String?, intermediary: String? = null, intermediaryDesc: String? = null, yarn: String? = null, obf: String? = null,
    ) = UnifiedMemberEntry(obf, desc, intermediary, intermediaryDesc, yarn, mojmap)

    fun source(path: String, text: String = ""): SourceFileInfo = SourceScanner.sourceFile(path, text.toByteArray())

    /** Writes the versions to [db]. The server opens an index that the indexer fills in the same way. */
    fun write(db: IndexFile, vararg versions: Pair<VersionRow, List<UnifiedClassEntry>>) =
        writer(db).use { writer -> versions.forEach { (version, classes) -> writer.writeVersion(version, classes, emptyMap()) } }

    fun write(db: IndexFile, version: VersionRow, classes: List<UnifiedClassEntry>, sources: Map<String, List<SourceFileInfo>>) =
        writer(db).use { it.writeVersion(version, classes, sources) }

    /** Writes the canonical 1.21.1 slice, with [more] classes, members of Block and yarn sources. */
    fun seed_1_21_1(
        db: IndexFile, more: List<UnifiedClassEntry> = emptyList(), yarnSources: List<SourceFileInfo> = emptyList(),
        methods: List<UnifiedMemberEntry> = emptyList(), fields: List<UnifiedMemberEntry> = emptyList(),
    ) = seed(db, V_1_21_1, listOf(getDefaultState.entry()) + methods, listOf(stateIds.entry()) + fields, onlyIn1_21_1, more, yarnSources)

    /** Writes a 1.21 slice that differs slightly from 1.21.1 for diff tests. One method has another name. */
    fun seed_1_21(db: IndexFile, more: List<UnifiedClassEntry> = emptyList(), yarnSources: List<SourceFileInfo> = emptyList()) =
        seed(db, V_1_21, listOf(getDefaultState.copy(yarn = "getDefaultStateOld").entry()), listOf(stateIds.entry()), onlyIn1_21, more, yarnSources)

    private fun seed(
        db: IndexFile, version: String, methods: List<UnifiedMemberEntry>, fields: List<UnifiedMemberEntry>, own: ClassEntry,
        more: List<UnifiedClassEntry>, yarnSources: List<SourceFileInfo>,
    ) = write(
        db, version(version),
        listOf(block_1_21_1.entry(methods, fields), blockState_1_21_1.entry(), own.entry()) + more,
        if (yarnSources.isEmpty()) emptyMap() else mapOf("yarn" to yarnSources),
    )

    private fun ClassEntry.entry(methods: List<UnifiedMemberEntry> = emptyList(), fields: List<UnifiedMemberEntry> = emptyList()) =
        cls(mojmap, intermediary, yarn, obf, methods, fields)

    private fun MemberEntry.entry() = member(mojmap, obfDesc, intermediary, intermediaryDesc, yarn, obfName)
}

/**
 * Closes the indexes that a test opened, because Windows does not delete an open file. A class with
 * one instance for all its tests keeps its index until the last one.
 */
class CloseIndexes : AfterEachCallback, AfterAllCallback {
    override fun afterEach(context: ExtensionContext) {
        if (context.testInstanceLifecycle.orElse(null) != TestInstance.Lifecycle.PER_CLASS) Fixtures.closeAll()
    }

    override fun afterAll(context: ExtensionContext) = Fixtures.closeAll()
}
