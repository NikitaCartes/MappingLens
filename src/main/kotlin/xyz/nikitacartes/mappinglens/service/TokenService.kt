package xyz.nikitacartes.mappinglens.service

import com.sun.source.tree.ClassTree
import com.sun.source.tree.CompilationUnitTree
import com.sun.source.tree.IdentifierTree
import com.sun.source.tree.MemberReferenceTree
import com.sun.source.tree.MemberSelectTree
import com.sun.source.tree.MethodTree
import com.sun.source.tree.Tree
import com.sun.source.tree.VariableTree
import com.sun.source.util.JavacTask
import com.sun.source.util.TreePathScanner
import com.sun.source.util.Trees
import org.slf4j.LoggerFactory
import xyz.nikitacartes.mappinglens.config.AppConfig
import xyz.nikitacartes.mappinglens.config.lruCache
import xyz.nikitacartes.mappinglens.model.SourceToken
import xyz.nikitacartes.mappinglens.model.TokensResponse
import java.nio.file.Path
import java.util.Optional
import javax.lang.model.element.Element
import javax.lang.model.element.ElementKind
import javax.lang.model.element.ExecutableElement
import javax.lang.model.element.NestingKind
import javax.lang.model.element.TypeElement
import javax.lang.model.type.ArrayType
import javax.lang.model.type.DeclaredType
import javax.lang.model.type.TypeKind
import javax.lang.model.type.TypeMirror

/**
 * Resolves every class/method/field identifier in a decompiled `.java` to its owner/name/descriptor
 * with the compiler of the JDK (classpath = the version's named jar and its libraries). Returns
 * `{source, tokens}` so the frontend can map a cursor position to a symbol exactly like mcsrc.
 *
 * Any identifier the compiler cannot resolve is skipped, so a partial failure degrades gracefully
 * rather than dropping the whole file.
 */
class TokenService(private val config: AppConfig, private val bytecodeService: BytecodeService) {

    // An ordinary class takes 5 ms and the largest ones 100 to 300 ms. An entry of the token cache is the
    // whole class source plus a token for each identifier: 40 KB for an average class, 970 KB for one
    // of the largest. The versions share most of the library jars.
    private val jarCache = lruCache<Path, Optional<ClassJar>>(config.cache.classJars)
    private val tokenCache = lruCache<Triple<String, String, String>, TokensResponse>(config.cache.tokens)

    fun tokens(versionId: String, className: String, namespace: String): TokensResponse? {
        if (namespace != "yarn" && namespace != "mojmap") return null
        tokenCache[Triple(versionId, className, namespace)]?.let { return it }
        val src = bytecodeService.source(versionId, className, namespace) ?: return null
        val jar = config.sources.remappedJar(versionId, namespace) ?: return null
        // The Minecraft classes and the dependencies of Minecraft (Guava, Brigadier, DataFixerUpper,
        // fastutil and so on), so that a name of a library type resolves as well.
        val classPath = (listOf(jar) + config.sources.libraryJars(versionId)).mapNotNull(::classJar)
        val resp = TokensResponse(versionId, className, namespace, src.source, tokensFor(className, src.source, classPath))
        tokenCache[Triple(versionId, className, namespace)] = resp
        return resp
    }

    /** Null for an unreadable jar, which costs a few unresolved names and not the whole answer. */
    private fun classJar(path: Path): ClassJar? =
        (jarCache[path] ?: Optional.ofNullable(runCatching { ClassJar(path, config.sources.open(path)) }.getOrNull()).also { jarCache[path] = it })
            .orElse(null)

    companion object {
        private val logger = LoggerFactory.getLogger(TokenService::class.java)

        /** The tokens of [source], the file of the class [className]. */
        fun tokensFor(className: String, source: String, classPath: List<ClassJar>): List<SourceToken> = try {
            JavaCompiler.read(className, source, classPath) { task, unit ->
                task.analyze()
                TokenScanner(task, unit, source).tokens()
            }
        } catch (e: RuntimeException) {
            // The compiler can fail on code that the decompiler got wrong. The source is still an answer.
            logger.warn("No tokens for {}", className, e)
            emptyList()
        }
    }
}

private class TokenScanner(task: JavacTask, private val unit: CompilationUnitTree, private val source: String) :
    TreePathScanner<Unit, Unit>() {

    private val trees = Trees.instance(task)
    private val positions = trees.sourcePositions
    private val elements = task.elements
    private val types = task.types
    private val out = ArrayList<SourceToken>()

    /**
     * The internal name of each imported class by its simple name, for a class that no jar has. Most of
     * those are annotations: `javax.annotation.Nullable`, `net.fabricmc.api.Environment`. A nested
     * class is not here, because its binary name would be a guess.
     */
    private val imports: Map<String, String> = unit.imports.filter { !it.isStatic }
        .map { it.qualifiedIdentifier.toString() }
        .filter { it.substringBeforeLast('.').substringAfterLast('.').first().isLowerCase() }
        .associate { it.substringAfterLast('.') to it.replace('.', '/') }

    fun tokens(): List<SourceToken> {
        scan(unit, Unit)
        return out
    }

    override fun visitIdentifier(node: IdentifierTree, p: Unit) = use(node.name, start(node))

    override fun visitMemberSelect(node: MemberSelectTree, p: Unit) {
        use(node.identifier, end(node) - node.identifier.length)
        super.visitMemberSelect(node, p)
    }

    override fun visitMemberReference(node: MemberReferenceTree, p: Unit) {
        if (node.mode == MemberReferenceTree.ReferenceMode.INVOKE) use(node.name, end(node) - node.name.length)
        super.visitMemberReference(node, p)
    }

    override fun visitClass(node: ClassTree, p: Unit) {
        if (node.simpleName.isNotEmpty()) declaration(node.simpleName, maxOf(start(node), end(node.modifiers)))
        super.visitClass(node, p)
    }

    override fun visitMethod(node: MethodTree, p: Unit) {
        // A constructor has no return type, and the accessor of a record component has no position.
        if (node.returnType != null && start(node) >= 0) declaration(node.name, end(node.returnType))
        super.visitMethod(node, p)
    }

    override fun visitVariable(node: VariableTree, p: Unit) {
        val element = trees.getElement(currentPath)
        if (element?.kind == ElementKind.ENUM_CONSTANT) {
            declaration(node.name, maxOf(start(node), end(node.modifiers)))
        } else if (element?.kind == ElementKind.FIELD) declaration(node.name, end(node.type))
        super.visitVariable(node, p)
    }

    private fun use(name: CharSequence, start: Long) {
        // `this`, `super` and `Outer.class` are fields to the compiler. The tree also has names that the source
        // does not have: `value` in `@Target(FIELD)`, and the enum at each of its constants.
        if (name.toString() !in KEYWORDS && source.startsWith(name.toString(), start.toInt())) {
            token(start, name, trees.getElement(currentPath), declaration = false)
        }
    }

    private fun declaration(name: CharSequence, from: Long) =
        token(indexOf(name.toString(), from.toInt()).toLong(), name, trees.getElement(currentPath), declaration = true)

    /** The first [name] at or after [from] that is a whole identifier, or -1. */
    private fun indexOf(name: String, from: Int): Int {
        var at = source.indexOf(name, from)
        while (at >= 0) {
            val end = at + name.length
            if ((at == 0 || !source[at - 1].isJavaIdentifierPart()) && (end == source.length || !source[end].isJavaIdentifierPart())) break
            at = source.indexOf(name, end)
        }
        return at
    }

    private fun token(start: Long, name: CharSequence, element: Element?, declaration: Boolean) {
        if (start < 0 || element == null) return
        val line = unit.lineMap.getLineNumber(start)
        val column = (start - unit.lineMap.getStartPosition(line)).toInt() + 1
        fun add(type: String, owner: String, member: String?, descriptor: String?) {
            out += SourceToken(line.toInt(), column, line.toInt(), column + name.length, type, owner, member, descriptor, declaration)
        }
        when {
            element is TypeElement -> add("class", internalOf(element) ?: return, null, null)
            element.kind.isField -> {
                val owner = ownerOf(element) ?: return
                add("field", owner, element.simpleName.toString(), descriptorOf(element.asType()) ?: return)
            }
            element.kind == ElementKind.METHOD -> {
                val owner = ownerOf(element) ?: return
                val method = element as ExecutableElement
                val parameters = method.parameters.map { descriptorOf(it.asType()) ?: return }
                val result = descriptorOf(method.returnType) ?: return
                add("method", owner, method.simpleName.toString(), parameters.joinToString("", "(", ")") + result)
            }
        }
    }

    /** Null for a member of an array type, which has the class `Array` without a package. */
    private fun ownerOf(member: Element): String? =
        (member.enclosingElement as? TypeElement)?.let(::internalOf)?.takeIf { it != "Array" }

    /** Null for an anonymous class and for each class inside, because the source has no name for them. */
    private fun internalOf(type: TypeElement): String? {
        if (type.asType().kind == TypeKind.ERROR) return imports[type.simpleName.toString()]
        val anonymous = generateSequence<Element>(type) { it.enclosingElement }
            .any { it is TypeElement && it.nestingKind == NestingKind.ANONYMOUS }
        return if (anonymous) null else binaryName(type)
    }

    private fun binaryName(type: TypeElement): String = elements.getBinaryName(type).toString().replace('.', '/')

    private fun descriptorOf(type: TypeMirror): String? {
        val erased = types.erasure(type)
        return when (erased.kind) {
            TypeKind.BOOLEAN -> "Z"
            TypeKind.BYTE -> "B"
            TypeKind.SHORT -> "S"
            TypeKind.CHAR -> "C"
            TypeKind.INT -> "I"
            TypeKind.LONG -> "J"
            TypeKind.FLOAT -> "F"
            TypeKind.DOUBLE -> "D"
            TypeKind.VOID -> "V"
            TypeKind.ARRAY -> descriptorOf((erased as ArrayType).componentType)?.let { "[$it" }
            TypeKind.DECLARED -> "L" + binaryName((erased as DeclaredType).asElement() as TypeElement) + ";"
            else -> null
        }
    }

    private fun start(tree: Tree): Long = positions.getStartPosition(unit, tree)

    private fun end(tree: Tree): Long = positions.getEndPosition(unit, tree)

    private companion object {
        val KEYWORDS = setOf("this", "super", "class", "*")
    }
}
