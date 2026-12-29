package com.exoplayerprofiler.internal

import android.content.Context
import android.content.ContextWrapper
import android.content.pm.ApplicationInfo
import androidx.media3.common.Player
import androidx.media3.common.Timeline
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.analytics.AnalyticsListener
import com.exoplayerprofiler.ProfilerConfig
import com.exoplayerprofiler.internal.model.ContentKind
import com.exoplayerprofiler.internal.model.CustomEventV3
import com.exoplayerprofiler.internal.model.PlaybackStateChangedV3
import com.exoplayerprofiler.internal.model.SchemaV3Event
import com.exoplayerprofiler.internal.model.SessionEndedV3
import com.exoplayerprofiler.internal.model.VstTotalV3
import java.lang.reflect.InvocationHandler
import java.lang.reflect.Proxy
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** The engine with a fake clock and player: what is recorded between build, prepare and play. */
class EngineAttachTest {

    private class FakeContext : ContextWrapper(null) {
        override fun getApplicationContext(): Context = this
        override fun getApplicationInfo(): ApplicationInfo = ApplicationInfo()
        override fun getPackageName(): String = "app"
    }

    private class FakePlayer {
        var analytics: AnalyticsListener? = null
        val proxy: ExoPlayer = Proxy.newProxyInstance(
            ExoPlayer::class.java.classLoader, arrayOf(ExoPlayer::class.java),
            InvocationHandler { _, m, args ->
                when (m.name) {
                    "addAnalyticsListener" -> { analytics = args[0] as AnalyticsListener; null }
                    "hashCode" -> System.identityHashCode(this)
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
    }

    private var time = 1_000L
    private val events = ArrayList<SchemaV3Event>()
    private val engine = PlaybackProfilerEngine(clock = { time }).also {
        it.init(FakeContext(), ProfilerConfig(enabled = true))
        it.eventTap = { e -> events += e }
    }

    private fun eventTime() =
        AnalyticsListener.EventTime(time, Timeline.EMPTY, 0, null, 0L, Timeline.EMPTY, 0, null, 0L, 0L)

    private fun kindOfNextEvent(player: FakePlayer): String {
        events.clear()
        player.analytics!!.onIsPlayingChanged(eventTime(), true)
        return events.single().contentKind
    }

    @Test
    fun `switching players during an ad break clears the flag`() {
        val first = FakePlayer()
        val second = FakePlayer()
        engine.attach(first.proxy)
        engine.setAdBreakActive(true)
        assertEquals(ContentKind.AD, kindOfNextEvent(first))
        engine.attach(second.proxy)
        assertEquals(ContentKind.CONTENT, kindOfNextEvent(second))
    }

    @Test
    fun `releasing the player during an ad break clears the flag`() {
        val first = FakePlayer()
        val second = FakePlayer()
        engine.attach(first.proxy)
        engine.setAdBreakActive(true)
        first.analytics!!.onPlayerReleased(eventTime())
        engine.attach(second.proxy)
        assertEquals(ContentKind.CONTENT, kindOfNextEvent(second))
    }

    @Test
    fun `switching off ends the session and switching on records again with the same config`() {
        val player = FakePlayer()
        val selector = PlayerSelector({ engine.currentPlayer() }) { engine.attach(it) }
        selector.onPlayerBuilt(player.proxy)
        engine.setEnabled(false)
        assertTrue(events.any { it is SessionEndedV3 })
        events.clear()
        engine.reportCustomEvent("while_off", null)
        selector.onPlayerBuilt(player.proxy)
        assertTrue(events.isEmpty())
        engine.setEnabled(true)
        selector.onPlayerBuilt(player.proxy)
        engine.reportCustomEvent("after_on", null)
        assertEquals(listOf("after_on"), custom())
    }

    @Test
    fun `switching on does not enable an engine that was never configured`() {
        val bare = PlaybackProfilerEngine(clock = { time })
        bare.setEnabled(true)
        assertFalse(bare.isEnabled())
    }

    private fun custom() = events.filterIsInstance<CustomEventV3>().map { it.name }

    @Test
    fun `events between build and play are recorded in the session`() {
        val player = FakePlayer()
        val selector = PlayerSelector({ engine.currentPlayer() }) { engine.attach(it) }
        engine.reportCustomEvent("before_build", null)
        selector.onPlayerBuilt(player.proxy)
        engine.reportCustomEvent("ad_break_start", null)
        player.analytics!!.onPlaybackStateChanged(eventTime(), Player.STATE_BUFFERING)

        assertEquals(listOf("ad_break_start"), custom())
        assertTrue(events.any { it is PlaybackStateChangedV3 })
    }

    @Test
    fun `without a play click VST starts at prepare, not at build`() {
        val player = FakePlayer()
        engine.attach(player.proxy)
        time += 5_000L
        player.analytics!!.onPlaybackStateChanged(eventTime(), Player.STATE_BUFFERING)
        time += 300L
        player.analytics!!.onRenderedFirstFrame(eventTime(), Any(), 0L)

        assertEquals(300L, events.filterIsInstance<VstTotalV3>().single().vstMs)
    }
}
