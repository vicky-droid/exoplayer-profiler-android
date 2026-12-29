package com.exoplayerprofiler.internal

import com.exoplayerprofiler.CaptureLevel
import java.util.Properties
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AutoInitTest {

    private fun props(vararg kv: Pair<String, String>) = Properties().apply { kv.forEach { setProperty(it.first, it.second) } }

    @Test
    fun `a non debuggable build installs nothing`() {
        assertNull(AutoInit.configFor(false, null))
        assertNull(AutoInit.configFor(false, props("redaction" to "RAW", "uploadUrl" to "http://localhost:9091/x")))
    }

    @Test
    fun `a non debuggable build type that opted in installs, and stays redacted`() {
        val c = AutoInit.configFor(false, props("optedIn" to "true", "redaction" to "RAW"))!!
        assertTrue(c.enabled)
        assertFalse(c.captureRawLocal)
        assertNull(AutoInit.configFor(false, props("optedIn" to "false")))
    }

    @Test
    fun `a debuggable build without configuration is enabled, redacted and uploads nothing`() {
        val c = AutoInit.configFor(true, null)!!
        assertTrue(c.enabled)
        assertFalse(c.captureRawLocal)
        assertNull(c.uploadUrl)
        assertEquals(CaptureLevel.FULL, c.captureLevel)
    }

    @Test
    fun `raw only for the exact value RAW`() {
        assertTrue(AutoInit.configFor(true, props("redaction" to "RAW"))!!.captureRawLocal)
        assertFalse(AutoInit.configFor(true, props("redaction" to "raw"))!!.captureRawLocal)
        assertFalse(AutoInit.configFor(true, props("redaction" to "REDACTED"))!!.captureRawLocal)
        assertFalse(AutoInit.configFor(true, props("redaction" to "garbage"))!!.captureRawLocal)
    }

    @Test
    fun `upload url must be http or https`() {
        assertEquals("http://localhost:9091/api", AutoInit.configFor(true, props("uploadUrl" to " http://localhost:9091/api "))!!.uploadUrl)
        assertNull(AutoInit.configFor(true, props("uploadUrl" to "ftp://x"))!!.uploadUrl)
    }

    @Test
    fun `capture level falls back to FULL on an unknown name`() {
        assertEquals(CaptureLevel.ERROR, AutoInit.configFor(true, props("captureLevel" to "ERROR"))!!.captureLevel)
        assertEquals(CaptureLevel.FULL, AutoInit.configFor(true, props("captureLevel" to "nope"))!!.captureLevel)
    }
}
