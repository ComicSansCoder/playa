package app.playa.data

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import org.json.JSONObject
import java.io.File
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * The user's own keys for Spotify and Apple Music. Each value is encrypted with a key that lives
 * in Android's keystore (it never leaves the phone's secure hardware) and stored in the
 * no-backup folder, so a backup of the phone carries neither the keys nor what unlocks them.
 * Values are never logged or shown again once saved.
 */
class Secrets(ctx: Context) {
    private val file = File(ctx.noBackupFilesDir, "secrets.json")
    private val lock = Any()
    private val _names = MutableStateFlow(load().keys().asSequence().toSet())
    /** Which secrets are saved (names only). */
    val names: StateFlow<Set<String>> = _names

    fun get(name: String): String? = synchronized(lock) {
        val enc = load().optString(name).takeIf { it.isNotEmpty() } ?: return null
        runCatching {
            val bytes = Base64.decode(enc, Base64.NO_WRAP)
            val c = Cipher.getInstance("AES/GCM/NoPadding")
            c.init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(128, bytes, 0, 12))
            String(c.doFinal(bytes, 12, bytes.size - 12), Charsets.UTF_8)
        }.getOrNull()   // Unreadable (the keystore key was reset): as if never saved.
    }

    /** Saves [value], or forgets [name] when it's null or blank. */
    fun put(name: String, value: String?) = synchronized(lock) {
        val o = load()
        if (value.isNullOrBlank()) o.remove(name)
        else {
            val c = Cipher.getInstance("AES/GCM/NoPadding")
            c.init(Cipher.ENCRYPT_MODE, key())
            val iv = c.iv
            require(iv.size == 12)
            o.put(name, Base64.encodeToString(iv + c.doFinal(value.trim().toByteArray(Charsets.UTF_8)), Base64.NO_WRAP))
        }
        val tmp = File(file.path + ".tmp")
        tmp.writeText(o.toString()); tmp.renameTo(file)
        _names.value = o.keys().asSequence().toSet()
    }

    private fun load(): JSONObject = runCatching { JSONObject(file.readText()) }.getOrElse { JSONObject() }

    private fun key(): SecretKey {
        val ks = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (ks.getKey(ALIAS, null) as? SecretKey)?.let { return it }
        val g = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
        g.init(KeyGenParameterSpec.Builder(ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM).setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .setKeySize(256).build())
        return g.generateKey()
    }

    companion object {
        private const val ALIAS = "playa-secrets"
        const val SPOTIFY_ID = "spotify_client_id"
        const val SPOTIFY_SECRET = "spotify_client_secret"
        const val APPLE_TOKEN = "apple_music_token"
        const val LISTENBRAINZ = "listenbrainz_token"
        const val LASTFM = "lastfm_api_key"
    }
}
