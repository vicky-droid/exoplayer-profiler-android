package com.exoplayerprofiler.internal.live

import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class LiveIngestSinkTest {

    private val sessionId = "sess-1234"

    private fun sessionStarted(id: String = sessionId) =
        """{"tMs":0,"wallMs":1,"thread":"main","category":"SESSION","event":"SessionStarted","contentKind":"UNKNOWN","kind":"UNKNOWN","details":{"device":"Google Pixel","sessionId":"$id"}}"""

    private fun event(n: Int) =
        """{"tMs":$n,"wallMs":1,"thread":"main","category":"PLAYBACK","event":"E$n","contentKind":"CONTENT","kind":"UNKNOWN","details":{}}"""

    /** A bridge stand-in: hello gets ok, each batch gets an ack for all its events, bye gets bye. */
    private fun fakeBridge(received: LinkedBlockingQueue<JSONObject>): Peer.() -> Unit = {
        while (true) {
            val text = readText() ?: break
            val msg = JSONObject(text)
            received += msg
            when (msg.getString("type")) {
                "hello" -> send("""{"type":"hello","status":"ok","sessionId":"${msg.getString("sessionId")}"}""")
                "batch" -> send(
                    """{"type":"ack","seq":${msg.getLong("seq")},"accepted":${msg.getJSONArray("events").length()}}""",
                )
                "bye" -> {
                    send("""{"type":"bye","status":"ok","saved":true}""")
                    break
                }
            }
        }
    }

    /** Everything the bridge received, up to and including bye. */
    private fun receiveUntilBye(received: LinkedBlockingQueue<JSONObject>): List<JSONObject> {
        val messages = mutableListOf<JSONObject>()
        while (true) {
            val msg = received.poll(5, TimeUnit.SECONDS) ?: throw AssertionError("no bye within 5 s")
            messages += msg
            if (msg.getString("type") == "bye") return messages
        }
    }

    private fun eventNames(messages: List<JSONObject>): List<String> = messages
        .filter { it.getString("type") == "batch" }
        .flatMap { batch ->
            val events = batch.getJSONArray("events")
            (0 until events.length()).map { events.getJSONObject(it).getString("event") }
        }

    @Test
    fun `streams hello, ordered batches and bye for one session`() {
        val received = LinkedBlockingQueue<JSONObject>()
        FakeWsServer(body = fakeBridge(received)).use { server ->
            val sink = LiveIngestSink(server.url, redacted = true)
            sink.onEvent(sessionStarted())
            for (n in 1..5) sink.onEvent(event(n))
            sink.onSessionEnded(sessionId, "{}")

            val messages = receiveUntilBye(received)
            val hello = messages.first()
            assertEquals("hello", hello.getString("type"))
            assertEquals(sessionId, hello.getString("sessionId"))
            assertEquals(3, hello.getInt("schemaVersion"))
            assertEquals(true, hello.getBoolean("redacted"))
            assertEquals("Google Pixel", hello.getJSONObject("device").getString("model"))
            assertEquals(listOf("SessionStarted", "E1", "E2", "E3", "E4", "E5"), eventNames(messages))
            assertEquals("bye", messages.last().getString("type"))
            assertEquals(0L, sink.droppedCount())
            sink.close()
        }
    }

    @Test
    fun `events before SessionStarted are dropped and counted`() {
        val received = LinkedBlockingQueue<JSONObject>()
        FakeWsServer(body = fakeBridge(received)).use { server ->
            val sink = LiveIngestSink(server.url)
            sink.onEvent(event(0))
            sink.onEvent(event(1))
            sink.onSessionEnded(sessionId, "{}")
            awaitTrue { sink.droppedCount() == 2L }
            assertEquals(2L, sink.droppedCount())
            assertEquals(null, received.poll(200, TimeUnit.MILLISECONDS))
            sink.close()
        }
    }

    @Test
    fun `an unreachable bridge drops the session's events without throwing`() {
        // Port 1 on loopback is closed, so the connect is refused at once.
        val sink = LiveIngestSink("ws://127.0.0.1:1/ingest")
        sink.onEvent(sessionStarted())
        sink.onEvent(event(1))
        sink.onEvent(event(2))
        sink.onSessionEnded(sessionId, "{}")
        awaitTrue { sink.droppedCount() == 3L }
        assertEquals(3L, sink.droppedCount())
        sink.close()
    }

    @Test
    fun `live url must be ws`() {
        assertThrows(IllegalArgumentException::class.java) {
            LiveIngestSink("http://localhost:9090/ingest")
        }
    }

    private fun awaitTrue(predicate: () -> Boolean) {
        val deadline = System.currentTimeMillis() + 5_000
        while (System.currentTimeMillis() < deadline) {
            if (predicate()) return
            Thread.sleep(20)
        }
    }
}
