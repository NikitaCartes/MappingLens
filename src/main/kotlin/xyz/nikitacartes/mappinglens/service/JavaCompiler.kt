package xyz.nikitacartes.mappinglens.service

import com.sun.source.tree.CompilationUnitTree
import com.sun.source.util.JavacTask
import java.io.ByteArrayInputStream
import java.io.InputStream
import java.io.Writer
import java.lang.ref.SoftReference
import java.net.URI
import java.nio.file.Path
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.zip.ZipFile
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

/** The classes of the jar at [path] by package. The file stays open as long as the object lives. */
class ClassJar(path: Path) {
    val packages: Map<String, List<JavaFileObject>>

    init {
        val zip = ZipFile(path.toFile())
        val uri = path.toUri()
        packages = zip.entries().asSequence().map { it.name }
            // A release-specific class of a multi-release jar lies under META-INF.
            .filter { it.endsWith(".class") && !it.startsWith("META-INF/") && it != "module-info.class" }
            .map { ClassFile(zip, uri, it.removeSuffix(".class").replace('/', '.')) }
            .groupBy { it.className.substringBeforeLast('.', "") }
    }
}

private class ClassFile(private val zip: ZipFile, jar: URI, val className: String) : SimpleJavaFileObject(jar, Kind.CLASS) {

    /** The compiler reads the same few hundred classes for almost each source. */
    private var bytes = SoftReference<ByteArray>(null)

    override fun openInputStream(): InputStream = ByteArrayInputStream(
        bytes.get() ?: zip.getInputStream(zip.getEntry(className.replace('.', '/') + ".class")).use { it.readAllBytes() }
            .also { bytes = SoftReference(it) }
    )
}
