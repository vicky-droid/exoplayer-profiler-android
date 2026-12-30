package com.exoplayerprofiler.internal

import androidx.media3.common.C
import androidx.media3.common.Format

/**
 * Resolves the media facts of a chunk load.
 *
 * Media3 does not put a useful [Format] in every load event:
 *
 * - Progressive media, HLS segments and ad media report a null `trackFormat`.
 * - A load that does carry a format may carry a *rendition* format: it names the sample
 *   mime type but has no resolution, frame rate or bitrate, so it cannot describe the media
 *   on its own.
 *
 * The format that is actually in use — the one handed to the decoder, or the selected track
 * format — is therefore remembered and used to describe the chunks. It is remembered per
 * content kind as well, so an ad chunk is described with the ad's format and a content
 * chunk with the content's. That is what makes an ad-versus-content format mismatch
 * visible.
 *
 * The class is deliberately free of ExoPlayer state so it can be unit-tested directly.
 */
internal class ChunkFormatResolver {

  /** The media facts of one chunk. */
  data class MediaFacts(
    val codec: String? = null,
    val width: Int? = null,
    val height: Int? = null,
    val frameRate: Float? = null,
    val bitrate: Long? = null,
  ) {
    /** True when the facts describe the media and not just its mime type. */
    val hasFacts: Boolean get() = width != null || height != null || frameRate != null || bitrate != null
  }

  /** The format in use for each track type, keyed by Media3's `C.TRACK_TYPE_*`. */
  private val activeFormatByTrackType = mutableMapOf<Int, Format>()

  /** The format in use for each content kind and track type. */
  private val activeFormatByKindAndTrackType = mutableMapOf<Pair<String, Int>, Format>()

  /** Remember the format currently in use for [trackType]. */
  fun remember(trackType: Int, format: Format?) {
    if (format == null) return
    activeFormatByTrackType[trackType] = format
  }

  /**
   * Remember the format currently in use for [trackType] within [kind].
   *
   * @param kind the content kind the format belongs to, `CONTENT` or `AD`.
   */
  fun remember(kind: String, trackType: Int, format: Format?) {
    if (format == null) return
    activeFormatByTrackType[trackType] = format
    activeFormatByKindAndTrackType[kind to trackType] = format
  }

  /** Forget every remembered format, for a new session. */
  fun reset() {
    activeFormatByTrackType.clear()
    activeFormatByKindAndTrackType.clear()
  }

  /**
   * The format that describes a chunk load.
   *
   * The candidates are tried in order and the first one that actually describes the media
   * wins; a format that only names a mime type is used as a last resort, so the codec is
   * still reported.
   *
   * @param loadFormat the format carried by the load event, null when the source has none.
   * @param loadTrackType the track type carried by the load event.
   * @param kind the content kind of the chunk, `CONTENT` or `AD`.
   */
  fun resolve(loadFormat: Format?, loadTrackType: Int, kind: String?): Format? {
    val candidates = mutableListOf<Format?>()
    candidates += loadFormat
    if (hasTrackType(loadTrackType)) {
      candidates += activeFormatByKindAndTrackType[kind to loadTrackType]
    }
    if (kind != null) {
      candidates += activeFormatByKindAndTrackType[kind to C.TRACK_TYPE_VIDEO]
      candidates += activeFormatByKindAndTrackType[kind to C.TRACK_TYPE_AUDIO]
    }
    if (hasTrackType(loadTrackType)) {
      candidates += activeFormatByTrackType[loadTrackType]
    }
    candidates += activeFormatByTrackType[C.TRACK_TYPE_VIDEO]
    candidates += activeFormatByTrackType[C.TRACK_TYPE_AUDIO]
    return candidates.firstOrNull { it != null && factsOf(it).hasFacts }
      ?: candidates.firstOrNull { it != null }
  }

  /**
   * The track type a chunk belongs to.
   *
   * @param dataType Media3's data type of the load.
   * @param loadTrackType the track type carried by the load event.
   * @param mimeType the sample mime type of the resolved format, if any.
   * @param codecs the codec string of the resolved format, if any. A muxed rendition format
   *   has no sample mime type but names its codecs, and they say whether the chunk carries
   *   video, audio or both.
   */
  @androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
  fun trackTypeOf(dataType: Int, loadTrackType: Int, mimeType: String?, codecs: String? = null): Int = when {
    dataType == C.DATA_TYPE_MANIFEST -> C.TRACK_TYPE_UNKNOWN
    hasTrackType(loadTrackType) -> loadTrackType
    mimeType?.contains("video") == true -> C.TRACK_TYPE_VIDEO
    mimeType?.contains("audio") == true -> C.TRACK_TYPE_AUDIO
    hasVideoCodec(codecs) -> C.TRACK_TYPE_VIDEO
    hasAudioCodec(codecs) -> C.TRACK_TYPE_AUDIO
    else -> C.TRACK_TYPE_UNKNOWN
  }

  companion object {
    /**
     * Whether a track type names a track.
     *
     * Media3 reports `TRACK_TYPE_UNKNOWN` (-1) when it has no track, and `TRACK_TYPE_DEFAULT`
     * (0) when the track is the default one but unnamed. Neither identifies a track, so
     * neither can be looked up in the format map.
     */
    fun hasTrackType(trackType: Int): Boolean =
      trackType != C.TRACK_TYPE_UNKNOWN && trackType != C.TRACK_TYPE_DEFAULT

    /** Whether a codec string names a video codec. */
    fun hasVideoCodec(codecs: String?): Boolean {
      if (codecs.isNullOrBlank()) return false
      return VIDEO_CODEC_PREFIXES.any { codecs.contains(it, ignoreCase = true) }
    }

    /** Whether a codec string names an audio codec. */
    fun hasAudioCodec(codecs: String?): Boolean {
      if (codecs.isNullOrBlank()) return false
      return AUDIO_CODEC_PREFIXES.any { codecs.contains(it, ignoreCase = true) }
    }

    /** The codec prefixes that identify a video codec. */
    private val VIDEO_CODEC_PREFIXES = listOf(
      "avc1", "avc3", "hvc1", "hev1", "vp8", "vp9", "av01", "dvav", "dvh1", "dvhe",
    )

    /** The codec prefixes that identify an audio codec. */
    private val AUDIO_CODEC_PREFIXES = listOf(
      "mp4a", "ac-3", "ec-3", "opus", "vorbis", "flac", "alac", "mp3",
    )

    /**
     * The media facts of a [Format], with Media3's NO_VALUE sentinels turned into nulls.
     *
     * The codec is the sample mime type (`video/avc`, `audio/mp4a-latm`) because it names
     * the codec unambiguously; the container mime type is not used for this.
     */
    @androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
    fun factsOf(format: Format?): MediaFacts {
      if (format == null) return MediaFacts()
      val width = format.width.takeIf { it != Format.NO_VALUE && it > 0 }
      val height = format.height.takeIf { it != Format.NO_VALUE && it > 0 }
      val frameRate = format.frameRate.takeIf { it != Format.NO_VALUE.toFloat() && it > 0f }
      val bitrate = format.bitrate.takeIf { it != Format.NO_VALUE && it > 0 }
      return MediaFacts(
        codec = format.sampleMimeType?.takeIf { it.isNotBlank() }
          ?: format.codecs?.takeIf { it.isNotBlank() },
        width = width,
        height = height,
        frameRate = frameRate,
        bitrate = bitrate?.toLong(),
      )
    }
  }
}
