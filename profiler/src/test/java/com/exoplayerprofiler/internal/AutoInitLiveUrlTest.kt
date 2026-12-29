package com.exoplayerprofiler.internal

import java.util.Properties
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class AutoInitLiveUrlTest {

    private fun props(vararg kv: Pair<String, String>) = Properties().apply { kv.forEach { setProperty(it.first, it.second) } }

    @Test
    fun `a ws live url from the plugin is installed`() {
        val c = AutoInit.configFor(true, props("liveUrl" to "ws://localhost:9090/ingest"))!!
        assertEquals("ws://localhost:9090/ingest", c.liveUrl)
    }

    @Test
    fun `no live url, an empty one, or a non ws one streams nothing`() {
        assertNull(AutoInit.configFor(true, null)!!.liveUrl)
        assertNull(AutoInit.configFor(true, props("liveUrl" to ""))!!.liveUrl)
        assertNull(AutoInit.configFor(true, props("liveUrl" to "http://localhost:9090/ingest"))!!.liveUrl)
    }
}
