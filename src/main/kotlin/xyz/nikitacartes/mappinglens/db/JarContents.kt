package xyz.nikitacartes.mappinglens.db

import xyz.nikitacartes.mappinglens.config.AppConfig
import xyz.nikitacartes.mappinglens.config.lruCache
import xyz.nikitacartes.mappinglens.db.IndexFile.Companion.one
import xyz.nikitacartes.mappinglens.service.ReferenceService
import xyz.nikitacartes.mappinglens.service.Referrers

/**
 * What the named jars declare and what they reference. It comes from the index, a class at a time, or
 * from a scan of the whole jar for a version that the index does not cover. A scan takes up to a
 * second and its result up to 61 MB, so only the last ones are kept.
 */
class JarContents(private val config: AppConfig, private val file: IndexFile) {
    private val declarations = lruCache<Pair<String, String>, Map<String, ClassDecl>>(config.cache.declarations)
    private val references = lruCache<Pair<String, String>, Map<String, Map<String, Referrers>>>(config.cache.referenceIndexes)

    fun names(version: String): VersionNames? = file.index().names(version)

    /** The access flags of the methods of a class in [version], by `name:descriptor`. The declarations do not have them. */
    fun methodAccess(version: String, namespace: String): (String) -> Map<String, Int> {
        val names = names(version)
        return { owner -> names?.classAt(namespace, owner)?.methodAccess(namespace).orEmpty() }
    }

    fun declarations(namespace: String) = Reader("decls", namespace, Declarations::decode, declarations, Declarations::scan)
    fun references(namespace: String) = Reader("refs", namespace, References::decode, references, ReferenceService::scanJar)

    /**
     * Reads one kind of content in one namespace for the length of a request. A request asks for
     * hundreds of classes, and the versions of a range mostly share the content of a class, so what
     * was read is kept until the end.
     */
    inner class Reader<T : Any> internal constructor(
        private val table: String,
        private val namespace: String,
        private val decode: (ByteArray) -> T,
        private val scans: MutableMap<Pair<String, String>, Map<String, T>>,
        private val scan: (Jar) -> Map<String, T>,
    ) : AutoCloseable {
        private val index = file.index()
        private val kind = "$table-$namespace"
        private val conn = file.borrow()
        private val ids = conn.prepareStatement("SELECT id FROM $table WHERE ns = ${IndexWriter.namespaceId(namespace)} AND owner = ?")
        private val data = conn.prepareStatement("SELECT data FROM $table WHERE id = ?")
        private val idsOf = HashMap<Int, List<Int>>()
        private val contents = lruCache<Int, T>(1000)

        // The text of the next version is based on the text of the last one.
        private val texts = lruCache<Int, ByteArray>(16)

        /** Whether the index answers for [version]. Any other version costs a scan. */
        fun covers(version: String): Boolean = index.version(version)?.let { index.holds(it, kind) } ?: false

        /** Whether [version] can be answered at all. */
        fun available(version: String): Boolean = covers(version) || config.sources.remappedJar(version, namespace) != null

        fun get(version: String, owner: String): T? {
            if (!covers(version)) return scanned(version)[owner]
            val row = index.version(version)!!
            val name = index.strings.find(owner)
            if (name <= 0) return null
            val id = idsOf.getOrPut(name) {
                ids.setInt(1, name)
                ids.executeQuery().use { buildList { while (it.next()) add(it.getInt(1)) } }
            }.firstOrNull { index.holds(row, kind, it) } ?: return null
            return contents[id] ?: decode(text(id)).also { contents[id] = it }
        }

        private fun text(id: Int): ByteArray = texts[id] ?: run {
            val stored = data.one(id) { it.getBytes(1) }!!
            inflate(stored).let { if (baseOf(stored) == 0) it else Delta.apply(it, text(baseOf(stored))) }.also { texts[id] = it }
        }

        private fun scanned(version: String): Map<String, T> {
            val key = version to namespace
            scans[key]?.let { return it }
            val jar = config.sources.remappedJar(version, namespace) ?: return emptyMap()
            return config.sources.open(jar).use(scan).also { scans[key] = it }
        }

        override fun close() {
            ids.close()
            data.close()
            file.release(conn)
        }
    }
}

/** The declarations of one version, for a request that walks from class to class. */
class DeclarationLookup(private val reader: JarContents.Reader<ClassDecl>, private val version: String) {

    /** Whether this version can be answered at all, prebuilt or by scanning its jar. */
    val available: Boolean get() = reader.available(version)

    operator fun get(owner: String): ClassDecl? = reader.get(version, owner)

    /** Every supertype of [owner], nearest first. Breadth-first, so a direct parent beats a distant one. */
    fun ancestorsOf(owner: String): List<String> {
        val seenNames = LinkedHashSet<String>()
        val queue = ArrayDeque(this[owner]?.supertypes.orEmpty())
        while (queue.isNotEmpty()) {
            val next = queue.removeFirst()
            if (!seenNames.add(next)) continue
            queue.addAll(this[next]?.supertypes.orEmpty())
        }
        return seenNames.toList()
    }
}
