package com.brahmadeo.supertonic.tts.books.cloud

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import com.brahmadeo.supertonic.tts.books.cloud.CloudLibraryClient.Companion.hex
import com.brahmadeo.supertonic.tts.books.cloud.CloudLibraryClient.Companion.sha
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.SecureRandom
import java.security.Signature
import java.security.spec.ECGenParameterSpec
import java.util.Base64

internal class CloudDeviceSigner(private val alias: String) {
    companion object {
        val standard = CloudDeviceSigner("skaz-cloud-signing-v1")
        private val signedHeaders = listOf("If-Match", "If-None-Match", "X-Skaz-Layers", "X-Skaz-Next-Token", "X-Skaz-Public-Key")

        internal fun canonical(method: String, path: String, tokenHash: String, timestamp: String, nonce: String,
                               digest: String, headers: Map<String, String>): String =
            (listOf("skaz-sign-v1", method, path, tokenHash, timestamp, nonce, digest) +
                signedHeaders.map { headers[it].orEmpty() } + listOfNotNull(headers[CloudLayerSource.HEADER])).joinToString("\n")

        /** Android's ECDSA returns DER and Web Crypto verifies two fixed-width integers. */
        fun rawSignature(der: ByteArray): ByteArray {
            var at = 0
            fun byte() = der[at++].toInt() and 0xff
            require(byte() == 0x30 && byte() == der.size - 2)
            val raw = ByteArray(64)
            for (part in 0..1) {
                require(byte() == 2)
                val len = byte()
                require(len in 1..33 && at + len <= der.size)
                val skipped = if (len == 33) 1 else 0
                if (skipped == 1) require(der[at] == 0.toByte())
                val width = len - skipped
                der.copyInto(raw, part * 32 + 32 - width, at + skipped, at + len)
                at += len
            }
            require(at == der.size)
            return raw
        }
    }

    private fun store() = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }

    @Synchronized private fun entry(): KeyStore.PrivateKeyEntry {
        val store = store()
        (store.getEntry(alias, null) as? KeyStore.PrivateKeyEntry)?.let { return it }
        KeyPairGenerator.getInstance(KeyProperties.KEY_ALGORITHM_EC, "AndroidKeyStore").apply {
            initialize(KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_SIGN)
                .setAlgorithmParameterSpec(ECGenParameterSpec("secp256r1"))
                .setDigests(KeyProperties.DIGEST_SHA256).build())
        }.generateKeyPair()
        return store().getEntry(alias, null) as KeyStore.PrivateKeyEntry
    }

    fun publicKey() = Base64.getUrlEncoder().withoutPadding().encodeToString(entry().certificate.publicKey.encoded)

    fun headers(method: String, path: String, token: String,
                headers: Map<String, String>, body: ByteArray?): Map<String, String> {
        val timestamp = (System.currentTimeMillis() / 1000).toString()
        val nonce = hex(ByteArray(16).also { SecureRandom().nextBytes(it) })
        val digest = sha(body ?: byteArrayOf())
        val canonical = canonical(method, path, sha(token.encodeToByteArray()), timestamp, nonce, digest, headers)
        val proof = Signature.getInstance("SHA256withECDSA").run {
            initSign(entry().privateKey)
            update(canonical.encodeToByteArray())
            hex(rawSignature(sign()))
        }
        return mapOf("X-Skaz-Timestamp" to timestamp, "X-Skaz-Nonce" to nonce,
            "X-Skaz-Body-SHA256" to digest, "X-Skaz-Signature" to proof)
    }
}
