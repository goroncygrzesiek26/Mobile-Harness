package com.jarves.mh.update

import java.security.KeyPairGenerator
import java.security.Signature
import java.security.spec.ECGenParameterSpec
import java.util.Base64
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ManifestSignatureVerifierTest {
    private fun generateEcKeyPair() = KeyPairGenerator.getInstance("EC").apply {
        initialize(ECGenParameterSpec("secp256r1"))
    }.generateKeyPair()

    private fun sign(payload: ByteArray, privateKey: java.security.PrivateKey): String {
        val signer = Signature.getInstance("SHA256withECDSA")
        signer.initSign(privateKey)
        signer.update(payload)
        return Base64.getEncoder().encodeToString(signer.sign())
    }

    @Test
    fun verifiesValidSignatureWithRawAndPemPublicKey() {
        val pair = generateEcKeyPair()
        val payload = """{"versionCode":13,"versionName":"1.0.12"}""".toByteArray(Charsets.UTF_8)
        val signature = sign(payload, pair.private)
        val rawPub = Base64.getEncoder().encodeToString(pair.public.encoded)
        val pemPub = "-----BEGIN PUBLIC KEY-----\n$rawPub\n-----END PUBLIC KEY-----"

        assertTrue(ManifestSignatureVerifier.verify(payload, signature, rawPub))
        assertTrue(ManifestSignatureVerifier.verify(payload, signature, pemPub))
    }

    @Test
    fun rejectsTamperedPayloadWrongKeyOrInvalidSignature() {
        val pairA = generateEcKeyPair()
        val pairB = generateEcKeyPair()
        val payload = """{"versionCode":13}""".toByteArray(Charsets.UTF_8)
        val tampered = """{"versionCode":14}""".toByteArray(Charsets.UTF_8)
        val signature = sign(payload, pairA.private)
        val pubA = Base64.getEncoder().encodeToString(pairA.public.encoded)
        val pubB = Base64.getEncoder().encodeToString(pairB.public.encoded)

        assertFalse(ManifestSignatureVerifier.verify(tampered, signature, pubA))
        assertFalse(ManifestSignatureVerifier.verify(payload, signature, pubB))
        assertFalse(ManifestSignatureVerifier.verify(payload, "", pubA))
        assertFalse(ManifestSignatureVerifier.verify(payload, "not-valid-base64!!!", pubA))
    }
}
