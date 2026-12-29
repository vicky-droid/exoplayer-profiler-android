package com.exoplayerprofiler.internal.ads

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AdSignalsTest {

    private class FakeSink : AdSink {
        val calls = ArrayList<String>()
        val data = ArrayList<Map<String, Any>?>()
        override fun adBreakStart() { calls += "breakStart" }
        override fun adBreakEnd() { calls += "breakEnd" }
        override fun custom(name: String, data: Map<String, Any>?) { calls += name; this.data += data }
        val prerolls = ArrayList<Boolean>()
        override fun preroll(adStarted: Boolean) { prerolls += adStarted }
    }

    @Test
    fun `pause then break started opens one break`() {
        val sink = FakeSink()
        val s = AdSignals(sink)
        s.onAdEvent(Any(), "CONTENT_PAUSE_REQUESTED")
        s.onAdEvent(Any(), "AD_BREAK_STARTED")
        assertEquals(listOf("breakStart", "ad_break_start", "breakStart"), sink.calls)
    }

    @Test
    fun `break end closes the break once and only after a start`() {
        val sink = FakeSink()
        val s = AdSignals(sink)
        s.onAdEvent(Any(), "AD_BREAK_ENDED")
        assertEquals(listOf("breakEnd"), sink.calls)
        sink.calls.clear()
        s.onAdEvent(Any(), "AD_BREAK_STARTED")
        s.onAdEvent(Any(), "CONTENT_RESUME_REQUESTED")
        s.onAdEvent(Any(), "ALL_ADS_COMPLETED")
        assertEquals(listOf("breakStart", "ad_break_start", "breakEnd", "ad_break_end", "breakEnd"), sink.calls)
    }

    @Test
    fun `a linear ad that starts after another manager closed the break opens a new one`() {
        val sink = FakeSink()
        val s = AdSignals(sink)
        s.onAdEvent(Any(), "CONTENT_PAUSE_REQUESTED") // prefetched pre-roll manager
        s.onAdEvent(Any(), "CONTENT_PAUSE_REQUESTED") // content's own manager, ad then held paused
        s.onAdEvent(Any(), "CONTENT_RESUME_REQUESTED") // pre-roll manager is done
        sink.calls.clear()
        s.onAdEvent(Any(), "STARTED", linear = true)
        s.onAdEvent(Any(), "CONTENT_RESUME_REQUESTED")
        assertEquals(listOf("breakStart", "ad_break_start", "ad_start", "breakEnd", "ad_break_end"), sink.calls)
    }

    @Test
    fun `a non-linear ad does not open a break`() {
        val sink = FakeSink()
        val s = AdSignals(sink)
        s.onAdEvent(Any(), "STARTED", linear = false)
        assertEquals(listOf("ad_start"), sink.calls)
    }

    @Test
    fun `ad lifecycle events carry their names`() {
        val sink = FakeSink()
        val s = AdSignals(sink)
        s.onAdEvent(Any(), "STARTED", podIndex = 1, adPosition = 2)
        s.onAdEvent(Any(), "COMPLETED")
        s.onAdEvent(Any(), "SKIPPED")
        assertEquals(listOf("ad_start", "ad_complete", "ad_skipped"), sink.calls)
        assertEquals(mapOf<String, Any>("podIndex" to 1, "adPosition" to 2), sink.data[0])
        assertEquals(null, sink.data[1])
    }

    @Test
    fun `a pod time offset of zero marks a pre-roll`() {
        val sink = FakeSink()
        val s = AdSignals(sink)
        s.onAdEvent(Any(), "CONTENT_PAUSE_REQUESTED", timeOffset = 0.0)
        s.onAdEvent(Any(), "STARTED", linear = true, timeOffset = 0.0, totalAds = 1)
        assertEquals(listOf(false, true), sink.prerolls)
        assertEquals(mapOf<String, Any>("preroll" to true, "totalAds" to 1), sink.data.last())
    }

    @Test
    fun `a mid-roll, a post-roll, an overlay or no pod info is not a pre-roll`() {
        val sink = FakeSink()
        val s = AdSignals(sink)
        s.onAdEvent(Any(), "STARTED", linear = true, timeOffset = 600.0)
        s.onAdEvent(Any(), "STARTED", linear = true, timeOffset = -1.0)
        assertEquals(mapOf<String, Any>("preroll" to false), sink.data.last())
        s.onAdEvent(Any(), "STARTED", linear = false, timeOffset = 0.0)
        s.onAdEvent(Any(), "STARTED", linear = true)
        assertTrue(sink.prerolls.isEmpty())
    }

    @Test
    fun `podIndex other than zero is not a pre-roll even with zero timeOffset`() {
        val sink = FakeSink()
        val s = AdSignals(sink)
        s.onAdEvent(Any(), "CONTENT_PAUSE_REQUESTED", podIndex = 1, timeOffset = 0.0)
        s.onAdEvent(Any(), "STARTED", podIndex = 1, linear = true, timeOffset = 0.0)
        s.onAdEvent(Any(), "STARTED", podIndex = -1, linear = true, timeOffset = 0.0)
        assertTrue(sink.prerolls.isEmpty())
        assertEquals(mapOf<String, Any>("podIndex" to -1, "preroll" to false), sink.data.last())
    }

    @Test
    fun `a second break after content starts is a mid-roll even with zero timeOffset`() {
        var beforeContent = true
        val sink = FakeSink()
        val s = AdSignals(sink, beforeContentStart = { beforeContent })

        // First break before content starts -> pre-roll
        s.onAdEvent(Any(), "CONTENT_PAUSE_REQUESTED", podIndex = 0, timeOffset = 0.0)
        s.onAdEvent(Any(), "STARTED", podIndex = 0, linear = true, timeOffset = 0.0, totalAds = 1)
        s.onAdEvent(Any(), "AD_BREAK_ENDED")
        assertEquals(listOf(false, true), sink.prerolls)

        // Content begins, then a later break arrives with timeOffset == 0.0
        beforeContent = false
        s.onAdEvent(Any(), "CONTENT_PAUSE_REQUESTED", podIndex = 0, timeOffset = 0.0)
        s.onAdEvent(Any(), "STARTED", podIndex = 0, linear = true, timeOffset = 0.0, totalAds = 1)
        assertEquals(listOf(false, true), sink.prerolls)
        assertEquals(false, sink.data.last()?.get("preroll"))
    }

    @Test
    fun `events that mean nothing to the profiler are ignored`() {
        val sink = FakeSink()
        val s = AdSignals(sink)
        for (t in listOf("LOADED", "AD_PROGRESS", "FIRST_QUARTILE", "CLICKED", "SOMETHING_NEW")) s.onAdEvent(Any(), t)
        assertTrue(sink.calls.isEmpty())
    }

    @Test
    fun `the same event instance delivered twice is handled once`() {
        val sink = FakeSink()
        val s = AdSignals(sink)
        val event = Any()
        s.onAdEvent(event, "STARTED")
        s.onAdEvent(event, "STARTED")
        assertEquals(listOf("ad_start"), sink.calls)
    }

    @Test
    fun `error records code and type only`() {
        val sink = FakeSink()
        val s = AdSignals(sink)
        val e = Any()
        s.onAdError(e, 1009, "LOAD")
        s.onAdError(e, 1009, "LOAD")
        assertEquals(listOf("ad_error"), sink.calls)
        assertEquals(mapOf<String, Any>("code" to 1009, "type" to "LOAD"), sink.data[0])
    }

    @Test
    fun `weak identity set accepts an object once and compares by identity`() {
        val set = WeakIdentitySet()
        val a = String(charArrayOf('x'))
        val b = String(charArrayOf('x'))
        assertTrue(set.add(a))
        assertFalse(set.add(a))
        assertTrue(set.add(b))
        assertEquals(2, set.size())
    }
}
