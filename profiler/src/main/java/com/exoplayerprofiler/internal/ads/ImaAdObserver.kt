package com.exoplayerprofiler.internal.ads

import com.exoplayerprofiler.internal.Health
import com.google.ads.interactivemedia.v3.api.AdError
import com.google.ads.interactivemedia.v3.api.AdErrorEvent
import com.google.ads.interactivemedia.v3.api.AdEvent
import com.google.ads.interactivemedia.v3.api.AdsLoader
import com.google.ads.interactivemedia.v3.api.BaseManager
import java.lang.ref.WeakReference
import java.util.Collections
import java.util.WeakHashMap

/**
 * The only class that touches IMA types. IMA is a compileOnly dependency: this class is loaded only
 * after [AdObservation] found the IMA classes at runtime.
 */
internal object ImaAdObserver {

    fun observe(target: Any, signals: AdSignals) {
        when (target) {
            // AdsManager (CSAI) and StreamManager (DAI) share BaseManager.
            is BaseManager -> {
                target.addAdEventListener(ProfilerAdEventListener(signals))
                target.addAdErrorListener(ProfilerAdErrorListener(signals))
            }
            is AdsLoader -> target.addAdErrorListener(ProfilerAdErrorListener(signals))
            else -> Unit
        }
    }

    /**
     * One wrapper per original listener. The same instance must come back for the woven
     * `add...` and `remove...` calls, otherwise IMA's registry holds a wrapper that the app's
     * `removeAdEventListener(original)` can never match. The entry is weak: while IMA holds the
     * wrapper, the wrapper holds the original, so the key stays alive for exactly as long as the
     * registration does.
     */
    // The value is a WeakReference: a strong value would hold its own key and the entry could never be
    // collected. IMA's registration keeps the wrapper alive while it is registered.
    private val wrappedEventListeners =
        Collections.synchronizedMap(WeakHashMap<AdEvent.AdEventListener, WeakReference<WrappedAdEventListener>>())
    private val wrappedErrorListeners =
        Collections.synchronizedMap(WeakHashMap<AdErrorEvent.AdErrorListener, WeakReference<WrappedAdErrorListener>>())

    fun wrapEventListener(listener: Any, signals: AdSignals): Any {
        if (listener is ProfilerAdEventListener || listener is WrappedAdEventListener) return listener
        val original = listener as? AdEvent.AdEventListener ?: return listener
        synchronized(wrappedEventListeners) {
            wrappedEventListeners[original]?.get()?.let { return it }
            val wrapper = WrappedAdEventListener(original, signals)
            wrappedEventListeners[original] = WeakReference(wrapper)
            return wrapper
        }
    }

    fun wrapErrorListener(listener: Any, signals: AdSignals): Any {
        if (listener is ProfilerAdErrorListener || listener is WrappedAdErrorListener) return listener
        val original = listener as? AdErrorEvent.AdErrorListener ?: return listener
        synchronized(wrappedErrorListeners) {
            wrappedErrorListeners[original]?.get()?.let { return it }
            val wrapper = WrappedAdErrorListener(original, signals)
            wrappedErrorListeners[original] = WeakReference(wrapper)
            return wrapper
        }
    }

    /** The wrapper already handed out for [listener], if any. Creates none. */
    fun existingEventWrapper(listener: Any): Any? =
        (listener as? AdEvent.AdEventListener)?.let { wrappedEventListeners[it]?.get() }

    fun existingErrorWrapper(listener: Any): Any? =
        (listener as? AdErrorEvent.AdErrorListener)?.let { wrappedErrorListeners[it]?.get() }

    internal fun report(event: AdEvent, signals: AdSignals) {
        try {
            val type: AdEvent.AdEventType? = event.type
            val ad = event.ad
            val pod = ad?.adPodInfo
            signals.onAdEvent(
                event,
                (type ?: return).name,
                podIndex = pod?.podIndex,
                adPosition = pod?.adPosition,
                linear = ad?.isLinear,
                timeOffset = pod?.timeOffset,
                totalAds = pod?.totalAds,
            )
        } catch (t: Throwable) {
            Health.record("ads.event", t)
        }
    }

    internal fun report(event: AdErrorEvent, signals: AdSignals) {
        try {
            val error: AdError? = event.error
            signals.onAdError(event, error?.errorCodeNumber, error?.errorType?.name)
        } catch (t: Throwable) {
            Health.record("ads.error", t)
        }
    }
}

private class ProfilerAdEventListener(private val signals: AdSignals) : AdEvent.AdEventListener {
    override fun onAdEvent(event: AdEvent) = ImaAdObserver.report(event, signals)
}

private class ProfilerAdErrorListener(private val signals: AdSignals) : AdErrorEvent.AdErrorListener {
    override fun onAdError(event: AdErrorEvent) = ImaAdObserver.report(event, signals)
}

/** Calls the app's listener first, unchanged, then the profiler. An exception from the app's listener is not hidden. */
private class WrappedAdEventListener(
    private val original: AdEvent.AdEventListener,
    private val signals: AdSignals,
) : AdEvent.AdEventListener {
    override fun onAdEvent(event: AdEvent) {
        try {
            original.onAdEvent(event)
        } finally {
            ImaAdObserver.report(event, signals)
        }
    }

    /** Two wrappers of one original are interchangeable for IMA's remove-by-equality. */
    override fun equals(other: Any?): Boolean =
        other is WrappedAdEventListener && other.original == original

    override fun hashCode(): Int = original.hashCode()
}

private class WrappedAdErrorListener(
    private val original: AdErrorEvent.AdErrorListener,
    private val signals: AdSignals,
) : AdErrorEvent.AdErrorListener {
    override fun onAdError(event: AdErrorEvent) {
        try {
            original.onAdError(event)
        } finally {
            ImaAdObserver.report(event, signals)
        }
    }

    /** Two wrappers of one original are interchangeable for IMA's remove-by-equality. */
    override fun equals(other: Any?): Boolean =
        other is WrappedAdErrorListener && other.original == original

    override fun hashCode(): Int = original.hashCode()
}
