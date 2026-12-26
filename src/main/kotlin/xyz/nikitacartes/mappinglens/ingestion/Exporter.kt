package xyz.nikitacartes.mappinglens.ingestion

import org.slf4j.LoggerFactory
import xyz.nikitacartes.mappinglens.config.AppConfig
import xyz.nikitacartes.mappinglens.db.IndexFile
import xyz.nikitacartes.mappinglens.db.ResourceIndex
import xyz.nikitacartes.mappinglens.db.StoreFiles
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import java.sql.DriverManager
import kotlin.io.path.exists
import kotlin.io.path.isDirectory
import kotlin.io.path.name

/**
 * Copies everything that `serve` reads into one folder. A second server runs from a copy of the folder
 * and needs neither the store nor GitCraft. The folder has the layout of the `/data` volume.
 *
 * A server can run from the source meanwhile. A second export into the same folder changes only what is
 * new, so a copy with rsync sends little.
 */
class Exporter(private val config: AppConfig) {
    private val log = LoggerFactory.getLogger(Exporter::class.java)

    fun run(target: Path) {
        val databases = listOf(IndexFile.path(config.databasePath), ResourceIndex.path(config.databasePath), StoreFiles.jarsPack(config.databasePath))
        databases.filter { it.exists() }.forEach { copyDatabase(it, target.resolve("index").resolve(it.name)) }

        val repositories = mapOf("repos/yarn" to config.sources.yarnRepo, "repos/mojmap" to config.sources.mojmapRepo, "mcmeta" to config.resources.repo)
        for ((name, path) in repositories) {
            if (path.isNotBlank() && Paths.get(path).isDirectory()) copyRepository(Paths.get(path).toAbsolutePath(), target.resolve(name))
        }
        log.info("Exported to {}", target)
    }

    /** `VACUUM INTO` writes one consistent state, also when another process adds to the file. */
    private fun copyDatabase(from: Path, to: Path) {
        log.info("Copying {}", from.name)
        Files.createDirectories(to.parent)
        val new = to.resolveSibling("${to.name}.new")
        Files.deleteIfExists(new)
        DriverManager.getConnection("jdbc:sqlite:$from").use { conn ->
            conn.prepareStatement("VACUUM INTO ?").use { it.setString(1, new.toString()); it.execute() }
        }
        Files.move(new, to, REPLACE_EXISTING, ATOMIC_MOVE)
    }

    /** A bare repository with the branches and the tags of [from]. The clone of mcmeta has its branches under `origin`. */
    private fun copyRepository(from: Path, to: Path) {
        log.info("Copying the repository {}", from)
        val isNew = !to.exists()
        if (isNew) git("init", "-q", "--bare", to.toString())
        git(
            "-C", to.toString(), "fetch", "-q", "--prune", "--no-tags", "--update-head-ok", from.toString(),
            "+refs/tags/*:refs/tags/*", "+refs/heads/*:refs/heads/*", "+refs/remotes/origin/*:refs/remotes/origin/*",
        )
        // New deltas take four minutes for mcmeta and save a sixth of its size. A later export adds a small pack.
        if (isNew) git("-C", to.toString(), "-c", "pack.threads=4", "-c", "pack.windowMemory=512m", "repack", "-a", "-d", "-q", "-F", "--window=50", "--depth=50")
        // nginx serves the repositories as files. A git client then reads the branches, the tags and the packs from
        // the lists that this command writes.
        git("-C", to.toString(), "update-server-info")
    }

    private fun git(vararg args: String) {
        val exit = ProcessBuilder(listOf("git") + args).inheritIO().start().waitFor()
        check(exit == 0) { "git ${args.joinToString(" ")} failed with code $exit" }
    }
}
