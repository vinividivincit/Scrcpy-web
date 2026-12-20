package io.github.scrcpyweb

import io.github.scrcpyweb.server.AuthManager
import io.github.scrcpyweb.server.EmbeddedWebServer
import io.github.scrcpyweb.server.WebServerListener
import io.github.scrcpyweb.server.WebSocketConnection
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.DataInputStream
import java.net.Socket
import java.nio.charset.StandardCharsets
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class WebSocketServerTest {

    @Test
    fun servesHttpInfoAuthenticatesAndUpgradesWebSocket() {
        val auth = AuthManager(initialRequirePin = true)
        val connectedLatch = CountDownLatch(1)
        val binaryLatch = CountDownLatch(1)
        var receivedBinary = ByteArray(0)

        val sampleCaPem = "-----BEGIN CERTIFICATE-----\nTEST\n-----END CERTIFICATE-----\n".toByteArray()
        val server = EmbeddedWebServer(
            httpPort = 0,
            httpsPort = 0,
            sslContext = null,
            authManager = auth,
            assetLoader = { path -> if (path == "index.html") "<h1>ok</h1>".toByteArray() else null },
            listener = object : WebServerListener {
                override fun onClientConnected(client: WebSocketConnection) {
                    connectedLatch.countDown()
                }
                override fun onClientDisconnected(client: WebSocketConnection) {}
                override fun onClientBinaryMessage(client: WebSocketConnection, data: ByteArray) {
                    receivedBinary = data
                    binaryLatch.countDown()
                }
                override fun onClientTextMessage(client: WebSocketConnection, text: String) {}
            },
            caCertPem = sampleCaPem
        )

        server.start()
        try {
            val port = server.actualHttpPort
            // 1. Check /api/info
            Socket("127.0.0.1", port).use { s ->
                s.getOutputStream().write("GET /api/info HTTP/1.1\r\nHost: localhost\r\n\r\n".toByteArray())
                val resp = s.getInputStream().readBytes().toString(StandardCharsets.UTF_8)
                assertTrue(resp.contains("200 OK"))
                assertTrue(resp.contains("\"requirePin\":true"))
            }

            // 1b. Check /ca.crt download route
            Socket("127.0.0.1", port).use { s ->
                s.getOutputStream().write("GET /ca.crt HTTP/1.1\r\nHost: localhost\r\n\r\n".toByteArray())
                val resp = s.getInputStream().readBytes().toString(StandardCharsets.UTF_8)
                assertTrue(resp.contains("200 OK"))
                assertTrue(resp.contains("application/x-x509-ca-cert"))
                assertTrue(resp.contains("-----BEGIN CERTIFICATE-----"))
            }

            // 2. Authenticate with PIN
            val token = (auth.authenticateWithPin("127.0.0.1", auth.currentPin) as AuthManager.AuthResult.Success).token

            // 3. Upgrade to WebSocket and send a masked binary frame
            Socket("127.0.0.1", port).use { s ->
                val out = s.getOutputStream()
                val req = "GET /ws?token=$token HTTP/1.1\r\n" +
                    "Host: localhost\r\n" +
                    "Upgrade: websocket\r\n" +
                    "Connection: Upgrade\r\n" +
                    "Sec-WebSocket-Key: dGhlIHNhbXBsZSBub25jZQ==\r\n" +
                    "Sec-WebSocket-Version: 13\r\n\r\n"
                out.write(req.toByteArray(StandardCharsets.US_ASCII))
                out.flush()

                val dis = DataInputStream(s.getInputStream())
                val sb = StringBuilder()
                while (!sb.endsWith("\r\n\r\n")) {
                    sb.append(dis.readByte().toInt().toChar())
                }
                assertTrue(sb.toString().contains("101 Switching Protocols"))
                assertTrue(sb.toString().contains("s3pPLMBiTxaQ9kYGzzhZRbK+xOo="))
                assertTrue(connectedLatch.await(3, TimeUnit.SECONDS))

                // Send masked binary payload [0x03, 0x0b]
                val payload = byteArrayOf(0x03, 0x0b)
                val mask = byteArrayOf(0x12, 0x34, 0x56, 0x78)
                out.write(0x82) // FIN + binary
                out.write(0x80 or payload.size) // masked + length
                out.write(mask)
                for (i in payload.indices) {
                    out.write(payload[i].toInt() xor mask[i and 3].toInt())
                }
                out.flush()

                assertTrue(binaryLatch.await(3, TimeUnit.SECONDS))
                assertArrayEquals(payload, receivedBinary)
            }
        } finally {
            server.stop()
        }
    }

    @Test
    fun computeAcceptKeyMatchesRfc6455Vector() {
        assertEquals(
            "s3pPLMBiTxaQ9kYGzzhZRbK+xOo=",
            WebSocketConnection.computeAcceptKey("dGhlIHNhbXBsZSBub25jZQ==")
        )
    }
}
