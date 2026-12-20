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
import java.security.MessageDigest
import java.security.PrivateKey
import java.security.SecureRandom
import java.security.Signature
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.security.spec.ECGenParameterSpec
import java.security.spec.PKCS8EncodedKeySpec
import java.text.SimpleDateFormat
import java.util.Base64
import java.util.Calendar
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SSLContext

/**
 * Pure-Kotlin/JDK ECDSA P-256 2-tier certificate generator:
 *  - Persistent Local Root CA (CN=ScrcpyWeb Local CA, 10-year validity)
 *  - Leaf Server Cert (CN=ScrcpyWeb, 365-day validity — strictly under Chrome/Edge/Safari's 398-day limit)
 *    with SANs for localhost, 127.0.0.1, ::1, and active LAN IPv4 addresses.
 *
 * Zero BouncyCastle dependency.
 */
object SelfSignedCertGenerator {

    private const val CA_CERT_FILE = "scrcpyweb_ca.der"
    private const val CA_KEY_FILE = "scrcpyweb_ca.pk8"
    private const val LEAF_CERT_FILE = "scrcpyweb_tls.der"
    private const val LEAF_KEY_FILE = "scrcpyweb_tls.pk8"
    private const val IPS_FILE = "scrcpyweb_tls.ips"

    private const val DAY_MS = 24L * 60L * 60L * 1000L
    private const val LEAF_VALIDITY_DAYS = 365L
    private const val LEAF_MAX_ALLOWED_DAYS = 397L
    private const val LEAF_RENEW_THRESHOLD_MS = 30L * DAY_MS
    private const val CA_VALIDITY_DAYS = 3650L

    // OIDs
    private val OID_ECDSA_WITH_SHA256 = intArrayOf(1, 2, 840, 10045, 4, 3, 2)
    private val OID_COMMON_NAME = intArrayOf(2, 5, 4, 3)
    private val OID_SUBJECT_KEY_IDENTIFIER = intArrayOf(2, 5, 29, 14)
    private val OID_KEY_USAGE = intArrayOf(2, 5, 29, 15)
    private val OID_SUBJECT_ALT_NAME = intArrayOf(2, 5, 29, 17)
    private val OID_BASIC_CONSTRAINTS = intArrayOf(2, 5, 29, 19)
    private val OID_AUTHORITY_KEY_IDENTIFIER = intArrayOf(2, 5, 29, 35)
    private val OID_EXT_KEY_USAGE = intArrayOf(2, 5, 29, 37)
    private val OID_SERVER_AUTH = intArrayOf(1, 3, 6, 1, 5, 5, 7, 3, 1)

    private const val CA_COMMON_NAME = "ScrcpyWeb Local CA"
    private const val LEAF_COMMON_NAME = "ScrcpyWeb"

    data class TlsMaterial(
        val caCertificate: X509Certificate,
        val certificate: X509Certificate,
        val privateKey: PrivateKey,
        val sslContext: SSLContext
    ) {
        fun caPem(): String {
            val b64 = Base64.getMimeEncoder(64, "\n".toByteArray(StandardCharsets.US_ASCII))
                .encodeToString(caCertificate.encoded)
            return "-----BEGIN CERTIFICATE-----\n$b64\n-----END CERTIFICATE-----\n"
        }
    }

    private data class CaMaterial(
        val certificate: X509Certificate,
        val keyPair: KeyPair
    )

    fun loadOrGenerate(storageDir: File?, lanIpv4Addresses: List<String>): TlsMaterial {
        val sortedIps = lanIpv4Addresses.distinct().sorted()
        val ipKey = sortedIps.joinToString(",")

        val ca = loadOrCreateCa(storageDir)

        if (storageDir != null) {
            val certFile = File(storageDir, LEAF_CERT_FILE)
            val keyFile = File(storageDir, LEAF_KEY_FILE)
            val ipsFile = File(storageDir, IPS_FILE)
            if (certFile.exists() && keyFile.exists() && ipsFile.exists()) {
                try {
                    val savedIps = ipsFile.readText(StandardCharsets.UTF_8).trim()
                    if (savedIps == ipKey) {
                        val cert = CertificateFactory.getInstance("X.509")
                            .generateCertificate(ByteArrayInputStream(certFile.readBytes())) as X509Certificate
                        val now = System.currentTimeMillis()
                        val validitySpanDays = (cert.notAfter.time - cert.notBefore.time) / DAY_MS
                        cert.checkValidity(Date(now))
                        cert.verify(ca.certificate.publicKey)
                        val hasEnoughRemaining = (cert.notAfter.time - now) > LEAF_RENEW_THRESHOLD_MS
                        val withinBrowserLimit = validitySpanDays <= LEAF_MAX_ALLOWED_DAYS
                        if (hasEnoughRemaining && withinBrowserLimit) {
                            val key = KeyFactory.getInstance("EC")
                                .generatePrivate(PKCS8EncodedKeySpec(keyFile.readBytes()))
                            return TlsMaterial(
                                caCertificate = ca.certificate,
                                certificate = cert,
                                privateKey = key,
                                sslContext = buildSslContext(cert, ca.certificate, key)
                            )
                        }
                    }
                } catch (_: Throwable) {
                    // Regenerate leaf certificate below
                }
            }
        }

        val generated = generateLeaf(ca, sortedIps)
        if (storageDir != null) {
            try {
                storageDir.mkdirs()
                File(storageDir, LEAF_CERT_FILE).writeBytes(generated.certificate.encoded)
                File(storageDir, LEAF_KEY_FILE).writeBytes(generated.privateKey.encoded)
                File(storageDir, IPS_FILE).writeText(ipKey, StandardCharsets.UTF_8)
            } catch (_: Throwable) {
                // Non-fatal; in-memory TLS still works
            }
        }
        return generated
    }

    fun generate(lanIpv4Addresses: List<String>): TlsMaterial {
        val ca = createCa()
        return generateLeaf(ca, lanIpv4Addresses.distinct().sorted())
    }

    private fun loadOrCreateCa(storageDir: File?): CaMaterial {
        if (storageDir != null) {
            val certFile = File(storageDir, CA_CERT_FILE)
            val keyFile = File(storageDir, CA_KEY_FILE)
            if (certFile.exists() && keyFile.exists()) {
                try {
                    val cert = CertificateFactory.getInstance("X.509")
                        .generateCertificate(ByteArrayInputStream(certFile.readBytes())) as X509Certificate
                    cert.checkValidity(Date())
                    val privateKey = KeyFactory.getInstance("EC")
                        .generatePrivate(PKCS8EncodedKeySpec(keyFile.readBytes()))
                    return CaMaterial(cert, KeyPair(cert.publicKey, privateKey))
                } catch (_: Throwable) {
                    // Recreate CA below
                }
            }
        }

        val ca = createCa()
        if (storageDir != null) {
            try {
                storageDir.mkdirs()
                File(storageDir, CA_CERT_FILE).writeBytes(ca.certificate.encoded)
                File(storageDir, CA_KEY_FILE).writeBytes(ca.keyPair.private.encoded)
            } catch (_: Throwable) {
                // Non-fatal
            }
        }
        return ca
    }

    private fun createCa(): CaMaterial {
        val keyPair = generateEcKeyPair()
        val certBytes = buildCaX509Der(keyPair, CA_COMMON_NAME)
        val cert = CertificateFactory.getInstance("X.509")
            .generateCertificate(ByteArrayInputStream(certBytes)) as X509Certificate
        return CaMaterial(cert, keyPair)
    }

    private fun generateLeaf(ca: CaMaterial, lanIpv4Addresses: List<String>): TlsMaterial {
        val leafKeyPair = generateEcKeyPair()
        val certBytes = buildLeafX509Der(ca, leafKeyPair, LEAF_COMMON_NAME, lanIpv4Addresses)
        val leafCert = CertificateFactory.getInstance("X.509")
            .generateCertificate(ByteArrayInputStream(certBytes)) as X509Certificate

        return TlsMaterial(
            caCertificate = ca.certificate,
            certificate = leafCert,
            privateKey = leafKeyPair.private,
            sslContext = buildSslContext(leafCert, ca.certificate, leafKeyPair.private)
        )
    }

    private fun generateEcKeyPair(): KeyPair {
        val kpg = KeyPairGenerator.getInstance("EC")
        kpg.initialize(ECGenParameterSpec("secp256r1"), SecureRandom())
        return kpg.generateKeyPair()
    }

    private fun buildSslContext(
        leafCert: X509Certificate,
        caCert: X509Certificate,
        leafPrivateKey: PrivateKey
    ): SSLContext {
        val password = charArrayOf()
        val keyStore = KeyStore.getInstance("PKCS12")
        keyStore.load(null, password)
        keyStore.setKeyEntry("scrcpyweb", leafPrivateKey, password, arrayOf(leafCert, caCert))

        val kmf = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm())
        kmf.init(keyStore, password)

        val sslContext = SSLContext.getInstance("TLS")
        sslContext.init(kmf.keyManagers, null, SecureRandom())
        return sslContext
    }

    private fun buildCaX509Der(keyPair: KeyPair, commonName: String): ByteArray {
        val now = System.currentTimeMillis()
        val notBefore = Date(now - DAY_MS)
        val notAfter = Date(now + CA_VALIDITY_DAYS * DAY_MS)

        val algId = derSequence(derOid(OID_ECDSA_WITH_SHA256))
        val name = derCommonName(commonName)
        val spki = keyPair.public.encoded
        val skiBytes = sha1(spki)

        val extensions = derSequence(
            // BasicConstraints: critical, CA:TRUE, pathLenConstraint:0
            derExtension(
                OID_BASIC_CONSTRAINTS,
                critical = true,
                value = derSequence(derBoolean(true), derInteger(BigInteger.ZERO))
            ),
            // KeyUsage: critical, keyCertSign (bit 5 = 0x04) | cRLSign (bit 6 = 0x02) -> 0x06, unusedBits=1
            derExtension(
                OID_KEY_USAGE,
                critical = true,
                value = derBitString(byteArrayOf(0x06), unusedBits = 1)
            ),
            // SubjectKeyIdentifier
            derExtension(
                OID_SUBJECT_KEY_IDENTIFIER,
                critical = false,
                value = derOctetString(skiBytes)
            )
        )

        val tbsCert = derSequence(
            derContextConstructed(0, derInteger(BigInteger.valueOf(2))), // version v3
            derInteger(randomSerial()),
            algId,
            name, // issuer
            derSequence(derTime(notBefore), derTime(notAfter)),
            name, // subject
            spki,
            derContextConstructed(3, extensions)
        )

        return signCertificate(tbsCert, algId, keyPair.private)
    }

    private fun buildLeafX509Der(
        ca: CaMaterial,
        leafKeyPair: KeyPair,
        commonName: String,
        lanIpv4Addresses: List<String>
    ): ByteArray {
        val now = System.currentTimeMillis()
        val notBefore = Date(now - DAY_MS)
        val notAfter = Date(now + LEAF_VALIDITY_DAYS * DAY_MS)

        val algId = derSequence(derOid(OID_ECDSA_WITH_SHA256))
        val issuerName = derCommonName(CA_COMMON_NAME)
        val subjectName = derCommonName(commonName)
        val leafSpki = leafKeyPair.public.encoded
        val caSkiBytes = sha1(ca.certificate.publicKey.encoded)
        val leafSkiBytes = sha1(leafSpki)

        val extensions = derSequence(
            // BasicConstraints: critical, CA:FALSE
            derExtension(OID_BASIC_CONSTRAINTS, critical = true, value = derSequence()),
            // KeyUsage: critical, digitalSignature (bit 0 = 0x80)
            derExtension(
                OID_KEY_USAGE,
                critical = true,
                value = derBitString(byteArrayOf(0x80.toByte()), unusedBits = 7)
            ),
            // ExtendedKeyUsage: serverAuth
            derExtension(OID_EXT_KEY_USAGE, critical = false, value = derSequence(derOid(OID_SERVER_AUTH))),
            // SubjectKeyIdentifier
            derExtension(OID_SUBJECT_KEY_IDENTIFIER, critical = false, value = derOctetString(leafSkiBytes)),
            // AuthorityKeyIdentifier: [0] IMPLICIT keyIdentifier
            derExtension(
                OID_AUTHORITY_KEY_IDENTIFIER,
                critical = false,
                value = derSequence(derContextPrimitive(0, caSkiBytes))
            ),
            // SubjectAlternativeName
            derExtension(OID_SUBJECT_ALT_NAME, critical = false, value = buildSanExtension(lanIpv4Addresses))
        )

        val tbsCert = derSequence(
            derContextConstructed(0, derInteger(BigInteger.valueOf(2))), // version v3
            derInteger(randomSerial()),
            algId,
            issuerName,
            derSequence(derTime(notBefore), derTime(notAfter)),
            subjectName,
            leafSpki,
            derContextConstructed(3, extensions)
        )

        return signCertificate(tbsCert, algId, ca.keyPair.private)
    }

    private fun signCertificate(tbsCert: ByteArray, algId: ByteArray, signingKey: PrivateKey): ByteArray {
        val sig = Signature.getInstance("SHA256withECDSA")
        sig.initSign(signingKey)
        sig.update(tbsCert)
        val signatureBytes = sig.sign()
        return derSequence(
            tbsCert,
            algId,
            derBitString(signatureBytes, unusedBits = 0)
        )
    }

    private fun randomSerial(): BigInteger {
        val serialBytes = ByteArray(16)
        SecureRandom().nextBytes(serialBytes)
        serialBytes[0] = (serialBytes[0].toInt() and 0x7F).toByte()
        if (serialBytes[0].toInt() == 0) serialBytes[0] = 1
        return BigInteger(serialBytes)
    }

    private fun sha1(data: ByteArray): ByteArray =
        MessageDigest.getInstance("SHA-1").digest(data)

    private fun derCommonName(commonName: String): ByteArray =
        derSequence(
            derSet(
                derSequence(
                    derOid(OID_COMMON_NAME),
                    derUtf8String(commonName)
                )
            )
        )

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
        val cal = Calendar.getInstance(TimeZone.getTimeZone("UTC")).apply { time = date }
        val year = cal.get(Calendar.YEAR)
        return if (year < 2050) {
            val sdf = SimpleDateFormat("yyMMddHHmmss'Z'", Locale.US)
            sdf.timeZone = TimeZone.getTimeZone("UTC")
            derTlv(0x17, sdf.format(date).toByteArray(StandardCharsets.US_ASCII))
        } else {
            val sdf = SimpleDateFormat("yyyyMMddHHmmss'Z'", Locale.US)
            sdf.timeZone = TimeZone.getTimeZone("UTC")
            derTlv(0x18, sdf.format(date).toByteArray(StandardCharsets.US_ASCII))
        }
    }
}
