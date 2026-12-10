package com.exoplayerprofiler.internal

import androidx.media3.common.C
import androidx.media3.common.PlaybackException
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.HttpDataSource
import com.exoplayerprofiler.internal.model.AdTagRequestedV3
import com.exoplayerprofiler.internal.model.ChunkRecord
import com.exoplayerprofiler.internal.model.ContentKind
import com.exoplayerprofiler.internal.redact.Redactor
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

class LoadEventMapperTest {

    @Test
    fun `mapDataType classifies ad and time sync and standard media3 types`() {
        assertEquals(ChunkRecord.DATA_TYPE_MANIFEST, LoadEventMapper.mapDataType(C.DATA_TYPE_MANIFEST))
        assertEquals(ChunkRecord.DATA_TYPE_MEDIA, LoadEventMapper.mapDataType(C.DATA_TYPE_MEDIA))
        assertEquals(ChunkRecord.DATA_TYPE_INIT, LoadEventMapper.mapDataType(C.DATA_TYPE_MEDIA_INITIALIZATION))
        assertEquals(ChunkRecord.DATA_TYPE_DRM, LoadEventMapper.mapDataType(C.DATA_TYPE_DRM))
        assertEquals(ChunkRecord.DATA_TYPE_TIME_SYNC, LoadEventMapper.mapDataType(C.DATA_TYPE_TIME_SYNCHRONIZATION))
        assertEquals(ChunkRecord.DATA_TYPE_AD, LoadEventMapper.mapDataType(C.DATA_TYPE_AD))
        assertEquals(ChunkRecord.DATA_TYPE_OTHER, LoadEventMapper.mapDataType(C.DATA_TYPE_UNKNOWN))
        assertEquals(ChunkRecord.DATA_TYPE_OTHER, LoadEventMapper.mapDataType(9999))
    }

    @Test
    fun `mapHttpMethod maps GET POST HEAD and unknown`() {
        assertEquals("GET", LoadEventMapper.mapHttpMethod(DataSpec.HTTP_METHOD_GET))
        assertEquals("POST", LoadEventMapper.mapHttpMethod(DataSpec.HTTP_METHOD_POST))
        assertEquals("HEAD", LoadEventMapper.mapHttpMethod(DataSpec.HTTP_METHOD_HEAD))
        assertEquals("UNKNOWN", LoadEventMapper.mapHttpMethod(999))
    }

    @Test
    fun `isUserCancel ignores wasCanceled for DATA_TYPE_AD`() {
        assertFalse(LoadEventMapper.isUserCancel(C.DATA_TYPE_AD, wasCanceled = true))
        assertFalse(LoadEventMapper.isUserCancel(C.DATA_TYPE_AD, wasCanceled = false))
        assertTrue(LoadEventMapper.isUserCancel(C.DATA_TYPE_MEDIA, wasCanceled = true))
        assertTrue(LoadEventMapper.isUserCancel(C.DATA_TYPE_MANIFEST, wasCanceled = true))
        assertFalse(LoadEventMapper.isUserCancel(C.DATA_TYPE_MEDIA, wasCanceled = false))
    }

    @Test
    fun `extractHttpFailureInfo reads InvalidResponseCodeException without reflection`() {
        val error = TestHttpExceptions.invalidResponseCode(
            503,
            "Service Unavailable",
            mapOf("X-Cache" to listOf("Miss")),
        )

        val info = LoadEventMapper.extractHttpFailureInfo(error)
        assertEquals(503, info.httpStatus)
        assertEquals("InvalidResponseCodeException", info.errorClass)
        assertEquals("OPEN", info.httpErrorType)
        assertTrue(info.errorMessage.contains("503"))
    }

    @Test
    fun `extractHttpFailureInfo reads HttpDataSourceException type and header status fallback`() {
        val readError = TestHttpExceptions.httpException(
            "read timeout on https://cdn.example.com/seg.m4s?token=SECRET",
            PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_TIMEOUT,
            HttpDataSource.HttpDataSourceException.TYPE_READ,
        )

        val info = LoadEventMapper.extractHttpFailureInfo(
            readError,
            mapOf("_status" to listOf("504")),
        )
        assertEquals(504, info.httpStatus)
        assertEquals("HttpDataSourceException", info.errorClass)
        assertEquals("READ", info.httpErrorType)
        assertFalse(info.errorMessage.contains("SECRET"))

        val closeError = TestHttpExceptions.httpException(
            "close error",
            PlaybackException.ERROR_CODE_IO_UNSPECIFIED,
            HttpDataSource.HttpDataSourceException.TYPE_CLOSE,
        )
        assertEquals("CLOSE", LoadEventMapper.extractHttpFailureInfo(closeError).httpErrorType)
    }

    @Test
    fun `extractHttpFailureInfo handles generic IOException`() {
        val error = IOException("Connection reset")
        val info = LoadEventMapper.extractHttpFailureInfo(error)
        assertEquals(-1, info.httpStatus)
        assertEquals("IOException", info.errorClass)
        assertNull(info.httpErrorType)
        assertEquals("Connection reset", info.errorMessage)
    }

    @Test
    fun `redactResponseHeaders joins multi-value headers and keeps only allow-listed keys`() {
        val headers = mapOf(
            "X-Cache" to listOf("Miss from cloudfront", "Hit from edge"),
            "Set-Cookie" to listOf("session=SECRET1", "auth=SECRET2"),
            "Authorization" to listOf("Bearer SECRET3"),
            "Content-Type" to listOf("application/dash+xml"),
            "Age" to listOf("42"),
            "Empty" to emptyList(),
        )

        val redacted = LoadEventMapper.redactResponseHeaders(headers)
        assertEquals("Miss from cloudfront, Hit from edge", redacted["X-Cache"])
        assertEquals("application/dash+xml", redacted["Content-Type"])
        assertEquals("42", redacted["Age"])
        assertFalse(redacted.containsKey("Set-Cookie"))
        assertFalse(redacted.containsKey("Authorization"))
        assertFalse(redacted.containsKey("Empty"))
    }

    @Test
    fun `classifyUriRedirect detects redirect and redacts both requested and final URIs`() {
        val redirect = LoadEventMapper.classifyUriRedirect(
            requestedUri = "https://origin.example.com/live/master.m3u8?token=SECRET1",
            finalUri = "https://edge.example.com/live/master.m3u8?token=SECRET2",
            isDrm = false,
        )
        assertTrue(redirect.redirected)
        assertEquals("https://origin.example.com/live/master.m3u8", redirect.requestedUriRedacted)
        assertEquals("https://edge.example.com/live/master.m3u8", redirect.finalUriRedacted)
        assertFalse(redirect.requestedUriRedacted.contains("SECRET1"))
        assertFalse(redirect.finalUriRedacted.contains("SECRET2"))

        val same = LoadEventMapper.classifyUriRedirect(
            requestedUri = "https://cdn.example.com/seg.m4s?token=SECRET",
            finalUri = "https://cdn.example.com/seg.m4s?token=SECRET",
            isDrm = false,
        )
        assertFalse(same.redirected)

        val drmRedirect = LoadEventMapper.classifyUriRedirect(
            requestedUri = "https://drm.example.com/license?token=SECRET1",
            finalUri = "https://drm2.example.com/license?token=SECRET2",
            isDrm = true,
        )
        assertTrue(drmRedirect.redirected)
        assertEquals("<drm-license-url>", drmRedirect.requestedUriRedacted)
        assertEquals("<drm-license-url>", drmRedirect.finalUriRedacted)
    }

    @Test
    fun `mapSelectionReason and mapBufferedDurationMs map Media3 ABR values`() {
        assertEquals("UNKNOWN", LoadEventMapper.mapSelectionReason(C.SELECTION_REASON_UNKNOWN))
        assertEquals("INITIAL", LoadEventMapper.mapSelectionReason(C.SELECTION_REASON_INITIAL))
        assertEquals("MANUAL", LoadEventMapper.mapSelectionReason(C.SELECTION_REASON_MANUAL))
        assertEquals("ADAPTIVE", LoadEventMapper.mapSelectionReason(C.SELECTION_REASON_ADAPTIVE))
        assertEquals("TRICK_PLAY", LoadEventMapper.mapSelectionReason(C.SELECTION_REASON_TRICK_PLAY))
        assertEquals("CUSTOM", LoadEventMapper.mapSelectionReason(C.SELECTION_REASON_CUSTOM_BASE + 1))

        assertEquals(0L, LoadEventMapper.mapBufferedDurationMs(C.TIME_UNSET))
        assertEquals(0L, LoadEventMapper.mapBufferedDurationMs(-50L))
        assertEquals(4250L, LoadEventMapper.mapBufferedDurationMs(4250L))
    }

    @Test
    fun `classifyAdTagKind classifies http https ssai and unknown`() {
        assertEquals(AdTagRequestedV3.KIND_VAST_OR_VMAP, LoadEventMapper.classifyAdTagKind("https://pubads.g.doubleclick.net/gampad/ads"))
        assertEquals(AdTagRequestedV3.KIND_VAST_OR_VMAP, LoadEventMapper.classifyAdTagKind("http://ads.example.com/vmap.xml"))
        assertEquals(AdTagRequestedV3.KIND_DAI_SSAI, LoadEventMapper.classifyAdTagKind("ssai://dai.google.com/linear/hls/master.m3u8?assetKey=k"))
        assertEquals(AdTagRequestedV3.KIND_UNKNOWN, LoadEventMapper.classifyAdTagKind("custom://ad/tag"))
        assertEquals(AdTagRequestedV3.KIND_UNKNOWN, LoadEventMapper.classifyAdTagKind(null))
    }

    @Test
    fun `extractAdTagCandidate skips empty timeline placeholder window and null ad config`() {
        assertNull(LoadEventMapper.extractAdTagCandidate(isEmptyTimeline = true, isPlaceholder = false, adTagUri = "https://ads.example.com/vast", adsId = "id1"))
        assertNull(LoadEventMapper.extractAdTagCandidate(isEmptyTimeline = false, isPlaceholder = true, adTagUri = "https://ads.example.com/vast", adsId = "id1"))
        assertNull(LoadEventMapper.extractAdTagCandidate(isEmptyTimeline = false, isPlaceholder = false, adTagUri = null, adsId = "id1"))
        assertNull(LoadEventMapper.extractAdTagCandidate(isEmptyTimeline = false, isPlaceholder = false, adTagUri = "  ", adsId = "id1"))

        val candidate = LoadEventMapper.extractAdTagCandidate(
            isEmptyTimeline = false,
            isPlaceholder = false,
            adTagUri = "https://ads.example.com/vast?sz=640x480",
            adsId = "ad-id-1",
        )
        assertEquals("https://ads.example.com/vast?sz=640x480", candidate?.rawUri)
        assertEquals("ad-id-1", candidate?.adsId)
    }

    @Test
    fun `buildAdTagRequested handles redaction ssai secret stripping and session deduplication`() {
        val seen = mutableSetOf<String>()
        val rawVast = "https://pubads.g.doubleclick.net/gampad/ads?iu=/123&cust_params=SECRET"
        val redactedOnly = LoadEventMapper.buildAdTagRequested(
            tMs = 100L,
            wallMs = 2000L,
            thread = "main",
            contentKind = ContentKind.CONTENT,
            rawUri = rawVast,
            source = AdTagRequestedV3.SOURCE_MEDIA_ITEM,
            adsId = "ads-1",
            includeRawUri = false,
            seenUriHashes = seen,
        )!!
        assertEquals("ADS", redactedOnly.category)
        assertEquals("TagRequested", redactedOnly.event)
        assertEquals(AdTagRequestedV3.KIND_VAST_OR_VMAP, redactedOnly.tagKind)
        assertEquals(AdTagRequestedV3.SOURCE_MEDIA_ITEM, redactedOnly.source)
        assertEquals("https://pubads.g.doubleclick.net/gampad/ads", redactedOnly.uriRedacted)
        assertEquals(Redactor.hashUri(rawVast), redactedOnly.uriHash)
        assertNull(redactedOnly.uriRaw)
        assertEquals("ads-1", redactedOnly.adsId)

        // Same URI hash in the same session is deduplicated
        assertNull(
            LoadEventMapper.buildAdTagRequested(
                tMs = 150L,
                wallMs = 2050L,
                thread = "main",
                contentKind = ContentKind.CONTENT,
                rawUri = rawVast,
                source = AdTagRequestedV3.SOURCE_AD_LOAD_ERROR,
                adsId = null,
                includeRawUri = true,
                seenUriHashes = seen,
            )
        )

        // ssai:// URI strips secrets even when includeRawUri = true
        val rawSsai = "ssai://dai.google.com/linear/hls/master.m3u8?assetKey=ak&authToken=SECRET_TOKEN&apiKey=SECRET_KEY&manifestSuffix=SECRET_SFX&adTagParameters=SECRET_PARAMS&streamActivityMonitorId=SECRET_MON&format=hls"
        val ssaiEvent = LoadEventMapper.buildAdTagRequested(
            tMs = 200L,
            wallMs = 2100L,
            thread = "main",
            contentKind = ContentKind.CONTENT,
            rawUri = rawSsai,
            source = AdTagRequestedV3.SOURCE_AD_LOAD_ERROR,
            adsId = null,
            includeRawUri = true,
            seenUriHashes = seen,
        )!!
        assertEquals(AdTagRequestedV3.KIND_DAI_SSAI, ssaiEvent.tagKind)
        assertEquals(AdTagRequestedV3.SOURCE_AD_LOAD_ERROR, ssaiEvent.source)
        assertEquals("ssai://dai.google.com/linear/hls/master.m3u8", ssaiEvent.uriRedacted)
        assertEquals(Redactor.hashUri(rawSsai), ssaiEvent.uriHash)
        assertEquals("ssai://dai.google.com/linear/hls/master.m3u8?assetKey=ak&format=hls", ssaiEvent.uriRaw)
        assertNull(ssaiEvent.adsId)
    }

    @Test
    fun `adTagFromAdsId reads the tag from the content and tag pair and ignores other values`() {
        assertEquals(
            "https://pubads.g.doubleclick.net/gampad/ads?iu=x&sz=640x480",
            LoadEventMapper.adTagFromAdsId(Pair("https://storage.example.com/content.mpd", "https://pubads.g.doubleclick.net/gampad/ads?iu=x&sz=640x480")),
        )
        assertNull(LoadEventMapper.adTagFromAdsId(Pair("https://storage.example.com/content.mpd", "")))
        assertNull(LoadEventMapper.adTagFromAdsId(Pair("https://storage.example.com/content.mpd", null)))
        assertNull(LoadEventMapper.adTagFromAdsId("ad-id-string"))
        assertNull(LoadEventMapper.adTagFromAdsId(null))
    }
}
