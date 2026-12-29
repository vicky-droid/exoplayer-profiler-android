package com.exoplayerprofiler.internal.ads

import com.google.ads.interactivemedia.v3.api.Ad
import com.google.ads.interactivemedia.v3.api.AdErrorEvent
import com.google.ads.interactivemedia.v3.api.AdEvent
import com.google.ads.interactivemedia.v3.api.AdPodInfo
import com.google.ads.interactivemedia.v3.api.AdsLoader
import com.google.ads.interactivemedia.v3.api.AdsManager
import com.google.ads.interactivemedia.v3.api.StreamManager
import java.lang.ref.WeakReference
import java.lang.reflect.InvocationHandler
import java.lang.reflect.Proxy
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/** Fakes for IMA interfaces built with java.lang.reflect.Proxy: no IMA runtime is needed. */
class ImaAdObserverTest {

    private class RecordingSink : AdSink {
        val calls = ArrayList<String>()
        override fun adBreakStart() { calls += "breakStart" }
        override fun adBreakEnd() { calls += "breakEnd" }
        override fun custom(name: String, data: Map<String, Any>?) { calls += name }
    }

    private fun zero(type: Class<*>): Any? = when (type) {
        java.lang.Boolean.TYPE -> false
        java.lang.Integer.TYPE -> 0
        java.lang.Long.TYPE -> 0L
        java.lang.Float.TYPE -> 0f
        java.lang.Double.TYPE -> 0.0
        else -> null
    }

    private inline fun <reified T : Any> fake(added: MutableList<Pair<String, Any?>>): T =
        Proxy.newProxyInstance(T::class.java.classLoader, arrayOf(T::class.java), InvocationHandler { _, m, args ->
            if (m.name.startsWith("add")) added += m.name to args?.get(0)
            zero(m.returnType)
        }) as T

    private fun adEvent(type: AdEvent.AdEventType): AdEvent =
        Proxy.newProxyInstance(AdEvent::class.java.classLoader, arrayOf(AdEvent::class.java), InvocationHandler { _, m, _ ->
            if (m.name == "getType") type else zero(m.returnType)
        }) as AdEvent

    @Test
    fun `an ads manager gets an event and an error listener`() {
        val added = ArrayList<Pair<String, Any?>>()
        ImaAdObserver.observe(fake<AdsManager>(added), AdSignals(RecordingSink()))
        assertEquals(listOf("addAdEventListener", "addAdErrorListener"), added.map { it.first })
    }

    @Test
    fun `a stream manager gets an event and an error listener`() {
        val added = ArrayList<Pair<String, Any?>>()
        ImaAdObserver.observe(fake<StreamManager>(added), AdSignals(RecordingSink()))
        assertEquals(listOf("addAdEventListener", "addAdErrorListener"), added.map { it.first })
    }

    @Test
    fun `an ads loader gets only an error listener`() {
        val added = ArrayList<Pair<String, Any?>>()
        ImaAdObserver.observe(fake<AdsLoader>(added), AdSignals(RecordingSink()))
        assertEquals(listOf("addAdErrorListener"), added.map { it.first })
    }

    @Test
    fun `an unrelated object is ignored`() {
        ImaAdObserver.observe(Any(), AdSignals(RecordingSink()))
    }

    @Test
    fun `the registered profiler listener reports ad events`() {
        val added = ArrayList<Pair<String, Any?>>()
        val sink = RecordingSink()
        ImaAdObserver.observe(fake<AdsManager>(added), AdSignals(sink))
        val listener = added.first { it.first == "addAdEventListener" }.second as AdEvent.AdEventListener
        listener.onAdEvent(adEvent(AdEvent.AdEventType.STARTED))
        assertEquals(listOf("ad_start"), sink.calls)
    }

    private inline fun <reified T : Any> stub(crossinline value: (String) -> Any?): T =
        Proxy.newProxyInstance(T::class.java.classLoader, arrayOf(T::class.java), InvocationHandler { _, m, _ ->
            value(m.name) ?: zero(m.returnType)
        }) as T

    @Test
    fun `the pod info of an event marks a pre-roll`() {
        val pod = stub<AdPodInfo> { if (it == "getTimeOffset") 0.0 else null }
        val ad = stub<Ad> { if (it == "getAdPodInfo") pod else if (it == "isLinear") true else null }
        val event = stub<AdEvent> {
            if (it == "getType") AdEvent.AdEventType.STARTED else if (it == "getAd") ad else null
        }
        val prerolls = ArrayList<Boolean>()
        val sink = object : AdSink {
            override fun adBreakStart() {}
            override fun adBreakEnd() {}
            override fun custom(name: String, data: Map<String, Any>?) {}
            override fun preroll(adStarted: Boolean) { prerolls += adStarted }
        }
        ImaAdObserver.report(event, AdSignals(sink))
        assertEquals(listOf(true), prerolls)
    }

    @Test
    fun `a wrapped listener calls the original first and then the profiler`() {
        val order = ArrayList<String>()
        val sink = object : AdSink {
            override fun adBreakStart() {}
            override fun adBreakEnd() {}
            override fun custom(name: String, data: Map<String, Any>?) { order += "profiler:$name" }
        }
        val original = AdEvent.AdEventListener { order += "app" }
        val wrapped = ImaAdObserver.wrapEventListener(original, AdSignals(sink)) as AdEvent.AdEventListener
        wrapped.onAdEvent(adEvent(AdEvent.AdEventType.STARTED))
        assertEquals(listOf("app", "profiler:ad_start"), order)
    }

    @Test
    fun `an exception from the app listener still reaches the profiler and is not swallowed`() {
        val sink = RecordingSink()
        val original = AdEvent.AdEventListener { throw IllegalStateException("app bug") }
        val wrapped = ImaAdObserver.wrapEventListener(original, AdSignals(sink)) as AdEvent.AdEventListener
        try {
            wrapped.onAdEvent(adEvent(AdEvent.AdEventType.STARTED))
            fail("the app listener's exception must propagate")
        } catch (e: IllegalStateException) {
            assertEquals("app bug", e.message)
        }
        assertEquals(listOf("ad_start"), sink.calls)
    }

    @Test
    fun `wrapping twice returns the first wrapper and a foreign object is returned unchanged`() {
        val signals = AdSignals(RecordingSink())
        val wrapped = ImaAdObserver.wrapEventListener(AdEvent.AdEventListener { }, signals)
        assertSame(wrapped, ImaAdObserver.wrapEventListener(wrapped, signals))
        val foreign = Any()
        assertSame(foreign, ImaAdObserver.wrapEventListener(foreign, signals))
        assertSame(foreign, ImaAdObserver.wrapErrorListener(foreign, signals))
    }

    @Test
    fun `the same original always gets the same wrapper instance`() {
        // Woven add and remove calls must agree on the instance: IMA removes by identity for a
        // plain list entry, so a second wrapper would never be removed.
        val signals = AdSignals(RecordingSink())
        val eventOriginal = AdEvent.AdEventListener { }
        assertSame(
            ImaAdObserver.wrapEventListener(eventOriginal, signals),
            ImaAdObserver.wrapEventListener(eventOriginal, signals),
        )
        val errorOriginal = AdErrorEvent.AdErrorListener { }
        assertSame(
            ImaAdObserver.wrapErrorListener(errorOriginal, signals),
            ImaAdObserver.wrapErrorListener(errorOriginal, signals),
        )
        // Different originals stay different registrations.
        assertTrue(
            ImaAdObserver.wrapEventListener(eventOriginal, signals) !==
                ImaAdObserver.wrapEventListener(AdEvent.AdEventListener { }, signals),
        )
    }

    /** Wraps an original, drops the wrapper, and returns only a weak reference to the original. */
    private fun weakOriginalAfterWrap(signals: AdSignals): WeakReference<Any> {
        // An object expression, not a lambda: a non-capturing lambda is one cached JVM instance and never collected.
        val original = object : AdEvent.AdEventListener { override fun onAdEvent(event: AdEvent) {} }
        ImaAdObserver.wrapEventListener(original, signals)
        return WeakReference(original)
    }

    @Test
    fun `the original listener is released once its wrapper is no longer registered`() {
        // The wrapper is not kept by anyone here, so a strong map value would keep the original alive.
        val ref = weakOriginalAfterWrap(AdSignals(RecordingSink()))
        repeat(20) {
            if (ref.get() == null) return
            System.gc()
            Thread.sleep(10)
        }
        assertNull("original listener leaked in the wrapper map", ref.get())
    }

    @Test
    fun `a wrapped error listener calls the original first`() {
        val order = ArrayList<String>()
        val sink = object : AdSink {
            override fun adBreakStart() {}
            override fun adBreakEnd() {}
            override fun custom(name: String, data: Map<String, Any>?) { order += name }
        }
        val original = AdErrorEvent.AdErrorListener { order += "app" }
        val wrapped = ImaAdObserver.wrapErrorListener(original, AdSignals(sink)) as AdErrorEvent.AdErrorListener
        val event = Proxy.newProxyInstance(AdErrorEvent::class.java.classLoader, arrayOf(AdErrorEvent::class.java),
            InvocationHandler { _, m, _ -> zero(m.returnType) }) as AdErrorEvent
        wrapped.onAdError(event)
        assertEquals(listOf("app", "ad_error"), order)
    }

    @Test
    fun `the same event seen through a direct and a wrapped listener is reported once`() {
        val added = ArrayList<Pair<String, Any?>>()
        val sink = RecordingSink()
        val signals = AdSignals(sink)
        ImaAdObserver.observe(fake<AdsManager>(added), signals)
        val direct = added.first { it.first == "addAdEventListener" }.second as AdEvent.AdEventListener
        val wrapped = ImaAdObserver.wrapEventListener(AdEvent.AdEventListener { }, signals) as AdEvent.AdEventListener
        val event = adEvent(AdEvent.AdEventType.STARTED)
        direct.onAdEvent(event)
        wrapped.onAdEvent(event)
        assertTrue(sink.calls == listOf("ad_start"))
    }
}
