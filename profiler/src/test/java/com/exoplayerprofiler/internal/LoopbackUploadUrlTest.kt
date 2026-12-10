package com.exoplayerprofiler.internal

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** The unredacted URIs may only be delivered to an endpoint on this machine. */
class LoopbackUploadUrlTest {

    @Test
    fun `loopback hosts are accepted`() {
        assertTrue(isLoopbackUploadUrl("http://localhost:9091/api/v3/sessions"))
        assertTrue(isLoopbackUploadUrl("https://localhost/api/v3/sessions"))
        assertTrue(isLoopbackUploadUrl("http://127.0.0.1:9091/api/v3/sessions"))
        assertTrue(isLoopbackUploadUrl("http://127.0.0.5:9091/api/v3/sessions"))
        assertTrue(isLoopbackUploadUrl("http://[::1]:9091/api/v3/sessions"))
    }

    @Test
    fun `remote and missing hosts are refused`() {
        assertFalse(isLoopbackUploadUrl("https://example.com/api/v3/sessions"))
        assertFalse(isLoopbackUploadUrl("http://192.168.1.10:9091/api/v3/sessions"))
        assertFalse(isLoopbackUploadUrl("http://localhost.evil.com/api/v3/sessions"))
        assertFalse(isLoopbackUploadUrl("not a url"))
        assertFalse(isLoopbackUploadUrl(null))
        assertFalse(isLoopbackUploadUrl(""))
    }
}
