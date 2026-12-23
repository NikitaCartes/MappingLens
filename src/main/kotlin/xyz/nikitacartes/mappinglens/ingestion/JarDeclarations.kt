package xyz.nikitacartes.mappinglens.ingestion

import org.objectweb.asm.ClassReader
import org.objectweb.asm.ClassVisitor
import org.objectweb.asm.FieldVisitor
import org.objectweb.asm.MethodVisitor
import org.objectweb.asm.Opcodes
import xyz.nikitacartes.mappinglens.service.Descriptors
import java.nio.file.Path
import java.util.zip.ZipFile

/** What one class file declares, in the names of its own jar. */
data class ClassHeader(
    val access: Int,
    /** Direct supertypes, superclass first. */
    val supertypes: List<String>,
    /** The access flags of every declared method and field, by `name:descriptor`. */
    val members: Map<String, Int>,
)

/**
 * Adds to the joined mappings what only the jar knows: the declarations that the mapping files leave
 * out, the names of those declarations, and the access flags.
 *
 * Intermediary and yarn name a method only in the class that first declares it, and they do not list
 * a class or a member that keeps its official name. A remapped jar carries all of these names. Mojmap
 * lists every declaration, so a version without a mojmap file has no row for an override either.
 */
object JarDeclarations {

    private const val NOT_INHERITED = Opcodes.ACC_PRIVATE or Opcodes.ACC_STATIC

    /** Every class of [jar] by its internal name. */
    fun scan(jar: Path): Map<String, ClassHeader> = ZipFile(jar.toFile()).use { zip ->
        zip.entries().asSequence()
            .filter { !it.isDirectory && it.name.endsWith(".class") }
            .associate { entry ->
                val collector = Collector()
                zip.getInputStream(entry).use { ClassReader(it) }
                    .accept(collector, ClassReader.SKIP_CODE or ClassReader.SKIP_DEBUG or ClassReader.SKIP_FRAMES)
                collector.name to ClassHeader(collector.access, collector.supertypes, collector.members)
            }
    }

    /** What the official names of a version are. */
    enum class Official {
        /** Obfuscated names, and a mojmap file lists every declaration. */
        LISTED,

        /** Obfuscated names, and only intermediary or yarn describe them. */
        UNLISTED,

        /** The Mojang names themselves, as in every release after 1.21.11. */
        MOJMAP,
    }

    /**
     * [classes] with the declarations of [headers] added, the missing names filled in and the access
     * flags set. A version without yarn gets no yarn name, which is what [hasYarn] tells, and
     * [hasIntermediary] tells the same for intermediary.
     *
     * Pure over its arguments, so it is unit-testable without a jar.
     */
    fun join(
        classes: List<UnifiedClassEntry>,
        headers: Map<String, ClassHeader>,
        official: Official,
        hasIntermediary: Boolean,
        hasYarn: Boolean,
    ): List<UnifiedClassEntry> {
        fun declared(key: String) = UnifiedMemberEntry(
            obfName = key.substringBefore(':'), obfDesc = key.substringAfter(':'),
            intermediaryName = null, intermediaryDesc = null, yarnName = null,
            mojmapName = key.substringBefore(':').takeIf { official == Official.MOJMAP },
        )
        fun UnifiedClassEntry.withDeclared(): UnifiedClassEntry {
            val missing = headers[this.official]?.members.orEmpty().keys -
                (methods.asSequence() + fields).mapTo(HashSet()) { it.key }
            val (moreMethods, moreFields) = missing.map(::declared).partition { it.obfDesc!!.startsWith('(') }
            return copy(methods = methods + moreMethods, fields = fields + moreFields)
        }
        val known = classes.mapTo(HashSet()) { it.official }
        val all = when (official) {
            Official.LISTED -> classes
            Official.UNLISTED -> classes.map { it.withDeclared() }
            Official.MOJMAP -> (classes + headers.keys.filter { it !in known }.map {
                UnifiedClassEntry(it, null, null, it, emptyList(), emptyList(), CorrespondenceResolver.PRESENCE_MOJMAP_ONLY)
            }).map { it.withDeclared() }
        }

        val named = all.map { cls ->
            // The official name is the name in every namespace when the obfuscation kept it.
            val kept = keptName(cls.obfName, cls.mojmapName)
            val yarn = cls.yarnName ?: kept.takeIf { hasYarn }
            cls.copy(
                intermediaryName = cls.intermediaryName ?: kept.takeIf { hasIntermediary },
                yarnName = yarn,
                presence = if (yarn != null && cls.mojmapName != null) CorrespondenceResolver.PRESENCE_BOTH else cls.presence,
                access = headers[cls.official]?.access,
            )
        }
        val intermediaryOf = named.associate { it.official to it.intermediaryName }
        val methodsOf = all.associate { cls -> cls.official to cls.methods.associateBy { it.key } }

        fun complete(member: UnifiedMemberEntry, header: ClassHeader?, inherited: UnifiedMemberEntry?): UnifiedMemberEntry {
            val kept = keptName(member.obfName, member.mojmapName)
            val intermediary = member.intermediaryName ?: inherited?.intermediaryName ?: kept.takeIf { hasIntermediary }
            return member.copy(
                intermediaryName = intermediary,
                intermediaryDesc = member.intermediaryDesc
                    ?: member.obfDesc?.takeIf { intermediary != null }?.let { d -> Descriptors.mapTypes(d) { intermediaryOf[it] } },
                yarnName = member.yarnName ?: inherited?.yarnName ?: kept.takeIf { hasYarn },
                access = header?.members?.get(member.key),
                overrides = member.intermediaryName == null && inherited != null,
            )
        }

        // A declaration that no namespace names is a synthetic one that the obfuscation renamed.
        fun UnifiedMemberEntry.hasName() = intermediaryName != null || yarnName != null || mojmapName != null

        // Yarn lists a bridge method a second time, with its intermediary name as the official one.
        // The jar has no such method, and the row of the real one carries the same names.
        fun UnifiedMemberEntry.isListedTwice(header: ClassHeader?) =
            header != null && obfName != null && obfName == intermediaryName && key !in header.members

        return named.map { cls ->
            val header = headers[cls.official]
            cls.copy(
                methods = cls.methods.filterNot { it.isListedTwice(header) }.map { m ->
                    val inherited = if (m.intermediaryName != null) null else inheritedFrom(cls.official, m.key, headers, methodsOf)
                    complete(m, header, inherited)
                }.filter { it.hasName() },
                fields = cls.fields.map { complete(it, header, null) }.filter { it.hasName() },
            )
        }
    }

    /** The nearest declaration of [key] above [owner] that the mappings name, or null. */
    private fun inheritedFrom(
        owner: String?,
        key: String,
        headers: Map<String, ClassHeader>,
        methodsOf: Map<String?, Map<String, UnifiedMemberEntry>>,
    ): UnifiedMemberEntry? {
        val header = headers[owner] ?: return null
        val access = header.members[key] ?: return null
        if (access and NOT_INHERITED != 0 || key.startsWith("<")) return null
        val seen = HashSet<String>()
        val queue = ArrayDeque(header.supertypes)
        while (queue.isNotEmpty()) {
            val next = queue.removeFirst()
            // A library class has no header here and no name to pass on.
            val parent = headers[next].takeIf { seen.add(next) } ?: continue
            val declared = parent.members[key]
            if (declared != null && declared and NOT_INHERITED == 0) {
                methodsOf[next]?.get(key)?.takeIf { it.intermediaryName != null }?.let { return it }
            }
            queue += parent.supertypes
        }
        return null
    }

    /**
     * The official name when the obfuscation kept it, or null. Without a mojmap name to compare with,
     * the form of the name decides: an obfuscated member name has one or two letters, and a `_` after
     * them when it overrides a name from another jar.
     */
    private fun keptName(official: String?, mojmap: String?): String? =
        if (mojmap != null) mojmap.takeIf { official == null || official == it }
        else official?.takeIf { '/' in it || it.removeSuffix("_").length > 2 }

    /** The name in the jar. An entry read from an unobfuscated jar alone carries it as the mojmap name. */
    private val UnifiedClassEntry.official: String? get() = obfName ?: mojmapName
    private val UnifiedMemberEntry.key: String get() = "${obfName ?: mojmapName}:$obfDesc"

    private class Collector : ClassVisitor(Opcodes.ASM9) {
        lateinit var name: String
        var access = 0
        var supertypes: List<String> = emptyList()
        val members = LinkedHashMap<String, Int>()

        override fun visit(version: Int, access: Int, name: String, sig: String?, superName: String?, interfaces: Array<String>?) {
            this.name = name
            // ACC_SUPER has the value of `synchronized` and says nothing about the source.
            this.access = access and Opcodes.ACC_SUPER.inv()
            supertypes = listOfNotNull(superName) + interfaces.orEmpty()
        }

        /** The header of a nested class cannot say private, protected or static. Its own row here can. */
        override fun visitInnerClass(name: String, outerName: String?, innerName: String?, access: Int) {
            if (name == this.name) this.access = access
        }

        override fun visitMethod(access: Int, name: String, desc: String, sig: String?, ex: Array<String>?): MethodVisitor? {
            members["$name:$desc"] = access
            return null
        }

        override fun visitField(access: Int, name: String, desc: String, sig: String?, value: Any?): FieldVisitor? {
            members["$name:$desc"] = access
            return null
        }
    }
}
