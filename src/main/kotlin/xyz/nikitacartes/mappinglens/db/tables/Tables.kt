package xyz.nikitacartes.mappinglens.db.tables

import org.jetbrains.exposed.dao.id.IntIdTable

object VersionTable : IntIdTable("versions") {
    val versionId = text("version_id").uniqueIndex()
    val releaseType = text("release_type")
    val releaseTime = text("release_time").nullable()
    val protocolVersion = integer("protocol_version").nullable()

    // The other numbers of the `version.json` in the game jar. Null on a version from before 18w47b.
    val dataVersion = integer("data_version").nullable()
    val resourcePackVersion = text("resource_pack_version").nullable()
    val dataPackVersion = text("data_pack_version").nullable()
    val javaVersion = integer("java_version").nullable()
    val indexedAt = text("indexed_at")
    val hasYarn = bool("has_yarn").default(false)
    val hasMojmap = bool("has_mojmap").default(false)
    val hasIntermediary = bool("has_intermediary").default(false)

    // Rank of this version in canonical semver order (lower = older). Lets the stateless server
    // order versions and resolve "latest release" correctly without re-reading the semver cache.
    val sortIndex = integer("sort_index").nullable().index()

    // The version this one is a re-indexing of, or null when it is a version in its own right.
    // `1.21.11_unobfuscated` is the same build as `1.21.11`, read from Mojang's pre-deobfuscated jar
    // instead of the obfuscated one, so the two sit next to each other in semver order and every
    // walk over the versions reports the pair as a change. Endpoints that walk versions skip these
    // rows unless asked for them; a direct lookup by id still answers.
    val variantOf = text("variant_of").nullable()

    // Number of class, method and field rows of this version. The indexer holds these three numbers
    // while it writes the rows, so recording them costs it nothing. Without them the version catalog
    // has to derive them, and that means three grouped COUNTs over ~51M rows on every server start.
    // Null on an index built before these columns; see VersionService.
    val classCount = long("class_count").nullable()
    val methodCount = long("method_count").nullable()
    val fieldCount = long("field_count").nullable()

    // The files this version was read from, one for each line, and the format of the rows. The
    // indexer writes it last, so a null marks a version whose run did not finish. A version with a
    // file or a format that is not listed here is read again. See GitCraftStore.inputs.
    val inputs = text("inputs").nullable()
}

object ClassTable : IntIdTable("classes") {
    val versionId = reference("version_id", VersionTable).index()

    // Each name has an index together with the version; see DatabaseFactory.init.
    val obfName = text("obf_name").nullable()
    val intermediaryName = text("intermediary_name").nullable()
    val yarnName = text("yarn_name").nullable()
    val mojmapName = text("mojmap_name").nullable()
    val packagePath = text("package_path").nullable().index()
    val simpleName = text("simple_name").nullable().index()

    // Yarn<->Mojmap correspondence side: both | yarn_only | mojmap_only (see CorrespondenceResolver).
    val presence = text("presence").nullable()

    // The access flags of the class file. Null when the store held no jar of the version.
    val access = integer("access").nullable()

    init {
        // Cross-version class diff joins on (version_id, intermediary_name). The index that starts
        // with the name is version-agnostic, so a rename scan fans out across all ~500 indexed
        // versions (5s+ on a full index). This composite — mirroring the methods/fields
        // (version_id, intermediary_name, ...) indexes — makes that join a direct seek (~3ms).
        index(isUnique = false, versionId, intermediaryName)
    }
}

/**
 * Methods and fields carry the same columns; only the table name and [kind] differ. Sharing the
 * declaration lets one query body serve both kinds of member. Name selection per namespace stays
 * with the caller: the services disagree on which namespace an unknown value falls back to.
 */
sealed class MemberTable(name: String, val kind: String) : IntIdTable(name) {
    val classId = reference("class_id", ClassTable).index()
    val versionId = reference("version_id", VersionTable).index()
    val obfName = text("obf_name").nullable()
    val obfDesc = text("obf_desc").nullable()
    val intermediaryName = text("intermediary_name").nullable().index()
    val intermediaryDesc = text("intermediary_desc").nullable()

    /**
     * [obfDesc] with every class type renamed to the identity a diff keys members by: the
     * intermediary name, or the mojmap name on a version that carries no intermediary. The official
     * descriptor changes with every obfuscated release and the tiny files leave `intermediary_desc`
     * empty for a member they do not name, so keying a diff on either made every override read as
     * removed and added at once on every pair of versions.
     */
    val stableDesc = text("stable_desc").nullable()
    val yarnName = text("yarn_name").nullable()
    val mojmapName = text("mojmap_name").nullable()
    val simpleName = text("simple_name").nullable().index()

    /** The access flags of the class file. Null when the store held no jar of the version. */
    val access = integer("access").nullable()

    init {
        index(isUnique = false, versionId, intermediaryName, intermediaryDesc)
        index(isUnique = false, versionId, mojmapName, obfDesc)
    }
}

/**
 * A member's identity across versions in SQL, spelled as the diff keys on it: the stable name (the
 * intermediary name, or the display name where the tiny files leave that empty) and the stable
 * descriptor. [qualifier] is a table alias and its dot, or empty for a bare column list.
 *
 * SQLite reads an index on expressions only when the query repeats the expression as written, so
 * `${table}_stable_ident` in DatabaseFactory and the rename query in DiffService both build the
 * two expressions here. Apart they still answer the same, at 726ms instead of 33ms.
 */
fun stableMemberName(qualifier: String = ""): String =
    "COALESCE(${qualifier}intermediary_name, ${qualifier}mojmap_name, ${qualifier}obf_name)"

fun stableMemberDesc(qualifier: String = ""): String =
    "IFNULL(${qualifier}stable_desc, ${qualifier}obf_desc)"

object MethodTable : MemberTable("methods", "method") {
    /** True for a method that takes its intermediary name from the declaration in a supertype. */
    val overrides = bool("overrides").nullable()
}

object FieldTable : MemberTable("fields", "field")

object SourceFileTable : IntIdTable("source_files") {
    val versionId = reference("version_id", VersionTable).index()
    val mappingType = text("mapping_type") // yarn / mojmap
    val classId = reference("class_id", ClassTable).nullable()
    val relativePath = text("relative_path").index()
    val contentHash = text("content_hash")

    init {
        uniqueIndex("source_files_unique", versionId, mappingType, relativePath)
    }
}
