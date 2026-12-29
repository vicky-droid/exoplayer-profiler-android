package com.exoplayerprofiler

import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Test

/** The woven entry points must never throw and must be inert while the profiler is not installed. */
class FacadeFailSafeTest {

    @Test
    fun `entry points ignore null and unrelated arguments`() {
        ExoPlayerProfiler.onBuilderContext(null)
        ExoPlayerProfiler.onPlayerBuilt(null)
        ExoPlayerProfiler.observeAds(null)
        ExoPlayerProfiler.observeAds(Any())
        assertNull(ExoPlayerProfiler.wrapAdEventListener(null))
        assertNull(ExoPlayerProfiler.wrapAdErrorListener(null))
    }

    @Test
    fun `wrap returns the original listener while the profiler is not enabled`() {
        val l = Any()
        assertSame(l, ExoPlayerProfiler.wrapAdEventListener(l))
        assertSame(l, ExoPlayerProfiler.wrapAdErrorListener(l))
    }
}
