package io.github.scrcpyweb.server

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.math.BigInteger
import java.net.InetAddress
import java.nio.charset.StandardCharsets
import java.security.KeyFactory
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.PrivateKey
import java.security.SecureRandom
import java.security.Signature
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.security.spec.ECGenParameterSpec
import java.security.spec.PKCS8EncodedKeySpec
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SSLContext

/**
 * Pure-Kotlin/JDK ECDSA P-256 self-signed X.509 v3 certificate generator with
 * Subject Alternative Names (localhost, 127.0.0.1, ::1, and LAN IPv4 addresses).
 * Zero BouncyCastle dependency.
 */
object SelfSignedCertGenerator {

    private const val CERT_FILE = "scrcpyweb_tls.der"
    private const val KEY_FILE = "scrcpyweb_tls.pk8"
    private const val IPS_FILE = "scrcpyweb_tls.ips"

    // OIDs
    private val OID_ECDSA_WITH_SHA256 = intArrayOf(1, 2, 840, 10045, 4, 3, 2)
    private val OID_COMMON_NAME = intArrayOf(2, 5, 4, 3)
    private val OID_BASIC_CONSTRAINTS = intArrayOf(2, 5, 29, 19)
    private val OID_KEY_USAGE = intArrayOf(2, 5, 29, 15)
    private val OID_EXT_KEY_USAGE = intArrayOf(2, 5, 29, 37)
    private val OID_SERVER_AUTH = intArrayOf(1, 3, 6, 1, 5, 5, 7, 3, 1)
    private val OID_SUBJECT_ALT_NAME = intArrayOf(2, 5, 29, 17)

    data class TlsMaterial(
        val certificate: X509Certificate,
        val privateKey: PrivateKey,
        val sslContext: SSLContext
    )

    fun loadOrGenerate(storageDir: File?, lanIpv4Addresses: List<String>): TlsMaterial {
        val sortedIps = lanIpv4Addresses.distinct().sorted()
        val ipKey = sortedIps.joinToString(",")

        if (storageDir != null) {
            val certFile = File(storageDir, CERT_FILE)
            val keyFile = File(storageDir, KEY_FILE)
            val ipsFile = File(storageDir, IPS_FILE)
            if (certFile.exists() && keyFile.exists() && ipsFile.exists()) {
                try {
                    val savedIps = ipsFile.readText(StandardCharsets.UTF_8).trim()
                    if (savedIps == ipKey) {
                        val cert = CertificateFactory.getInstance("X.509")
                            .generateCertificate(ByteArrayInputStream(certFile.readBytes())) as X509Certificate
                        cert.checkValidity(Date())
                        val key = KeyFactory.getInstance("EC")
                            .generatePrivate(PKCS8EncodedKeySpec(keyFile.readBytes()))
                        return TlsMaterial(cert, key, buildSslContext(cert, key))
                    }
                } catch (_: Throwable) {
                    // Regenerate below
                }
            }
        }

        val generated = generate(sortedIps)
        if (storageDir != null) {
            try {
                storageDir.mkdirs()
                File(storageDir, CERT_FILE).writeBytes(generated.certificate.encoded)
                File(storageDir, KEY_FILE).writeBytes(generated.privateKey.encoded)
                File(storageDir, IPS_FILE).writeText(ipKey, StandardCharsets.UTF_8)
            } catch (_: Throwable) {
                // Non-fatal; in-memory TLS still works
            }
        }
        return generated
    }

    fun generate(lanIpv4Addresses: List<String>): TlsMaterial {
        val kpg = KeyPairGenerator.getInstance("EC")
        kpg.initialize(ECGenParameterSpec("secp256r1"), SecureRandom())
        val keyPair: KeyPair = kpg.generateKeyPair()

        val certBytes = buildSelfSignedX509Der(keyPair, "ScrcpyWeb", lanIpv4Addresses)
        val cert = CertificateFactory.getInstance("X.509")
            .generateCertificate(ByteArrayInputStream(certBytes)) as X509Certificate

        return TlsMaterial(cert, keyPair.private, buildSslContext(cert, keyPair.private))
    }

    private fun buildSslContext(cert: X509Certificate, privateKey: PrivateKey): SSLContext {
        val password = charArrayOf()
        val keyStore = KeyStore.getInstance("PKCS12")
        keyStore.load(null, password)
        keyStore.setKeyEntry("scrcpyweb", privateKey, password, arrayOf(cert))

        val kmf = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm())
        kmf.init(keyStore, password)

        val sslContext = SSLContext.getInstance("TLS")
        sslContext.init(kmf.keyManagers, null, SecureRandom())
        return sslContext
    }

    private fun buildSelfSignedX509Der(
        keyPair: KeyPair,
        commonName: String,
        lanIpv4Addresses: List<String>
    ): ByteArray {
        val now = System.currentTimeMillis()
        val notBefore = Date(now - 24L * 60 * 60 * 1000) // -1 day clock skew grace
        val notAfter = Date(now + 730L * 24 * 60 * 60 * 1000) // +2 years

        val serialBytes = ByteArray(16)
        SecureRandom().nextBytes(serialBytes)
        serialBytes[0] = (serialBytes[0].toInt() and 0x7F).toByte()
        if (serialBytes[0].toInt() == 0) serialBytes[0] = 1
        val serial = BigInteger(serialBytes)

        val algId = derSequence(derOid(OID_ECDSA_WITH_SHA256))
        val name = derSequence(
            derSet(
                derSequence(
                    derOid(OID_COMMON_NAME),
                    derUtf8String(commonName)
                )
            )
        )

        val validity = derSequence(
            derTime(notBefore),
            derTime(notAfter)
        )

        val spki = keyPair.public.encoded // already valid DER SubjectPublicKeyInfo

        val extensions = derSequence(
            // BasicConstraints: critical, CA:FALSE
            derExtension(OID_BASIC_CONSTRAINTS, critical = true, value = derSequence()),
            // KeyUsage: critical, digitalSignature (bit 0 = 0x80)
            derExtension(OID_KEY_USAGE, critical = true, value = derBitString(byteArrayOf(0x80.toByte()), unusedBits = 7)),
            // ExtendedKeyUsage: serverAuth
            derExtension(OID_EXT_KEY_USAGE, critical = false, value = derSequence(derOid(OID_SERVER_AUTH))),
            // SubjectAlternativeName
            derExtension(OID_SUBJECT_ALT_NAME, critical = false, value = buildSanExtension(lanIpv4Addresses))
        )

        val tbsCert = derSequence(
            derContextConstructed(0, derInteger(BigInteger.valueOf(2))), // version v3
            derInteger(serial),
            algId,
            name, // issuer
            validity,
            name, // subject
            spki,
            derContextConstructed(3, extensions)
        )

        val sig = Signature.getInstance("SHA256withECDSA")
        sig.initSign(keyPair.private)
        sig.update(tbsCert)
        val signatureBytes = sig.sign()

        return derSequence(
            tbsCert,
            algId,
            derBitString(signatureBytes, unusedBits = 0)
        )
    }

    private fun buildSanExtension(lanIpv4Addresses: List<String>): ByteArray {
        val entries = ArrayList<ByteArray>()
        // dNSName [2] IMPLICIT IA5String: localhost
        entries.add(derContextPrimitive(2, "localhost".toByteArray(StandardCharsets.US_ASCII)))
        // iPAddress [7] IMPLICIT OCTET STRING
        val allIps = linkedSetOf("127.0.0.1", "::1")
        allIps.addAll(lanIpv4Addresses)
        for (ip in allIps) {
            try {
                val raw = InetAddress.getByName(ip).address
                entries.add(derContextPrimitive(7, raw))
            } catch (_: Throwable) {
                // skip invalid IP strings
            }
        }
        return derSequence(*entries.toTypedArray())
    }

    private fun derExtension(oid: IntArray, critical: Boolean, value: ByteArray): ByteArray {
        return if (critical) {
            derSequence(derOid(oid), derBoolean(true), derOctetString(value))
        } else {
            derSequence(derOid(oid), derOctetString(value))
        }
    }

    private fun derTlv(tag: Int, content: ByteArray): ByteArray {
        val out = ByteArrayOutputStream()
        out.write(tag)
        writeDerLength(out, content.size)
        out.write(content)
        return out.toByteArray()
    }

    private fun writeDerLength(out: ByteArrayOutputStream, len: Int) {
        if (len < 128) {
            out.write(len)
        } else {
            val bytes = ByteArrayOutputStream()
            var n = len
            while (n > 0) {
                bytes.write(n and 0xFF)
                n = n ushr 8
            }
            val lb = bytes.toByteArray().reversedArray()
            out.write(0x80 or lb.size)
            out.write(lb)
        }
    }

    private fun derSequence(vararg items: ByteArray): ByteArray {
        val body = ByteArrayOutputStream()
        for (item in items) body.write(item)
        return derTlv(0x30, body.toByteArray())
    }

    private fun derSet(vararg items: ByteArray): ByteArray {
        val body = ByteArrayOutputStream()
        for (item in items) body.write(item)
        return derTlv(0x31, body.toByteArray())
    }

    private fun derContextConstructed(tagNum: Int, content: ByteArray): ByteArray =
        derTlv(0xA0 or tagNum, content)

    private fun derContextPrimitive(tagNum: Int, content: ByteArray): ByteArray =
        derTlv(0x80 or tagNum, content)

    private fun derInteger(value: BigInteger): ByteArray =
        derTlv(0x02, value.toByteArray())

    private fun derBoolean(value: Boolean): ByteArray =
        derTlv(0x01, byteArrayOf(if (value) 0xFF.toByte() else 0x00))

    private fun derBitString(bytes: ByteArray, unusedBits: Int): ByteArray {
        val body = ByteArray(1 + bytes.size)
        body[0] = unusedBits.toByte()
        System.arraycopy(bytes, 0, body, 1, bytes.size)
        return derTlv(0x03, body)
    }

    private fun derOctetString(bytes: ByteArray): ByteArray =
        derTlv(0x04, bytes)

    private fun derUtf8String(value: String): ByteArray =
        derTlv(0x0C, value.toByteArray(StandardCharsets.UTF_8))

    private fun derOid(parts: IntArray): ByteArray {
        val out = ByteArrayOutputStream()
        out.write(parts[0] * 40 + parts[1])
        for (i in 2 until parts.size) {
            writeBase128(out, parts[i])
        }
        return derTlv(0x06, out.toByteArray())
    }

    private fun writeBase128(out: ByteArrayOutputStream, value: Int) {
        if (value == 0) {
            out.write(0)
            return
        }
        val tmp = IntArray(5)
        var count = 0
        var v = value
        while (v > 0) {
            tmp[count++] = v and 0x7F
            v = v ushr 7
        }
        for (i in count - 1 downTo 0) {
            val b = if (i > 0) (tmp[i] or 0x80) else tmp[i]
            out.write(b)
        }
    }

    private fun derTime(date: Date): ByteArray {
        val sdf = SimpleDateFormat("yyMMddHHmmss'Z'", Locale.US)
        sdf.timeZone = TimeZone.getTimeZone("UTC")
        return derTlv(0x17, sdf.format(date).toByteArray(StandardCharsets.US_ASCII))
    }
}
