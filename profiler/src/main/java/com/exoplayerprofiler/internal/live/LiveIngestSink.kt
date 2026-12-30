package com.exoplayerprofiler.internal.live

import android.util.Log
import com.exoplayerprofiler.ProfilerSink
import com.exoplayerprofiler.internal.Health
import java.io.IOException
import java.net.URI
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import org.json.JSONObject

/**
 * Streams each session to the bridge's live ingest socket (`ws://host:port/ingest`) while it is
 * recorded. Protocol: `hello` when the session starts, `batch` messages carrying event JSON in
 * order (each acked by the bridge), and `bye` when the session ends.
 *
 * Events are queued by the writer thread and sent by one background thread, so the network never
 * blocks recording. A full queue, a refused connection or a failed batch drops events and is
 * counted in [droppedCount]. The file and upload sinks are not affected. Each session opens its own
 * connection, so a connection lost in one session does not affect the next.
 *
 * @param redacted sent in the hello; false only when raw URIs are being captured.
 */
internal class LiveIngestSink(
    liveUrl: String,
    private val redacted: Boolean = true,
    private val clientFactory: (URI) -> LiveWebSocketClient = { LiveWebSocketClient(it) },
) : ProfilerSink {

    private val uri: URI = URI(liveUrl).also { require(it.scheme == "ws") { "liveUrl must start with ws://" } }
    private val queue = LinkedBlockingQueue<Item>(QUEUE_CAPACITY)
    private val dropped = AtomicLong()

    init {
        Thread(::runLoop, "ExoProfiler-live").apply { isDaemon = true; start() }
    }

    /** Events that were not delivered: queue full, no open connection for the session, or a failed batch. */
    fun droppedCount(): Long = dropped.get()

    override fun onEvent(eventJson: String) {
        if (!queue.offer(Item.Event(eventJson))) dropped.incrementAndGet()
    }

    override fun onSessionEnded(sessionId: String, sessionJson: String) {
        // When the queue is full the bye is lost; the bridge then saves the session when the socket closes.
        queue.offer(Item.SessionEnd)
    }

    /** Sends what is queued, then stops the sender thread. Called when the sink is replaced. */
    fun close() {
        queue.offer(Item.Stop, 1, TimeUnit.SECONDS)
    }

    private fun runLoop() {
        var connection: Connection? = null
        val pending = ArrayList<String>()

        fun flush() {
            if (pending.isEmpty()) return
            val open = connection
            if (open == null) {
                dropped.addAndGet(pending.size.toLong())
            } else {
                val accepted = try {
                    open.sendBatch(pending)
                } catch (e: Exception) {
                    Health.record("live.batch", e, Health.Kind.SINK)
                    -1
                }
                if (accepted < 0) {
                    open.close()
                    connection = null
                    dropped.addAndGet(pending.size.toLong())
                } else {
                    dropped.addAndGet((pending.size - accepted).toLong())
                }
            }
            pending.clear()
        }

        while (true) {
            val batch = ArrayList<Item>()
            batch += queue.take()
            queue.drainTo(batch, MAX_BATCH - 1)
            var stop = false
            for (item in batch) {
                when (item) {
                    is Item.Event -> {
                        val started = sessionStarted(item.json)
                        if (started != null) {
                            flush()
                            connection?.close()
                            connection = openSession(started.first, started.second)
                        }
                        if (connection == null) dropped.incrementAndGet() else pending += item.json
                        if (pending.size >= MAX_BATCH) flush()
                    }
                    is Item.SessionEnd -> {
                        flush()
                        connection?.let { open ->
                            try { open.finish() } catch (e: Exception) { Health.record("live.bye", e, Health.Kind.SINK) }
                            open.close()
                        }
                        connection = null
                    }
                    is Item.Stop -> {
                        stop = true
                        break
                    }
                }
            }
            flush()
            if (stop) {
                connection?.close()
                return
            }
        }
    }

    /** Connects and sends hello. Returns null, and logs once, when the bridge cannot be reached. */
    private fun openSession(sessionId: String, device: String): Connection? = try {
        val client = clientFactory(uri)
        try {
            client.connect()
            client.sendText(hello(sessionId, device))
            val reply = JSONObject(client.readText() ?: throw IOException("closed before hello reply"))
            if (reply.optString("type") != "hello" || reply.optString("status") != "ok") {
                throw IOException("hello refused: ${reply.optString("code", reply.optString("type"))}")
            }
            Connection(client)
        } catch (e: Exception) {
            client.close()
            throw e
        }
    } catch (e: Exception) {
        Log.w(TAG, "Live feed unavailable for session ${sessionId.take(8)}: ${e.message}")
        Health.record("live.connect", e, Health.Kind.SINK)
        null
    }

    private fun hello(sessionId: String, device: String): String = JSONObject()
        .put("type", "hello")
        .put("sessionId", sessionId)
        .put("schemaVersion", 3)
        .put("redacted", redacted)
        .put("device", JSONObject().put("model", device))
        .put("config", JSONObject())
        .toString()

    /** The (sessionId, device) pair when [json] is the SessionStarted event, otherwise null. */
    private fun sessionStarted(json: String): Pair<String, String>? {
        if (!json.contains("SessionStarted")) return null
        return try {
            val obj = JSONObject(json)
            if (obj.optString("category") != "SESSION" || obj.optString("event") != "SessionStarted") return null
            val details = obj.optJSONObject("details") ?: return null
            val id = details.optString("sessionId").takeIf { it.isNotBlank() } ?: return null
            id to details.optString("device")
        } catch (e: Exception) {
            null
        }
    }

    /** One open socket for one session. Used only on the sender thread. */
    private inner class Connection(private val client: LiveWebSocketClient) {
        private var seq = 0L

        /** Sends one batch and waits for its ack. Returns the accepted count, or -1 when the batch failed. */
        fun sendBatch(events: List<String>): Int {
            seq += 1
            client.sendText("""{"type":"batch","seq":$seq,"events":[${events.joinToString(",")}]}""")
            var result = -1
            awaitReply { reply ->
                when {
                    reply.optString("type") == "ack" && reply.optLong("seq") == seq -> {
                        result = reply.optInt("accepted", 0)
                        true
                    }
                    else -> false
                }
            }
            return result
        }

        fun finish() {
            client.sendText("""{"type":"bye"}""")
            awaitReply { it.optString("type") == "bye" }
        }

        fun close() = client.close()

        /** Reads replies until [accept] matches, the server closes, or it reports an error. */
        private fun awaitReply(accept: (JSONObject) -> Boolean) {
            repeat(MAX_REPLIES) {
                val text = client.readText() ?: return
                val reply = JSONObject(text)
                if (reply.optString("type") == "error") {
                    Log.w(TAG, "Live feed error: ${reply.optString("code")}")
                    return
                }
                if (accept(reply)) return
            }
        }
    }

    private sealed interface Item {
        class Event(val json: String) : Item
        object SessionEnd : Item
        object Stop : Item
    }

    internal companion object {
        private const val TAG = "ExoProfiler.Live"
        private const val QUEUE_CAPACITY = 10_000
        private const val MAX_BATCH = 200
        private const val MAX_REPLIES = 20
    }
}
