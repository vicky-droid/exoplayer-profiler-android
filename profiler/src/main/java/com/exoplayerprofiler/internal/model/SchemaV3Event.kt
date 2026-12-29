package com.exoplayerprofiler.internal.model

import androidx.media3.common.Format
import androidx.media3.common.util.UnstableApi
import org.json.JSONObject

/**
 * Typed profiler event for schema v3. Every event carries session time
 * (tMs), wall time (wallMs), thread and contentKind.
 */
internal sealed interface SchemaV3Event {
    val tMs: Long
    val wallMs: Long
    val thread: String
    val category: String
    val event: String
    val contentKind: String
}

/** Session lifecycle. */
internal data class SessionStartedV3(
    override val tMs: Long,
    override val wallMs: Long,
    override val thread: String,
    override val contentKind: String = ContentKind.UNKNOWN,
    val device: String,
    val sessionId: String = "",
) : SchemaV3Event {
    override val category = "SESSION"
    override val event = "SessionStarted"
}

internal data class SessionEndedV3(
    override val tMs: Long,
    override val wallMs: Long,
    override val thread: String,
    override val contentKind: String = ContentKind.UNKNOWN,
    val sessionId: String,
    val eventCount: Int,
) : SchemaV3Event {
    override val category = "SESSION"
    override val event = "SessionEnded"
}

/**
 * The session's attributes and capture settings, written right after SessionStarted. A recovered session
 * (see SessionJournal) takes its attributes and config from this event, because the header of a session that
 * never ended is rebuilt from the journal.
 */
internal data class SessionConfigV3(
    override val tMs: Long,
    override val wallMs: Long,
    override val thread: String,
    override val contentKind: String = ContentKind.UNKNOWN,
    val attributes: Map<String, String>,
    val captureLevel: String,
    val maxEventsPerSession: Int,
) : SchemaV3Event {
    override val category = "SESSION"
    override val event = "SessionConfig"
}

/** Startup markers. */
internal data class PlaybackClickV3(
    override val tMs: Long,
    override val wallMs: Long,
    override val thread: String,
    override val contentKind: String = ContentKind.UNKNOWN,
) : SchemaV3Event {
    override val category = "STARTUP"
    override val event = "play_click"
}

/** Network/load events. */
internal data class LoadStartedV3(
    override val tMs: Long,
    override val wallMs: Long,
    override val thread: String,
    override val contentKind: String = ContentKind.UNKNOWN,
    val uriRedacted: String,
    val uriHash: String,
    val dataType: String,
    val retryCount: Int = 0,
    val httpMethod: String? = null,
    val byteStart: Long = -1L,
    val byteLength: Long = -1L,
    val redirected: Boolean = false,
    val requestedUriRedacted: String? = null,
    val requestedUriHash: String? = null,
    val wasCanceled: Boolean = false,
    val httpStatus: Int = -1,
    val errorClass: String? = null,
    val httpErrorType: String? = null,
) : SchemaV3Event {
    override val category = "NETWORK"
    override val event = "LoadStarted"
}

internal data class LoadCompletedV3(
    override val tMs: Long,
    override val wallMs: Long,
    override val thread: String,
    override val contentKind: String = ContentKind.UNKNOWN,
    val uriRedacted: String,
    val uriHash: String,
    val bytes: String,
    val dataType: String,
    val httpMethod: String? = null,
    val byteStart: Long = -1L,
    val byteLength: Long = -1L,
    val redirected: Boolean = false,
    val requestedUriRedacted: String? = null,
    val requestedUriHash: String? = null,
) : SchemaV3Event {
    override val category = "NETWORK"
    override val event = "LoadCompleted"
}

/** Track list. */
@UnstableApi
internal data class TracksChangedV3(
    override val tMs: Long,
    override val wallMs: Long,
    override val thread: String,
    override val contentKind: String = ContentKind.UNKNOWN,
    val tracks: List<TrackInfoV3>,
    /** Language of the selected text track, or null when no text track is selected. */
    val selectedTextLanguage: String? = null,
) : SchemaV3Event {
    override val category = "TRACKS"
    override val event = "Changed"
}

@UnstableApi
internal data class TrackInfoV3(
    val trackType: Int,
    val trackId: String?,
    val id: Any?,
    val mimeType: Any?,
    val containerMimeType: Any?,
    val codecs: Any?,
    val bitrate: Int,
    val width: Int,
    val height: Int,
    val language: Any?,
    val frameRate: Float,
    val sampleRate: Int,
    val channelCount: Int,
    val pcmEncoding: Int,
    val rotationDegrees: Int,
    val stereoMode: Int,
    val roleFlags: Int,
    val selected: Boolean,
    val supported: Boolean,
    val color: ColorDescription?,
)

/** Format snapshots. */
@UnstableApi
internal data class VideoInputFormatV3(
    override val tMs: Long,
    override val wallMs: Long,
    override val thread: String,
    override val contentKind: String = ContentKind.UNKNOWN,
    val format: FormatInfo?,
) : SchemaV3Event {
    override val category = "VIDEO"
    override val event = "InputFormat"
}

@UnstableApi
internal data class AudioInputFormatV3(
    override val tMs: Long,
    override val wallMs: Long,
    override val thread: String,
    override val contentKind: String = ContentKind.UNKNOWN,
    val format: FormatInfo?,
) : SchemaV3Event {
    override val category = "AUDIO"
    override val event = "InputFormat"
}

/** First frame. */
internal data class RenderedFirstFrameV3(
    override val tMs: Long,
    override val wallMs: Long,
    override val thread: String,
    override val contentKind: String = ContentKind.UNKNOWN,
    val presentationTimeUs: Long,
    /** True only for the first frame of the session; false for frames after a seek. */
    val isFirstOfSession: Boolean = true,
) : SchemaV3Event {
    override val category = "VIDEO"
    override val event = "RenderedFirstFrame"
}

/** DRM events. */
internal data class DrmSessionAcquiredV3(
    override val tMs: Long,
    override val wallMs: Long,
    override val thread: String,
    override val contentKind: String = ContentKind.UNKNOWN,
    val state: Int,
) : SchemaV3Event {
    override val category = "DRM"
    override val event = "SessionAcquired"
}

internal data class DrmKeysLoadedV3(
    override val tMs: Long,
    override val wallMs: Long,
    override val thread: String,
    override val contentKind: String = ContentKind.UNKNOWN,
    val schemeDataCount: Int,
) : SchemaV3Event {
    override val category = "DRM"
    override val event = "KeysLoaded"
}

/**
 * VST summary.
 *
 * When a pre-roll plays on an external ad player outside the attached ExoPlayer
 * (`vstFirstFrameSource == "preroll_ad_started"`), ad manifest/init/chunk loads are not observed on
 * the attached player; [adLoadsObserved] is `false` and the unmeasured breakdown values are `null`
 * rather than misleading `0`s.
 */
internal data class VstTotalV3(
    override val tMs: Long,
    override val wallMs: Long,
    override val thread: String,
    override val contentKind: String = ContentKind.UNKNOWN,
    val vstMs: Long,
    val authMs: Long,
    val manifestMs: Long?,
    val drmMs: Long,
    val firstChunkMs: Long?,
    val initChunksMs: Long?,
    val chunksDownloadedBeforeFirstFrame: Int?,
    /** Content media chunks loaded after the VST end, up to when the event was written. */
    val chunksToPlay: Int,
    val vstFirstFrameSource: String = "content_first_frame",
    val prerollDurationMs: Long = 0L,
    val adToContentDelayMs: Long = 0L,
    val prerollChunks: Int? = 0,
    val contentChunks: Int? = 0,
    val adLoadsObserved: Boolean? = null,
) : SchemaV3Event {
    override val category = "VST"
    override val event = "total"
}

/** Custom / startup observation. */
internal data class CustomEventV3(
    override val tMs: Long,
    override val wallMs: Long,
    override val thread: String,
    override val contentKind: String = ContentKind.UNKNOWN,
    val name: String,
    val details: JSONObject?,
) : SchemaV3Event {
    override val category = "CUSTOM"
    override val event = name
}

internal data class StartupObservationV3(
    override val tMs: Long,
    override val wallMs: Long,
    override val thread: String,
    override val contentKind: String = ContentKind.UNKNOWN,
    val observation: String,
) : SchemaV3Event {
    override val category = "STARTUP"
    override val event = "observation"
}

/** Content kind values. */
internal object ContentKind {
    const val CONTENT = "CONTENT"
    const val AD = "AD"
    const val UNKNOWN = "UNKNOWN"
}

/** Session attached marker. */
internal data class SessionAttachedV3(
    override val tMs: Long,
    override val wallMs: Long,
    override val thread: String,
    override val contentKind: String = ContentKind.UNKNOWN,
    val url: String,
) : SchemaV3Event {
    override val category = "SESSION"
    override val event = "PlayerAttached"
}

/** Playback state changes. */
internal data class PlaybackStateChangedV3(
    override val tMs: Long,
    override val wallMs: Long,
    override val thread: String,
    override val contentKind: String = ContentKind.UNKNOWN,
    val state: Int,
) : SchemaV3Event {
    override val category = "PLAYBACK"
    override val event = "StateChanged"
}

/** Is playing changes. */
internal data class IsPlayingChangedV3(
    override val tMs: Long,
    override val wallMs: Long,
    override val thread: String,
    override val contentKind: String = ContentKind.UNKNOWN,
    val isPlaying: Boolean,
) : SchemaV3Event {
    override val category = "PLAYBACK"
    override val event = "IsPlayingChanged"
}

/** Play when ready changes. */
internal data class PlayWhenReadyChangedV3(
    override val tMs: Long,
    override val wallMs: Long,
    override val thread: String,
    override val contentKind: String = ContentKind.UNKNOWN,
    val playWhenReady: Boolean,
) : SchemaV3Event {
    override val category = "PLAYBACK"
    override val event = "PlayWhenReadyChanged"
}

/** Loading / buffering state changes. */
internal data class LoadingChangedV3(
    override val tMs: Long,
    override val wallMs: Long,
    override val thread: String,
    override val contentKind: String = ContentKind.UNKNOWN,
    val isLoading: Boolean,
) : SchemaV3Event {
    override val category = "BUFFER"
    override val event = "LoadingChanged"
}

/** Track switch events. */
internal data class TrackSwitchV3(
    override val tMs: Long,
    override val wallMs: Long,
    override val thread: String,
    override val contentKind: String = ContentKind.UNKNOWN,
    val trackType: Int,
    val fromFormatId: String?,
    val toFormatId: String?,
    val reason: Int,
    val bufferMs: Long,
    val selectionReasonName: String? = null,
) : SchemaV3Event {
    override val category = "TRACKS"
    override val event = "Switch"
}

/** Player errors. */
internal data class PlayerErrorV3(
    override val tMs: Long,
    override val wallMs: Long,
    override val thread: String,
    override val contentKind: String = ContentKind.UNKNOWN,
    val errorCode: Int,
    val errorCodeName: String?,
    val errorMessage: String?,
) : SchemaV3Event {
    override val category = "ERROR"
    override val event = "PlayerError"
}

/** Seek started. */
internal data class SeekStartedV3(
    override val tMs: Long,
    override val wallMs: Long,
    override val thread: String,
    override val contentKind: String = ContentKind.UNKNOWN,
    val positionMs: Long,
) : SchemaV3Event {
    override val category = "SEEK"
    override val event = "SeekStarted"
}

/** Position discontinuity. */
internal data class PositionDiscontinuityV3(
    override val tMs: Long,
    override val wallMs: Long,
    override val thread: String,
    override val contentKind: String = ContentKind.UNKNOWN,
    val reason: Int,
) : SchemaV3Event {
    override val category = "SEEK"
    override val event = "PositionDiscontinuity"
}

/** Video decoder initialized. */
internal data class VideoDecoderInitializedV3(
    override val tMs: Long,
    override val wallMs: Long,
    override val thread: String,
    override val contentKind: String = ContentKind.UNKNOWN,
    val decoderName: String?,
    val initMs: Long,
    val hardware: Boolean,
    val secure: Boolean,
) : SchemaV3Event {
    override val category = "DECODER"
    override val event = "Initialized"
}

/** Audio decoder initialized. */
internal data class AudioDecoderInitializedV3(
    override val tMs: Long,
    override val wallMs: Long,
    override val thread: String,
    override val contentKind: String = ContentKind.UNKNOWN,
    val decoderName: String?,
    val initMs: Long,
    val hardware: Boolean,
    val secure: Boolean,
) : SchemaV3Event {
    override val category = "DECODER"
    override val event = "Initialized"
}

/** Dropped video frames. */
internal data class DroppedFramesV3(
    override val tMs: Long,
    override val wallMs: Long,
    override val thread: String,
    override val contentKind: String = ContentKind.UNKNOWN,
    val droppedFrames: Int,
    val elapsedMs: Long,
) : SchemaV3Event {
    override val category = "VIDEO"
    override val event = "DroppedFrames"
}

/** Audio underrun. */
internal data class AudioUnderrunV3(
    override val tMs: Long,
    override val wallMs: Long,
    override val thread: String,
    override val contentKind: String = ContentKind.UNKNOWN,
    val bufferSizeMs: Long,
) : SchemaV3Event {
    override val category = "AUDIO"
    override val event = "Underrun"
}

/** Bandwidth estimate. */
internal data class BandwidthEstimateV3(
    override val tMs: Long,
    override val wallMs: Long,
    override val thread: String,
    override val contentKind: String = ContentKind.UNKNOWN,
    val bitrateBps: Long,
) : SchemaV3Event {
    override val category = "BANDWIDTH"
    override val event = "Estimate"
}

/** Device capabilities, captured once per session. */
internal data class DeviceCapabilitiesV3(
    override val tMs: Long,
    override val wallMs: Long,
    override val thread: String,
    override val contentKind: String = ContentKind.UNKNOWN,
    val deviceCapabilities: Map<String, Any>,
) : SchemaV3Event {
    override val category = "DEVICE"
    override val event = "Capabilities"
}

/** Ad snapshot captured from Timeline.Period.adPlaybackState. */
internal data class AdSnapshotV3(
    override val tMs: Long,
    override val wallMs: Long,
    override val thread: String,
    override val contentKind: String = ContentKind.UNKNOWN,
    val adGroupCount: Int,
    val adCount: Int,
    val adPositions: List<Int>,
    val adStates: List<String>,
) : SchemaV3Event {
    override val category = "ADS"
    override val event = "Snapshot"
}

/** Ad tag URL requested event (T3, frozen section 16 contract). */
internal data class AdTagRequestedV3(
    override val tMs: Long,
    override val wallMs: Long,
    override val thread: String,
    override val contentKind: String = ContentKind.UNKNOWN,
    val tagKind: String,
    val source: String,
    val uriRedacted: String,
    val uriHash: String,
    /** Full URI (for ssai://, allow-listed query keys only). Written only when raw capture is enabled. */
    val uriRaw: String? = null,
    val adsId: String? = null,
) : SchemaV3Event {
    override val category = "ADS"
    override val event = "TagRequested"

    companion object {
        const val KIND_VAST_OR_VMAP = "vast_or_vmap"
        const val KIND_DAI_SSAI = "dai_ssai"
        const val KIND_UNKNOWN = "unknown"

        const val SOURCE_MEDIA_ITEM = "media_item"
        const val SOURCE_AD_LOAD_ERROR = "ad_load_error"
        /** The tag came from the ad playback state (AdsMediaSource adsId), not from the media item. */
        const val SOURCE_AD_PERIOD = "ad_period"
    }
}

/** Manifest refresh event for live/dynamic streams (plan L1). */
internal data class ManifestRefreshV3(
    override val tMs: Long,
    override val wallMs: Long,
    override val thread: String,
    override val contentKind: String = ContentKind.UNKNOWN,
    val periodCount: Int,
    val liveWindowStartMs: Long?,
    val liveWindowEndMs: Long?,
    val minimumUpdatePeriodMs: Long?,
    val timeShiftBufferDepthMs: Long?,
    val isLive: Boolean,
    val manifestType: String? = null,
) : SchemaV3Event {
    override val category = "MANIFEST"
    override val event = "Refresh"
}

/** Period transition event (plan L2). */
internal data class PeriodTransitionV3(
    override val tMs: Long,
    override val wallMs: Long,
    override val thread: String,
    override val contentKind: String = ContentKind.UNKNOWN,
    val periodId: String?,
    val periodIndex: Int,
    val periodStartMs: Long,
    val previousPeriodEndMs: Long?,
    val discontinuityReason: Int,
) : SchemaV3Event {
    override val category = "TIMELINE"
    override val event = "PeriodTransition"
}

/** Manifest parse and refresh failure error event (plan L3). */
internal data class ManifestErrorV3(
    override val tMs: Long,
    override val wallMs: Long,
    override val thread: String,
    override val contentKind: String = ContentKind.UNKNOWN,
    val dataType: String,
    val uriRedacted: String,
    val uriHash: String,
    val httpStatus: Int,
    val errorClass: String,
    val errorMessage: String?,
    val httpErrorType: String? = null,
    val wasCanceled: Boolean = false,
    val redirected: Boolean = false,
    val requestedUriRedacted: String? = null,
    val requestedUriHash: String? = null,
) : SchemaV3Event {
    override val category = "ERROR"
    override val event = "ManifestError"
}

/** Chunk load record, emitted when a chunk load completes. */
internal data class ChunkLoadedV3(
    override val tMs: Long,
    override val wallMs: Long,
    override val thread: String,
    override val contentKind: String = ContentKind.UNKNOWN,
    val chunkId: Int,
    val dataType: String,
    val trackType: String,
    val trackFormatId: String?,
    val uriRedacted: String,
    val uriHash: String,
    val byteStart: Long,
    val byteLength: Long,
    val mediaStartMs: Long,
    val mediaEndMs: Long,
    val durationMs: Long,
    val requestStartMs: Long,
    val loadDurationMs: Long,
    val bytesLoaded: Long,
    val throughputKbps: Long,
    val httpStatus: Int,
    val cacheHint: String?,
    val outcome: String,
    val errorMessage: String?,
    val gapBeforeMs: Long?,
    /** Full URI. Set only when raw capture is allowed (debuggable build); never written to redacted sinks. */
    val uriRaw: String? = null,
    val httpMethod: String? = null,
    val retryCount: Int = 0,
    val redirected: Boolean = false,
    val finalUriRedacted: String? = null,
    val finalUriHash: String? = null,
    val errorClass: String? = null,
    val httpErrorType: String? = null,
    val wasCanceled: Boolean = false,
    val codec: String? = null,
    val width: Int? = null,
    val height: Int? = null,
    val frameRate: Float? = null,
    val bitrate: Long? = null,
) : SchemaV3Event {
    override val category = "CHUNK"
    override val event = "Loaded"
}
