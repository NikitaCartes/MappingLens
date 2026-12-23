package xyz.nikitacartes.mappinglens.service

import xyz.nikitacartes.mappinglens.config.AppConfig
import xyz.nikitacartes.mappinglens.config.lruCache
import xyz.nikitacartes.mappinglens.db.ClassDecl
import xyz.nikitacartes.mappinglens.db.DeclarationLookup
import xyz.nikitacartes.mappinglens.db.SearchIndex
import xyz.nikitacartes.mappinglens.db.tables.*
import xyz.nikitacartes.mappinglens.ingestion.Names
import xyz.nikitacartes.mappinglens.model.ClassRef
import xyz.nikitacartes.mappinglens.model.SearchResponse
import xyz.nikitacartes.mappinglens.model.SearchResultEntry
import xyz.nikitacartes.mappinglens.routes.normalizeClassName
import org.jetbrains.exposed.dao.id.IntIdTable
import org.jetbrains.exposed.sql.Column
import org.jetbrains.exposed.sql.Database
import org.jetbrains.exposed.sql.ResultRow
import org.jetbrains.exposed.sql.SqlExpressionBuilder.eq
import org.jetbrains.exposed.sql.SqlExpressionBuilder.like
import org.jetbrains.exposed.sql.Op
import org.jetbrains.exposed.sql.and
import org.jetbrains.exposed.sql.compoundOr
import org.jetbrains.exposed.sql.or
import org.jetbrains.exposed.sql.selectAll
import org.jetbrains.exposed.sql.transactions.transaction
import java.sql.Connection
import java.sql.ResultSet

/**
 * Name search. The match runs against [SearchIndex], one FTS5 table for each version in a file of
 * its own; the names of the rows it returns are read back from the main index here.
 */
class SearchService(
    private val db: Database,
    private val versionService: VersionService,
    private val databasePath: String,
    private val appConfig: AppConfig? = null,
) {

    private val log = org.slf4j.LoggerFactory.getLogger(SearchService::class.java)

    /** Whole-jar declaration scans for the supertype expansion, for versions the decl index misses. */
    private val declFallback: MutableMap<Pair<String, String>, Map<String, ClassDecl>> =
        appConfig?.let { lruCache(it.cache.declarations) } ?: HashMap()

    fun search(
        query: String,
        version: String?,
        type: String,
        namespace: String,
        limit: Int,
        offset: Int,
        exact: Boolean,
        includeSynthetic: Boolean = false,
    ): SearchResponse = transaction(db) {
        val effectiveVersion = version ?: versionService.latestRelease()
            ?: return@transaction SearchResponse(query, "", 0, emptyList())
        val versionRow = VersionTable.selectAll().where { VersionTable.versionId eq effectiveVersion }
            .singleOrNull() ?: return@transaction SearchResponse(query, effectiveVersion, 0, emptyList())
        val table = SearchIndex.table(versionRow[VersionTable.id].value)

        // The names are indexed with slashes, and a name copied out of Java source carries dots.
        val name = query.trim().replace('.', '/')
        // Owner#member, owner.member or short owner/member splitting. A class is no member, so a
        // search for classes reads `Outer.Inner` as one name.
        val ownerMember = if (type == "class" && '#' !in name) null else splitOwnerMemberQuery(name)

        val versionRowId = versionRow[VersionTable.id].value
        val results = SearchIndex.openReadOnly(databasePath).use { search ->
            val nested = if (type != "all" || ownerMember == null) emptyList()
            else nestedClasses(versionRowId, normalizeClassName(query.trim()), namespace)
            val members = ownerMember?.let { (ownerPart, memberPart) ->
                searchOwnerMember(
                    search, table, versionRowId, effectiveVersion, ownerPart, memberPart, type, namespace,
                    limit, (offset - nested.size).coerceAtLeast(0), exact, includeSynthetic,
                )
            }?.let { (nested.drop(offset) + it).take(limit) }
            // `Outer.Inner` reads as an owner and a member until no class has such a member.
            members ?: if (ownerMember != null && '#' in name) emptyList()
            else searchSingle(search, table, versionRowId, name, type, namespace, limit, offset, exact, includeSynthetic)
        }
        SearchResponse(query, effectiveVersion, results.size, results)
    }

    /** The classes that `Outer.Inner` names, which come before the members of `Outer` like `Inner`. */
    private fun nestedClasses(versionRowId: Int, name: String, namespace: String): List<SearchResultEntry> {
        if ('$' !in name) return emptyList()
        val ids = classIdsLike(versionRowId, namespace, MAX_OWNERS, name, "%/$name")
        return resolve(versionRowId, ids.map { Hit(SearchIndex.rowid("class", it), NESTED_CLASS_SCORE) })
    }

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

    private fun searchSingle(
        search: Connection, table: String, versionRowId: Int, q: String, type: String, namespace: String,
        limit: Int, offset: Int, exact: Boolean, includeSynthetic: Boolean,
    ): List<SearchResultEntry> {
        val kind = SearchIndex.kindCode(type)
        val matchExpr = buildFtsMatch(q, namespace, exact) ?: return emptyList()
        // The kind sits in the low two bits of the rowid in ranking order, so `rowid & 3` both
        // filters by element type and groups classes before methods before fields.
        val sql = """
            SELECT rowid, bm25($table) AS rank
            FROM $table
            WHERE $table MATCH ?
              ${if (kind != null) "AND (rowid & 3) = ?" else ""}
            ORDER BY rowid & 3 ASC, rank ASC
        """.trimIndent()
        val matches = hits(search, sql, listOfNotNull(matchExpr, kind))
        // Lambdas are dropped after the match, because the FTS table is contentless and has no
        // column to filter them on. The page is cut after that filter: an SQL OFFSET counts the
        // lambdas too, so it repeats rows of the page before. The names are read a chunk at a time,
        // so the matches after the page cost their rowid and nothing more.
        if (matches.isNotEmpty() || exact) {
            return matches.asSequence().chunked(chunkSize(limit))
                .flatMap { resolve(versionRowId, it) }
                .filter { includeSynthetic || !it.synthetic }
                .drop(offset)
                .take(limit)
                .toList()
        }
        // FTS5 tokenizes on word boundaries, so `BlockStat` matches nothing while `%BlockStat%`
        // still names the class. The LIKE pass below answers those substring queries.
        val likeFetch = ((offset.toLong() + limit) * 4).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
        return resolve(versionRowId, likeHitsSingle(versionRowId, q, type, namespace, likeFetch))
            .filter { includeSynthetic || !it.synthetic }
            .drop(offset)
            .take(limit)
    }

    /**
     * The members named [memberPart] of the classes named [ownerPart], or null when there are none.
     *
     * The members are read through their class and not through the name index. That index answers
     * with every `tick` of the version, so the one of `Entity` was lost in the limit of the query
     * before the owner was looked at.
     */
    private fun searchOwnerMember(
        search: Connection, table: String, versionRowId: Int, version: String, ownerPart: String, memberPart: String,
        type: String, namespace: String, limit: Int, offset: Int, exact: Boolean, includeSynthetic: Boolean,
    ): List<SearchResultEntry>? {
        // `Entity` also matches every class of the package `entity`, so the classes that carry the
        // name itself are looked up apart from the ones that only match it.
        val named = classIdsLike(versionRowId, namespace, MAX_OWNERS, ownerPart, "%/$ownerPart", "%$$ownerPart")
        val ownerSql = """
            SELECT rowid, bm25($table) AS rank
            FROM $table
            WHERE $table MATCH ?
              AND (rowid & 3) = ?
            ORDER BY rank ASC
            LIMIT $MAX_OWNERS
        """.trimIndent()
        val matched = if (exact) emptyList() else buildFtsMatch(ownerPart, namespace, false)
            ?.let { hits(search, ownerSql, listOf(it, SearchIndex.kindCode("class")!!)) }.orEmpty()
            .map { SearchIndex.elementId(it.rowid) }
            // A mid-token substring (`lockStat` for `BlockState`) is no prefix of any indexed term.
            .ifEmpty { classIdsLike(versionRowId, namespace, MAX_OWNERS, "%$ownerPart%") }
        // A member asked under a subclass is stored under the supertype that declares it, so the
        // owner filter covers the supertypes as well and inherited members stay visible.
        val family = expandWithSupertypes(version, namespace, versionRowId, named.ifEmpty { matched })
        val ownerRank = HashMap<Int, Int>()
        named.forEach { ownerRank[it] = 0 }
        family.forEach { ownerRank.putIfAbsent(it, 1) }
        matched.forEach { ownerRank.putIfAbsent(it, 2) }

        val tables = when (type) {
            "field" -> listOf(FieldTable)
            "all" -> listOf(MethodTable, FieldTable)
            else -> listOf(MethodTable)
        }
        val pattern = if (exact) memberPart else "%$memberPart%"
        val found = tables.flatMap { cols ->
            ownerRank.keys.chunked(500).flatMap { ids ->
                cols.selectAll()
                    .where { (cols.classId inList ids) and memberLikeCondition(cols, pattern, namespace) }
                    .map { row ->
                        val score = memberScore(memberNames(cols, row, namespace), memberPart, ownerRank.getValue(row[cols.classId].value))
                        Hit(SearchIndex.rowid(cols.kind, row[cols.id].value), score)
                    }
            }
        }
        if (found.isEmpty()) return null
        return found
            .sortedWith(compareByDescending<Hit> { it.score }.thenBy { it.rowid and 3L }.thenBy { it.rowid })
            .asSequence()
            .chunked(chunkSize(limit))
            .flatMap { resolve(versionRowId, it) }
            .filter { includeSynthetic || !it.synthetic }
            .drop(offset)
            .take(limit)
            .toList()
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

    /** Hits resolved at a time while a page is filled, so a small page does not cost a query each row. */
    private fun chunkSize(limit: Int): Int = maxOf(limit, 50) * 4

    /**
     * The FTS5 expression for [q], or null when it holds nothing to match. Every term is quoted,
     * because FTS5 reads a bare `$` or `<` as a syntax error and `OR` as an operator.
     */
    private fun buildFtsMatch(q: String, namespace: String, exact: Boolean): String? {
        val terms = q.split(NOT_A_TERM).filter { it.isNotEmpty() }
        if (terms.isEmpty()) return null
        val token = if (exact) "\"${terms.joinToString(" ")}\"" else terms.joinToString(" ") { "\"$it\"" } + "*"
        // Restrict to a column when namespace is specific; the simple name is searched alongside
        // it, so `Block` still finds `net/minecraft/block/Block` under `namespace=yarn`.
        val column = when (namespace) {
            "yarn" -> "yarn_name"
            "mojmap" -> "mojmap_name"
            "intermediary" -> "intermediary_name"
            else -> null
        }
        // Without the brackets the filter covers the first term alone.
        return if (column != null) "{$column simple_name} : ($token)" else token
    }

    /** The classes of this version with a name like one of [patterns], capped at [fetch]. */
    private fun classIdsLike(versionRowId: Int, namespace: String, fetch: Int, vararg patterns: String): List<Int> =
        ClassTable.selectAll()
            .where { (ClassTable.versionId eq versionRowId) and patterns.map { classLikeCondition(it, namespace) }.compoundOr() }
            .limit(fetch)
            .map { it[ClassTable.id].value }

    /** One FTS-shaped hit per version row whose names hold [q], classes before members, capped at [fetch]. */
    private fun likeHitsSingle(versionRowId: Int, q: String, type: String, namespace: String, fetch: Int): List<Hit> {
        val pattern = "%${q.trim()}%"
        val out = ArrayList<Hit>()
        if (type == "class" || type == "all") {
            ClassTable.selectAll()
                .where { (ClassTable.versionId eq versionRowId) and classLikeCondition(pattern, namespace) }
                .limit(fetch)
                .forEach { out += Hit(SearchIndex.rowid("class", it[ClassTable.id].value), 0.0) }
        }
        if (type == "method" || type == "all") {
            MethodTable.selectAll()
                .where { (MethodTable.versionId eq versionRowId) and memberLikeCondition(MethodTable, pattern, namespace) }
                .limit(fetch)
                .forEach { out += Hit(SearchIndex.rowid("method", it[MethodTable.id].value), 0.0) }
        }
        if (type == "field" || type == "all") {
            FieldTable.selectAll()
                .where { (FieldTable.versionId eq versionRowId) and memberLikeCondition(FieldTable, pattern, namespace) }
                .limit(fetch)
                .forEach { out += Hit(SearchIndex.rowid("field", it[FieldTable.id].value), 0.0) }
        }
        return out.take(fetch)
    }

    /** The member names a query in [namespace] is compared with, the columns of [memberLikeCondition]. */
    private fun memberNames(cols: MemberTable, row: ResultRow, namespace: String): List<String> = when (namespace) {
        "yarn" -> listOf(cols.yarnName, cols.simpleName)
        "mojmap" -> listOf(cols.mojmapName, cols.simpleName)
        "intermediary" -> listOf(cols.intermediaryName, cols.simpleName)
        else -> listOf(cols.yarnName, cols.mojmapName, cols.intermediaryName, cols.simpleName, cols.obfName)
    }.mapNotNull { row[it] }

    private fun classLikeCondition(pattern: String, namespace: String): Op<Boolean> = when (namespace) {
        "yarn" -> (ClassTable.yarnName like pattern) or (ClassTable.simpleName like pattern)
        "mojmap" -> (ClassTable.mojmapName like pattern) or (ClassTable.simpleName like pattern)
        "intermediary" -> (ClassTable.intermediaryName like pattern) or (ClassTable.simpleName like pattern)
        else -> (ClassTable.yarnName like pattern) or (ClassTable.mojmapName like pattern) or
            (ClassTable.intermediaryName like pattern) or (ClassTable.simpleName like pattern) or
            (ClassTable.obfName like pattern)
    }

    private fun memberLikeCondition(cols: MemberTable, pattern: String, namespace: String): Op<Boolean> = when (namespace) {
        "yarn" -> (cols.yarnName like pattern) or (cols.simpleName like pattern)
        "mojmap" -> (cols.mojmapName like pattern) or (cols.simpleName like pattern)
        "intermediary" -> (cols.intermediaryName like pattern) or (cols.simpleName like pattern)
        else -> (cols.yarnName like pattern) or (cols.mojmapName like pattern) or
            (cols.intermediaryName like pattern) or (cols.simpleName like pattern) or
            (cols.obfName like pattern)
    }

    /**
     * The [classIds] plus the ids of every supertype that declares above them, so an `owner#member`
     * query also matches members the owner inherits. A version without declarations to read keeps
     * the ids it was given.
     */
    private fun expandWithSupertypes(
        version: String, namespace: String, versionRowId: Int, classIds: List<Int>,
    ): Set<Int> {
        val cfg = appConfig ?: return classIds.toSet()
        val namespaces = when (namespace) {
            "yarn", "mojmap" -> listOf(namespace)
            else -> listOf("yarn", "mojmap")
        }
        var expanded = classIds.toSet()
        for (ns in namespaces) {
            try {
                DeclarationLookup(cfg, version, ns, declFallback).use { decls ->
                    if (!decls.available) return@use
                    val nameCol = if (ns == "yarn") ClassTable.yarnName else ClassTable.mojmapName
                    val rows = rowsById(ClassTable, expanded.toList())
                    val ancestors = LinkedHashSet<String>()
                    for (id in expanded) {
                        rows[id]?.get(nameCol)?.let { ancestors.addAll(decls.ancestorsOf(it)) }
                    }
                    if (ancestors.isEmpty()) return@use
                    val ancestorIds = ClassTable.selectAll()
                        .where { (ClassTable.versionId eq versionRowId) and (nameCol inList ancestors.toList()) }
                        .map { it[ClassTable.id].value }
                    expanded = expanded + ancestorIds.toSet()
                }
            } catch (e: Exception) {
                log.warn("Supertype expansion failed: {}", e.message)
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

    /** One match: the packed row identity the FTS index returns, and its score. */
    private class Hit(val rowid: Long, val score: Double)

    /** A hydrated hit and the official descriptor the named ones are derived from. */
    private class Resolved(val entry: SearchResultEntry, val obfDescriptor: String? = null)

    private fun hits(search: Connection, sql: String, params: List<Any>): List<Hit> {
        val rows = mutableListOf<Hit>()
        execRaw(search, sql, params) { rs ->
            // FTS5 bm25 returns negative-ish lower=better; convert to positive score
            while (rs.next()) rows += Hit(rs.getLong("rowid"), scoreFromBm25(rs.getDouble("rank")))
        }
        return rows
    }

    /**
     * Reads the names of every hit in one query per element table plus one for the owner classes.
     * Row by row this cost two statements for each result and about 250ms of the 1214ms that
     * `/search?q=get` took, for lookups SQLite itself answers in a millisecond.
     */
    private fun resolve(versionRowId: Int, hits: List<Hit>): List<SearchResultEntry> {
        if (hits.isEmpty()) return emptyList()
        val idsByKind = hits.groupBy({ SearchIndex.elementType(it.rowid) }, { SearchIndex.elementId(it.rowid) })
        val methods = rowsById(MethodTable, idsByKind["method"].orEmpty())
        val fields = rowsById(FieldTable, idsByKind["field"].orEmpty())
        val classes = rowsById(
            ClassTable,
            methods.values.map { it[MethodTable.classId].value } +
                fields.values.map { it[FieldTable.classId].value } +
                idsByKind["class"].orEmpty(),
        )
        return withNamedDescriptors(versionRowId, hits.mapNotNull { hit ->
            val elementId = SearchIndex.elementId(hit.rowid)
            when (SearchIndex.elementType(hit.rowid)) {
                "class" -> classes[elementId]?.let { Resolved(classEntry(it, hit.score)) }
                "method" -> methods[elementId]?.let { memberEntry(MethodTable, it, classes, hit.score) }
                "field" -> fields[elementId]?.let { memberEntry(FieldTable, it, classes, hit.score) }
                else -> null
            }
        })
    }

    /**
     * Fills in the descriptors of the named namespaces, which the index does not store: the
     * official descriptor is rewritten through the classes of this version, in one query for the
     * whole page of results. Without them a key from `/search` cannot be pasted into `/exists`,
     * which wants the descriptor of the namespace it was asked about.
     *
     * A type the version does not name stays as it came, the way [Descriptors.mapTypes] leaves a
     * JDK class alone. A namespace the entry itself has no name in gets no descriptor either.
     */
    private fun withNamedDescriptors(versionRowId: Int, resolved: List<Resolved>): List<SearchResultEntry> {
        val types = resolved.mapNotNull { it.obfDescriptor }.flatMapTo(HashSet()) { classTypesOf(it) }
        // An all-primitive descriptor needs no renaming, but it still needs to be reported.
        val named = types.chunked(500)
            .flatMap { chunk ->
                ClassTable.selectAll()
                    .where { (ClassTable.versionId eq versionRowId) and (ClassTable.obfName inList chunk) }
                    .toList()
            }
            .associateBy { it[ClassTable.obfName].orEmpty() }
        return resolved.map { r ->
            val desc = r.obfDescriptor ?: return@map r.entry
            fun spell(column: Column<String?>) = Descriptors.mapTypes(desc) { named[it]?.get(column) }
            r.entry.copy(
                yarnDescriptor = if (r.entry.yarn != null) spell(ClassTable.yarnName) else null,
                mojmapDescriptor = if (r.entry.mojmap != null) spell(ClassTable.mojmapName) else null,
            )
        }
    }

    /** Every class type of a descriptor, collected by walking it with a rename that renames nothing. */
    private fun classTypesOf(descriptor: String): List<String> =
        ArrayList<String>().also { out -> Descriptors.mapTypes(descriptor) { out.add(it); null } }

    /** Reads rows by id, in batches, because SQLite binds a limited number of parameters. */
    private fun rowsById(table: IntIdTable, ids: Collection<Int>): Map<Int, ResultRow> =
        ids.distinct().chunked(500)
            .flatMap { chunk -> table.selectAll().where { table.id inList chunk }.toList() }
            .associateBy { it[table.id].value }

    private fun classEntry(r: ResultRow, score: Double) = SearchResultEntry(
        type = "class",
        intermediary = r[ClassTable.intermediaryName],
        yarn = r[ClassTable.yarnName],
        mojmap = r[ClassTable.mojmapName],
        obfuscated = r[ClassTable.obfName],
        score = score,
    )

    private fun memberEntry(
        cols: MemberTable, r: ResultRow, classes: Map<Int, ResultRow>, score: Double,
    ): Resolved {
        val classRow = classes[r[cols.classId].value]
        return Resolved(
            SearchResultEntry(
                type = cols.kind,
                intermediary = combine(classRow?.get(ClassTable.intermediaryName), r[cols.intermediaryName]),
                yarn = combine(classRow?.get(ClassTable.yarnName), r[cols.yarnName]),
                mojmap = combine(classRow?.get(ClassTable.mojmapName), r[cols.mojmapName]),
                obfuscated = combine(classRow?.get(ClassTable.obfName), r[cols.obfName]),
                owner = classRow?.let {
                    ClassRef(
                        intermediary = it[ClassTable.intermediaryName],
                        yarn = it[ClassTable.yarnName],
                        mojmap = it[ClassTable.mojmapName],
                        obfuscated = it[ClassTable.obfName],
                    )
                },
                intermediaryDescriptor = r[cols.intermediaryDesc],
                score = score,
                synthetic = Names.isLambda(r[cols.yarnName]) || Names.isLambda(r[cols.mojmapName]),
            ),
            r[cols.obfDesc],
        )
    }

    private fun combine(owner: String?, member: String?): String? {
        if (member == null) return null
        if (owner == null) return member
        return "$owner#$member"
    }

    /** Runs a parameterized FTS query; parameters are bound, never string-substituted. */
    private fun execRaw(conn: Connection, sql: String, params: List<Any>, action: (ResultSet) -> Unit) {
        try {
            conn.prepareStatement(sql).use { ps ->
                params.forEachIndexed { i, p ->
                    when (p) {
                        is Int -> ps.setInt(i + 1, p)
                        is Long -> ps.setLong(i + 1, p)
                        else -> ps.setString(i + 1, p.toString())
                    }
                }
                ps.executeQuery().use { rs -> action(rs) }
            }
        } catch (e: Exception) {
            log.warn("FTS5 query failed: {} | sql={}", e.message, sql)
        }
    }

    private companion object {
        /** Classes an `owner#member` query looks into beyond the ones that carry the owner's name. */
        const val MAX_OWNERS = 500

        /** Above every score that [memberScore] gives. */
        const val NESTED_CLASS_SCORE = 0.99

        /** What the FTS5 tokenizer separates terms on, except `_`, which it splits a quoted term on by itself. */
        val NOT_A_TERM = Regex("[^\\p{L}\\p{N}_]+")
    }
}
