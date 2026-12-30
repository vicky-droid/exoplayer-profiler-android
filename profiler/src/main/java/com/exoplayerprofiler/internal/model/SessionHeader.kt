package com.exoplayerprofiler.internal.model

/**
 * Header written at the start of every schema v3 session.json.
 */
internal data class SessionHeader(
    val schemaVersion: Int = 3,
    val sessionId: String,
    val packageName: String,
    val startedAtEpochMs: Long,
    val exportedAtEpochMs: Long,
    val durationMs: Long,
    val eventCount: Int,
    val droppedEvents: Int,
    val redacted: Boolean,
    val device: DeviceInfo,
    val media3Version: String,
    val sdkVersion: String?,
    val config: ConfigSnapshot,
    val fileErrors: Int = 0,
    val attributes: Map<String, String> = emptyMap(),
    /** True when the session was rebuilt from its journal after the app stopped without ending it. */
    val recovered: Boolean = false,
    /** Queue overflow drops for this session, per event category (plan 1.5). */
    val droppedByCategory: Map<String, Int> = emptyMap(),
    /** Events that arrived outside any session (after an end, before the next start). */
    val outOfSessionEvents: Int = 0,
    /** Events counted in the aggregates but not written to the file because of the per-session cap. */
    val cappedEventsCounted: Int = 0,
    /** Failures the profiler recorded without surfacing them to the app (plan 1.12). */
    val health: HealthSnapshot = HealthSnapshot(),
)

/** Failures the profiler absorbed so that playback was never affected. */
internal data class HealthSnapshot(
    val swallowed: Int = 0,
    val sinkErrors: Int = 0,
    val recoveryErrors: Int = 0,
    val firstError: String? = null,
)

/** Device information captured at session start. */
internal data class DeviceInfo(
    val manufacturer: String,
    val model: String,
    val android: String?,
    val apiLevel: Int?,
)

/** Configuration snapshot (never URLs or headers). */
internal data class ConfigSnapshot(
    val captureLevel: String,
    val maxEventsPerSession: Int,
)

/**
 * Aggregates computed over the session. Written at session end.
 */
internal data class Aggregates(
    val categoryCounts: Map<String, Int>,
    val errorCount: Int,
    val chunkCount: Int,
    val switchCount: Int,
    val drmCount: Int,
    val rebufferCount: Int,
    val rebufferTotalMs: Long,
    val droppedFrames: Long,
    val audioUnderruns: Int,
)
