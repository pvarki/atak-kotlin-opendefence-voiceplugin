package fi.opendefence.atak.voice.probe

import java.net.URL
import java.net.URLClassLoader
import java.util.ServiceLoader

object ContextClassLoaderProbe {
    fun probe(name: String): Any = Thread.currentThread().contextClassLoader.loadClass(name)
}

object ForNameProbe {
    fun probe(name: String): Any = Class.forName(name)
}

// A JDK subtype of ClassLoader: refused only through the JDK's hierarchy.
object UrlClassLoaderProbe {
    fun probe(url: URL): Any = URLClassLoader(arrayOf(url))
}

object ServiceLoaderProbe {
    fun probe(): Any = ServiceLoader.load(Runnable::class.java)
}
