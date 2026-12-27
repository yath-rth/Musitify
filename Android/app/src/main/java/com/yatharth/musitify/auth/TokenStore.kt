package com.yatharth.musitify.auth

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import android.util.Log
import androidx.core.content.edit
import dagger.hilt.android.qualifiers.ApplicationContext
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import javax.inject.Inject
import javax.inject.Singleton

/** Who is signed in on this device. Everything but the token is non-secret. */
data class StoredSession(
    val token: String,
    val userId: String,
    val username: String,
    val deviceId: String,
    val expiresAt: Long,
)

/**
 * Keeps the session token encrypted with an AES key that lives in the Android Keystore,
 * so the token can't be read off a backup or a copied data folder. The prefs file is
 * also excluded from backups (see res/xml/backup_rules.xml).
 *
 * The decrypted token is held in memory so the OkHttp interceptor can read it
 * without blocking.
 */
@Singleton
class TokenStore @Inject constructor(
    @ApplicationContext context: Context
) {
    private val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    @Volatile private var session: StoredSession? = load()

    fun token(): String? = session?.token

    fun session(): StoredSession? = session

    /** The account that last signed in here. Kept after logout to detect an account switch. */
    fun lastUserId(): String? = prefs.getString(KEY_LAST_USER_ID, null)

    @Synchronized
    fun save(newSession: StoredSession) {
        val encrypted = encrypt(newSession.token)
        prefs.edit {
            putString(KEY_TOKEN, encrypted)
            putString(KEY_USER_ID, newSession.userId)
            putString(KEY_USERNAME, newSession.username)
            putString(KEY_DEVICE_ID, newSession.deviceId)
            putLong(KEY_EXPIRES_AT, newSession.expiresAt)
            putString(KEY_LAST_USER_ID, newSession.userId)
        }
        session = newSession
    }

    /**
     * Forgets the token and identity. Returns true if there was a session to clear,
     * which lets callers handle a burst of 401s only once.
     */
    @Synchronized
    fun clear(): Boolean {
        val had = session != null
        prefs.edit {
            remove(KEY_TOKEN)
            remove(KEY_USER_ID)
            remove(KEY_USERNAME)
            remove(KEY_DEVICE_ID)
            remove(KEY_EXPIRES_AT)
        }
        session = null
        return had
    }

    private fun load(): StoredSession? {
        val encrypted = prefs.getString(KEY_TOKEN, null) ?: return null
        val token = decrypt(encrypted) ?: return null
        return StoredSession(
            token = token,
            userId = prefs.getString(KEY_USER_ID, null) ?: return null,
            username = prefs.getString(KEY_USERNAME, null) ?: "",
            deviceId = prefs.getString(KEY_DEVICE_ID, null) ?: "",
            expiresAt = prefs.getLong(KEY_EXPIRES_AT, 0L),
        )
    }

    // ---- Keystore-backed AES-GCM ----

    private fun key(): SecretKey {
        val keyStore = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
        (keyStore.getEntry(KEY_ALIAS, null) as? KeyStore.SecretKeyEntry)?.let { return it.secretKey }
        val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, ANDROID_KEYSTORE)
        generator.init(
            KeyGenParameterSpec.Builder(
                KEY_ALIAS,
                KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT
            )
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .build()
        )
        return generator.generateKey()
    }

    private fun encrypt(plain: String): String {
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, key())
        val sealed = cipher.doFinal(plain.toByteArray(Charsets.UTF_8))
        return b64(cipher.iv) + ":" + b64(sealed)
    }

    private fun decrypt(stored: String): String? = try {
        val (iv, sealed) = stored.split(":", limit = 2).map { Base64.decode(it, Base64.NO_WRAP) }
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(128, iv))
        String(cipher.doFinal(sealed), Charsets.UTF_8)
    } catch (e: Exception) {
        // The key is gone (app data restored elsewhere, keystore reset): treat as signed out.
        Log.w(TAG, "Stored token could not be decrypted; signing out")
        null
    }

    private fun b64(bytes: ByteArray) = Base64.encodeToString(bytes, Base64.NO_WRAP)

    private companion object {
        const val TAG = "TokenStore"
        const val PREFS_NAME = "musitify_auth"
        const val ANDROID_KEYSTORE = "AndroidKeyStore"
        const val KEY_ALIAS = "musitify_session_token"
        const val TRANSFORMATION = "AES/GCM/NoPadding"

        const val KEY_TOKEN = "token"
        const val KEY_USER_ID = "user_id"
        const val KEY_USERNAME = "username"
        const val KEY_DEVICE_ID = "device_id"
        const val KEY_EXPIRES_AT = "expires_at"
        const val KEY_LAST_USER_ID = "last_user_id"
    }
}
