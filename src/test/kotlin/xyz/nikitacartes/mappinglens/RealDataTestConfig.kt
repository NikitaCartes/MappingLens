package xyz.nikitacartes.mappinglens

import xyz.nikitacartes.mappinglens.config.AppConfig
import xyz.nikitacartes.mappinglens.config.SearchConfig
import xyz.nikitacartes.mappinglens.config.SourcesConfig
import xyz.nikitacartes.mappinglens.db.IndexFile
import org.junit.jupiter.api.Assumptions.assumeTrue
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths

/**
 * Centralized real-data paths and stable fixtures used by integration tests.
 *
 * The defaults are the same relative paths as `mappinglens-defaults.conf`, so a store that lives
 * elsewhere is pointed at with either JVM system properties or environment variables. Tests that
 * call [assumeAvailable] are skipped while the paths do not exist.
 * - mappinglens.test.yarnRepo / MAPPINGLENS_TEST_YARN_REPO
 * - mappinglens.test.mojmapRepo / MAPPINGLENS_TEST_MOJMAP_REPO
 * - mappinglens.test.intermediaryMappings / MAPPINGLENS_TEST_INTERMEDIARY
 * - mappinglens.test.artifactStore / MAPPINGLENS_TEST_ARTIFACT_STORE
 * - mappinglens.test.unobfuscatedIntermediary / MAPPINGLENS_TEST_UNOBFUSCATED_INTERMEDIARY
 */
object RealDataTestConfig {
    const val V_1_20_6 = "1.20.6"
    const val V_1_21 = "1.21"
    const val V_1_21_1 = "1.21.1"

    val versions = listOf(V_1_20_6, V_1_21, V_1_21_1)

    val yarnRepo: Path = configuredPath(
        property = "mappinglens.test.yarnRepo",
        env = "MAPPINGLENS_TEST_YARN_REPO",
        defaultValue = "data/yarn",
    )
    val mojmapRepo: Path = configuredPath(
        property = "mappinglens.test.mojmapRepo",
        env = "MAPPINGLENS_TEST_MOJMAP_REPO",
        defaultValue = "data/mojmap",
    )
    val intermediaryMappings: Path = configuredPath(
        property = "mappinglens.test.intermediaryMappings",
        env = "MAPPINGLENS_TEST_INTERMEDIARY",
        defaultValue = "data/intermediary",
    )
    val artifactStore: Path = configuredPath(
        property = "mappinglens.test.artifactStore",
        env = "MAPPINGLENS_TEST_ARTIFACT_STORE",
        defaultValue = "data/artifact-store",
    )

    /** Optional: absent on a machine that has not cloned the unobfuscated-intermediary repository. */
    val unobfuscatedIntermediary: Path = configuredPath(
        property = "mappinglens.test.unobfuscatedIntermediary",
        env = "MAPPINGLENS_TEST_UNOBFUSCATED_INTERMEDIARY",
        defaultValue = "data/unobfuscated-intermediary",
    )
    val mappingFilesDir: Path = artifactStore.resolve("mappings")
    val minecraftVersionsDir: Path = artifactStore.resolve("mc-versions")

    data class RealClassCase(
        val version: String,
        val obf: String,
        val intermediary: String,
        val yarn: String,
        val mojmap: String,
    )

    data class RealMemberCase(
        val version: String,
        val ownerIntermediary: String,
        val ownerYarn: String,
        val ownerMojmap: String,
        val ownerObf: String,
        val kind: String,
        val obfName: String,
        val obfDesc: String,
        val intermediaryName: String,
        val intermediaryDesc: String,
        val yarnName: String,
        val mojmapName: String,
    )

    data class RealSourceCase(
        val namespace: String,
        val className: String,
        val relativePath: String,
        val markers: List<String>,
    ) {
        fun file(root: Path): Path = fileInRepository(root).takeIf { Files.exists(it) } ?: root.resolve(relativePath)

        fun fileInRepository(root: Path): Path = root.resolve("minecraft").resolve("src").resolve(relativePath)
    }

    val blockClasses = listOf(
        RealClassCase(V_1_20_6, "dfb", "net/minecraft/class_2248", "net/minecraft/block/Block", "net/minecraft/world/level/block/Block"),
        RealClassCase(V_1_21, "dfy", "net/minecraft/class_2248", "net/minecraft/block/Block", "net/minecraft/world/level/block/Block"),
        RealClassCase(V_1_21_1, "dfy", "net/minecraft/class_2248", "net/minecraft/block/Block", "net/minecraft/world/level/block/Block"),
    )

    val blockStateClasses = listOf(
        RealClassCase(V_1_20_6, "dse", "net/minecraft/class_2680", "net/minecraft/block/BlockState", "net/minecraft/world/level/block/state/BlockState"),
        RealClassCase(V_1_21, "dtc", "net/minecraft/class_2680", "net/minecraft/block/BlockState", "net/minecraft/world/level/block/state/BlockState"),
        RealClassCase(V_1_21_1, "dtc", "net/minecraft/class_2680", "net/minecraft/block/BlockState", "net/minecraft/world/level/block/state/BlockState"),
    )

    val itemStackClasses = listOf(
        RealClassCase(V_1_20_6, "cur", "net/minecraft/class_1799", "net/minecraft/item/ItemStack", "net/minecraft/world/item/ItemStack"),
        RealClassCase(V_1_21, "cuq", "net/minecraft/class_1799", "net/minecraft/item/ItemStack", "net/minecraft/world/item/ItemStack"),
        RealClassCase(V_1_21_1, "cuq", "net/minecraft/class_1799", "net/minecraft/item/ItemStack", "net/minecraft/world/item/ItemStack"),
    )

    val classCases = blockClasses + blockStateClasses + itemStackClasses

    val defaultStateMethods = listOf(
        RealMemberCase(
            version = V_1_20_6,
            ownerIntermediary = "net/minecraft/class_2248",
            ownerYarn = "net/minecraft/block/Block",
            ownerMojmap = "net/minecraft/world/level/block/Block",
            ownerObf = "dfb",
            kind = "method",
            obfName = "o",
            obfDesc = "()Ldse;",
            intermediaryName = "method_9564",
            intermediaryDesc = "()Lnet/minecraft/class_2680;",
            yarnName = "getDefaultState",
            mojmapName = "defaultBlockState",
        ),
        RealMemberCase(
            version = V_1_21,
            ownerIntermediary = "net/minecraft/class_2248",
            ownerYarn = "net/minecraft/block/Block",
            ownerMojmap = "net/minecraft/world/level/block/Block",
            ownerObf = "dfy",
            kind = "method",
            obfName = "o",
            obfDesc = "()Ldtc;",
            intermediaryName = "method_9564",
            intermediaryDesc = "()Lnet/minecraft/class_2680;",
            yarnName = "getDefaultState",
            mojmapName = "defaultBlockState",
        ),
        RealMemberCase(
            version = V_1_21_1,
            ownerIntermediary = "net/minecraft/class_2248",
            ownerYarn = "net/minecraft/block/Block",
            ownerMojmap = "net/minecraft/world/level/block/Block",
            ownerObf = "dfy",
            kind = "method",
            obfName = "o",
            obfDesc = "()Ldtc;",
            intermediaryName = "method_9564",
            intermediaryDesc = "()Lnet/minecraft/class_2680;",
            yarnName = "getDefaultState",
            mojmapName = "defaultBlockState",
        ),
    )

    val stateIdsFields = listOf(
        RealMemberCase(
            version = V_1_20_6,
            ownerIntermediary = "net/minecraft/class_2248",
            ownerYarn = "net/minecraft/block/Block",
            ownerMojmap = "net/minecraft/world/level/block/Block",
            ownerObf = "dfb",
            kind = "field",
            obfName = "q",
            obfDesc = "Ljo;",
            intermediaryName = "field_10651",
            intermediaryDesc = "Lnet/minecraft/class_2378;",
            yarnName = "STATE_IDS",
            mojmapName = "BLOCK_STATE_REGISTRY",
        ),
        RealMemberCase(
            version = V_1_21,
            ownerIntermediary = "net/minecraft/class_2248",
            ownerYarn = "net/minecraft/block/Block",
            ownerMojmap = "net/minecraft/world/level/block/Block",
            ownerObf = "dfy",
            kind = "field",
            obfName = "q",
            obfDesc = "Ljs;",
            intermediaryName = "field_10651",
            intermediaryDesc = "Lnet/minecraft/class_2378;",
            yarnName = "STATE_IDS",
            mojmapName = "BLOCK_STATE_REGISTRY",
        ),
        RealMemberCase(
            version = V_1_21_1,
            ownerIntermediary = "net/minecraft/class_2248",
            ownerYarn = "net/minecraft/block/Block",
            ownerMojmap = "net/minecraft/world/level/block/Block",
            ownerObf = "dfy",
            kind = "field",
            obfName = "q",
            obfDesc = "Ljs;",
            intermediaryName = "field_10651",
            intermediaryDesc = "Lnet/minecraft/class_2378;",
            yarnName = "STATE_IDS",
            mojmapName = "BLOCK_STATE_REGISTRY",
        ),
    )

    val memberCases = defaultStateMethods + stateIdsFields

    val sourceCases = listOf(
        RealSourceCase(
            namespace = "yarn",
            className = "net/minecraft/block/BlockState",
            relativePath = "net/minecraft/block/BlockState.java",
            markers = listOf(
                "package net.minecraft.block;",
                "public class BlockState extends AbstractBlock.AbstractBlockState",
                "Block::getDefaultState",
            ),
        ),
        RealSourceCase(
            namespace = "mojmap",
            className = "net/minecraft/world/level/block/state/BlockState",
            relativePath = "net/minecraft/world/level/block/state/BlockState.java",
            markers = listOf(
                "package net.minecraft.world.level.block.state;",
                "public class BlockState extends BlockBehaviour.BlockStateBase",
                "Block::defaultBlockState",
            ),
        ),
        RealSourceCase(
            namespace = "yarn",
            className = "net/minecraft/item/ItemStack",
            relativePath = "net/minecraft/item/ItemStack.java",
            markers = listOf(
                "package net.minecraft.item;",
                "public final class ItemStack",
                "net.minecraft.block.BlockState",
            ),
        ),
        RealSourceCase(
            namespace = "mojmap",
            className = "net/minecraft/world/item/ItemStack",
            relativePath = "net/minecraft/world/item/ItemStack.java",
            markers = listOf(
                "package net.minecraft.world.item;",
                "public final class ItemStack",
                "net.minecraft.world.damagesource.DamageSource",
            ),
        ),
    )

    fun sourcesConfig(): SourcesConfig = SourcesConfig(
        yarnRepo = yarnRepo.toString(),
        mojmapRepo = mojmapRepo.toString(),
        intermediaryMappings = intermediaryMappings.toString(),
        artifactStore = artifactStore.toString(),
        unobfuscatedIntermediaryMappings =
            if (Files.isDirectory(unobfuscatedIntermediary)) unobfuscatedIntermediary.toString() else "",
    )

    fun appConfig(databasePath: Path, initialVersions: List<String> = versions): AppConfig = AppConfig(
        databasePath = databasePath.toString(),
        sources = sourcesConfig(),
        initialVersions = initialVersions,
        search = SearchConfig(maxResults = 200, defaultResults = 50),
    )

    fun assumeAvailable() {
        val missing = requiredRoots().filterNot { Files.exists(it) }
        assumeTrue(missing.isEmpty(), "Real test data folders are missing: ${missing.joinToString()}")

        val missingMappings = versions.flatMap { version ->
            listOfNotNull(
                intermediaryMappingFor(version).takeIf { !Files.exists(it) },
                runCatching { yarnMappingFor(version) }.getOrNull()?.takeIf { !Files.exists(it) },
                runCatching { mojmapMappingFor(version) }.getOrNull()?.takeIf { !Files.exists(it) },
            )
        }
        assumeTrue(missingMappings.isEmpty(), "Real mapping files are missing: ${missingMappings.joinToString()}")
    }

    fun yarnMappingFor(version: String): Path {
        if (!Files.isDirectory(mappingFilesDir)) return mappingFilesDir.resolve("$version-yarn-build.0.tiny")
        return Files.list(mappingFilesDir).use { stream ->
            stream.filter { path ->
                val name = path.fileName.toString()
                name.startsWith("$version-yarn-build.") && name.endsWith(".tiny") &&
                    !name.contains("-constants") && !name.contains("-unpick")
            }.toList().maxByOrNull { path ->
                path.fileName.toString()
                    .removePrefix("$version-yarn-build.")
                    .removeSuffix(".tiny")
                    .toIntOrNull() ?: -1
            }
        } ?: error("No yarn mapping found for $version in $mappingFilesDir")
    }

    fun mojmapMappingFor(version: String): Path = listOf(
        mappingFilesDir.resolve("$version-moj.tiny"),
        mappingFilesDir.resolve("$version-client-moj.tiny"),
        mappingFilesDir.resolve("$version-server-moj.tiny"),
    ).firstOrNull { Files.exists(it) } ?: error("No mojmap mapping found for $version in $mappingFilesDir")

    fun intermediaryMappingFor(version: String): Path = intermediaryMappings.resolve("$version.tiny")

    fun jarDirFor(version: String): Path = minecraftVersionsDir.resolve(version)

    fun seedMappingSlice(db: IndexFile, seededVersions: List<String> = versions) {
        for (version in seededVersions) {
            val classes = classCases.filter { it.version == version }.map { cls ->
                fun members(kind: String) = memberCases
                    .filter { it.version == version && it.kind == kind && it.ownerIntermediary == cls.intermediary }
                    .map { Fixtures.member(it.mojmapName, it.obfDesc, it.intermediaryName, it.intermediaryDesc, it.yarnName, it.obfName) }
                Fixtures.cls(cls.mojmap, cls.intermediary, cls.yarn, cls.obf, members("method"), members("field"))
            }
            val sources = sourceCases.groupBy { it.namespace }.mapValues { (namespace, cases) ->
                val root = if (namespace == "mojmap") mojmapRepo else yarnRepo
                cases.filter { Files.exists(it.file(root)) }.map { Fixtures.source(it.relativePath, Files.readString(it.file(root))) }
            }
            Fixtures.write(db, Fixtures.version(version), classes, sources)
        }
    }

    private fun configuredPath(property: String, env: String, defaultValue: String): Path {
        return Paths.get(System.getProperty(property) ?: System.getenv(env) ?: defaultValue).toAbsolutePath()
    }

    private fun requiredRoots(): List<Path> = listOf(
        yarnRepo,
        mojmapRepo,
        intermediaryMappings,
        artifactStore,
        mappingFilesDir,
        minecraftVersionsDir,
    )
}
