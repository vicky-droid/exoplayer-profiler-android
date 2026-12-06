package com.exoplayerprofiler.internal.json

import com.exoplayerprofiler.internal.model.AdTagRequestedV3
import com.exoplayerprofiler.internal.model.ChunkLoadedV3
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** R11: the raw URI must never reach a redacted sink, and only reaches raw sinks when asked. */
class RawUriExclusionTest {

    private val event = ChunkLoadedV3(
        tMs = 1L, wallMs = 2L, thread = "main", contentKind = "CONTENT",
        chunkId = 1, dataType = "MEDIA", trackType = "VIDEO", trackFormatId = "5",
        uriRedacted = "https://cdn.example.com/<id>/seg.m4s", uriHash = "0123456789ab",
        byteStart = 0, byteLength = -1, mediaStartMs = 0, mediaEndMs = 2000, durationMs = 2000,
        requestStartMs = 10, loadDurationMs = 20, bytesLoaded = 100, throughputKbps = 40,
        httpStatus = 200, cacheHint = null, outcome = "COMPLETED", errorMessage = null,
        gapBeforeMs = null,
        uriRaw = "https://cdn.example.com/abc/seg.m4s?token=SECRET",
    )

    @Test
    fun `redacted output never contains the raw uri or its token`() {
        val json = EventJsonWriter.eventToJson(event)
        assertFalse(json.contains("uriRaw"))
        assertFalse(json.contains("SECRET"))
    }

    @Test
    fun `raw output includes the raw uri only when requested`() {
        val json = EventJsonWriter.eventToJson(event, includeRaw = true)
        assertTrue(json.contains("\"uriRaw\""))
        assertTrue(json.contains("token=SECRET"))
    }

    @Test
    fun `ad tag redacted output never contains uriRaw or secrets`() {
        val adTag = AdTagRequestedV3(
            tMs = 1L,
            wallMs = 2L,
            thread = "main",
            contentKind = "CONTENT",
            tagKind = AdTagRequestedV3.KIND_VAST_OR_VMAP,
            source = AdTagRequestedV3.SOURCE_MEDIA_ITEM,
            uriRedacted = "https://ads.example.com/vmap.xml",
            uriHash = "0123456789ab",
            uriRaw = "https://ads.example.com/vmap.xml?ppid=SECRET",
            adsId = null,
        )
        val redacted = EventJsonWriter.eventToJson(adTag, includeRaw = false)
        assertFalse(redacted.contains("uriRaw"))
        assertFalse(redacted.contains("SECRET"))
    }

    @Test
    fun `ssai ad tag never writes secret query params even when includeRaw is true`() {
        val ssaiEvent = AdTagRequestedV3(
            tMs = 1L,
            wallMs = 2L,
            thread = "main",
            contentKind = "CONTENT",
            tagKind = AdTagRequestedV3.KIND_DAI_SSAI,
            source = AdTagRequestedV3.SOURCE_MEDIA_ITEM,
            uriRedacted = "ssai://dai.google.com/linear/hls/master.m3u8",
            uriHash = "0123456789ab",
            uriRaw = "ssai://dai.google.com/linear/hls/master.m3u8" +
                "?assetKey=ak1&contentSourceId=cs1&videoId=v1&format=hls&networkCode=42" +
                "&apiKey=SECRET1&authToken=SECRET2&manifestSuffix=SECRET3" +
                "&adTagParameters=SECRET4&streamActivityMonitorId=SECRET5",
            adsId = null,
        )
        val rawJson = EventJsonWriter.eventToJson(ssaiEvent, includeRaw = true)
        assertTrue(rawJson.contains("assetKey=ak1"))
        assertTrue(rawJson.contains("contentSourceId=cs1"))
        assertTrue(rawJson.contains("videoId=v1"))
        assertTrue(rawJson.contains("format=hls"))
        assertTrue(rawJson.contains("networkCode=42"))
        assertFalse(rawJson.contains("apiKey"))
        assertFalse(rawJson.contains("authToken"))
        assertFalse(rawJson.contains("manifestSuffix"))
        assertFalse(rawJson.contains("adTagParameters"))
        assertFalse(rawJson.contains("streamActivityMonitorId"))
        assertFalse(rawJson.contains("SECRET"))
    }
}
