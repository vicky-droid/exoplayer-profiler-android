package com.exoplayerprofiler

/** Which events are recorded. */
public enum class CaptureLevel {
    /** Every event. */
    FULL,

    /**
     * Stops recording after the first rendered frame. Session boundaries, playback errors, DRM and network
     * events are still recorded.
     */
    STARTUP_ONLY,

    /** Only session boundaries, playback errors, DRM and network events. */
    ERROR,
}

/** Settings for [ExoPlayerProfiler.install]. Defaults are safe for production use. */
public data class ProfilerConfig(
    /** Turns recording on or off. When false every call is a no-op. */
    val enabled: Boolean = true,
    val captureLevel: CaptureLevel = CaptureLevel.FULL,
    /**
     * Most events kept in one session file. Events beyond the limit are not written and are
     * counted in the header's `droppedEvents`. Aggregates still count every event.
     */
    val maxEventsPerSession: Int = 10_000,
    /** How many session files to keep in the profiler directory. */
    val retentionSessions: Int = 20,
    /** Total size budget of the profiler directory, in bytes. */
    val retentionBytes: Long = 50L * 1024 * 1024,
    /** Longest payload mirrored to logcat per event, in characters. Files are not truncated. */
    val maxEventPayloadChars: Int = 4096,
    /**
     * Also mirror events to logcat (tag `PlaybackProfiler`) and keep raw, unredacted
     * chunk URIs. Only effective in debuggable builds.
     *
     * The unredacted URIs are handed to the public sinks (including [HttpUploadSink]) only when
     * [uploadUrl] points at this machine, so a token never leaves the device. Without a loopback
     * upload endpoint the uploaded session stays redacted.
     */
    val captureRawLocal: Boolean = false,
    /**
     * HTTP endpoint that receives each completed session as a JSON POST, for example
     * `https://example.com/api/sessions`. Must start with `http://` or `https://`. When null, nothing
     * is uploaded. See [HttpUploadSink].
     */
    val uploadUrl: String? = null,
    /** Extra headers for the upload request, for example an authorization token. */
    val uploadHeaders: Map<String, String> = emptyMap(),
    /**
     * WebSocket endpoint that receives each session as it is recorded, for example
     * `ws://localhost:9090/ingest` for the local bridge. Must start with `ws://` (no TLS). When null,
     * nothing is streamed. Connection failures drop live events and never affect the file or upload.
     */
    val liveUrl: String? = null,
)
