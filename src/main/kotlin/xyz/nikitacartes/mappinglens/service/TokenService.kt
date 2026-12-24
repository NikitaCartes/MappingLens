package xyz.nikitacartes.mappinglens.service

import com.github.javaparser.JavaParser
import com.github.javaparser.ParserConfiguration
import com.github.javaparser.ast.ImportDeclaration
import com.github.javaparser.ast.Node
import com.github.javaparser.ast.NodeList
import com.github.javaparser.ast.body.FieldDeclaration
import com.github.javaparser.ast.body.MethodDeclaration
import com.github.javaparser.ast.body.TypeDeclaration
import com.github.javaparser.ast.body.VariableDeclarator
import com.github.javaparser.ast.expr.AnnotationExpr
import com.github.javaparser.ast.expr.Expression
import com.github.javaparser.ast.expr.FieldAccessExpr
import com.github.javaparser.ast.expr.MethodCallExpr
import com.github.javaparser.ast.expr.Name
import com.github.javaparser.ast.expr.NameExpr
import com.github.javaparser.ast.expr.SimpleName
import com.github.javaparser.ast.stmt.BlockStmt
import com.github.javaparser.ast.stmt.Statement
import com.github.javaparser.ast.type.ClassOrInterfaceType
import com.github.javaparser.resolution.TypeSolver
import com.github.javaparser.resolution.declarations.ResolvedMethodDeclaration
import com.github.javaparser.resolution.declarations.ResolvedReferenceTypeDeclaration
import com.github.javaparser.resolution.declarations.ResolvedTypeDeclaration
import com.github.javaparser.resolution.model.SymbolReference
import com.github.javaparser.resolution.types.ResolvedPrimitiveType
import com.github.javaparser.resolution.types.ResolvedType
import com.github.javaparser.symbolsolver.JavaSymbolSolver
import com.github.javaparser.symbolsolver.javaparsermodel.JavaParserFacade
import com.github.javaparser.symbolsolver.javaparsermodel.JavaParserFactory
import com.github.javaparser.symbolsolver.javassistmodel.JavassistFactory
import com.github.javaparser.symbolsolver.resolution.typesolvers.CombinedTypeSolver
import com.github.javaparser.symbolsolver.resolution.typesolvers.ReflectionTypeSolver
import javassist.JarClassPool
import xyz.nikitacartes.mappinglens.config.AppConfig
import xyz.nikitacartes.mappinglens.config.lruCache
import xyz.nikitacartes.mappinglens.model.SourceToken
import xyz.nikitacartes.mappinglens.model.TokensResponse
import java.nio.file.Path
import java.util.Optional
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

/**
 * Resolves every class/method/field identifier in a decompiled `.java` to its owner/name/descriptor
 * by parsing the source with JavaParser's symbol solver (classpath = the version's named jar). Returns
 * `{source, tokens}` so the frontend can map a cursor position to a symbol exactly like mcsrc.
 *
 * Both the (expensive) per-(version,namespace) symbol solver and the per-class token result are cached;
 * the index is immutable for the server's lifetime. Any identifier the solver can't resolve is skipped,
 * so a partial failure degrades gracefully rather than dropping the whole file.
 */
class TokenService(private val config: AppConfig, private val bytecodeService: BytecodeService) {

    // Resolving one of the large classes costs 0.2 to 0.7s measured over 26.3-snapshot-9, almost all of
    // it JavaParser symbol resolution, so a resolved class is worth holding. An entry is the whole class source plus a
    // token for each identifier: 40 KB for an average class, 970 KB for one of the largest.
    // `cache.tokens` bounds this map and `cache.symbol-solvers` the other one. The heap of a solver
    // is bounded by [releaseSolverMemory].
    private val solverCache = lruCache<Pair<String, String>, Optional<TypeSolver>>(config.cache.symbolSolvers)
    private val tokenCache = lruCache<Triple<String, String, String>, TokensResponse>(config.cache.tokens)
    private val resolvedClasses = AtomicInteger()

    fun tokens(versionId: String, className: String, namespace: String): TokensResponse? {
        if (namespace != "yarn" && namespace != "mojmap") return null
        tokenCache[Triple(versionId, className, namespace)]?.let { return it }
        val src = bytecodeService.source(versionId, className, namespace) ?: return null
        val solver = solverFor(versionId, namespace) ?: return null
        val resp = TokensResponse(versionId, className, namespace, src.source, tokensFor(src.source, solver))
        tokenCache[Triple(versionId, className, namespace)] = resp
        releaseSolverMemory()
        return resp
    }

    /**
     * Empties the static map in which JavaParser keeps every solver it has seen, once per
     * [CLASSES_PER_RELEASE] resolved classes. An entry of that map holds its own key, so it is never
     * collected, and it grows by about 0.2 MB with each class. A request that runs at the same time
     * loses what was memoized and resolves it again.
     */
    private fun releaseSolverMemory() {
        if (resolvedClasses.incrementAndGet() % CLASSES_PER_RELEASE != 0) return
        // `get` locks the class and `clearInstances` does not, and the map underneath is not concurrent.
        synchronized(JavaParserFacade::class.java) { JavaParserFacade.clearInstances() }
    }

    private fun solverFor(versionId: String, namespace: String): TypeSolver? {
        val key = versionId to namespace
        solverCache[key]?.let { return it.orElse(null) }
        val built = buildSolver(versionId, namespace)
        solverCache[key] = built
        return built.orElse(null)
    }

    private fun buildSolver(versionId: String, namespace: String): Optional<TypeSolver> {
        val jar = config.sources.remappedJar(versionId, namespace) ?: return Optional.empty()
        // The JDK, the Minecraft classes, and the dependencies of Minecraft (Guava, Brigadier,
        // DataFixerUpper, fastutil and so on), so that a name of a library type resolves as well.
        // One zip handle for each jar stays open as long as the solver.
        return Optional.of(solverOf(listOf(jar) + config.sources.libraryJars(versionId)))
    }

    /**
     * The statements of a block, where a search looks for the node itself. JavaParser searches the block
     * for each name it resolves, and `equals` compares two whole trees. That took 60% of the time of
     * the class `DataFixers`, which has one very long method.
     */
    private class Statements(nodes: List<Statement>) : NodeList<Statement>(nodes) {
        override fun indexOf(element: Statement): Int = indexOfFirst { it === element }
    }

    /**
     * Returns the same declaration for a type each time. [CombinedTypeSolver] keeps the declarations in
     * a `WeakHashMap`, so a garbage collection drops them, and the next search makes new ones. Two
     * declarations of one enum or interface are not equal, and JavaParser then finds no overload that
     * takes the type.
     */
    private class Remembered(private val solver: TypeSolver) : TypeSolver by solver {
        private val solved = ConcurrentHashMap<String, SymbolReference<ResolvedReferenceTypeDeclaration>>()

        override fun tryToSolveType(name: String): SymbolReference<ResolvedReferenceTypeDeclaration> {
            solved[name]?.let { return it }
            val found = solver.tryToSolveType(name)
            return if (found.isSolved) solved.putIfAbsent(name, found) ?: found else found
        }
    }

    /** Resolves a type by its name in Java source out of [pool]. */
    private class JarSolver(private val pool: JarClassPool) : TypeSolver {
        private var parent: TypeSolver? = null
        override fun getParent(): TypeSolver? = parent
        override fun setParent(parent: TypeSolver) { this.parent = parent }

        override fun tryToSolveType(name: String): SymbolReference<ResolvedReferenceTypeDeclaration> {
            val known = pool.names[name] ?: return SymbolReference.unsolved()
            return SymbolReference.solved(JavassistFactory.toTypeDeclaration(pool.get(known), root))
        }
    }

    companion object {
        private const val CLASSES_PER_RELEASE = 200

        /** Resolves the types of the JDK and of [jars]. */
        internal fun solverOf(jars: List<Path>): TypeSolver =
            CombinedTypeSolver(Remembered(ReflectionTypeSolver()), Remembered(JarSolver(JarClassPool(jars))))

        /** Resolve all tokens in [source] using [solver]. Pure — testable with any TypeSolver. */
        fun tokensFor(source: String, solver: TypeSolver): List<SourceToken> {
            val config = ParserConfiguration()
                .setSymbolResolver(JavaSymbolSolver(solver))
                .setLanguageLevel(ParserConfiguration.LanguageLevel.JAVA_21)
            val cu = JavaParser(config).parse(source).result.orElse(null) ?: return emptyList()
            cu.findAll(BlockStmt::class.java).forEach { it.statements = Statements(it.statements) }

            val tokens = ArrayList<SourceToken>()
            cu.walk { node ->
                try {
                    emit(node, solver, tokens)
                } catch (_: Throwable) {
                    // Unresolved symbol (missing classpath entry, decompiler quirk): skip this identifier.
                }
            }
            return tokens
        }

        private fun emit(node: Node, solver: TypeSolver, out: MutableList<SourceToken>) {
            when (node) {
                is MethodCallExpr -> methodToken(node.name, node.resolve(), declaration = false, out)
                is MethodDeclaration -> methodToken(node.name, node.resolve(), declaration = true, out)
                is ClassOrInterfaceType -> {
                    val rt = node.resolve()
                    if (rt.isReferenceType) {
                        val decl = rt.asReferenceType().typeDeclaration.orElse(null) ?: return
                        classToken(node.name, internalOf(decl), declaration = false, out)
                    }
                }
                is TypeDeclaration<*> -> classToken(node.name, internalOf(node.resolve()), declaration = true, out)
                is ImportDeclaration -> importToken(node, solver, out)
                is AnnotationExpr -> classToken(lastSegment(node.name), internalOf(node.resolve()), declaration = false, out)
                is FieldAccessExpr -> valueOrClassToken(node, node.name, solver, out)
                is NameExpr -> valueOrClassToken(node, node.name, solver, out)
                is VariableDeclarator -> {
                    if (node.parentNode.orElse(null) is FieldDeclaration) {
                        fieldToken(node.name, node.resolve(), declaration = true, out)
                    }
                }
            }
        }

        /**
         * A name in an expression is a value, or the class a static member is read from: `ItemTags` in
         * `ItemTags.PLANKS`. JavaParser resolves the first kind alone, and it throws on the second.
         */
        private fun valueOrClassToken(
            node: Expression,
            name: SimpleName,
            solver: TypeSolver,
            out: MutableList<SourceToken>,
        ) {
            val value = runCatching {
                if (node is NameExpr) node.resolve() else (node as FieldAccessExpr).resolve()
            }.getOrNull()
            if (value != null) return fieldToken(name, value, declaration = false, out)
            val type = JavaParserFactory.getContext(node, solver).solveType(node.toString(), null)
            if (type.isSolved) classToken(name, internalOf(type.correspondingDeclaration), declaration = false, out)
        }

        /** The class an import names, on its last segment. A static import names the class before the member. */
        private fun importToken(node: ImportDeclaration, solver: TypeSolver, out: MutableList<SourceToken>) {
            // `import a.b.*` names a package, and `import static a.b.C.*` names the class C.
            if (node.isAsterisk && !node.isStatic) return
            val name = if (node.isStatic && !node.isAsterisk) node.name.qualifier.orElse(null) ?: return else node.name
            val type = solver.tryToSolveType(name.asString())
            if (type.isSolved) classToken(lastSegment(name), internalOf(type.correspondingDeclaration), declaration = false, out)
        }

        private fun methodToken(name: SimpleName, m: ResolvedMethodDeclaration, declaration: Boolean, out: MutableList<SourceToken>) {
            val range = rangeOf(name) ?: return
            out += SourceToken(
                range[0], range[1], range[2], range[3],
                type = "method",
                className = internalOf(m.declaringType()),
                name = m.name,
                descriptor = methodDescriptor(m),
                declaration = declaration,
            )
        }

        private fun fieldToken(name: SimpleName, resolved: Any, declaration: Boolean, out: MutableList<SourceToken>) {
            val value = resolved as? com.github.javaparser.resolution.declarations.ResolvedValueDeclaration ?: return
            if (!value.isField) return
            val field = value.asField()
            val range = rangeOf(name) ?: return
            out += SourceToken(
                range[0], range[1], range[2], range[3],
                type = "field",
                className = internalOf(field.declaringType()),
                name = field.name,
                descriptor = descriptorOf(field.type),
                declaration = declaration,
            )
        }

        private fun classToken(name: SimpleName, internal: String, declaration: Boolean, out: MutableList<SourceToken>) =
            classToken(rangeOf(name), internal, declaration, out)

        private fun classToken(range: IntArray?, internal: String, declaration: Boolean, out: MutableList<SourceToken>) {
            if (range == null) return
            out += SourceToken(range[0], range[1], range[2], range[3], type = "class", className = internal, declaration = declaration)
        }

        /** Monaco-style range [startLine, startCol, endLine, endColExclusive] for a name node. */
        private fun rangeOf(name: SimpleName): IntArray? {
            val r = name.range.orElse(null) ?: return null
            return intArrayOf(r.begin.line, r.begin.column, r.end.line, r.end.column + 1)
        }

        /** The range of `Entity` in `net.minecraft.world.entity.Entity`: a [Name] covers all its segments. */
        private fun lastSegment(name: Name): IntArray? {
            val r = name.range.orElse(null) ?: return null
            return intArrayOf(r.end.line, r.end.column + 1 - name.identifier.length, r.end.line, r.end.column + 1)
        }

        /**
         * Qualified name (dots) + package name -> JVM internal name (slashes for packages, `$` for nesting).
         * JavaParser names an anonymous class `Anonymous-<random UUID>`. No class has that name, so the
         * identifier is skipped like one that does not resolve.
         */
        private fun internalOf(decl: ResolvedTypeDeclaration): String {
            val qn = decl.qualifiedName
            check('-' !in qn) { "Anonymous class: $qn" }
            val pkg = runCatching { decl.packageName }.getOrDefault("")
            if (pkg.isEmpty()) return qn.replace('.', '$')
            val rest = qn.removePrefix("$pkg.")
            return pkg.replace('.', '/') + "/" + rest.replace('.', '$')
        }

        private fun methodDescriptor(m: ResolvedMethodDeclaration): String {
            val params = (0 until m.numberOfParams).joinToString("") { descriptorOf(m.getParam(it).type) }
            return "($params)${descriptorOf(m.returnType)}"
        }

        private fun descriptorOf(t: ResolvedType): String = when {
            t.isVoid -> "V"
            t.isPrimitive -> when (t.asPrimitive()) {
                ResolvedPrimitiveType.BOOLEAN -> "Z"
                ResolvedPrimitiveType.BYTE -> "B"
                ResolvedPrimitiveType.SHORT -> "S"
                ResolvedPrimitiveType.CHAR -> "C"
                ResolvedPrimitiveType.INT -> "I"
                ResolvedPrimitiveType.LONG -> "J"
                ResolvedPrimitiveType.FLOAT -> "F"
                ResolvedPrimitiveType.DOUBLE -> "D"
            }
            t.isArray -> "[" + descriptorOf(t.asArrayType().componentType)
            t.isReferenceType -> {
                val rt = t.asReferenceType()
                val decl = rt.typeDeclaration.orElse(null)
                "L" + (if (decl != null) internalOf(decl) else rt.qualifiedName.replace('.', '/')) + ";"
            }
            // Generic type variable: erase to its first bound (JVM erasure), or Object when unbounded.
            t.isTypeVariable -> {
                val bound = t.asTypeVariable().asTypeParameter().bounds.firstOrNull()?.type
                if (bound != null && !bound.isTypeVariable) descriptorOf(bound) else "Ljava/lang/Object;"
            }
            else -> "Ljava/lang/Object;"
        }
    }
}
