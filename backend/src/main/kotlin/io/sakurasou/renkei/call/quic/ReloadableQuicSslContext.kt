package io.sakurasou.renkei.call.quic

import io.netty.handler.codec.quic.QuicSslContext
import io.netty.handler.codec.quic.QuicSslContextBuilder
import io.netty.handler.ssl.SslContext
import java.io.ByteArrayInputStream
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
        fun parseCertificates(bytes: ByteArray): Array<X509Certificate> =
            toX509Certificates(ByteArrayInputStream(bytes))

        fun parsePrivateKey(bytes: ByteArray): PrivateKey =
            toPrivateKey(ByteArrayInputStream(bytes), null)
    }
}
