package com.exoplayerprofiler.internal

import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer
import java.lang.reflect.InvocationHandler
import java.lang.reflect.Proxy
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class PlayerSelectorTest {

    private fun assertIdentical(expected: List<FakePlayer>, actual: List<ExoPlayer>) {
        assertEquals(expected.size, actual.size)
        expected.forEachIndexed { i, p -> assertTrue("player $i", p.proxy === actual[i]) }
    }

    private class FakePlayer {
        val listeners = ArrayList<Player.Listener>()
        var playing = false
        var state = Player.STATE_IDLE
        var playWhenReady = false
        val proxy: ExoPlayer = Proxy.newProxyInstance(
            ExoPlayer::class.java.classLoader, arrayOf(ExoPlayer::class.java),
            InvocationHandler { _, m, args ->
                when (m.name) {
                    "addListener" -> { listeners += args[0] as Player.Listener; null }
                    "removeListener" -> { listeners -= args[0] as Player.Listener; null }
                    "isPlaying" -> playing
                    "getPlaybackState" -> state
                    "getPlayWhenReady" -> playWhenReady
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

        fun prepare() {
            state = Player.STATE_BUFFERING
            listeners.toList().forEach { it.onPlaybackStateChanged(state) }
        }

        fun startPlaying() {
            state = Player.STATE_READY
            playWhenReady = true
            playing = true
            listeners.toList().forEach { it.onIsPlayingChanged(true) }
        }

        fun stopPlaying() { playWhenReady = false; playing = false }
    }

    /** Stands for the engine: it holds the attached player and can lose it. */
    private class Host {
        val attached = ArrayList<ExoPlayer>()
        var current: ExoPlayer? = null
        val selector = PlayerSelector({ current }) { attached += it; current = it }
    }

    @Test
    fun `the first player is attached when it is built, before prepare`() {
        val host = Host()
        val main = FakePlayer()
        host.selector.onPlayerBuilt(main.proxy)
        assertIdentical(listOf(main), host.attached)
        main.prepare()
        main.startPlaying()
        assertIdentical(listOf(main), host.attached)
    }

    @Test
    fun `a player built beside an attached one does not take over while it never plays`() {
        val host = Host()
        val main = FakePlayer()
        val thumb = FakePlayer()
        host.selector.onPlayerBuilt(main.proxy)
        host.selector.onPlayerBuilt(thumb.proxy)
        thumb.prepare()
        assertIdentical(listOf(main), host.attached)
    }

    @Test
    fun `an idle player built first gives way to the one that plays`() {
        val host = Host()
        val thumb = FakePlayer()
        val main = FakePlayer()
        host.selector.onPlayerBuilt(thumb.proxy)
        host.selector.onPlayerBuilt(main.proxy)
        main.startPlaying()
        assertIdentical(listOf(thumb, main), host.attached)
    }

    @Test
    fun `a second player does not steal the session while the first is playing`() {
        val host = Host()
        val main = FakePlayer()
        val prefetch = FakePlayer()
        host.selector.onPlayerBuilt(main.proxy)
        host.selector.onPlayerBuilt(prefetch.proxy)
        main.startPlaying()
        prefetch.startPlaying()
        assertIdentical(listOf(main), host.attached)
    }

    @Test
    fun `a new player replaces the attached one once that stopped playing`() {
        val host = Host()
        val first = FakePlayer()
        val second = FakePlayer()
        host.selector.onPlayerBuilt(first.proxy)
        first.startPlaying()
        first.stopPlaying()
        host.selector.onPlayerBuilt(second.proxy)
        second.startPlaying()
        assertIdentical(listOf(first, second), host.attached)
    }

    @Test
    fun `a player that lost its session is attached again on prepare`() {
        val host = Host()
        val main = FakePlayer()
        host.selector.onPlayerBuilt(main.proxy)
        main.startPlaying()
        host.current = null // detach or release
        main.prepare()
        assertIdentical(listOf(main, main), host.attached)
    }

    @Test
    fun `the next built player is attached after the session was lost`() {
        val host = Host()
        val first = FakePlayer()
        val second = FakePlayer()
        host.selector.onPlayerBuilt(first.proxy)
        host.current = null
        host.selector.onPlayerBuilt(second.proxy)
        assertIdentical(listOf(first, second), host.attached)
    }

    @Test
    fun `an Error from attach or a callback is recorded and does not reach playback`() {
        Health.resetForTest()
        val sel = PlayerSelector({ null }) { throw NoSuchMethodError("drift") }
        val p = FakePlayer()
        sel.onPlayerBuilt(p.proxy)
        p.startPlaying()
        assertEquals(2, Health.snapshot().swallowed)
        assertEquals("selector: NoSuchMethodError", Health.snapshot().firstError)
    }
}
