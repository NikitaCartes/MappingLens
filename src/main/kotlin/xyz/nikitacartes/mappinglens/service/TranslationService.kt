package xyz.nikitacartes.mappinglens.service

import xyz.nikitacartes.mappinglens.db.ClassRow
import xyz.nikitacartes.mappinglens.db.IndexFile
import xyz.nikitacartes.mappinglens.db.VersionNames
import xyz.nikitacartes.mappinglens.model.BatchTranslateItem
import xyz.nikitacartes.mappinglens.model.BatchTranslateResponse
import xyz.nikitacartes.mappinglens.model.TranslateInput
import xyz.nikitacartes.mappinglens.model.TranslateOutput
import xyz.nikitacartes.mappinglens.model.TranslateResponse
import xyz.nikitacartes.mappinglens.routes.normalizeClassName

class TranslationService(private val file: IndexFile) {

    /**
     * Returns the first namespace from [namespaces] that is not available on the given version
     * (for example yarn/intermediary on Mojang's unobfuscated 26.x releases), together with the
     * resolved version id. Returns null if every namespace is available or the version is unknown.
     */
    fun firstUnavailableNamespace(version: String?, namespaces: List<String>): Pair<String, String>? {
        val index = file.index()
        val row = (if (version == null) index.latestRelease else index.version(version)) ?: return null
        return namespaces.firstOrNull { !row.hasNamespace(it) }?.let { row.versionId to it }
    }

    fun translate(name: String, from: String, to: String, version: String?, type: String): TranslateResponse? {
        val index = file.index()
        val names = index.names((if (version == null) index.latestRelease else index.version(version)) ?: return null)
        return when (type) {
            "class" -> translateClass(names, name, from, to)
            "method" -> translateMember(names, true, name, from, to)
            "field" -> translateMember(names, false, name, from, to)
            else -> translateClass(names, name, from, to)
                ?: translateMember(names, true, name, from, to)
                ?: translateMember(names, false, name, from, to)
        }
    }

    private fun translateClass(names: VersionNames, name: String, from: String, to: String): TranslateResponse? {
        val row = names.classNamed(from, normalizeClassName(name)) ?: return null
        return TranslateResponse(
            input = TranslateInput(name, from),
            output = TranslateOutput(row.name(to), to),
            intermediary = row.intermediary,
            obfuscated = row.obfuscated,
            version = names.version.versionId,
            type = "class",
        )
    }

    private fun translateMember(names: VersionNames, methods: Boolean, name: String, from: String, to: String): TranslateResponse? {
        // Splits owner#member
        val splitIdx = name.lastIndexOfAny(charArrayOf('#', '.'))
        val (owner, member) =
            if (splitIdx > 0) normalizeClassName(name.substring(0, splitIdx)) to name.substring(splitIdx + 1) else null to name

        val found =
            if (owner == null) names.membersNamed(from, member, methods)
            else names.classesNamed(from, owner).flatMap { if (methods) it.methods else it.fields }.filter { it.name(from) == member }
        // An override carries the names of the declaration, so the declaration is the answer for a
        // name without an owner.
        val row = found.firstOrNull { !it.overrides } ?: found.firstOrNull() ?: return null

        fun qualify(ownerName: String?, memberName: String?): String? =
            if (memberName != null && ownerName != null) "$ownerName#$memberName" else memberName

        return TranslateResponse(
            input = TranslateInput(name, from),
            output = TranslateOutput(qualify(row.owner.name(to), row.name(to)), to),
            intermediary = qualify(row.owner.intermediary, row.intermediary),
            obfuscated = qualify(row.owner.obfuscated, row.obfuscated),
            version = names.version.versionId,
            type = row.kind,
        )
    }

    /**
     * Translates a batch of `/exists`-shaped keys from one namespace to another, descriptors
     * included. Returns null when [version] is not indexed.
     *
     * Named descriptors are not stored, so a descriptor is translated through the class names: it is
     * class names and primitives, and the index knows every class of the version in every namespace.
     * The official descriptor is the pivot, because both the input and the output side can be matched
     * against it. One request serves a mod's whole mixin surface instead of one call per member.
     */
    fun translateBatch(version: String, from: String, to: String, keys: List<String>): BatchTranslateResponse? {
        val names = file.index().names(version) ?: return null
        return BatchTranslateResponse(version, from, to, keys.map { translateKey(it, names, from, to) })
    }

    private fun translateKey(key: String, names: VersionNames, from: String, to: String): BatchTranslateItem {
        val parts = key.split(':')
        val owner: ClassRow = names.classAt(from, normalizeClassName(parts[0])) ?: return BatchTranslateItem(key)
        if (parts.size == 1) return BatchTranslateItem(key, owner.name(to), "class", owner.intermediary)

        val hits = (owner.methods + owner.fields).filter { it.name(from) == parts[1] }
        // The descriptor given names its classes in `from` and the stored one names them officially,
        // so the match runs on the official spelling of what the caller asked for.
        val wanted = parts.getOrNull(2)?.takeIf { it.isNotEmpty() }
            ?.let { Descriptors.mapTypes(it) { c -> names.rename(c, from, "obfuscated") } }
        val hit = when {
            wanted != null -> hits.firstOrNull { it.obfuscatedDesc == wanted }
            // Without a descriptor an overloaded name has no single answer, and picking one would
            // hand back a key for a member the caller did not name.
            else -> hits.singleOrNull()
        } ?: return BatchTranslateItem(key)

        val targetOwner = owner.name(to) ?: return BatchTranslateItem(key)
        val targetName = hit.name(to) ?: return BatchTranslateItem(key)
        val targetDesc = names.namedDesc(hit.obfuscatedDesc, to)
        val translated = if (targetDesc != null) "$targetOwner:$targetName:$targetDesc" else "$targetOwner:$targetName"
        return BatchTranslateItem(key, translated, hit.kind, hit.intermediary)
    }
}
