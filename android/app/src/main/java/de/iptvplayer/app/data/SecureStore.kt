package de.iptvplayer.app.data

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

class SecureStore(context: Context) {
    private val prefs = context.getSharedPreferences("secure_store", Context.MODE_PRIVATE)

    fun savePlaylistSource(id: UInt, source: String) = save("$KEY_URL.$id", source)

    fun hasPlaylistSource(id: UInt): Boolean = prefs.contains("$KEY_URL.$id")

    fun loadPlaylistSource(id: UInt): String? = load("$KEY_URL.$id")

    fun removePlaylistSource(id: UInt) = prefs.edit().remove("$KEY_URL.$id").apply()

    fun loadLegacyPlaylistUrl(): String? = load(KEY_URL)

    fun removeLegacyPlaylistUrl() = prefs.edit().remove(KEY_URL).apply()

    fun saveHaPassword(password: String?) {
        if (password.isNullOrEmpty()) prefs.edit().remove(KEY_HA).apply() else save(KEY_HA, password)
    }

    fun loadHaPassword(): String? = load(KEY_HA)

    fun saveSmbTarget(json: String?) {
        if (json.isNullOrEmpty()) prefs.edit().remove(KEY_SMB).apply() else save(KEY_SMB, json)
    }

    fun loadSmbTarget(): String? = load(KEY_SMB)

    fun saveMediaSources(json: String?) {
        if (json.isNullOrEmpty()) prefs.edit().remove(KEY_MEDIA).apply() else save(KEY_MEDIA, json)
    }

    fun loadMediaSources(): String? = load(KEY_MEDIA)

    private fun save(name: String, plain: String) {
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, key())
        val ct = cipher.doFinal(plain.toByteArray(Charsets.UTF_8))
        prefs.edit().putString(name, b64(cipher.iv) + ":" + b64(ct)).apply()
    }

    private fun load(name: String): String? {
        val stored = prefs.getString(name, null) ?: return null
        repeat(READ_TRIES) { attempt ->
            runCatching { decrypt(stored) }.onSuccess { return it }
            if (attempt < READ_TRIES - 1) Thread.sleep(READ_RETRY_MS)
        }
        return null
    }

    private fun decrypt(stored: String): String {
        val (iv, ct) = stored.split(":", limit = 2).map { Base64.decode(it, Base64.NO_WRAP) }
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.DECRYPT_MODE, checkNotNull(existingKey()), GCMParameterSpec(128, iv))
        return String(cipher.doFinal(ct), Charsets.UTF_8)
    }

    private fun existingKey(): SecretKey? =
        KeyStore.getInstance("AndroidKeyStore").apply { load(null) }.getKey(ALIAS, null) as? SecretKey

    @Synchronized
    private fun key(): SecretKey {
        existingKey()?.let { return it }
        val gen = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
        gen.init(
            KeyGenParameterSpec.Builder(ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .build()
        )
        return gen.generateKey()
    }

    private fun b64(b: ByteArray) = Base64.encodeToString(b, Base64.NO_WRAP)

    private companion object {
        const val READ_TRIES = 3
        const val READ_RETRY_MS = 150L
        const val ALIAS = "playlist_url_key"
        const val KEY_URL = "playlist_url"
        const val KEY_HA = "ha_password"
        const val KEY_SMB = "smb_target"
        const val KEY_MEDIA = "media_sources"
        const val TRANSFORMATION = "AES/GCM/NoPadding"
    }
}
