package com.exoplayerprofiler.internal.live

import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.security.MessageDigest
import java.util.Base64

/**
 * A one-connection WebSocket server for tests. It performs the upgrade with its own SHA-1 (not
 * the client's helper), then runs [body] with a [Peer] for the connection.
 */
internal class FakeWsServer(
    private val accept: ((key: String) -> String)? = null,
    private val body: Peer.() -> Unit,
) : Closeable {

    private val server = ServerSocket(0, 5, InetAddress.getLoopbackAddress())
    private var socket: Socket? = null
    private val thread = Thread(::serve, "fake-ws-server").apply { isDaemon = true; start() }

    val url: String get() = "ws://127.0.0.1:${server.localPort}/ingest"

    private fun serve() {
        try {
            val s = server.accept()
            socket = s
            s.use {
                val input = BufferedInputStream(s.getInputStream())
                val output = s.getOutputStream()
                val headers = readHeaders(input)
                val key = headers["sec-websocket-key"] ?: throw IOException("no key")
                val reply = accept?.invoke(key) ?: ("HTTP/1.1 101 Switching Protocols\r\n" +
                    "Upgrade: websocket\r\nConnection: Upgrade\r\n" +
                    "Sec-WebSocket-Accept: ${independentAccept(key)}\r\n\r\n")
                output.write(reply.toByteArray(Charsets.US_ASCII))
                output.flush()
                Peer(input, output).body()
            }
        } catch (_: IOException) {
            // The client closed the connection or the test is over.
        }
    }

    override fun close() {
        // Nobody connected: closing the listener unblocks accept(). Otherwise let the body finish
        // reading what the client already sent (the client has closed its end) before the socket goes.
        if (socket == null) runCatching { server.close() }
        thread.join(2_000)
        runCatching { socket?.close() }
        runCatching { server.close() }
    }

    private fun readHeaders(input: InputStream): Map<String, String> {
        val headers = HashMap<String, String>()
        while (true) {
            val line = readLine(input)
            if (line.isEmpty()) return headers
            val colon = line.indexOf(':')
            if (colon > 0) headers[line.substring(0, colon).trim().lowercase()] = line.substring(colon + 1).trim()
        }
    }

    private fun readLine(input: InputStream): String {
        val line = ByteArrayOutputStream()
        while (true) {
            val b = input.read()
            if (b < 0) throw IOException("EOF in header")
            if (b == '\n'.code) break
            if (b != '\r'.code) line.write(b)
        }
        return line.toString(Charsets.US_ASCII.name())
    }

    companion object {
        fun independentAccept(key: String): String {
            val sha = MessageDigest.getInstance("SHA-1")
                .digest((key + "258EAFA5-E914-47DA-95CA-C5AB0DC85B11").toByteArray(Charsets.US_ASCII))
            return Base64.getEncoder().encodeToString(sha)
        }
    }
}

/** The server side of one connection: reads masked client frames and writes unmasked server frames. */
internal class Peer(private val input: InputStream, private val output: OutputStream) {

    /** Next client text message, or null when the client sends close or disconnects. */
    fun readText(): String? {
        val message = ByteArrayOutputStream()
        while (true) {
            val b0 = input.read()
            if (b0 < 0) return null
            val b1 = input.read()
            if (b1 < 0) return null
            require(b1 and 0x80 != 0) { "client frames must be masked" }
            val opcode = b0 and 0x0F
            var length = (b1 and 0x7F).toLong()
            if (length == 126L) length = ((input.read() shl 8) or input.read()).toLong()
            else if (length == 127L) length = (0 until 8).fold(0L) { acc, _ -> (acc shl 8) or input.read().toLong() }
            val mask = ByteArray(4).also { readFully(it) }
            val payload = ByteArray(length.toInt()).also { readFully(it) }
            for (i in payload.indices) payload[i] = (payload[i].toInt() xor mask[i and 3].toInt()).toByte()
            when (opcode) {
                0x1, 0x0 -> {
                    message.write(payload)
                    if (b0 and 0x80 != 0) return message.toString(Charsets.UTF_8.name())
                }
                0x8 -> return null
                0xA -> Unit
                else -> throw IOException("unexpected client opcode $opcode")
            }
        }
    }

    /** Sends one unmasked text frame, using the 16-bit or 64-bit length form when needed. */
    fun send(text: String) = sendFrame(0x1, text.toByteArray(Charsets.UTF_8))

    /** Sends a control frame (for example ping 0x9 or close 0x8) with a payload. */
    fun sendFrame(opcode: Int, payload: ByteArray) {
        val header = ByteArrayOutputStream()
        header.write(0x80 or opcode)
        val n = payload.size
        when {
            n < 126 -> header.write(n)
            n <= 0xFFFF -> {
                header.write(126)
                header.write(n ushr 8)
                header.write(n and 0xFF)
            }
            else -> {
                header.write(127)
                for (shift in 56 downTo 0 step 8) header.write((n.toLong() ushr shift).toInt() and 0xFF)
            }
        }
        output.write(header.toByteArray())
        output.write(payload)
        output.flush()
    }

    private fun readFully(buffer: ByteArray) {
        var read = 0
        while (read < buffer.size) {
            val n = input.read(buffer, read, buffer.size - read)
            if (n < 0) throw IOException("EOF")
            read += n
        }
    }
}
