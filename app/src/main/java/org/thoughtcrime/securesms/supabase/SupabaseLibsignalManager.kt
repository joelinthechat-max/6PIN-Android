package org.thoughtcrime.securesms.supabase

import android.util.Base64
import org.json.JSONArray
import org.json.JSONObject
import org.signal.libsignal.protocol.SessionBuilder
import org.signal.libsignal.protocol.SessionCipher
import org.signal.libsignal.protocol.SignalProtocolAddress
import org.signal.libsignal.protocol.message.CiphertextMessage
import org.signal.libsignal.protocol.message.PreKeySignalMessage
import org.signal.libsignal.protocol.message.SignalMessage
import org.signal.libsignal.protocol.state.PreKeyBundle
import org.signal.libsignal.protocol.ecc.ECPublicKey
import org.signal.libsignal.protocol.IdentityKey
import org.signal.libsignal.protocol.kem.KEMPublicKey
import java.nio.charset.StandardCharsets
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Account-scoped libsignal session orchestration for 6PIN.
 *
 * Only ciphertext envelopes are persisted in Supabase. Private identity,
 * prekey and ratchet material stays in SupabaseSignalProtocolStore, encrypted
 * with an Android Keystore key.
 */
class SupabaseLibsignalManager(
  private val store: SupabaseSignalProtocolStore,
  private val repository: SupabaseChatRepository
) {
  @Volatile
  private var registeredDeviceId: String? = null
  private val prekeyRefreshInProgress = AtomicBoolean(false)

  suspend fun registerThisDevice(deviceLabel: String): String {
    val publicBundle = store.publicDeviceBundle(deviceLabel)
    val registered = repository.registerSignalDevice(publicBundle)
    val assignedDeviceNumber = registered.optInt("device_number", 0)
    require(assignedDeviceNumber in 1..255) {
      "Supabase did not assign a valid libsignal device number."
    }

    store.updateDeviceNumber(assignedDeviceNumber)
    repository.uploadDevicePrekeys(store.exportOneTimePrekeys())
    registeredDeviceId = store.deviceId()
    return store.deviceId()
  }

  fun isDeviceRegistered(): Boolean = registeredDeviceId == store.deviceId()

  /** Replenishes one-time EC and Kyber prekeys after libsignal consumes them. */
  suspend fun replenishOneTimePrekeysIfNeeded() {
    if (!isDeviceRegistered() || !prekeyRefreshInProgress.compareAndSet(false, true)) return
    try {
      store.ensureInitialKeyMaterial()
      val availablePrekeys = store.exportOneTimePrekeys()
      if (availablePrekeys.length() > 0) repository.uploadDevicePrekeys(availablePrekeys)
    } finally {
      prekeyRefreshInProgress.set(false)
    }
  }

  /**
   * Creates missing pairwise Signal sessions with the other conversation
   * members' active devices. Every recipient must have a signed Kyber prekey.
   */
  suspend fun establishConversationSessions(conversationId: String) {
    check(isDeviceRegistered()) { "Register this 6PIN device before starting secure chats." }

    val devices = repository.listConversationDevices(conversationId)
    val myUserId = store.userId
    val myDeviceId = store.deviceId()
    val localAddress = SignalProtocolAddress(myUserId, store.deviceNumber())

    for (index in 0 until devices.length()) {
      val remote = devices.optJSONObject(index) ?: continue
      val remoteUserId = remote.optString("user_id")
      val remoteDeviceId = remote.optString("id")
      val remoteDeviceNumber = remote.optInt("device_number", 0)
      if (remoteUserId.isBlank() || remoteDeviceId.isBlank() || remoteDeviceNumber !in 1..255) continue
      if (remoteDeviceId == myDeviceId) continue

      val remoteAddress = SignalProtocolAddress(remoteUserId, remoteDeviceNumber)
      if (store.containsSession(remoteAddress)) continue

      val kyberPreKey = repository.claimDevicePrekey(conversationId, remoteDeviceId, "kyber")
        ?: throw IllegalStateException("A conversation member has no available signed Kyber prekey.")
      val ecPreKey = repository.claimDevicePrekey(conversationId, remoteDeviceId, "ec")

      val identityKey = IdentityKey(
        Base64.decode(remote.optString("identity_public_key"), Base64.NO_WRAP)
      )
      val signedPreKeyPublic = ECPublicKey(
        Base64.decode(remote.optString("signed_prekey_public"), Base64.NO_WRAP)
      )
      val kyberPublicKeyBytes = Base64.decode(kyberPreKey.optString("public_key"), Base64.NO_WRAP)
      val kyberPublicKey = KEMPublicKey(kyberPublicKeyBytes, 0, kyberPublicKeyBytes.size)

      val optionalPreKeyId = ecPreKey?.optInt("key_id", PreKeyBundle.NULL_PRE_KEY_ID)
        ?: PreKeyBundle.NULL_PRE_KEY_ID
      val optionalPreKeyPublic = ecPreKey?.let {
        ECPublicKey(Base64.decode(it.optString("public_key"), Base64.NO_WRAP))
      }

      val bundle = PreKeyBundle(
        remote.optInt("registration_id"),
        remoteDeviceNumber,
        optionalPreKeyId,
        optionalPreKeyPublic,
        remote.optInt("signed_prekey_id"),
        signedPreKeyPublic,
        Base64.decode(remote.optString("signed_prekey_signature"), Base64.NO_WRAP),
        identityKey,
        kyberPreKey.optInt("key_id"),
        kyberPublicKey,
        Base64.decode(kyberPreKey.optString("signature"), Base64.NO_WRAP)
      )

      synchronized(protocolLock) {
        SessionBuilder(store, remoteAddress, localAddress).process(bundle)
      }
    }
  }

  suspend fun prepareConversationForSending(conversationId: String): Int {
    establishConversationSessions(conversationId)
    val devices = repository.listConversationDevices(conversationId)
    var readyCount = 0
    for (index in 0 until devices.length()) {
      val remote = devices.optJSONObject(index) ?: continue
      val userId = remote.optString("user_id")
      val deviceId = remote.optString("id")
      val deviceNumber = remote.optInt("device_number", 0)
      if (userId.isBlank() || deviceId.isBlank() || deviceNumber !in 1..255) continue
      if (deviceId == store.deviceId()) continue
      if (store.containsSession(SignalProtocolAddress(userId, deviceNumber))) readyCount++
    }
    return readyCount
  }

  /**
   * Encrypts a message separately for every active device belonging to another
   * conversation member. The server receives only a JSON envelope of libsignal
   * ciphertexts and routing metadata.
   */
  suspend fun encryptForConversation(
    conversationId: String,
    plaintext: String
  ): SupabaseEncryptedTextPayload {
    require(plaintext.isNotBlank()) { "Enter a message before sending." }
    require(plaintext.toByteArray(StandardCharsets.UTF_8).size <= MAX_TEXT_BYTES) {
      "This message is too long."
    }
    check(isDeviceRegistered()) { "Register this 6PIN device before sending messages." }

    val devices = repository.listConversationDevices(conversationId)
    val myUserId = store.userId
    val myDeviceId = store.deviceId()
    val localAddress = SignalProtocolAddress(myUserId, store.deviceNumber())
    val recipientEnvelopes = JSONArray()
    var recipientCount = 0

    for (index in 0 until devices.length()) {
      val remote = devices.optJSONObject(index) ?: continue
      val remoteUserId = remote.optString("user_id")
      val remoteDeviceId = remote.optString("id")
      val remoteDeviceNumber = remote.optInt("device_number", 0)
      if (remoteUserId.isBlank() || remoteDeviceId.isBlank() || remoteDeviceNumber !in 1..255) continue
      if (remoteDeviceId == myDeviceId) continue

      val remoteAddress = SignalProtocolAddress(remoteUserId, remoteDeviceNumber)
      if (!store.containsSession(remoteAddress)) {
        establishConversationSessions(conversationId)
      }
      check(store.containsSession(remoteAddress)) {
        "No established libsignal session is available for a conversation member device."
      }

      val ciphertext = synchronized(protocolLock) {
        SessionCipher(store, localAddress, remoteAddress)
          .encrypt(plaintext.toByteArray(StandardCharsets.UTF_8))
      }

      recipientEnvelopes.put(
        JSONObject()
          .put("device_id", remoteDeviceId)
          .put("device_number", remoteDeviceNumber)
          .put("message_type", ciphertext.type)
          .put("ciphertext", encode(ciphertext.serialize()))
      )
      recipientCount++
    }

    require(recipientCount > 0) {
      "No other registered 6PIN devices are available in this conversation."
    }

    val envelope = JSONObject()
      .put("version", ENVELOPE_VERSION)
      .put("scheme", "libsignal")
      .put("sender_device_id", myDeviceId)
      .put("sender_device_number", store.deviceNumber())
      .put("recipients", recipientEnvelopes)

    return SupabaseEncryptedTextPayload(
      encodedCiphertext = envelope.toString(),
      encryptionVersion = ENVELOPE_VERSION
    )
  }

  /**
   * Decrypts only the ciphertext envelope addressed to this registered device.
   * Returns null when the message is not for this device.
   */
  fun decryptForThisDevice(
    senderUserId: String,
    encodedEnvelope: String
  ): String? {
    require(senderUserId.isNotBlank()) { "Sender account ID is required." }
    val envelope = JSONObject(encodedEnvelope)
    require(envelope.optInt("version") == ENVELOPE_VERSION) {
      "Unsupported 6PIN ciphertext envelope version."
    }
    require(envelope.optString("scheme") == "libsignal") {
      "Unsupported 6PIN ciphertext format."
    }

    val recipients = envelope.optJSONArray("recipients") ?: JSONArray()
    val localDeviceId = store.deviceId()
    val destination = (0 until recipients.length())
      .mapNotNull { recipients.optJSONObject(it) }
      .firstOrNull { it.optString("device_id") == localDeviceId }
      ?: return null

    val senderDeviceNumber = envelope.optInt("sender_device_number", 0)
    require(senderDeviceNumber in 1..255) { "Invalid sender device number." }
    val senderAddress = SignalProtocolAddress(senderUserId, senderDeviceNumber)
    val localAddress = SignalProtocolAddress(store.userId, store.deviceNumber())
    val type = destination.optInt("message_type", -1)
    val ciphertextBytes = decode(destination.optString("ciphertext"))

    val plaintext = synchronized(protocolLock) {
      val cipher = SessionCipher(store, localAddress, senderAddress)
      when (type) {
        CiphertextMessage.PREKEY_TYPE -> cipher.decrypt(PreKeySignalMessage(ciphertextBytes))
        CiphertextMessage.WHISPER_TYPE -> cipher.decrypt(SignalMessage(ciphertextBytes))
        else -> throw IllegalArgumentException("Unsupported libsignal ciphertext type.")
      }
    }
    return String(plaintext, StandardCharsets.UTF_8)
  }

  private fun encode(bytes: ByteArray): String =
    Base64.encodeToString(bytes, Base64.NO_WRAP)

  private fun decode(value: String): ByteArray =
    Base64.decode(value, Base64.NO_WRAP)

  private companion object {
    const val ENVELOPE_VERSION = 1
    const val MAX_TEXT_BYTES = 16 * 1024
    val protocolLock = Any()
  }
}
