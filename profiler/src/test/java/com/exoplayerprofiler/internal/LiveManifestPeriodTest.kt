package com.exoplayerprofiler.internal

import com.exoplayerprofiler.internal.json.EventJsonWriter
import com.exoplayerprofiler.internal.model.ManifestErrorV3
import com.exoplayerprofiler.internal.model.ManifestRefreshV3
import com.exoplayerprofiler.internal.model.PeriodTransitionV3
import com.exoplayerprofiler.internal.model.SchemaV3Event
import com.exoplayerprofiler.internal.writer.BoundedEventQueue
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class LiveManifestPeriodTest {

  @Test
  fun testLiveManifestAndPeriodSerialization() {
    val queue = BoundedEventQueue(100)

    val refreshEvent = ManifestRefreshV3(
      tMs = 1000L,
      wallMs = 1700000000000L,
      thread = "main",
      periodCount = 3,
      liveWindowStartMs = 0L,
      liveWindowEndMs = 60000L,
      minimumUpdatePeriodMs = 5000L,
      timeShiftBufferDepthMs = 300000L,
      isLive = true,
      manifestType = "DASH"
    )
    queue.offer(refreshEvent)

    val transitionEvent = PeriodTransitionV3(
      tMs = 1500L,
      wallMs = 1700000000500L,
      thread = "main",
      periodId = "period_1",
      periodIndex = 1,
      periodStartMs = 30000L,
      previousPeriodEndMs = 30000L,
      discontinuityReason = 0
    )
    queue.offer(transitionEvent)

    val errorEvent = ManifestErrorV3(
      tMs = 2000L,
      wallMs = 1700000001000L,
      thread = "main",
      dataType = "MANIFEST",
      uriRedacted = "https://example.com/manifest.mpd",
      uriHash = "hash123",
      httpStatus = 404,
      errorClass = "HttpDataSourceException",
      errorMessage = "404 Not Found"
    )
    queue.offer(errorEvent)

    val buffer = mutableListOf<Any>()
    queue.drainAll(buffer)
    assertEquals(3, buffer.size)

    val r = buffer[0] as ManifestRefreshV3
    assertEquals("MANIFEST", r.category)
    assertEquals("Refresh", r.event)
    assertEquals(3, r.periodCount)
    assertEquals(0L, r.liveWindowStartMs)
    assertEquals(60000L, r.liveWindowEndMs)
    assertEquals(5000L, r.minimumUpdatePeriodMs)
    assertEquals(300000L, r.timeShiftBufferDepthMs)
    assertTrue(r.isLive)
    assertEquals("DASH", r.manifestType)

    val rJson = EventJsonWriter.eventToJson(r)
    assertTrue(rJson.contains("\"category\":\"MANIFEST\""))
    assertTrue(rJson.contains("\"event\":\"Refresh\""))
    assertTrue(rJson.contains("\"periodCount\":3"))
    assertTrue(rJson.contains("\"isLive\":true"))
    assertTrue(rJson.contains("\"manifestType\":\"DASH\""))

    val t = buffer[1] as PeriodTransitionV3
    assertEquals("TIMELINE", t.category)
    assertEquals("PeriodTransition", t.event)
    assertEquals("period_1", t.periodId)
    assertEquals(1, t.periodIndex)
    assertEquals(30000L, t.periodStartMs)
    assertEquals(30000L, t.previousPeriodEndMs)
    assertEquals(0, t.discontinuityReason)

    val tJson = EventJsonWriter.eventToJson(t)
    assertTrue(tJson.contains("\"category\":\"TIMELINE\""))
    assertTrue(tJson.contains("\"event\":\"PeriodTransition\""))
    assertTrue(tJson.contains("\"periodId\":\"period_1\""))
    assertTrue(tJson.contains("\"periodIndex\":1"))
    assertTrue(tJson.contains("\"discontinuityReason\":0"))

    val e = buffer[2] as ManifestErrorV3
    assertEquals("ERROR", e.category)
    assertEquals("ManifestError", e.event)
    assertEquals(404, e.httpStatus)
    assertEquals("https://example.com/manifest.mpd", e.uriRedacted)
    assertEquals("HttpDataSourceException", e.errorClass)

    val eJson = EventJsonWriter.eventToJson(e)
    assertTrue(eJson.contains("\"category\":\"ERROR\""))
    assertTrue(eJson.contains("\"event\":\"ManifestError\""))
    assertTrue(eJson.contains("\"httpStatus\":404"))
    assertTrue(eJson.contains("\"uriRedacted\":\"https://example.com/manifest.mpd\""))
  }

  @Test
  fun testManifestErrorRedactionQueryTokenRemoval() {
    val rawUri = "https://cdn.example.com/live/manifest.mpd?token=secret123&auth=abc"
    val redacted = rawUri.split("?").first()

    val errorEvent = ManifestErrorV3(
      tMs = 1000L,
      wallMs = 1700000000000L,
      thread = "main",
      dataType = "MANIFEST",
      uriRedacted = redacted,
      uriHash = "dummyhash",
      httpStatus = 503,
      errorClass = "HttpDataSourceException",
      errorMessage = "Server error"
    )

    assertEquals("https://cdn.example.com/live/manifest.mpd", errorEvent.uriRedacted)
    assertEquals(false, errorEvent.uriRedacted.contains("token"))

    val json = EventJsonWriter.eventToJson(errorEvent)
    assertTrue(json.contains("\"uriRedacted\":\"https://cdn.example.com/live/manifest.mpd\""))
  }
}
