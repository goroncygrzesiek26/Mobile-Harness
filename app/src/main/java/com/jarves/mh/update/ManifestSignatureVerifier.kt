package com.jarves.mh.update

import java.security.KeyFactory
import java.security.PublicKey
import java.security.Signature
import java.security.spec.X509EncodedKeySpec
import java.util.Base64

/**
 * Verifies detached `SHA256withECDSA` (P-256) signatures for update manifests
 * (`mobile-harness-update.json`) using a pinned X.509 SPKI public key.
 * Works natively on Android API 28+ and JVM 17 without extra dependencies.
 */
object ManifestSignatureVerifier {
    private const val KEY_ALGORITHM = "EC"
    private const val SIGNATURE_ALGORITHM = "SHA256withECDSA"

    fun verify(payload: ByteArray, signatureBase64: String, publicKeyBase64: String): Boolean {
        if (signatureBase64.isBlank() || publicKeyBase64.isBlank()) return false
        return runCatching {
            val publicKey = decodePublicKey(publicKeyBase64)
            val signatureBytes = Base64.getDecoder().decode(signatureBase64.trim())
            val verifier = Signature.getInstance(SIGNATURE_ALGORITHM)
            verifier.initVerify(publicKey)
            verifier.update(payload)
            verifier.verify(signatureBytes)
        }.getOrDefault(false)
    }

    private fun decodePublicKey(publicKeyBase64: String): PublicKey {
        val cleaned = publicKeyBase64
            .replace("-----BEGIN PUBLIC KEY-----", "")
            .replace("-----END PUBLIC KEY-----", "")
            .replace(Regex("\\s+"), "")
        val keyBytes = Base64.getDecoder().decode(cleaned)
        return KeyFactory.getInstance(KEY_ALGORITHM).generatePublic(X509EncodedKeySpec(keyBytes))
    }
}
