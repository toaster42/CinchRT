package com.cinchrt.app.web

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.SecureRandom
import java.security.Signature
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SSLContext
import javax.net.ssl.TrustManagerFactory
import javax.net.ssl.X509TrustManager

/**
 * Zero-dependency self-signed TLS certificate helper for HTTPS [okhttp3.mockwebserver.MockWebServer]
 * tests covering `localhost` and `127.0.0.1`.
 */
internal object TestTlsSupport {

    data class TlsMaterial(
        val sslContext: SSLContext,
        val trustManager: X509TrustManager,
    )

    fun createLocalhostTls(): TlsMaterial {
        val keyPairGen = KeyPairGenerator.getInstance("RSA")
        keyPairGen.initialize(2048, SecureRandom())
        val keyPair = keyPairGen.generateKeyPair()

        val sigAlgId = derSequence(
            // sha256WithRSAEncryption: 1.2.840.113549.1.1.11 + NULL
            byteArrayOf(
                0x06, 0x09, 0x2A, 0x86.toByte(), 0x48, 0x86.toByte(), 0xF7.toByte(), 0x0D, 0x01, 0x01, 0x0B,
                0x05, 0x00,
            ),
        )

        val commonNameAttr = derSequence(
            // OID 2.5.4.3 (commonName) + UTF8String "localhost"
            byteArrayOf(0x06, 0x03, 0x55, 0x04, 0x03) +
                derTag(0x0C, "localhost".toByteArray(Charsets.US_ASCII)),
        )
        val name = derSequence(derTag(0x31, commonNameAttr))

        val validity = derSequence(
            derTag(0x17, "240101000000Z".toByteArray(Charsets.US_ASCII)) +
                derTag(0x17, "490101000000Z".toByteArray(Charsets.US_ASCII)),
        )

        val sanGeneralNames = derSequence(
            derTag(0x82, "localhost".toByteArray(Charsets.US_ASCII)) +
                derTag(0x87, byteArrayOf(127, 0, 0, 1)),
        )
        val sanExtension = derSequence(
            // OID 2.5.29.17 (subjectAltName) + OCTET STRING(sanGeneralNames)
            byteArrayOf(0x06, 0x03, 0x55, 0x1D, 0x11) +
                derTag(0x04, sanGeneralNames),
        )
        val extensions = derTag(0xA3, derSequence(sanExtension))

        val tbsCertificate = derSequence(
            // [0] EXPLICIT Version v3 (2)
            byteArrayOf(0xA0.toByte(), 0x03, 0x02, 0x01, 0x02) +
                // serialNumber = 1
                byteArrayOf(0x02, 0x01, 0x01) +
                sigAlgId +
                name +
                validity +
                name +
                keyPair.public.encoded +
                extensions,
        )

        val signature = Signature.getInstance("SHA256withRSA").apply {
            initSign(keyPair.private)
            update(tbsCertificate)
        }.sign()

        val bitStringSignature = derTag(0x03, byteArrayOf(0x00) + signature)
        val certDer = derSequence(tbsCertificate + sigAlgId + bitStringSignature)

        val cert = CertificateFactory.getInstance("X.509")
            .generateCertificate(ByteArrayInputStream(certDer)) as X509Certificate

        val password = charArrayOf()
        val keyStore = KeyStore.getInstance(KeyStore.getDefaultType()).apply {
            load(null, null)
            setKeyEntry("server", keyPair.private, password, arrayOf(cert))
            setCertificateEntry("ca", cert)
        }

        val kmf = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm()).apply {
            init(keyStore, password)
        }
        val tmf = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm()).apply {
            init(keyStore)
        }
        val trustManager = tmf.trustManagers.filterIsInstance<X509TrustManager>().first()
        val sslContext = SSLContext.getInstance("TLS").apply {
            init(kmf.keyManagers, arrayOf(trustManager), SecureRandom())
        }
        return TlsMaterial(sslContext = sslContext, trustManager = trustManager)
    }

    private fun derSequence(content: ByteArray): ByteArray = derTag(0x30, content)

    private fun derTag(tag: Int, content: ByteArray): ByteArray {
        val out = ByteArrayOutputStream(content.size + 6)
        out.write(tag)
        val len = content.size
        when {
            len < 128 -> out.write(len)
            len <= 0xFF -> {
                out.write(0x81)
                out.write(len)
            }
            len <= 0xFFFF -> {
                out.write(0x82)
                out.write((len ushr 8) and 0xFF)
                out.write(len and 0xFF)
            }
            else -> {
                out.write(0x83)
                out.write((len ushr 16) and 0xFF)
                out.write((len ushr 8) and 0xFF)
                out.write(len and 0xFF)
            }
        }
        out.write(content)
        return out.toByteArray()
    }
}
