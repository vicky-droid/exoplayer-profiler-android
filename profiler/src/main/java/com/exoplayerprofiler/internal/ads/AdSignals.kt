package com.exoplayerprofiler.internal.ads

import java.lang.ref.WeakReference

/** What the ads layer reports to the profiler. Production delegates to the public facade; tests use a fake. */
internal interface AdSink {
    fun adBreakStart()
    fun adBreakEnd()
    fun custom(name: String, data: Map<String, Any>?)

    /** The running break is a pre-roll; [adStarted] is true for the STARTED event of one of its ads. */
    fun preroll(adStarted: Boolean) {}
}

/**
 * Turns IMA ad events into profiler signals. It knows nothing about IMA types, only the event type
 * name, so it is testable without the IMA SDK and survives IMA enum additions.
 *
 * The same event instance reaches every listener registered on a manager, and the profiler can be
 * registered twice on one route (a direct listener and a wrapped Media3 listener). An event instance
 * is handled once.
 */
internal class AdSignals(
    private val sink: AdSink,
    /**
     * Returns true while content playback has not started yet. A break starting after the first
     * content frame is a mid-roll even if IMA reports `timeOffset == 0.0`.
     */
    private val beforeContentStart: () -> Boolean = { true },
) {

    private var lastEvent: WeakReference<Any>? = null
    @Volatile private var breakActive = false

    /**
     * Forgets a running break, so the next player's break is marked again. Not synchronized: the engine
     * calls it while it holds its own lock, and [onAdEvent] takes the two locks in the other order.
     */
    fun reset() {
        breakActive = false
    }

    /** [event] is the identity used to drop a repeated delivery of the same event. */
    @Synchronized
    fun onAdEvent(
        event: Any,
        typeName: String,
        podIndex: Int? = null,
        adPosition: Int? = null,
        linear: Boolean? = null,
        timeOffset: Double? = null,
        totalAds: Int? = null,
    ) {
        if (lastEvent?.get() === event) return
        lastEvent = WeakReference(event)
        // IMA's pod time offset: 0 is a pre-roll, -1 a post-roll. Non-zero podIndex (> 0 mid-roll,
        // -1 post-roll), non-linear overlays, or breaks after content has started are not pre-rolls.
        val preroll = timeOffset == 0.0 &&
            linear != false &&
            (podIndex == null || podIndex == 0) &&
            beforeContentStart()
        when (typeName) {
            "AD_BREAK_STARTED", "CONTENT_PAUSE_REQUESTED" -> {
                startBreak()
                if (preroll) sink.preroll(adStarted = false)
            }
            "AD_BREAK_ENDED", "CONTENT_RESUME_REQUESTED", "ALL_ADS_COMPLETED" -> endBreak()
            "STARTED" -> {
                // With two ads managers, one can end the break while the other still has an ad to
                // play, which then starts with no pause request of its own.
                if (linear == true && !breakActive) startBreak()
                if (preroll) sink.preroll(adStarted = true)
                val data = HashMap<String, Any>(adData(podIndex, adPosition).orEmpty())
                if (timeOffset != null) data["preroll"] = preroll
                if (totalAds != null) data["totalAds"] = totalAds
                sink.custom("ad_start", data.ifEmpty { null })
            }
            "COMPLETED" -> sink.custom("ad_complete", adData(podIndex, adPosition))
            "SKIPPED" -> sink.custom("ad_skipped", adData(podIndex, adPosition))
            else -> Unit
        }
    }

    /** Only the error code and type are recorded: IMA error messages can carry request URLs. */
    @Synchronized
    fun onAdError(event: Any, errorCode: Int?, errorType: String?) {
        if (lastEvent?.get() === event) return
        lastEvent = WeakReference(event)
        val data = HashMap<String, Any>()
        if (errorCode != null) data["code"] = errorCode
        if (errorType != null) data["type"] = errorType
        sink.custom("ad_error", data)
    }

    private fun startBreak() {
        // The engine flag is idempotent; the marker event is written once per break.
        sink.adBreakStart()
        if (!breakActive) {
            breakActive = true
            sink.custom("ad_break_start", null)
        }
    }

    private fun endBreak() {
        sink.adBreakEnd()
        if (breakActive) {
            breakActive = false
            sink.custom("ad_break_end", null)
        }
    }

    private fun adData(podIndex: Int?, adPosition: Int?): Map<String, Any>? {
        if (podIndex == null && adPosition == null) return null
        val data = HashMap<String, Any>()
        if (podIndex != null) data["podIndex"] = podIndex
        if (adPosition != null) data["adPosition"] = adPosition
        return data
    }
}

/**
 * Remembers objects by identity without keeping them alive. [add] returns true the first time an
 * object is seen. Dead entries are pruned on every call, so the set stays small.
 */
internal class WeakIdentitySet {
    private val refs = ArrayList<WeakReference<Any>>()

    @Synchronized
    fun add(target: Any): Boolean {
        val it = refs.iterator()
        var found = false
        while (it.hasNext()) {
            val existing = it.next().get()
            if (existing == null) it.remove() else if (existing === target) found = true
        }
        if (found) return false
        refs.add(WeakReference(target))
        return true
    }

    @Synchronized
    fun size(): Int = refs.count { it.get() != null }
}
