package xyz.nikitacartes.mappinglens.db

import xyz.nikitacartes.mappinglens.config.lruCache
import xyz.nikitacartes.mappinglens.ingestion.CorrespondenceResolver
import xyz.nikitacartes.mappinglens.ingestion.Names
import xyz.nikitacartes.mappinglens.service.Descriptors

/** One version of the catalog. */
data class VersionRow(
    /** Small and never given to another version, because the version sets of the index count with it. */
    val id: Int,
    val versionId: String,
    val releaseType: String,
    val releaseTime: String? = null,
    val protocolVersion: Int? = null,
    /** The other numbers of the `version.json` in the game jar. Null on a version from before 18w47b. */
    val dataVersion: Int? = null,
    val resourcePackVersion: String? = null,
    val dataPackVersion: String? = null,
    val javaVersion: Int? = null,
    val indexedAt: String,
    val hasYarn: Boolean = false,
    val hasMojmap: Boolean = false,
    val hasIntermediary: Boolean = false,
    /** Rank of this version in canonical semver order. A lower rank is an older version. */
    val sortIndex: Int? = null,
    /**
     * The version this one is a re-indexing of, or null when it is a version in its own right.
     * `1.21.11_unobfuscated` is the same build as `1.21.11`, read from the pre-deobfuscated jar of
     * Mojang, so the two are neighbours in semver order and every walk over the versions would report
     * the pair as a change. Endpoints that walk versions skip these rows unless asked for them. A
     * direct lookup by id still answers.
     */
    val variantOf: String? = null,
    val classCount: Int = 0,
    val methodCount: Int = 0,
    val fieldCount: Int = 0,
    /**
     * The files this version was read from, one for each line, and the format of the rows. Null marks
     * a version with a source scan that failed. A version with a file or a format that is not listed
     * here is read again. See GitCraftStore.inputs.
     */
    val inputs: String? = null,
) {
    /** Whether the version has names in [namespace]. Every version has the obfuscated ones. */
    fun hasNamespace(namespace: String): Boolean = when (namespace) {
        "yarn" -> hasYarn
        "mojmap" -> hasMojmap
        "intermediary" -> hasIntermediary
        else -> true
    }
}

/** The version sets of one kind of content: the bit of a version is set when the version holds the content. */
typealias VersionSets = Array<LongArray?>

/**
 * The names of every version, in memory.
 *
 * Most classes stay the same from one version to the next, so a class with its members is stored one
 * time and a version is a list of the numbers of its classes. The names of all 555 versions take about
 * as much memory in this form as three versions take without it. The obfuscated names do change with
 * each version, so they are kept apart from the rest, and the lists of them are shared in the same way.
 *
 * An index never changes. [IndexFile] makes a new one when the file changes.
 */
class MappingIndex internal constructor(
    val strings: StringTable,
    /** Every version from the oldest to the newest. A version without a rank comes last. */
    val versions: List<VersionRow>,
    internal val classes: ClassContents,
    /** The obfuscated names of the members of one class, in the order of its members. */
    internal val officialMembers: Array<IntArray?>,
    internal val lists: Map<Int, ClassList>,
    /** The path of each source text. */
    internal val textPaths: IntArray,
    internal val parts: Map<PartKey, Part>,
    internal val sets: Map<String, VersionSets>,
) {
    /** The part [kind] of a version, such as `names` or `decls-yarn`. */
    internal data class PartKey(val version: Int, val kind: String)

    /** [jar] is the stamp of the jar that the part was read from, see [IndexFile.stamp]. */
    internal class Part(val id: Int, val jar: String?)

    /** The words of the names. A new index takes them when the first search asks for them. */
    internal val words by lazy { NameWords(this) }

    private val byId = versions.associateBy { it.versionId }
    private val views = lruCache<Int, VersionNames>(16)

    fun version(versionId: String): VersionRow? = byId[versionId]

    /** The classes of [version]. */
    fun names(version: VersionRow): VersionNames =
        views[version.id] ?: VersionNames(this, version, lists[version.id] ?: ClassList.EMPTY).also { views[version.id] = it }

    fun names(versionId: String): VersionNames? = byId[versionId]?.let(::names)

    /** The version that an answer reads when the caller names none, or null when the index is empty. */
    val latestRelease: VersionRow? by lazy {
        val alone = versions.filter { it.variantOf == null }.sortedWith(NEWEST_FIRST)
        alone.firstOrNull { it.releaseType == "release" } ?: alone.firstOrNull()
    }

    /** Whether the index holds the part [kind] of [version]. */
    fun holds(version: VersionRow, kind: String): Boolean = PartKey(version.id, kind) in parts

    /** Whether [version] holds the content [id] of [kind]. */
    fun holds(version: VersionRow, kind: String, id: Int): Boolean = holders(kind, id).holds(version.id)

    /** The versions that hold the content [id] of [kind]. */
    internal fun holders(kind: String, id: Int): LongArray? = sets[kind]?.getOrNull(id)

    companion object {
        /** A version without a rank comes last here too, so this is not [versions] in reverse. */
        val NEWEST_FIRST: Comparator<VersionRow> = compareByDescending<VersionRow> { it.sortIndex ?: -1 }.thenByDescending { it.versionId }

        internal const val NAMES = "names"
        internal val EMPTY = MappingIndex(
            StringTable(), emptyList(), ClassContents.EMPTY, emptyArray(), emptyMap(), IntArray(0), emptyMap(), emptyMap(),
        )
    }
}

internal fun LongArray?.holds(version: Int): Boolean =
    this != null && version shr 6 < size && this[version shr 6] and (1L shl version) != 0L

internal fun LongArray?.holdsAny(versions: LongArray): Boolean =
    this != null && (0 until minOf(size, versions.size)).any { this[it] and versions[it] != 0L }

/** The set with the bits of [versions]. */
internal fun versionSet(versions: List<VersionRow>): LongArray =
    LongArray((versions.maxOfOrNull { it.id } ?: 0) / 64 + 1).also { set ->
        versions.forEach { set[it.id shr 6] = set[it.id shr 6] or (1L shl it.id) }
    }

/** Every distinct class, each column by the number of the class. */
internal class ClassContents(
    val size: Int,
    val intermediary: IntArray,
    val yarn: IntArray,
    val mojmap: IntArray,
    /** The access flags or [NO_ACCESS], and the presence above them. */
    val flags: IntArray,
    /** How many of the [members] are methods. They come first. */
    val methods: IntArray,
    /** The members of the class, [WIDTH] numbers for each. */
    val members: Array<IntArray?>,
) {
    fun grown(size: Int) = ClassContents(
        size, intermediary.copyOf(size), yarn.copyOf(size), mojmap.copyOf(size), flags.copyOf(size),
        methods.copyOf(size), members.copyOf(size),
    )

    companion object {
        const val INTERMEDIARY = 0
        const val INTERMEDIARY_DESC = 1
        const val STABLE_DESC = 2
        const val YARN = 3
        const val MOJMAP = 4
        const val FLAGS = 5
        const val WIDTH = 6

        const val ACCESS = (1 shl 24) - 1
        const val NO_ACCESS = 1 shl 24
        const val OVERRIDES = 1 shl 25
        const val PRESENCE_SHIFT = 26
        val PRESENCES = listOf(
            CorrespondenceResolver.PRESENCE_BOTH, CorrespondenceResolver.PRESENCE_YARN_ONLY, CorrespondenceResolver.PRESENCE_MOJMAP_ONLY,
        )

        val EMPTY = ClassContents(0, IntArray(0), IntArray(0), IntArray(0), IntArray(0), IntArray(0), emptyArray())
    }
}

/** The classes of one version, each column by the position of the class. */
internal class ClassList(
    /** The number of the class in [ClassContents]. */
    val contents: IntArray,
    val official: IntArray,
    /** The number of the list in [MappingIndex.officialMembers]. */
    val officialMembers: IntArray,
    /**
     * The obfuscated descriptors that the stable descriptor does not give back, as a position, a
     * member and a descriptor for each. No known version has one.
     */
    val officialDescs: IntArray,
) {
    companion object {
        val EMPTY = ClassList(IntArray(0), IntArray(0), IntArray(0), IntArray(0))
    }
}

/** A class of one version. */
class ClassRow internal constructor(val names: VersionNames, val position: Int) {
    /** The number of the names and the members of the class. Equal classes of two versions have the same number. */
    internal val content = names.list.contents[position]
    private val strings get() = names.index.strings
    private val classes get() = names.index.classes

    val obfuscated: String? get() = strings[names.list.official[position]]
    val intermediary: String? get() = strings[classes.intermediary[content]]
    val yarn: String? get() = strings[classes.yarn[content]]
    val mojmap: String? get() = strings[classes.mojmap[content]]
    val simpleName: String? get() = Names.simpleName(yarn ?: mojmap ?: intermediary)

    /** The side of the Yarn and Mojmap correspondence, see [CorrespondenceResolver]. */
    val presence: String get() = ClassContents.PRESENCES[classes.flags[content] ushr ClassContents.PRESENCE_SHIFT]

    /** The access flags of the class file. Null when the store held no jar of the version. */
    val access: Int? get() = accessOf(classes.flags[content])

    fun name(namespace: String): String? = strings[names.column(namespace, content, position)]

    val methods: List<MemberRow> get() = List(classes.methods[content]) { MemberRow(this, it) }
    val fields: List<MemberRow> get() = (classes.methods[content] until memberCount).map { MemberRow(this, it) }

    /** The access flags of the methods that have them, by the `name:descriptor` of [namespace]. */
    fun methodAccess(namespace: String): Map<String, Int> = buildMap {
        for (method in methods) put("${method.name(namespace) ?: continue}:${method.desc(namespace)}", method.access ?: continue)
    }

    internal val memberCount: Int get() = classes.members[content]!!.size / ClassContents.WIDTH
    internal val methodCount: Int get() = classes.methods[content]
    internal fun column(member: Int, column: Int): Int = classes.members[content]!![member * ClassContents.WIDTH + column]
    internal fun official(member: Int): Int = names.index.officialMembers[names.list.officialMembers[position]]!![member]

    override fun equals(other: Any?) = other is ClassRow && other.position == position && other.names.version.id == names.version.id
    override fun hashCode() = position
}

/** A method or a field of a class of one version. */
class MemberRow internal constructor(val owner: ClassRow, private val at: Int) {
    private val strings get() = owner.names.index.strings

    val isMethod: Boolean get() = at < owner.methodCount
    val kind: String get() = if (isMethod) "method" else "field"
    val obfuscated: String? get() = strings[owner.official(at)]
    val obfuscatedDesc: String? get() = owner.names.officialDesc(owner.position, at, stableDesc)
    val intermediary: String? get() = strings[owner.column(at, ClassContents.INTERMEDIARY)]
    val intermediaryDesc: String? get() = strings[owner.column(at, ClassContents.INTERMEDIARY_DESC)]

    /**
     * The obfuscated descriptor with each class under its intermediary name, or its mojmap name where
     * it has no other. It names the same types in every version, so two versions can be compared on it.
     */
    val stableDesc: String? get() = strings[owner.column(at, ClassContents.STABLE_DESC)]
    val yarn: String? get() = strings[owner.column(at, ClassContents.YARN)]
    val mojmap: String? get() = strings[owner.column(at, ClassContents.MOJMAP)]
    val simpleName: String? get() = yarn ?: mojmap ?: intermediary

    /** The name that the member keeps from one version to the next. */
    val stableName: String? get() = intermediary ?: mojmap ?: obfuscated
    val access: Int? get() = accessOf(owner.column(at, ClassContents.FLAGS))

    /** True when the mappings name this method only in a supertype, see JarDeclarations. */
    val overrides: Boolean get() = owner.column(at, ClassContents.FLAGS) and ClassContents.OVERRIDES != 0

    fun name(namespace: String): String? = when (namespace) {
        "yarn" -> yarn
        "mojmap" -> mojmap
        "intermediary" -> intermediary
        else -> obfuscated
    }

    /** The descriptor with the class names of [namespace]. A class without such a name keeps the obfuscated one. */
    fun desc(namespace: String): String? = when (namespace) {
        "intermediary" -> intermediaryDesc
        "obfuscated" -> obfuscatedDesc
        else -> owner.names.namedDesc(obfuscatedDesc, namespace)
    }

    companion object {
        /** The order in which the members of one class are listed. */
        val BY_NAME: Comparator<MemberRow> = compareBy({ it.stableName }, { it.stableDesc })
    }
}

private fun accessOf(flags: Int): Int? =
    if (flags and ClassContents.NO_ACCESS != 0) null else flags and ClassContents.ACCESS

/** The classes of one version, by position and by name. */
class VersionNames internal constructor(
    internal val index: MappingIndex,
    val version: VersionRow,
    internal val list: ClassList,
) {
    private val strings get() = index.strings

    /** Every class, in the order the indexer read them. */
    val classes: List<ClassRow> get() = List(list.contents.size) { ClassRow(this, it) }
    val size: Int get() = list.contents.size

    /** The number of the name that the class [content] at [position] has in [namespace]. */
    internal fun column(namespace: String, content: Int, position: Int): Int = when (namespace) {
        "yarn" -> index.classes.yarn[content]
        "mojmap" -> index.classes.mojmap[content]
        "intermediary" -> index.classes.intermediary[content]
        else -> list.official[position]
    }

    /** The classes that have the name [name] in [namespace]. There is more than one only by accident. */
    fun classesNamed(namespace: String, name: String): List<ClassRow> {
        val id = strings.find(name)
        if (id <= 0) return emptyList()
        return list.contents.indices.filter { column(namespace, list.contents[it], it) == id }.map { ClassRow(this, it) }
    }

    fun classNamed(namespace: String, name: String): ClassRow? = classesNamed(namespace, name).firstOrNull()

    /** The classes whose name in [namespace] is [simpleName] in any package. */
    fun classesInAnyPackage(namespace: String, simpleName: String): List<ClassRow> =
        list.contents.indices.filter { strings[column(namespace, list.contents[it], it)]?.endsWith("/$simpleName") == true }
            .map { ClassRow(this, it) }

    /** The methods or the fields that have the name [name] in [namespace], in the order of the classes. */
    fun membersNamed(namespace: String, name: String, methods: Boolean): List<MemberRow> {
        val id = strings.find(name)
        if (id <= 0) return emptyList()
        val column = memberColumn(namespace)
        val classes = index.classes
        return buildList {
            list.contents.forEachIndexed { position, content ->
                val members = if (column < 0) index.officialMembers[list.officialMembers[position]]!! else classes.members[content]!!
                val width = if (column < 0) 1 else ClassContents.WIDTH
                val range = if (methods) 0 until classes.methods[content] else classes.methods[content] until members.size / width
                for (at in range) if (members[at * width + maxOf(column, 0)] == id) add(MemberRow(ClassRow(this@VersionNames, position), at))
            }
        }
    }

    /** The column of [ClassContents] that holds the member names of [namespace], or -1 for the obfuscated ones. */
    internal fun memberColumn(namespace: String): Int = when (namespace) {
        "yarn" -> ClassContents.YARN
        "mojmap" -> ClassContents.MOJMAP
        "intermediary" -> ClassContents.INTERMEDIARY
        else -> -1
    }

    /** The first class position by the name in [namespace], for a caller that asks for many. */
    internal fun positions(namespace: String): IntMap = byName.computeIfAbsent(namespace) {
        IntMap(size).also { map ->
            for (at in list.contents.indices.reversed()) {
                val id = column(namespace, list.contents[at], at)
                if (id != 0) map[id] = at
            }
        }
    }

    /** The same class as [classNamed] gives, for a caller that asks for many. */
    fun classAt(namespace: String, name: String): ClassRow? {
        val id = strings.find(name)
        val at = if (id <= 0) -1 else positions(namespace)[id]
        return if (at < 0) null else ClassRow(this, at)
    }

    private val byName = java.util.concurrent.ConcurrentHashMap<String, IntMap>()

    /** [name] as the class is called in [to], or null when no class of the version is called so in [from]. */
    fun rename(name: String, from: String, to: String): String? {
        val id = strings.find(name)
        val at = if (id <= 0) -1 else positions(from)[id]
        return if (at < 0) null else strings[column(to, list.contents[at], at)]
    }

    /** The obfuscated descriptor [desc] with the class names of [namespace]. */
    fun namedDesc(desc: String?, namespace: String): String? =
        desc?.let { d -> Descriptors.mapTypes(d) { rename(it, "obfuscated", namespace) } }

    /** The stable name of a class is its intermediary name, or its mojmap name where it has no other. */
    internal fun stable(content: Int): Int =
        index.classes.intermediary[content].let { if (it != 0) it else index.classes.mojmap[content] }

    private val byStable by lazy {
        IntMap(size).also { map ->
            for (at in list.contents.indices.reversed()) stable(list.contents[at]).let { if (it != 0) map[it] = at }
        }
    }

    internal fun officialDesc(position: Int, member: Int, stableDesc: String?): String? {
        for (i in list.officialDescs.indices step 3) {
            if (list.officialDescs[i] == position && list.officialDescs[i + 1] == member) return strings[list.officialDescs[i + 2]]
        }
        return stableDesc?.let { desc ->
            Descriptors.mapTypes(desc) { type ->
                val id = strings.find(type)
                val at = if (id <= 0) -1 else byStable[id]
                if (at < 0) null else strings[list.official[at]]
            }
        }
    }
}
