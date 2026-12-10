package com.exoplayerprofiler

import java.io.File
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.util.Collections
import java.util.concurrent.Executors
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class HttpUploadSinkTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private lateinit var server: ServerSocket
    private lateinit var profilerDir: File
    private val received = Collections.synchronizedList(mutableListOf<Received>())
    @Volatile private var status = 200

    private data class Received(val body: String, val session: String?, val auth: String?, val contentType: String?)

    @Before
    fun setUp() {
        profilerDir = tmp.newFolder("playback_profiler")
        server = ServerSocket(0, 50, InetSocketAddress("127.0.0.1", 0).address)
        Thread {
            while (!server.isClosed) {
                try {
                    server.accept().use { handle(it) }
                } catch (_: Exception) {
                    // Socket closed in tearDown.
                }
            }
        }.apply { isDaemon = true }.start()
    }

    /** Minimal HTTP/1.1 reader: enough for one POST per connection. */
    private fun handle(socket: java.net.Socket) {
        val input = socket.getInputStream().bufferedReader(Charsets.ISO_8859_1)
        input.readLine() // request line
        val headers = mutableMapOf<String, String>()
        while (true) {
            val line = input.readLine() ?: break
            if (line.isEmpty()) break
            val idx = line.indexOf(':')
            if (idx > 0) headers[line.substring(0, idx).trim().lowercase()] = line.substring(idx + 1).trim()
        }
        val length = headers["content-length"]?.toInt() ?: 0
        val buf = CharArray(length)
        var read = 0
        while (read < length) {
            val n = input.read(buf, read, length - read)
            if (n < 0) break
            read += n
        }
        received.add(
            Received(
                body = String(buf, 0, read).toByteArray(Charsets.ISO_8859_1).toString(Charsets.UTF_8),
                session = headers["x-profiler-session"],
                auth = headers["authorization"],
                contentType = headers["content-type"],
            ),
        )
        val response = "HTTP/1.1 $status X\r\nContent-Length: 0\r\nConnection: close\r\n\r\n"
        socket.getOutputStream().write(response.toByteArray(Charsets.ISO_8859_1))
        socket.getOutputStream().flush()
    }

    @After
    fun tearDown() {
        server.close()
    }

    private fun url() = "http://127.0.0.1:${server.localPort}/sessions"

    private fun sink(headers: Map<String, String> = emptyMap()) = HttpUploadSink(
        url(),
        headers,
        profilerDir,
        Executors.newSingleThreadScheduledExecutor(),
    )

    private fun awaitTrue(timeoutMs: Long = 5_000, condition: () -> Boolean) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (!condition()) {
            if (System.currentTimeMillis() > deadline) throw AssertionError("condition not met in time")
            Thread.sleep(20)
        }
    }

    @Test(expected = IllegalArgumentException::class)
    fun rejectsNonHttpScheme() {
        HttpUploadSink("ftp://example.test/x", emptyMap(), profilerDir, Executors.newSingleThreadScheduledExecutor())
    }

    @Test
    fun postsSessionJsonWithHeadersAndClearsStagedFiles() {
        val s = sink(mapOf("Authorization" to "Bearer t0ken"))
        s.onSessionEnded("abc", "{\"x\":1}")

        awaitTrue { received.size == 1 }
        awaitTrue { profilerDir.listFiles()?.none { it.name.startsWith("upload_") } == true }

        val r = received.single()
        assertEquals("{\"x\":1}", r.body)
        assertEquals("abc", r.session)
        assertEquals("Bearer t0ken", r.auth)
        assertTrue(r.contentType!!.startsWith("application/json"))
        s.close()
    }

    @Test
    fun permanentClientErrorIsNotRetried() {
        status = 400
        val s = sink()
        s.onSessionEnded("bad", "{}")

        awaitTrue { profilerDir.listFiles()?.none { it.name.startsWith("upload_") } == true }
        Thread.sleep(200)
        assertEquals(1, received.size)
        s.close()
    }

    @Test
    fun markerFromEarlierRunIsSentWhenSinkIsCreated() {
        File(profilerDir, "upload_old.json").writeText("{\"old\":true}")
        File(profilerDir, "upload_old.pending").writeText("old")

        val s = sink()

        awaitTrue { received.size == 1 }
        assertEquals("{\"old\":true}", received.single().body)
        awaitTrue { !File(profilerDir, "upload_old.pending").exists() }
        assertFalse(File(profilerDir, "upload_old.json").exists())
        s.close()
    }
}
