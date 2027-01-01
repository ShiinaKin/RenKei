package io.sakurasou.renkei.call.quic

import io.netty.handler.codec.quic.QuicSslContext
import io.netty.handler.codec.quic.QuicSslContextBuilder
import io.netty.handler.ssl.SslContext
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.ByteBuffer
import java.security.KeyFactory
import java.security.MessageDigest
import java.security.PrivateKey
import java.security.PublicKey
import java.security.Signature
import java.security.cert.X509Certificate
import java.security.spec.PKCS8EncodedKeySpec
import java.security.spec.X509EncodedKeySpec
import java.util.Base64
import java.util.concurrent.atomic.AtomicReference
import org.slf4j.LoggerFactory

/**
 * Holds the active server [QuicSslContext] and hot-reloads it whenever the PEM certificate
 * or private key contents on disk change (e.g., ACME / Certbot / acme.sh renewal).
 *
 * Existing QUIC connections keep using their already-created SSL engines without interruption,
 * while every new QUIC handshake immediately picks up the rotated certificate.
 */
internal class ReloadableQuicSslContext(
    private val certFile: File,
    private val keyFile: File,
    private val applicationProtocols: List<String>,
) {
    private val logger = LoggerFactory.getLogger(ReloadableQuicSslContext::class.java)
    private val contextRef: AtomicReference<QuicSslContext>

    @Volatile
    private var lastFingerprint: ByteArray

    init {
        require(certFile.isFile) { "Call QUIC certificate file not found: ${certFile.path}" }
        require(keyFile.isFile) { "Call QUIC private key file not found: ${keyFile.path}" }
        val (fingerprint, initialContext, certSummary) = loadContext()
        lastFingerprint = fingerprint
        contextRef = AtomicReference(initialContext)
        logger.info("Loaded QUIC TLS certificate: {} ({})", certFile.path, certSummary)
    }

    fun current(): QuicSslContext = contextRef.get()

    /**
     * Checks disk contents and atomically swaps the active [QuicSslContext] if changed.
     * Returns `true` if a new context was installed, `false` if unchanged or deferred on transient error.
     */
    @Synchronized
    fun reloadIfChanged(): Boolean {
        if (!certFile.isFile || !keyFile.isFile) {
            logger.warn(
                "Skipping QUIC TLS reload because cert or key file is temporarily missing: cert={}, key={}",
                certFile.path,
                keyFile.path,
            )
            return false
        }
        val (certBytes, keyBytes) =
            runCatching { certFile.readBytes() to keyFile.readBytes() }
                .onFailure { error ->
                    logger.warn("Unable to read QUIC TLS files for change detection; keeping active certificate", error)
                }.getOrNull() ?: return false

        val currentFingerprint = computeFingerprint(certBytes, keyBytes)
        if (MessageDigest.isEqual(currentFingerprint, lastFingerprint)) {
            return false
        }

        return runCatching {
            val (verifiedFingerprint, nextContext, certSummary) = buildValidatedContext(certBytes, keyBytes)
            contextRef.set(nextContext)
            lastFingerprint = verifiedFingerprint
            logger.info("Hot-reloaded QUIC TLS certificate: {} ({})", certFile.path, certSummary)
            true
        }.onFailure { error ->
            logger.warn(
                "Deferred QUIC TLS certificate reload (possible mid-rotation write); keeping active certificate: {}",
                error.message,
            )
        }.getOrDefault(false)
    }

    private fun loadContext(): LoadedSslContext =
        buildValidatedContext(certFile.readBytes(), keyFile.readBytes())

    private fun buildValidatedContext(
        certBytes: ByteArray,
        keyBytes: ByteArray,
    ): LoadedSslContext {
        val certificates = NettyPemLoader.parseCertificates(certBytes)
        require(certificates.isNotEmpty()) { "Certificate chain is empty: ${certFile.path}" }
        // Do not replace a working context with a not-yet-valid or expired chain.
        certificates.forEach { it.checkValidity() }
        val privateKey = NettyPemLoader.parsePrivateKey(keyBytes)
        verifyPrivateKeyMatchesCertificate(privateKey, certificates[0])

        val context =
            QuicSslContextBuilder
                .forServer(privateKey, null, *certificates)
                .applicationProtocols(*applicationProtocols.toTypedArray())
                .build()
        val leaf = certificates[0]
        return LoadedSslContext(
            fingerprint = computeFingerprint(certBytes, keyBytes),
            context = context,
            certSummary = "subject=${leaf.subjectX500Principal.name}, notAfter=${leaf.notAfter.toInstant()}",
        )
    }

    private fun verifyPrivateKeyMatchesCertificate(
        privateKey: PrivateKey,
        leafCert: X509Certificate,
    ) {
        val normalizedPrivate = normalizePrivateKey(privateKey)
        val normalizedPublic = normalizePublicKey(leafCert.publicKey)
        val signatureAlgorithm =
            when (normalizedPrivate.algorithm.uppercase()) {
                "RSA" -> "SHA256withRSA"
                "EC", "ECDSA" -> "SHA256withECDSA"
                "ED25519" -> "Ed25519"
                "ED448" -> "Ed448"
                "EDDSA" -> "EdDSA"
                else -> error("Unsupported QUIC TLS key algorithm: ${normalizedPrivate.algorithm}")
            }
        val challenge = KEY_MATCH_CHALLENGE
        val signer = Signature.getInstance(signatureAlgorithm)
        signer.initSign(normalizedPrivate)
        signer.update(challenge)
        val signature = signer.sign()

        val verifier = Signature.getInstance(signatureAlgorithm)
        verifier.initVerify(normalizedPublic)
        verifier.update(challenge)
        check(verifier.verify(signature)) {
            "QUIC TLS private key does not match leaf certificate public key"
        }
    }

    private fun normalizePrivateKey(privateKey: PrivateKey): PrivateKey {
        if (!privateKey.algorithm.equals("ECDSA", ignoreCase = true)) return privateKey
        val encoded = privateKey.encoded ?: return privateKey
        return KeyFactory.getInstance("EC").generatePrivate(PKCS8EncodedKeySpec(encoded))
    }

    private fun normalizePublicKey(publicKey: PublicKey): PublicKey {
        if (!publicKey.algorithm.equals("ECDSA", ignoreCase = true)) return publicKey
        val encoded = publicKey.encoded ?: return publicKey
        return KeyFactory.getInstance("EC").generatePublic(X509EncodedKeySpec(encoded))
    }

    private fun computeFingerprint(
        certBytes: ByteArray,
        keyBytes: ByteArray,
    ): ByteArray {
        val digest = MessageDigest.getInstance("SHA-256")
        digest.update(ByteBuffer.allocate(Int.SIZE_BYTES).putInt(certBytes.size).array())
        digest.update(certBytes)
        digest.update(ByteBuffer.allocate(Int.SIZE_BYTES).putInt(keyBytes.size).array())
        digest.update(keyBytes)
        return digest.digest()
    }

    private data class LoadedSslContext(
        val fingerprint: ByteArray,
        val context: QuicSslContext,
        val certSummary: String,
    )

    private companion object {
        val KEY_MATCH_CHALLENGE = "renkei-quic-cert-key-check".toByteArray(Charsets.UTF_8)
    }
}

private abstract class NettyPemLoader : SslContext() {
    companion object {
        private val PEM_BLOCK_REGEX =
            Regex("-----BEGIN ([A-Z0-9 ]+)-----\\s+([A-Za-z0-9+/=\\s]+?)\\s+-----END \\1-----")

        // PKCS#8 version INTEGER 0
        private val PKCS8_VERSION_0 = byteArrayOf(0x02, 0x01, 0x00)

        // SEQUENCE { OID 1.2.840.113549.1.1.1 (rsaEncryption), NULL }
        private val RSA_ALGORITHM_ID =
            byteArrayOf(
                0x30, 0x0D, 0x06, 0x09,
                0x2A, 0x86.toByte(), 0x48, 0x86.toByte(), 0xF7.toByte(), 0x0D, 0x01, 0x01, 0x01,
                0x05, 0x00,
            )

        // OID 1.2.840.10045.2.1 (id-ecPublicKey)
        private val EC_PUBLIC_KEY_OID =
            byteArrayOf(0x06, 0x07, 0x2A, 0x86.toByte(), 0x48, 0xCE.toByte(), 0x3D, 0x02, 0x01)

        fun parseCertificates(bytes: ByteArray): Array<X509Certificate> =
            toX509Certificates(ByteArrayInputStream(bytes))

        fun parsePrivateKey(bytes: ByteArray): PrivateKey {
            val pemText = bytes.toString(Charsets.US_ASCII)
            val blocks =
                PEM_BLOCK_REGEX.findAll(pemText).map { match ->
                    val label = match.groupValues[1].trim()
                    val base64 = match.groupValues[2].replace(Regex("\\s+"), "")
                    label to Base64.getDecoder().decode(base64)
                }.toList()

            blocks.firstOrNull { it.first == "PRIVATE KEY" }?.let { (_, pkcs8Der) ->
                return decodePkcs8PrivateKey(pkcs8Der)
            }
            blocks.firstOrNull { it.first == "RSA PRIVATE KEY" }?.let { (_, pkcs1Der) ->
                val pkcs8Der = wrapPkcs1RsaAsPkcs8(pkcs1Der)
                return KeyFactory.getInstance("RSA").generatePrivate(PKCS8EncodedKeySpec(pkcs8Der))
            }
            blocks.firstOrNull { it.first == "EC PRIVATE KEY" }?.let { (_, sec1Der) ->
                val ecParamsOid = blocks.firstOrNull { it.first == "EC PARAMETERS" }?.second
                val pkcs8Der = wrapSec1EcAsPkcs8(sec1Der, ecParamsOid)
                return KeyFactory.getInstance("EC").generatePrivate(PKCS8EncodedKeySpec(pkcs8Der))
            }
            return toPrivateKey(ByteArrayInputStream(bytes), null)
        }

        private fun decodePkcs8PrivateKey(pkcs8Der: ByteArray): PrivateKey {
            val spec = PKCS8EncodedKeySpec(pkcs8Der)
            var lastError: Exception? = null
            for (algorithm in listOf("EC", "RSA", "EdDSA", "DSA")) {
                try {
                    return KeyFactory.getInstance(algorithm).generatePrivate(spec)
                } catch (error: Exception) {
                    lastError = error
                }
            }
            throw lastError ?: IllegalArgumentException("Unable to decode PKCS#8 private key")
        }

        private fun wrapPkcs1RsaAsPkcs8(pkcs1Der: ByteArray): ByteArray =
            derEncode(
                0x30,
                PKCS8_VERSION_0,
                RSA_ALGORITHM_ID,
                derEncode(0x04, pkcs1Der),
            )

        private fun wrapSec1EcAsPkcs8(
            sec1Der: ByteArray,
            externalCurveOidTlv: ByteArray?,
        ): ByteArray {
            val outer = readDerElement(sec1Der, 0, sec1Der.size)
            require(outer.tag == 0x30) { "SEC1 EC private key is not a DER SEQUENCE" }

            var curveOidTlv: ByteArray? = externalCurveOidTlv
            val innerChildren = ByteArrayOutputStream()
            var cursor = outer.valueStart
            while (cursor < outer.end) {
                val child = readDerElement(sec1Der, cursor, outer.end)
                if (child.tag == 0xA0) {
                    // [0] EXPLICIT NamedCurve OID: move OID to PKCS#8 AlgorithmIdentifier.
                    curveOidTlv = sec1Der.copyOfRange(child.valueStart, child.end)
                } else {
                    innerChildren.write(sec1Der, child.start, child.end - child.start)
                }
                cursor = child.end
            }
            val resolvedCurveOid =
                requireNotNull(curveOidTlv) {
                    "SEC1 EC private key is missing NamedCurve OID parameters"
                }
            val ecAlgorithmId = derEncode(0x30, EC_PUBLIC_KEY_OID, resolvedCurveOid)
            val innerEcKey = derEncode(0x30, innerChildren.toByteArray())
            return derEncode(
                0x30,
                PKCS8_VERSION_0,
                ecAlgorithmId,
                derEncode(0x04, innerEcKey),
            )
        }

        private fun derEncode(
            tag: Int,
            vararg parts: ByteArray,
        ): ByteArray {
            val totalLen = parts.sumOf { it.size }
            val out = ByteArrayOutputStream(totalLen + 6)
            out.write(tag)
            when {
                totalLen < 0x80 -> out.write(totalLen)
                totalLen <= 0xFF -> {
                    out.write(0x81)
                    out.write(totalLen)
                }
                totalLen <= 0xFFFF -> {
                    out.write(0x82)
                    out.write(totalLen ushr 8)
                    out.write(totalLen and 0xFF)
                }
                else -> {
                    out.write(0x83)
                    out.write(totalLen ushr 16)
                    out.write((totalLen ushr 8) and 0xFF)
                    out.write(totalLen and 0xFF)
                }
            }
            parts.forEach { out.write(it) }
            return out.toByteArray()
        }

        private fun readDerElement(
            bytes: ByteArray,
            start: Int,
            limit: Int,
        ): DerElement {
            require(start + 2 <= limit) { "Truncated DER element at offset $start" }
            val tag = bytes[start].toInt() and 0xFF
            val lenByte = bytes[start + 1].toInt() and 0xFF
            val valueStart: Int
            val length: Int
            if ((lenByte and 0x80) == 0) {
                length = lenByte
                valueStart = start + 2
            } else {
                val lenBytes = lenByte and 0x7F
                require(lenBytes in 1..4 && start + 2 + lenBytes <= limit) {
                    "Invalid DER length encoding at offset $start"
                }
                var computed = 0
                for (i in 0 until lenBytes) {
                    computed = (computed shl 8) or (bytes[start + 2 + i].toInt() and 0xFF)
                }
                length = computed
                valueStart = start + 2 + lenBytes
            }
            val end = valueStart + length
            require(end <= limit) { "DER element exceeds buffer bounds: end=$end, limit=$limit" }
            return DerElement(tag = tag, start = start, valueStart = valueStart, end = end)
        }

        private data class DerElement(
            val tag: Int,
            val start: Int,
            val valueStart: Int,
            val end: Int,
        )
    }
}
