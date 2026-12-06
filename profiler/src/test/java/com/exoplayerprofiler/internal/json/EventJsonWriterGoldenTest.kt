package com.exoplayerprofiler.internal.json

import com.exoplayerprofiler.internal.model.*
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class EventJsonWriterGoldenTest {

  @Test
  fun `headerToJson produces deterministic valid JSON with expected fields`() {
    val header = SessionHeader(
      schemaVersion = 3,
      sessionId = "cbc71f7d-f0bb-4d6d-8d13-d243fd1e5639",
      packageName = "com.firstlight.vstb7.mobile",
      startedAtEpochMs = 1789068029503L,
      exportedAtEpochMs = 1789068212191L,
      durationMs = 116747L,
      eventCount = 799,
      droppedEvents = 0,
      redacted = true,
      device = DeviceInfo(
        manufacturer = "samsung",
        model = "SM-E625F",
        android = "13",
        apiLevel = 33
      ),
      media3Version = "1.11.0",
      sdkVersion = null,
      config = ConfigSnapshot(
        captureLevel = "FULL",
        maxEventsPerSession = 10000,
      ),
      fileErrors = 0
    )

    val jsonStr = EventJsonWriter.headerToJson(header)
    val parsed = JSONObject(jsonStr)

    assertEquals(3, parsed.getInt("schemaVersion"))
    assertEquals("cbc71f7d-f0bb-4d6d-8d13-d243fd1e5639", parsed.getString("id"))
    assertEquals("cbc71f7d-f0bb-4d6d-8d13-d243fd1e5639", parsed.getString("sessionId"))
    assertEquals("com.firstlight.vstb7.mobile", parsed.getString("packageName"))
    assertTrue(parsed.getBoolean("redacted"))
    assertEquals("samsung", parsed.getJSONObject("device").getString("manufacturer"))
    assertEquals("SM-E625F", parsed.getJSONObject("device").getString("model"))
    assertEquals("FULL", parsed.getJSONObject("config").getString("captureLevel"))
  }

  @Test
  fun `headerToJson writes drop counts and health`() {
    val header = SessionHeader(
      sessionId = "11111111-2222-3333-4444-555555555555",
      packageName = "com.example",
      startedAtEpochMs = 1L,
      exportedAtEpochMs = 2L,
      durationMs = 3L,
      eventCount = 4,
      droppedEvents = 7,
      redacted = true,
      device = DeviceInfo("Google", "Pixel", "14", 34),
      media3Version = "1.11.0",
      sdkVersion = null,
      config = ConfigSnapshot("FULL", 10_000),
      droppedByCategory = mapOf("CHUNK" to 5, "NETWORK" to 2),
      outOfSessionEvents = 1,
      cappedEventsCounted = 9,
      health = HealthSnapshot(swallowed = 2, sinkErrors = 1, recoveryErrors = 0, firstError = "boom \"quoted\""),
    )

    val parsed = JSONObject(EventJsonWriter.headerToJson(header))

    assertEquals(5, parsed.getJSONObject("droppedByCategory").getInt("CHUNK"))
    assertEquals(2, parsed.getJSONObject("droppedByCategory").getInt("NETWORK"))
    assertEquals(1, parsed.getInt("outOfSessionEvents"))
    assertEquals(9, parsed.getInt("cappedEventsCounted"))
    val health = parsed.getJSONObject("health")
    assertEquals(2, health.getInt("swallowed"))
    assertEquals(1, health.getInt("sinkErrors"))
    assertEquals("boom \"quoted\"", health.getString("firstError"))
  }

  @Test
  fun `aggregatesToJson produces deterministic valid JSON`() {
    val aggregates = Aggregates(
      categoryCounts = mapOf("CHUNK" to 253, "DECODER" to 2),
      errorCount = 8,
      chunkCount = 118,
      switchCount = 2,
      drmCount = 12,
      rebufferCount = 1,
      rebufferTotalMs = 1840L,
      droppedFrames = 14L,
      audioUnderruns = 0
    )

    val jsonStr = EventJsonWriter.aggregatesToJson(aggregates)
    val parsed = JSONObject(jsonStr)

    assertEquals(8, parsed.getInt("errorCount"))
    assertEquals(118, parsed.getInt("chunkCount"))
    assertEquals(1840L, parsed.getLong("rebufferTotalMs"))
    assertEquals(14L, parsed.getLong("droppedFrames"))
    assertEquals(253, parsed.getJSONObject("categoryCounts").getInt("CHUNK"))
    assertEquals(2, parsed.getJSONObject("categoryCounts").getInt("DECODER"))
  }

  @Test
  fun `eventToJson formats events with typed envelope and details`() {
    val event = RenderedFirstFrameV3(
      tMs = 5426L,
      wallMs = 1789068034585L,
      thread = "main",
      contentKind = ContentKind.CONTENT,
      presentationTimeUs = 1234567L
    )

    val jsonStr = EventJsonWriter.eventToJson(event)
    val parsed = JSONObject(jsonStr)

    assertEquals(5426L, parsed.getLong("tMs"))
    assertEquals(1789068034585L, parsed.getLong("wallMs"))
    assertEquals("main", parsed.getString("thread"))
    assertEquals("VIDEO", parsed.getString("category"))
    assertEquals("RenderedFirstFrame", parsed.getString("event"))
    assertEquals("CONTENT", parsed.getString("kind"))
    assertEquals(1234567L, parsed.getJSONObject("details").getLong("presentationTimeUs"))
  }

  @Test
  fun `eventToJson writes T1 load, chunk, manifest error, and track switch fields`() {
    val started = LoadStartedV3(
      tMs = 100L,
      wallMs = 1000L,
      thread = "ExoPlayer:Playback",
      contentKind = ContentKind.CONTENT,
      uriRedacted = "https://cdn.example.com/seg.m4s",
      uriHash = "abcdef123456",
      dataType = ChunkRecord.DATA_TYPE_MEDIA,
      retryCount = 2,
      httpMethod = "GET",
      byteStart = 1024L,
      byteLength = 4096L,
    )
    val startedDetails = JSONObject(EventJsonWriter.eventToJson(started)).getJSONObject("details")
    assertEquals(2, startedDetails.getInt("retryCount"))
    assertEquals("GET", startedDetails.getString("httpMethod"))
    assertEquals(1024L, startedDetails.getLong("byteStart"))
    assertEquals(4096L, startedDetails.getLong("byteLength"))
    assertEquals(false, startedDetails.getBoolean("redirected"))
    assertEquals(false, startedDetails.getBoolean("wasCanceled"))

    val completed = LoadCompletedV3(
      tMs = 150L,
      wallMs = 1050L,
      thread = "ExoPlayer:Playback",
      contentKind = ContentKind.CONTENT,
      uriRedacted = "https://edge.example.com/seg.m4s",
      uriHash = "fedcba654321",
      bytes = "4096",
      dataType = ChunkRecord.DATA_TYPE_MEDIA,
      httpMethod = "GET",
      byteStart = 1024L,
      byteLength = 4096L,
      redirected = true,
      requestedUriRedacted = "https://cdn.example.com/seg.m4s",
      requestedUriHash = "abcdef123456",
    )
    val completedDetails = JSONObject(EventJsonWriter.eventToJson(completed)).getJSONObject("details")
    assertEquals(true, completedDetails.getBoolean("redirected"))
    assertEquals("https://cdn.example.com/seg.m4s", completedDetails.getString("requestedUriRedacted"))
    assertEquals("abcdef123456", completedDetails.getString("requestedUriHash"))
    assertEquals("GET", completedDetails.getString("httpMethod"))

    val chunk = ChunkLoadedV3(
      tMs = 200L,
      wallMs = 1100L,
      thread = "ExoPlayer:Playback",
      contentKind = ContentKind.AD,
      chunkId = 3,
      dataType = ChunkRecord.DATA_TYPE_AD,
      trackType = ChunkRecord.TRACK_TYPE_UNKNOWN,
      trackFormatId = null,
      uriRedacted = "https://ads.example.com/vast.xml",
      uriHash = "112233445566",
      byteStart = 0L,
      byteLength = 512L,
      mediaStartMs = -1L,
      mediaEndMs = -1L,
      durationMs = -1L,
      requestStartMs = 180L,
      loadDurationMs = 0L,
      bytesLoaded = 0L,
      throughputKbps = 0L,
      httpStatus = 502,
      cacheHint = null,
      outcome = ChunkRecord.OUTCOME_ERROR,
      errorMessage = "Response code: 502",
      gapBeforeMs = null,
      httpMethod = "GET",
      retryCount = 1,
      redirected = true,
      finalUriRedacted = "https://ads2.example.com/vast.xml",
      finalUriHash = "665544332211",
      errorClass = "InvalidResponseCodeException",
      httpErrorType = "OPEN",
      wasCanceled = false,
    )
    val chunkDetails = JSONObject(EventJsonWriter.eventToJson(chunk)).getJSONObject("details")
    assertEquals("AD", chunkDetails.getString("dataType"))
    assertEquals(0L, chunkDetails.getLong("byteStart"))
    assertEquals(512L, chunkDetails.getLong("byteLength"))
    assertEquals(502, chunkDetails.getInt("httpStatus"))
    assertEquals("GET", chunkDetails.getString("httpMethod"))
    assertEquals(1, chunkDetails.getInt("retryCount"))
    assertEquals(true, chunkDetails.getBoolean("redirected"))
    assertEquals("https://ads2.example.com/vast.xml", chunkDetails.getString("finalUriRedacted"))
    assertEquals("InvalidResponseCodeException", chunkDetails.getString("errorClass"))
    assertEquals("OPEN", chunkDetails.getString("httpErrorType"))
    assertEquals(false, chunkDetails.getBoolean("wasCanceled"))

    val manifestErr = ManifestErrorV3(
      tMs = 250L,
      wallMs = 1150L,
      thread = "ExoPlayer:Playback",
      dataType = ChunkRecord.DATA_TYPE_MANIFEST,
      uriRedacted = "https://cdn2.example.com/live.mpd",
      uriHash = "999999999999",
      httpStatus = 503,
      errorClass = "InvalidResponseCodeException",
      errorMessage = "Response code: 503",
      httpErrorType = "OPEN",
      wasCanceled = false,
      redirected = true,
      requestedUriRedacted = "https://cdn1.example.com/live.mpd",
      requestedUriHash = "888888888888",
    )
    val errDetails = JSONObject(EventJsonWriter.eventToJson(manifestErr)).getJSONObject("details")
    assertEquals("OPEN", errDetails.getString("httpErrorType"))
    assertEquals(false, errDetails.getBoolean("wasCanceled"))
    assertEquals(true, errDetails.getBoolean("redirected"))

    val trackSwitch = TrackSwitchV3(
      tMs = 300L,
      wallMs = 1200L,
      thread = "ExoPlayer:Playback",
      trackType = 2,
      fromFormatId = "v1",
      toFormatId = "v2",
      reason = 3,
      bufferMs = 12500L,
      selectionReasonName = "ADAPTIVE",
    )
    val switchDetails = JSONObject(EventJsonWriter.eventToJson(trackSwitch)).getJSONObject("details")
    assertEquals(3, switchDetails.getInt("reason"))
    assertEquals(12500L, switchDetails.getLong("bufferMs"))
    assertEquals("ADAPTIVE", switchDetails.getString("selectionReasonName"))
  }

  @Test
  fun `eventToJson writes AdTagRequestedV3 according to shared contract`() {
    val adTag = AdTagRequestedV3(
      tMs = 400L,
      wallMs = 1300L,
      thread = "main",
      contentKind = ContentKind.CONTENT,
      tagKind = AdTagRequestedV3.KIND_VAST_OR_VMAP,
      source = AdTagRequestedV3.SOURCE_MEDIA_ITEM,
      uriRedacted = "https://pubads.g.doubleclick.net/gampad/ads",
      uriHash = "0123456789ab",
      uriRaw = "https://pubads.g.doubleclick.net/gampad/ads?cust_params=SECRET",
      adsId = "ads-123",
    )

    val redactedObj = JSONObject(EventJsonWriter.eventToJson(adTag, includeRaw = false))
    assertEquals("ADS", redactedObj.getString("category"))
    assertEquals("TagRequested", redactedObj.getString("event"))
    val redactedDetails = redactedObj.getJSONObject("details")
    assertEquals("vast_or_vmap", redactedDetails.getString("kind"))
    assertEquals("media_item", redactedDetails.getString("source"))
    assertEquals("https://pubads.g.doubleclick.net/gampad/ads", redactedDetails.getString("uriRedacted"))
    assertEquals("0123456789ab", redactedDetails.getString("uriHash"))
    assertEquals("ads-123", redactedDetails.getString("adsId"))
    assertEquals(false, redactedDetails.has("uriRaw"))

    val rawDetails = JSONObject(EventJsonWriter.eventToJson(adTag, includeRaw = true)).getJSONObject("details")
    assertEquals("https://pubads.g.doubleclick.net/gampad/ads?cust_params=SECRET", rawDetails.getString("uriRaw"))
  }
}
