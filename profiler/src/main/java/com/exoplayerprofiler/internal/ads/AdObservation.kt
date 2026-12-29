package com.exoplayerprofiler.internal.ads

import androidx.media3.common.util.UnstableApi
import com.exoplayerprofiler.ExoPlayerProfiler
import com.exoplayerprofiler.internal.Health

/** Production [AdSink]: the public facade calls, which are fail-safe and no-ops while disabled. */
@UnstableApi
internal object FacadeAdSink : AdSink {
    override fun adBreakStart() = ExoPlayerProfiler.markAdBreakStart()
    override fun adBreakEnd() = ExoPlayerProfiler.markAdBreakEnd()
    override fun preroll(adStarted: Boolean) = ExoPlayerProfiler.markPreroll(adStarted)
    override fun custom(name: String, data: Map<String, Any>?) = ExoPlayerProfiler.reportCustomEvent(name, data)
}

/**
 * Entry for the woven calls. It holds no IMA types, so it loads on apps without the IMA SDK; the
 * IMA-typed work lives in [ImaAdObserver], which is touched only when the IMA classes are present.
 * Every path swallows [Throwable] (a missing IMA class is a [LinkageError], not an Exception).
 */
@UnstableApi
internal object AdObservation {

    private val seen = WeakIdentitySet()
    internal val signals = AdSignals(FacadeAdSink, beforeContentStart = { ExoPlayerProfiler.isBeforeContentStart() })

    private val imaPresent: Boolean by lazy {
        try {
            Class.forName("com.google.ads.interactivemedia.v3.api.AdsManager")
            true
        } catch (t: Throwable) {
            false
        }
    }

    /** Adds the profiler's listeners to [target] once. Anything that is not an IMA manager or loader is ignored. */
    fun observe(target: Any?) {
        if (target == null || !imaPresent) return
        try {
            if (seen.add(target)) ImaAdObserver.observe(target, signals)
        } catch (t: Throwable) {
            Health.record("ads.observe", t)
        }
    }

    /** Returns [listener] wrapped so the profiler sees each event after the original; the original on any failure. */
    fun wrapEventListener(listener: Any?): Any? {
        if (listener == null || !imaPresent) return listener
        return try {
            ImaAdObserver.wrapEventListener(listener, signals)
        } catch (t: Throwable) {
            Health.record("ads.wrapEvent", t)
            listener
        }
    }

    /** The wrapper made earlier for [listener], or [listener] itself. Used while the profiler is disabled. */
    fun existingEventWrapper(listener: Any?): Any? {
        if (listener == null || !imaPresent) return listener
        return try {
            ImaAdObserver.existingEventWrapper(listener) ?: listener
        } catch (t: Throwable) {
            Health.record("ads.wrapEvent", t)
            listener
        }
    }

    fun existingErrorWrapper(listener: Any?): Any? {
        if (listener == null || !imaPresent) return listener
        return try {
            ImaAdObserver.existingErrorWrapper(listener) ?: listener
        } catch (t: Throwable) {
            Health.record("ads.wrapError", t)
            listener
        }
    }

    fun wrapErrorListener(listener: Any?): Any? {
        if (listener == null || !imaPresent) return listener
        return try {
            ImaAdObserver.wrapErrorListener(listener, signals)
        } catch (t: Throwable) {
            Health.record("ads.wrapError", t)
            listener
        }
    }
}
