package xyz.nikitacartes.mappinglens.db

import org.objectweb.asm.ClassReader
import org.objectweb.asm.ClassVisitor
import org.objectweb.asm.FieldVisitor
import org.objectweb.asm.MethodVisitor
import org.objectweb.asm.Opcodes
import java.io.File
import java.util.zip.ZipFile

/** One class of a named jar, in the names of that jar. */
data class ClassDecl(
    /** The ASM access flags of the class header. */
    val access: Int,
    /** Direct supertypes, superclass first, exactly as the class file names them. */
    val supertypes: List<String>,
    /** The classes of the same jar that name this one as a direct supertype, in the order of their names. */
    val subtypes: List<String>,
    /** Every declared method and field, as `name:descriptor`. */
    val members: List<String>,
)

/**
 * What the classes of a named jar declare, and the text of it in the index.
 *
 * The names of the index cannot answer these questions in its place. `exists` is keyed on
 * `owner:name:descriptor` in the target namespace, and the jar is also the only place where the
 * subtype edges are.
 */
object Declarations {

    /**
     * Every class of [jar], with its header, its members and its direct subtypes.
     *
     * Only the class header and the member declarations are parsed, so the scan is a fraction of a
     * full read: `SKIP_CODE` leaves the method bodies, which are the bulk of a class file, unread.
     */
    fun scan(jar: File): Map<String, ClassDecl> {
        val access = LinkedHashMap<String, Int>()
        val supertypes = HashMap<String, List<String>>()
        val members = HashMap<String, MutableList<String>>()
        ZipFile(jar).use { zip ->
            val entries = zip.entries()
            while (entries.hasMoreElements()) {
                val entry = entries.nextElement()
                if (entry.isDirectory || !entry.name.endsWith(".class")) continue
                val bytes = zip.getInputStream(entry).use { it.readBytes() }
                ClassReader(bytes).accept(
                    collector(access, supertypes, members),
                    ClassReader.SKIP_CODE or ClassReader.SKIP_DEBUG or ClassReader.SKIP_FRAMES,
                )
            }
        }
        val subtypes = HashMap<String, MutableList<String>>()
        for ((name, parents) in supertypes) {
            for (parent in parents) {
                if (parent in access) subtypes.getOrPut(parent) { ArrayList() }.add(name)
            }
        }
        return access.mapValues { (name, flags) ->
            ClassDecl(
                access = flags,
                supertypes = supertypes[name].orEmpty(),
                subtypes = subtypes[name].orEmpty().sorted(),
                members = members[name].orEmpty(),
            )
        }
    }

    private fun collector(
        access: MutableMap<String, Int>,
        supertypes: MutableMap<String, List<String>>,
        members: MutableMap<String, MutableList<String>>,
    ): ClassVisitor =
        object : ClassVisitor(Opcodes.ASM9) {
            private lateinit var owner: String

            override fun visit(
                version: Int,
                flags: Int,
                name: String,
                sig: String?,
                superName: String?,
                interfaces: Array<String>?,
            ) {
                owner = name
                access[name] = flags
                val parents = listOfNotNull(superName) + interfaces.orEmpty()
                if (parents.isNotEmpty()) supertypes[name] = parents
            }

            override fun visitMethod(f: Int, name: String, desc: String, sig: String?, ex: Array<String>?): MethodVisitor? {
                members.getOrPut(owner) { ArrayList() }.add("$name:$desc")
                return null
            }

            override fun visitField(f: Int, name: String, desc: String, sig: String?, value: Any?): FieldVisitor? {
                members.getOrPut(owner) { ArrayList() }.add("$name:$desc")
                return null
            }
        }

    /**
     * One class as text: the access flags on the first line, then a line for each supertype prefixed
     * `>`, each subtype prefixed `+` and each member as `name:descriptor`. No Java name starts with
     * `>` or `+`, so the prefixes need no escaping, and `<init>` and `<clinit>` stay unambiguous
     * where a `<` prefix would not. Text of this shape deflates better than any packing worth
     * writing by hand.
     */
    fun encode(decl: ClassDecl): ByteArray {
        val out = StringBuilder()
        out.append(decl.access).append('\n')
        for (parent in decl.supertypes) out.append('>').append(parent).append('\n')
        for (child in decl.subtypes) out.append('+').append(child).append('\n')
        for (member in decl.members) out.append(member).append('\n')
        return out.toString().toByteArray(Charsets.UTF_8)
    }

    fun decode(bytes: ByteArray): ClassDecl {
        val lines = String(bytes, Charsets.UTF_8).removeSuffix("\n").split('\n')
        val supertypes = ArrayList<String>()
        val subtypes = ArrayList<String>()
        val members = ArrayList<String>()
        for (line in lines.drop(1)) {
            when (line.firstOrNull()) {
                '>' -> supertypes.add(line.substring(1))
                '+' -> subtypes.add(line.substring(1))
                else -> members.add(line)
            }
        }
        return ClassDecl(lines[0].toInt(), supertypes, subtypes, members)
    }
}
