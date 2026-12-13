package org.thoughtcrime.securesms.supabase

import android.util.Base64
import org.json.JSONObject
import java.security.MessageDigest
import java.util.UUID
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

data class DecryptedSixPinAttachment(
  val fileName: String,
  val mimeType: String,
  val bytes: ByteArray
)

/**
 * Client-side attachment encryption. The random AES-256 key and GCM IV are
 * included only in the message metadata encrypted by libsignal for each
 * recipient device. The Storage object contains AES-GCM ciphertext only.
 */
class EncryptedAttachmentService(
  private val repository: SupabaseChatRepository,
  private val libsignal: SupabaseLibsignalManager
) {
  suspend fun send(
    conversationId: String,
    fileName: String,
    mimeType: String,
    plaintext: ByteArray
  ): JSONObject {
    require(conversationId.isNotBlank()) { "Conversation ID is required." }
    require(plaintext.isNotEmpty()) { "The selected attachment is empty." }
    require(plaintext.size <= MAX_PLAINTEXT_BYTES) { "Attachments must be smaller than 20 MB." }
    val safeName = sanitizeFileName(fileName)
    require(mimeType.isNotBlank() && mimeType.length <= 120) { "A valid file type is required." }

    val key = generateAesKey()
    val keyBytes = key.encoded
      ?: throw IllegalStateException("The attachment encryption key is not exportable.")
    var encryptedBytes: ByteArray? = null
    var uploadedStoragePath: String? = null

    try {
      val cipher = Cipher.getInstance(TRANSFORMATION)
      cipher.init(Cipher.ENCRYPT_MODE, key)
      val ciphertext = cipher.doFinal(plaintext)
      encryptedBytes = ciphertext
      val iv = cipher.iv
      val digest = sha256(plaintext)
      val storagePath = "$conversationId/${UUID.randomUUID()}.enc"
      uploadedStoragePath = storagePath

      repository.uploadEncryptedAttachment(storagePath, ciphertext)

      val metadata = JSONObject()
        .put("kind", "6pin_attachment")
        .put("version", ATTACHMENT_VERSION)
        .put("storage_path", storagePath)
        .put("file_name", safeName)
        .put("mime_type", mimeType)
        .put("plain_size", plaintext.size)
        .put("sha256", digest)
        .put("key", Base64.encodeToString(keyBytes, Base64.NO_WRAP))
        .put("iv", Base64.encodeToString(iv, Base64.NO_WRAP))

      val encryptedMetadata = libsignal.encryptForConversation(conversationId, metadata.toString())
      val message = repository.sendEncryptedTextMessage(
        conversationId = conversationId,
        payload = encryptedMetadata,
        messageType = "file"
      )

      val messageId = message.optString("id")
      if (messageId.isNotBlank()) {
        // This table contains only generic, non-secret metadata; the actual
        // filename, media type and decryption key remain in the E2EE envelope.
        runCatching {
          repository.createEncryptedAttachmentRecord(
            messageId = messageId,
            conversationId = conversationId,
            storagePath = storagePath,
            encryptedSizeBytes = ciphertext.size.toLong()
          )
        }
      }
      return message
    } catch (error: Exception) {
      uploadedStoragePath?.let { path ->
        runCatching { repository.deleteEncryptedAttachment(path) }
      }
      throw error
    } finally {
      keyBytes.fill(0)
      encryptedBytes?.fill(0)
    }
  }

  suspend fun download(
    conversationId: String,
    senderUserId: String,
    encryptedMessageEnvelope: String,
    decryptedMetadataText: String? = null
  ): DecryptedSixPinAttachment? {
    require(conversationId.isNotBlank())
    val metadataText = decryptedMetadataText
      ?: libsignal.decryptForThisDevice(senderUserId, encryptedMessageEnvelope)
      ?: return null
    val metadata = JSONObject(metadataText)
    require(metadata.optString("kind") == "6pin_attachment")
    require(metadata.optInt("version") == ATTACHMENT_VERSION)

    val storagePath = metadata.optString("storage_path")
    require(storagePath.startsWith("$conversationId/")) {
      "This attachment does not belong to the open conversation."
    }
    val keyBytes = Base64.decode(metadata.optString("key"), Base64.NO_WRAP)
    val iv = Base64.decode(metadata.optString("iv"), Base64.NO_WRAP)
    var encryptedBytes: ByteArray? = null
    var plaintextBytes: ByteArray? = null
    var returnedPlaintext = false

    try {
      require(keyBytes.size == AES_KEY_BYTES && iv.size == GCM_IV_BYTES) {
        "The encrypted attachment key metadata is invalid."
      }

      val downloaded = repository.downloadEncryptedAttachment(storagePath)
      encryptedBytes = downloaded
      val cipher = Cipher.getInstance(TRANSFORMATION)
      cipher.init(
        Cipher.DECRYPT_MODE,
        javax.crypto.spec.SecretKeySpec(keyBytes, "AES"),
        GCMParameterSpec(GCM_TAG_BITS, iv)
      )
      val plaintext = cipher.doFinal(downloaded)
      plaintextBytes = plaintext
      require(plaintext.size == metadata.optInt("plain_size", -1)) {
        "The downloaded attachment size does not match its encrypted metadata."
      }
      require(sha256(plaintext) == metadata.optString("sha256")) {
        "The downloaded attachment failed its integrity check."
      }

      val result = DecryptedSixPinAttachment(
        fileName = sanitizeFileName(metadata.optString("file_name")),
        mimeType = metadata.optString("mime_type").ifBlank { "application/octet-stream" },
        bytes = plaintext
      )
      returnedPlaintext = true
      return result
    } finally {
      keyBytes.fill(0)
      iv.fill(0)
      encryptedBytes?.fill(0)
      if (!returnedPlaintext) plaintextBytes?.fill(0)
    }
  }

  private fun generateAesKey(): SecretKey {
    return KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
  }

  private fun sha256(bytes: ByteArray): String =
    MessageDigest.getInstance("SHA-256").digest(bytes)
      .joinToString("") { "%02x".format(it) }

  private fun sanitizeFileName(value: String): String {
    val leaf = value.substringAfterLast('/').substringAfterLast('\\')
      .replace(Regex("[\\u0000-\\u001f]"), "")
      .trim()
      .take(120)
    return leaf.ifBlank { "attachment" }
  }

  private companion object {
    const val TRANSFORMATION = "AES/GCM/NoPadding"
    const val AES_KEY_BYTES = 32
    const val GCM_IV_BYTES = 12
    const val GCM_TAG_BITS = 128
    const val ATTACHMENT_VERSION = 1
    const val MAX_PLAINTEXT_BYTES = 20 * 1024 * 1024 - 32
  }
}
