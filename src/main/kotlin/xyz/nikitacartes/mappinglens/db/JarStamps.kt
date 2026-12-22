package xyz.nikitacartes.mappinglens.db

import java.nio.file.Files
import java.nio.file.Path
import java.sql.Connection
import kotlin.io.path.name

/**
 * Which jar each (version, namespace) pair of a prebuilt index was read from.
 *
 * A new yarn build replaces the named jar of a version that is already indexed. A pair that is only
 * marked as built then keeps the names of the old build, and every class the new build named is
 * missing from it. The stamp sits in a nullable column of the `*_built` table, so the server reads a
 * file without the column as before, and a null means that the pair was built before the stamps.
 */
internal object JarStamps {
    const val DECLARATIONS = "decls_built"
    const val REFERENCES = "refs_built"

    /** The identity of [jar]. GitCraft puts the ids of the inputs in the name, and a copy keeps both. */
    fun of(jar: Path): String = "${jar.name}|${Files.size(jar)}"

    /** Adds the column to a file built before it existed. */
    fun addColumn(conn: Connection, table: String) = conn.createStatement().use { st ->
        val present = st.executeQuery("SELECT 1 FROM pragma_table_info('$table') WHERE name = 'jar'").use { it.next() }
        if (!present) st.execute("ALTER TABLE $table ADD COLUMN jar TEXT;")
    }

    /** Every built pair of [table] with its stamp. */
    fun read(conn: Connection, table: String): Map<Pair<String, String>, String?> =
        conn.createStatement().use { st ->
            st.executeQuery("SELECT version, ns, jar FROM $table").use { rs ->
                buildMap { while (rs.next()) put(rs.getString(1) to rs.getString(2), rs.getString(3)) }
            }
        }

    /** Records [stamp] for a pair that is built. The caller commits. */
    fun write(conn: Connection, table: String, version: String, namespace: String, stamp: String) {
        conn.prepareStatement("UPDATE $table SET jar = ? WHERE version = ? AND ns = ?").use { ps ->
            ps.setString(1, stamp); ps.setString(2, version); ps.setString(3, namespace); ps.executeUpdate()
        }
    }
}
