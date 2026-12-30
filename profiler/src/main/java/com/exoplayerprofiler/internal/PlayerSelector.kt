package com.exoplayerprofiler.internal

import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer
import java.lang.ref.WeakReference

/**
 * Picks the player to profile when players are created by code the app does not own (build-time
 * instrumentation). A player is attached as soon as it is built when no player is attached, so the
 * session exists before `prepare` and startup, the manifest load and pre-roll ad events are recorded.
 * Another player takes over only when it wants to play (playing, or prepared with playWhenReady) and
 * the attached one does not, so a thumbnail or prefetch player beside the main player does not steal
 * the session.
 *
 * Which player is attached is asked from [current] each time, so a player that lost its session
 * (detach, release) is attached again on the next build or prepare.
 */
internal class PlayerSelector(
    private val current: () -> ExoPlayer?,
    private val attach: (ExoPlayer) -> Unit,
) {

    /** Watches [player], and attaches it at once when nothing is attached. */
    fun onPlayerBuilt(player: ExoPlayer) {
        player.addListener(Candidate(player))
        guarded { if (current() == null) attach(player) }
    }

    private inner class Candidate(player: ExoPlayer) : Player.Listener {
        private val ref = WeakReference(player)

        override fun onPlaybackStateChanged(playbackState: Int) = consider()

        override fun onPlayWhenReadyChanged(playWhenReady: Boolean, reason: Int) = consider()

        override fun onIsPlayingChanged(isPlaying: Boolean) = consider()

        private fun consider() = guarded {
            val player = ref.get() ?: return@guarded
            val attached = current()
            if (attached === player) return@guarded
            val take = if (attached == null) {
                // Prepared (buffering or ready) is enough when nothing else is being profiled.
                isPrepared(player) || player.isPlaying
            } else {
                wantsToPlay(player) && !isStillPlaying(attached)
            }
            if (take) attach(player)
        }
    }

    private fun isPrepared(player: ExoPlayer): Boolean =
        player.playbackState == Player.STATE_BUFFERING || player.playbackState == Player.STATE_READY

    private fun wantsToPlay(player: ExoPlayer): Boolean =
        player.isPlaying || (player.playWhenReady && isPrepared(player))

    private fun isStillPlaying(player: ExoPlayer): Boolean = try {
        wantsToPlay(player)
    } catch (t: Throwable) {
        // The attached player was released or is on another thread: it is not a reason to refuse.
        false
    }

    /** Nothing may reach playback, including an [Error] from a Media3 version the profiler was not built for. */
    private inline fun guarded(block: () -> Unit) {
        try {
            block()
        } catch (t: Throwable) {
            Health.record("selector", t)
        }
    }
}
