package chat.simplex.p2p.mail

import chat.simplex.common.platform.getAppFilePath
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.ByteBuffer
import java.util.concurrent.ConcurrentHashMap

@Serializable
enum class FlexSmpCipherMode {
  OFF,
  FLEX_SQ1
}

@Serializable
enum class FlexSq1HandshakeState {
  NONE,
  AWAITING_ACK,
  ESTABLISHED
}

@Serializable
data class FlexSq1LocalIdentity(
  val ed25519PrivB64: String,
  val ed25519PubB64: String,
  val idX25519PrivB64: String,
  val idX25519PubB64: String,
  val pq1PrivB64: String,
  val pq1PubB64: String
)

@Serializable
data class FlexSq1Session(
  val chatId: String,
  val sessionId: String,
  val isInitiator: Boolean,
  var state: FlexSq1HandshakeState = FlexSq1HandshakeState.NONE,
  var peerEd25519PubB64: String = "",
  var peerIdX25519PubB64: String = "",
  var peerPq1PubB64: String = "",
  var headerKeyB64: String = "",
  var rootKeyB64: String = "",
  var sendChainKeyB64: String? = null,
  var recvChainKeyB64: String? = null,
  var dhSelfPrivB64: String = "",
  var dhSelfPubB64: String = "",
  var dhRemotePubB64: String = "",
  var sendCount: Int = 0,
  var recvCount: Int = 0,
  var prevSendCount: Int = 0,
  var ratchetEpoch: Int = 0,
  var msgsSincePq: Int = 0,
  val pqRekeyInterval: Int = 16,
  var safetyCode: String = "",
  val skippedKeys: MutableMap<String, String> = mutableMapOf()
)

@Serializable
private data class FlexSq1HandshakeWire(
  val v: Int = 1,
  val stage: Int, // 1 = INIT, 2 = ACK
  val sid: String,
  val ed: String,
  val x: String,
  val eph: String,
  val pq: String,
  val ct: String? = null,
  val sig: String
)

@Serializable
private data class FlexSq1DiskState(
  val identity: FlexSq1LocalIdentity? = null,
  val modesByChat: MutableMap<String, FlexSmpCipherMode> = mutableMapOf(),
  val sessionsByChat: MutableMap<String, FlexSq1Session> = mutableMapOf(),
  val plaintextCache: MutableMap<String, String> = mutableMapOf(),
  val seenHandshakeSids: MutableSet<String> = mutableSetOf()
)

sealed class FlexSq1IncomingResult {
  object NotFlexFrame : FlexSq1IncomingResult()
  data class HandshakeInitReceived(val ackWireText: String, val safetyCode: String) : FlexSq1IncomingResult()
  data class HandshakeAckCompleted(val safetyCode: String) : FlexSq1IncomingResult()
  data class DecryptedMessage(val plaintext: String, val wasPqRekeyed: Boolean) : FlexSq1IncomingResult()
  data class Error(val reason: String) : FlexSq1IncomingResult()
}

data class FlexSq1ChatUiState(
  val mode: FlexSmpCipherMode = FlexSmpCipherMode.OFF,
  val handshakeState: FlexSq1HandshakeState = FlexSq1HandshakeState.NONE,
  val safetyCode: String = "",
  val pqRekeyInterval: Int = 16
)

typealias FlexSq1StateMap = Map<String, FlexSq1ChatUiState>

object FlexSq1Manager {
  const val HANDSHAKE_PREFIX = "FQ1I:"
  const val MESSAGE_PREFIX = "FQ1M:"
  const val MAX_SMP_WIRE_CHARS = 12_500

  private const val MAX_SKIPPED_KEYS = 128
  private const val MAX_SKIP_PER_MSG = 48
  private const val MAX_CACHE_ENTRIES = 3000
  private const val MAX_SEEN_HANDSHAKE_SIDS = 256
  private const val MAX_PQ_CT_BYTES = 8 * 1024

  private const val HDR_VERSION: Byte = 1
  private const val FLAG_HAS_PQ_CT: Int = 0x01
  private const val FLAG_PADDED_PADME: Int = 0x02

  private val json = Json {
    ignoreUnknownKeys = true
    encodeDefaults = true
  }

  private val lock = Any()
  @Volatile private var loaded = false
  private var diskState = FlexSq1DiskState()
  // Read-only UI index (wireHash -> plaintext) populated only from authenticated per-chat entries
  private val uiPlaintextIndex = ConcurrentHashMap<String, String>()

  private val _chatStatesFlow = MutableStateFlow<FlexSq1StateMap>(emptyMap())
  val chatStatesFlow: StateFlow<FlexSq1StateMap> = _chatStatesFlow.asStateFlow()

  private fun stateFile(): File =
    File(getAppFilePath("flex_settings_dir/flex_sq1")).apply { mkdirs() }
      .let { File(it, "flex_sq1_state.json") }

  fun isFlexWireText(text: String?): Boolean {
    val t = text?.trim() ?: return false
    return t.startsWith(HANDSHAKE_PREFIX) || t.startsWith(MESSAGE_PREFIX)
  }

  fun isHandshakeWireText(text: String?): Boolean =
    text?.trim()?.startsWith(HANDSHAKE_PREFIX) == true

  fun ensureLoaded() {
    if (loaded) return
    synchronized(lock) {
      if (loaded) return
      loaded = true
      runCatching {
        val f = stateFile()
        if (f.exists()) {
          val decrypted = AirMailLocalStateCrypto.readStateText(f, purpose = "flex_sq1_state.json")
          if (!decrypted.isNullOrBlank()) {
            diskState = json.decodeFromString(FlexSq1DiskState.serializer(), decrypted)
          }
        }
      }

      if (diskState.identity == null) {
        diskState = diskState.copy(identity = generateLocalIdentity())
        persistLocked()
      }
      rebuildUiPlaintextIndexLocked()
      publishStatesLocked()
    }
  }

  fun getMode(chatId: String): FlexSmpCipherMode {
    ensureLoaded()
    return synchronized(lock) { diskState.modesByChat[chatId] ?: FlexSmpCipherMode.OFF }
  }

  fun getChatUiState(chatId: String): FlexSq1ChatUiState {
    ensureLoaded()
    return synchronized(lock) { buildUiStateLocked(chatId) }
  }

  fun setMode(chatId: String, mode: FlexSmpCipherMode): String? {
    ensureLoaded()
    synchronized(lock) {
      diskState.modesByChat[chatId] = mode
      if (mode == FlexSmpCipherMode.OFF) {
        persistLocked()
        publishStatesLocked()
        return null
      }
      val existing = diskState.sessionsByChat[chatId]
      if (existing != null && existing.state == FlexSq1HandshakeState.ESTABLISHED) {
        persistLocked()
        publishStatesLocked()
        return null
      }
      val initWire = createHandshakeInitLocked(chatId)
      persistLocked()
      publishStatesLocked()
      return initWire
    }
  }

  fun resetAndInitiateHandshake(chatId: String): String {
    ensureLoaded()
    synchronized(lock) {
      diskState.modesByChat[chatId] = FlexSmpCipherMode.FLEX_SQ1
      val initWire = createHandshakeInitLocked(chatId)
      persistLocked()
      publishStatesLocked()
      return initWire
    }
  }

  /**
   * Transactional encryption: runs on an isolated session copy and commits ratchet state
   * ONLY after verifying the resulting wire frame fits within [MAX_SMP_WIRE_CHARS].
   */
  fun encryptOutgoingIfEnabled(chatId: String, plaintext: String): Result<String>? {
    ensureLoaded()
    synchronized(lock) {
      val mode = diskState.modesByChat[chatId] ?: FlexSmpCipherMode.OFF
      if (mode != FlexSmpCipherMode.FLEX_SQ1) return null
      val session = diskState.sessionsByChat[chatId]
        ?: return Result.failure(IllegalStateException("FLEX SQ1 handshake not initialized"))
      if (session.state != FlexSq1HandshakeState.ESTABLISHED) {
        return Result.failure(IllegalStateException("Waiting for peer FLEX SQ1 handshake ACK"))
      }

      return runCatching {
        val working = session.copy(skippedKeys = session.skippedKeys.toMutableMap())
        val wire = encryptMessageLocked(working, plaintext)
        require(wire.length <= MAX_SMP_WIRE_CHARS) {
          "Message too large for 16 KB SMP frame (${wire.length} chars)"
        }
        applySessionState(session, working)
        cachePlaintextLocked(chatId, wire, plaintext)
        persistLocked()
        publishStatesLocked()
        wire
      }
    }
  }

  fun lookupCachedPlaintext(wireText: String): String? {
    ensureLoaded()
    val hash = wireHash(wireText.trim())
    uiPlaintextIndex[hash]?.let { return it }
    return synchronized(lock) {
      diskState.plaintextCache[hash]
    }
  }

  fun processIncomingText(chatId: String, rawText: String): FlexSq1IncomingResult {
    val trimmed = rawText.trim()
    if (!isFlexWireText(trimmed)) return FlexSq1IncomingResult.NotFlexFrame
    ensureLoaded()

    synchronized(lock) {
      if (trimmed.startsWith(HANDSHAKE_PREFIX)) {
        return processHandshakeLocked(chatId, trimmed)
      }

      // Per-chat scoped cache lookup prevents cross-chat ciphertext replay
      val scopedKey = scopedCacheKey(chatId, trimmed)
      val cached = diskState.plaintextCache[scopedKey]
      if (cached != null) {
        return FlexSq1IncomingResult.DecryptedMessage(cached, wasPqRekeyed = false)
      }

      val session = diskState.sessionsByChat[chatId]
        ?: return FlexSq1IncomingResult.Error("No active FLEX SQ1 session for this chat")
      if (session.state != FlexSq1HandshakeState.ESTABLISHED) {
        return FlexSq1IncomingResult.Error("FLEX SQ1 handshake incomplete")
      }

      // Transactional decryption on a deep copy; commit ONLY after both AEAD tags verify
      return runCatching {
        val working = session.copy(skippedKeys = session.skippedKeys.toMutableMap())
        val (plain, pqRekeyed) = decryptMessageLocked(working, trimmed)
        applySessionState(session, working)
        cachePlaintextLocked(chatId, trimmed, plain)
        persistLocked()
        publishStatesLocked()
        FlexSq1IncomingResult.DecryptedMessage(plain, pqRekeyed)
      }.getOrElse { e ->
        FlexSq1IncomingResult.Error(e.message ?: "FLEX SQ1 decrypt failed")
      }
    }
  }

  private fun applySessionState(target: FlexSq1Session, src: FlexSq1Session) {
    target.state = src.state
    target.peerEd25519PubB64 = src.peerEd25519PubB64
    target.peerIdX25519PubB64 = src.peerIdX25519PubB64
    target.peerPq1PubB64 = src.peerPq1PubB64
    target.headerKeyB64 = src.headerKeyB64
    target.rootKeyB64 = src.rootKeyB64
    target.sendChainKeyB64 = src.sendChainKeyB64
    target.recvChainKeyB64 = src.recvChainKeyB64
    target.dhSelfPrivB64 = src.dhSelfPrivB64
    target.dhSelfPubB64 = src.dhSelfPubB64
    target.dhRemotePubB64 = src.dhRemotePubB64
    target.sendCount = src.sendCount
    target.recvCount = src.recvCount
    target.prevSendCount = src.prevSendCount
    target.ratchetEpoch = src.ratchetEpoch
    target.msgsSincePq = src.msgsSincePq
    target.safetyCode = src.safetyCode
    target.skippedKeys.clear()
    target.skippedKeys.putAll(src.skippedKeys)
  }

  private fun generateLocalIdentity(): FlexSq1LocalIdentity {
    val ed = AirMailPrimitives.generateEd25519()
    val x = AirMailPrimitives.generateX25519()
    val pq = AirMailPqRegistry.tier1Default.generateKeyPair()
    try {
      return FlexSq1LocalIdentity(
        ed25519PrivB64 = AirMailPrimitives.b64Encode(ed.privateKey),
        ed25519PubB64 = AirMailPrimitives.b64Encode(ed.publicKey),
        idX25519PrivB64 = AirMailPrimitives.b64Encode(x.privateKey),
        idX25519PubB64 = AirMailPrimitives.b64Encode(x.publicKey),
        pq1PrivB64 = AirMailPrimitives.b64Encode(pq.privateKey),
        pq1PubB64 = AirMailPrimitives.b64Encode(pq.publicKey)
      )
    } finally {
      FlexMemory.zeroize(ed.privateKey, x.privateKey, pq.privateKey)
    }
  }

  private fun createHandshakeInitLocked(chatId: String): String {
    val local = diskState.identity ?: generateLocalIdentity().also { diskState = diskState.copy(identity = it) }
    val eph = AirMailPrimitives.generateX25519()
    val sid = AirMailPrimitives.b64Encode(AirMailPrimitives.randomBytes(12))
    val ephPubB64 = AirMailPrimitives.b64Encode(eph.publicKey)
    val ephPrivB64 = AirMailPrimitives.b64Encode(eph.privateKey)
    val edPriv = AirMailPrimitives.b64Decode(local.ed25519PrivB64)
    try {
      val transcript = buildHandshakeTranscript(1, sid, local.idX25519PubB64, ephPubB64, local.pq1PubB64, "")
      val sigB64 = AirMailPrimitives.b64Encode(AirMailPrimitives.ed25519Sign(edPriv, transcript))

      val session = FlexSq1Session(
        chatId = chatId,
        sessionId = sid,
        isInitiator = true,
        state = FlexSq1HandshakeState.AWAITING_ACK,
        dhSelfPrivB64 = ephPrivB64,
        dhSelfPubB64 = ephPubB64
      )
      diskState.sessionsByChat[chatId] = session

      val wireObj = FlexSq1HandshakeWire(
        stage = 1,
        sid = sid,
        ed = local.ed25519PubB64,
        x = local.idX25519PubB64,
        eph = ephPubB64,
        pq = local.pq1PubB64,
        ct = null,
        sig = sigB64
      )
      val bytes = json.encodeToString(wireObj).toByteArray(Charsets.UTF_8)
      return HANDSHAKE_PREFIX + AirMailPrimitives.b64Encode(bytes)
    } finally {
      FlexMemory.zeroize(eph.privateKey, edPriv)
    }
  }

  private fun processHandshakeLocked(chatId: String, rawWire: String): FlexSq1IncomingResult {
    val local = diskState.identity ?: return FlexSq1IncomingResult.Error("Missing local SQ1 identity")
    if (rawWire.length > MAX_SMP_WIRE_CHARS) {
      return FlexSq1IncomingResult.Error("Oversized FLEX SQ1 handshake")
    }
    val payload = rawWire.removePrefix(HANDSHAKE_PREFIX).trim()
    val wire = runCatching {
      val jsonStr = String(AirMailPrimitives.b64Decode(payload), Charsets.UTF_8)
      json.decodeFromString(FlexSq1HandshakeWire.serializer(), jsonStr)
    }.getOrElse { return FlexSq1IncomingResult.Error("Malformed FLEX SQ1 handshake") }

    if (wire.v != 1 || wire.sid.isBlank() || wire.sid.length > 64) {
      return FlexSq1IncomingResult.Error("Unsupported FLEX SQ1 handshake version or SID")
    }

    if (wire.ed == local.ed25519PubB64) {
      val existingCode = diskState.sessionsByChat[chatId]?.safetyCode.orEmpty()
      return FlexSq1IncomingResult.HandshakeAckCompleted(existingCode)
    }

    val verified = runCatching {
      val peerEd = AirMailPrimitives.b64Decode(wire.ed)
      val peerX = AirMailPrimitives.b64Decode(wire.x)
      val peerEph = AirMailPrimitives.b64Decode(wire.eph)
      val sig = AirMailPrimitives.b64Decode(wire.sig)
      if (peerEd.size != 32 || peerX.size != 32 || peerEph.size != 32 || sig.size != 64) return@runCatching false
      val transcript = buildHandshakeTranscript(wire.stage, wire.sid, wire.x, wire.eph, wire.pq, wire.ct.orEmpty())
      AirMailPrimitives.ed25519Verify(peerEd, transcript, sig)
    }.getOrDefault(false)
    if (!verified) return FlexSq1IncomingResult.Error("Invalid FLEX SQ1 Ed25519 signature")

    return when (wire.stage) {
      1 -> runCatching { handleStage1InitLocked(chatId, local, wire) }
        .getOrElse { FlexSq1IncomingResult.Error(it.message ?: "FLEX SQ1 INIT failed") }
      2 -> runCatching { handleStage2AckLocked(chatId, local, wire) }
        .getOrElse { FlexSq1IncomingResult.Error(it.message ?: "FLEX SQ1 ACK failed") }
      else -> FlexSq1IncomingResult.Error("Unsupported FLEX SQ1 handshake stage ${wire.stage}")
    }
  }

  private fun recordSeenHandshakeSidLocked(chatId: String, sid: String) {
    val key = "$chatId|$sid"
    diskState.seenHandshakeSids.add(key)
    if (diskState.seenHandshakeSids.size > MAX_SEEN_HANDSHAKE_SIDS) {
      val oldest = diskState.seenHandshakeSids.firstOrNull()
      if (oldest != null) diskState.seenHandshakeSids.remove(oldest)
    }
  }

  private fun handleStage1InitLocked(
    chatId: String,
    local: FlexSq1LocalIdentity,
    peerWire: FlexSq1HandshakeWire
  ): FlexSq1IncomingResult {
    // Reject replayed old INIT handshakes so a relay cannot reset an established session
    val replayKey = "$chatId|${peerWire.sid}"
    val existing = diskState.sessionsByChat[chatId]
    if (replayKey in diskState.seenHandshakeSids ||
      (existing != null && existing.sessionId == peerWire.sid && existing.state == FlexSq1HandshakeState.ESTABLISHED)
    ) {
      return FlexSq1IncomingResult.HandshakeAckCompleted(existing?.safetyCode.orEmpty())
    }

    val bobEph = AirMailPrimitives.generateX25519()
    val bobIdPriv = AirMailPrimitives.b64Decode(local.idX25519PrivB64)
    val bobEdPriv = AirMailPrimitives.b64Decode(local.ed25519PrivB64)
    val aliceIdPub = AirMailPrimitives.b64Decode(peerWire.x)
    val aliceEphPub = AirMailPrimitives.b64Decode(peerWire.eph)
    val alicePqPub = AirMailPrimitives.b64Decode(peerWire.pq)

    var dh1: ByteArray? = null
    var dh2: ByteArray? = null
    var dh3: ByteArray? = null
    var dh4: ByteArray? = null
    var pqSs: ByteArray? = null
    var ikm: ByteArray? = null
    var masterRk: ByteArray? = null
    var headerKey: ByteArray? = null
    var i2rCk: ByteArray? = null
    var r2iCk: ByteArray? = null

    try {
      val pqEnc = AirMailPqRegistry.tier1Default.encapsulate(alicePqPub)
      pqSs = pqEnc.sharedSecret
      val ctB64 = AirMailPrimitives.b64Encode(pqEnc.ciphertext)

      dh1 = AirMailPrimitives.x25519Agree(bobIdPriv, aliceIdPub)
      dh2 = AirMailPrimitives.x25519Agree(bobIdPriv, aliceEphPub)
      dh3 = AirMailPrimitives.x25519Agree(bobEph.privateKey, aliceIdPub)
      dh4 = AirMailPrimitives.x25519Agree(bobEph.privateKey, aliceEphPub)

      ikm = concat(dh1, dh2, dh3, dh4, pqSs)
      val sidBytes = peerWire.sid.toByteArray(Charsets.UTF_8)
      masterRk = FlexKmac.kmac256(ikm, sidBytes, "FLEX-SQ1-ROOT-V1", 32)
      headerKey = FlexKmac.kmac256(masterRk, sidBytes, "FLEX-SQ1-HDR-MASTER", 32)
      i2rCk = FlexKmac.kmac256(masterRk, sidBytes, "FLEX-SQ1-INIT-I2R", 32)
      r2iCk = FlexKmac.kmac256(masterRk, sidBytes, "FLEX-SQ1-INIT-R2I", 32)

      val safetyCode = computeSafetyCode(
        localEd = local.ed25519PubB64,
        localIdX = local.idX25519PubB64,
        peerEd = peerWire.ed,
        peerIdX = peerWire.x,
        sessionId = peerWire.sid
      )

      val bobEphPubB64 = AirMailPrimitives.b64Encode(bobEph.publicKey)
      val session = FlexSq1Session(
        chatId = chatId,
        sessionId = peerWire.sid,
        isInitiator = false,
        state = FlexSq1HandshakeState.ESTABLISHED,
        peerEd25519PubB64 = peerWire.ed,
        peerIdX25519PubB64 = peerWire.x,
        peerPq1PubB64 = peerWire.pq,
        headerKeyB64 = AirMailPrimitives.b64Encode(headerKey),
        rootKeyB64 = AirMailPrimitives.b64Encode(masterRk),
        sendChainKeyB64 = AirMailPrimitives.b64Encode(r2iCk),
        recvChainKeyB64 = AirMailPrimitives.b64Encode(i2rCk),
        dhSelfPrivB64 = AirMailPrimitives.b64Encode(bobEph.privateKey),
        dhSelfPubB64 = bobEphPubB64,
        dhRemotePubB64 = peerWire.eph,
        ratchetEpoch = 0,
        msgsSincePq = 0,
        safetyCode = safetyCode
      )

      val ackTranscript = buildHandshakeTranscript(2, peerWire.sid, local.idX25519PubB64, bobEphPubB64, local.pq1PubB64, ctB64)
      val ackSig = AirMailPrimitives.b64Encode(AirMailPrimitives.ed25519Sign(bobEdPriv, ackTranscript))
      val ackObj = FlexSq1HandshakeWire(
        stage = 2,
        sid = peerWire.sid,
        ed = local.ed25519PubB64,
        x = local.idX25519PubB64,
        eph = bobEphPubB64,
        pq = local.pq1PubB64,
        ct = ctB64,
        sig = ackSig
      )
      val ackWire = HANDSHAKE_PREFIX + AirMailPrimitives.b64Encode(
        json.encodeToString(ackObj).toByteArray(Charsets.UTF_8)
      )

      diskState.modesByChat[chatId] = FlexSmpCipherMode.FLEX_SQ1
      diskState.sessionsByChat[chatId] = session
      recordSeenHandshakeSidLocked(chatId, peerWire.sid)
      persistLocked()
      publishStatesLocked()
      return FlexSq1IncomingResult.HandshakeInitReceived(ackWire, safetyCode)
    } finally {
      FlexMemory.zeroize(bobEph.privateKey, bobIdPriv, bobEdPriv, dh1, dh2, dh3, dh4, pqSs, ikm, masterRk, headerKey, i2rCk, r2iCk)
    }
  }

  private fun handleStage2AckLocked(
    chatId: String,
    local: FlexSq1LocalIdentity,
    peerWire: FlexSq1HandshakeWire
  ): FlexSq1IncomingResult {
    val session = diskState.sessionsByChat[chatId]
      ?: return FlexSq1IncomingResult.Error("Unexpected FLEX SQ1 ACK without INIT")
    if (session.sessionId != peerWire.sid) {
      return FlexSq1IncomingResult.Error("FLEX SQ1 session ID mismatch")
    }
    if (session.state == FlexSq1HandshakeState.ESTABLISHED) {
      return FlexSq1IncomingResult.HandshakeAckCompleted(session.safetyCode)
    }
    val ctB64 = peerWire.ct ?: return FlexSq1IncomingResult.Error("Missing ML-KEM-1024 ciphertext in ACK")

    val aliceIdPriv = AirMailPrimitives.b64Decode(local.idX25519PrivB64)
    val aliceEphPriv = AirMailPrimitives.b64Decode(session.dhSelfPrivB64)
    val alicePqPriv = AirMailPrimitives.b64Decode(local.pq1PrivB64)
    val bobIdPub = AirMailPrimitives.b64Decode(peerWire.x)
    val bobEphPub = AirMailPrimitives.b64Decode(peerWire.eph)

    var dh1: ByteArray? = null
    var dh2: ByteArray? = null
    var dh3: ByteArray? = null
    var dh4: ByteArray? = null
    var pqSs: ByteArray? = null
    var ikm: ByteArray? = null
    var masterRk: ByteArray? = null
    var headerKey: ByteArray? = null
    var i2rCk: ByteArray? = null
    var r2iCk: ByteArray? = null

    try {
      pqSs = AirMailPqRegistry.tier1Default.decapsulate(alicePqPriv, AirMailPrimitives.b64Decode(ctB64))
      dh1 = AirMailPrimitives.x25519Agree(aliceIdPriv, bobIdPub)
      dh2 = AirMailPrimitives.x25519Agree(aliceEphPriv, bobIdPub)
      dh3 = AirMailPrimitives.x25519Agree(aliceIdPriv, bobEphPub)
      dh4 = AirMailPrimitives.x25519Agree(aliceEphPriv, bobEphPub)

      ikm = concat(dh1, dh2, dh3, dh4, pqSs)
      val sidBytes = session.sessionId.toByteArray(Charsets.UTF_8)
      masterRk = FlexKmac.kmac256(ikm, sidBytes, "FLEX-SQ1-ROOT-V1", 32)
      headerKey = FlexKmac.kmac256(masterRk, sidBytes, "FLEX-SQ1-HDR-MASTER", 32)
      i2rCk = FlexKmac.kmac256(masterRk, sidBytes, "FLEX-SQ1-INIT-I2R", 32)
      r2iCk = FlexKmac.kmac256(masterRk, sidBytes, "FLEX-SQ1-INIT-R2I", 32)

      val safetyCode = computeSafetyCode(
        localEd = local.ed25519PubB64,
        localIdX = local.idX25519PubB64,
        peerEd = peerWire.ed,
        peerIdX = peerWire.x,
        sessionId = session.sessionId
      )

      session.state = FlexSq1HandshakeState.ESTABLISHED
      session.peerEd25519PubB64 = peerWire.ed
      session.peerIdX25519PubB64 = peerWire.x
      session.peerPq1PubB64 = peerWire.pq
      session.headerKeyB64 = AirMailPrimitives.b64Encode(headerKey)
      session.rootKeyB64 = AirMailPrimitives.b64Encode(masterRk)
      session.sendChainKeyB64 = AirMailPrimitives.b64Encode(i2rCk)
      session.recvChainKeyB64 = AirMailPrimitives.b64Encode(r2iCk)
      session.dhRemotePubB64 = peerWire.eph
      session.ratchetEpoch = 0
      session.msgsSincePq = 0
      session.safetyCode = safetyCode

      recordSeenHandshakeSidLocked(chatId, session.sessionId)
      persistLocked()
      publishStatesLocked()
      return FlexSq1IncomingResult.HandshakeAckCompleted(safetyCode)
    } finally {
      FlexMemory.zeroize(aliceIdPriv, aliceEphPriv, alicePqPriv, dh1, dh2, dh3, dh4, pqSs, ikm, masterRk, headerKey, i2rCk, r2iCk)
    }
  }

  private fun encryptMessageLocked(session: FlexSq1Session, plaintext: String): String {
    var pqCtForThisPacket = ByteArray(0)

    if (session.sendChainKeyB64 == null) {
      val remoteDhPub = AirMailPrimitives.b64Decode(session.dhRemotePubB64)
      val newDhSelf = AirMailPrimitives.generateX25519()
      val curRk = AirMailPrimitives.b64Decode(session.rootKeyB64)
      var dhOut: ByteArray? = null
      var pqSs: ByteArray? = null
      var nextRk: ByteArray? = null
      var nextSendCk: ByteArray? = null
      try {
        dhOut = AirMailPrimitives.x25519Agree(newDhSelf.privateKey, remoteDhPub)
        if (session.msgsSincePq >= session.pqRekeyInterval && session.peerPq1PubB64.isNotBlank()) {
          val enc = AirMailPqRegistry.tier1Default.encapsulate(AirMailPrimitives.b64Decode(session.peerPq1PubB64))
          pqCtForThisPacket = enc.ciphertext
          pqSs = enc.sharedSecret
          session.msgsSincePq = 0
        }
        val (rk, ck) = kdfRoot(curRk, dhOut, pqSs)
        nextRk = rk
        nextSendCk = ck

        session.prevSendCount = session.sendCount
        session.sendCount = 0
        session.ratchetEpoch += 1
        session.dhSelfPrivB64 = AirMailPrimitives.b64Encode(newDhSelf.privateKey)
        session.dhSelfPubB64 = AirMailPrimitives.b64Encode(newDhSelf.publicKey)
        session.rootKeyB64 = AirMailPrimitives.b64Encode(nextRk)
        session.sendChainKeyB64 = AirMailPrimitives.b64Encode(nextSendCk)
      } finally {
        FlexMemory.zeroize(newDhSelf.privateKey, curRk, dhOut, pqSs, nextRk, nextSendCk)
      }
    }

    val curSendCk = AirMailPrimitives.b64Decode(session.sendChainKeyB64!!)
    val headerKey = AirMailPrimitives.b64Decode(session.headerKeyB64)
    val dhPubBytes = AirMailPrimitives.b64Decode(session.dhSelfPubB64)
    var nextCk: ByteArray? = null
    var msgKeyMat: ByteArray? = null
    var aesKey: ByteArray? = null
    var chachaKey: ByteArray? = null
    var innerNonce: ByteArray? = null
    var metaMat: ByteArray? = null
    var metaKey: ByteArray? = null
    var ctWhitenKey: ByteArray? = null
    var lenMask: ByteArray? = null

    try {
      val (ck, mkMat) = kdfChain(curSendCk)
      nextCk = ck
      msgKeyMat = mkMat
      session.sendChainKeyB64 = AirMailPrimitives.b64Encode(nextCk)

      val msgNum = session.sendCount
      session.sendCount = msgNum + 1
      session.msgsSincePq += 1

      aesKey = msgKeyMat.copyOfRange(0, 32)
      chachaKey = msgKeyMat.copyOfRange(32, 64)

      val outerNonce = AirMailPrimitives.randomBytes(12)
      innerNonce = FlexKmac.kmac256(aesKey, outerNonce, "FLEX-SQ1-INNER-NONCE", 12)

      val paddedPlain = FlexPadding.pad(
        plaintext = plaintext.toByteArray(Charsets.UTF_8),
        minBucket = 256,
        maxJitter = 31
      )

      val innerAad = "SQ1-IN|${session.sessionId}|${session.dhSelfPubB64}|${session.prevSendCount}|$msgNum"
        .toByteArray(Charsets.UTF_8)
      val aesCt = AirMailPrimitives.aesGcmEncrypt(aesKey, innerNonce, paddedPlain, innerAad)

      val flags = FLAG_PADDED_PADME or (if (pqCtForThisPacket.isNotEmpty()) FLAG_HAS_PQ_CT else 0)
      val outerCtLen = aesCt.size + 16
      val headerPlain = encodePacketHeader(flags, session.prevSendCount, msgNum, pqCtForThisPacket.size, outerCtLen)

      metaMat = FlexKmac.kmac256(headerKey, concat(dhPubBytes, outerNonce), "FLEX-SQ1-PKT-META", 66)
      metaKey = metaMat.copyOfRange(0, 32)
      ctWhitenKey = metaMat.copyOfRange(32, 64)
      lenMask = metaMat.copyOfRange(64, 66)

      val metaAad = concat("SQ1-HDR".toByteArray(Charsets.UTF_8), dhPubBytes, outerNonce)
      val encHeader = AirMailPrimitives.chachaEncrypt(metaKey, outerNonce, headerPlain, metaAad)
      val maskedLen0 = (((encHeader.size ushr 8) and 0xFF) xor (lenMask[0].toInt() and 0xFF)).toByte()
      val maskedLen1 = ((encHeader.size and 0xFF) xor (lenMask[1].toInt() and 0xFF)).toByte()

      val whitenedPqCt = FlexKmac.xorWithKeystream(pqCtForThisPacket, ctWhitenKey, outerNonce, "FLEX-SQ1-PQ-WHITEN")

      val outerAad = concat("SQ1-OUT".toByteArray(Charsets.UTF_8), dhPubBytes, encHeader)
      val outerCt = AirMailPrimitives.chachaEncrypt(chachaKey, outerNonce, aesCt, outerAad)

      val out = ByteArrayOutputStream(32 + 12 + 2 + encHeader.size + whitenedPqCt.size + outerCt.size)
      out.write(dhPubBytes)
      out.write(outerNonce)
      out.write(maskedLen0.toInt() and 0xFF)
      out.write(maskedLen1.toInt() and 0xFF)
      out.write(encHeader)
      out.write(whitenedPqCt)
      out.write(outerCt)
      return MESSAGE_PREFIX + AirMailPrimitives.b64Encode(out.toByteArray())
    } finally {
      FlexMemory.zeroize(curSendCk, headerKey, nextCk, msgKeyMat, aesKey, chachaKey, innerNonce, metaMat, metaKey, ctWhitenKey, lenMask)
    }
  }

  private fun decryptMessageLocked(session: FlexSq1Session, rawWire: String): Pair<String, Boolean> {
    require(rawWire.length <= MAX_SMP_WIRE_CHARS + 2048) { "FLEX SQ1 wire frame exceeds bound" }
    val local = diskState.identity ?: error("Missing local SQ1 identity")
    val blob = AirMailPrimitives.b64Decode(rawWire.removePrefix(MESSAGE_PREFIX).trim())
    require(blob.size >= 32 + 12 + 2 + 16) { "FLEX SQ1 packet too short" }

    val dhPubBytes = blob.copyOfRange(0, 32)
    val dhPubB64 = AirMailPrimitives.b64Encode(dhPubBytes)
    val outerNonce = blob.copyOfRange(32, 44)
    val maskedLen0 = blob[44]
    val maskedLen1 = blob[45]

    val headerKey = AirMailPrimitives.b64Decode(session.headerKeyB64)
    var metaMat: ByteArray? = null
    var metaKey: ByteArray? = null
    var ctWhitenKey: ByteArray? = null
    var lenMask: ByteArray? = null
    var msgKeyMat: ByteArray? = null
    var aesKey: ByteArray? = null
    var chachaKey: ByteArray? = null
    var innerNonce: ByteArray? = null

    try {
      metaMat = FlexKmac.kmac256(headerKey, concat(dhPubBytes, outerNonce), "FLEX-SQ1-PKT-META", 66)
      metaKey = metaMat.copyOfRange(0, 32)
      ctWhitenKey = metaMat.copyOfRange(32, 64)
      lenMask = metaMat.copyOfRange(64, 66)

      val encHdrLen = (((maskedLen0.toInt() xor lenMask[0].toInt()) and 0xFF) shl 8) or
        ((maskedLen1.toInt() xor lenMask[1].toInt()) and 0xFF)
      val hdrStart = 46
      val hdrEnd = hdrStart + encHdrLen
      require(encHdrLen >= 16 && hdrEnd <= blob.size) { "Invalid FLEX SQ1 header length" }

      val encHeader = blob.copyOfRange(hdrStart, hdrEnd)
      val metaAad = concat("SQ1-HDR".toByteArray(Charsets.UTF_8), dhPubBytes, outerNonce)
      val headerPlain = AirMailPrimitives.chachaDecrypt(metaKey, outerNonce, encHeader, metaAad)
      val hdr = decodePacketHeader(headerPlain)

      require(hdr.pn >= 0 && hdr.n >= 0 && hdr.pqCtLen in 0..MAX_PQ_CT_BYTES && hdr.outerCtLen >= 32) {
        "Invalid FLEX SQ1 header values"
      }
      val pqStartL = hdrEnd.toLong()
      val pqEndL = pqStartL + hdr.pqCtLen.toLong()
      val outEndL = pqEndL + hdr.outerCtLen.toLong()
      require(outEndL == blob.size.toLong()) { "FLEX SQ1 frame size mismatch" }

      val pqStart = pqStartL.toInt()
      val pqEnd = pqEndL.toInt()
      val outEnd = outEndL.toInt()

      val whitenedPqCt = blob.copyOfRange(pqStart, pqEnd)
      val rawPqCt = FlexKmac.xorWithKeystream(whitenedPqCt, ctWhitenKey, outerNonce, "FLEX-SQ1-PQ-WHITEN")
      val outerCt = blob.copyOfRange(pqEnd, outEnd)

      val skippedId = "$dhPubB64:${hdr.n}"
      val cachedKeyB64 = session.skippedKeys.remove(skippedId)
      val wasPqRekeyed = rawPqCt.isNotEmpty()

      if (cachedKeyB64 != null) {
        msgKeyMat = AirMailPrimitives.b64Decode(cachedKeyB64)
      } else {
        if (dhPubB64 != session.dhRemotePubB64) {
          skipMessageKeysLocked(session, hdr.pn)
          val myDhPriv = AirMailPrimitives.b64Decode(session.dhSelfPrivB64)
          val curRk = AirMailPrimitives.b64Decode(session.rootKeyB64)
          var dhOut: ByteArray? = null
          var myPqPriv: ByteArray? = null
          var pqSs: ByteArray? = null
          var nextRk: ByteArray? = null
          var nextRecvCk: ByteArray? = null
          try {
            dhOut = AirMailPrimitives.x25519Agree(myDhPriv, dhPubBytes)
            if (rawPqCt.isNotEmpty()) {
              myPqPriv = AirMailPrimitives.b64Decode(local.pq1PrivB64)
              pqSs = AirMailPqRegistry.tier1Default.decapsulate(myPqPriv, rawPqCt)
              session.msgsSincePq = 0
            }
            val (rk, ck) = kdfRoot(curRk, dhOut, pqSs)
            nextRk = rk
            nextRecvCk = ck
            session.rootKeyB64 = AirMailPrimitives.b64Encode(nextRk)
            session.recvChainKeyB64 = AirMailPrimitives.b64Encode(nextRecvCk)
            session.dhRemotePubB64 = dhPubB64
            session.recvCount = 0
            session.ratchetEpoch += 1
            session.sendChainKeyB64 = null
          } finally {
            FlexMemory.zeroize(myDhPriv, curRk, dhOut, myPqPriv, pqSs, nextRk, nextRecvCk)
          }
        } else if (!session.isInitiator && session.ratchetEpoch == 0) {
          session.sendChainKeyB64 = null
        }

        skipMessageKeysLocked(session, hdr.n)
        val curRecvCk = AirMailPrimitives.b64Decode(
          session.recvChainKeyB64 ?: error("Missing FLEX SQ1 receiving chain key")
        )
        var nextRecvCk: ByteArray? = null
        try {
          val (ck, mkMat) = kdfChain(curRecvCk)
          nextRecvCk = ck
          msgKeyMat = mkMat
          session.recvChainKeyB64 = AirMailPrimitives.b64Encode(nextRecvCk)
          session.recvCount += 1
          session.msgsSincePq += 1
        } finally {
          FlexMemory.zeroize(curRecvCk, nextRecvCk)
        }
      }

      aesKey = msgKeyMat!!.copyOfRange(0, 32)
      chachaKey = msgKeyMat.copyOfRange(32, 64)
      innerNonce = FlexKmac.kmac256(aesKey, outerNonce, "FLEX-SQ1-INNER-NONCE", 12)

      val outerAad = concat("SQ1-OUT".toByteArray(Charsets.UTF_8), dhPubBytes, encHeader)
      val aesCt = AirMailPrimitives.chachaDecrypt(chachaKey, outerNonce, outerCt, outerAad)

      val innerAad = "SQ1-IN|${session.sessionId}|$dhPubB64|${hdr.pn}|${hdr.n}".toByteArray(Charsets.UTF_8)
      val paddedPlain = AirMailPrimitives.aesGcmDecrypt(aesKey, innerNonce, aesCt, innerAad)

      val rawPlain = if ((hdr.flags and FLAG_PADDED_PADME) != 0) FlexPadding.unpad(paddedPlain) else paddedPlain
      return String(rawPlain, Charsets.UTF_8) to wasPqRekeyed
    } finally {
      FlexMemory.zeroize(headerKey, metaMat, metaKey, ctWhitenKey, lenMask, msgKeyMat, aesKey, chachaKey, innerNonce)
    }
  }

  private fun skipMessageKeysLocked(session: FlexSq1Session, until: Int) {
    val ckB64 = session.recvChainKeyB64 ?: return
    if (until <= session.recvCount) return
    val delta = until - session.recvCount
    require(delta <= MAX_SKIP_PER_MSG) { "Too many skipped FLEX SQ1 messages ($delta)" }

    var ck = AirMailPrimitives.b64Decode(ckB64)
    try {
      while (session.recvCount < until) {
        val (nextCk, mkMat) = kdfChain(ck)
        FlexMemory.zeroize(ck)
        ck = nextCk
        if (session.skippedKeys.size >= MAX_SKIPPED_KEYS) {
          val oldest = session.skippedKeys.keys.firstOrNull()
          if (oldest != null) session.skippedKeys.remove(oldest)
        }
        session.skippedKeys["${session.dhRemotePubB64}:${session.recvCount}"] = AirMailPrimitives.b64Encode(mkMat)
        FlexMemory.zeroize(mkMat)
        session.recvCount += 1
      }
      session.recvChainKeyB64 = AirMailPrimitives.b64Encode(ck)
    } finally {
      FlexMemory.zeroize(ck)
    }
  }

  private fun kdfRoot(rootKey: ByteArray, dhOut: ByteArray, pqSs: ByteArray?): Pair<ByteArray, ByteArray> {
    val ikm = if (pqSs != null) concat(dhOut, pqSs) else dhOut
    val tag = if (pqSs != null) "FLEX-SQ1-RK-PQ" else "FLEX-SQ1-RK-DH"
    val out = FlexKmac.kmac256(ikm, rootKey, tag, 64)
    try {
      return out.copyOfRange(0, 32) to out.copyOfRange(32, 64)
    } finally {
      if (ikm !== dhOut) FlexMemory.zeroize(ikm)
      FlexMemory.zeroize(out)
    }
  }

  private fun kdfChain(chainKey: ByteArray): Pair<ByteArray, ByteArray> {
    val nextCk = FlexKmac.kmac256(chainKey, byteArrayOf(0x02), "FLEX-SQ1-CK", 32)
    val msgKeyMat = FlexKmac.kmac256(chainKey, byteArrayOf(0x01), "FLEX-SQ1-MK", 64)
    return nextCk to msgKeyMat
  }

  private data class DecodedPktHeader(
    val flags: Int,
    val pn: Int,
    val n: Int,
    val pqCtLen: Int,
    val outerCtLen: Int
  )

  private fun encodePacketHeader(flags: Int, pn: Int, n: Int, pqCtLen: Int, outerCtLen: Int): ByteArray {
    val buf = ByteBuffer.allocate(1 + 1 + 4 + 4 + 4 + 4)
    buf.put(HDR_VERSION)
    buf.put((flags and 0xFF).toByte())
    buf.putInt(pn)
    buf.putInt(n)
    buf.putInt(pqCtLen)
    buf.putInt(outerCtLen)
    return buf.array()
  }

  private fun decodePacketHeader(bytes: ByteArray): DecodedPktHeader {
    require(bytes.size == 18) { "Invalid FLEX SQ1 packet header size" }
    val buf = ByteBuffer.wrap(bytes)
    val ver = buf.get()
    require(ver == HDR_VERSION) { "Unsupported FLEX SQ1 header version $ver" }
    return DecodedPktHeader(
      flags = buf.get().toInt() and 0xFF,
      pn = buf.int,
      n = buf.int,
      pqCtLen = buf.int,
      outerCtLen = buf.int
    )
  }

  private fun buildHandshakeTranscript(
    stage: Int,
    sid: String,
    idXPub: String,
    ephPub: String,
    pqPub: String,
    pqCt: String
  ): ByteArray =
    "FLEX-SQ1-HS-V1|$stage|$sid|$idXPub|$ephPub|$pqPub|$pqCt".toByteArray(Charsets.UTF_8)

  private fun computeSafetyCode(
    localEd: String,
    localIdX: String,
    peerEd: String,
    peerIdX: String,
    sessionId: String
  ): String {
    val a = "$localEd:$localIdX"
    val b = "$peerEd:$peerIdX"
    val ordered = if (a <= b) "$a|$b" else "$b|$a"
    val hash = AirMailPrimitives.sha256("flex-sq1-safety-v1|$ordered|$sessionId".toByteArray(Charsets.UTF_8))
    return hash.take(12).joinToString("") { "%02X".format(it) }.chunked(4).joinToString(" ")
  }

  private fun wireHash(wireText: String): String =
    AirMailPrimitives.b64Encode(AirMailPrimitives.sha256(wireText.toByteArray(Charsets.UTF_8)))

  private fun scopedCacheKey(chatId: String, wireText: String): String =
    "$chatId|${wireHash(wireText)}"

  private fun cachePlaintextLocked(chatId: String, wireText: String, plaintext: String) {
    if (diskState.plaintextCache.size >= MAX_CACHE_ENTRIES) {
      val oldest = diskState.plaintextCache.keys.firstOrNull()
      if (oldest != null) {
        diskState.plaintextCache.remove(oldest)
        val oldHash = oldest.substringAfter('|', oldest)
        uiPlaintextIndex.remove(oldHash)
      }
    }
    val h = wireHash(wireText)
    diskState.plaintextCache["$chatId|$h"] = plaintext
    uiPlaintextIndex[h] = plaintext
  }

  private fun rebuildUiPlaintextIndexLocked() {
    uiPlaintextIndex.clear()
    for ((k, v) in diskState.plaintextCache) {
      val h = k.substringAfter('|', k)
      uiPlaintextIndex[h] = v
    }
  }

  private fun buildUiStateLocked(chatId: String): FlexSq1ChatUiState {
    val mode = diskState.modesByChat[chatId] ?: FlexSmpCipherMode.OFF
    val s = diskState.sessionsByChat[chatId]
    return FlexSq1ChatUiState(
      mode = mode,
      handshakeState = s?.state ?: FlexSq1HandshakeState.NONE,
      safetyCode = s?.safetyCode.orEmpty(),
      pqRekeyInterval = s?.pqRekeyInterval ?: 16
    )
  }

  private fun publishStatesLocked() {
    val allIds = (diskState.modesByChat.keys + diskState.sessionsByChat.keys).distinct()
    _chatStatesFlow.value = allIds.associateWith { buildUiStateLocked(it) }
  }

  private fun persistLocked() {
    runCatching {
      AirMailLocalStateCrypto.writeStateText(
        target = stateFile(),
        purpose = "flex_sq1_state.json",
        plaintextJson = json.encodeToString(diskState)
      )
    }
  }


  private fun concat(vararg arrays: ByteArray): ByteArray {
    val total = arrays.sumOf { it.size }
    val out = ByteArray(total)
    var pos = 0
    for (arr in arrays) {
      System.arraycopy(arr, 0, out, pos, arr.size)
      pos += arr.size
    }
    return out
  }
}
