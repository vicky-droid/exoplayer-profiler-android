package com.exoplayerprofiler.internal.live

import java.net.URI
import java.util.UUID
import java.util.concurrent.TimeUnit
import org.json.JSONObject
import org.junit.Assume
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Runs against a real bridge. Skipped unless EXOPROFILER_LIVE_TEST_URL is set, for example
 * `EXOPROFILER_LIVE_TEST_URL=ws://127.0.0.1:9090/ingest ./gradlew :profiler:testDebugUnitTest`.
 * Sessions it sends have ids starting with `host-live-validate-`.
 */
class LiveBridgeIntegrationTest {

    private val url: String? = System.getenv("EXOPROFILER_LIVE_TEST_URL")?.takeIf { it.isNotBlank() }

    private fun sessionStarted(id: String) =
        """{"tMs":0,"wallMs":1,"thread":"main","category":"SESSION","event":"SessionStarted","contentKind":"UNKNOWN","kind":"UNKNOWN","details":{"device":"Host Test","sessionId":"$id"}}"""

    private fun event(n: Int) =
        """{"tMs":$n,"wallMs":1,"thread":"main","category":"PLAYBACK","event":"Live$n","contentKind":"CONTENT","kind":"UNKNOWN","details":{}}"""

    @Test
    fun `the client gets hello, ack and bye replies from the real bridge`() {
        Assume.assumeTrue("set EXOPROFILER_LIVE_TEST_URL to run", url != null)
        val id = "host-live-validate-" + UUID.randomUUID()
        LiveWebSocketClient(URI(url!!)).use { client ->
            client.connect()
            client.sendText(JSONObject().put("type", "hello").put("sessionId", id).put("schemaVersion", 3)
                .put("redacted", true).put("device", JSONObject().put("model", "Host Test")).put("config", JSONObject()).toString())
            val hello = JSONObject(client.readText()!!)
            assertEquals("hello", hello.getString("type"))
            assertEquals("ok", hello.getString("status"))

            val events = listOf(sessionStarted(id), event(1), event(2))
            client.sendText("""{"type":"batch","seq":1,"events":[${events.joinToString(",")}]}""")
            val ack = JSONObject(client.readText()!!)
            assertEquals("ack", ack.getString("type"))
            assertEquals(1L, ack.getLong("seq"))
            assertEquals(3, ack.getInt("accepted"))

            client.sendText("""{"type":"bye"}""")
            val bye = JSONObject(client.readText()!!)
            assertEquals("bye", bye.getString("type"))
            assertEquals("ok", bye.getString("status"))
            assertTrue("bridge should save the session", bye.getBoolean("saved"))
        }
    }

    @Test
    fun `the sink delivers a whole session to the real bridge without drops`() {
        Assume.assumeTrue("set EXOPROFILER_LIVE_TEST_URL to run", url != null)
        val id = "host-live-validate-" + UUID.randomUUID()
        val sink = LiveIngestSink(url!!, redacted = true)
        sink.onEvent(sessionStarted(id))
        for (n in 1..250) sink.onEvent(event(n)) // more than one batch
        sink.onSessionEnded(id, "{}")
        // The sink sends on its own thread. Closing it waits for the queue to drain before the socket closes.
        sink.close()
        val deadline = System.currentTimeMillis() + TimeUnit.SECONDS.toMillis(10)
        while (System.currentTimeMillis() < deadline && sink.droppedCount() == 0L && !sessionSaved(id)) Thread.sleep(100)
        assertEquals("no live events may be dropped", 0L, sink.droppedCount())
        assertTrue("bridge should save session $id", sessionSaved(id))
    }

    private fun sessionSaved(id: String): Boolean {
        val file = java.io.File(System.getProperty("user.home"), "Library/Application Support/ExoProfiler/uploads/$id.json")
        return file.exists()
    }
}
