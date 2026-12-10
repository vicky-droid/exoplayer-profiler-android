package com.exoplayerprofiler

import android.content.Context
import android.util.Log
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit

/**
 * Uploads each completed session JSON to [uploadUrl] with an HTTP POST.
 *
 * Register through [ProfilerConfig.uploadUrl] and [ProfilerConfig.uploadHeaders] (the usual route),
 * or with [ExoPlayerProfiler.addSink] for full control.
 *
 * - Body is the session JSON, `Content-Type: application/json`.
 * - Idempotency header `X-Profiler-Session` carries the session id.
 * - Staged in `filesDir/playback_profiler/` before sending, so a session survives a process death.
 * - Retries with backoff (2 s, 4 s, 8 s, 16 s, 32 s). HTTP 408, 429 and 5xx are retried; other 4xx
 *   are permanent and dropped.
 * - Upload markers left from an earlier run are retried when the sink is created.
 *
 * Uploads run on a private background thread, never on the profiler writer thread.
 */
public class HttpUploadSink internal constructor(
    private val uploadUrl: String,
    private val uploadHeaders: Map<String, String>,
    private val profilerDir: File,
    private val retryExecutor: ScheduledExecutorService,
) : ProfilerSink {

    /**
     * @param uploadUrl endpoint that accepts the POST. Must start with `http://` or `https://`.
     * @param uploadHeaders extra request headers, for example an authorization header.
     * @throws IllegalArgumentException when [uploadUrl] has another scheme.
     */
    public constructor(
        uploadUrl: String,
        context: Context,
        uploadHeaders: Map<String, String> = emptyMap(),
    ) : this(
        uploadUrl,
        uploadHeaders,
        File(context.applicationContext.filesDir, "playback_profiler"),
        Executors.newSingleThreadScheduledExecutor(),
    )

    init {
        require(uploadUrl.startsWith("http://") || uploadUrl.startsWith("https://")) {
            "uploadUrl must start with http:// or https://"
        }
        retryPendingUploads()
    }

    override fun onEvent(eventJson: String) {
        // Upload happens once the session ends.
    }

    override fun onSessionEnded(sessionId: String, sessionJson: String) {
        val baseName = "upload_$sessionId"
        val jsonFile = File(profilerDir, "$baseName.json")
        val pendingFile = File(profilerDir, "$baseName.pending")
        try {
            profilerDir.mkdirs()
            jsonFile.writeText(sessionJson)
            pendingFile.writeText(sessionId)
        } catch (e: Exception) {
            Log.w(TAG, "Failed to stage upload: ${e.message}")
            return
        }
        uploadWithRetry(sessionId, sessionJson, pendingFile, attempt = 1, maxAttempts = 5)
    }

    /** Stops the retry thread. Markers still on disk are sent by the next sink. */
    public fun close() {
        try {
            retryExecutor.shutdown()
        } catch (_: Exception) {
        }
    }

    private fun retryPendingUploads() {
        retryExecutor.execute {
            try {
                val markers = profilerDir.listFiles { f -> f.name.endsWith(".pending") }
                    ?.sortedBy { it.lastModified() }
                    ?.take(5)
                    ?: return@execute
                for (marker in markers) {
                    val baseName = marker.name.removeSuffix(".pending")
                    val jsonFile = File(profilerDir, "$baseName.json")
                    if (!jsonFile.exists()) {
                        marker.delete()
                        continue
                    }
                    val sessionId = marker.readText().trim().ifEmpty { baseName.removePrefix("upload_") }
                    uploadWithRetry(sessionId, jsonFile.readText(), marker, attempt = 1, maxAttempts = 3)
                }
            } catch (e: Exception) {
                Log.w(TAG, "Error during pending upload retry: ${e.message}")
            }
        }
    }

    private fun uploadWithRetry(
        sessionId: String,
        json: String,
        marker: File,
        attempt: Int,
        maxAttempts: Int,
    ) {
        retryExecutor.execute {
            val code: Int? = try {
                post(sessionId, json)
            } catch (e: Exception) {
                Log.w(TAG, "Upload failed (attempt $attempt/$maxAttempts): ${e.message}")
                null
            }
            when {
                code == null -> scheduleRetry(sessionId, json, marker, attempt, maxAttempts)
                code in 200..299 -> {
                    Log.d(TAG, "Upload successful for session $sessionId")
                    finish(marker)
                }
                code == 408 || code == 429 || code >= 500 -> {
                    Log.w(TAG, "Upload received HTTP $code, scheduling retry")
                    scheduleRetry(sessionId, json, marker, attempt, maxAttempts)
                }
                else -> {
                    Log.w(TAG, "Upload permanent client error HTTP $code; discarding marker")
                    finish(marker)
                }
            }
        }
    }

    /** Returns the HTTP status code. Throws on network failure. */
    private fun post(sessionId: String, json: String): Int {
        val connection = URL(uploadUrl).openConnection() as HttpURLConnection
        try {
            connection.requestMethod = "POST"
            connection.doOutput = true
            connection.connectTimeout = 5_000
            connection.readTimeout = 10_000
            connection.setRequestProperty("Content-Type", "application/json; charset=utf-8")
            connection.setRequestProperty("X-Profiler-Session", sessionId)
            for ((name, value) in uploadHeaders) {
                connection.setRequestProperty(name, value)
            }
            connection.outputStream.use { it.write(json.toByteArray(Charsets.UTF_8)) }
            return connection.responseCode
        } finally {
            connection.disconnect()
        }
    }

    private fun scheduleRetry(
        sessionId: String,
        json: String,
        marker: File,
        attempt: Int,
        maxAttempts: Int,
    ) {
        if (attempt >= maxAttempts) {
            Log.w(TAG, "Upload reached max attempts ($maxAttempts); keeping marker for next launch")
            return
        }
        val backoffSeconds = when (attempt) {
            1 -> 2L
            2 -> 4L
            3 -> 8L
            4 -> 16L
            else -> 32L
        }
        try {
            retryExecutor.schedule(
                { uploadWithRetry(sessionId, json, marker, attempt + 1, maxAttempts) },
                backoffSeconds,
                TimeUnit.SECONDS,
            )
        } catch (e: Exception) {
            Log.w(TAG, "Failed to schedule retry: ${e.message}")
        }
    }

    private fun finish(marker: File) {
        File(marker.parentFile, marker.name.removeSuffix(".pending") + ".json").delete()
        marker.delete()
    }

    private companion object {
        const val TAG = "PlaybackProfiler"
    }
}
