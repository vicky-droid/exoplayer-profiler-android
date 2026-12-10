package com.exoplayerprofiler.internal

import androidx.media3.common.C
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.HttpDataSource
import com.exoplayerprofiler.internal.model.AdTagRequestedV3
import com.exoplayerprofiler.internal.model.ChunkRecord
import com.exoplayerprofiler.internal.redact.Redactor
import java.io.IOException

/**
 * Pure mapping helpers for Media3 load, error, redirect, header and ABR callbacks.
 *
 * All functions take primitive values, standard collections, or Media3 exceptions/constants so they
 * can be unit-tested on the JVM without Robolectric or real [android.net.Uri] instances.
 */
@UnstableApi
internal object LoadEventMapper {

    internal data class HttpFailureInfo(
        val httpStatus: Int,
        val errorClass: String,
        val httpErrorType: String?,
        val errorMessage: String,
    )

    internal data class UriRedirectInfo(
        val redirected: Boolean,
        val requestedUriRedacted: String,
        val requestedUriHash: String,
        val finalUriRedacted: String,
        val finalUriHash: String,
    )

    fun mapDataType(dataType: Int): String = when (dataType) {
        C.DATA_TYPE_MANIFEST -> ChunkRecord.DATA_TYPE_MANIFEST
        C.DATA_TYPE_MEDIA -> ChunkRecord.DATA_TYPE_MEDIA
        C.DATA_TYPE_MEDIA_INITIALIZATION -> ChunkRecord.DATA_TYPE_INIT
        C.DATA_TYPE_DRM -> ChunkRecord.DATA_TYPE_DRM
        C.DATA_TYPE_TIME_SYNCHRONIZATION -> ChunkRecord.DATA_TYPE_TIME_SYNC
        C.DATA_TYPE_AD -> ChunkRecord.DATA_TYPE_AD
        else -> ChunkRecord.DATA_TYPE_OTHER
    }

    fun mapHttpMethod(httpMethod: Int): String = when (httpMethod) {
        DataSpec.HTTP_METHOD_GET -> "GET"
        DataSpec.HTTP_METHOD_POST -> "POST"
        DataSpec.HTTP_METHOD_HEAD -> "HEAD"
        else -> "UNKNOWN"
    }

    /**
     * AdsMediaSource reports ad tag/VAST load errors via `onLoadError` with `DATA_TYPE_AD` and
     * `wasCanceled = true`. That is an ad load failure, not a user cancel.
     */
    fun isUserCancel(dataType: Int, wasCanceled: Boolean): Boolean =
        wasCanceled && dataType != C.DATA_TYPE_AD

    fun extractHttpFailureInfo(
        error: IOException,
        responseHeaders: Map<String, List<String>> = emptyMap(),
    ): HttpFailureInfo {
        val invalidResponse = (error as? HttpDataSource.InvalidResponseCodeException)
            ?: (error.cause as? HttpDataSource.InvalidResponseCodeException)
        val httpException = (error as? HttpDataSource.HttpDataSourceException)
            ?: (error.cause as? HttpDataSource.HttpDataSourceException)

        var httpStatus = invalidResponse?.responseCode ?: -1
        val headersToInspect = if (responseHeaders.isNotEmpty()) {
            responseHeaders
        } else {
            invalidResponse?.headerFields ?: emptyMap()
        }
        if (httpStatus == -1 && headersToInspect.isNotEmpty()) {
            val statusHeader = headersToInspect["_status"]?.firstOrNull()
                ?: headersToInspect[":status"]?.firstOrNull()
            httpStatus = statusHeader?.toIntOrNull() ?: -1
        }

        val httpErrorType = if (httpException == null) {
            null
        } else {
            when (httpException.type) {
                HttpDataSource.HttpDataSourceException.TYPE_OPEN -> "OPEN"
                HttpDataSource.HttpDataSourceException.TYPE_READ -> "READ"
                HttpDataSource.HttpDataSourceException.TYPE_CLOSE -> "CLOSE"
                else -> "UNKNOWN"
            }
        }

        return HttpFailureInfo(
            httpStatus = httpStatus,
            errorClass = error.javaClass.simpleName,
            httpErrorType = httpErrorType,
            errorMessage = Redactor.redactErrorMessage(error.message),
        )
    }

    fun redactResponseHeaders(responseHeaders: Map<String, List<String>>?): Map<String, String> {
        if (responseHeaders.isNullOrEmpty()) return emptyMap()
        val joined = LinkedHashMap<String, String>()
        for ((k, vList) in responseHeaders) {
            val nonEmpty = vList.filter { it.isNotEmpty() }
            if (nonEmpty.isNotEmpty()) {
                joined[k] = nonEmpty.joinToString(", ")
            }
        }
        return Redactor.redactHeaders(joined)
    }

    fun classifyUriRedirect(
        requestedUri: String?,
        finalUri: String?,
        isDrm: Boolean,
    ): UriRedirectInfo {
        val req = requestedUri ?: ""
        val fin = finalUri ?: ""
        val effectiveReq = req.ifEmpty { fin }
        val effectiveFin = fin.ifEmpty { req }
        val redirected = req.isNotEmpty() && fin.isNotEmpty() && req != fin
        val reqRedacted = if (isDrm) Redactor.redactDrmUrl(effectiveReq) else Redactor.redactUri(effectiveReq)
        val finRedacted = if (isDrm) Redactor.redactDrmUrl(effectiveFin) else Redactor.redactUri(effectiveFin)
        return UriRedirectInfo(
            redirected = redirected,
            requestedUriRedacted = reqRedacted,
            requestedUriHash = Redactor.hashUri(effectiveReq),
            finalUriRedacted = finRedacted,
            finalUriHash = Redactor.hashUri(effectiveFin),
        )
    }

    fun mapSelectionReason(reason: Int): String = when {
        reason == C.SELECTION_REASON_UNKNOWN -> "UNKNOWN"
        reason == C.SELECTION_REASON_INITIAL -> "INITIAL"
        reason == C.SELECTION_REASON_MANUAL -> "MANUAL"
        reason == C.SELECTION_REASON_ADAPTIVE -> "ADAPTIVE"
        reason == C.SELECTION_REASON_TRICK_PLAY -> "TRICK_PLAY"
        reason >= C.SELECTION_REASON_CUSTOM_BASE -> "CUSTOM"
        else -> "UNKNOWN"
    }

    fun mapBufferedDurationMs(totalBufferedDurationMs: Long): Long =
        if (totalBufferedDurationMs == C.TIME_UNSET || totalBufferedDurationMs < 0L) 0L else totalBufferedDurationMs

    internal data class AdTagCandidate(
        val rawUri: String,
        val adsId: String?,
    )

    fun classifyAdTagKind(uri: String?): String {
        val trimmed = uri?.trim().orEmpty()
        val schemeIdx = trimmed.indexOf("://")
        val scheme = if (schemeIdx > 0) trimmed.substring(0, schemeIdx).lowercase() else ""
        return when (scheme) {
            "http", "https" -> AdTagRequestedV3.KIND_VAST_OR_VMAP
            "ssai" -> AdTagRequestedV3.KIND_DAI_SSAI
            else -> AdTagRequestedV3.KIND_UNKNOWN
        }
    }

    /**
     * Reads the ad tag from an AdsMediaSource adsId. The player-composed path (FL IMA) stores
     * Pair(contentUrl, adTagUri) there instead of MediaItem.AdsConfiguration. The content URL is
     * never used. Returns null when the value is not that pair or the tag is blank.
     */
    fun adTagFromAdsId(adsId: Any?): String? {
        val pair = adsId as? Pair<*, *> ?: return null
        return pair.second?.toString()?.takeIf { it.isNotBlank() }
    }

    fun extractAdTagCandidate(
        isEmptyTimeline: Boolean,
        isPlaceholder: Boolean,
        adTagUri: String?,
        adsId: String?,
    ): AdTagCandidate? {
        if (isEmptyTimeline || isPlaceholder || adTagUri.isNullOrBlank()) return null
        return AdTagCandidate(rawUri = adTagUri, adsId = adsId)
    }

    fun buildAdTagRequested(
        tMs: Long,
        wallMs: Long,
        thread: String,
        contentKind: String,
        rawUri: String?,
        source: String,
        adsId: String?,
        includeRawUri: Boolean,
        seenUriHashes: MutableSet<String>? = null,
    ): AdTagRequestedV3? {
        if (rawUri.isNullOrBlank()) return null
        val uriHash = Redactor.hashUri(rawUri)
        if (uriHash.isEmpty()) return null
        if (seenUriHashes != null && !seenUriHashes.add(uriHash)) return null
        val tagKind = classifyAdTagKind(rawUri)
        val uriRedacted = Redactor.redactUri(rawUri)
        val uriRaw = when {
            !includeRawUri -> null
            tagKind == AdTagRequestedV3.KIND_DAI_SSAI -> Redactor.sanitizeSsaiUri(rawUri)
            else -> rawUri
        }
        return AdTagRequestedV3(
            tMs = tMs,
            wallMs = wallMs,
            thread = thread,
            contentKind = contentKind,
            tagKind = tagKind,
            source = source,
            uriRedacted = uriRedacted,
            uriHash = uriHash,
            uriRaw = uriRaw,
            adsId = adsId,
        )
    }
}
