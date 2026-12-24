package xyz.nikitacartes.mappinglens.service

import xyz.nikitacartes.mappinglens.db.IndexFile
import xyz.nikitacartes.mappinglens.db.MemberRow
import xyz.nikitacartes.mappinglens.ingestion.Names
import xyz.nikitacartes.mappinglens.model.CompareMember
import xyz.nikitacartes.mappinglens.model.CompareResponse

/**
 * Builds the Yarn<->Mojmap member-correspondence table for one class. The obf-keyed join is already
 * materialised in the index (every method/field row carries obf/intermediary/yarn/mojmap), so this
 * is a projection of one class's rows and no source is read. See REWRITE_PLAN.md section 8.
 */
class CompareService(private val file: IndexFile) {

    sealed interface Result {
        data class Ok(val response: CompareResponse) : Result
        object VersionNotFound : Result
        data class NamespaceUnavailable(val version: String, val namespace: String) : Result
        object ClassNotFound : Result
    }

    private val unmappedYarn = Regex("^(method_|field_)[0-9]+$")

    fun compare(version: String?, className: String, from: String, to: String): Result {
        val index = file.index()
        val row = (if (version == null) index.latestRelease else index.version(version)) ?: return Result.VersionNotFound
        if (!row.hasNamespace(from)) return Result.NamespaceUnavailable(row.versionId, from)
        val cls = index.names(row).classNamed(from, className) ?: return Result.ClassNotFound
        return Result.Ok(
            CompareResponse(
                version = row.versionId,
                from = from,
                to = to,
                obf = cls.obfuscated,
                intermediary = cls.intermediary,
                yarnClass = cls.yarn,
                mojmapClass = cls.mojmap,
                presence = cls.presence,
                access = cls.access?.let(Access::text),
                members = (cls.methods.sortedWith(MemberRow.BY_NAME) + cls.fields.sortedWith(MemberRow.BY_NAME)).map(::member),
            ),
        )
    }

    private fun member(row: MemberRow) = CompareMember(
        kind = row.kind,
        obfName = row.obfuscated,
        obfDesc = row.obfuscatedDesc,
        intermediary = row.intermediary,
        yarn = row.yarn,
        mojmap = row.mojmap,
        status = status(row.yarn, row.mojmap),
        access = row.access?.let(Access::text),
    )

    /** Derives the per-member correspondence status on the fly (not stored). */
    private fun status(yarn: String?, mojmap: String?): String {
        val name = yarn ?: mojmap
        if (name == "<init>" || name == "<clinit>") return "initializer"
        if (Names.isLambda(yarn)) return "synthetic"
        if (yarn != null && unmappedYarn.matches(yarn)) return "unmappedYarn"
        return when {
            yarn != null && mojmap != null -> "matched"
            yarn != null -> "yarnOnly"
            mojmap != null -> "mojmapOnly"
            else -> "unmapped"
        }
    }
}
