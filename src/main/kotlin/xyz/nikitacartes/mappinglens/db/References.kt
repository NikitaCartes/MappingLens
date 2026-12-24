package xyz.nikitacartes.mappinglens.db

import xyz.nikitacartes.mappinglens.service.ReferenceService.Referrer
import xyz.nikitacartes.mappinglens.service.Referrers

/** The callers of the members of one class, as the text that the index holds. */
object References {

    /**
     * A member key on its own line, then its referring sites indented by a tab. Java names and
     * descriptors carry neither tab nor newline, so no escaping is needed. The lines are sorted, so
     * the text of a class stays the same when nothing about its callers changed.
     */
    fun encode(members: Map<String, Referrers>): ByteArray {
        val out = StringBuilder()
        for ((member, referrers) in members.toSortedMap()) {
            out.append(member).append('\n')
            referrers.map { (referrer, count) ->
                "\t${referrer.owner}\t${referrer.member.orEmpty()}\t${referrer.descriptor.orEmpty()}\t${referrer.kind}" +
                    "\t${referrer.synthetic.orEmpty()}\t$count\n"
            }.sorted().forEach(out::append)
        }
        return out.toString().encodeToByteArray()
    }

    fun decode(bytes: ByteArray): Map<String, Referrers> {
        val members = HashMap<String, MutableMap<Referrer, Int>>()
        var current: MutableMap<Referrer, Int>? = null
        // The class itself is keyed by the empty string, so an empty line is a member header
        // rather than padding. Only the terminator of the very last row is dropped.
        for (line in String(bytes, Charsets.UTF_8).removeSuffix("\n").split('\n')) {
            if (line.firstOrNull() != '\t') {
                current = members.getOrPut(line) { HashMap() }
                continue
            }
            val f = line.substring(1).split('\t')
            current?.put(
                Referrer(
                    owner = f[0],
                    member = f[1].ifEmpty { null },
                    descriptor = f[2].ifEmpty { null },
                    kind = f[3],
                    synthetic = f[4].ifEmpty { null },
                ),
                f[5].toInt(),
            )
        }
        return members
    }
}
