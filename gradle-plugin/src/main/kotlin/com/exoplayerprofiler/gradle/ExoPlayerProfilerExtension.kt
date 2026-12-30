package com.exoplayerprofiler.gradle

import org.gradle.api.provider.ListProperty
import org.gradle.api.provider.Property
import org.gradle.api.provider.SetProperty

/** How session files and uploads treat URLs. */
public enum class Redaction {
    /** Tokens and query values are removed. The default. */
    REDACTED,

    /** Raw URLs are kept in the on-device debug capture. Debuggable builds only; the library ignores it elsewhere. */
    RAW,
}

/**
 * ```
 * exoPlayerProfiler {
 *     enabledBuildTypes.add("staging")          // opt a non-debuggable build type in
 *     excludeCallers.add("com.acme.Thumbs#build")
 *     redaction.set(Redaction.RAW)
 * }
 * ```
 * Nothing needs to be configured: debuggable variants are instrumented and everything else is left alone.
 */
public abstract class ExoPlayerProfilerExtension {

    /** Build types, by name, that are instrumented although they are not debuggable. Empty by default. */
    public abstract val enabledBuildTypes: SetProperty<String>

    /**
     * Callers whose `ExoPlayer.Builder.build()` is not profiled (thumbnail, prefetch, shorts players).
     * A class (`a.b.C`), a package prefix (`a.b.*`) or a method (`a.b.C#method`).
     */
    public abstract val excludeCallers: ListProperty<String>

    /** [Redaction.REDACTED] unless set here. */
    public abstract val redaction: Property<Redaction>

    /** Where completed sessions are POSTed. Defaults to the local bridge. An empty string uploads nothing. */
    public abstract val uploadUrl: Property<String>

    /**
     * WebSocket endpoint that receives each session while it is recorded, for example
     * `ws://localhost:9090/ingest` for the local bridge. Empty (the default) streams nothing.
     */
    public abstract val liveUrl: Property<String>

    /** `FULL`, `STARTUP_ONLY` or `ERROR` (the library's CaptureLevel). */
    public abstract val captureLevel: Property<String>

    /** Gradle notation of the profiler library added to every instrumented variant. Same version as this plugin. */
    public abstract val libraryNotation: Property<String>
}
