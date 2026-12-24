package xyz.nikitacartes.mappinglens.service

import xyz.nikitacartes.mappinglens.db.ClassRow
import xyz.nikitacartes.mappinglens.db.DeclarationLookup
import xyz.nikitacartes.mappinglens.db.IndexFile
import xyz.nikitacartes.mappinglens.db.JarContents
import xyz.nikitacartes.mappinglens.db.MemberRow
import xyz.nikitacartes.mappinglens.db.NameWords
import xyz.nikitacartes.mappinglens.db.VersionNames
import xyz.nikitacartes.mappinglens.ingestion.Names
import xyz.nikitacartes.mappinglens.model.ClassRef
import xyz.nikitacartes.mappinglens.model.SearchResponse
import xyz.nikitacartes.mappinglens.model.SearchResultEntry
import xyz.nikitacartes.mappinglens.routes.normalizeClassName

/** Name search over the classes and the members of one version. [NameWords] ranks the matches. */
class SearchService(private val file: IndexFile, private val jars: JarContents) {

    fun search(
        query: String,
        version: String?,
        type: String,
        namespace: String,
        limit: Int,
        offset: Int,
        exact: Boolean,
        includeSynthetic: Boolean = false,
    ): SearchResponse {
        val index = file.index()
        val row = (if (version == null) index.latestRelease else index.version(version))
            ?: return SearchResponse(query, version.orEmpty(), 0, emptyList())
        val names = index.names(row)

        // The names are indexed with slashes, and a name copied out of Java source carries dots.
        val name = query.trim().replace('.', '/')
        // Owner#member, owner.member or short owner/member splitting. A class is no member, so a
        // search for classes reads `Outer.Inner` as one name.
        val ownerMember = if (type == "class" && '#' !in name) null else splitOwnerMemberQuery(name)

        val nested = if (type != "all" || ownerMember == null) emptyList()
        else nestedClasses(names, normalizeClassName(query.trim()), namespace)
        val members = ownerMember?.let { (owner, member) -> searchOwnerMember(names, owner, member, type, namespace, exact) }
        // `Outer.Inner` reads as an owner and a member until no class has such a member.
        val hits = if (members != null) nested + members
        else if (ownerMember != null && '#' in name) emptyList()
        else searchSingle(names, name, type, namespace, exact)
        val results = hits.asSequence()
            .filter { includeSynthetic || !it.synthetic }
            .drop(offset).take(limit)
            .map(::entry).toList()
        return SearchResponse(query, row.versionId, results.size, results)
    }

    /** One match, a class or a member of it. A higher [score] is a better match. */
    private class Hit(val owner: ClassRow, val member: MemberRow?, val score: Double) {
        val synthetic: Boolean get() = member != null && (Names.isLambda(member.yarn) || Names.isLambda(member.mojmap))
    }

    /** The classes that `Outer.Inner` names, which come before the members of `Outer` like `Inner`. */
    private fun nestedClasses(names: VersionNames, name: String, namespace: String): List<Hit> =
        if ('$' !in name) emptyList()
        else classesLike(names, namespace) { it.equals(name, true) || it.endsWith("/$name", true) }
            .map { Hit(it, null, NESTED_CLASS_SCORE) }

    private fun splitOwnerMemberQuery(query: String): Pair<String, String>? {
        val hashIdx = query.lastIndexOf('#')
        if (hashIdx > 0 && hashIdx < query.lastIndex) {
            return query.substring(0, hashIdx).trim() to query.substring(hashIdx + 1).trim()
        }

        val slashIdx = query.lastIndexOf('/')
        if (slashIdx <= 0 || slashIdx >= query.lastIndex) return null
        val owner = query.substring(0, slashIdx).trim()
        val member = query.substring(slashIdx + 1).trim()
        // A path that ends in a package has no members, so what follows the package is a class.
        val ownerSimple = owner.substringAfterLast('/')
        val memberIsClass = member.first().isUpperCase() || member.startsWith("class_")
        val ownerIsPackage = ownerSimple.firstOrNull()?.isLowerCase() == true && !ownerSimple.startsWith("class_")
        return if (ownerIsPackage && (memberIsClass || '/' in owner)) null else owner to member
    }

    private fun searchSingle(names: VersionNames, q: String, type: String, namespace: String, exact: Boolean): List<Hit> {
        val matches = match(names, q, namespace, exact, KINDS[type]) ?: return emptyList()
        if (matches.isNotEmpty() || exact) return matches
        // The search looks for whole words and the start of one, so `lockStat` matches nothing while
        // the name of the class still holds it. This pass answers those queries.
        val classes = if (type == "class" || type == "all") classesLike(names, namespace, Int.MAX_VALUE) { it.contains(q, true) } else emptyList()
        val members = listOf("method", "field").filter { type == it || type == "all" }.flatMap { kind ->
            names.classes.flatMap { cls ->
                (if (kind == "method") cls.methods else cls.fields).filter { m -> memberNames(m, namespace).any { it.contains(q, true) } }
            }
        }
        return classes.map { Hit(it, null, 0.0) } + members.map { Hit(it.owner, it, 0.0) }
    }

    /** The matches of [q], best first within each kind, or null when it holds nothing to match. */
    private fun match(names: VersionNames, q: String, namespace: String, exact: Boolean, kind: Int?): List<Hit>? {
        val terms = q.split(NOT_A_TERM).filter { it.isNotEmpty() }
        if (terms.isEmpty()) return null
        // The simple name is searched next to the names of one namespace, so `Block` still finds
        // `net/minecraft/block/Block` under `namespace=yarn`.
        val columns = when (namespace) {
            "yarn" -> setOf(NameWords.Column.YARN, NameWords.Column.SIMPLE)
            "mojmap" -> setOf(NameWords.Column.MOJMAP, NameWords.Column.SIMPLE)
            "intermediary" -> setOf(NameWords.Column.INTERMEDIARY, NameWords.Column.SIMPLE)
            else -> NameWords.Column.entries.toSet()
        }
        return names.index.words.search(names, if (exact) listOf(terms.joinToString(" ")) else terms, !exact, columns, kind).map {
            val owner = ClassRow(names, it.position)
            Hit(owner, it.member?.let { at -> MemberRow(owner, at) }, scoreFromBm25(it.rank))
        }
    }

    /**
     * The members named [memberPart] of the classes named [ownerPart], or null when there are none.
     *
     * The members are read through their class and not through the words. The words answer with every
     * `tick` of the version, so the one of `Entity` was lost among them before the owner was looked at.
     */
    private fun searchOwnerMember(
        names: VersionNames, ownerPart: String, memberPart: String, type: String, namespace: String, exact: Boolean,
    ): List<Hit>? {
        // `Entity` also matches every class of the package `entity`, so the classes that carry the
        // name itself are looked up apart from the ones that only match it.
        val named = classesLike(names, namespace) {
            it.equals(ownerPart, true) || it.endsWith("/$ownerPart", true) || it.endsWith("$$ownerPart", true)
        }
        val matched = if (exact) emptyList() else match(names, ownerPart, namespace, false, KINDS["class"]).orEmpty()
            .take(MAX_OWNERS).map { it.owner }
            // A mid-token substring (`lockStat` for `BlockState`) is no prefix of any indexed term.
            .ifEmpty { classesLike(names, namespace) { it.contains(ownerPart, true) } }
        // A member asked under a subclass is stored under the supertype that declares it, so the
        // owner filter covers the supertypes as well and inherited members stay visible.
        val family = expandWithSupertypes(names, namespace, named.ifEmpty { matched })
        val ownerRank = HashMap<ClassRow, Int>()
        named.forEach { ownerRank[it] = 0 }
        family.forEach { ownerRank.putIfAbsent(it, 1) }
        matched.forEach { ownerRank.putIfAbsent(it, 2) }

        return ownerRank.keys.sortedBy { it.position }.flatMap { owner ->
            val members = when (type) {
                "field" -> owner.fields
                "all" -> owner.methods + owner.fields
                else -> owner.methods
            }
            members.mapNotNull { member ->
                val own = memberNames(member, namespace)
                if (own.none { if (exact) it.equals(memberPart, true) else it.contains(memberPart, true) }) null
                else Hit(owner, member, memberScore(own, memberPart, ownerRank.getValue(owner)))
            }
        }.sortedWith(compareByDescending<Hit> { it.score }.thenBy { if (it.member!!.isMethod) 0 else 1 }).ifEmpty { null }
    }

    /**
     * How well a member answers `owner#member`, in `(0, 1)` and higher is better. A member of the
     * named class or of its supertypes ([ownerRank] 0 and 1) comes before one of a class that only
     * matches the text. Inside each group the full name comes first, then a name that starts with
     * the text, then a name that holds it.
     */
    private fun memberScore(names: List<String>, memberPart: String, ownerRank: Int): Double {
        val nameRank = when {
            names.any { it.equals(memberPart, ignoreCase = true) } -> 0
            names.any { it.startsWith(memberPart, ignoreCase = true) } -> 1
            else -> 2
        }
        val rank = if (ownerRank < 2) nameRank * 2 + ownerRank else 6 + nameRank
        return 0.95 - rank * 0.1
    }

    /** The first [limit] classes with a name in [namespace] that passes [test]. The simple name is always one of them. */
    private fun classesLike(names: VersionNames, namespace: String, limit: Int = MAX_OWNERS, test: (String) -> Boolean): List<ClassRow> =
        names.classes.asSequence().filter { cls ->
            namesOf(namespace, cls.yarn, cls.mojmap, cls.intermediary, cls.simpleName, cls.obfuscated).any(test)
        }.take(limit).toList()

    private fun memberNames(member: MemberRow, namespace: String): List<String> =
        namesOf(namespace, member.yarn, member.mojmap, member.intermediary, member.simpleName, member.obfuscated)

    /** The names that a query in [namespace] is compared with. */
    private fun namesOf(
        namespace: String, yarn: String?, mojmap: String?, intermediary: String?, simple: String?, obfuscated: String?,
    ): List<String> = when (namespace) {
        "yarn" -> listOfNotNull(yarn, simple)
        "mojmap" -> listOfNotNull(mojmap, simple)
        "intermediary" -> listOfNotNull(intermediary, simple)
        else -> listOfNotNull(yarn, mojmap, intermediary, simple, obfuscated)
    }

    /**
     * The [classes] plus every supertype that declares above them, so an `owner#member` query also
     * matches members the owner inherits. A version without declarations to read keeps the classes it
     * was given.
     */
    private fun expandWithSupertypes(names: VersionNames, namespace: String, classes: List<ClassRow>): Set<ClassRow> {
        val expanded = LinkedHashSet(classes)
        for (ns in if (namespace == "yarn" || namespace == "mojmap") listOf(namespace) else listOf("yarn", "mojmap")) {
            jars.declarations(ns).use { reader ->
                val decls = DeclarationLookup(reader, names.version.versionId)
                if (decls.available) {
                    val ancestors = expanded.mapNotNull { it.name(ns) }.flatMapTo(HashSet()) { decls.ancestorsOf(it) }
                    ancestors.mapNotNullTo(expanded) { names.classAt(ns, it) }
                }
            }
        }
        return expanded
    }

    /**
     * bm25 returns lower=better (negative-ish). Convert to a [0..1) score where higher is better,
     * which is the order the rows already come back in. Dividing 1 by the same magnitude inverted
     * the field against that order, so sorting the results by `score` descending picked the worst
     * match of the page.
     */
    private fun scoreFromBm25(rank: Double): Double = Math.abs(rank) / (1.0 + Math.abs(rank))

    /** The names of [hit] with the descriptor of each namespace that has a name for it. */
    private fun entry(hit: Hit): SearchResultEntry {
        val owner = hit.owner
        val member = hit.member ?: return SearchResultEntry(
            type = "class",
            intermediary = owner.intermediary,
            yarn = owner.yarn,
            mojmap = owner.mojmap,
            obfuscated = owner.obfuscated,
            score = hit.score,
        )
        return SearchResultEntry(
            type = member.kind,
            intermediary = combine(owner.intermediary, member.intermediary),
            yarn = combine(owner.yarn, member.yarn),
            mojmap = combine(owner.mojmap, member.mojmap),
            obfuscated = combine(owner.obfuscated, member.obfuscated),
            owner = ClassRef(
                intermediary = owner.intermediary,
                yarn = owner.yarn,
                mojmap = owner.mojmap,
                obfuscated = owner.obfuscated,
            ),
            intermediaryDescriptor = member.intermediaryDesc,
            yarnDescriptor = if (member.yarn != null) member.desc("yarn") else null,
            mojmapDescriptor = if (member.mojmap != null) member.desc("mojmap") else null,
            score = hit.score,
            synthetic = hit.synthetic,
        )
    }

    private fun combine(owner: String?, member: String?): String? {
        if (member == null) return null
        if (owner == null) return member
        return "$owner#$member"
    }

    private companion object {
        /** The kinds of [NameWords.search]. The type `all` has none. */
        val KINDS = mapOf("class" to 0, "method" to 1, "field" to 2)

        /** Classes an `owner#member` query looks into beyond the ones that carry the owner's name. */
        const val MAX_OWNERS = 500

        /** Above every score that [memberScore] gives. */
        const val NESTED_CLASS_SCORE = 0.99

        /** What separates the words of a name, except `_`: the words around it have to be neighbours. */
        val NOT_A_TERM = Regex("[^\\p{L}\\p{N}_]+")
    }
}
