package com.exoplayerprofiler.internal.live

import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.EOFException
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.net.URI
import java.security.MessageDigest
import java.security.SecureRandom

/**
 * A minimal WebSocket client (RFC 6455) for the profiler's live ingest socket. It exists so the
 * profiler adds no network dependency.
 *
 * Scope is deliberately small: `ws://` only (no TLS), text messages only, no extensions, and no
 * binary frames. Pings are answered; a close from the server ends [readText] with null.
 * Not thread-safe: one thread at a time.
 */
internal class LiveWebSocketClient(
    private val uri: URI,
    private val connectTimeoutMs: Int = 3_000,
    private val readTimeoutMs: Int = 5_000,
) : Closeable {

    private var socket: Socket? = null
    private var input: InputStream? = null
    private var output: OutputStream? = null
    private val random = SecureRandom()

    /** Opens the TCP connection and completes the HTTP upgrade. Throws IOException when refused. */
    fun connect() {
        require(uri.scheme == "ws") { "live url must start with ws://" }
        val host = uri.host ?: throw IOException("live url has no host")
        val port = if (uri.port == -1) 80 else uri.port
        val path = (uri.rawPath?.takeIf { it.isNotEmpty() } ?: "/") + (uri.rawQuery?.let { "?$it" } ?: "")

        val s = Socket()
        s.connect(InetSocketAddress(host, port), connectTimeoutMs)
        s.soTimeout = readTimeoutMs
        s.tcpNoDelay = true
        socket = s
        val inp = BufferedInputStream(s.getInputStream())
        val out = s.getOutputStream()
        input = inp
        output = out

        val key = base64(ByteArray(16).also { random.nextBytes(it) })
        val request = "GET $path HTTP/1.1\r\n" +
            "Host: $host:$port\r\n" +
            "Upgrade: websocket\r\n" +
            "Connection: Upgrade\r\n" +
            "Sec-WebSocket-Key: $key\r\n" +
            "Sec-WebSocket-Version: 13\r\n\r\n"
        out.write(request.toByteArray(Charsets.US_ASCII))
        out.flush()

        val statusLine = readAsciiLine(inp)
        if (!statusLine.startsWith("HTTP/1.1 101")) throw IOException("upgrade refused: $statusLine")
        var accept: String? = null
        while (true) {
            val line = readAsciiLine(inp)
            if (line.isEmpty()) break
            val colon = line.indexOf(':')
            if (colon > 0 && line.substring(0, colon).trim().equals("Sec-WebSocket-Accept", ignoreCase = true)) {
                accept = line.substring(colon + 1).trim()
            }
        }
        if (accept != expectedAccept(key)) throw IOException("bad Sec-WebSocket-Accept")
    }

    /** Sends one text message as a single masked frame. */
    fun sendText(text: String) {
        writeFrame(OPCODE_TEXT, text.toByteArray(Charsets.UTF_8))
    }

    /**
     * Waits for the next text message. Returns null when the server closes the connection.
     * Throws [java.net.SocketTimeoutException] when nothing arrives within the read timeout.
     */
    fun readText(): String? {
        val inp = input ?: throw IOException("not connected")
        val message = ByteArrayOutputStream()
        while (true) {
            val b0 = inp.read()
            if (b0 < 0) return null
            val fin = b0 and 0x80 != 0
            val opcode = b0 and 0x0F
            val b1 = readByte(inp)
            var length = (b1 and 0x7F).toLong()
            if (length == 126L) {
                val ext = readBytes(inp, 2)
                length = ((ext[0].toInt() and 0xFF) shl 8 or (ext[1].toInt() and 0xFF)).toLong()
            } else if (length == 127L) {
                length = readBytes(inp, 8).fold(0L) { acc, b -> (acc shl 8) or (b.toLong() and 0xFF) }
            }
            if (length > MAX_MESSAGE_BYTES) throw IOException("frame too large: $length bytes")
            // Server frames are unmasked (RFC 6455 section 5.1); a masked one is tolerated by unmasking.
            val mask = if (b1 and 0x80 != 0) readBytes(inp, 4) else null
            val payload = readBytes(inp, length.toInt())
            if (mask != null) for (i in payload.indices) payload[i] = (payload[i].toInt() xor mask[i and 3].toInt()).toByte()

            when (opcode) {
                OPCODE_TEXT, OPCODE_CONTINUATION -> {
                    message.write(payload)
                    if (fin) return message.toString(Charsets.UTF_8.name())
                }
                OPCODE_CLOSE -> {
                    runCatching { writeFrame(OPCODE_CLOSE, ByteArray(0)) }
                    return null
                }
                OPCODE_PING -> writeFrame(OPCODE_PONG, payload)
                OPCODE_PONG -> Unit
                else -> throw IOException("unsupported opcode $opcode")
            }
        }
    }

    override fun close() {
        runCatching { writeFrame(OPCODE_CLOSE, ByteArray(0)) }
        runCatching { socket?.close() }
        socket = null
        input = null
        output = null
    }

    private fun writeFrame(opcode: Int, payload: ByteArray) {
        val out = output ?: throw IOException("not connected")
        val header = ByteArrayOutputStream()
        header.write(0x80 or opcode) // FIN set: every frame we send is complete
        val length = payload.size
        when {
            length < 126 -> header.write(0x80 or length)
            length <= 0xFFFF -> {
                header.write(0x80 or 126)
                header.write(length ushr 8)
                header.write(length and 0xFF)
            }
            else -> {
                header.write(0x80 or 127)
                for (shift in 56 downTo 0 step 8) header.write((length.toLong() ushr shift).toInt() and 0xFF)
            }
        }
        val mask = ByteArray(4).also { random.nextBytes(it) }
        header.write(mask)
        val masked = ByteArray(length) { i -> (payload[i].toInt() xor mask[i and 3].toInt()).toByte() }
        out.write(header.toByteArray())
        out.write(masked)
        out.flush()
    }

    private fun readAsciiLine(inp: InputStream): String {
        val line = ByteArrayOutputStream()
        while (true) {
            val b = readByte(inp)
            if (b == '\n'.code) break
            if (line.size() > MAX_HEADER_LINE) throw IOException("HTTP header line too long")
            if (b != '\r'.code) line.write(b)
        }
        return line.toString(Charsets.US_ASCII.name())
    }

    private fun readByte(inp: InputStream): Int {
        val b = inp.read()
        if (b < 0) throw EOFException("connection closed")
        return b
    }

    private fun readBytes(inp: InputStream, count: Int): ByteArray {
        val buffer = ByteArray(count)
        var read = 0
        while (read < count) {
            val n = inp.read(buffer, read, count - read)
            if (n < 0) throw EOFException("connection closed")
            read += n
        }
        return buffer
    }

    internal companion object {
        const val OPCODE_CONTINUATION = 0x0
        const val OPCODE_TEXT = 0x1
        const val OPCODE_CLOSE = 0x8
        const val OPCODE_PING = 0x9
        const val OPCODE_PONG = 0xA

        /** Largest single message accepted. A batch of events is far below this. */
        const val MAX_MESSAGE_BYTES = 8L * 1024 * 1024
        private const val MAX_HEADER_LINE = 8 * 1024
        private const val GUID = "258EAFA5-E914-47DA-95CA-C5AB0DC85B11"

        /** The Sec-WebSocket-Accept value the server must return for [key] (RFC 6455 section 4.2.2). */
        fun expectedAccept(key: String): String {
            val digest = MessageDigest.getInstance("SHA-1").digest((key + GUID).toByteArray(Charsets.US_ASCII))
            return base64(digest)
        }

        private const val BASE64_ALPHABET = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/"

        /**
         * Standard base64 with padding. Written out because java.util.Base64 needs API 26 and this
         * library supports API 24.
         */
        internal fun base64(bytes: ByteArray): String {
            val out = StringBuilder((bytes.size + 2) / 3 * 4)
            var i = 0
            while (i < bytes.size) {
                val b0 = bytes[i].toInt() and 0xFF
                val hasB1 = i + 1 < bytes.size
                val hasB2 = i + 2 < bytes.size
                val b1 = if (hasB1) bytes[i + 1].toInt() and 0xFF else 0
                val b2 = if (hasB2) bytes[i + 2].toInt() and 0xFF else 0
                val n = (b0 shl 16) or (b1 shl 8) or b2
                out.append(BASE64_ALPHABET[(n shr 18) and 63])
                out.append(BASE64_ALPHABET[(n shr 12) and 63])
                out.append(if (hasB1) BASE64_ALPHABET[(n shr 6) and 63] else '=')
                out.append(if (hasB2) BASE64_ALPHABET[n and 63] else '=')
                i += 3
            }
            return out.toString()
        }
    }
}
