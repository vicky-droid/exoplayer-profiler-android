package com.exoplayerprofiler.internal

import android.content.Context
import android.content.ContextWrapper
import android.content.pm.ApplicationInfo
import androidx.media3.common.Player
import androidx.media3.common.Timeline
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.analytics.AnalyticsListener
import androidx.media3.exoplayer.source.MediaSource
import com.exoplayerprofiler.ProfilerConfig
import com.exoplayerprofiler.internal.json.EventJsonWriter
import com.exoplayerprofiler.internal.model.SchemaV3Event
import com.exoplayerprofiler.internal.model.VstTotalV3
import java.lang.reflect.InvocationHandler
import java.lang.reflect.Proxy
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Where VST ends, with a fake clock and player. */
class EngineVstPrerollTest {

    private class FakeContext : ContextWrapper(null) {
        override fun getApplicationContext(): Context = this
        override fun getApplicationInfo(): ApplicationInfo = ApplicationInfo()
        override fun getPackageName(): String = "app"
    }

    private var analytics: AnalyticsListener? = null
    private var playWhenReady = false
    private var isPlaying = false
    private val player = Proxy.newProxyInstance(
        ExoPlayer::class.java.classLoader, arrayOf(ExoPlayer::class.java),
        InvocationHandler { _, m, args ->
            when (m.name) {
                "addAnalyticsListener" -> { analytics = args[0] as AnalyticsListener; null }
                "getPlayWhenReady" -> playWhenReady
                "isPlaying" -> isPlaying
                "hashCode" -> 1
                "equals" -> false
                "toString" -> "FakePlayer"
                else -> when (m.returnType) {
                    java.lang.Boolean.TYPE -> false
                    java.lang.Integer.TYPE -> 0
                    java.lang.Long.TYPE -> 0L
                    else -> null
                }
            }
        }) as ExoPlayer

    private var time = 1_000L
    private val events = ArrayList<SchemaV3Event>()
    private val engine = PlaybackProfilerEngine(clock = { time }).also {
        it.init(FakeContext(), ProfilerConfig(enabled = true))
        it.eventTap = { e -> events += e }
        it.attach(player)
    }

    private fun eventTime(period: MediaSource.MediaPeriodId? = null) =
        AnalyticsListener.EventTime(time, Timeline.EMPTY, 0, period, 0L, Timeline.EMPTY, 0, null, 0L, 0L)

    private fun prepare() = analytics!!.onPlaybackStateChanged(eventTime(), Player.STATE_BUFFERING)
    private fun frame(period: MediaSource.MediaPeriodId? = null) =
        analytics!!.onRenderedFirstFrame(eventTime(period), Any(), 0L)

    private fun play() {
        playWhenReady = true
        isPlaying = true
        analytics!!.onIsPlayingChanged(eventTime(), true)
    }

    private fun vst() = events.filterIsInstance<VstTotalV3>()

    private fun startPreroll(adStartsAfterMs: Long) {
        prepare()
        engine.setAdBreakActive(true)
        time += adStartsAfterMs
        engine.markPreroll(adStarted = true)
    }

    @Test
    fun `a pre-roll frame on the attached player ends VST`() {
        startPreroll(500L)
        playWhenReady = true
        time += 100L
        frame()
        time += 30_000L
        engine.setAdBreakActive(false)
        time += 200L
        frame()

        val v = vst().single()
        assertEquals(VST_SOURCE_PREROLL_FRAME, v.vstFirstFrameSource)
        assertEquals(600L, v.vstMs)
        assertEquals(30_600L, v.prerollDurationMs)
        assertEquals(200L, v.adToContentDelayMs)
    }

    @Test
    fun `an ad period frame is a pre-roll frame`() {
        prepare()
        time += 400L
        frame(MediaSource.MediaPeriodId(Any(), 0, 0, 0L))
        time += 10_000L
        playWhenReady = true
        frame(MediaSource.MediaPeriodId(Any()))

        val v = vst().single()
        assertEquals(VST_SOURCE_PREROLL_FRAME, v.vstFirstFrameSource)
        assertEquals(400L, v.vstMs)
    }

    @Test
    fun `a pre-roll played by another player ends VST at the ad start`() {
        startPreroll(800L)
        time += 30_000L
        engine.setAdBreakActive(false)
        playWhenReady = true
        time += 190L
        frame()

        val v = vst().single()
        assertEquals(VST_SOURCE_PREROLL_AD_STARTED, v.vstFirstFrameSource)
        assertEquals(800L, v.vstMs)
        assertEquals(30_800L, v.prerollDurationMs)
        assertEquals(190L, v.adToContentDelayMs)
    }

    @Test
    fun `a content frame hidden behind the pre-roll is not the start of the content`() {
        startPreroll(800L)
        time += 100L
        frame()
        time += 30_000L
        engine.setAdBreakActive(false)
        time += 150L
        play()

        val v = vst().single()
        assertEquals(VST_SOURCE_PREROLL_AD_STARTED, v.vstFirstFrameSource)
        assertEquals(800L, v.vstMs)
        assertEquals(150L, v.adToContentDelayMs)
    }

    /** The order seen on a phone: a 30 s pre-roll in another player, then an ad period and a second pre-roll. */
    @Test
    fun `an ad period frame after the first pre-roll does not end VST`() {
        startPreroll(400L)
        time += 30_000L
        engine.setAdBreakActive(false)
        time += 30L
        frame(MediaSource.MediaPeriodId(Any(), 0, 0, 0L))
        play()
        engine.setAdBreakActive(true)
        engine.markPreroll(adStarted = true)
        frame(MediaSource.MediaPeriodId(Any(), 0, 0, 0L))
        time += 7_000L
        engine.setAdBreakActive(false)
        time += 2_000L
        frame(MediaSource.MediaPeriodId(Any()))

        val v = vst().single()
        assertEquals(VST_SOURCE_PREROLL_AD_STARTED, v.vstFirstFrameSource)
        assertEquals(400L, v.vstMs)
        assertEquals(37_430L, v.prerollDurationMs)
        assertEquals(2_000L, v.adToContentDelayMs)
    }

    @Test
    fun `without a pre-roll VST ends at the content frame`() {
        prepare()
        playWhenReady = true
        time += 300L
        frame()

        val v = vst().single()
        assertEquals(VST_SOURCE_CONTENT_FRAME, v.vstFirstFrameSource)
        assertEquals(300L, v.vstMs)
        assertEquals(0L, v.prerollDurationMs)
        assertEquals(0L, v.adToContentDelayMs)
    }

    @Test
    fun `a session ended during the pre-roll still reports VST`() {
        startPreroll(800L)
        time += 5_000L
        engine.detach()

        val v = vst().single()
        assertEquals(VST_SOURCE_PREROLL_AD_STARTED, v.vstFirstFrameSource)
        assertEquals(0L, v.prerollDurationMs)
    }

    @Test
    fun `a zero time offset after VST does not add a second VST`() {
        prepare()
        playWhenReady = true
        frame()
        engine.setAdBreakActive(true)
        engine.markPreroll(adStarted = true)
        engine.detach()

        assertTrue(vst().single().vstFirstFrameSource == VST_SOURCE_CONTENT_FRAME)
    }

    @Test
    fun `a second break after content first frame does not change prerollDurationMs`() {
        startPreroll(400L)
        time += 10_000L
        engine.setAdBreakActive(false)
        // Content renders while paused (before play()), then a mid-roll break fires with timeOffset == 0
        time += 200L
        frame(MediaSource.MediaPeriodId(Any()))
        assertFalse(engine.isBeforeContentStart())

        time += 5_000L
        engine.setAdBreakActive(true)
        engine.markPreroll(adStarted = true)
        time += 15_000L
        engine.setAdBreakActive(false)
        play()

        val v = vst().single()
        assertEquals(10_400L, v.prerollDurationMs)
        assertEquals(20_200L, v.adToContentDelayMs)
    }

    @Test
    fun `external preroll with no observed ad loads records adLoadsObserved false and nulls`() {
        startPreroll(500L)
        time += 10_000L
        engine.setAdBreakActive(false)
        time += 100L
        playWhenReady = true
        frame(MediaSource.MediaPeriodId(Any()))

        val v = vst().single()
        assertEquals(VST_SOURCE_PREROLL_AD_STARTED, v.vstFirstFrameSource)
        assertEquals(false, v.adLoadsObserved)
        assertNull(v.manifestMs)
        assertNull(v.firstChunkMs)
        assertNull(v.initChunksMs)
        assertNull(v.chunksDownloadedBeforeFirstFrame)
        assertNull(v.prerollChunks)
        assertEquals(0, v.contentChunks)

        val json = EventJsonWriter.eventToJson(v)
        assertTrue(json.contains("\"adLoadsObserved\":false"))
        assertTrue(json.contains("\"manifestMs\":null"))
        assertTrue(json.contains("\"firstChunkMs\":null"))
        assertTrue(json.contains("\"initChunksMs\":null"))
        assertTrue(json.contains("\"chunksDownloadedBeforeFirstFrame\":null"))
    }

    @Test
    fun `attached preroll and content-only VST preserve numeric load metrics`() {
        startPreroll(500L)
        playWhenReady = true
        time += 100L
        frame()
        engine.detach()

        val v = vst().single()
        assertEquals(VST_SOURCE_PREROLL_FRAME, v.vstFirstFrameSource)
        assertEquals(true, v.adLoadsObserved)
        assertEquals(0L, v.manifestMs)
        assertEquals(0, v.chunksDownloadedBeforeFirstFrame)
        assertTrue(EventJsonWriter.eventToJson(v).contains("\"adLoadsObserved\":true"))
    }
}
