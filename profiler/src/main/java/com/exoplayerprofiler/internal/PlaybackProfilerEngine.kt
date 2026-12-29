package com.exoplayerprofiler.internal

import android.content.Context
import android.os.Build
import android.os.SystemClock
import android.util.Log
import androidx.annotation.OptIn
import androidx.media3.common.ColorInfo
import androidx.media3.common.Format
import androidx.media3.common.Timeline
import androidx.media3.common.Tracks
import androidx.media3.common.util.UnstableApi
import androidx.media3.common.PlaybackException
import androidx.media3.common.TrackSelectionParameters
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.analytics.AnalyticsListener
import androidx.media3.exoplayer.analytics.AnalyticsListener.EventTime
import androidx.media3.exoplayer.source.LoadEventInfo
import androidx.media3.exoplayer.source.MediaLoadData
import com.exoplayerprofiler.CaptureLevel
import com.exoplayerprofiler.ProfilerConfig
import com.exoplayerprofiler.internal.collect.CapabilityProbe
import com.exoplayerprofiler.internal.json.EventJsonWriter
import com.exoplayerprofiler.internal.model.*
import com.exoplayerprofiler.internal.redact.Redactor
import com.exoplayerprofiler.internal.sink.EventSink
import com.exoplayerprofiler.internal.sink.FileSink
import com.exoplayerprofiler.internal.sink.LogcatSink
import com.exoplayerprofiler.internal.sink.HeaderTemplate
import com.exoplayerprofiler.internal.sink.RetentionManager
import com.exoplayerprofiler.internal.sink.SessionJournal
import com.exoplayerprofiler.internal.writer.WriterThread
import com.exoplayerprofiler.ProfilerSink
import com.exoplayerprofiler.internal.sink.ProfilerSinkAdapter
import java.io.File
import java.io.IOException
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList

@UnstableApi
@Suppress("unused", "Deprecation", "UnnecessaryParentheses")
internal class PlaybackProfilerEngine(
    /** Monotonic clock. Replaced only by unit tests, where SystemClock is a stub. */
    private val clock: () -> Long = { SystemClock.elapsedRealtime() },
    /** Lets the ads layer forget a running break when the engine drops it. Must not block. */
    private val onAdStateReset: () -> Unit = {},
) {

  /** Sees every event that is about to be written. For tests only. */
  @Volatile internal var eventTap: ((SchemaV3Event) -> Unit)? = null

  private var config: ProfilerConfig? = null
  private var context: Context? = null

  /** Writer thread + logcat sink; only created when the profiler is enabled. */
  private var writerThread: WriterThread? = null
  private var logcatSink: LogcatSink? = null
  private var fileSink: FileSink? = null

  /** Public sinks; the adapter outlives the writer thread so sinks can be added at any time. */
  private val sinkAdapter = ProfilerSinkAdapter()
  private val attributes = java.util.Collections.synchronizedMap(LinkedHashMap<String, String>())
  private var sessionAttributes: Map<String, String> = emptyMap()
  @Volatile private var pendingPlayClickMs = 0L
  @Volatile private var pendingAuthStartMs = 0L
  @Volatile private var pendingAuthEndMs = 0L

  @Synchronized
  fun addSink(sink: ProfilerSink) = sinkAdapter.add(sink)
  @Synchronized
  fun removeSink(sink: ProfilerSink) = sinkAdapter.remove(sink)

  @Synchronized
  fun setSessionAttribute(key: String, value: String?) {
    if (value == null) attributes.remove(key) else attributes[key] = value
  }
  private var retentionManager: RetentionManager? = null
  private var capabilityProbe: CapabilityProbe? = null

  /** Session state – only touched on the writer thread. */
  private var sessionId = ""
  private var sessionStartRealtimeMs = 0L
  /** Writer queue drop count when the current session began. */
  private var queueDropBaseline = 0L
  /** Writer queue drops per category when the current session began. */
  private var queueDropCategoryBaseline: Map<String, Int> = emptyMap()
  private var sessionStartEpochMs = 0L
  private var playClickTimeMs = 0L
  private var authStartMs = 0L
  private var authEndMs = 0L
  /** First time the player of this session started buffering (prepare); 0 until then. */
  private var prepareTimeMs = 0L
  private var firstFrameTimeMs = 0L
  /** First manifest, init segment and media segment load of the content and of the pre-roll ad. */
  private class LoadTimings {
    var manifestStartMs = 0L
    var manifestEndMs = 0L
    var initStartMs = 0L
    var initEndMs = 0L
    var segmentStartMs = 0L
    var segmentEndMs = 0L
  }

  private var contentTimings = LoadTimings()
  private var adTimings = LoadTimings()

  /** Startup (VST) state, separate from [firstFrameTimeMs]. Times are realtime ms; 0 means "not yet". */
  private var vstEmitted = false
  private var adsSeen = false
  private var adPeriodsSeen = false
  private var adBreakStartMs = 0L
  private var prerollSeen = false
  private var prerollStartMs = 0L
  private var prerollAdStartedMs = 0L
  private var prerollEndMs = 0L
  private var prerollFrameMs = 0L
  /** A pre-roll ad started and its break ended: a later ad frame is not the first thing the viewer saw. */
  private var firstPrerollOver = false
  private var contentFrameMs = 0L
  private val startupChunks = ArrayList<StartupChunk>()
  private val adLoadTasks = HashSet<Long>()
  private var drmLicenseStartMs = 0L
  private var drmLicenseEndMs = 0L
  private var eventCounter = 0

  /** Track switch tracking: last format id per track type (2=video, 1=audio, 3=text). */
  private var lastFormatIdByTrackType = mutableMapOf<Int, String?>()
  private var lastDroppedFramesEventTimeMs = 0L

  /** Chunk tracking: keyed by loadTaskId. */
  private val chunkRecords = mutableMapOf<Long, ChunkRecordBuilder>()
  private var chunkCounter = 0
  private var lastMediaEndMsByTrackType = mutableMapOf<Int, Long>()

  /**
   * The format in use for each track type, and the per-chunk media facts resolved from it.
   *
   * Media3 does not put a [Format] in [MediaLoadData] for every source: progressive media,
   * HLS segments and ad media all report a null `trackFormat`, so a chunk cannot be
   * described from the load event alone. The format that is actually selected (or handed to
   * the decoder) at the time the chunk is loaded is kept here instead.
   */
  private val chunkFormats = ChunkFormatResolver()

  private data class ChunkRecordBuilder(
      val dataType: String,
      val trackType: String,
      val intTrackType: Int,
      val trackFormatId: String?,
      val uriRedacted: String,
      val uriHash: String,
      val byteStart: Long,
      val byteLength: Long,
      val mediaStartMs: Long,
      val mediaEndMs: Long,
      val durationMs: Long,
      val requestStartMs: Long,
      var loadDurationMs: Long = 0L,
      var bytesLoaded: Long = 0L,
      var httpStatus: Int = -1,
      var cacheHint: String? = null,
      var outcome: String = ChunkRecord.OUTCOME_COMPLETED,
      var errorMessage: String? = null,
      var gapBeforeMs: Long? = null,
      val uriRaw: String? = null,
      val httpMethod: String? = null,
      val retryCount: Int = 0,
      val codec: String? = null,
      val width: Int? = null,
      val height: Int? = null,
      val frameRate: Float? = null,
      val bitrate: Long? = null,
  )

  private var attachedPlayer: ExoPlayer? = null

  /**
   * Set by the ads layer between an ad break (or ad) start and the break end. IMA CSAI plays
   * ads outside the ExoPlayer, so ExoPlayer.isPlayingAd stays false during them; the flag covers that.
   */
  @Volatile private var adBreakActive = false

  @Synchronized
  fun setAdBreakActive(active: Boolean) {
    val wasActive = adBreakActive
    adBreakActive = active
    if (active && !wasActive) {
      adBreakStartMs = clock()
      adsSeen = true
    }
    if (!active && wasActive) {
      if (prerollSeen && prerollEndMs == 0L) prerollEndMs = clock()
      if (prerollAdStartedMs > 0L) firstPrerollOver = true
      // Content that rendered during the break and is already playing gets no further callback.
      if (attachedPlayer?.isPlaying == true) releaseHeldContent(clock())
    }
  }

  /**
   * The running ad break is a pre-roll. [adStarted] is true for IMA's STARTED event. Ignored once VST
   * was reported: IMA also gives a time offset of 0 to a single ad that belongs to no pod.
   */
  @Synchronized
  fun markPreroll(adStarted: Boolean) {
    if (!isActive() || vstEmitted || contentFrameMs > 0L) return
    adsSeen = true
    notePreroll(clock())
    // A second ads manager can reopen the break before content renders its first frame.
    prerollEndMs = 0L
    if (adStarted && prerollAdStartedMs == 0L) prerollAdStartedMs = clock()
  }

  /** True until content renders its first frame or VST has been reported. */
  @Synchronized
  fun isBeforeContentStart(): Boolean = !vstEmitted && contentFrameMs == 0L

  /** True while the startup of a session with ads is still being measured. */
  fun isMeasuringAdStartup(): Boolean = adsSeen && !vstEmitted

  private fun notePreroll(now: Long) {
    if (prerollSeen) return
    prerollSeen = true
    prerollStartMs = if (adBreakActive && adBreakStartMs > 0L) adBreakStartMs else now
  }

  private fun isPrerollActive(): Boolean = prerollSeen && adBreakActive && prerollEndMs == 0L

  private fun isStartupAdMedia(eventTime: AnalyticsListener.EventTime): Boolean {
    val isAdPeriod = eventTime.mediaPeriodId?.isAd == true
    if (isAdPeriod) adPeriodsSeen = true
    return isPrerollMedia(isAdPeriod, adPeriodsSeen, isPrerollActive(), attachedPlayer?.playWhenReady == true)
  }

  private fun onStartupFrame(eventTime: AnalyticsListener.EventTime, now: Long) {
    val playWhenReady = attachedPlayer?.playWhenReady == true
    if (isStartupAdMedia(eventTime)) {
      // With ads around, a paused player renders an ad period behind the ad another player is showing.
      // Once any content frame has rendered, a later ad period cannot become the pre-roll.
      if (contentFrameMs == 0L && !firstPrerollOver && (playWhenReady || !adsSeen)) {
        notePreroll(now)
        if (prerollFrameMs == 0L) prerollFrameMs = now
      }
      return
    }
    if (contentFrameMs == 0L) {
      contentFrameMs = now
      // With ads around, a frame rendered by a paused player or inside a break is not on screen yet:
      // a pre-roll may still come first. Report when the content starts playing.
      if (!adBreakActive && (playWhenReady || !adsSeen)) emitVst(now, now)
    } else if (!adBreakActive && playWhenReady) {
      emitVst(now, now)
    }
  }

  private fun releaseHeldContent(now: Long) {
    if (!vstEmitted && contentFrameMs > 0L) emitVst(now, now)
  }

  private fun resetStartupState() {
    // A session that begins inside a pre-roll (a playback request after IMA paused content) keeps it.
    val keepPreroll = adBreakActive && prerollSeen && !vstEmitted
    val now = sessionStartRealtimeMs
    vstEmitted = false
    adsSeen = adBreakActive
    adPeriodsSeen = false
    adBreakStartMs = if (adBreakActive) now else 0L
    prerollSeen = keepPreroll
    prerollStartMs = if (keepPreroll) now else 0L
    prerollAdStartedMs = if (keepPreroll && prerollAdStartedMs > 0L) now else 0L
    prerollEndMs = 0L
    prerollFrameMs = 0L
    firstPrerollOver = false
    contentFrameMs = 0L
    contentTimings = LoadTimings()
    adTimings = LoadTimings()
    startupChunks.clear()
    adLoadTasks.clear()
  }

  /** A break left open by a switched or released player must not tag the next player's events as ad. */
  private fun clearAdBreak() {
    adBreakActive = false
    onAdStateReset()
  }

  /**
   * Ad tagging (P7): the content kind at the moment an event is produced. Ad state comes from
   * the ads layer callbacks (adBreakActive) or from ExoPlayer.isPlayingAd for server-side ads.
   */
  private fun currentKind(): String =
      if (adBreakActive || attachedPlayer?.isPlayingAd == true) ContentKind.AD else ContentKind.CONTENT

  /** Set by a seek; the next rendered frame is recorded as a post-seek first frame (E11). */
  private var awaitingFrameAfterSeek = false

  /** Manifest refresh and period tracking state (L1, L2). */
  private val manifestRefreshState = ManifestRefreshPolicy.State()
  private var lastPeriodIndex = -1
  private val seenAdTagHashes = mutableSetOf<String>()

  private fun emitAdTagFromWindow(eventTime: EventTime, now: Long) {
    val timeline = eventTime.timeline
    if (timeline.isEmpty) return
    val windowIndex = eventTime.windowIndex
    if (windowIndex < 0 || windowIndex >= timeline.windowCount) return
    val adWindow = Timeline.Window()
    timeline.getWindow(windowIndex, adWindow)
    val adsConfig = adWindow.mediaItem.localConfiguration?.adsConfiguration
    if (adsConfig == null) {
      emitAdTagFromAdPeriod(timeline, adWindow, now)
      return
    }
    val candidate = LoadEventMapper.extractAdTagCandidate(
      isEmptyTimeline = false,
      isPlaceholder = adWindow.isPlaceholder,
      adTagUri = adsConfig.adTagUri.toString(),
      adsId = adsConfig.adsId?.toString(),
    ) ?: return
    emitAdTagRequestedIfNew(
      rawUri = candidate.rawUri,
      source = AdTagRequestedV3.SOURCE_MEDIA_ITEM,
      adsId = candidate.adsId,
      now = now,
    )
  }

  private fun emitAdTagFromAdPeriod(timeline: Timeline, window: Timeline.Window, now: Long) {
    if (window.isPlaceholder || window.firstPeriodIndex < 0) return
    val period = Timeline.Period()
    timeline.getPeriod(window.firstPeriodIndex, period)
    val tag = LoadEventMapper.adTagFromAdsId(period.adPlaybackState.adsId) ?: return
    emitAdTagRequestedIfNew(
      rawUri = tag,
      source = AdTagRequestedV3.SOURCE_AD_PERIOD,
      adsId = null,
      now = now,
    )
  }

  private fun emitAdTagRequestedIfNew(
    rawUri: String,
    source: String,
    adsId: String?,
    now: Long,
  ) {
    val event = LoadEventMapper.buildAdTagRequested(
      tMs = sessionTime(now),
      wallMs = System.currentTimeMillis(),
      thread = Thread.currentThread().name,
      contentKind = currentKind(),
      rawUri = rawUri,
      source = source,
      adsId = adsId,
      includeRawUri = rawChunkUris,
      seenUriHashes = seenAdTagHashes,
    ) ?: return
    emit(event, now)
  }

  private val listener = object : AnalyticsListener {
    override fun onTimelineChanged(eventTime: EventTime, reason: Int) { synchronized(this@PlaybackProfilerEngine) {
      val now = eventTime.realtimeMs
      val timeline = eventTime.timeline
      if (timeline.isEmpty) return
      emitAdTagFromWindow(eventTime, now)

      val window = Timeline.Window()
      val windowIndex = eventTime.currentWindowIndex.coerceIn(0, timeline.windowCount - 1)
      timeline.getWindow(windowIndex, window)

      // Liveness comes from a CONTENT window. During an IMA session the current window can
      // be the ad placeholder, whose timeline is dynamic — reading it would report a VOD as
      // live (D9). A placeholder window is skipped; if every window is a placeholder there
      // is no content window and the current window is used as a fallback.
      var liveWindowIsDynamic = window.isLive() || window.isDynamic
      var liveWindowIsPlaceholder = window.isPlaceholder
      var liveWindowStart = window.windowStartTimeMs
      var liveWindowDuration = window.durationMs
      if (window.isPlaceholder) {
        for (i in 0 until timeline.windowCount) {
          val candidate = Timeline.Window()
          timeline.getWindow(i, candidate)
          if (candidate.isPlaceholder) continue
          liveWindowIsDynamic = candidate.isLive() || candidate.isDynamic
          liveWindowIsPlaceholder = false
          liveWindowStart = candidate.windowStartTimeMs
          liveWindowDuration = candidate.durationMs
          break
        }
      }

      val isLive = liveWindowIsDynamic
      val periodCount = timeline.periodCount
      val liveWindowStartMs = if (liveWindowStart != androidx.media3.common.C.TIME_UNSET) liveWindowStart else null
      val liveWindowEndMs = if (liveWindowDuration != androidx.media3.common.C.TIME_UNSET && liveWindowStartMs != null) {
        liveWindowStartMs + liveWindowDuration
      } else null

      val kind = currentKind()

      // The manifest facts, read from the parsed manifest. This is null when the refresh
      // fires before the manifest was parsed — the refresh is still emitted, but it does
      // not consume the content's one-VOD-refresh slot, so the refresh that carries the
      // manifest's facts is still emitted when the parsed timeline arrives (D9).
      var minUpdatePeriodMs: Long? = null
      var timeShiftBufferDepthMs: Long? = null
      var manifestType: String? = null

      val manifest = attachedPlayer?.currentManifest
      if (manifest != null) {
        val className = manifest.javaClass.name
        if (className.contains("DashManifest")) {
          manifestType = "DASH"
          try {
            val field = manifest.javaClass.getField("minUpdatePeriodMs")
            val v = field.getLong(manifest)
            if (v != androidx.media3.common.C.TIME_UNSET && v > 0) minUpdatePeriodMs = v
          } catch (_: Exception) {}
          try {
            val field = manifest.javaClass.getField("timeShiftBufferDepthMs")
            val v = field.getLong(manifest)
            if (v != androidx.media3.common.C.TIME_UNSET && v > 0) timeShiftBufferDepthMs = v
          } catch (_: Exception) {}
        } else if (className.contains("HlsPlaylist") || className.contains("HlsMediaPlaylist")) {
          manifestType = "HLS"
        } else {
          manifestType = manifest.javaClass.simpleName
        }
      }

      // Guard against non-live timelines emitting more than once per session, per content
      // kind: an ad manifest's refresh must not consume the content's slot (D9).
      if (!ManifestRefreshPolicy.shouldEmit(
          state = manifestRefreshState,
          kind = kind,
          isLive = isLive,
          manifestParsed = manifestType != null,
          periodCount = periodCount,
          windowStartMs = liveWindowStartMs,
          windowEndMs = liveWindowEndMs,
        )
      ) {
        return
      }

      emit(ManifestRefreshV3(
        tMs = sessionTime(now),
        wallMs = System.currentTimeMillis(),
        thread = Thread.currentThread().name,
        contentKind = kind,
        periodCount = periodCount,
        liveWindowStartMs = liveWindowStartMs,
        liveWindowEndMs = liveWindowEndMs,
        minimumUpdatePeriodMs = minUpdatePeriodMs,
        timeShiftBufferDepthMs = timeShiftBufferDepthMs,
        isLive = isLive,
        manifestType = manifestType,
      ), now)
    }}
    override fun onRenderedFirstFrame(eventTime: EventTime, output: Any, presentationTimeUs: Long) { synchronized(this@PlaybackProfilerEngine) {
      val now = eventTime.realtimeMs
      val firstOfSession = firstFrameTimeMs == 0L
      if (firstOfSession || awaitingFrameAfterSeek) {
        if (firstOfSession) firstFrameTimeMs = now
        awaitingFrameAfterSeek = false
        emit(RenderedFirstFrameV3(
          tMs = sessionTime(now),
          wallMs = System.currentTimeMillis(),
          thread = Thread.currentThread().name,
          contentKind = currentKind(),
          presentationTimeUs = presentationTimeUs,
          isFirstOfSession = firstOfSession,
        ), now)
      }
      if (!vstEmitted && sessionStartRealtimeMs != 0L) onStartupFrame(eventTime, now)
      }
    }

    override fun onLoadStarted(eventTime: EventTime, loadEventInfo: LoadEventInfo, mediaLoadData: MediaLoadData, retryCount: Int) { synchronized(this@PlaybackProfilerEngine) {
      val now = eventTime.realtimeMs
      if (!vstEmitted) {
        val ad = isStartupAdMedia(eventTime)
        if (ad) adLoadTasks.add(loadEventInfo.loadTaskId)
        val timings = if (ad) adTimings else contentTimings
        when (mediaLoadData.dataType) {
          androidx.media3.common.C.DATA_TYPE_MANIFEST ->
            if (timings.manifestStartMs == 0L) timings.manifestStartMs = now
          androidx.media3.common.C.DATA_TYPE_MEDIA ->
            if (timings.segmentStartMs == 0L) timings.segmentStartMs = now
          androidx.media3.common.C.DATA_TYPE_MEDIA_INITIALIZATION ->
            if (timings.initStartMs == 0L) timings.initStartMs = now
        }
      }
      val isDrm = mediaLoadData.dataType == androidx.media3.common.C.DATA_TYPE_DRM
      val dataTypeStr = LoadEventMapper.mapDataType(mediaLoadData.dataType)
      val dataSpec = loadEventInfo.dataSpec
      val httpMethod = LoadEventMapper.mapHttpMethod(dataSpec.httpMethod)
      val byteStart = dataSpec.position
      val byteLength = dataSpec.length
      val rawUri = (loadEventInfo.uri as android.net.Uri?)?.toString()
        ?: (dataSpec.uri as android.net.Uri?)?.toString()
        ?: ""
      val redactedUri = if (isDrm) Redactor.redactDrmUrl(rawUri) else Redactor.redactUri(rawUri)
      val uriHash = Redactor.hashUri(rawUri)

      emit(LoadStartedV3(
        tMs = sessionTime(now),
        wallMs = System.currentTimeMillis(),
        thread = Thread.currentThread().name,
        contentKind = currentKind(),
        uriRedacted = redactedUri,
        uriHash = uriHash,
        dataType = dataTypeStr,
        retryCount = retryCount,
        httpMethod = httpMethod,
        byteStart = byteStart,
        byteLength = byteLength,
      ), now)

      // Track chunk for gap analysis
      val loadTaskId = loadEventInfo.loadTaskId
      val kind = currentKind()
      val chunkFormat = chunkFormats.resolve(mediaLoadData.trackFormat, mediaLoadData.trackType, kind)
      val facts = ChunkFormatResolver.factsOf(chunkFormat)
      val mimeType = chunkFormat?.sampleMimeType ?: ""
      val codec = facts.codec
      val width = facts.width
      val height = facts.height
      val frameRate = facts.frameRate
      val bitrate = facts.bitrate
      val trackType = chunkFormats.trackTypeOf(
        mediaLoadData.dataType, mediaLoadData.trackType, mimeType, chunkFormat?.codecs,
      )
      val trackFormatId = mediaLoadData.trackFormat?.id ?: chunkFormat?.id
      val mediaStartMs = mediaLoadData.mediaStartTimeMs
      val mediaEndMs = mediaLoadData.mediaEndTimeMs
      val durationMs = -1L

      // Compute gapBeforeMs for media chunks
      var gapBeforeMs: Long? = null
      if (trackType == 1 || trackType == 2) { // media or audio
        val prevEnd = lastMediaEndMsByTrackType[trackType]
        if (prevEnd != null && mediaStartMs > 0) {
          gapBeforeMs = mediaStartMs - prevEnd
        }
      }

      chunkRecords[loadTaskId] = ChunkRecordBuilder(
        uriRaw = if (rawChunkUris) rawUri else null,
        dataType = dataTypeStr,
        trackType = when {
          trackType == 2 -> ChunkRecord.TRACK_TYPE_VIDEO
          trackType == 1 -> ChunkRecord.TRACK_TYPE_AUDIO
          else -> ChunkRecord.TRACK_TYPE_UNKNOWN
        },
        intTrackType = trackType,
        trackFormatId = trackFormatId,
        uriRedacted = redactedUri,
        uriHash = uriHash,
        byteStart = byteStart,
        byteLength = byteLength,
        mediaStartMs = mediaStartMs,
        mediaEndMs = mediaEndMs,
        durationMs = durationMs,
        requestStartMs = sessionTime(now),
        gapBeforeMs = gapBeforeMs,
        httpMethod = httpMethod,
        retryCount = retryCount,
        codec = codec,
        width = width,
        height = height,
        frameRate = frameRate,
        bitrate = bitrate,
      )
      }
    }

    override fun onLoadCompleted(eventTime: EventTime, loadEventInfo: LoadEventInfo, mediaLoadData: MediaLoadData) { synchronized(this@PlaybackProfilerEngine) {
      val now = eventTime.realtimeMs
      if (!vstEmitted) {
        // Classified as it was when the load started.
        val ad = adLoadTasks.remove(loadEventInfo.loadTaskId)
        val timings = if (ad) adTimings else contentTimings
        when (mediaLoadData.dataType) {
          androidx.media3.common.C.DATA_TYPE_MANIFEST ->
            if (timings.manifestEndMs == 0L) timings.manifestEndMs = now
          androidx.media3.common.C.DATA_TYPE_MEDIA -> {
            startupChunks.add(StartupChunk(now, ad, media = true))
            if (timings.segmentEndMs == 0L) timings.segmentEndMs = now
          }
          androidx.media3.common.C.DATA_TYPE_MEDIA_INITIALIZATION -> {
            startupChunks.add(StartupChunk(now, ad, media = false))
            if (timings.initEndMs == 0L) timings.initEndMs = now
          }
        }
      }
      val isDrm = mediaLoadData.dataType == androidx.media3.common.C.DATA_TYPE_DRM
      val dataTypeStr = LoadEventMapper.mapDataType(mediaLoadData.dataType)
      val dataSpec = loadEventInfo.dataSpec
      val httpMethod = LoadEventMapper.mapHttpMethod(dataSpec.httpMethod)
      val redirect = LoadEventMapper.classifyUriRedirect(
        requestedUri = (dataSpec.uri as android.net.Uri?)?.toString(),
        finalUri = (loadEventInfo.uri as android.net.Uri?)?.toString(),
        isDrm = isDrm,
      )
      val safeHeaders = LoadEventMapper.redactResponseHeaders(loadEventInfo.responseHeaders)

      emit(LoadCompletedV3(
        tMs = sessionTime(now),
        wallMs = System.currentTimeMillis(),
        thread = Thread.currentThread().name,
        contentKind = currentKind(),
        uriRedacted = redirect.finalUriRedacted,
        uriHash = redirect.finalUriHash,
        // Chunked responses have no Content-Length, so use the bytes actually read.
        bytes = if (loadEventInfo.bytesLoaded > 0) loadEventInfo.bytesLoaded.toString() else safeHeaders["Content-Length"] ?: "",
        dataType = dataTypeStr,
        httpMethod = httpMethod,
        byteStart = dataSpec.position,
        byteLength = dataSpec.length,
        redirected = redirect.redirected,
        requestedUriRedacted = if (redirect.redirected) redirect.requestedUriRedacted else null,
        requestedUriHash = if (redirect.redirected) redirect.requestedUriHash else null,
      ), now)

      // Complete chunk record and emit ChunkLoadedV3
      val loadTaskId = loadEventInfo.loadTaskId
      chunkRecords.remove(loadTaskId)?.let { chunk ->
        val cacheHint = safeHeaders["X-Cache"]
            ?: safeHeaders["Age"]
            ?: safeHeaders["CF-Cache-Status"]
        val bytesLoaded = loadEventInfo.bytesLoaded
        val loadDurationMs = loadEventInfo.loadDurationMs

        // Update last media end time for gap calculation
        if (chunk.intTrackType == 1 || chunk.intTrackType == 2) { // media or audio
          if (chunk.mediaEndMs > 0) {
            lastMediaEndMsByTrackType[chunk.intTrackType] = chunk.mediaEndMs
          }
        }

        // The format in use is not always known when the load starts: a chunk can be
        // requested before the player has reported the format it is playing. When the
        // record has no facts, the format in use at completion describes the chunk.
        val facts = if (chunk.codec == null && chunk.width == null && chunk.height == null) {
          ChunkFormatResolver.factsOf(chunkFormats.resolve(null, chunk.intTrackType, currentKind()))
        } else {
          ChunkFormatResolver.MediaFacts(
            codec = chunk.codec,
            width = chunk.width,
            height = chunk.height,
            frameRate = chunk.frameRate,
            bitrate = chunk.bitrate,
          )
        }

        emit(ChunkLoadedV3(
          tMs = sessionTime(now),
          wallMs = System.currentTimeMillis(),
          thread = Thread.currentThread().name,
          contentKind = currentKind(),
          chunkId = chunkCounter,
          dataType = chunk.dataType,
          trackType = chunk.trackType,
          trackFormatId = chunk.trackFormatId,
          uriRedacted = chunk.uriRedacted,
          uriHash = chunk.uriHash,
          uriRaw = if (rawChunkUris) chunk.uriRaw else null,
          byteStart = chunk.byteStart,
          byteLength = chunk.byteLength,
          mediaStartMs = chunk.mediaStartMs,
          mediaEndMs = chunk.mediaEndMs,
          durationMs = chunk.durationMs,
          requestStartMs = chunk.requestStartMs,
          loadDurationMs = loadDurationMs,
          bytesLoaded = bytesLoaded,
          throughputKbps = if (loadDurationMs > 0) bytesLoaded * 8 / loadDurationMs else 0L,
          httpStatus = -1,
          cacheHint = cacheHint,
          outcome = ChunkRecord.OUTCOME_COMPLETED,
          errorMessage = null,
          gapBeforeMs = chunk.gapBeforeMs,
          httpMethod = chunk.httpMethod,
          retryCount = chunk.retryCount,
          redirected = redirect.redirected,
          finalUriRedacted = if (redirect.redirected) redirect.finalUriRedacted else null,
          finalUriHash = if (redirect.redirected) redirect.finalUriHash else null,
          codec = facts.codec,
          width = facts.width,
          height = facts.height,
          frameRate = facts.frameRate,
          bitrate = facts.bitrate,
        ), now)
        chunkCounter++
      }
      }
    }

    override fun onTracksChanged(eventTime: EventTime, tracks: Tracks) { synchronized(this@PlaybackProfilerEngine) {
      val now = eventTime.realtimeMs
      // Remember the selected format per track type. Chunks loaded by sources that do not
      // carry a Format (progressive, HLS, ads) are described from these.
      for (group in tracks.groups) {
        if (!group.isSelected) continue
        for (i in 0 until group.length) {
          if (group.isTrackSelected(i)) chunkFormats.remember(currentKind(), group.type, group.getTrackFormat(i))
        }
      }
      val trackList = tracks.groups.flatMap { group ->
        (0 until group.length).map { i ->
          val format = group.getTrackFormat(i)
          val trackType = when {
            (format.sampleMimeType ?: "").contains("video") -> 2
            (format.sampleMimeType ?: "").contains("audio") -> 1
            (format.sampleMimeType ?: "").contains("text") ||
              (format.sampleMimeType ?: "").contains("application/ttml") ||
              (format.sampleMimeType ?: "").contains("subtitle") -> 3
            else -> 0
          }
          TrackInfoV3(
            trackType = trackType,
            trackId = format.id,
            id = format.id,
            mimeType = format.sampleMimeType,
            containerMimeType = format.containerMimeType,
            codecs = format.codecs,
            bitrate = format.bitrate,
            width = format.width,
            height = format.height,
            language = format.language,
            frameRate = format.frameRate,
            sampleRate = format.sampleRate,
            channelCount = format.channelCount,
            pcmEncoding = format.pcmEncoding,
            rotationDegrees = format.rotationDegrees,
            stereoMode = format.stereoMode,
            roleFlags = format.roleFlags,
            selected = group.isSelected,
            supported = group.isTrackSupported(i),
            color = ColorDescription.from(format.colorInfo, format.codecs),
          )
        }
      }
      emit(TracksChangedV3(
        tMs = sessionTime(now),
        wallMs = System.currentTimeMillis(),
        thread = Thread.currentThread().name,
        contentKind = currentKind(),
        tracks = trackList,
        selectedTextLanguage = tracks.groups
          .filter { it.type == androidx.media3.common.C.TRACK_TYPE_TEXT && it.isSelected }
          .flatMap { g -> (0 until g.length).map { g.getTrackFormat(it) } }
          .firstOrNull()?.language,
      ), now)
      }
    }

    override fun onVideoInputFormatChanged(eventTime: EventTime, format: Format, decoderReuseEvaluation: androidx.media3.exoplayer.DecoderReuseEvaluation?) { synchronized(this@PlaybackProfilerEngine) {
      val now = eventTime.realtimeMs
      // The decoder input format is the format actually being played, so it is the most
      // accurate source for the per-chunk media facts.
      chunkFormats.remember(currentKind(), androidx.media3.common.C.TRACK_TYPE_VIDEO, format)
      emit(VideoInputFormatV3(
        tMs = sessionTime(now),
        wallMs = System.currentTimeMillis(),
        thread = Thread.currentThread().name,
        contentKind = currentKind(),
        format = FormatInfo.from(format),
      ), now)
      // Media3 reports ABR changes on the decoder input path too; some changes reach
      // only this callback. Share the per-track map with the downstream path so a
      // change is recorded once, whichever callback fires first.
      recordVideoFormatSwitch(now, format.id, eventTime.totalBufferedDurationMs)
      }
    }

    private fun recordVideoFormatSwitch(now: Long, formatId: String?, totalBufferedDurationMs: Long) {
      val trackType = 2
      val previousId = lastFormatIdByTrackType[trackType]
      if (previousId != null && formatId != null && previousId != formatId) {
        val reason = androidx.media3.common.C.SELECTION_REASON_UNKNOWN
        emit(TrackSwitchV3(
          tMs = sessionTime(now),
          wallMs = System.currentTimeMillis(),
          thread = Thread.currentThread().name,
          contentKind = currentKind(),
          trackType = trackType,
          fromFormatId = previousId,
          toFormatId = formatId,
          reason = reason,
          bufferMs = LoadEventMapper.mapBufferedDurationMs(totalBufferedDurationMs),
          selectionReasonName = LoadEventMapper.mapSelectionReason(reason),
        ), now)
      }
      if (formatId != null) lastFormatIdByTrackType[trackType] = formatId
    }

    override fun onAudioInputFormatChanged(eventTime: EventTime, format: Format, decoderReuseEvaluation: androidx.media3.exoplayer.DecoderReuseEvaluation?) { synchronized(this@PlaybackProfilerEngine) {
      val now = eventTime.realtimeMs
      chunkFormats.remember(currentKind(), androidx.media3.common.C.TRACK_TYPE_AUDIO, format)
      emit(AudioInputFormatV3(
        tMs = sessionTime(now),
        wallMs = System.currentTimeMillis(),
        thread = Thread.currentThread().name,
        contentKind = currentKind(),
        format = FormatInfo.from(format),
      ), now)
      }
    }

    override fun onDrmSessionAcquired(eventTime: EventTime, state: Int) { synchronized(this@PlaybackProfilerEngine) {
      val now = eventTime.realtimeMs
      if (drmLicenseStartMs == 0L) {
        drmLicenseStartMs = now
      }
      emit(DrmSessionAcquiredV3(
        tMs = sessionTime(now),
        wallMs = System.currentTimeMillis(),
        thread = Thread.currentThread().name,
        contentKind = currentKind(),
        state = state,
      ), now)
      }
    }

    override fun onDrmKeysLoaded(eventTime: EventTime, keyRequestInfo: androidx.media3.exoplayer.drm.KeyRequestInfo) { synchronized(this@PlaybackProfilerEngine) {
      val now = eventTime.realtimeMs
      if (drmLicenseEndMs == 0L) {
        drmLicenseEndMs = now
      }
      val schemeCount = keyRequestInfo.schemeDatas?.size ?: 0
      emit(DrmKeysLoadedV3(
        tMs = sessionTime(now),
        wallMs = System.currentTimeMillis(),
        thread = Thread.currentThread().name,
        contentKind = currentKind(),
        schemeDataCount = schemeCount,
      ), now)
      }
    }

    override fun onPlaybackStateChanged(eventTime: EventTime, playbackState: Int) { synchronized(this@PlaybackProfilerEngine) {
      val now = eventTime.realtimeMs
      // Playback starting again on the attached player after its session ended is a replay: it gets a new session.
      // Media3 Player.STATE_BUFFERING == 2, STATE_READY == 3.
      if (playbackState == 2 || playbackState == 3) reopenSessionIfEnded()
      if (playbackState == 2 && prepareTimeMs == 0L && firstFrameTimeMs == 0L) prepareTimeMs = now
      emit(PlaybackStateChangedV3(
        tMs = sessionTime(now),
        wallMs = System.currentTimeMillis(),
        thread = Thread.currentThread().name,
        contentKind = currentKind(),
        state = playbackState,
      ), now)
      // Content finished. Finalise now rather than waiting for a release that may not come.
      // Media3 Player.STATE_ENDED == 4; endSession() is idempotent.
      if (playbackState == 4) {
        try {
          endSession()
        } catch (e: Exception) {
          Health.record("engine.endOnPlaybackEnded", e)
        }
      }
      }
    }

    override fun onIsPlayingChanged(eventTime: EventTime, isPlaying: Boolean) { synchronized(this@PlaybackProfilerEngine) {
      val now = eventTime.realtimeMs
      if (isPlaying && !adBreakActive && sessionStartRealtimeMs != 0L) releaseHeldContent(now)
      emit(IsPlayingChangedV3(
        tMs = sessionTime(now),
        wallMs = System.currentTimeMillis(),
        thread = Thread.currentThread().name,
        contentKind = currentKind(),
        isPlaying = isPlaying,
      ), now)
      }
    }

    override fun onPlayWhenReadyChanged(eventTime: EventTime, playWhenReady: Boolean, reason: Int) { synchronized(this@PlaybackProfilerEngine) {
      val now = eventTime.realtimeMs
      emit(PlayWhenReadyChangedV3(
        tMs = sessionTime(now),
        wallMs = System.currentTimeMillis(),
        thread = Thread.currentThread().name,
        contentKind = currentKind(),
        playWhenReady = playWhenReady,
      ), now)
      }
    }

    override fun onIsLoadingChanged(eventTime: EventTime, isLoading: Boolean) { synchronized(this@PlaybackProfilerEngine) {
      val now = eventTime.realtimeMs
      emit(LoadingChangedV3(
        tMs = sessionTime(now),
        wallMs = System.currentTimeMillis(),
        thread = Thread.currentThread().name,
        contentKind = currentKind(),
        isLoading = isLoading,
      ), now)
      }
    }

    override fun onTrackSelectionParametersChanged(eventTime: EventTime, trackSelectionParameters: TrackSelectionParameters) { synchronized(this@PlaybackProfilerEngine) {
      val now = eventTime.realtimeMs
      // Track switch detection handled in onDownstreamFormatChanged
      }
    }

    // Media3 signature: (eventTime, decoderName, initializedTimestampMs, initializationDurationMs).
    override fun onVideoDecoderInitialized(eventTime: EventTime, decoderName: String, initializedTimestampMs: Long, initializationDurationMs: Long) { synchronized(this@PlaybackProfilerEngine) {
      val now = eventTime.realtimeMs
      emit(VideoDecoderInitializedV3(
        tMs = sessionTime(now),
        wallMs = System.currentTimeMillis(),
        thread = Thread.currentThread().name,
        contentKind = currentKind(),
        decoderName = decoderName,
        initMs = initializationDurationMs,
        hardware = true,
        secure = false,
      ), now)
      }
    }

    override fun onAudioDecoderInitialized(eventTime: EventTime, decoderName: String, initializedTimestampMs: Long, initializationDurationMs: Long) { synchronized(this@PlaybackProfilerEngine) {
      val now = eventTime.realtimeMs
      emit(AudioDecoderInitializedV3(
        tMs = sessionTime(now),
        wallMs = System.currentTimeMillis(),
        thread = Thread.currentThread().name,
        contentKind = currentKind(),
        decoderName = decoderName,
        initMs = initializationDurationMs,
        hardware = true,
        secure = false,
      ), now)
      }
    }

    override fun onVideoDecoderReleased(eventTime: EventTime, decoderName: String) { synchronized(this@PlaybackProfilerEngine) {
      val now = eventTime.realtimeMs
      // Decoder released - no specific event type, could add but keeping minimal
      }
    }

    override fun onAudioDecoderReleased(eventTime: EventTime, decoderName: String) { synchronized(this@PlaybackProfilerEngine) {
      val now = eventTime.realtimeMs
      // Decoder released - no specific event type, could add but keeping minimal
      }
    }

    @Suppress("DEPRECATION")
    @Deprecated("")
    override fun onVideoSizeChanged(eventTime: EventTime, width: Int, height: Int, unappliedRotationDegrees: Int, pixelWidthHeightRatio: Float) { synchronized(this@PlaybackProfilerEngine) {
      // Not tracked as a separate event type; captured in VideoInputFormat
      }
    }

    override fun onDroppedVideoFrames(eventTime: EventTime, droppedFrames: Int, elapsedMs: Long) { synchronized(this@PlaybackProfilerEngine) {
      val now = eventTime.realtimeMs
      // Media3 reports the frames dropped since its previous call (a delta, not a running total), so
      // each callback is emitted as-is. A running-total comparison here lost drops after the first call.
      if (droppedFrames > 0) {
        emit(DroppedFramesV3(
          tMs = sessionTime(now),
          wallMs = System.currentTimeMillis(),
          thread = Thread.currentThread().name,
          contentKind = currentKind(),
          droppedFrames = droppedFrames,
          elapsedMs = elapsedMs,
        ), now)
        lastDroppedFramesEventTimeMs = now
      }
      }
    }

    override fun onAudioUnderrun(eventTime: EventTime, bufferSizeMs: Int, rebuffering: Long, underrunDurationMs: Long) { synchronized(this@PlaybackProfilerEngine) {
      val now = eventTime.realtimeMs
      emit(AudioUnderrunV3(
        tMs = sessionTime(now),
        wallMs = System.currentTimeMillis(),
        thread = Thread.currentThread().name,
        contentKind = currentKind(),
        bufferSizeMs = bufferSizeMs.toLong(),
      ), now)
      }
    }

    // Media3 signature: (eventTime, totalLoadTimeMs: Int, totalBytesLoaded: Long, bitrateEstimate: Long).
    override fun onBandwidthEstimate(eventTime: EventTime, totalLoadTimeMs: Int, totalBytesLoaded: Long, bitrateEstimate: Long) { synchronized(this@PlaybackProfilerEngine) {
      val now = eventTime.realtimeMs
      emit(BandwidthEstimateV3(
        tMs = sessionTime(now),
        wallMs = System.currentTimeMillis(),
        thread = Thread.currentThread().name,
        contentKind = currentKind(),
        bitrateBps = bitrateEstimate,
      ), now)
      }
    }

    override fun onLoadCanceled(eventTime: EventTime, loadEventInfo: LoadEventInfo, mediaLoadData: MediaLoadData) { synchronized(this@PlaybackProfilerEngine) {
      val now = eventTime.realtimeMs
      val isDrm = mediaLoadData.dataType == androidx.media3.common.C.DATA_TYPE_DRM
      val dataTypeStr = LoadEventMapper.mapDataType(mediaLoadData.dataType)
      val dataSpec = loadEventInfo.dataSpec
      val httpMethod = LoadEventMapper.mapHttpMethod(dataSpec.httpMethod)
      val redirect = LoadEventMapper.classifyUriRedirect(
        requestedUri = (dataSpec.uri as android.net.Uri?)?.toString(),
        finalUri = (loadEventInfo.uri as android.net.Uri?)?.toString(),
        isDrm = isDrm,
      )
      val loadTaskId = loadEventInfo.loadTaskId
      val chunk = chunkRecords.remove(loadTaskId)
      val retryCount = chunk?.retryCount ?: 0

      emit(LoadStartedV3(
        tMs = sessionTime(now),
        wallMs = System.currentTimeMillis(),
        thread = Thread.currentThread().name,
        contentKind = currentKind(),
        uriRedacted = redirect.finalUriRedacted,
        uriHash = redirect.finalUriHash,
        dataType = "${dataTypeStr}_CANCELED",
        retryCount = retryCount,
        httpMethod = httpMethod,
        byteStart = dataSpec.position,
        byteLength = dataSpec.length,
        redirected = redirect.redirected,
        requestedUriRedacted = if (redirect.redirected) redirect.requestedUriRedacted else null,
        requestedUriHash = if (redirect.redirected) redirect.requestedUriHash else null,
        wasCanceled = true,
      ), now)

      // Complete chunk as canceled
      chunk?.let {
        emit(ChunkLoadedV3(
          tMs = sessionTime(now),
          wallMs = System.currentTimeMillis(),
          thread = Thread.currentThread().name,
          contentKind = currentKind(),
          chunkId = chunkCounter,
          dataType = it.dataType,
          trackType = it.trackType,
          trackFormatId = it.trackFormatId,
          uriRedacted = it.uriRedacted,
          uriHash = it.uriHash,
          uriRaw = if (rawChunkUris) it.uriRaw else null,
          byteStart = it.byteStart,
          byteLength = it.byteLength,
          mediaStartMs = it.mediaStartMs,
          mediaEndMs = it.mediaEndMs,
          durationMs = it.durationMs,
          requestStartMs = it.requestStartMs,
          loadDurationMs = 0L,
          bytesLoaded = 0L,
          throughputKbps = 0L,
          httpStatus = -1,
          cacheHint = null,
          outcome = ChunkRecord.OUTCOME_CANCELED,
          errorMessage = null,
          gapBeforeMs = it.gapBeforeMs,
          httpMethod = it.httpMethod,
          retryCount = it.retryCount,
          redirected = redirect.redirected,
          finalUriRedacted = if (redirect.redirected) redirect.finalUriRedacted else null,
          finalUriHash = if (redirect.redirected) redirect.finalUriHash else null,
          wasCanceled = true,
        ), now)
        chunkCounter++
      }
      }
    }

    override fun onLoadError(eventTime: EventTime, loadEventInfo: LoadEventInfo, mediaLoadData: MediaLoadData, error: IOException, canceled: Boolean) { synchronized(this@PlaybackProfilerEngine) {
      val now = eventTime.realtimeMs
      val isDrm = mediaLoadData.dataType == androidx.media3.common.C.DATA_TYPE_DRM
      val isManifest = mediaLoadData.dataType == androidx.media3.common.C.DATA_TYPE_MANIFEST
      val dataTypeStr = LoadEventMapper.mapDataType(mediaLoadData.dataType)
      val dataSpec = loadEventInfo.dataSpec
      val httpMethod = LoadEventMapper.mapHttpMethod(dataSpec.httpMethod)
      val redirect = LoadEventMapper.classifyUriRedirect(
        requestedUri = (dataSpec.uri as android.net.Uri?)?.toString(),
        finalUri = (loadEventInfo.uri as android.net.Uri?)?.toString(),
        isDrm = isDrm,
      )
      val failure = LoadEventMapper.extractHttpFailureInfo(error, loadEventInfo.responseHeaders)
      val userCanceled = LoadEventMapper.isUserCancel(mediaLoadData.dataType, canceled)
      val loadTaskId = loadEventInfo.loadTaskId
      val chunk = chunkRecords.remove(loadTaskId)
      val retryCount = chunk?.retryCount ?: 0

      if (isManifest) {
        emit(ManifestErrorV3(
          tMs = sessionTime(now),
          wallMs = System.currentTimeMillis(),
          thread = Thread.currentThread().name,
          contentKind = currentKind(),
          dataType = ChunkRecord.DATA_TYPE_MANIFEST,
          uriRedacted = redirect.finalUriRedacted,
          uriHash = redirect.finalUriHash,
          httpStatus = failure.httpStatus,
          errorClass = failure.errorClass,
          errorMessage = failure.errorMessage,
          httpErrorType = failure.httpErrorType,
          wasCanceled = userCanceled,
          redirected = redirect.redirected,
          requestedUriRedacted = if (redirect.redirected) redirect.requestedUriRedacted else null,
          requestedUriHash = if (redirect.redirected) redirect.requestedUriHash else null,
        ), now)
      }

      if (mediaLoadData.dataType == androidx.media3.common.C.DATA_TYPE_AD) {
        val adTagRawUri = (dataSpec.uri as android.net.Uri?)?.toString()
          ?: (loadEventInfo.uri as android.net.Uri?)?.toString()
        if (!adTagRawUri.isNullOrBlank()) {
          emitAdTagRequestedIfNew(
            rawUri = adTagRawUri,
            source = AdTagRequestedV3.SOURCE_AD_LOAD_ERROR,
            adsId = null,
            now = now,
          )
        }
      }

      emit(LoadStartedV3(
        tMs = sessionTime(now),
        wallMs = System.currentTimeMillis(),
        thread = Thread.currentThread().name,
        contentKind = currentKind(),
        uriRedacted = redirect.finalUriRedacted,
        uriHash = redirect.finalUriHash,
        dataType = "${dataTypeStr}_ERROR",
        retryCount = retryCount,
        httpMethod = httpMethod,
        byteStart = dataSpec.position,
        byteLength = dataSpec.length,
        redirected = redirect.redirected,
        requestedUriRedacted = if (redirect.redirected) redirect.requestedUriRedacted else null,
        requestedUriHash = if (redirect.redirected) redirect.requestedUriHash else null,
        wasCanceled = userCanceled,
        httpStatus = failure.httpStatus,
        errorClass = failure.errorClass,
        httpErrorType = failure.httpErrorType,
      ), now)

      // Complete chunk as error
      chunk?.let {
        emit(ChunkLoadedV3(
          tMs = sessionTime(now),
          wallMs = System.currentTimeMillis(),
          thread = Thread.currentThread().name,
          contentKind = currentKind(),
          chunkId = chunkCounter,
          dataType = it.dataType,
          trackType = it.trackType,
          trackFormatId = it.trackFormatId,
          uriRedacted = it.uriRedacted,
          uriHash = it.uriHash,
          uriRaw = if (rawChunkUris) it.uriRaw else null,
          byteStart = it.byteStart,
          byteLength = it.byteLength,
          mediaStartMs = it.mediaStartMs,
          mediaEndMs = it.mediaEndMs,
          durationMs = it.durationMs,
          requestStartMs = it.requestStartMs,
          loadDurationMs = 0L,
          bytesLoaded = 0L,
          throughputKbps = 0L,
          httpStatus = failure.httpStatus,
          cacheHint = null,
          outcome = ChunkRecord.OUTCOME_ERROR,
          errorMessage = failure.errorMessage,
          gapBeforeMs = it.gapBeforeMs,
          httpMethod = it.httpMethod,
          retryCount = it.retryCount,
          redirected = redirect.redirected,
          finalUriRedacted = if (redirect.redirected) redirect.finalUriRedacted else null,
          finalUriHash = if (redirect.redirected) redirect.finalUriHash else null,
          errorClass = failure.errorClass,
          httpErrorType = failure.httpErrorType,
          wasCanceled = userCanceled,
        ), now)
        chunkCounter++
      }
      }
    }

    override fun onUpstreamDiscarded(eventTime: EventTime, mediaLoadData: MediaLoadData) { synchronized(this@PlaybackProfilerEngine) {
      // Not tracked as a separate event type
      }
    }

    override fun onDownstreamFormatChanged(eventTime: EventTime, mediaLoadData: MediaLoadData) { synchronized(this@PlaybackProfilerEngine) {
      val now = eventTime.realtimeMs
      val formatId = mediaLoadData.trackFormat?.id
      val trackType = when {
        (mediaLoadData.trackFormat?.sampleMimeType ?: "").contains("video") -> 2
        (mediaLoadData.trackFormat?.sampleMimeType ?: "").contains("audio") -> 1
        else -> 0
      }
      val previousId = lastFormatIdByTrackType[trackType]
      if (previousId != null && previousId != formatId && formatId != null) {
        val reason = mediaLoadData.trackSelectionReason
        emit(TrackSwitchV3(
          tMs = sessionTime(now),
          wallMs = System.currentTimeMillis(),
          thread = Thread.currentThread().name,
          contentKind = currentKind(),
          trackType = trackType,
          fromFormatId = previousId,
          toFormatId = formatId,
          reason = reason,
          bufferMs = LoadEventMapper.mapBufferedDurationMs(eventTime.totalBufferedDurationMs),
          selectionReasonName = LoadEventMapper.mapSelectionReason(reason),
        ), now)
      }
      lastFormatIdByTrackType[trackType] = formatId
      }
    }

    @Suppress("DEPRECATION")
    @Deprecated("")
    override fun onSeekStarted(eventTime: EventTime) { synchronized(this@PlaybackProfilerEngine) {
      val now = eventTime.realtimeMs
      if (firstFrameTimeMs > 0L) awaitingFrameAfterSeek = true
      emit(SeekStartedV3(
        tMs = sessionTime(now),
        wallMs = System.currentTimeMillis(),
        thread = Thread.currentThread().name,
        contentKind = currentKind(),
        positionMs = 0L,
      ), now)
      }
    }

    @Suppress("DEPRECATION")
    @Deprecated("")
    override fun onPositionDiscontinuity(eventTime: EventTime, reason: Int) { synchronized(this@PlaybackProfilerEngine) {
      val now = eventTime.realtimeMs
      val periodUid = eventTime.currentMediaPeriodId?.periodUid ?: eventTime.mediaPeriodId?.periodUid
      val currentPeriodIndex = if (periodUid != null && !eventTime.timeline.isEmpty) {
        eventTime.timeline.getIndexOfPeriod(periodUid)
      } else {
        attachedPlayer?.currentPeriodIndex ?: 0
      }
      val isPeriodTransition = reason == 0 || (lastPeriodIndex >= 0 && currentPeriodIndex != lastPeriodIndex)

      if (isPeriodTransition && !eventTime.timeline.isEmpty && currentPeriodIndex >= 0 && currentPeriodIndex < eventTime.timeline.periodCount) {
        val timeline = eventTime.timeline
        val period = Timeline.Period()
        timeline.getPeriod(currentPeriodIndex, period)
        val periodId = period.id?.toString() ?: period.uid?.toString()
        val periodStartMs = period.positionInWindowMs.coerceAtLeast(0L)

        val previousPeriodEndMs: Long? = if (currentPeriodIndex > 0) {
          val prevPeriod = Timeline.Period()
          timeline.getPeriod(currentPeriodIndex - 1, prevPeriod)
          val dur = prevPeriod.durationMs
          if (dur != androidx.media3.common.C.TIME_UNSET && dur > 0) {
            prevPeriod.positionInWindowMs + dur
          } else {
            null
          }
        } else {
          null
        }

        emit(PeriodTransitionV3(
          tMs = sessionTime(now),
          wallMs = System.currentTimeMillis(),
          thread = Thread.currentThread().name,
          contentKind = currentKind(),
          periodId = periodId,
          periodIndex = currentPeriodIndex,
          periodStartMs = periodStartMs,
          previousPeriodEndMs = previousPeriodEndMs,
          discontinuityReason = reason,
        ), now)
      }
      lastPeriodIndex = currentPeriodIndex

      emit(PositionDiscontinuityV3(
        tMs = sessionTime(now),
        wallMs = System.currentTimeMillis(),
        thread = Thread.currentThread().name,
        contentKind = currentKind(),
        reason = reason,
      ), now)
      }
    }

    override fun onPlayerReleased(eventTime: EventTime) { synchronized(this@PlaybackProfilerEngine) {
      // The app releases the player on exit. Finalise the session so the
      // file and upload sinks receive SessionEnded instead of losing it.
      try {
        endSession()
      } catch (e: Exception) {
        Health.record("engine.endOnRelease", e)
      }
      attachedPlayer = null
      clearAdBreak()
      }
    }

    override fun onPlayerError(eventTime: EventTime, error: PlaybackException) { synchronized(this@PlaybackProfilerEngine) {
      val now = eventTime.realtimeMs
      emit(PlayerErrorV3(
        tMs = sessionTime(now),
        wallMs = System.currentTimeMillis(),
        thread = Thread.currentThread().name,
        contentKind = currentKind(),
        errorCode = error.errorCode,
        errorCodeName = null,
        errorMessage = Redactor.redactErrorMessage(error.message),
      ), now)
      }
    }

    override fun onVideoCodecError(eventTime: EventTime, error: Exception) { synchronized(this@PlaybackProfilerEngine) {
      val now = eventTime.realtimeMs
      emit(PlayerErrorV3(
        tMs = sessionTime(now),
        wallMs = System.currentTimeMillis(),
        thread = Thread.currentThread().name,
        contentKind = currentKind(),
        errorCode = -1,
        errorCodeName = null,
        errorMessage = Redactor.redactErrorMessage("Video codec error: ${error.message}"),
      ), now)
      }
    }

    override fun onAudioCodecError(eventTime: EventTime, error: Exception) { synchronized(this@PlaybackProfilerEngine) {
      val now = eventTime.realtimeMs
      emit(PlayerErrorV3(
        tMs = sessionTime(now),
        wallMs = System.currentTimeMillis(),
        thread = Thread.currentThread().name,
        contentKind = currentKind(),
        errorCode = -1,
        errorCodeName = null,
        errorMessage = Redactor.redactErrorMessage("Audio codec error: ${error.message}"),
      ), now)
      }
    }

    override fun onDrmSessionReleased(eventTime: EventTime) { synchronized(this@PlaybackProfilerEngine) {
      // Not tracked
      }
    }

    override fun onDrmKeysRestored(eventTime: EventTime) { synchronized(this@PlaybackProfilerEngine) {
      // Not tracked
      }
    }

    override fun onDrmKeysRemoved(eventTime: EventTime) { synchronized(this@PlaybackProfilerEngine) {
      // Not tracked
      }
    }

    override fun onDrmSessionManagerError(eventTime: EventTime, error: Exception) { synchronized(this@PlaybackProfilerEngine) {
      val now = eventTime.realtimeMs
      emit(PlayerErrorV3(
        tMs = sessionTime(now),
        wallMs = System.currentTimeMillis(),
        thread = Thread.currentThread().name,
        contentKind = currentKind(),
        errorCode = -1,
        errorCodeName = null,
        errorMessage = Redactor.redactErrorMessage("DRM error: ${error.message}"),
      ), now)
      }
    }

    override fun onCues(eventTime: EventTime, cueGroup: androidx.media3.common.text.CueGroup) { synchronized(this@PlaybackProfilerEngine) {
      // Text cues - summary only
      }
    }

    override fun onMetadata(eventTime: EventTime, metadata: androidx.media3.common.Metadata) { synchronized(this@PlaybackProfilerEngine) {
      // Metadata - not tracked
      }
    }

    override fun onMediaItemTransition(eventTime: EventTime, mediaItem: androidx.media3.common.MediaItem?, reason: Int) { synchronized(this@PlaybackProfilerEngine) {
      emitAdTagFromWindow(eventTime, eventTime.realtimeMs)
      }
    }
  }

  /**
   * Initialises the engine. Called by the reporter during application session
   * activation. No writer thread is created unless [config.enabled] is true.
   */
  @Synchronized
  fun init(ctx: Context, config: ProfilerConfig) {
    this.context = ctx.applicationContext
    this.config = config
  }

  private var writerInitFailed = false

  /** True only in debuggable builds that allow raw capture; set when the writer starts. */
  private var rawChunkUris = false

  /**
   * True when the unredacted URIs may be delivered to the public sinks: a debuggable build, raw
   * capture asked for, and every configured endpoint (upload and live) on this machine. Anything else
   * stays redacted, so a token never reaches a remote endpoint.
   */
  private fun rawCaptureToLocalUploadEnabled(debuggable: Boolean): Boolean {
    if (!debuggable || config?.captureRawLocal != true) return false
    val live = config?.liveUrl
    return isLoopbackUploadUrl(config?.uploadUrl) && (live == null || isLoopbackUploadUrl(live))
  }

  private fun ensureWriterThread(): WriterThread? {
    if (writerThread != null) return writerThread
    if (writerInitFailed) return null
    return try {
      val ctx = context ?: return null
      val debuggable = ctx.applicationInfo.flags and android.content.pm.ApplicationInfo.FLAG_DEBUGGABLE != 0
      val sinks = CopyOnWriteArrayList<EventSink>()
      val profilerDir = File(ctx.filesDir, "playback_profiler")
      val maxEvents = config?.maxEventsPerSession?.coerceAtLeast(100) ?: 10_000
      // The redacted file is always written: it is the artefact safe to share.
      val redactedSink = FileSink(profilerDir, redacted = true, maxEvents = maxEvents)
      sinks.add(redactedSink)
      fileSink = redactedSink
      // A raw file carries the unredacted URIs. It exists only for a debuggable build that asked for
      // raw capture and uploads to this machine, so a token never leaves the device.
      val rawSink = if (rawCaptureToLocalUploadEnabled(debuggable)) {
        FileSink(profilerDir, redacted = false, maxEvents = maxEvents, journalEnabled = false).also { sinks.add(it) }
      } else null
      // The public sinks receive exactly one session JSON: the raw one when raw capture to a local
      // endpoint is enabled, otherwise the redacted one.
      redactedSink.outputListener = if (rawSink == null) sinkAdapter else null
      rawSink?.outputListener = sinkAdapter
      retentionManager = RetentionManager(
        profilerDir,
        config?.retentionSessions ?: 20,
        config?.retentionBytes ?: 50L * 1024 * 1024
      )
      capabilityProbe = CapabilityProbe(ctx)
      if (config?.captureRawLocal == true && debuggable) {
        sinks.add(LogcatSink(enabled = true, maxChunkChars = config?.maxEventPayloadChars?.coerceAtLeast(1024) ?: 4096))
        logcatSink = sinks.last() as LogcatSink
      }

      val wt = WriterThread.getOrCreate("PlaybackProfilerWriter", 4096, sinks)
      // Sessions left unfinished by an earlier run (force-stop, crash) are rebuilt from their journals.
      // The task is posted before this run offers any event, so this run's own journal cannot be picked up.
      val template = HeaderTemplate(
        packageName = ctx.packageName,
        media3Version = "1.11.0",
        androidVersion = Build.VERSION.RELEASE,
        apiLevel = Build.VERSION.SDK_INT,
        config = ConfigSnapshot(
          captureLevel = config?.captureLevel?.name ?: "FULL",
          maxEventsPerSession = config?.maxEventsPerSession ?: 10_000,
        ),
        redacted = true,
      )
      // Recovered sessions go to the same sinks as live ones (so uploads see them), then retention runs.
      val retention = retentionManager
      wt.post {
        try {
          if (SessionJournal.recoverAll(profilerDir, template, sinkAdapter) > 0) retention?.enforce()
        } catch (e: Exception) {
          Health.record("engine.recovery", e, Health.Kind.RECOVERY)
        }
      }
      rawChunkUris = debuggable && config?.captureRawLocal == true
      writerThread = wt
      wt
    } catch (e: Exception) {
      // Log once and stop retrying on every event; the profiler stays initialised.
      writerInitFailed = true
      fileErrorCount++
      Health.record("engine.writerInit", e)
      null
    }
  }

  private var fileErrorCount = 0

  /** The runtime switch ([setEnabled]). Kept apart from [config], so switching never changes it. */
  @Volatile private var switchedOn = true

  private fun isActive(): Boolean = switchedOn && config?.enabled == true

  /** True when a configuration with `enabled = true` was installed and recording is not switched off. */
  fun isEnabled(): Boolean = isActive()

  /** True when a configuration with `enabled = true` was installed, whether or not it is switched off now. */
  fun isConfigured(): Boolean = config?.enabled == true

  /** Switches recording off (the running session is finalised first) or back on. */
  @Synchronized
  fun setEnabled(enabled: Boolean) {
    if (!enabled) detach()
    switchedOn = enabled
  }

  /** Offer a typed event to the writer thread. No JSON serialisation or I/O happens here. */
  private fun emit(event: SchemaV3Event, realtimeMs: Long = clock()) {
    if (!isActive()) return
    // No open session (before the first attach, or after STATE_ENDED): the event has no session clock, so it
    // is dropped rather than written into the next session's file (C3). beginSession sets the clock before it
    // emits SessionStarted, so the session's own events are not affected.
    if (sessionStartRealtimeMs == 0L) return
    if (!isCaptured(event.category)) return
    eventTap?.invoke(event)
    ensureWriterThread()
    eventCounter++
    writerThread?.offer(event)
  }

  /** True when the configured capture level records an event in [category] now (E1, C5). */
  private fun isCaptured(category: String): Boolean =
    CaptureFilter.allows(config?.captureLevel ?: CaptureLevel.FULL, category, afterFirstFrame = firstFrameTimeMs > 0L)

  /** A playback that starts on an attached player after its session ended begins a new session (replay, N5). */
  private fun reopenSessionIfEnded() {
    if (sessionStartRealtimeMs == 0L && attachedPlayer != null) beginSession()
  }

  /** Converts absolute realtime (ms since boot) to session-relative time (ms since session start). */
  private fun sessionTime(realtimeMs: Long): Long {
    return if (sessionStartRealtimeMs > 0L) realtimeMs - sessionStartRealtimeMs else 0L
  }

  /** Events the writer queue dropped during the current session (overflow, not the file cap). */
  private fun queueDropsThisSession(): Int =
    ((writerThread?.queueDropCount() ?: 0L) - queueDropBaseline)
      .coerceIn(0L, Int.MAX_VALUE.toLong()).toInt()

  /** Queue overflow drops during the current session, per category (the same window as [queueDropsThisSession]). */
  private fun queueDropsByCategoryThisSession(): Map<String, Int> {
    val now = writerThread?.queueDropCountsByCategory() ?: return emptyMap()
    return now.mapNotNull { (category, count) ->
      val delta = count - (queueDropCategoryBaseline[category] ?: 0)
      if (delta > 0) category to delta else null
    }.toMap()
  }

  @Synchronized
  fun beginSession() {
    if (!isActive()) return
    // Finalise and export the previous session (writes its file) before clearing state (E10).
    if (sessionStartRealtimeMs > 0L) endSession()
    sessionStartRealtimeMs = clock()
    sessionStartEpochMs = System.currentTimeMillis()
    // The writer may outlive a session; count queue drops from here on for this session only.
    queueDropBaseline = ensureWriterThread()?.queueDropCount() ?: 0L
    queueDropCategoryBaseline = ensureWriterThread()?.queueDropCountsByCategory() ?: emptyMap()
    sessionId = UUID.randomUUID().toString()
    retentionManager?.markOpen(sessionId)
    // Marks made before the session existed (click, then create and attach the player) count.
    playClickTimeMs = pendingPlayClickMs
    authStartMs = pendingAuthStartMs
    authEndMs = pendingAuthEndMs
    pendingPlayClickMs = 0L
    pendingAuthStartMs = 0L
    pendingAuthEndMs = 0L
    sessionAttributes = synchronized(attributes) { LinkedHashMap(attributes) }
    firstFrameTimeMs = 0L
    prepareTimeMs = 0L
    awaitingFrameAfterSeek = false
    resetStartupState()
    drmLicenseStartMs = 0L
    drmLicenseEndMs = 0L
    eventCounter = 0
    // State from the previous session must not carry over (C2): a format seen last session is not a switch,
    // a chunk load that started last session has no record here, and chunk ids start again at 0.
    lastFormatIdByTrackType.clear()
    lastDroppedFramesEventTimeMs = 0L
    chunkRecords.clear()
    chunkCounter = 0
    // The formats in use belong to the previous session's playback and must not describe
    // this session's chunks.
    chunkFormats.reset()
    lastMediaEndMsByTrackType.clear()
    manifestRefreshState.reset()
    lastPeriodIndex = -1
    seenAdTagHashes.clear()
    emit(SessionStartedV3(
      tMs = 0L,
      wallMs = sessionStartEpochMs,
      thread = Thread.currentThread().name,
      contentKind = ContentKind.UNKNOWN,
      device = "${Build.MANUFACTURER} ${Build.MODEL}",
      sessionId = sessionId,
    ))
    emit(SessionConfigV3(
      tMs = 0L,
      wallMs = sessionStartEpochMs,
      thread = Thread.currentThread().name,
      contentKind = ContentKind.UNKNOWN,
      attributes = sessionAttributes,
      captureLevel = config?.captureLevel?.name ?: "FULL",
      maxEventsPerSession = config?.maxEventsPerSession ?: 10_000,
    ))
    // The probe makes blocking MediaDrm and codec-list calls that can take seconds, so it runs on
    // its own thread. The writer stays free for events and session files. The result is offered
    // only if the same session is still running when the probe finishes.
    val probeSessionId = sessionId
    val probeTMs = sessionTime(clock())
    val probe = capabilityProbe
    Thread(
      Runnable {
        val capsEvent = try {
          probe?.probe(
            tMs = probeTMs,
            wallMs = System.currentTimeMillis(),
            thread = Thread.currentThread().name,
          )
        } catch (e: Exception) {
          Health.record("engine.probe", e)
          null
        }
        if (capsEvent != null) {
          synchronized(this@PlaybackProfilerEngine) {
            // Same rules as every other event (N4): the same session must still be open, the capture level
            // must record it, and it is counted like the rest.
            if (sessionId == probeSessionId && sessionStartRealtimeMs != 0L && isCaptured(capsEvent.category)) {
              eventCounter++
              writerThread?.offer(capsEvent)
            }
          }
        }
      },
      "PlaybackProfilerProbe",
    ).apply { isDaemon = true }.start()
  }

  /** The player being profiled, or null before the first attach, after [detach] and after its release. */
  @Synchronized
  fun currentPlayer(): ExoPlayer? = attachedPlayer

  @OptIn(UnstableApi::class)
  @Synchronized
  fun attach(player: ExoPlayer) {
    if (!isActive()) return
    if (attachedPlayer === player) {
      // The same player again: a session starts only if the last one has ended (N5).
      reopenSessionIfEnded()
      return
    }
    if (attachedPlayer != null) {
      // The previous player must stop feeding this engine, or its events would land in the new session.
      attachedPlayer?.removeAnalyticsListener(listener)
      endSession()
      clearAdBreak()
    }
    attachedPlayer = player
    player.addAnalyticsListener(listener)
    if (sessionStartRealtimeMs == 0L) {
      beginSession()
    }
    val rawMediaId = player.currentMediaItem?.mediaId ?: ""
    val safeUrl = if (rawMediaId.startsWith("http://") || rawMediaId.startsWith("https://")) {
      Redactor.redactUri(rawMediaId)
    } else {
      Redactor.hashContentId(rawMediaId)
    }
    emit(SessionAttachedV3(
      tMs = clock() - sessionStartRealtimeMs,
      wallMs = System.currentTimeMillis(),
      thread = Thread.currentThread().name,
      contentKind = ContentKind.UNKNOWN,
      url = safeUrl,
    ))
  }

  @Synchronized
  fun detach() {
    if (!isActive()) return
    attachedPlayer?.removeAnalyticsListener(listener)
    attachedPlayer = null
    clearAdBreak()
    endSession()
  }

  private fun endSession() {
    if (sessionStartRealtimeMs == 0L) return
    // A startup still waiting for the content is reported with what happened.
    if (!vstEmitted) emitVst(0L, clock())
    // One clock for the end: the marker's tMs is also the session's duration (monotonic, session-relative).
    val endTms = clock() - sessionStartRealtimeMs
    emit(SessionEndedV3(
      tMs = endTms,
      wallMs = System.currentTimeMillis(),
      thread = Thread.currentThread().name,
      contentKind = ContentKind.UNKNOWN,
      sessionId = sessionId,
      eventCount = eventCounter,
    ))
    // Built after SessionEnded is emitted, so the header's eventCount includes the end marker (the marker's
    // own eventCount field does not). The file holds the same number of events.
    val header = buildSessionHeader(endTms)
    // File I/O must not run on the player thread; post it to the writer thread.
    writerThread?.onSessionEnded(sessionId, eventCounter, header)
    retentionManager?.markClosed(sessionId)
    // Retention runs after the session file is written: the writer thread runs posted work in order.
    val retention = retentionManager
    writerThread?.post { try { retention?.enforce() } catch (e: Exception) { Health.record("engine.retention", e) } }
    sessionStartRealtimeMs = 0L
    sessionStartEpochMs = 0L
    playClickTimeMs = 0L
  }

  /** Ends the running session (if any) and starts a fresh one. */
  @Synchronized
  fun startNewSession() {
    if (!isActive()) return
    beginSession()
  }

  private fun relTime(now: Long): Long =
      if (sessionStartRealtimeMs > 0L) (now - sessionStartRealtimeMs).coerceAtLeast(0L) else 0L

  @Synchronized
  fun reportPlayClick() {
    if (!isActive()) return
    val now = clock()
    if (sessionStartRealtimeMs == 0L) { pendingPlayClickMs = now; return }
    playClickTimeMs = now
    emit(PlaybackClickV3(
      tMs = relTime(now),
      wallMs = System.currentTimeMillis(),
      thread = Thread.currentThread().name,
      contentKind = ContentKind.UNKNOWN,
    ))
  }

  @Synchronized
  fun reportAuthStart() {
    if (!isActive()) return
    val now = clock()
    if (sessionStartRealtimeMs == 0L) { pendingAuthStartMs = now; return }
    authStartMs = now
    emit(StartupObservationV3(
      tMs = relTime(now),
      wallMs = System.currentTimeMillis(),
      thread = Thread.currentThread().name,
      contentKind = ContentKind.UNKNOWN,
      observation = "auth_start",
    ))
  }

  @Synchronized
  fun reportAuthEnd(durationMs: Long) {
    if (!isActive()) return
    val now = clock()
    if (sessionStartRealtimeMs == 0L) { pendingAuthEndMs = now; return }
    authEndMs = now
    emit(StartupObservationV3(
      tMs = relTime(now),
      wallMs = System.currentTimeMillis(),
      thread = Thread.currentThread().name,
      contentKind = ContentKind.UNKNOWN,
      observation = "auth_end:${durationMs}ms",
    ))
  }

  @Synchronized
  fun reportPlaybackRequest(contentId: String?, details: Map<String, Any>?) {
    if (!isActive()) return
    beginSession()
    val hashedContentId = Redactor.hashContentId(contentId)
    val sanitizedDetails = details?.mapNotNull { (k, v) ->
      if (Redactor.isSensitiveKey(k)) null
      else "$k=${Redactor.redactCustomEventValue(k, v)}"
    }?.joinToString(",") ?: ""
    emit(StartupObservationV3(
      tMs = clock() - sessionStartRealtimeMs,
      wallMs = System.currentTimeMillis(),
      thread = Thread.currentThread().name,
      contentKind = ContentKind.UNKNOWN,
      observation = "playback_request:$hashedContentId:$sanitizedDetails",
    ))
  }

  @Synchronized
  fun reportCustomEvent(event: String, data: Map<String, Any>?) {
    if (!isActive()) return
    // App-level events fired before a playback session opens have no session
    // clock. Stamping them with boot time corrupts the timeline, so drop them.
    if (sessionStartRealtimeMs == 0L) return
    val detailsObj = data?.let { map ->
      val obj = org.json.JSONObject()
      for ((k, v) in map) {
        if (!Redactor.isSensitiveKey(k)) {
          val safeValue = Redactor.redactCustomEventValue(k, v)
          obj.put(k, safeValue)
        }
      }
      obj
    }
    emit(CustomEventV3(
      tMs = clock() - sessionStartRealtimeMs,
      wallMs = System.currentTimeMillis(),
      thread = Thread.currentThread().name,
      contentKind = ContentKind.UNKNOWN,
      name = event,
      details = detailsObj,
    ))
  }

  fun reset() {
    var oldWriter: WriterThread? = null
    synchronized(this) {
    if (!isActive()) return
    // Finalise the current session (session end event + sinks) before teardown,
    // otherwise the playback is lost when the writer thread is closed.
    if (sessionStartRealtimeMs > 0L) {
      // Failure isolation: a finalisation error must never reach the caller.
      try {
        endSession()
      } catch (e: Exception) {
        fileErrorCount++
        Health.record("engine.endOnReset", e)
      }
    }
    writerInitFailed = false
    // Clean up directly without going through detach() → endSession() → emit(),
    // which would try to create a writer thread and write events. This is
    // important in unit-test environments where no Looper is available.
    attachedPlayer?.removeAnalyticsListener(listener)
    attachedPlayer = null
    clearAdBreak()
    oldWriter = writerThread
    writerThread = null
    logcatSink = null
    fileSink = null
    retentionManager = null
    config = null
    context = null
    sessionId = ""
    sessionStartRealtimeMs = 0L
    sessionStartEpochMs = 0L
    eventCounter = 0
    manifestRefreshState.reset()
    lastPeriodIndex = -1
    seenAdTagHashes.clear()
    }
    // Joined outside the engine monitor: a sink that calls back into the engine must not stall reset.
    oldWriter?.close()
  }

  /** Reports VST once. [contentStartMs] is 0 when the session ends before the content is on screen. */
  private fun emitVst(contentStartMs: Long, now: Long) {
    val end = selectVstFirstFrame(prerollFrameMs, prerollAdStartedMs, contentFrameMs) ?: return
    vstEmitted = true
    val preroll = end.source != VST_SOURCE_CONTENT_FRAME
    // A player is attached when it is built, so without a play click the start is prepare, not the session start.
    val startMs = when {
      playClickTimeMs > 0L -> playClickTimeMs
      prepareTimeMs > 0L -> prepareTimeMs
      else -> sessionStartRealtimeMs
    }
    // A pre-roll ad can start before the content player is prepared.
    val vstMs = end.timeMs - (if (startMs > end.timeMs) sessionStartRealtimeMs else startMs)
    val authMs = if ((authStartMs > 0) && (authEndMs > 0)) authEndMs - authStartMs else 0L
    val drmMs = if ((drmLicenseStartMs > 0) && (drmLicenseEndMs > 0)) drmLicenseEndMs - drmLicenseStartMs else 0L
    // The loads of whatever VST ends at. An ad played by another player has none observed here.
    val t = if (preroll) adTimings else contentTimings
    val chunks = splitStartupChunks(startupChunks, end.timeMs, if (contentStartMs > 0L) contentStartMs else now)
    val adLoadsObserved = !preroll ||
      end.source == VST_SOURCE_PREROLL_FRAME ||
      t.manifestStartMs > 0L ||
      t.initStartMs > 0L ||
      (t.segmentStartMs > 0L && t.segmentStartMs <= end.timeMs) ||
      chunks.beforeFirstFrame > 0
    val manifestMs: Long? = when {
      preroll && !adLoadsObserved -> null
      t.manifestStartMs > 0 && t.manifestEndMs > 0 -> t.manifestEndMs - t.manifestStartMs
      else -> 0L
    }
    val firstChunkMs: Long? = when {
      preroll && !adLoadsObserved -> null
      t.segmentStartMs == 0L -> 0L
      t.segmentEndMs > 0L && t.segmentEndMs <= end.timeMs -> t.segmentEndMs - t.segmentStartMs
      else -> (end.timeMs - t.segmentStartMs).coerceAtLeast(0L)
    }
    val initChunksMs: Long? = when {
      preroll && !adLoadsObserved -> null
      t.initStartMs > 0 && t.initEndMs > 0 -> t.initEndMs - t.initStartMs
      else -> 0L
    }
    val beforeFirstFrame: Int? = if (preroll && !adLoadsObserved) null else chunks.beforeFirstFrame
    val prerollChunks: Int? = if (preroll && !adLoadsObserved && chunks.preroll == 0) null else chunks.preroll
    val contentChunks: Int? = if (preroll && !adLoadsObserved && contentStartMs == 0L) null else chunks.content
    val prerollEnded = preroll && prerollEndMs > 0L
    startupChunks.clear()
    adLoadTasks.clear()
    emit(VstTotalV3(
      tMs = sessionTime(now),
      wallMs = System.currentTimeMillis(),
      thread = Thread.currentThread().name,
      contentKind = ContentKind.UNKNOWN,
      vstMs = vstMs,
      authMs = authMs,
      manifestMs = manifestMs,
      drmMs = drmMs,
      firstChunkMs = firstChunkMs,
      initChunksMs = initChunksMs,
      chunksDownloadedBeforeFirstFrame = beforeFirstFrame,
      chunksToPlay = chunks.toPlay,
      vstFirstFrameSource = end.source,
      prerollDurationMs = if (prerollEnded) prerollEndMs - prerollStartMs else 0L,
      adToContentDelayMs = if (prerollEnded && contentStartMs > 0L) {
        (contentStartMs - prerollEndMs).coerceAtLeast(0L)
      } else 0L,
      prerollChunks = prerollChunks,
      contentChunks = contentChunks,
      adLoadsObserved = if (preroll) adLoadsObserved else null,
    ), now)
  }

  private fun buildSessionHeader(durationMs: Long): SessionHeader {
      val ctx = context
      val debuggable = ctx?.applicationInfo?.let { it.flags and android.content.pm.ApplicationInfo.FLAG_DEBUGGABLE != 0 } == true
      val isRedacted = !(config?.captureRawLocal == true && debuggable)
      return SessionHeader(
        health = Health.snapshot(),
        sessionId = sessionId,
        packageName = context?.packageName ?: "",
        startedAtEpochMs = sessionStartEpochMs,
        exportedAtEpochMs = System.currentTimeMillis(),
        durationMs = durationMs,
        eventCount = eventCounter,
        droppedEvents = queueDropsThisSession(),
        droppedByCategory = queueDropsByCategoryThisSession(),
        cappedEventsCounted = 0,
        redacted = isRedacted,
        device = DeviceInfo(
          manufacturer = Build.MANUFACTURER.orEmpty(),
          model = Build.MODEL.orEmpty(),
          android = Build.VERSION.RELEASE.orEmpty(),
          apiLevel = Build.VERSION.SDK_INT,
        ),
        media3Version = "1.11.0",
        sdkVersion = null,
        config = ConfigSnapshot(
          captureLevel = config?.captureLevel?.name ?: "FULL",
          maxEventsPerSession = config?.maxEventsPerSession ?: 10_000,
        ),
        fileErrors = fileErrorCount,
        attributes = sessionAttributes,
      )
    }

  }

/**
 * True when [url] points at this machine. Only such an endpoint may receive the unredacted URIs:
 * a loopback address never leaves the device.
 */
internal fun isLoopbackUploadUrl(url: String?): Boolean {
  if (url.isNullOrBlank()) return false
  return try {
    val host = java.net.URI(url).host?.trim('[', ']')?.lowercase() ?: return false
    host == "localhost" || host == "127.0.0.1" || host == "::1" || host.startsWith("127.")
  } catch (e: Exception) {
    false
  }
}