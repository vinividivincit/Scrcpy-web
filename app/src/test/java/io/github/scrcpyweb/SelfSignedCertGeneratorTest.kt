package io.github.scrcpyweb

import io.github.scrcpyweb.server.SelfSignedCertGenerator
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.security.KeyStore
import java.security.SecureRandom
import javax.net.ssl.SSLContext
import javax.net.ssl.TrustManagerFactory
import kotlin.concurrent.thread

class SelfSignedCertGeneratorTest {

    @Test
    fun generatesLocalRootCaAnd365DayLeafVerifiedByRealTrustManager() {
        val material = SelfSignedCertGenerator.generate(listOf("192.168.1.42"))
        val ca = material.caCertificate
        val leaf = material.certificate

        // Verify CA properties
        ca.checkValidity()
        ca.verify(ca.publicKey)
        assertEquals(3, ca.version)
        assertTrue("CA basicConstraints must be >= 0", ca.basicConstraints >= 0)
        assertTrue(material.caPem().startsWith("-----BEGIN CERTIFICATE-----\n"))
        assertTrue(material.caPem().trimEnd().endsWith("-----END CERTIFICATE-----"))

        // Verify leaf properties
        leaf.checkValidity()
        leaf.verify(ca.publicKey)
        assertEquals(3, leaf.version)
        assertEquals("Leaf must not be a CA", -1, leaf.basicConstraints)

        val dayMs = 24L * 60L * 60L * 1000L
        val leafSpanDays = (leaf.notAfter.time - leaf.notBefore.time) / dayMs
        assertTrue("Leaf validity ($leafSpanDays days) must be <= 367 days (under 398d browser limit)", leafSpanDays <= 367L)

        val sanEntries = leaf.subjectAlternativeNames.map { it[1].toString() }
        assertTrue(sanEntries.contains("localhost"))
        assertTrue(sanEntries.contains("127.0.0.1"))
        assertTrue(sanEntries.contains("192.168.1.42"))

        // Real TLS handshake trusting ONLY material.caCertificate (no trust-all stub!)
        val trustStore = KeyStore.getInstance(KeyStore.getDefaultType()).apply {
            load(null, null)
            setCertificateEntry("scrcpyweb-ca", ca)
        }
        val tmf = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm()).apply {
            init(trustStore)
        }
        val clientCtx = SSLContext.getInstance("TLS").apply {
            init(null, tmf.trustManagers, SecureRandom())
        }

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
