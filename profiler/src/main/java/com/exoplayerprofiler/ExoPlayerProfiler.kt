package com.exoplayerprofiler

import com.exoplayerprofiler.internal.Health
import com.exoplayerprofiler.internal.live.LiveIngestSink

import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.ApplicationInfo
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer
import com.exoplayerprofiler.internal.AutoInit
import com.exoplayerprofiler.internal.PlaybackProfilerEngine
import com.exoplayerprofiler.internal.PlayerSelector
import com.exoplayerprofiler.internal.ads.AdObservation

/**
 * Records playback sessions from an ExoPlayer instance as one JSON file per session
 * in `filesDir/playback_profiler/`. Each file holds a header, a time-ordered list of
 * events (startup, network chunks, ABR switches, rebuffers, drops, seeks, ad markers)
 * and aggregates. Nothing leaves the device.
 *
 * Typical use:
 * ```
 * ExoPlayerProfiler.install(context, ProfilerConfig(enabled = BuildConfig.DEBUG))
 * ExoPlayerProfiler.attach(player)   // when the player is created
 * ExoPlayerProfiler.detach()         // when the player is released
 * ```
 *
 * Ad breaks are not visible to ExoPlayer when the ads run in a separate player (client-side
 * ad insertion). Call [markAdBreakStart] and [markAdBreakEnd] from the ads integration so
 * events inside an ad break are tagged `contentKind = AD`.
 */
@UnstableApi
@SuppressLint("StaticFieldLeak") // knownContext is always the application context
public object ExoPlayerProfiler {

    // The engine keeps only the application context (see install), never an Activity, so this
    // static reference cannot leak one.
    @SuppressLint("StaticFieldLeak")
    private val engine = PlaybackProfilerEngine(onAdStateReset = { AdObservation.signals.reset() })

    /**
     * Every public method is fail-safe: an internal error is swallowed so it never reaches the
     * host app's playback path.
     */
    private inline fun guarded(block: () -> Unit) {
        try { block() } catch (e: Exception) { Health.record("facade", e) }
    }

    /** Sets the configuration. Call once, before [attach]. Safe to call again to change config. */
    public fun install(context: Context, config: ProfilerConfig = ProfilerConfig()): Unit = guarded {
        explicitlyInstalled = true
        engine.init(context.applicationContext, config)
        replaceUploadSink(context.applicationContext, config)
        replaceLiveSink(config)
    }

    /**
     * Switches recording off and on at runtime without changing the installed configuration, so the
     * Gradle plugin's settings are kept. Switching off ends the running session. Switching on takes
     * effect from the next player built or prepared. May be called before the profiler is installed;
     * it never enables a build that does not install it. The value is not persisted.
     */
    public fun setEnabled(enabled: Boolean): Unit = guarded {
        engine.setEnabled(enabled)
    }

    // The upload sink created by the last install(); replaced on every install() so repeated
    // calls never register two uploaders for the same session.
    private var uploadSink: HttpUploadSink? = null

    private fun replaceUploadSink(context: Context, config: ProfilerConfig) {
        uploadSink?.let {
            removeSink(it)
            it.close()
        }
        uploadSink = null
        config.uploadUrl?.let { url ->
            val sink = HttpUploadSink(url, context, config.uploadHeaders)
            addSink(sink)
            uploadSink = sink
        }
    }

    // The live sink created by the last install(); replaced on every install() for the same reason.
    private var liveSink: LiveIngestSink? = null

    private fun replaceLiveSink(config: ProfilerConfig) {
        liveSink?.let {
            removeSink(it)
            it.close()
        }
        liveSink = null
        config.liveUrl?.let { url ->
            val sink = LiveIngestSink(url, redacted = !config.captureRawLocal)
            addSink(sink)
            liveSink = sink
        }
    }

    /** Starts recording the session for [player]. Replaces any player attached earlier. */
    public fun attach(player: ExoPlayer): Unit = guarded {
        engine.attach(player)
    }

    /** Ends the current session and stops listening to the attached player. */
    public fun detach(): Unit = guarded {
        engine.detach()
    }

    /** Marks the start of an ad break that ExoPlayer does not play itself. */
    public fun markAdBreakStart(): Unit = guarded {
        engine.setAdBreakActive(true)
    }

    /** Marks the end of the ad break started with [markAdBreakStart]. */
    public fun markAdBreakEnd(): Unit = guarded {
        engine.setAdBreakActive(false)
    }

    internal fun markPreroll(adStarted: Boolean): Unit = guarded {
        engine.markPreroll(adStarted)
    }

    internal fun isBeforeContentStart(): Boolean = try {
        engine.isBeforeContentStart()
    } catch (t: Throwable) {
        true
    }

    /** Adds an application event (for example a button press) to the current session. */
    public fun reportCustomEvent(name: String, data: Map<String, Any>? = null): Unit = guarded {
        engine.reportCustomEvent(name, data)
    }

    /**
     * Sets a string attribute written to the session header under `attributes`. A null [value]
     * removes the key. Attributes set before [attach] apply to the next session and are kept
     * across sessions until removed.
     */
    public fun setSessionAttribute(key: String, value: String?) {
        try { engine.setSessionAttribute(key, value) } catch (e: Exception) { Health.record("facade", e) }
    }

    /** Records the time the user pressed play. It is the start of the VST measurement. */
    public fun markPlayClick() {
        try { engine.reportPlayClick() } catch (e: Exception) { Health.record("facade", e) }
    }

    /** Marks the start of authentication, for the VST breakdown. */
    public fun markAuthStart() {
        try { engine.reportAuthStart() } catch (e: Exception) { Health.record("facade", e) }
    }

    /** Marks the end of authentication, for the VST breakdown. [durationMs] is the time it took. */
    public fun markAuthEnd(durationMs: Long) {
        try { engine.reportAuthEnd(durationMs) } catch (e: Exception) { Health.record("facade", e) }
    }

    /** Registers a sink. It is notified on the writer thread, also when added after playback began. */
    public fun addSink(sink: ProfilerSink) {
        try { engine.addSink(sink) } catch (e: Exception) { Health.record("facade", e) }
    }

    /** Stops delivery to a sink added with [addSink]. */
    public fun removeSink(sink: ProfilerSink) {
        try { engine.removeSink(sink) } catch (e: Exception) { Health.record("facade", e) }
    }

    /**
     * Ends the current session, if one is running (its file is written), and starts a new one.
     * Use this only when no [markPlaybackRequest] call starts the session: a playback request
     * already starts a new session, so calling both writes an empty session file.
     * Does nothing when the profiler is disabled.
     */
    public fun beginSession() {
        try { engine.startNewSession() } catch (e: Exception) { Health.record("facade", e) }
    }

    /**
     * Starts a new session for a playback request. Call it before [attach] and before
     * [markPlayClick], so the play click counts toward VST. [contentId] is hashed and sensitive
     * keys in [details] are dropped inside the library; pass raw values.
     */
    public fun markPlaybackRequest(contentId: String?, details: Map<String, Any?>? = null) {
        try {
            engine.reportPlaybackRequest(contentId, details?.filterValues { it != null }?.mapValues { it.value!! })
        } catch (e: Exception) { Health.record("facade", e) }
    }

    // ---- Entry points for build-time instrumentation (the Gradle plugin) ----------------------
    // The plugin weaves calls to these into the app's bytecode; app code never calls them. Each one
    // is static, fail-safe, and does nothing while the profiler is disabled or not installed.

    @Volatile private var explicitlyInstalled = false
    @Volatile private var autoInstallDone = false
    // Always the application context (see onBuilderContext), never an Activity.
    @SuppressLint("StaticFieldLeak")
    @Volatile private var knownContext: Context? = null
    private val autoInstallLock = Any()
    private val selector = PlayerSelector({ engine.currentPlayer() }) { player -> engine.attach(player) }

    /**
     * Called by woven code with the Context given to `ExoPlayer.Builder(context)`. Installs the
     * profiler from the plugin's configuration if the app did not call [install] itself, in
     * debuggable builds and opted-in build types only.
     */
    @JvmStatic
    public fun onBuilderContext(context: Context?) {
        try {
            if (context == null) return
            val app = context.applicationContext ?: context
            knownContext = app
            ensureAutoInstalled(app)
        } catch (t: Throwable) {
            Health.record("facade.context", t)
        }
    }

    /**
     * Called by woven code with every `ExoPlayer` built by `ExoPlayer.Builder.build()`. It is
     * attached at once when no player is, so the session exists before `prepare` (see [PlayerSelector]).
     */
    @JvmStatic
    public fun onPlayerBuilt(player: ExoPlayer?) {
        try {
            if (player == null) return
            ensureAutoInstalled(null)
            // Watched also while switched off, so it is picked up once recording is switched on again.
            if (!engine.isConfigured()) return
            selector.onPlayerBuilt(player)
        } catch (t: Throwable) {
            Health.record("facade.playerBuilt", t)
        }
    }

    /**
     * Manual entry point for apps that register IMA listeners themselves: adds the profiler's
     * own listeners to the IMA `AdsManager`, `StreamManager` or `AdsLoader` once per target.
     * Anything else, or an app without the IMA SDK, is ignored.
     *
     * The Gradle plugin does not use this for woven registrations: it wraps the listener
     * argument instead (see [wrapAdEventListener]), so the manager's listener list keeps exactly
     * one entry per app registration. Appending a listener here changes that list, which breaks
     * apps that remove themselves from inside IMA's dispatch callback.
     */
    @JvmStatic
    public fun observeAds(target: Any?) {
        try {
            ensureAutoInstalled(null)
            if (!engine.isEnabled()) return
            AdObservation.observe(target)
        } catch (t: Throwable) {
            Health.record("facade.observeAds", t)
        }
    }

    /**
     * Called by woven code on the listener argument of a Media3 IMA builder's
     * `setAdEventListener` and of IMA's `addAdEventListener`/`removeAdEventListener`. Returns a
     * listener that calls [listener] first and then the profiler; [listener] itself when the
     * profiler is off or on any failure. The same original always returns the same wrapper, so a
     * woven removal unregisters exactly what the woven registration added. This holds after the
     * profiler is disabled too: an existing wrapper is still returned.
     */
    @JvmStatic
    public fun wrapAdEventListener(listener: Any?): Any? {
        return try {
            ensureAutoInstalled(null)
            if (!engine.isEnabled()) AdObservation.existingEventWrapper(listener) else AdObservation.wrapEventListener(listener)
        } catch (t: Throwable) {
            Health.record("facade.wrapEvent", t)
            listener
        }
    }

    /** As [wrapAdEventListener], for `setAdErrorListener`. */
    @JvmStatic
    public fun wrapAdErrorListener(listener: Any?): Any? {
        return try {
            ensureAutoInstalled(null)
            if (!engine.isEnabled()) AdObservation.existingErrorWrapper(listener) else AdObservation.wrapErrorListener(listener)
        } catch (t: Throwable) {
            Health.record("facade.wrapError", t)
            listener
        }
    }

    /** Installs once from the plugin configuration. A build that is neither debuggable nor opted in does nothing. */
    private fun ensureAutoInstalled(context: Context?) {
        if (explicitlyInstalled || autoInstallDone) return
        synchronized(autoInstallLock) {
            if (explicitlyInstalled || autoInstallDone) return
            // No context yet: the first ExoPlayer.Builder(context) call supplies it, so ads registered earlier are not seen.
            val ctx = context ?: knownContext ?: return
            autoInstallDone = true
            val config = AutoInit.configFor(AutoInit.isDebuggable(ctx), AutoInit.loadProperties(ctx)) ?: return
            install(ctx, config)
        }
    }
}
