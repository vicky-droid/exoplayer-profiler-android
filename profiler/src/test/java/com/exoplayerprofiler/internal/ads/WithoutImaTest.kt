package com.exoplayerprofiler.internal.ads

import java.io.File
import java.net.URL
import java.net.URLClassLoader
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Test

/**
 * An app without the IMA SDK must not hit NoClassDefFoundError. The unit test classpath has IMA, so
 * this loads the profiler's classes in a loader that refuses every IMA class, like such an app.
 */
class WithoutImaTest {

    private class NoImaLoader(urls: Array<URL>) : URLClassLoader(urls, null) {
        override fun loadClass(name: String, resolve: Boolean): Class<*> {
            if (name.startsWith("com.google.ads.interactivemedia")) throw ClassNotFoundException(name)
            return super.loadClass(name, resolve)
        }
    }

    private fun loader(): ClassLoader {
        val urls = System.getProperty("java.class.path")!!.split(File.pathSeparator).filter { it.isNotEmpty() }
            .map { File(it).toURI().toURL() }.toTypedArray()
        return NoImaLoader(urls)
    }

    @Test
    fun `ad hooks do nothing and return the original when IMA is absent`() {
        val cl = loader()
        val facade = cl.loadClass("com.exoplayerprofiler.internal.ads.AdObservation")
        val instance = facade.getField("INSTANCE").get(null)
        val listener = Any()
        facade.getMethod("observe", Any::class.java).invoke(instance, Any())
        assertSame(listener, facade.getMethod("wrapEventListener", Any::class.java).invoke(instance, listener))
        assertSame(listener, facade.getMethod("wrapErrorListener", Any::class.java).invoke(instance, listener))
        assertNull(facade.getMethod("wrapEventListener", Any::class.java).invoke(instance, null))
    }

    @Test
    fun `the public facade ad hooks are safe when IMA is absent`() {
        val cl = loader()
        val facade = cl.loadClass("com.exoplayerprofiler.ExoPlayerProfiler")
        val listener = Any()
        facade.getMethod("observeAds", Any::class.java).invoke(null, Any())
        assertSame(listener, facade.getMethod("wrapAdEventListener", Any::class.java).invoke(null, listener))
        assertSame(listener, facade.getMethod("wrapAdErrorListener", Any::class.java).invoke(null, listener))
    }
}
