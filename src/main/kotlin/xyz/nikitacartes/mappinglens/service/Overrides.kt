package xyz.nikitacartes.mappinglens.service

import xyz.nikitacartes.mappinglens.db.ClassDecl
import xyz.nikitacartes.mappinglens.model.MethodOverrides
import org.objectweb.asm.Opcodes
import org.objectweb.asm.Type

/**
 * Which methods of one version override each other. [lookup] gives the declarations of a class, and [flags]
 * gives the access flags of its methods by `name:descriptor`. A method without flags counts as public.
 *
 * An override can have other types than the method that it overrides. The compiler then adds a bridge: the
 * class with `scale(CreeperRenderState)` also has a synthetic `scale(LivingEntityRenderState)`, and only the
 * bridge has the descriptor of the supertype. A method therefore counts together with its bridges here, and
 * an answer names the method that the source has.
 */
class Overrides(private val lookup: (String) -> ClassDecl?, private val flags: (String) -> Map<String, Int>) {

    /** A method of a class. [member] and [bridges] have the form `name:descriptor`. */
    class Method(val owner: String, val member: String, val bridges: List<String>, val packagePrivate: Boolean) {
        val key get() = "$owner:$member"
        val members get() = bridges + member
        val packageName get() = owner.substringBeforeLast('/', "")
    }

    private val decls = HashMap<String, ClassDecl?>()
    private val methods = HashMap<String, Map<String, Method>>()

    private fun decl(owner: String): ClassDecl? = decls.getOrPut(owner) { lookup(owner) }

    /** The methods of [owner] that take part in overriding, by each `name:descriptor` that they have. */
    private fun methodsOf(owner: String): Map<String, Method> = methods.getOrPut(owner) {
        val access = flags(owner)
        fun has(member: String, flag: Int) = access.getOrDefault(member, 0) and flag != 0
        val (bridges, own) = decl(owner)?.members.orEmpty()
            .filter { ":(" in it && !it.startsWith("<") && !has(it, Opcodes.ACC_PRIVATE or Opcodes.ACC_STATIC) }
            // The obfuscation can drop the bridge flag, and it keeps the synthetic one.
            .partition { has(it, Opcodes.ACC_SYNTHETIC) }
        // A bridge without a method in the same class only makes an inherited method visible.
        val bridgesOf = bridges.groupBy { bridge -> own.filter { sameShape(it, bridge) }.maxByOrNull { related(it, bridge) } ?: bridge }
        (own + bridgesOf.keys).distinct().flatMap { member ->
            val visible = has(member, Opcodes.ACC_PUBLIC or Opcodes.ACC_PROTECTED) || member !in access
            val method = Method(owner, member, bridgesOf[member].orEmpty() - member, !visible)
            method.members.map { it to method }
        }.toMap()
    }

    private fun sameShape(member: String, bridge: String) =
        member.substringBefore(':') == bridge.substringBefore(':') && parameters(member).size == parameters(bridge).size

    /** How many parameters of [member] have the type of the same parameter of [bridge] or a subtype of it. */
    private fun related(member: String, bridge: String) =
        parameters(member).zip(parameters(bridge)).count { (type, bridged) -> extends(type, bridged) }

    private fun parameters(member: String) =
        Type.getArgumentTypes(member.substringAfter(':')).map { it.descriptor.removePrefix("L").removeSuffix(";") }

    private fun extends(type: String, other: String): Boolean =
        type == other || decl(type)?.supertypes.orEmpty().any { extends(it, other) }

    /**
     * The methods that [start] overrides when [up] is true, else the ones that override it. The nearest come
     * first. A method with a bridge adds its other descriptor to the ones that the classes behind it are
     * asked for.
     */
    private fun reach(start: Method, up: Boolean): List<Method> {
        val found = LinkedHashSet<Method>()
        val asked = HashMap<String, Set<String>>()
        val queue = ArrayDeque<Pair<String, Set<String>>>()
        fun follow(owner: String, members: Set<String>) = decl(owner)?.let { if (up) it.supertypes else it.subtypes }.orEmpty().forEach { queue += it to members }
        follow(start.owner, start.members.toSet())
        while (queue.isNotEmpty()) {
            val (owner, members) = queue.removeFirst()
            val before = asked[owner].orEmpty()
            if (before.containsAll(members)) continue
            val own = members.mapNotNull { methodsOf(owner)[it] }.filter { method ->
                val overridden = if (up) method else start
                !overridden.packagePrivate || method.packageName == start.packageName
            }
            found += own
            asked[owner] = before + members + own.flatMap { it.members }
            follow(owner, asked.getValue(owner))
        }
        return found.toList()
    }

    /** Each method of [owner] that overrides another one or that has an override. */
    fun of(owner: String): List<MethodOverrides> = methodsOf(owner).values.distinct().map { method ->
        MethodOverrides(method.key, reach(method, up = true).map { it.key }, reach(method, up = false).map { it.key })
    }.filter { it.overrides.isNotEmpty() || it.overriddenBy.isNotEmpty() }

    /**
     * The method [key] with everything that it overrides and that overrides it, over any number of steps. A
     * call through one of these methods can run each of the others. Empty when [key] is not such a method.
     */
    fun family(key: String): Set<Method> {
        val family = LinkedHashSet<Method>()
        val queue = ArrayDeque(listOfNotNull(methodsOf(key.substringBefore(':'))[key.substringAfter(':')]))
        while (queue.isNotEmpty()) {
            val method = queue.removeFirst()
            if (family.add(method)) queue += reach(method, up = true) + reach(method, up = false)
        }
        return family
    }
}
