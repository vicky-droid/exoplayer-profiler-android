package com.exoplayerprofiler.internal

import androidx.media3.common.C
import androidx.media3.common.Format
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Per-chunk media facts (codec, resolution, frame rate, bitrate).
 *
 * Media3 leaves `MediaLoadData.trackFormat` null for progressive media, HLS segments and ad
 * media, and a load that does carry a format may carry a rendition format with no
 * resolution or bitrate. The facts are therefore resolved from the format in use, which is
 * remembered per content kind so an ad chunk and a content chunk are described with their
 * own format.
 */
class ChunkFormatResolverTest {

  private fun videoFormat(
    id: String = "1",
    mime: String = "video/avc",
    width: Int = 1920,
    height: Int = 1080,
    frameRate: Float = 60f,
    bitrate: Int = 5_000_000,
  ): Format = Format.Builder()
    .setId(id)
    .setSampleMimeType(mime)
    .setWidth(width)
    .setHeight(height)
    .setFrameRate(frameRate)
    .setPeakBitrate(bitrate)
    .setCodecs("avc1.640028")
    .build()

  private fun audioFormat(id: String = "2"): Format = Format.Builder()
    .setId(id)
    .setSampleMimeType("audio/mp4a-latm")
    .setChannelCount(2)
    .setSampleRate(48_000)
    .setPeakBitrate(128_000)
    .build()

  /** A rendition format: it names the sample mime type but describes no media. */
  private fun renditionFormat(id: String = "1"): Format = Format.Builder()
    .setId(id)
    .setSampleMimeType("video/avc")
    .build()

  @Test
  fun `the load event's own format wins`() {
    val resolver = ChunkFormatResolver()
    resolver.remember(C.TRACK_TYPE_VIDEO, videoFormat(id = "remembered"))

    val fromLoad = videoFormat(id = "from-load", width = 640, height = 360)
    assertEquals("from-load", resolver.resolve(fromLoad, C.TRACK_TYPE_VIDEO, "CONTENT")?.id)
  }

  @Test
  fun `a rendition format does not describe the media`() {
    val resolver = ChunkFormatResolver()
    resolver.remember(C.TRACK_TYPE_VIDEO, videoFormat(id = "1"))

    // The rendition format names the mime type but has no resolution, frame rate or bitrate.
    val resolved = resolver.resolve(renditionFormat(), C.TRACK_TYPE_UNKNOWN, "CONTENT")
    assertEquals(1920, ChunkFormatResolver.factsOf(resolved).width)
  }

  @Test
  fun `a null load format falls back to the format in use for the track type`() {
    val resolver = ChunkFormatResolver()
    resolver.remember(C.TRACK_TYPE_VIDEO, videoFormat(id = "v"))

    assertEquals("v", resolver.resolve(null, C.TRACK_TYPE_VIDEO, "CONTENT")?.id)
  }

  @Test
  fun `an unknown track type prefers the video format`() {
    val resolver = ChunkFormatResolver()
    resolver.remember(C.TRACK_TYPE_AUDIO, audioFormat())
    resolver.remember(C.TRACK_TYPE_VIDEO, videoFormat(id = "v"))

    // Progressive media and muxed HLS segments report no track type.
    assertEquals("v", resolver.resolve(null, C.TRACK_TYPE_UNKNOWN, "CONTENT")?.id)
  }

  @Test
  fun `an unknown track type falls back to the audio format when there is no video`() {
    val resolver = ChunkFormatResolver()
    resolver.remember(C.TRACK_TYPE_AUDIO, audioFormat())

    assertEquals("audio/mp4a-latm", resolver.resolve(null, C.TRACK_TYPE_UNKNOWN, "CONTENT")?.sampleMimeType)
  }

  @Test
  fun `nothing is resolved before a format is known`() {
    val resolver = ChunkFormatResolver()
    assertNull(resolver.resolve(null, C.TRACK_TYPE_VIDEO, "CONTENT"))
    assertNull(resolver.resolve(null, C.TRACK_TYPE_UNKNOWN, "CONTENT"))
  }

  @Test
  fun `a chunk is described with the format of its own content kind`() {
    val resolver = ChunkFormatResolver()
    resolver.remember("AD", C.TRACK_TYPE_VIDEO, videoFormat(id = "ad", width = 640, height = 360, frameRate = 30f))
    resolver.remember("CONTENT", C.TRACK_TYPE_VIDEO, videoFormat(id = "content", width = 1920, height = 1080, frameRate = 60f))

    val ad = ChunkFormatResolver.factsOf(resolver.resolve(null, C.TRACK_TYPE_VIDEO, "AD"))
    assertEquals(640, ad.width)
    assertEquals(360, ad.height)
    assertEquals(30f, ad.frameRate)

    val content = ChunkFormatResolver.factsOf(resolver.resolve(null, C.TRACK_TYPE_VIDEO, "CONTENT"))
    assertEquals(1920, content.width)
    assertEquals(1080, content.height)
    assertEquals(60f, content.frameRate)
  }

  @Test
  fun `a kind without a known format falls back to the format in use`() {
    val resolver = ChunkFormatResolver()
    resolver.remember("AD", C.TRACK_TYPE_VIDEO, videoFormat(id = "ad", width = 640, height = 360))

    // The content has no format yet, so the format in use describes the chunk.
    val facts = ChunkFormatResolver.factsOf(resolver.resolve(null, C.TRACK_TYPE_VIDEO, "CONTENT"))
    assertEquals(640, facts.width)
  }

  @Test
  fun `the facts of a video format are read from the format`() {
    val facts = ChunkFormatResolver.factsOf(videoFormat())
    assertEquals("video/avc", facts.codec)
    assertEquals(1920, facts.width)
    assertEquals(1080, facts.height)
    assertEquals(60f, facts.frameRate)
    assertEquals(5_000_000L, facts.bitrate)
  }

  @Test
  fun `the facts of an audio format carry no resolution or frame rate`() {
    val facts = ChunkFormatResolver.factsOf(audioFormat())
    assertEquals("audio/mp4a-latm", facts.codec)
    assertNull(facts.width)
    assertNull(facts.height)
    assertNull(facts.frameRate)
    assertEquals(128_000L, facts.bitrate)
  }

  @Test
  fun `no value sentinels are reported as missing facts`() {
    val format = Format.Builder()
      .setSampleMimeType("video/avc")
      .setWidth(Format.NO_VALUE)
      .setHeight(Format.NO_VALUE)
      .setFrameRate(Format.NO_VALUE.toFloat())
      .setPeakBitrate(Format.NO_VALUE)
      .build()

    val facts = ChunkFormatResolver.factsOf(format)
    assertNull(facts.width)
    assertNull(facts.height)
    assertNull(facts.frameRate)
    assertNull(facts.bitrate)
    assertTrue(!facts.hasFacts)
  }

  @Test
  fun `the average bitrate is used when the peak bitrate is not set`() {
    val format = Format.Builder()
      .setSampleMimeType("video/avc")
      .setPeakBitrate(Format.NO_VALUE)
      .setAverageBitrate(750_000)
      .build()

    assertEquals(750_000L, ChunkFormatResolver.factsOf(format).bitrate)
  }

  @Test
  fun `the track type of a manifest load is unknown`() {
    val resolver = ChunkFormatResolver()
    assertEquals(
      C.TRACK_TYPE_UNKNOWN,
      resolver.trackTypeOf(C.DATA_TYPE_MANIFEST, C.TRACK_TYPE_VIDEO, "video/avc"),
    )
  }

  @Test
  fun `the track type carried by the load event is used`() {
    val resolver = ChunkFormatResolver()
    assertEquals(
      C.TRACK_TYPE_AUDIO,
      resolver.trackTypeOf(C.DATA_TYPE_MEDIA, C.TRACK_TYPE_AUDIO, null),
    )
  }

  @Test
  fun `the default track type names no track`() {
    // Media3 reports TRACK_TYPE_DEFAULT (0) when the track is the default one but unnamed.
    assertTrue(!ChunkFormatResolver.hasTrackType(C.TRACK_TYPE_DEFAULT))
    assertTrue(!ChunkFormatResolver.hasTrackType(C.TRACK_TYPE_UNKNOWN))
    assertTrue(ChunkFormatResolver.hasTrackType(C.TRACK_TYPE_VIDEO))

    val resolver = ChunkFormatResolver()
    assertEquals(
      C.TRACK_TYPE_UNKNOWN,
      resolver.trackTypeOf(C.DATA_TYPE_MEDIA, C.TRACK_TYPE_DEFAULT, null),
    )
  }

  @Test
  fun `the track type falls back to the mime type`() {
    val resolver = ChunkFormatResolver()
    assertEquals(
      C.TRACK_TYPE_VIDEO,
      resolver.trackTypeOf(C.DATA_TYPE_MEDIA, C.TRACK_TYPE_UNKNOWN, "video/avc"),
    )
    assertEquals(
      C.TRACK_TYPE_AUDIO,
      resolver.trackTypeOf(C.DATA_TYPE_MEDIA, C.TRACK_TYPE_UNKNOWN, "audio/mp4a-latm"),
    )
  }

  @Test
  fun `a muxed codec string identifies a video chunk`() {
    val resolver = ChunkFormatResolver()
    // A muxed rendition format has no sample mime type but names its codecs.
    assertEquals(
      C.TRACK_TYPE_VIDEO,
      resolver.trackTypeOf(C.DATA_TYPE_MEDIA, C.TRACK_TYPE_UNKNOWN, null, "mp4a.40.2,avc1.4d401f"),
    )
    assertEquals(
      C.TRACK_TYPE_AUDIO,
      resolver.trackTypeOf(C.DATA_TYPE_MEDIA, C.TRACK_TYPE_UNKNOWN, null, "mp4a.40.2"),
    )
    assertEquals(
      C.TRACK_TYPE_UNKNOWN,
      resolver.trackTypeOf(C.DATA_TYPE_MEDIA, C.TRACK_TYPE_UNKNOWN, null, null),
    )
  }

  @Test
  fun `a new format replaces the previous one for the same track type`() {
    val resolver = ChunkFormatResolver()
    resolver.remember(C.TRACK_TYPE_VIDEO, videoFormat(id = "1", width = 1920, height = 1080))
    resolver.remember(C.TRACK_TYPE_VIDEO, videoFormat(id = "2", width = 640, height = 360))

    val facts = ChunkFormatResolver.factsOf(resolver.resolve(null, C.TRACK_TYPE_VIDEO, "CONTENT"))
    assertEquals(640, facts.width)
    assertEquals(360, facts.height)
  }

  @Test
  fun `resetting forgets every remembered format`() {
    val resolver = ChunkFormatResolver()
    resolver.remember("AD", C.TRACK_TYPE_VIDEO, videoFormat())
    resolver.reset()
    assertNull(resolver.resolve(null, C.TRACK_TYPE_VIDEO, "AD"))
    assertTrue(resolver.resolve(null, C.TRACK_TYPE_UNKNOWN, "AD") == null)
  }
}
