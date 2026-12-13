package org.thoughtcrime.securesms.supabase

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import org.json.JSONArray
import org.json.JSONObject
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * Account-scoped encrypted cache for decrypted message previews.
 * It prevents repeated libsignal decryption of already-consumed ratchet messages
 * and preserves local previews after the Activity/process is recreated.
 */
class SupabaseEncryptedMessageCache(context: Context, private val userId: String) {
  private val preferences = context.applicationContext.getSharedPreferences("6pin_message_cache_" + userId, Context.MODE_PRIVATE)
  private val keyAlias = "org.thoughtcrime.securesms.6pin.message-cache." + userId.replace("-", "_")
  private val associatedData = ("6PIN_MESSAGE_CACHE_V1:" + userId).toByteArray(Charsets.UTF_8)
  private val lock = Any()

  init { require(userId.isNotBlank()) { "A signed-in 6PIN account is required." } }

  fun get(messageId: String): String? = synchronized(lock) {
    require(messageId.isNotBlank())
    val entries = readStateUnlocked().optJSONArray("entries") ?: return@synchronized null
    for (index in entries.length() - 1 downTo 0) {
      val row = entries.optJSONObject(index) ?: continue
      if (row.optString("id") == messageId) return@synchronized row.optString("text").takeIf { it.isNotBlank() }
    }
    null
  }

  fun put(messageId: String, plaintext: String) = synchronized(lock) {
    require(messageId.isNotBlank())
    var entries = JSONArray()
    val current = readStateUnlocked().optJSONArray("entries") ?: JSONArray()
    for (index in 0 until current.length()) {
      val row = current.optJSONObject(index) ?: continue
      if (row.optString("id") != messageId) entries.put(row)
    }
    entries.put(JSONObject().put("id", messageId).put("text", plaintext))
    while (entries.length() > MAX_ENTRIES) {
      val trimmed = JSONArray()
      for (index in 1 until entries.length()) trimmed.put(entries.opt(index))
      entries = trimmed
    }
    writeStateUnlocked(JSONObject().put("entries", entries))
  }

  fun clear() = synchronized(lock) {
    preferences.edit().remove(STATE_KEY).commit()
    runCatching { KeyStore.getInstance(ANDROID_KEY_STORE).apply { load(null) }.deleteEntry(keyAlias) }
  }

  private fun readStateUnlocked(): JSONObject {
    val stored = preferences.getString(STATE_KEY, null) ?: return JSONObject()
    return try {
      JSONObject(String(decrypt(Base64.decode(stored, Base64.NO_WRAP)), Charsets.UTF_8))
    } catch (_: Exception) {
      preferences.edit().remove(STATE_KEY).commit()
      JSONObject()
    }
  }

  private fun writeStateUnlocked(state: JSONObject) {
    val encrypted = encrypt(state.toString().toByteArray(Charsets.UTF_8))
    val encoded = Base64.encodeToString(encrypted, Base64.NO_WRAP)
    check(preferences.edit().putString(STATE_KEY, encoded).commit()) { "Could not save the encrypted 6PIN message cache." }
  }

  private fun encrypt(plaintext: ByteArray): ByteArray {
    val cipher = Cipher.getInstance(TRANSFORMATION)
    cipher.init(Cipher.ENCRYPT_MODE, getOrCreateKey())
    cipher.updateAAD(associatedData)
    return cipher.iv + cipher.doFinal(plaintext)
  }

  private fun decrypt(encrypted: ByteArray): ByteArray {
    require(encrypted.size > IV_LENGTH)
    val iv = encrypted.copyOfRange(0, IV_LENGTH)
    val payload = encrypted.copyOfRange(IV_LENGTH, encrypted.size)
    val cipher = Cipher.getInstance(TRANSFORMATION)
    cipher.init(Cipher.DECRYPT_MODE, getOrCreateKey(), GCMParameterSpec(TAG_LENGTH_BITS, iv))
    cipher.updateAAD(associatedData)
    return cipher.doFinal(payload)
  }

  private fun getOrCreateKey(): SecretKey {
    val keyStore = KeyStore.getInstance(ANDROID_KEY_STORE).apply { load(null) }
    (keyStore.getKey(keyAlias, null) as? SecretKey)?.let { return it }
    val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, ANDROID_KEY_STORE)
    generator.init(
      KeyGenParameterSpec.Builder(keyAlias, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
        .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
        .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
        .setKeySize(256)
        .setRandomizedEncryptionRequired(true)
        .build()
    )
    return generator.generateKey()
  }

  private companion object {
    const val ANDROID_KEY_STORE = "AndroidKeyStore"
    const val TRANSFORMATION = "AES/GCM/NoPadding"
    const val IV_LENGTH = 12
    const val TAG_LENGTH_BITS = 128
    const val STATE_KEY = "encrypted_message_cache_v1"
    const val MAX_ENTRIES = 1000
  }
}
