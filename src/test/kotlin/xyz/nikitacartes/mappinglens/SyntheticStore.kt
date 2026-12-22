package xyz.nikitacartes.mappinglens

import xyz.nikitacartes.mappinglens.config.AppConfig
import xyz.nikitacartes.mappinglens.config.ResourcesConfig
import xyz.nikitacartes.mappinglens.config.SearchConfig
import xyz.nikitacartes.mappinglens.config.SourcesConfig
import java.nio.file.Files
import java.nio.file.Path
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import javax.tools.ToolProvider
import kotlin.io.path.createDirectories
import kotlin.io.path.invariantSeparatorsPathString
import kotlin.io.path.readBytes
import kotlin.io.path.writeText

/**
 * A GitCraft store of a few invented classes, laid out on disk as the real one is: tiny mappings,
 * compiled jars, tagged source repositories and an mcmeta clone.
 *
 * The real store takes gigabytes and holds the code of Mojang, so the tests that read it are skipped
 * on every machine without one. This store lets the indexer and the server run end to end anywhere.
 *
 * - [OLD] and [NEW] are releases in both namespaces.
 * - [SNAPSHOT] is newer, has mojmap alone, and holds enough `tick` methods to overflow a page.
 */
class SyntheticStore(private val root: Path) {
    private val store = root.resolve("artifact-store")
    private val yarnRepo = root.resolve("yarn")
    private val mojmapRepo = root.resolve("mojmap")
    private val mcmeta = root.resolve("mcmeta")

    val config = AppConfig(
        databasePath = root.resolve("index/mappinglens.db").toString(),
        sources = SourcesConfig(
            yarnRepo = yarnRepo.toString(),
            mojmapRepo = mojmapRepo.toString(),
            intermediaryMappings = root.resolve("intermediary").toString(),
            artifactStore = store.toString(),
        ),
        initialVersions = emptyList(),
        search = SearchConfig(maxResults = 200, defaultResults = 50),
        resources = ResourcesConfig(repo = mcmeta.toString()),
    )

    fun create(): SyntheticStore {
        listOf(yarnRepo, mojmapRepo).forEach { git(it.createDirectories(), "init", "-q") }
        release(OLD, "2023-06-07T00:00:00+00:00", sources(tickStep = 1, withMob = false))
        release(NEW, "2023-06-12T00:00:00+00:00", sources(tickStep = 2, withMob = true))
        snapshot()
        resources()
        return this
    }

    /** What a new yarn build does to the store: a new tiny file, and a new jar in the place of the old. */
    fun rebuildYarn(version: String, build: Int, vararg renames: Pair<String, String>) {
        val sources = toYarn(sources(tickStep = 2, withMob = true)).entries.associate { (path, text) ->
            renames.fold(path) { p, (a, b) -> p.replace(a, b) } to renames.fold(text) { t, (a, b) -> t.replace(a, b) }
        }
        Files.list(store.resolve("remapped-mc/$version")).use { jars ->
            jars.filter { "map_yarn" in it.fileName.toString() }.toList().forEach(Files::delete)
        }
        compile(sources, store.resolve("remapped-mc/$version/merged-remapped-map_yarn-build$build.jar"))
        write(
            store.resolve("mappings/$version-yarn-build.$build.tiny"),
            renames.fold(yarnTiny(withMob = true)) { t, (a, b) -> t.replace(a, b) },
        )
    }

    /** A version the store lists and the indexer cannot read. */
    fun breakVersion(version: String) = write(store.resolve("mappings/$version-moj.tiny"), "not a mapping file")

    private fun release(version: String, time: String, mojmap: Map<String, String>) {
        val withMob = "net/minecraft/world/entity/Mob.java" in mojmap
        meta(version, "release", time)
        write(store.resolve("mappings/$version-yarn-build.1.tiny"), yarnTiny(withMob))
        write(store.resolve("mappings/$version-moj.tiny"), mojmapTiny(withMob))
        for ((namespace, repo, files) in listOf(
            Triple("yarn", yarnRepo, toYarn(mojmap)),
            Triple("mojmap", mojmapRepo, mojmap),
        )) {
            compile(files, store.resolve("remapped-mc/$version/merged-remapped-map_$namespace-build1.jar"))
            files.forEach { (path, text) -> write(repo.resolve("minecraft/src/$path"), text) }
            commit(repo, version)
        }
    }

    /** Mappings and nothing else, which is all the search needs. */
    private fun snapshot() {
        meta(SNAPSHOT, "snapshot", "2023-09-01T00:00:00+00:00")
        write(store.resolve("mappings/$SNAPSHOT-moj.tiny"), buildString {
            append(mojmapTiny(withMob = true))
            repeat(TICKING_BLOCKS) { append("c\tq$it\tnet/minecraft/block$it/Ticking$it\n\tm\t()V\ta\ttick\n") }
            append("c\tz\tnet/minecraft/world/Spinner\n")
            repeat(SPINS) { append("\tm\t(${"I".repeat(it)})V\ta\tspin\n\tm\t(${"J".repeat(it)})V\tb\tlambda\$spin\$$it\n") }
        })
    }

    private fun resources() {
        git(mcmeta.createDirectories(), "init", "-q", "-b", "assets")
        for ((version, name) in listOf(OLD to "Oak Planks", NEW to "Oak Wood Planks")) {
            write(mcmeta.resolve("version.json"), """{"id":"$version","name":"$version","type":"release"}""")
            write(mcmeta.resolve("assets/minecraft/lang/en_us.json"), """{"block.minecraft.oak_planks":"$name"}""")
            write(mcmeta.resolve("assets/minecraft/models/block/$version.json"), """{"parent":"block/cube_all"}""")
            commit(mcmeta, version)
        }
    }

    private fun meta(version: String, type: String, time: String) = write(
        store.resolve("mc-meta/mojang-launcher/${version}_${"0".repeat(40)}.json"),
        """{"id":"$version","type":"$type","releaseTime":"$time","libraries":[]}""",
    )

    private fun compile(sources: Map<String, String>, jar: Path) {
        val dir = Files.createTempDirectory(root, "compile")
        val files = sources.map { (path, text) -> dir.resolve("src/$path").also { write(it, text) }.toString() }
        val classes = dir.resolve("classes").createDirectories()
        val exit = ToolProvider.getSystemJavaCompiler()
            .run(null, null, null, "-d", classes.toString(), "-g", "--release", "17", *files.toTypedArray())
        check(exit == 0) { "javac failed for $jar" }
        jar.parent.createDirectories()
        ZipOutputStream(Files.newOutputStream(jar)).use { zip ->
            Files.walk(classes).use { walk ->
                walk.filter(Files::isRegularFile).sorted().forEach {
                    zip.putNextEntry(ZipEntry(classes.relativize(it).invariantSeparatorsPathString))
                    zip.write(it.readBytes())
                }
            }
        }
    }

    private fun commit(repo: Path, version: String) {
        git(repo, "add", "-A")
        git(repo, "commit", "-q", "-m", version)
        git(repo, "tag", version)
    }

    private fun git(repo: Path, vararg args: String) {
        val command = listOf(
            "git", "-C", repo.toString(), "-c", "user.name=test", "-c", "user.email=test@example.com",
            "-c", "core.autocrlf=false", "-c", "commit.gpgsign=false", "-c", "tag.gpgsign=false",
        ) + args
        val process = ProcessBuilder(command).redirectErrorStream(true).start()
        val output = process.inputStream.readBytes().decodeToString()
        check(process.waitFor() == 0) { "git ${args.joinToString(" ")} failed: $output" }
    }

    private fun write(file: Path, text: String) {
        file.parent.createDirectories()
        file.writeText(text)
    }

    companion object {
        const val OLD = "1.20"
        const val NEW = "1.20.1"
        const val SNAPSHOT = "1.20.2-pre1"
        const val TICKING_BLOCKS = 400
        const val SPINS = 12

        private val YARN_NAMES = listOf(
            "net/minecraft/world/entity" to "net/minecraft/entity",
            "net.minecraft.world.entity" to "net.minecraft.entity",
            "net/minecraft/tags" to "net/minecraft/registry/tag",
            "net.minecraft.tags" to "net.minecraft.registry.tag",
            "Mob" to "MobEntity",
            "tickCount" to "age",
            "hurt" to "damage",
        )

        private fun toYarn(text: String) = YARN_NAMES.fold(text) { t, (mojmap, yarn) -> t.replace(mojmap, yarn) }
        private fun toYarn(files: Map<String, String>) = files.entries.associate { (p, t) -> toYarn(p) to toYarn(t) }

        /** One class: official name, intermediary number, mojmap name, and its members. */
        private class Named(val obf: String, val id: Int, val mojmap: String, vararg val members: String)

        /** A member is `m|f descriptor official intermediary mojmap`. An override has no intermediary. */
        private fun classes(withMob: Boolean) = listOfNotNull(
            Named("a", 1, "net/minecraft/world/entity/Entity", "f I b field_1 tickCount", "m ()V a method_1 tick", "m (I)Z b method_2 hurt"),
            Named("a\$a", 2, "net/minecraft/world/entity/Entity\$Pose", "f La\$a; a field_2 STANDING"),
            Named("b", 3, "net/minecraft/world/entity/LivingEntity", "f Ljava/lang/String; c field_3 held", "m ()V a - tick"),
            Named("c", 4, "net/minecraft/tags/ItemTags", "f Ljava/lang/String; a field_4 PLANKS"),
            Named("d", 5, "net/minecraft/world/entity/Mob", "m (I)V a method_5 wander").takeIf { withMob },
        )

        private fun mojmapTiny(withMob: Boolean) = buildString {
            append("tiny\t2\t0\tofficial\tnamed\n")
            for (c in classes(withMob)) {
                append("c\t${c.obf}\t${c.mojmap}\n")
                c.members.map { it.split(' ') }.forEach { (kind, desc, obf, _, name) -> append("\t$kind\t$desc\t$obf\t$name\n") }
            }
        }

        private fun yarnTiny(withMob: Boolean) = buildString {
            append("tiny\t2\t0\tofficial\tintermediary\tnamed\n")
            for (c in classes(withMob)) {
                val nested = c.obf.contains('$')
                val intermediary = if (nested) "net/minecraft/class_1\$class_${c.id}" else "net/minecraft/class_${c.id}"
                append("c\t${c.obf}\t$intermediary\t${toYarn(c.mojmap)}\n")
                c.members.map { it.split(' ') }.filter { it[3] != "-" }.forEach { (kind, desc, obf, inter, name) ->
                    append("\t$kind\t$desc\t$obf\t$inter\t${toYarn(name)}\n")
                }
            }
        }

        private fun sources(tickStep: Int, withMob: Boolean): Map<String, String> = listOfNotNull(
            "net/minecraft/world/entity/Entity.java" to """
                package net.minecraft.world.entity;

                public class Entity {
                    public int tickCount;

                    public Entity() {
                        this.tick();
                    }

                    public void tick() {
                        this.tickCount += $tickStep;
                    }

                    public boolean hurt(int amount) {
                        return amount > 0;
                    }

                    public enum Pose {
                        STANDING;
                    }
                }
            """,
            "net/minecraft/world/entity/LivingEntity.java" to """
                package net.minecraft.world.entity;

                import net.minecraft.tags.ItemTags;

                public class LivingEntity extends Entity {
                    private String held = ItemTags.PLANKS;

                    @Override
                    public void tick() {
                        super.tick();
                        this.hurt(1);
                    }
                }
            """,
            "net/minecraft/tags/ItemTags.java" to """
                package net.minecraft.tags;

                public final class ItemTags {
                    public static final String PLANKS = String.valueOf("planks");
                }
            """,
            ("net/minecraft/world/entity/Mob.java" to """
                package net.minecraft.world.entity;

                public class Mob extends LivingEntity {
                    public void wander(int steps) {
                        this.hurt(steps);
                    }
                }
            """).takeIf { withMob },
        ).associate { (path, text) -> path to text.trimIndent() + "\n" }
    }
}
