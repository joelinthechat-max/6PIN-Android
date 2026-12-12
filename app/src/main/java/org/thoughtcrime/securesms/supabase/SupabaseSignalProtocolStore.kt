package org.thoughtcrime.securesms.supabase

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import org.json.JSONArray
import org.json.JSONObject
import org.signal.libsignal.protocol.IdentityKey
import org.signal.libsignal.protocol.IdentityKeyPair
import org.signal.libsignal.protocol.InvalidKeyIdException
import org.signal.libsignal.protocol.NoSessionException
import org.signal.libsignal.protocol.SignalProtocolAddress
import org.signal.libsignal.protocol.ecc.ECKeyPair
import org.signal.libsignal.protocol.ecc.ECPrivateKey
import org.signal.libsignal.protocol.ecc.ECPublicKey
import org.signal.libsignal.protocol.groups.state.SenderKeyRecord
import org.signal.libsignal.protocol.state.IdentityKeyStore
import org.signal.libsignal.protocol.state.KyberPreKeyRecord
import org.signal.libsignal.protocol.state.PreKeyRecord
import org.signal.libsignal.protocol.state.SessionRecord
import org.signal.libsignal.protocol.state.SignedPreKeyRecord
import org.signal.libsignal.protocol.util.KeyHelper
import org.thoughtcrime.securesms.crypto.PreKeyUtil
import org.whispersystems.signalservice.api.SignalServiceAccountDataStore
import org.whispersystems.signalservice.api.push.DistributionId
import java.security.KeyStore
import java.util.UUID
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * Per-6PIN-account libsignal store.
 *
 * It persists identity, prekey, session and sender-key material as one
 * AES-GCM-encrypted preference value whose key is held by Android Keystore.
 * It never reads or writes SignalStore's registered Signal account state.
 */
class SupabaseSignalProtocolStore(
  context: Context,
  val userId: String
) : SignalServiceAccountDataStore {

  private val preferences = context.applicationContext.getSharedPreferences(
    "6pin_protocol_state_" + userId,
    Context.MODE_PRIVATE
  )
  private val keyAlias = "org.thoughtcrime.securesms.6pin.protocol." + userId.replace("-", "_")
  private val associatedData = ("6PIN_PROTOCOL_STORE_V1:" + userId).toByteArray(Charsets.UTF_8)
  private val lock = Any()

  init {
    require(userId.isNotBlank()) { "A signed-in 6PIN user is required." }
    synchronized(lock) {
      val state = readStateUnlocked()
      var changed = false
      if (state.optString(KEY_IDENTITY_PAIR).isBlank()) {
        state.put(KEY_IDENTITY_PAIR, encode(IdentityKeyPair.generate().serialize()))
        changed = true
      }
      if (state.optInt(KEY_REGISTRATION_ID, 0) == 0) {
        state.put(KEY_REGISTRATION_ID, KeyHelper.generateRegistrationId(false))
        changed = true
      }
      if (state.optString(KEY_DEVICE_ID).isBlank()) {
        state.put(KEY_DEVICE_ID, UUID.randomUUID().toString())
        changed = true
      }
      if (state.optInt(KEY_DEVICE_NUMBER, 0) == 0) {
        state.put(KEY_DEVICE_NUMBER, 1)
        changed = true
      }
      if (changed || preferences.getString(STATE_KEY, null) == null) {
        writeStateUnlocked(state)
      }
    }
  }

  fun deviceId(): String = readState { it.optString(KEY_DEVICE_ID) }
  fun deviceNumber(): Int = readState { it.optInt(KEY_DEVICE_NUMBER, 1) }
  fun updateDeviceNumber(value: Int) {
    require(value in 1..255) { "Invalid 6PIN device number." }
    updateState { it.put(KEY_DEVICE_NUMBER, value) }
  }
  fun registrationId(): Int = readState { it.optInt(KEY_REGISTRATION_ID, 0) }

  fun identityKeyPair(): IdentityKeyPair = readState {
    IdentityKeyPair(decodeRequired(it, KEY_IDENTITY_PAIR))
  }

  /**
   * Creates durable identity, signed prekeys and one-time EC/Kyber prekeys once.
   * This only creates local material; callers must publish the public portions
   * through Supabase before advertising this device to contacts.
   */
  fun ensureInitialKeyMaterial() {
    val identity = identityKeyPair()
    synchronized(lock) {
      val state = readStateUnlocked()
      if (state.optString(KEY_SIGNED_PREKEY_ID).isBlank()) {
        val id = state.optInt(KEY_NEXT_SIGNED_PREKEY_ID, 1)
        val record = PreKeyUtil.generateSignedPreKey(id, identity.privateKey)
        putSignedPreKeyRecord(state, id, record)
        state.put(KEY_SIGNED_PREKEY_ID, id)
        state.put(KEY_NEXT_SIGNED_PREKEY_ID, id + 1)
      }

      if (state.optString(KEY_LAST_RESORT_KYBER_ID).isBlank()) {
        val id = state.optInt(KEY_NEXT_KYBER_PREKEY_ID, 1)
        val record = PreKeyUtil.generateLastResortKyberPreKey(id, identity.privateKey)
        putRecord(state, KEY_LAST_RESORT_KYBER_PREKEYS, id, record.serialize())
        state.put(KEY_LAST_RESORT_KYBER_ID, id)
        state.put(KEY_NEXT_KYBER_PREKEY_ID, id + 1)
      }

      val oneTimeEc = state.optJSONObject(KEY_EC_PREKEYS) ?: JSONObject()
      if (oneTimeEc.length() < MIN_ONE_TIME_PREKEYS) {
        val startId = state.optInt(KEY_NEXT_EC_PREKEY_ID, 1)
        val records = PreKeyUtil.generateOneTimeEcPreKeys(startId)
        records.forEach { record ->
          putEcRecord(state, record.id, record.keyPair)
        }
        state.put(KEY_NEXT_EC_PREKEY_ID, startId + records.size)
      }

      val oneTimeKyber = state.optJSONObject(KEY_KYBER_PREKEYS) ?: JSONObject()
      if (oneTimeKyber.length() < MIN_ONE_TIME_PREKEYS) {
        val startId = state.optInt(KEY_NEXT_KYBER_PREKEY_ID, 2)
        val records = PreKeyUtil.generateOneTimeKyberPreKeyRecords(startId, identity.privateKey)
        records.forEach { record ->
          putRecord(state, KEY_KYBER_PREKEYS, record.id, record.serialize())
        }
        state.put(KEY_NEXT_KYBER_PREKEY_ID, startId + records.size)
      }
      writeStateUnlocked(state)
    }
  }

  fun publicDeviceBundle(deviceLabel: String): JSONObject {
    ensureInitialKeyMaterial()
    val state = readState { it }
    val identity = identityKeyPair()
    val signedId = state.optInt(KEY_SIGNED_PREKEY_ID)
    val signed = loadSignedPreKey(signedId)
    val kyberId = state.optInt(KEY_LAST_RESORT_KYBER_ID)
    val kyber = loadKyberPreKey(kyberId)
    return JSONObject()
      .put("id", deviceId())
      .put("user_id", userId)
      .put("device_label", deviceLabel.take(80))
      .put("identity_public_key", encode(identity.publicKey.serialize()))
      .put("registration_id", registrationId())
      .put("device_number", deviceNumber())
      .put("signed_prekey_id", signed.id)
      .put("signed_prekey_public", encode(signed.keyPair.publicKey.serialize()))
      .put("signed_prekey_signature", encode(signed.signature))
      .put("kyber_signed_prekey_id", kyber.id)
      .put("kyber_signed_prekey_public", encode(kyber.keyPair.publicKey.serialize()))
      .put("kyber_signed_prekey_signature", encode(kyber.signature))
  }

  fun exportOneTimePrekeys(): JSONArray {
    ensureInitialKeyMaterial()
    val rows = JSONArray()
    oneTimeEcPreKeys().forEach { record ->
      rows.put(
        JSONObject()
          .put("device_id", deviceId())
          .put("key_type", "ec")
          .put("key_id", record.id)
          .put("public_key", encode(record.keyPair.publicKey.serialize()))
      )
    }
    oneTimeKyberPreKeys().forEach { record ->
      rows.put(
        JSONObject()
          .put("device_id", deviceId())
          .put("key_type", "kyber")
          .put("key_id", record.id)
          .put("public_key", encode(record.keyPair.publicKey.serialize()))
          .put("signature", encode(record.signature))
      )
    }
    return rows
  }

  fun oneTimeEcPreKeys(): List<PreKeyRecord> = readState { state ->
    readRecordMap(state, KEY_EC_PREKEYS).map { entry ->
      val pair = entry.value
      PreKeyRecord(
        entry.key,
        ECKeyPair(
          ECPublicKey(decodeRequired(pair, "public_key")),
          ECPrivateKey(decodeRequired(pair, "private_key"))
        )
      )
    }
  }

  fun oneTimeKyberPreKeys(): List<KyberPreKeyRecord> =
    readSerializedRecords(KEY_KYBER_PREKEYS) { KyberPreKeyRecord(it) }

  override fun getIdentityKeyPair(): IdentityKeyPair = identityKeyPair()

  override fun getLocalRegistrationId(): Int = registrationId()

  override fun saveIdentity(
    address: SignalProtocolAddress,
    identityKey: IdentityKey
  ): IdentityKeyStore.IdentityChange {
    return updateState { state ->
      val identities = state.optJSONObject(KEY_IDENTITIES) ?: JSONObject()
      val existing = identities.optString(address.name)
      val next = encode(identityKey.serialize())
      identities.put(address.name, next)
      state.put(KEY_IDENTITIES, identities)
      if (existing.isBlank() || existing == next) {
        IdentityKeyStore.IdentityChange.NEW_OR_UNCHANGED
      } else {
        IdentityKeyStore.IdentityChange.REPLACED_EXISTING
      }
    }
  }

  override fun isTrustedIdentity(
    address: SignalProtocolAddress?,
    identityKey: IdentityKey?,
    direction: IdentityKeyStore.Direction?
  ): Boolean {
    if (address == null || identityKey == null) return false
    return readState { state ->
      val existing = state.optJSONObject(KEY_IDENTITIES)?.optString(address.name).orEmpty()
      existing.isBlank() || existing == encode(identityKey.serialize())
    }
  }

  override fun getIdentity(address: SignalProtocolAddress): IdentityKey? = readState { state ->
    val encoded = state.optJSONObject(KEY_IDENTITIES)?.optString(address.name).orEmpty()
    if (encoded.isBlank()) null else IdentityKey(decode(encoded), 0)
  }

  override fun loadPreKey(preKeyId: Int): PreKeyRecord = readState { state ->
    val pair = state.optJSONObject(KEY_EC_PREKEYS)?.optJSONObject(preKeyId.toString())
      ?: throw InvalidKeyIdException("Missing 6PIN EC prekey: " + preKeyId)
    PreKeyRecord(
      preKeyId,
      ECKeyPair(
        ECPublicKey(decodeRequired(pair, "public_key")),
        ECPrivateKey(decodeRequired(pair, "private_key"))
      )
    )
  }

  override fun storePreKey(preKeyId: Int, record: PreKeyRecord) {
    updateState { state -> putEcRecord(state, preKeyId, record.keyPair) }
  }

  override fun containsPreKey(preKeyId: Int): Boolean =
    readState { it.optJSONObject(KEY_EC_PREKEYS)?.has(preKeyId.toString()) == true }

  override fun removePreKey(preKeyId: Int) {
    updateState { state -> state.optJSONObject(KEY_EC_PREKEYS)?.remove(preKeyId.toString()) }
  }

  override fun loadSession(address: SignalProtocolAddress): SessionRecord = readState { state ->
    val encoded = state.optJSONObject(KEY_SESSIONS)?.optString(addressKey(address)).orEmpty()
    if (encoded.isBlank()) SessionRecord() else SessionRecord(decode(encoded))
  }

  override fun loadExistingSessions(addresses: List<SignalProtocolAddress>): List<SessionRecord> =
    readState { state ->
      val sessions = state.optJSONObject(KEY_SESSIONS) ?: JSONObject()
      addresses.map { address ->
        val encoded = sessions.optString(addressKey(address))
        if (encoded.isBlank()) throw NoSessionException("No 6PIN session for " + address)
        SessionRecord(decode(encoded))
      }
    }

  override fun getSubDeviceSessions(name: String): List<Int> = readState { state ->
    val sessions = state.optJSONObject(KEY_SESSIONS) ?: JSONObject()
    sessions.keys().asSequence().mapNotNull { key ->
      val separator = key.lastIndexOf(ADDRESS_SEPARATOR)
      if (separator <= 0 || decodeName(key.substring(0, separator)) != name) return@mapNotNull null
      val device = key.substring(separator + 1).toIntOrNull() ?: return@mapNotNull null
      val encoded = sessions.optString(key)
      val hasChain = encoded.isNotBlank() && runCatching {
        SessionRecord(decode(encoded)).hasSenderChain()
      }.getOrDefault(false)
      if (device != 1 && hasChain) device else null
    }.toList()
  }

  override fun getAllAddressesWithActiveSessions(addressNames: MutableList<String>): MutableMap<SignalProtocolAddress, SessionRecord> =
    readState { state ->
      val sessions = state.optJSONObject(KEY_SESSIONS) ?: JSONObject()
      val result = mutableMapOf<SignalProtocolAddress, SessionRecord>()
      sessions.keys().forEach { key ->
        val separator = key.lastIndexOf(ADDRESS_SEPARATOR)
        if (separator <= 0) return@forEach
        val name = decodeName(key.substring(0, separator))
        if (name !in addressNames) return@forEach
        val device = key.substring(separator + 1).toIntOrNull() ?: return@forEach
        val encoded = sessions.optString(key)
        if (encoded.isBlank()) return@forEach
        val record = runCatching { SessionRecord(decode(encoded)) }.getOrNull() ?: return@forEach
        if (record.hasSenderChain()) result[SignalProtocolAddress(name, device)] = record
      }
      result
    }

  override fun storeSession(address: SignalProtocolAddress, record: SessionRecord) {
    updateState { state ->
      val sessions = state.optJSONObject(KEY_SESSIONS) ?: JSONObject()
      sessions.put(addressKey(address), encode(record.serialize()))
      state.put(KEY_SESSIONS, sessions)
    }
  }

  override fun containsSession(address: SignalProtocolAddress): Boolean = loadSession(address).hasSenderChain()

  override fun deleteSession(address: SignalProtocolAddress) {
    updateState { state -> state.optJSONObject(KEY_SESSIONS)?.remove(addressKey(address)) }
  }

  override fun deleteAllSessions(name: String) {
    updateState { state ->
      val sessions = state.optJSONObject(KEY_SESSIONS) ?: return@updateState
      sessions.keys().asSequence()
        .filter { it.startsWith(encodeName(name) + ADDRESS_SEPARATOR) }
        .toList()
        .forEach { sessions.remove(it) }
    }
  }

  override fun archiveSession(address: SignalProtocolAddress) {
    val record = loadSession(address)
    if (record.hasSenderChain()) {
      record.archiveCurrentState()
      storeSession(address, record)
    }
    clearSenderKeySharedWith(listOf(address))
  }

  override fun loadSignedPreKey(signedPreKeyId: Int): SignedPreKeyRecord =
    readState { state ->
      val row = state.optJSONObject(KEY_SIGNED_PREKEYS)?.optJSONObject(signedPreKeyId.toString())
        ?: throw InvalidKeyIdException("Missing 6PIN signed prekey: " + signedPreKeyId)
      SignedPreKeyRecord(
        signedPreKeyId,
        row.optLong("timestamp"),
        ECKeyPair(
          ECPublicKey(decodeRequired(row, "public_key")),
          ECPrivateKey(decodeRequired(row, "private_key"))
        ),
        decodeRequired(row, "signature")
      )
    }

  override fun loadSignedPreKeys(): List<SignedPreKeyRecord> =
    readState { state ->
      val records = state.optJSONObject(KEY_SIGNED_PREKEYS) ?: JSONObject()
      records.keys().asSequence().mapNotNull { key ->
        val id = key.toIntOrNull() ?: return@mapNotNull null
        val row = records.optJSONObject(key) ?: return@mapNotNull null
        runCatching {
          SignedPreKeyRecord(
            id,
            row.optLong("timestamp"),
            ECKeyPair(
              ECPublicKey(decodeRequired(row, "public_key")),
              ECPrivateKey(decodeRequired(row, "private_key"))
            ),
            decodeRequired(row, "signature")
          )
        }.getOrNull()
      }.toList()
    }

  override fun storeSignedPreKey(signedPreKeyId: Int, record: SignedPreKeyRecord) {
    updateState { state -> putSignedPreKeyRecord(state, signedPreKeyId, record) }
  }

  override fun containsSignedPreKey(signedPreKeyId: Int): Boolean =
    readState { it.optJSONObject(KEY_SIGNED_PREKEYS)?.has(signedPreKeyId.toString()) == true }

  override fun removeSignedPreKey(signedPreKeyId: Int) {
    updateState { state -> state.optJSONObject(KEY_SIGNED_PREKEYS)?.remove(signedPreKeyId.toString()) }
  }

  override fun loadKyberPreKey(kyberPreKeyId: Int): KyberPreKeyRecord =
    readState { state ->
      val encoded = state.optJSONObject(KEY_KYBER_PREKEYS)?.optString(kyberPreKeyId.toString()).orEmpty()
        .ifBlank { state.optJSONObject(KEY_LAST_RESORT_KYBER_PREKEYS)?.optString(kyberPreKeyId.toString()).orEmpty() }
      if (encoded.isBlank()) throw InvalidKeyIdException("Missing 6PIN Kyber prekey: " + kyberPreKeyId)
      KyberPreKeyRecord(decode(encoded))
    }

  override fun loadKyberPreKeys(): List<KyberPreKeyRecord> =
    readSerializedRecords(KEY_KYBER_PREKEYS) { KyberPreKeyRecord(it) }

  override fun loadLastResortKyberPreKeys(): List<KyberPreKeyRecord> =
    readSerializedRecords(KEY_LAST_RESORT_KYBER_PREKEYS) { KyberPreKeyRecord(it) }

  override fun storeKyberPreKey(kyberPreKeyId: Int, record: KyberPreKeyRecord) {
    storeSerializedRecord(KEY_KYBER_PREKEYS, kyberPreKeyId, record.serialize())
  }

  override fun storeLastResortKyberPreKey(kyberPreKeyId: Int, kyberPreKeyRecord: KyberPreKeyRecord) {
    storeSerializedRecord(KEY_LAST_RESORT_KYBER_PREKEYS, kyberPreKeyId, kyberPreKeyRecord.serialize())
  }

  override fun containsKyberPreKey(kyberPreKeyId: Int): Boolean = readState { state ->
    state.optJSONObject(KEY_KYBER_PREKEYS)?.has(kyberPreKeyId.toString()) == true ||
      state.optJSONObject(KEY_LAST_RESORT_KYBER_PREKEYS)?.has(kyberPreKeyId.toString()) == true
  }

  override fun markKyberPreKeyUsed(kyberPreKeyId: Int, signedKeyId: Int, publicKey: ECPublicKey) {
    removeKyberPreKey(kyberPreKeyId)
  }

  override fun removeKyberPreKey(kyberPreKeyId: Int) {
    updateState { state ->
      state.optJSONObject(KEY_KYBER_PREKEYS)?.remove(kyberPreKeyId.toString())
      state.optJSONObject(KEY_LAST_RESORT_KYBER_PREKEYS)?.remove(kyberPreKeyId.toString())
    }
  }

  override fun markAllOneTimeEcPreKeysStaleIfNecessary(staleTime: Long) = Unit
  override fun deleteAllStaleOneTimeEcPreKeys(threshold: Long, minCount: Int) = Unit
  override fun markAllOneTimeKyberPreKeysStaleIfNecessary(staleTime: Long) = Unit
  override fun deleteAllStaleOneTimeKyberPreKeys(threshold: Long, minCount: Int) = Unit

  override fun storeSenderKey(sender: SignalProtocolAddress, distributionId: UUID, record: SenderKeyRecord) {
    updateState { state ->
      val keys = state.optJSONObject(KEY_SENDER_KEYS) ?: JSONObject()
      keys.put(senderKey(sender, distributionId), encode(record.serialize()))
      state.put(KEY_SENDER_KEYS, keys)
    }
  }

  override fun loadSenderKey(sender: SignalProtocolAddress, distributionId: UUID): SenderKeyRecord? =
    readState { state ->
      val encoded = state.optJSONObject(KEY_SENDER_KEYS)?.optString(senderKey(sender, distributionId)).orEmpty()
      if (encoded.isBlank()) null else SenderKeyRecord(decode(encoded))
    }

  override fun getSenderKeySharedWith(distributionId: DistributionId): Set<SignalProtocolAddress> =
    readState { state ->
      val records = state.optJSONObject(KEY_SENDER_SHARED)?.optJSONArray(distributionId.toString()) ?: JSONArray()
      (0 until records.length()).mapNotNull { index ->
        val row = records.optJSONObject(index) ?: return@mapNotNull null
        val name = row.optString("name")
        val device = row.optInt("device_id", 0)
        if (name.isBlank() || device <= 0) null else SignalProtocolAddress(name, device)
      }.toSet()
    }

  override fun markSenderKeySharedWith(distributionId: DistributionId, addresses: Collection<SignalProtocolAddress>) {
    updateState { state ->
      val all = state.optJSONObject(KEY_SENDER_SHARED) ?: JSONObject()
      val rows = all.optJSONArray(distributionId.toString()) ?: JSONArray()
      val existing = (0 until rows.length()).mapNotNull { rows.optJSONObject(it)?.let { row ->
        row.optString("name") + ADDRESS_SEPARATOR + row.optInt("device_id")
      } }.toMutableSet()
      addresses.forEach { address ->
        val key = address.name + ADDRESS_SEPARATOR + address.deviceId
        if (existing.add(key)) {
          rows.put(JSONObject().put("name", address.name).put("device_id", address.deviceId))
        }
      }
      all.put(distributionId.toString(), rows)
      state.put(KEY_SENDER_SHARED, all)
    }
  }

  override fun clearSenderKeySharedWith(addresses: Collection<SignalProtocolAddress>) {
    updateState { state ->
      val all = state.optJSONObject(KEY_SENDER_SHARED)
      if (all != null) {
        val remove = addresses.map { it.name + ADDRESS_SEPARATOR + it.deviceId }.toSet()
        all.keys().toList().forEach { distribution ->
          val rows = all.optJSONArray(distribution) ?: return@forEach
          val kept = JSONArray()
          for (index in 0 until rows.length()) {
            val row = rows.optJSONObject(index) ?: continue
            val key = row.optString("name") + ADDRESS_SEPARATOR + row.optInt("device_id")
            if (key !in remove) kept.put(row)
          }
          if (kept.length() == 0) all.remove(distribution) else all.put(distribution, kept)
        }
        state.put(KEY_SENDER_SHARED, all)
      }
    }
  }

  override fun isMultiDevice(): Boolean = readState { it.optBoolean(KEY_MULTI_DEVICE, false) }

  override fun setMultiDevice(isMultiDevice: Boolean) {
    updateState { it.put(KEY_MULTI_DEVICE, isMultiDevice) }
  }

  private fun putSignedPreKeyRecord(state: JSONObject, id: Int, record: SignedPreKeyRecord) {
    val records = state.optJSONObject(KEY_SIGNED_PREKEYS) ?: JSONObject()
    records.put(
      id.toString(),
      JSONObject()
        .put("timestamp", record.timestamp)
        .put("public_key", encode(record.keyPair.publicKey.serialize()))
        .put("private_key", encode(record.keyPair.privateKey.serialize()))
        .put("signature", encode(record.signature))
    )
    state.put(KEY_SIGNED_PREKEYS, records)
  }

  private fun putEcRecord(state: JSONObject, id: Int, pair: ECKeyPair) {
    val records = state.optJSONObject(KEY_EC_PREKEYS) ?: JSONObject()
    records.put(
      id.toString(),
      JSONObject()
        .put("public_key", encode(pair.publicKey.serialize()))
        .put("private_key", encode(pair.privateKey.serialize()))
    )
    state.put(KEY_EC_PREKEYS, records)
  }

  private fun putRecord(state: JSONObject, field: String, id: Int, serialized: ByteArray) {
    val records = state.optJSONObject(field) ?: JSONObject()
    records.put(id.toString(), encode(serialized))
    state.put(field, records)
  }

  private fun storeSerializedRecord(field: String, id: Int, serialized: ByteArray) {
    updateState { state -> putRecord(state, field, id, serialized) }
  }

  private fun readRecordMap(state: JSONObject, field: String): List<Pair<Int, JSONObject>> {
    val records = state.optJSONObject(field) ?: JSONObject()
    return records.keys().asSequence().mapNotNull { key ->
      val id = key.toIntOrNull() ?: return@mapNotNull null
      val row = records.optJSONObject(key) ?: return@mapNotNull null
      id to row
    }.sortedBy { it.first }.toList()
  }

  private fun <T> readSerializedRecords(field: String, decodeRecord: (ByteArray) -> T): List<T> =
    readState { state ->
      val records = state.optJSONObject(field) ?: JSONObject()
      records.keys().asSequence().mapNotNull { key ->
        val encoded = records.optString(key)
        if (encoded.isBlank()) null else runCatching { decodeRecord(decode(encoded)) }.getOrNull()
      }.toList()
    }

  private fun <T> readState(block: (JSONObject) -> T): T = synchronized(lock) {
    block(readStateUnlocked())
  }

  private fun <T> updateState(block: (JSONObject) -> T): T = synchronized(lock) {
    val state = readStateUnlocked()
    val result = block(state)
    writeStateUnlocked(state)
    result
  }

  private fun readStateUnlocked(): JSONObject {
    val encrypted = preferences.getString(STATE_KEY, null) ?: return JSONObject()
    return JSONObject(String(decrypt(Base64.decode(encrypted, Base64.NO_WRAP)), Charsets.UTF_8))
  }

  private fun writeStateUnlocked(state: JSONObject) {
    val encrypted = encrypt(state.toString().toByteArray(Charsets.UTF_8))
    check(preferences.edit().putString(STATE_KEY, Base64.encodeToString(encrypted, Base64.NO_WRAP)).commit()) {
      "Could not persist encrypted 6PIN protocol state."
    }
  }

  private fun encrypt(plaintext: ByteArray): ByteArray {
    val cipher = Cipher.getInstance(TRANSFORMATION)
    cipher.init(Cipher.ENCRYPT_MODE, getOrCreateKey())
    cipher.updateAAD(associatedData)
    return cipher.iv + cipher.doFinal(plaintext)
  }

  private fun decrypt(encrypted: ByteArray): ByteArray {
    require(encrypted.size > IV_LENGTH) { "Stored 6PIN protocol state is invalid." }
    val iv = encrypted.copyOfRange(0, IV_LENGTH)
    val ciphertext = encrypted.copyOfRange(IV_LENGTH, encrypted.size)
    val cipher = Cipher.getInstance(TRANSFORMATION)
    cipher.init(Cipher.DECRYPT_MODE, getOrCreateKey(), GCMParameterSpec(TAG_LENGTH_BITS, iv))
    cipher.updateAAD(associatedData)
    return cipher.doFinal(ciphertext)
  }

  private fun getOrCreateKey(): SecretKey {
    val keyStore = KeyStore.getInstance(ANDROID_KEY_STORE).apply { load(null) }
    val existing = keyStore.getKey(keyAlias, null) as? SecretKey
    if (existing != null) return existing

    val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, ANDROID_KEY_STORE)
    generator.init(
      KeyGenParameterSpec.Builder(
        keyAlias,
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

  private fun addressKey(address: SignalProtocolAddress): String =
    encodeName(address.name) + ADDRESS_SEPARATOR + address.deviceId

  private fun senderKey(address: SignalProtocolAddress, distributionId: UUID): String =
    addressKey(address) + ADDRESS_SEPARATOR + distributionId.toString()

  private fun encodeName(name: String): String =
    Base64.encodeToString(name.toByteArray(Charsets.UTF_8), Base64.URL_SAFE or Base64.NO_WRAP or Base64.NO_PADDING)

  private fun decodeName(encoded: String): String =
    String(Base64.decode(encoded, Base64.URL_SAFE or Base64.NO_WRAP or Base64.NO_PADDING), Charsets.UTF_8)

  private fun decodeRequired(state: JSONObject, key: String): ByteArray =
    decode(state.optString(key).takeIf { it.isNotBlank() } ?: throw IllegalStateException("Missing protocol field: " + key))

  private fun decode(value: String): ByteArray = Base64.decode(value, Base64.NO_WRAP)

  private fun encode(value: ByteArray): String = Base64.encodeToString(value, Base64.NO_WRAP)

  private companion object {
    const val STATE_KEY = "encrypted_protocol_state"
    const val KEY_IDENTITY_PAIR = "identity_key_pair"
    const val KEY_REGISTRATION_ID = "registration_id"
    const val KEY_DEVICE_ID = "device_id"
    const val KEY_DEVICE_NUMBER = "device_number"
    const val KEY_IDENTITIES = "identities"
    const val KEY_EC_PREKEYS = "ec_prekeys"
    const val KEY_SIGNED_PREKEYS = "signed_prekeys"
    const val KEY_KYBER_PREKEYS = "kyber_prekeys"
    const val KEY_LAST_RESORT_KYBER_PREKEYS = "last_resort_kyber_prekeys"
    const val KEY_SESSIONS = "sessions"
    const val KEY_SENDER_KEYS = "sender_keys"
    const val KEY_SENDER_SHARED = "sender_key_shared"
    const val KEY_SIGNED_PREKEY_ID = "signed_prekey_id"
    const val KEY_LAST_RESORT_KYBER_ID = "last_resort_kyber_id"
    const val KEY_NEXT_SIGNED_PREKEY_ID = "next_signed_prekey_id"
    const val KEY_NEXT_EC_PREKEY_ID = "next_ec_prekey_id"
    const val KEY_NEXT_KYBER_PREKEY_ID = "next_kyber_prekey_id"
    const val KEY_MULTI_DEVICE = "multi_device"
    const val ADDRESS_SEPARATOR = "|"
    const val ANDROID_KEY_STORE = "AndroidKeyStore"
    const val TRANSFORMATION = "AES/GCM/NoPadding"
    const val IV_LENGTH = 12
    const val TAG_LENGTH_BITS = 128
    const val MIN_ONE_TIME_PREKEYS = 100
  }
}
