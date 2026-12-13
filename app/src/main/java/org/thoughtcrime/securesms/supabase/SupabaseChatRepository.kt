package org.thoughtcrime.securesms.supabase

import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

enum class SupabaseConversationKind(val wireValue: String) {
  DIRECT("direct"),
  GROUP("group")
}

/**
 * The networking layer accepts encoded ciphertext only. The caller must produce
 * this value from the app's libsignal session; this type does not encrypt data.
 */
data class SupabaseEncryptedTextPayload(
  val encodedCiphertext: String,
  val encryptionVersion: Int
) {
  init {
    require(encodedCiphertext.isNotBlank()) { "Ciphertext is required; plaintext messages are not accepted." }
    require(encryptionVersion > 0) { "Encryption version must be positive." }
  }
}

/**
 * RLS-scoped repository for the 6PIN conversation schema.
 *
 * Reads never select the legacy plaintext message body. New text messages are
 * always written with body = null and a positive encryption version.
 */
class SupabaseChatRepository(
  private val restClient: SupabaseRestClient,
  private val sessionProvider: SupabaseSessionProvider
) {
  suspend fun loadMyProfile(): JSONObject? {
    val userId = requireUserId()
    val rows = JSONArray(
      restClient.request(
        method = "GET",
        path = "rest/v1/profiles",
        queryParameters = mapOf(
          "id" to "eq.$userId",
          "select" to "id,username,display_name,avatar_path,bio,created_at,updated_at,last_seen_at"
        )
      )
    )
    return rows.optJSONObject(0)
  }

  suspend fun upsertMyProfile(
    displayName: String,
    username: String? = null,
    bio: String = ""
  ): JSONObject? {
    require(displayName.length <= 80) { "Display name is too long." }
    require(bio.length <= 160) { "Profile bio is too long." }

    val payload = JSONObject()
      .put("id", requireUserId())
      .put("display_name", displayName)
      .put("bio", bio)

    if (username != null) payload.put("username", username)

    val rows = JSONArray(
      restClient.request(
        method = "POST",
        path = "rest/v1/profiles",
        queryParameters = mapOf("on_conflict" to "id"),
        body = payload.toString(),
        headers = mapOf("Prefer" to "resolution=merge-duplicates,return=representation")
      )
    )
    return rows.optJSONObject(0)
  }


  /**
   * Searches only profiles that the current account is allowed to discover.
   * The database's profile RLS policy remains authoritative.
   */
  suspend fun searchProfiles(query: String, limit: Int = 20): JSONArray {
    val normalized = query.trim()
    require(normalized.length in 3..48) { "Enter at least 3 characters to search for a 6PIN user." }
    require(limit in 1..50) { "Profile search limit must be between 1 and 50." }
    val safeTerm = normalized
      .replace("\\", "\\\\")
      .replace("%", "\\%")
      .replace("_", "\\_")
      .replace("*", "")
      .replace(",", "")
      .replace("(", "")
      .replace(")", "")

    return JSONArray(
      restClient.request(
        method = "GET",
        path = "rest/v1/profiles",
        queryParameters = mapOf(
          "select" to "id,username,display_name,avatar_path,bio",
          "or" to "(username.ilike.*$safeTerm*,display_name.ilike.*$safeTerm*)",
          "limit" to limit.toString()
        )
      )
    )
  }

  suspend fun loadProfile(userId: String): JSONObject? {
    require(userId.isNotBlank()) { "User ID is required." }
    val rows = JSONArray(
      restClient.request(
        method = "GET",
        path = "rest/v1/profiles",
        queryParameters = mapOf(
          "id" to "eq.$userId",
          "select" to "id,username,display_name,avatar_path,bio"
        )
      )
    )
    return rows.optJSONObject(0)
  }

  suspend fun listConversationMembers(conversationId: String): JSONArray {
    require(conversationId.isNotBlank()) { "Conversation ID is required." }
    return JSONArray(
      restClient.request(
        method = "GET",
        path = "rest/v1/conversation_members",
        queryParameters = mapOf(
          "conversation_id" to "eq.$conversationId",
          "select" to "user_id,member_role,joined_at",
          "order" to "joined_at.asc"
        )
      )
    )
  }

  fun currentUserId(): String = requireUserId()

  suspend fun listMyConversations(limit: Int = 100): JSONArray {
    require(limit in 1..500) { "Conversation limit must be between 1 and 500." }

    return JSONArray(
      restClient.request(
        method = "GET",
        path = "rest/v1/conversation_members",
        queryParameters = mapOf(
          "user_id" to "eq.${requireUserId()}",
          "select" to "conversation_id,member_role,joined_at,conversations(id,kind,title,description,avatar_path,created_at,updated_at,last_message_at)",
          "order" to "joined_at.desc",
          "limit" to limit.toString()
        )
      )
    )
  }

  suspend fun listMessages(
    conversationId: String,
    limit: Int = 100
  ): JSONArray {
    require(conversationId.isNotBlank()) { "Conversation ID is required." }
    require(limit in 1..500) { "Message limit must be between 1 and 500." }

    return JSONArray(
      restClient.request(
        method = "GET",
        path = "rest/v1/messages",
        queryParameters = mapOf(
          "conversation_id" to "eq.$conversationId",
          "select" to "id,conversation_id,sender_id,message_type,ciphertext,encryption_version,reply_to_id,forwarded_from_id,created_at,edited_at,deleted_at,client_message_id",
          "order" to "created_at.asc",
          "limit" to limit.toString()
        )
      )
    )
  }

  suspend fun createConversation(
    kind: SupabaseConversationKind,
    otherMemberIds: List<String>,
    title: String? = null
  ): String {
    val currentUserId = requireUserId()
    val otherMembers = otherMemberIds
      .filter { it.isNotBlank() && it != currentUserId }
      .distinct()

    when (kind) {
      SupabaseConversationKind.DIRECT -> require(otherMembers.size == 1) {
        "A direct conversation must contain exactly one other user."
      }
      SupabaseConversationKind.GROUP -> {
        require(otherMembers.isNotEmpty()) { "A group needs at least one other member." }
        require(!title.isNullOrBlank() && title.length <= 80) {
          "A group title between 1 and 80 characters is required."
        }
      }
    }

    val conversationPayload = JSONObject()
      .put("kind", kind.wireValue)
      .put("created_by", currentUserId)
      .put("title", title ?: JSONObject.NULL)

    val createdRows = JSONArray(
      restClient.request(
        method = "POST",
        path = "rest/v1/conversations",
        body = conversationPayload.toString(),
        headers = mapOf("Prefer" to "return=representation")
      )
    )

    val conversationId = createdRows.optJSONObject(0)?.optString("id")
      ?.takeIf { it.isNotBlank() }
      ?: throw IllegalStateException("Supabase did not return the created conversation ID.")

    val membershipRows = JSONArray()
    membershipRows.put(
      JSONObject()
        .put("conversation_id", conversationId)
        .put("user_id", currentUserId)
        .put("member_role", "owner")
    )
    otherMembers.forEach { memberId ->
      membershipRows.put(
        JSONObject()
          .put("conversation_id", conversationId)
          .put("user_id", memberId)
          .put("member_role", "member")
      )
    }

    try {
      restClient.request(
        method = "POST",
        path = "rest/v1/conversation_members",
        body = membershipRows.toString(),
        headers = mapOf("Prefer" to "return=minimal")
      )
    } catch (error: Exception) {
      // Best-effort rollback so a failed membership insert does not leave an empty chat.
      runCatching {
        restClient.request(
          method = "DELETE",
          path = "rest/v1/conversations",
          queryParameters = mapOf("id" to "eq.$conversationId")
        )
      }
      throw error
    }

    return conversationId
  }

  suspend fun sendEncryptedTextMessage(
    conversationId: String,
    payload: SupabaseEncryptedTextPayload,
    replyToMessageId: String? = null,
    clientMessageId: String = UUID.randomUUID().toString(),
    messageType: String = "text"
  ): JSONObject {
    require(conversationId.isNotBlank()) { "Conversation ID is required." }
    require(clientMessageId.isNotBlank()) { "Client message ID is required." }
    require(messageType in setOf("text", "image", "video", "file", "voice")) {
      "Unsupported encrypted message type."
    }

    val message = JSONObject()
      .put("conversation_id", conversationId)
      .put("sender_id", requireUserId())
      .put("message_type", messageType)
      .put("body", JSONObject.NULL)
      .put("ciphertext", payload.encodedCiphertext)
      .put("encryption_version", payload.encryptionVersion)
      .put("client_message_id", clientMessageId)

    if (replyToMessageId != null) {
      message.put("reply_to_id", replyToMessageId)
    }

    val rows = JSONArray(
      restClient.request(
        method = "POST",
        path = "rest/v1/messages",
        body = message.toString(),
        headers = mapOf("Prefer" to "return=representation")
      )
    )

    return rows.optJSONObject(0)
      ?: throw IllegalStateException("Supabase did not return the created message.")
  }

  suspend fun uploadEncryptedAttachment(objectPath: String, encryptedBytes: ByteArray) {
    restClient.uploadEncryptedStorageObject(
      objectPath = objectPath,
      encryptedBytes = encryptedBytes,
      storageContentType = "text/plain"
    )
  }

  suspend fun downloadEncryptedAttachment(objectPath: String): ByteArray =
    restClient.downloadEncryptedStorageObject(objectPath)

  suspend fun deleteEncryptedAttachment(objectPath: String) {
    restClient.deleteEncryptedStorageObject(objectPath)
  }

  /**
   * The storage row intentionally contains generic metadata only. The real
   * name, MIME type, and attachment decryption key travel inside the libsignal
   * encrypted message envelope.
   */
  suspend fun createEncryptedAttachmentRecord(
    messageId: String,
    conversationId: String,
    storagePath: String,
    encryptedSizeBytes: Long
  ): JSONObject? {
    require(messageId.isNotBlank() && conversationId.isNotBlank())
    require(storagePath.startsWith("$conversationId/"))
    require(encryptedSizeBytes in 1..20_971_520)
    val record = JSONObject()
      .put("message_id", messageId)
      .put("conversation_id", conversationId)
      .put("uploader_id", requireUserId())
      .put("storage_path", storagePath)
      .put("file_name", "encrypted-attachment.bin")
      .put("mime_type", "application/octet-stream")
      .put("file_size_bytes", encryptedSizeBytes)

    val rows = JSONArray(
      restClient.request(
        method = "POST",
        path = "rest/v1/message_attachments",
        body = record.toString(),
        headers = mapOf("Prefer" to "return=representation")
      )
    )
    return rows.optJSONObject(0)
  }

  suspend fun listEncryptedAttachmentRecords(messageId: String): JSONArray {
    require(messageId.isNotBlank())
    return JSONArray(
      restClient.request(
        method = "GET",
        path = "rest/v1/message_attachments",
        queryParameters = mapOf(
          "message_id" to "eq.$messageId",
          "select" to "id,message_id,conversation_id,storage_path,file_name,mime_type,file_size_bytes,created_at",
          "order" to "created_at.asc"
        )
      )
    )
  }

  /** Ensures a receipt exists without rewriting timestamps already recorded. */
  suspend fun markMessageDelivered(messageId: String) {
    ensureMessageReceipt(messageId, markRead = false)
  }

  /** Read implies delivered; an existing read timestamp is never overwritten. */
  suspend fun markMessageRead(messageId: String) {
    ensureMessageReceipt(messageId, markRead = true)
  }

  private suspend fun ensureMessageReceipt(messageId: String, markRead: Boolean) {
    require(messageId.isNotBlank()) { "Message ID is required." }
    val userId = requireUserId()
    val filters = mapOf("message_id" to "eq.$messageId", "user_id" to "eq.$userId")
    val rows = JSONArray(
      restClient.request(
        method = "GET",
        path = "rest/v1/message_receipts",
        queryParameters = filters + mapOf(
          "select" to "message_id,user_id,delivered_at,read_at",
          "limit" to "1"
        )
      )
    )
    val existing = rows.optJSONObject(0)
    val now = java.time.Instant.now().toString()

    if (existing == null) {
      val receipt = JSONObject()
        .put("message_id", messageId)
        .put("user_id", userId)
        .put("delivered_at", now)
      if (markRead) receipt.put("read_at", now)
      restClient.request(
        method = "POST",
        path = "rest/v1/message_receipts",
        queryParameters = mapOf("on_conflict" to "message_id,user_id"),
        body = receipt.toString(),
        headers = mapOf("Prefer" to "resolution=ignore-duplicates,return=minimal")
      )
      if (markRead) {
        restClient.request(
          method = "PATCH",
          path = "rest/v1/message_receipts",
          queryParameters = filters + ("read_at" to "is.null"),
          body = JSONObject().put("read_at", now).toString(),
          headers = mapOf("Prefer" to "return=minimal")
        )
      }
      return
    }

    val deliveredMissing = existing.isNull("delivered_at")
    val readMissing = markRead && existing.isNull("read_at")
    if (!deliveredMissing && !readMissing) return

    val update = JSONObject()
    if (deliveredMissing) update.put("delivered_at", now)
    if (readMissing) update.put("read_at", now)
    val updateFilters = if (readMissing) filters + ("read_at" to "is.null")
      else filters + ("delivered_at" to "is.null")
    restClient.request(
      method = "PATCH",
      path = "rest/v1/message_receipts",
      queryParameters = updateFilters,
      body = update.toString(),
      headers = mapOf("Prefer" to "return=minimal")
    )
  }

  suspend fun dispatchChatNotification(conversationId: String, messageId: String): JSONObject {
    require(conversationId.isNotBlank() && messageId.isNotBlank())
    return JSONObject(
      restClient.request(
        method = "POST",
        path = "functions/v1/send-chat-notification",
        body = JSONObject()
          .put("conversation_id", conversationId)
          .put("message_id", messageId)
          .toString()
      )
    )
  }

  suspend fun listMessageReceipts(messageId: String): JSONArray {
    require(messageId.isNotBlank()) { "Message ID is required." }
    return JSONArray(
      restClient.request(
        method = "GET",
        path = "rest/v1/message_receipts",
        queryParameters = mapOf(
          "message_id" to "eq.$messageId",
          "select" to "message_id,user_id,delivered_at,read_at",
          "order" to "delivered_at.asc"
        )
      )
    )
  }


  /**
   * Publishes only the public part of a device's libsignal bundle.
   * Private identity/prekey/session material never leaves the Android device.
   */
  suspend fun registerSignalDevice(publicDeviceBundle: JSONObject): JSONObject {
    val required = listOf(
      "id", "user_id", "device_label", "identity_public_key", "registration_id",
      "signed_prekey_id", "signed_prekey_public", "signed_prekey_signature",
      "kyber_signed_prekey_id", "kyber_signed_prekey_public", "kyber_signed_prekey_signature"
    )
    required.forEach { key ->
      require(!publicDeviceBundle.isNull(key) && publicDeviceBundle.optString(key).isNotBlank()) {
        "Missing public device field: " + key
      }
    }
    require(publicDeviceBundle.optString("user_id") == requireUserId()) {
      "A device can only be registered to the signed-in 6PIN account."
    }

    val body = JSONObject()
      .put("p_device_id", publicDeviceBundle.optString("id"))
      .put("p_device_label", publicDeviceBundle.optString("device_label"))
      .put("p_identity_public_key", publicDeviceBundle.optString("identity_public_key"))
      .put("p_registration_id", publicDeviceBundle.optInt("registration_id"))
      .put("p_signed_prekey_id", publicDeviceBundle.optInt("signed_prekey_id"))
      .put("p_signed_prekey_public", publicDeviceBundle.optString("signed_prekey_public"))
      .put("p_signed_prekey_signature", publicDeviceBundle.optString("signed_prekey_signature"))
      .put("p_kyber_signed_prekey_id", publicDeviceBundle.optInt("kyber_signed_prekey_id"))
      .put("p_kyber_signed_prekey_public", publicDeviceBundle.optString("kyber_signed_prekey_public"))
      .put("p_kyber_signed_prekey_signature", publicDeviceBundle.optString("kyber_signed_prekey_signature"))

    val rows = JSONArray(
      restClient.request(
        method = "POST",
        path = "rest/v1/rpc/register_signal_device",
        body = body.toString()
      )
    )
    return rows.optJSONObject(0)
      ?: throw IllegalStateException("Supabase did not return the registered 6PIN device.")
  }

  /**
   * Uploads public one-time prekeys without overwriting keys already claimed.
   */
  suspend fun uploadDevicePrekeys(rows: JSONArray) {
    require(rows.length() in 1..500) { "Prekey upload batch must contain 1 to 500 rows." }
    for (index in 0 until rows.length()) {
      val row = rows.optJSONObject(index) ?: throw IllegalArgumentException("Invalid prekey row.")
      val keyType = row.optString("key_type")
      require(row.optString("device_id").isNotBlank())
      require(keyType == "ec" || keyType == "kyber")
      require(row.optInt("key_id", -1) >= 0)
      require(row.optString("public_key").isNotBlank())
      if (keyType == "kyber") {
        require(row.optString("signature").isNotBlank()) { "Kyber prekey signatures are required." }
      }
    }
    restClient.request(
      method = "POST",
      path = "rest/v1/device_prekeys",
      queryParameters = mapOf("on_conflict" to "device_id,key_type,key_id"),
      body = rows.toString(),
      headers = mapOf("Prefer" to "resolution=ignore-duplicates,return=minimal")
    )
  }

  suspend fun listConversationDevices(conversationId: String): JSONArray {
    val members = listConversationMembers(conversationId)
    val userIds = linkedSetOf<String>()
    for (index in 0 until members.length()) {
      val id = members.optJSONObject(index)?.optString("user_id").orEmpty()
      if (id.isNotBlank()) userIds += id
    }
    if (userIds.isEmpty()) return JSONArray()

    val inFilter = userIds.joinToString(prefix = "(", postfix = ")")
    return JSONArray(
      restClient.request(
        method = "GET",
        path = "rest/v1/user_devices",
        queryParameters = mapOf(
          "user_id" to "in.$inFilter",
          "revoked_at" to "is.null",
          "select" to "id,user_id,device_label,identity_public_key,registration_id,device_number,signed_prekey_id,signed_prekey_public,signed_prekey_signature,kyber_signed_prekey_id,kyber_signed_prekey_public,kyber_signed_prekey_signature,created_at",
          "order" to "created_at.asc"
        )
      )
    )
  }

  suspend fun claimDevicePrekey(
    conversationId: String,
    deviceId: String,
    keyType: String
  ): JSONObject? {
    require(conversationId.isNotBlank()) { "Conversation ID is required." }
    require(deviceId.isNotBlank()) { "Target device ID is required." }
    require(keyType == "ec" || keyType == "kyber") { "Unsupported prekey type." }
    val rows = JSONArray(
      restClient.request(
        method = "POST",
        path = "rest/v1/rpc/claim_device_prekey",
        body = JSONObject()
          .put("p_conversation_id", conversationId)
          .put("p_device_id", deviceId)
          .put("p_key_type", keyType)
          .toString()
      )
    )
    return rows.optJSONObject(0)
  }

  suspend fun revokeSignalDevice(deviceId: String) {
    require(deviceId.isNotBlank()) { "Device ID is required." }
    restClient.request(
      method = "PATCH",
      path = "rest/v1/user_devices",
      queryParameters = mapOf(
        "id" to "eq.$deviceId",
        "user_id" to "eq.${requireUserId()}"
      ),
      body = JSONObject().put("revoked_at", java.time.Instant.now().toString()).toString(),
      headers = mapOf("Prefer" to "return=minimal")
    )
  }

  suspend fun unregisterPushDevice(fcmToken: String) {
    require(fcmToken.isNotBlank()) { "FCM token is required." }
    restClient.request(
      method = "DELETE",
      path = "rest/v1/push_devices",
      queryParameters = mapOf(
        "user_id" to "eq.${requireUserId()}",
        "fcm_token" to "eq.$fcmToken"
      )
    )
  }

  suspend fun registerPushDevice(fcmToken: String) {
    require(fcmToken.isNotBlank()) { "FCM token is required." }

    val payload = JSONObject()
      .put("user_id", requireUserId())
      .put("fcm_token", fcmToken)
      .put("platform", "android")

    restClient.request(
      method = "POST",
      path = "rest/v1/push_devices",
      queryParameters = mapOf("on_conflict" to "fcm_token"),
      body = payload.toString(),
      headers = mapOf("Prefer" to "resolution=merge-duplicates,return=minimal")
    )
  }

  private fun requireUserId(): String {
    return sessionProvider.currentSession()?.userId
      ?.takeIf { it.isNotBlank() }
      ?: throw IllegalStateException("A signed-in 6PIN session is required.")
  }
}
