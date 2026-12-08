package com.exoplayerprofiler.internal

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * D9 — the manifest refresh rules.
 *
 * The bug: the one-VOD-refresh guard was global, so an ad manifest's refresh consumed
 * the session's single slot and the content's own refresh — the one carrying the content
 * manifest's facts — was never emitted. The recorded `isLive` then described the ad
 * placeholder's dynamic window, so a VOD session reported live.
 */
class ManifestRefreshPolicyTest {

  private fun emit(
    state: ManifestRefreshPolicy.State,
    kind: String,
    isLive: Boolean = false,
    manifestParsed: Boolean = true,
    periodCount: Int = 1,
    start: Long? = null,
    end: Long? = null,
  ): Boolean = ManifestRefreshPolicy.shouldEmit(
    state, kind, isLive, manifestParsed, periodCount, start, end
  )

  @Test
  fun vodRefreshEmitsOncePerContentKind() {
    val state = ManifestRefreshPolicy.State()
    assertTrue(emit(state, "CONTENT"))
    assertFalse(emit(state, "CONTENT"))
  }

  @Test
  fun adRefreshDoesNotConsumeTheContentSlot() {
    val state = ManifestRefreshPolicy.State()
    // The ad manifest's refresh arrives first and is live-shaped (the placeholder window).
    assertTrue(emit(state, "AD", isLive = false))
    // The content refresh must still be emitted.
    assertTrue(emit(state, "CONTENT", isLive = false))
    // And each kind still only emits once.
    assertFalse(emit(state, "AD", isLive = false))
    assertFalse(emit(state, "CONTENT", isLive = false))
  }

  @Test
  fun refreshBeforeTheManifestWasParsedDoesNotConsumeTheSlot() {
    val state = ManifestRefreshPolicy.State()
    // Emitted before the manifest was parsed: no type, no DVR window, no cadence.
    assertTrue(emit(state, "CONTENT", manifestParsed = false, periodCount = 1))
    // The parsed refresh that follows carries the manifest's facts and must be emitted.
    assertTrue(emit(state, "CONTENT", manifestParsed = true, periodCount = 1))
    // The slot is now spent for CONTENT.
    assertFalse(emit(state, "CONTENT", manifestParsed = true, periodCount = 1))
  }

  @Test
  fun repeatedUnparsedRefreshOfTheSameTimelineIsRateLimited() {
    val state = ManifestRefreshPolicy.State()
    assertTrue(emit(state, "CONTENT", manifestParsed = false, periodCount = 2, start = 0, end = 60000))
    assertFalse(emit(state, "CONTENT", manifestParsed = false, periodCount = 2, start = 0, end = 60000))
    // A different window is a different refresh.
    assertTrue(emit(state, "CONTENT", manifestParsed = false, periodCount = 3, start = 0, end = 120000))
  }

  @Test
  fun liveRefreshesAreRateLimitedByWindowAndPeriodCount() {
    val state = ManifestRefreshPolicy.State()
    assertTrue(emit(state, "CONTENT", isLive = true, periodCount = 1, start = 0, end = 60000))
    assertFalse(emit(state, "CONTENT", isLive = true, periodCount = 1, start = 0, end = 60000))
    // The window advanced — a new refresh.
    assertTrue(emit(state, "CONTENT", isLive = true, periodCount = 1, start = 10000, end = 70000))
  }

  @Test
  fun liveRefreshesAreNotCappedByTheVodSlot() {
    val state = ManifestRefreshPolicy.State()
    assertTrue(emit(state, "CONTENT", isLive = true, periodCount = 1, start = 0, end = 60000))
    assertTrue(emit(state, "CONTENT", isLive = true, periodCount = 2, start = 10000, end = 70000))
    assertTrue(emit(state, "CONTENT", isLive = true, periodCount = 3, start = 20000, end = 80000))
  }

  @Test
  fun resetClearsThePolicyState() {
    val state = ManifestRefreshPolicy.State()
    assertTrue(emit(state, "CONTENT"))
    state.reset()
    assertTrue(emit(state, "CONTENT"))
  }
}
