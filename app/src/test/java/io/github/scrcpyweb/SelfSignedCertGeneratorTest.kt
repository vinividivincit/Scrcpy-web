package io.github.scrcpyweb

import io.github.scrcpyweb.server.SelfSignedCertGenerator
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.security.SecureRandom
import java.security.cert.X509Certificate
import javax.net.ssl.SSLContext
import javax.net.ssl.TrustManager
import javax.net.ssl.X509TrustManager
import kotlin.concurrent.thread

class SelfSignedCertGeneratorTest {

    @Test
    fun generatesValidX509v3CertAndCompletesTlsHandshake() {
        val material = SelfSignedCertGenerator.generate(listOf("192.168.1.42"))
        val cert = material.certificate
        cert.checkValidity()
        cert.verify(cert.publicKey)
        assertEquals(3, cert.version)

        val sanEntries = cert.subjectAlternativeNames.map { it[1].toString() }
        assertTrue(sanEntries.contains("localhost"))
        assertTrue(sanEntries.contains("127.0.0.1"))
        assertTrue(sanEntries.contains("192.168.1.42"))

        // Verify real TLS handshake works
        val serverSocket = material.sslContext.serverSocketFactory.createServerSocket(0)
        val port = serverSocket.localPort
        var serverReceived = ""

        val t = thread {
            serverSocket.use { srv ->
                srv.accept().use { sock ->
                    val buf = ByteArray(4)
                    val n = sock.getInputStream().read(buf)
                    serverReceived = String(buf, 0, n)
                    sock.getOutputStream().write("pong".toByteArray())
                    sock.getOutputStream().flush()
                }
            }
        }

        val trustAll = arrayOf<TrustManager>(object : X509TrustManager {
            override fun checkClientTrusted(chain: Array<X509Certificate>?, authType: String?) {}
            override fun checkServerTrusted(chain: Array<X509Certificate>?, authType: String?) {}
            override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
        })
        val clientCtx = SSLContext.getInstance("TLS").apply {
            init(null, trustAll, SecureRandom())
        }
        clientCtx.socketFactory.createSocket("127.0.0.1", port).use { sock ->
            sock.getOutputStream().write("ping".toByteArray())
            sock.getOutputStream().flush()
            val buf = ByteArray(4)
            val n = sock.getInputStream().read(buf)
            assertEquals("pong", String(buf, 0, n))
        }
        t.join(3000)
        assertEquals("ping", serverReceived)
    }
}
