package xyz.nikitacartes.mappinglens.db

import xyz.nikitacartes.mappinglens.db.IndexFile.Companion.rows
import xyz.nikitacartes.mappinglens.model.ResourceVersion
import java.sql.Connection

/**
 * The versions and the files of the resource index in memory, about 30 MB for four branches of 479
 * versions. The texts for the search stay in SQLite.
 */
class ResourceFiles(conn: Connection) {
    /** The newest version first. */
    val versions: List<ResourceVersion>
    private val ords = HashMap<String, Int>()
    private val branches: Map<String, List<File>>

    /** The names of the versions by their rank. */
    val names: Map<Int, String>

    class Blob(val sha: String, val size: Long)

    /** The content [blob] of a file, from the version [from] to the version [to]. Both ranks are inclusive. */
    class Run(val blob: Blob, val from: Int, val to: Int)

    /** One path of a branch with all its contents, the oldest first. */
    class File(val path: String, val runs: List<Run>) {
        fun at(ord: Int): Blob? = runs.firstOrNull { ord in it.from..it.to }?.blob
    }

    init {
        val carriers = conn.rows("SELECT ord, branch FROM branch_versions") { it.getInt(1) to it.getString(2) }
            .groupBy({ it.first }, { it.second })
        versions = conn.rows(
            "SELECT ord, mcmeta_id, name, version_id, release_type, release_time FROM versions ORDER BY ord DESC"
        ) {
            ResourceVersion(
                ord = it.getInt(1),
                mcmetaId = it.getString(2),
                name = it.getString(3),
                versionId = it.getString(4),
                releaseType = it.getString(5),
                releaseTime = it.getString(6),
                branches = carriers[it.getInt(1)]?.sorted().orEmpty(),
            )
        }
        names = versions.associate { it.ord to it.name }
        for (version in versions.asReversed()) {
            listOfNotNull(version.mcmetaId, version.name, version.versionId).forEach { ords.putIfAbsent(it, version.ord) }
        }

        val blobs = conn.rows("SELECT blob_id, sha, size FROM blobs") { it.getInt(1) to Blob(it.getString(2), it.getLong(3)) }.toMap()
        val runs = conn.rows("SELECT path_id, blob_id, from_ord, to_ord FROM ${ResourceIndex.RUNS} ORDER BY path_id, from_ord") {
            it.getInt(1) to Run(blobs.getValue(it.getInt(2)), it.getInt(3), it.getInt(4))
        }.groupBy({ it.first }, { it.second })
        branches = conn.rows("SELECT branch, path, path_id FROM paths") {
            it.getString(1) to File(it.getString(2), runs[it.getInt(3)].orEmpty())
        }.groupBy({ it.first }, { it.second }).mapValues { (_, files) -> files.sortedBy { it.path } }
    }

    /** The rank of a version. A caller can name it by its mcmeta id, its display name or its MappingLens version id. */
    fun ordOf(version: String): Int? = ords[version]

    fun file(branch: String, path: String): File? = under(branch, path).firstOrNull()?.takeIf { it.path == path }

    /** The files of [branch] with a path that starts with [prefix], in the order of their paths. */
    fun under(branch: String, prefix: String): Sequence<File> {
        val files = branches[branch].orEmpty()
        val start = files.binarySearch { it.path.compareTo(prefix) }
        return files.subList(if (start < 0) -start - 1 else start, files.size).asSequence().takeWhile { it.path.startsWith(prefix) }
    }
}
