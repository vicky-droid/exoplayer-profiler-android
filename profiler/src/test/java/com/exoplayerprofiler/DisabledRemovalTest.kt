package com.exoplayerprofiler

import android.content.Context
import android.content.ContextWrapper
import android.content.pm.ApplicationInfo
import com.google.ads.interactivemedia.v3.api.AdErrorEvent
import com.google.ads.interactivemedia.v3.api.AdEvent
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertTrue
import org.junit.Test

/** A listener registered while the profiler was enabled must still be removable after it is disabled. */
class DisabledRemovalTest {

    private class FakeContext : ContextWrapper(null) {
        override fun getApplicationContext(): Context = this
        override fun getApplicationInfo(): ApplicationInfo = ApplicationInfo()
        override fun getPackageName(): String = "app"
    }

    @Test
    fun `removing after disable unregisters the wrapper`() {
        val context = FakeContext()
        val events = object : AdEvent.AdEventListener {
            override fun onAdEvent(event: AdEvent) = Unit
        }
        val errors = object : AdErrorEvent.AdErrorListener {
            override fun onAdError(event: AdErrorEvent) = Unit
        }
        // Stands for IMA's listener registry, which removes by equality.
        val registry = ArrayList<Any?>()
        ExoPlayerProfiler.install(context, ProfilerConfig(enabled = true))
        try {
            registry.add(ExoPlayerProfiler.wrapAdEventListener(events))
            registry.add(ExoPlayerProfiler.wrapAdErrorListener(errors))
            assertNotSame(events, registry[0])
            assertNotSame(errors, registry[1])
        } finally {
            ExoPlayerProfiler.install(context, ProfilerConfig(enabled = false))
        }
        registry.remove(ExoPlayerProfiler.wrapAdEventListener(events))
        registry.remove(ExoPlayerProfiler.wrapAdErrorListener(errors))
        assertTrue(registry.toString(), registry.isEmpty())
    }
}
