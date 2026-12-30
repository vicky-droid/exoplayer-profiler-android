package com.exoplayerprofiler.internal

/*
 * Where video start time ends: at the pre-roll's first frame when there is a pre-roll, at the content's
 * first frame otherwise. Pure functions, so the rules are testable without a player.
 */

internal const val VST_SOURCE_PREROLL_FRAME = "preroll_first_frame"
internal const val VST_SOURCE_PREROLL_AD_STARTED = "preroll_ad_started"
internal const val VST_SOURCE_CONTENT_FRAME = "content_first_frame"

internal data class VstFirstFrame(val timeMs: Long, val source: String)

/** Times are realtime ms; 0 means "did not happen". Null when there is nothing to end VST at. */
internal fun selectVstFirstFrame(
    prerollFrameMs: Long,
    prerollAdStartedMs: Long,
    contentFrameMs: Long,
): VstFirstFrame? = when {
    prerollFrameMs > 0L -> VstFirstFrame(prerollFrameMs, VST_SOURCE_PREROLL_FRAME)
    // An ads player outside the attached player renders the ad: IMA's STARTED is the closest signal.
    prerollAdStartedMs > 0L -> VstFirstFrame(prerollAdStartedMs, VST_SOURCE_PREROLL_AD_STARTED)
    contentFrameMs > 0L -> VstFirstFrame(contentFrameMs, VST_SOURCE_CONTENT_FRAME)
    else -> null
}

/**
 * Whether a frame or load of the attached player belongs to the pre-roll ad rather than the content.
 *
 * An ad period (Media3 ad insertion) is conclusive, and once one was seen every other period is
 * content. Without ad periods, the media is the ad's only if the player is playing during the pre-roll:
 * a client-side ad plays in another player while the content player is paused and preloads content.
 */
internal fun isPrerollMedia(
    isAdPeriod: Boolean,
    adPeriodsSeen: Boolean,
    prerollActive: Boolean,
    playWhenReady: Boolean,
): Boolean = isAdPeriod || (!adPeriodsSeen && prerollActive && playWhenReady)

/** A completed media or init segment load. [media] is false for an init segment. */
internal data class StartupChunk(val completedMs: Long, val ad: Boolean, val media: Boolean)

internal data class ChunkSplit(
    val beforeFirstFrame: Int,
    val preroll: Int,
    val content: Int,
    val toPlay: Int,
)

/**
 * [beforeFirstFrame][ChunkSplit.beforeFirstFrame] counts every chunk loaded up to the VST end.
 * [preroll][ChunkSplit.preroll] and [content][ChunkSplit.content] split the chunks loaded up to the
 * content's start. [toPlay][ChunkSplit.toPlay] counts content media chunks loaded after the VST end.
 */
internal fun splitStartupChunks(chunks: List<StartupChunk>, vstEndMs: Long, contentStartMs: Long): ChunkSplit =
    ChunkSplit(
        beforeFirstFrame = chunks.count { it.completedMs <= vstEndMs },
        preroll = chunks.count { it.ad && it.completedMs <= contentStartMs },
        content = chunks.count { !it.ad && it.completedMs <= contentStartMs },
        toPlay = chunks.count { !it.ad && it.media && it.completedMs > vstEndMs },
    )
