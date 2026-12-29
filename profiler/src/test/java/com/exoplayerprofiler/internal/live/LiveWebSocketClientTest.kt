package com.exoplayerprofiler.internal.live

import java.io.IOException
import java.net.URI
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class LiveWebSocketClientTest {

    @Test
    fun `accept value matches the RFC 6455 example`() {
        assertEquals("s3pPLMBiTxaQ9kYGzzhZRbK+xOo=", LiveWebSocketClient.expectedAccept("dGhlIHNhbXBsZSBub25jZQ=="))
    }

    @Test
    fun `base64 matches the standard encoding, including padding`() {
        fun b64(s: String) = LiveWebSocketClient.base64(s.toByteArray(Charsets.US_ASCII))
        assertEquals("", b64(""))
        assertEquals("TQ==", b64("M"))
        assertEquals("TWE=", b64("Ma"))
        assertEquals("TWFu", b64("Man"))
        assertEquals("aGVsbG8gd29ybGQ=", b64("hello world"))
    }

    @Test
    fun `sends a masked message that the server reads back exactly, including long and non-ASCII text`() {
        val short = """{"type":"hello","sessionId":"abc","device":{"model":"Pixel ✓"}}"""
        val long = "x".repeat(70_000)
        val received = mutableListOf<String>()
        FakeWsServer(body = {
            repeat(2) { received += readText() ?: "<closed>" }
        }).use { server ->
            LiveWebSocketClient(URI(server.url)).use { client ->
                client.connect()
                client.sendText(short)
                client.sendText(long)
            }
        }
        assertEquals(listOf(short, long), received)
    }

    @Test
    fun `reads server text messages with 16-bit and 64-bit lengths`() {
        val medium = "m".repeat(300)
        val large = "L".repeat(70_000)
        FakeWsServer(body = {
            send(medium)
            send(large)
            readText()
        }).use { server ->
            LiveWebSocketClient(URI(server.url)).use { client ->
                client.connect()
                assertEquals(medium, client.readText())
                assertEquals(large, client.readText())
            }
        }
    }

    @Test
    fun `answers a ping and still returns the next text message`() {
        FakeWsServer(body = {
            sendFrame(0x9, "keepalive".toByteArray())
            send("after ping")
            readText()
        }).use { server ->
            LiveWebSocketClient(URI(server.url)).use { client ->
                client.connect()
                assertEquals("after ping", client.readText())
            }
        }
    }

    @Test
    fun `a server close returns null`() {
        FakeWsServer(body = {
            sendFrame(0x8, ByteArray(0))
            readText()
        }).use { server ->
            LiveWebSocketClient(URI(server.url)).use { client ->
                client.connect()
                assertNull(client.readText())
            }
        }
    }

    @Test
    fun `a wrong Sec-WebSocket-Accept fails the connect`() {
        FakeWsServer(accept = { _ ->
            "HTTP/1.1 101 Switching Protocols\r\nUpgrade: websocket\r\nConnection: Upgrade\r\n" +
                "Sec-WebSocket-Accept: AAAAAAAAAAAAAAAAAAAAAAAAAAA=\r\n\r\n"
        }, body = {}).use { server ->
            LiveWebSocketClient(URI(server.url)).use { client ->
                val error = assertThrows(IOException::class.java) { client.connect() }
                assertTrue(error.message!!.contains("Sec-WebSocket-Accept"))
            }
        }
    }

    @Test
    fun `a refused upgrade fails the connect`() {
        FakeWsServer(accept = { _ -> "HTTP/1.1 404 Not Found\r\nContent-Length: 0\r\n\r\n" }, body = {}).use { server ->
            LiveWebSocketClient(URI(server.url)).use { client ->
                assertThrows(IOException::class.java) { client.connect() }
            }
        }
    }

    @Test
    fun `only ws urls are accepted`() {
        LiveWebSocketClient(URI("wss://example.com/ingest")).use { client ->
            assertThrows(IllegalArgumentException::class.java) { client.connect() }
        }
    }
}
