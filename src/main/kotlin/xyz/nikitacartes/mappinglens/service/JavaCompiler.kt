package xyz.nikitacartes.mappinglens.service

import com.sun.source.tree.CompilationUnitTree
import com.sun.source.util.JavacTask
import xyz.nikitacartes.mappinglens.db.Jar
import java.io.ByteArrayInputStream
import java.io.InputStream
import java.io.Writer
import java.lang.ref.SoftReference
import java.net.URI
import java.nio.file.Path
import java.util.concurrent.ConcurrentLinkedQueue
import javax.tools.FileObject
import javax.tools.ForwardingJavaFileManager
import javax.tools.JavaFileManager.Location
import javax.tools.JavaFileObject
import javax.tools.JavaFileObject.Kind
import javax.tools.SimpleJavaFileObject
import javax.tools.StandardJavaFileManager
import javax.tools.StandardLocation
import javax.tools.ToolProvider

/** Reads Java source with the compiler of the JDK, which writes no class file here. */
object JavaCompiler {
    private val compiler = checkNotNull(ToolProvider.getSystemJavaCompiler()) { "MappingLens needs a JDK, because a JRE has no compiler" }

    // `-proc:none` runs no annotation processor. The two hidden options keep the types of a class whose
    // source has an error, and leave out the checks that come after the types.
    private val options = listOf(
        "-proc:none", "-implicit:none", "-Xlint:none", "-nowarn",
        "-XDshould-stop.ifError=ATTR", "-XDshould-stop.ifNoError=ATTR",
    )

    /** The file managers that no task uses. One manager serves one task at a time, and it remembers the classes of the JDK. */
    private val idle = ConcurrentLinkedQueue<StandardJavaFileManager>()

    /**
     * Runs [read] on the syntax tree of [source], the file of the class [className]. The types of the
     * tree come from the JDK and from [classPath], where the first jar that has a class wins.
     */
    fun <T> read(className: String, source: String, classPath: List<ClassJar>, read: (JavacTask, CompilationUnitTree) -> T): T {
        val manager = idle.poll() ?: compiler.getStandardFileManager({}, null, null)
        try {
            val file = object : SimpleJavaFileObject(URI("string", null, "/$className.java", null), Kind.SOURCE) {
                override fun getCharContent(ignoreEncodingErrors: Boolean): CharSequence = source
            }
            val task = compiler.getTask(Writer.nullWriter(), Jars(manager, classPath), {}, options, null, listOf(file)) as JavacTask
            return read(task, task.parse().first())
        } finally {
            idle += manager
        }
    }

    private class Jars(manager: StandardJavaFileManager, private val classPath: List<ClassJar>) :
        ForwardingJavaFileManager<StandardJavaFileManager>(manager) {

        override fun hasLocation(location: Location): Boolean =
            location == StandardLocation.CLASS_PATH || location != StandardLocation.SOURCE_PATH && super.hasLocation(location)

        override fun list(location: Location, packageName: String, kinds: Set<Kind>, recurse: Boolean): Iterable<JavaFileObject> =
            if (location != StandardLocation.CLASS_PATH) super.list(location, packageName, kinds, recurse)
            else if (Kind.CLASS !in kinds) emptyList()
            else classPath.flatMap { it.packages[packageName].orEmpty() }

        override fun inferBinaryName(location: Location, file: JavaFileObject): String? =
            if (file is ClassFile) file.className else super.inferBinaryName(location, file)

        override fun isSameFile(a: FileObject, b: FileObject): Boolean = a === b
    }
}

/** The classes of [jar] by package. The jar stays open as long as the object lives. The [path] tells two jars apart. */
class ClassJar(path: Path, jar: Jar) {
    val packages: Map<String, List<JavaFileObject>>

    init {
        val uri = path.toUri()
        packages = jar.names.asSequence()
            .filter(::isOnClassPath)
            .map { ClassFile(jar, uri, it.removeSuffix(".class").replace('/', '.')) }
            .groupBy { it.className.substringBeforeLast('.', "") }
    }

    companion object {
        /** Whether the entry [name] is a class to compile against. A release-specific class of a multi-release jar lies under META-INF. */
        fun isOnClassPath(name: String): Boolean = name.endsWith(".class") && !name.startsWith("META-INF/") && name != "module-info.class"
    }
}

private class ClassFile(private val jar: Jar, uri: URI, val className: String) : SimpleJavaFileObject(uri, Kind.CLASS) {

    /** The compiler reads the same few hundred classes for almost each source. */
    private var bytes = SoftReference<ByteArray>(null)

    override fun openInputStream(): InputStream = ByteArrayInputStream(
        bytes.get() ?: jar.read(className.replace('.', '/') + ".class")!!.also { bytes = SoftReference(it) }
    )
}
