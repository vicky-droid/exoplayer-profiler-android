package com.exoplayerprofiler.internal

/**
 * Decides whether a manifest refresh should be emitted.
 *
 * The rules (D9):
 *
 * - A **live** timeline is rate-limited: the same period count and window bounds emit
 *   once, so a live stream reports its refresh cadence without a flood of duplicates.
 * - A **VOD** timeline emits once **per content kind**, and only once the manifest has
 *   been parsed. The guard used to be global, so an ad manifest's refresh consumed the
 *   session's single slot and the content's own refresh — the one carrying the content
 *   manifest's facts — was never emitted. A refresh emitted before the manifest was
 *   parsed carries no type, no DVR window and no update cadence, so it does not consume
 *   the slot either; the parsed refresh that follows does.
 */
internal object ManifestRefreshPolicy {

  /** Mutable state of the policy, reset with the session. */
  class State {
    var liveWindowStartMs: Long? = null
    var liveWindowEndMs: Long? = null
    var periodCount: Int = -1
    val vodKinds: MutableSet<String> = mutableSetOf()

    fun reset() {
      liveWindowStartMs = null
      liveWindowEndMs = null
      periodCount = -1
      vodKinds.clear()
    }
  }

  /**
   * @param state the policy state, updated when a refresh is emitted.
   * @param kind the content kind of the refresh, `CONTENT` or `AD`.
   * @param isLive whether the timeline is live.
   * @param manifestParsed whether the manifest has been parsed, i.e. whether the refresh
   *   carries the manifest's type, DVR window and update cadence.
   * @return true when the refresh should be emitted.
   */
  fun shouldEmit(
    state: State,
    kind: String,
    isLive: Boolean,
    manifestParsed: Boolean,
    periodCount: Int,
    windowStartMs: Long?,
    windowEndMs: Long?,
  ): Boolean {
    val unchanged = periodCount == state.periodCount &&
        windowStartMs == state.liveWindowStartMs &&
        windowEndMs == state.liveWindowEndMs

    val emit = when {
      isLive -> !unchanged
      manifestParsed -> state.vodKinds.add(kind)
      else -> !unchanged
    }
    if (!emit) return false

    state.periodCount = periodCount
    state.liveWindowStartMs = windowStartMs
    state.liveWindowEndMs = windowEndMs
    return true
  }
}
