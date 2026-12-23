package javassist

import java.io.InputStream
import java.net.URL
import java.nio.file.Path
import java.util.zip.ZipFile

/**
 * The classes of [jars], where the first jar that has a class wins.
 *
 * Javassist reads the whole `InnerClasses` table of a class each time somebody asks for its modifiers.
 * JavaParser asks once for each visible field of each name it resolves, and 79% of the time of
 * `/tokens` went there. [ReadOnlyClass] remembers the answer, because nothing here edits a class.
 * The type it extends is private to this package, so this file has to be in the package.
 */
class JarClassPool(jars: List<Path>) : ClassPool() {
    private val jarOf = HashMap<String, ZipFile>()

    /** Every class name with dots alone, as Java source spells it, and the name that Javassist uses. */
    val names = HashMap<String, String>()

    init {
        for (jar in jars) {
            // An unreadable library costs a few unresolved names and not the whole answer.
            val zip = runCatching { ZipFile(jar.toFile()) }.getOrNull() ?: continue
            for (entry in zip.entries()) {
                if (!entry.name.endsWith(".class")) continue
                val name = entry.name.removeSuffix(".class").replace('/', '.')
                if (jarOf.putIfAbsent(name, zip) == null) names.putIfAbsent(name.replace('$', '.'), name)
            }
        }
        appendClassPath(object : ClassPath {
            override fun openClassfile(name: String): InputStream? =
                jarOf[name]?.let { it.getInputStream(it.getEntry(name.replace('.', '/') + ".class")) }

            override fun find(name: String): URL? = jarOf[name]?.let { Path.of(it.name).toUri().toURL() }
        })
    }

    override fun createCtClass(name: String, useCache: Boolean): CtClass? =
        if (name in jarOf) ReadOnlyClass(name, this) else super.createCtClass(name, useCache)
}

private class ReadOnlyClass(name: String, pool: ClassPool) : CtClassType(name, pool) {
    private var known: Int? = null

    override fun getModifiers(): Int = known ?: super.getModifiers().also { known = it }
}
