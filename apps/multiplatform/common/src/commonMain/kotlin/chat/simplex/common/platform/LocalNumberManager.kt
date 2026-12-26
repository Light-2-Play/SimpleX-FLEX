package chat.simplex.common.platform

import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import kotlinx.serialization.json.*
import java.io.File

enum class LocalNumberShareMode(
  val id: String,
  val label: String
) {
  CONTACTS("contacts", "Contacts"),
  VERIFIED("verified", "Verified"),
  SELECTED("selected", "Selected");

  companion object {
    fun fromId(id: String?): LocalNumberShareMode =
      entries.firstOrNull { it.id.equals(id?.trim(), ignoreCase = true) } ?: CONTACTS
  }
}

data class LocalNumberConfig(
  val number: String = "",
  val shareMode: LocalNumberShareMode = LocalNumberShareMode.CONTACTS,
  val selectedContactIds: Set<Long> = emptySet()
)

data class PeerLocalNumber(
  val contactId: Long,
  val rawNumber: String,
  val normalizedNumber: String,
  val updatedAtMs: Long
)

data class LocalNumberContactTarget(
  val contactId: Long,
  val displayName: String,
  val isVerified: Boolean
)

sealed class LocalNumberSyncPacket {
  data class Share(val number: String, val updatedAtMs: Long) : LocalNumberSyncPacket()
  data class Revoke(val updatedAtMs: Long) : LocalNumberSyncPacket()
}

data class LocalNumberSyncAction(
  val contactId: Long,
  val payload: String,
  val targetStateSignature: String
)

object LocalNumberManager {
  const val MIN_LENGTH = 6
  const val MAX_LENGTH = 12

  private const val WIRE_PREFIX = "FLEX_LN_V1|"
  private val ALLOWED_CHARS_REGEX = Regex("^[A-Za-z0-9]+$")
  private val STRIP_SEPARATORS_REGEX = Regex("[\\s\\-_.]")

  private val json = Json {
    ignoreUnknownKeys = true
    isLenient = true
    prettyPrint = true
  }

  private var loaded = false

  val configState = mutableStateOf(LocalNumberConfig())
  val peerNumbersByContactId = mutableStateMapOf<Long, PeerLocalNumber>()

  // Tracks last delivered state per contactId ("SHARE:<normalized>" or "REVOKE") to avoid redundant sends
  private val syncedStateByContact = HashMap<Long, String>()

  private fun prefsDir(): File = File(getAppFilePath("flex_settings_dir")).apply { mkdirs() }
  private fun configFile(): File = File(prefsDir(), "local_number_config.json")
  private fun peersFile(): File = File(prefsDir(), "local_number_peers.json")
  private fun syncLedgerFile(): File = File(prefsDir(), "local_number_sync_ledger.json")

  fun ensureLoaded() {
    if (loaded) return
    loaded = true
    loadConfig()
    loadPeers()
    loadSyncLedger()
  }

  /**
   * Normalizes user input by stripping spaces/dashes/dots and uppercasing ASCII letters.
   */
  fun normalize(raw: String): String =
    STRIP_SEPARATORS_REGEX.replace(raw.trim(), "").uppercase()

  /**
   * Validates that a Local Number is empty (disabled) or 6–12 alphanumeric characters.
   */
  fun isValidOrEmpty(raw: String): Boolean {
    val norm = normalize(raw)
    if (norm.isEmpty()) return true
    return norm.length in MIN_LENGTH..MAX_LENGTH && ALLOWED_CHARS_REGEX.matches(norm)
  }

  fun isValidNonEmpty(raw: String): Boolean {
    val norm = normalize(raw)
    return norm.length in MIN_LENGTH..MAX_LENGTH && ALLOWED_CHARS_REGEX.matches(norm)
  }

  fun validationError(raw: String): String? {
    val norm = normalize(raw)
    if (norm.isEmpty()) return null
    if (!ALLOWED_CHARS_REGEX.matches(norm)) return "Use letters (A-Z) and digits (0-9) only"
    if (norm.length < MIN_LENGTH) return "Minimum $MIN_LENGTH characters (${norm.length}/$MIN_LENGTH)"
    if (norm.length > MAX_LENGTH) return "Maximum $MAX_LENGTH characters (${norm.length}/$MAX_LENGTH)"
    return null
  }

  fun updateConfig(
    number: String = configState.value.number,
    shareMode: LocalNumberShareMode = configState.value.shareMode,
    selectedContactIds: Set<Long> = configState.value.selectedContactIds
  ): Boolean {
    ensureLoaded()
    val norm = normalize(number)
    if (norm.isNotEmpty() && !isValidNonEmpty(norm)) return false

    val next = LocalNumberConfig(
      number = norm,
      shareMode = shareMode,
      selectedContactIds = selectedContactIds
    )
    configState.value = next
    saveConfig(next)
    return true
  }

  fun shouldShareWith(contactId: Long, isVerified: Boolean): Boolean {
    val cfg = configState.value
    if (cfg.number.isBlank()) return false
    return when (cfg.shareMode) {
      LocalNumberShareMode.CONTACTS -> true
      LocalNumberShareMode.VERIFIED -> isVerified
      LocalNumberShareMode.SELECTED -> contactId in cfg.selectedContactIds
    }
  }

  /**
   * Computes only the sync packets that need to be sent (new shares, number updates, or revocations).
   */
  fun computePendingSyncActions(contacts: List<LocalNumberContactTarget>): List<LocalNumberSyncAction> {
    ensureLoaded()
    val cfg = configState.value
    val now = System.currentTimeMillis()
    val actions = mutableListOf<LocalNumberSyncAction>()

    for (c in contacts) {
      val allowed = shouldShareWith(c.contactId, c.isVerified)
      val desiredSignature = if (allowed) "SHARE:${cfg.number}" else "REVOKE"
      val previous = syncedStateByContact[c.contactId]

      if (allowed && previous != desiredSignature) {
        val payload = encodePacket(LocalNumberSyncPacket.Share(cfg.number, now))
        actions.add(LocalNumberSyncAction(c.contactId, payload, desiredSignature))
      } else if (!allowed && previous != null && previous.startsWith("SHARE:")) {
        val payload = encodePacket(LocalNumberSyncPacket.Revoke(now))
        actions.add(LocalNumberSyncAction(c.contactId, payload, "REVOKE"))
      }
    }
    return actions
  }

  fun markSynced(contactId: Long, stateSignature: String) {
    ensureLoaded()
    syncedStateByContact[contactId] = stateSignature
    saveSyncLedger()
  }

  fun encodePacket(packet: LocalNumberSyncPacket): String = when (packet) {
    is LocalNumberSyncPacket.Share -> "${WIRE_PREFIX}S|${normalize(packet.number)}|${packet.updatedAtMs}"
    is LocalNumberSyncPacket.Revoke -> "${WIRE_PREFIX}R||${packet.updatedAtMs}"
  }

  fun isLocalNumberPacket(rawText: String?): Boolean =
    rawText != null && rawText.startsWith(WIRE_PREFIX)

  fun decodePacket(rawText: String?): LocalNumberSyncPacket? {
    if (rawText == null || !rawText.startsWith(WIRE_PREFIX)) return null
    val parts = rawText.removePrefix(WIRE_PREFIX).split('|')
    if (parts.size < 3) return null
    val op = parts[0]
    val value = parts[1]
    val ts = parts[2].toLongOrNull() ?: System.currentTimeMillis()
    return when (op) {
      "S" -> {
        val norm = normalize(value)
        if (isValidNonEmpty(norm)) LocalNumberSyncPacket.Share(norm, ts) else null
      }
      "R" -> LocalNumberSyncPacket.Revoke(ts)
      else -> null
    }
  }

  /**
   * Applies an incoming P2P Local Number sync packet from a contact.
   * Returns true if the text was a Local Number packet and has been handled.
   */
  fun handleIncomingPacket(contactId: Long, rawText: String?): Boolean {
    ensureLoaded()
    val packet = decodePacket(rawText) ?: return false
    when (packet) {
      is LocalNumberSyncPacket.Share -> {
        val prev = peerNumbersByContactId[contactId]
        if (prev == null || packet.updatedAtMs >= prev.updatedAtMs) {
          peerNumbersByContactId[contactId] = PeerLocalNumber(
            contactId = contactId,
            rawNumber = packet.number,
            normalizedNumber = normalize(packet.number),
            updatedAtMs = packet.updatedAtMs
          )
          savePeers()
        }
      }
      is LocalNumberSyncPacket.Revoke -> {
        if (peerNumbersByContactId.remove(contactId) != null) {
          savePeers()
        }
      }
    }
    return true
  }

  fun getPeerNumber(contactId: Long): String? {
    ensureLoaded()
    return peerNumbersByContactId[contactId]?.rawNumber
  }

  /**
   * Looks up contacts matching a query typed into "Search or Paste SimpleX Link".
   * Exact match on normalized 6–12 character Local Number.
   */
  fun findPeersByExactNumber(rawQuery: String): List<PeerLocalNumber> {
    ensureLoaded()
    val norm = normalize(rawQuery)
    if (!isValidNonEmpty(norm)) return emptyList()
    return peerNumbersByContactId.values.filter { it.normalizedNumber == norm }
  }

  fun findPeersByPrefix(rawQuery: String): List<PeerLocalNumber> {
    ensureLoaded()
    val norm = normalize(rawQuery)
    if (norm.length < 3 || !ALLOWED_CHARS_REGEX.matches(norm)) return emptyList()
    return peerNumbersByContactId.values
      .filter { it.normalizedNumber.startsWith(norm) }
      .sortedBy { it.normalizedNumber.length }
  }

  private fun loadConfig() {
    runCatching {
      val f = configFile()
      if (!f.exists()) return
      val obj = json.parseToJsonElement(f.readText()).jsonObject
      val num = normalize(obj["number"]?.jsonPrimitive?.contentOrNull.orEmpty())
      val mode = LocalNumberShareMode.fromId(obj["shareMode"]?.jsonPrimitive?.contentOrNull)
      val selected = obj["selectedContactIds"]?.jsonArray
        ?.mapNotNull { it.jsonPrimitive.longOrNull }
        ?.toSet()
        ?: emptySet()
      configState.value = LocalNumberConfig(
        number = if (isValidNonEmpty(num)) num else "",
        shareMode = mode,
        selectedContactIds = selected
      )
    }
  }

  private fun saveConfig(cfg: LocalNumberConfig) {
    runCatching {
      val obj = buildJsonObject {
        put("number", cfg.number)
        put("shareMode", cfg.shareMode.id)
        putJsonArray("selectedContactIds") {
          cfg.selectedContactIds.sorted().forEach { add(it) }
        }
      }
      configFile().writeText(json.encodeToString(JsonObject.serializer(), obj))
    }
  }

  private fun loadPeers() {
    runCatching {
      val f = peersFile()
      if (!f.exists()) return
      val arr = json.parseToJsonElement(f.readText()).jsonArray
      peerNumbersByContactId.clear()
      for (el in arr) {
        val obj = el.jsonObject
        val cid = obj["contactId"]?.jsonPrimitive?.longOrNull ?: continue
        val num = normalize(obj["number"]?.jsonPrimitive?.contentOrNull.orEmpty())
        val ts = obj["updatedAtMs"]?.jsonPrimitive?.longOrNull ?: 0L
        if (isValidNonEmpty(num)) {
          peerNumbersByContactId[cid] = PeerLocalNumber(cid, num, num, ts)
        }
      }
    }
  }

  private fun savePeers() {
    runCatching {
      val arr = buildJsonArray {
        peerNumbersByContactId.values.forEach { p ->
          addJsonObject {
            put("contactId", p.contactId)
            put("number", p.rawNumber)
            put("updatedAtMs", p.updatedAtMs)
          }
        }
      }
      peersFile().writeText(json.encodeToString(JsonArray.serializer(), arr))
    }
  }

  private fun loadSyncLedger() {
    runCatching {
      val f = syncLedgerFile()
      if (!f.exists()) return
      val obj = json.parseToJsonElement(f.readText()).jsonObject
      syncedStateByContact.clear()
      for ((k, v) in obj) {
        val cid = k.toLongOrNull() ?: continue
        val sig = v.jsonPrimitive.contentOrNull ?: continue
        syncedStateByContact[cid] = sig
      }
    }
  }

  private fun saveSyncLedger() {
    runCatching {
      val obj = buildJsonObject {
        syncedStateByContact.forEach { (cid, sig) ->
          put(cid.toString(), sig)
        }
      }
      syncLedgerFile().writeText(json.encodeToString(JsonObject.serializer(), obj))
    }
  }
}
