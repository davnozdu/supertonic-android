package com.brahmadeo.supertonic.tts.books.cloud

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import org.json.JSONObject
import java.security.KeyStore
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

internal object CloudLibrarySettings {
    private const val ALIAS = "skaz-cloud-participant"
    private const val DAY_MS = 86_400_000L
    private fun prefs(context: Context) = context.getSharedPreferences("skaz_cloud_library", Context.MODE_PRIVATE)

    fun enabled(context: Context) = prefs(context).getBoolean("enabled", false)
    fun setEnabled(context: Context, enabled: Boolean) { prefs(context).edit().putBoolean("enabled", enabled).apply() }
    fun shouldCheck(context: Context, id: Long, contributing: Boolean): Boolean =
        System.currentTimeMillis() - prefs(context).getLong("checked_${id}_$contributing", 0) >= DAY_MS
    fun checked(context: Context, id: Long, contributing: Boolean) {
        prefs(context).edit().putLong("checked_${id}_$contributing", System.currentTimeMillis()).apply()
    }

    fun fingerprint(context: Context, id: Long, fileSha: String): String? =
        prefs(context).getString("fingerprint_$id", null)?.split(':', limit = 2)
            ?.takeIf { it.size == 2 && it[0] == fileSha }?.get(1)

    fun rememberFingerprint(context: Context, id: Long, fileSha: String, key: String) {
        prefs(context).edit().putString("fingerprint_$id", "$fileSha:$key").apply()
    }

    fun rememberDownload(context: Context, id: Long, json: String) {
        prefs(context).edit().putString("download_$id", CloudLibraryClient.sha(json.encodeToByteArray())).apply()
    }

    fun wasDownloaded(context: Context, id: Long, json: String): Boolean =
        prefs(context).getString("download_$id", null)?.let { it == CloudLibraryClient.sha(json.encodeToByteArray()) } == true

    fun forgetBook(context: Context, id: Long) {
        prefs(context).edit().remove("fingerprint_$id").remove("download_$id")
            .remove("checked_${id}_true").remove("checked_${id}_false").apply()
    }

    fun newToken(): String = CloudLibraryClient.hex(ByteArray(32).also { SecureRandom().nextBytes(it) })

    private fun key(): SecretKey {
        val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        return (store.getKey(ALIAS, null) as? SecretKey) ?: KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore").apply {
            init(KeyGenParameterSpec.Builder(ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM).setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE).build())
        }.generateKey()
    }

    private fun read(context: Context): JSONObject? = runCatching {
        val parts = prefs(context).getString("credential", null)?.split(':') ?: return null
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(128, Base64.decode(parts[0], Base64.NO_WRAP)))
        JSONObject(cipher.doFinal(Base64.decode(parts[1], Base64.NO_WRAP)).decodeToString())
    }.getOrNull()

    private fun save(context: Context, state: JSONObject) {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding").apply { init(Cipher.ENCRYPT_MODE, key()) }
        val value = Base64.encodeToString(cipher.iv, Base64.NO_WRAP) + ":" +
            Base64.encodeToString(cipher.doFinal(state.toString().encodeToByteArray()), Base64.NO_WRAP)
        check(prefs(context).edit().putString("credential", value).commit())
    }

    @Synchronized fun connect(context: Context): CloudLibraryClient? {
        if (!enabled(context)) return null
        val allowed = { enabled(context) }
        val now = System.currentTimeMillis()
        val state = read(context)?.takeIf { it.optBoolean("signed") }
            ?: JSONObject().put("token", newToken()).put("signed", true).also { save(context, it) }
        val token = state.getString("token")
        val client = CloudLibraryClient(token, allowed = allowed)
        val issued = state.optLong("issued")
        if (issued == 0L) {
            client.enroll()
            save(context, state.put("issued", now))
            return client
        }
        if (now - issued < 28 * DAY_MS) return client
        val next = state.optString("pending").ifBlank {
            newToken().also { save(context, state.put("pending", it)) }
        }
        val replacement = CloudLibraryClient(next, allowed = allowed)
        try {
            client.rotate(next)
        } catch (failure: CloudLibraryClient.Failure) {
            if (failure.status != 401) throw failure
            // A device inactive beyond the server's renewal window can join with its new token.
            replacement.enroll()
        }
        state.remove("pending")
        save(context, state.put("token", next).put("issued", now))
        return replacement
    }
}
