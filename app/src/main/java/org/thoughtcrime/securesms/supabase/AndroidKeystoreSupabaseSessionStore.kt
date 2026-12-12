package org.thoughtcrime.securesms.supabase

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import org.json.JSONObject
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * Persists Supabase tokens as AES-GCM ciphertext protected by an Android Keystore key.
 *
 * The preference file contains ciphertext only. If the device key is lost or the
 * stored blob fails authentication, the session is discarded and the user must sign in again.
 */
class AndroidKeystoreSupabaseSessionStore(
  context: Context
) : SupabaseSessionStore {
  private val preferences = context.applicationContext.getSharedPreferences(PREFERENCES_NAME, Context.MODE_PRIVATE)

  override fun currentSession(): SupabaseSession? = synchronized(lock) {
    val encryptedValue = preferences.getString(SESSION_KEY, null) ?: return@synchronized null

    try {
      val plaintext = decrypt(Base64.decode(encryptedValue, Base64.NO_WRAP))
      val json = JSONObject(plaintext.toString(Charsets.UTF_8))
      val userId = json.optString("user_id")
      val accessToken = json.optString("access_token")
      if (userId.isBlank() || accessToken.isBlank()) {
        clearSessionLocked(deleteKeystoreKey = true)
        return@synchronized null
      }

      SupabaseSession(
        userId = userId,
        email = json.optString("email").takeIf { it.isNotBlank() && it != "null" },
        accessToken = accessToken,
        refreshToken = json.optString("refresh_token").takeIf { it.isNotBlank() && it != "null" },
        expiresAtEpochSeconds = json.optLong("expires_at")
      )
    } catch (_: Exception) {
      clearSessionLocked(deleteKeystoreKey = true)
      null
    }
  }

  override fun saveSession(session: SupabaseSession) = synchronized(lock) {
    val json = JSONObject()
      .put("user_id", session.userId)
      .put("email", session.email ?: JSONObject.NULL)
      .put("access_token", session.accessToken)
      .put("refresh_token", session.refreshToken ?: JSONObject.NULL)
      .put("expires_at", session.expiresAtEpochSeconds)

    val encrypted = encrypt(json.toString().toByteArray(Charsets.UTF_8))
    val encoded = Base64.encodeToString(encrypted, Base64.NO_WRAP)
    check(preferences.edit().putString(SESSION_KEY, encoded).commit()) {
      "Could not persist the encrypted Supabase session."
    }
  }

  override fun clearSession() = synchronized(lock) {
    clearSessionLocked(deleteKeystoreKey = true)
  }

  private fun encrypt(plaintext: ByteArray): ByteArray {
    val cipher = Cipher.getInstance(TRANSFORMATION)
    cipher.init(Cipher.ENCRYPT_MODE, getOrCreateKey())
    cipher.updateAAD(ASSOCIATED_DATA)
    val ciphertext = cipher.doFinal(plaintext)
    return cipher.iv + ciphertext
  }

  private fun decrypt(encrypted: ByteArray): ByteArray {
    require(encrypted.size > GCM_IV_LENGTH) { "Stored Supabase session is invalid." }
    val iv = encrypted.copyOfRange(0, GCM_IV_LENGTH)
    val ciphertext = encrypted.copyOfRange(GCM_IV_LENGTH, encrypted.size)
    val cipher = Cipher.getInstance(TRANSFORMATION)
    cipher.init(Cipher.DECRYPT_MODE, getOrCreateKey(), GCMParameterSpec(GCM_TAG_LENGTH_BITS, iv))
    cipher.updateAAD(ASSOCIATED_DATA)
    return cipher.doFinal(ciphertext)
  }

  private fun getOrCreateKey(): SecretKey {
    val keyStore = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
    val existingKey = keyStore.getKey(KEY_ALIAS, null) as? SecretKey
    if (existingKey != null) return existingKey

    val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, ANDROID_KEYSTORE)
    generator.init(
      KeyGenParameterSpec.Builder(
        KEY_ALIAS,
        KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT
      )
        .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
        .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
        .setKeySize(256)
        .setRandomizedEncryptionRequired(true)
        .build()
    )
    return generator.generateKey()
  }

  private fun clearSessionLocked(deleteKeystoreKey: Boolean) {
    preferences.edit().remove(SESSION_KEY).commit()
    if (deleteKeystoreKey) {
      runCatching {
        KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }.deleteEntry(KEY_ALIAS)
      }
    }
  }

  private companion object {
    const val PREFERENCES_NAME = "6pin_supabase_session"
    const val SESSION_KEY = "encrypted_session"
    const val KEY_ALIAS = "org.thoughtcrime.securesms.supabase.session"
    const val ANDROID_KEYSTORE = "AndroidKeyStore"
    const val TRANSFORMATION = "AES/GCM/NoPadding"
    const val GCM_IV_LENGTH = 12
    const val GCM_TAG_LENGTH_BITS = 128
    val ASSOCIATED_DATA = "6PIN_SUPABASE_SESSION_V1".toByteArray(Charsets.UTF_8)
    val lock = Any()
  }
}
