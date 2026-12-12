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

/**
 * Speichert die Quellen der Playlists (URL mit Benutzername/Passwort bzw. Datei-URI) und das
 * Passwort des MQTT-Brokers (Home Assistant) verschlüsselt.
 * Der AES-256-GCM-Schlüssel liegt im Android Keystore und verlässt ihn nie;
 * in den SharedPreferences steht nur `iv:chiffrat` (Base64).
 */
class SecureStore(context: Context) {
    private val prefs = context.getSharedPreferences("secure_store", Context.MODE_PRIVATE)

    /** Quelle einer Playlist (Schlüssel = id aus der PlaylistRegistry). */
    fun savePlaylistSource(id: UInt, source: String) = save("$KEY_URL.$id", source)

    /** `null`, wenn nichts gespeichert ist oder der Schlüssel nicht mehr passt. */
    fun loadPlaylistSource(id: UInt): String? = load("$KEY_URL.$id")

    fun removePlaylistSource(id: UInt) = prefs.edit().remove("$KEY_URL.$id").apply()

    /** Playlist-URL aus Versionen vor 0.10 (nur eine Playlist); nur für die Übernahme. */
    fun loadLegacyPlaylistUrl(): String? = load(KEY_URL)

    fun removeLegacyPlaylistUrl() = prefs.edit().remove(KEY_URL).apply()

    /** Passwort des MQTT-Brokers; `null` oder leer = löschen. */
    fun saveHaPassword(password: String?) {
        if (password.isNullOrEmpty()) prefs.edit().remove(KEY_HA).apply() else save(KEY_HA, password)
    }

    fun loadHaPassword(): String? = load(KEY_HA)

    private fun save(name: String, plain: String) {
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, key())
        val ct = cipher.doFinal(plain.toByteArray(Charsets.UTF_8))
        prefs.edit().putString(name, b64(cipher.iv) + ":" + b64(ct)).apply()
    }

    private fun load(name: String): String? {
        val stored = prefs.getString(name, null) ?: return null
        return try {
            val (iv, ct) = stored.split(":", limit = 2).map { Base64.decode(it, Base64.NO_WRAP) }
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(128, iv))
            String(cipher.doFinal(ct), Charsets.UTF_8)
        } catch (e: Exception) {
            // Manipuliert oder Schlüssel verloren: verwerfen statt abstürzen.
            prefs.edit().remove(name).apply()
            null
        }
    }

    private fun key(): SecretKey {
        val ks = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (ks.getKey(ALIAS, null) as? SecretKey)?.let { return it }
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
        const val ALIAS = "playlist_url_key"
        const val KEY_URL = "playlist_url"
        const val KEY_HA = "ha_password"
        const val TRANSFORMATION = "AES/GCM/NoPadding"
    }
}
