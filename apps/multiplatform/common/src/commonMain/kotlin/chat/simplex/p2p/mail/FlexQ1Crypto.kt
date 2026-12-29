package chat.simplex.p2p.mail

import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import org.bouncycastle.crypto.macs.KMAC
import org.bouncycastle.crypto.params.KeyParameter
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.util.Arrays

/**
 * Policy controlling FLEX Q1 / SQ1 metadata obfuscation and padding behavior.
 */
data class FlexQ1Policy(
  val minPaddingBucketBytes: Int = 512,
  val maxRandomJitterBytes: Int = 63,
  val quantizeWireTimestampSec: Int = 0, // e.g. 60 to round wire timestamps to 1-min buckets
  val rotateBlindTagPerEnvelope: Boolean = true
)

/**
 * Detailed unseal result exposing whether the outer layer used the initial v2 PSK fallback
 * instead of the peer's full Tier-2 PQ KEM public key.
 */
data class FlexQ1UnsealResult(
  val inner: AirMailInnerPacket,
  val usedPskFallback: Boolean
)

/**
 * Explicit RAM hygiene utility for wiping temporary secret buffers immediately after use.
 */
object FlexMemory {
  fun zeroize(vararg buffers: ByteArray?) {
    for (buf in buffers) {
      if (buf != null) Arrays.fill(buf, 0.toByte())
    }
  }
}

/**
 * SHA-3 / Keccak KMAC256 primitive (NIST SP 800-185) for domain-separated Dual-PRF key derivation
 * and uniform byte-stream whitening of metadata & PQ ciphertexts.
 */
object FlexKmac {
  fun kmac256(
    key: ByteArray,
    data: ByteArray,
    customization: String,
    outLen: Int
  ): ByteArray {
    require(outLen > 0) { "KMAC output length must be positive" }
    val kmac = KMAC(256, customization.toByteArray(Charsets.UTF_8))
    kmac.init(KeyParameter(key))
    kmac.update(data, 0, data.size)
    val out = ByteArray(outLen)
    kmac.doFinal(out, 0, outLen)
    return out
  }

  fun xorWithKeystream(
    input: ByteArray,
    key: ByteArray,
    nonce: ByteArray,
    customization: String
  ): ByteArray {
    if (input.isEmpty()) return ByteArray(0)
    val stream = kmac256(key, nonce, customization, input.size)
    val out = ByteArray(input.size)
    try {
      for (i in input.indices) {
        out[i] = (input[i].toInt() xor stream[i].toInt()).toByte()
      }
      return out
    } finally {
      FlexMemory.zeroize(stream)
    }
  }
}

/**
 * PADMÉ length-hiding padding + minimum floor bucket + random tail jitter.
 * Ensures control frames (RECEIPT, REACT, EDIT, DELETE) and short texts have indistinguishable wire sizes.
 */
object FlexPadding {
  private const val HEADER_BYTES = 4

  fun computePadmeSize(length: Int): Int {
    if (length <= 1) return 1
    val e = 31 - Integer.numberOfLeadingZeros(length)
    val s = if (e > 0) (31 - Integer.numberOfLeadingZeros(e)) + 1 else 1
    val lastBits = e - s
    if (lastBits <= 0) return length
    val bitMask = (1 shl lastBits) - 1
    return (length + bitMask) and bitMask.inv()
  }

  fun pad(
    plaintext: ByteArray,
    minBucket: Int = 512,
    maxJitter: Int = 63
  ): ByteArray {
    val contentLen = HEADER_BYTES + plaintext.size
    val padmeLen = maxOf(minBucket, computePadmeSize(contentLen))
    val jitter = if (maxJitter > 0) {
      (AirMailPrimitives.randomBytes(1)[0].toInt() and 0xFF) % (maxJitter + 1)
    } else 0
    val totalLen = padmeLen + jitter

    val out = AirMailPrimitives.randomBytes(totalLen)
    out[0] = ((plaintext.size ushr 24) and 0xFF).toByte()
    out[1] = ((plaintext.size ushr 16) and 0xFF).toByte()
    out[2] = ((plaintext.size ushr 8) and 0xFF).toByte()
    out[3] = (plaintext.size and 0xFF).toByte()
    System.arraycopy(plaintext, 0, out, HEADER_BYTES, plaintext.size)
    return out
  }

  fun unpad(padded: ByteArray): ByteArray {
    require(padded.size >= HEADER_BYTES) { "Invalid FLEX padded block" }
    val realLen = ((padded[0].toInt() and 0xFF) shl 24) or
      ((padded[1].toInt() and 0xFF) shl 16) or
      ((padded[2].toInt() and 0xFF) shl 8) or
      (padded[3].toInt() and 0xFF)
    require(realLen in 0..(padded.size - HEADER_BYTES)) { "Corrupted FLEX padding length ($realLen)" }
    return padded.copyOfRange(HEADER_BYTES, HEADER_BYTES + realLen)
  }
}

/**
 * FLEX Q1: Two-Tier Post-Quantum Engine with Zero-Cleartext Binary Metadata Masking,
 * PADMÉ length hiding, KMAC256 Dual-PRF combiner, and explicit memory zeroization.
 */
object FlexQ1Engine {
  const val PROTOCOL_ID = "FLEX-Q1"
  const val ENVELOPE_VERSION = 3

  private const val META_VERSION: Byte = 1
  private const val ALGO_HQC_256: Byte = 0x01
  private const val ALGO_FRODO_1344: Byte = 0x02
  private const val ALGO_ML_KEM_768: Byte = 0x03
  private const val ALGO_ML_KEM_1024: Byte = 0x04
  private const val ALGO_PSK_V2: Byte = 0x05
  // Reserved for Phase 2: FLEX SQ1 (Semi-Quantum for 16 KB SMP Relays)
  const val ALGO_SQ1_RATCHET: Byte = 0x10

  private const val FLAG_HAS_INVITE_ID: Int = 0x01
  private const val FLAG_PADDED_PADME: Int = 0x02
  private const val MAX_PQ2_CT_BYTES = 256 * 1024

  @Volatile
  var defaultPolicy: FlexQ1Policy = FlexQ1Policy()

  private val wireJson = Json {
    ignoreUnknownKeys = true
    encodeDefaults = true
  }

  /**
   * Generates an unlinkable per-envelope random 10-hex routing tag so mail relays cannot
   * correlate messages belonging to the same session.
   */
  fun generateEphemeralBlindTag(): String =
    AirMailPrimitives.randomBytes(5).joinToString("") { "%02x".format(it) }

  /**
   * Seals an [AirMailInnerPacket] into a FLEX Q1 opaque binary payload wrapped inside
   * a backward-compatible [AirMailOuterEnvelope] (v = 3) for AirMailTransport / AirMailStealth.
   */
  fun sealEnvelope(
    session: AirMailRatchetSession,
    inner: AirMailInnerPacket,
    policy: FlexQ1Policy = defaultPolicy
  ): AirMailOuterEnvelope {
    val peerOuterPub = AirMailPrimitives.b64Decode(session.peerOuterX25519PubB64)
    val peerPq2Pub = if (session.peerPq2PubB64.isNotBlank()) AirMailPrimitives.b64Decode(session.peerPq2PubB64) else null
    val inviteSecret = if (session.inviteSecretB64.isNotBlank()) AirMailPrimitives.b64Decode(session.inviteSecretB64) else null
    try {
      val binary = sealToBinary(
        peerOuterX25519Pub = peerOuterPub,
        peerPq2Algo = session.peerPq2Algo,
        peerPq2Pub = peerPq2Pub,
        inviteId = session.inviteId.takeIf { it.isNotBlank() },
        inviteSecret = inviteSecret,
        inner = inner,
        policy = policy
      )
      val wireTag = if (policy.rotateBlindTagPerEnvelope) generateEphemeralBlindTag() else session.blindTag
      return AirMailOuterEnvelope(
        v = ENVELOPE_VERSION,
        blindTag = wireTag,
        pq2Algo = PROTOCOL_ID,
        pq2CtB64 = "",
        outerEphPubB64 = "",
        outerNonceB64 = "",
        sealedInnerB64 = AirMailPrimitives.b64Encode(binary)
      )
    } finally {
      FlexMemory.zeroize(inviteSecret)
    }
  }

  /**
   * Unseals a FLEX Q1 [AirMailOuterEnvelope] (v = 3) and reports whether PSK fallback was used.
   */
  fun unsealEnvelopeDetailed(
    local: AirMailLocalIdentity,
    envelope: AirMailOuterEnvelope,
    pendingInviteLookup: (inviteId: String) -> AirMailPendingInvite?
  ): FlexQ1UnsealResult {
    val binary = AirMailPrimitives.b64Decode(envelope.sealedInnerB64)
    return unsealFromBinaryDetailed(local, binary, pendingInviteLookup)
  }

  /**
   * Backward-compatible convenience wrapper returning only [AirMailInnerPacket].
   */
  fun unsealEnvelope(
    local: AirMailLocalIdentity,
    envelope: AirMailOuterEnvelope,
    pendingInviteLookup: (inviteId: String) -> AirMailPendingInvite?
  ): AirMailInnerPacket = unsealEnvelopeDetailed(local, envelope, pendingInviteLookup).inner

  fun sealToBinary(
    peerOuterX25519Pub: ByteArray,
    peerPq2Algo: String,
    peerPq2Pub: ByteArray?,
    inviteId: String?,
    inviteSecret: ByteArray?,
    inner: AirMailInnerPacket,
    policy: FlexQ1Policy = defaultPolicy
  ): ByteArray {
    val eph = AirMailPrimitives.generateX25519()
    var dhSs: ByteArray? = null
    var pq2Ss: ByteArray? = null
    var metaKeyMaterial: ByteArray? = null
    var metaKey: ByteArray? = null
    var lenMask: ByteArray? = null
    var ctWhitenKey: ByteArray? = null
    var outerKey: ByteArray? = null
    var outerNonce2: ByteArray? = null

    try {
      dhSs = AirMailPrimitives.x25519Agree(eph.privateKey, peerOuterX25519Pub)
      val outerNonce = AirMailPrimitives.randomBytes(12)

      // Determine Tier-2 PQ KEM or PSK-V2 fallback
      val algoCode: Byte
      val rawPq2Ct: ByteArray
      val metaInviteId: String
      if (peerPq2Pub != null && peerPq2Pub.isNotEmpty()) {
        val pq2 = AirMailPqRegistry.resolveById(peerPq2Algo)
        val enc = pq2.encapsulate(peerPq2Pub)
        algoCode = algoNameToCode(pq2.algorithmId)
        rawPq2Ct = enc.ciphertext
        pq2Ss = enc.sharedSecret
        metaInviteId = ""
      } else {
        require(!inviteId.isNullOrBlank() && inviteSecret != null && inviteSecret.size >= 32) {
          "FLEX Q1 requires either peer PQ2 public key or v2 inviteSecret"
        }
        algoCode = ALGO_PSK_V2
        rawPq2Ct = ByteArray(0)
        pq2Ss = inviteSecret.copyOf()
        metaInviteId = inviteId
      }

      // Optional wire timestamp quantization inside encrypted inner packet
      val normalizedInner = if (policy.quantizeWireTimestampSec > 0) {
        val qMs = policy.quantizeWireTimestampSec * 1000L
        inner.copy(sentAtMs = (inner.sentAtMs / qMs) * qMs)
      } else inner

      val rawInnerBytes = wireJson.encodeToString(normalizedInner).toByteArray(Charsets.UTF_8)
      val paddedInner = FlexPadding.pad(
        plaintext = rawInnerBytes,
        minBucket = policy.minPaddingBucketBytes,
        maxJitter = policy.maxRandomJitterBytes
      )

      // Derive metadata encryption & whitening keys from DH(eph, peerOuter)
      metaKeyMaterial = FlexKmac.kmac256(
        key = dhSs,
        data = concat(eph.publicKey, outerNonce),
        customization = "FLEX-Q1-META-DERIVE",
        outLen = 66
      )
      metaKey = metaKeyMaterial.copyOfRange(0, 32)
      ctWhitenKey = metaKeyMaterial.copyOfRange(32, 64)
      lenMask = metaKeyMaterial.copyOfRange(64, 66)

      val flags = FLAG_PADDED_PADME or (if (metaInviteId.isNotEmpty()) FLAG_HAS_INVITE_ID else 0)
      val innerCtLen = paddedInner.size + 16 // ChaCha20-Poly1305 16-byte tag
      val metaHeaderBytes = encodeMetaHeader(
        algoCode = algoCode,
        flags = flags,
        inviteId = metaInviteId,
        pq2CtLen = rawPq2Ct.size,
        innerCtLen = innerCtLen
      )

      val metaAad = concat("FLEX-Q1-META".toByteArray(Charsets.UTF_8), eph.publicKey, outerNonce)
      val encMeta = AirMailPrimitives.chachaEncrypt(metaKey, outerNonce, metaHeaderBytes, metaAad)
      require(encMeta.size <= 0xFFFF) { "FLEX Q1 metadata header overflow" }

      val maskedLen0 = (((encMeta.size ushr 8) and 0xFF) xor (lenMask[0].toInt() and 0xFF)).toByte()
      val maskedLen1 = ((encMeta.size and 0xFF) xor (lenMask[1].toInt() and 0xFF)).toByte()

      val whitenedPq2Ct = FlexKmac.xorWithKeystream(
        input = rawPq2Ct,
        key = ctWhitenKey,
        nonce = outerNonce,
        customization = "FLEX-Q1-CT-WHITEN"
      )

      // Dual-PRF KMAC256 combiner binding classical DH + Tier-2 PQ + encrypted metadata header
      val combinedIkm = concat(dhSs, pq2Ss)
      val outerKeyData = concat(eph.publicKey, outerNonce, encMeta)
      try {
        outerKey = FlexKmac.kmac256(
          key = combinedIkm,
          data = outerKeyData,
          customization = "FLEX-Q1-OUTER-KEY",
          outLen = 32
        )
      } finally {
        FlexMemory.zeroize(combinedIkm)
      }

      outerNonce2 = FlexKmac.kmac256(
        key = outerKey,
        data = outerNonce,
        customization = "FLEX-Q1-OUTER-NONCE",
        outLen = 12
      )

      val outerAad = concat("FLEX-Q1-INNER".toByteArray(Charsets.UTF_8), eph.publicKey, encMeta)
      val sealedInner = AirMailPrimitives.chachaEncrypt(outerKey, outerNonce2, paddedInner, outerAad)

      val out = ByteArrayOutputStream(32 + 12 + 2 + encMeta.size + whitenedPq2Ct.size + sealedInner.size)
      out.write(eph.publicKey)
      out.write(outerNonce)
      out.write(maskedLen0.toInt() and 0xFF)
      out.write(maskedLen1.toInt() and 0xFF)
      out.write(encMeta)
      out.write(whitenedPq2Ct)
      out.write(sealedInner)
      return out.toByteArray()
    } finally {
      FlexMemory.zeroize(
        eph.privateKey, dhSs, pq2Ss, metaKeyMaterial, metaKey, lenMask, ctWhitenKey, outerKey, outerNonce2
      )
    }
  }

  fun unsealFromBinaryDetailed(
    local: AirMailLocalIdentity,
    blob: ByteArray,
    pendingInviteLookup: (inviteId: String) -> AirMailPendingInvite?
  ): FlexQ1UnsealResult {
    require(blob.size >= 32 + 12 + 2 + 16) { "FLEX Q1 packet too short" }

    val ephPub = blob.copyOfRange(0, 32)
    val outerNonce = blob.copyOfRange(32, 44)
    val maskedLen0 = blob[44]
    val maskedLen1 = blob[45]

    val myOuterPriv = AirMailPrimitives.b64Decode(local.outerX25519PrivB64)
    var dhSs: ByteArray? = null
    var pq2Ss: ByteArray? = null
    var metaKeyMaterial: ByteArray? = null
    var metaKey: ByteArray? = null
    var ctWhitenKey: ByteArray? = null
    var lenMask: ByteArray? = null
    var outerKey: ByteArray? = null
    var outerNonce2: ByteArray? = null
    var myPq2Priv: ByteArray? = null

    try {
      dhSs = AirMailPrimitives.x25519Agree(myOuterPriv, ephPub)
      metaKeyMaterial = FlexKmac.kmac256(
        key = dhSs,
        data = concat(ephPub, outerNonce),
        customization = "FLEX-Q1-META-DERIVE",
        outLen = 66
      )
      metaKey = metaKeyMaterial.copyOfRange(0, 32)
      ctWhitenKey = metaKeyMaterial.copyOfRange(32, 64)
      lenMask = metaKeyMaterial.copyOfRange(64, 66)

      val encMetaLen = (((maskedLen0.toInt() xor lenMask[0].toInt()) and 0xFF) shl 8) or
        ((maskedLen1.toInt() xor lenMask[1].toInt()) and 0xFF)
      val metaStart = 46
      val metaEnd = metaStart + encMetaLen
      require(encMetaLen >= 16 && metaEnd <= blob.size) { "Invalid FLEX Q1 metadata length" }

      val encMeta = blob.copyOfRange(metaStart, metaEnd)
      val metaAad = concat("FLEX-Q1-META".toByteArray(Charsets.UTF_8), ephPub, outerNonce)
      val metaPlain = AirMailPrimitives.chachaDecrypt(metaKey, outerNonce, encMeta, metaAad)
      val meta = decodeMetaHeader(metaPlain)

      require(meta.pq2CtLen in 0..MAX_PQ2_CT_BYTES && meta.innerCtLen >= 16) {
        "Invalid FLEX Q1 section lengths (pq2=${meta.pq2CtLen}, inner=${meta.innerCtLen})"
      }
      val ctStartL = metaEnd.toLong()
      val ctEndL = ctStartL + meta.pq2CtLen.toLong()
      val innerEndL = ctEndL + meta.innerCtLen.toLong()
      require(innerEndL == blob.size.toLong()) { "FLEX Q1 frame length mismatch" }

      val ctStart = ctStartL.toInt()
      val ctEnd = ctEndL.toInt()
      val innerEnd = innerEndL.toInt()

      val whitenedPq2Ct = blob.copyOfRange(ctStart, ctEnd)
      val rawPq2Ct = FlexKmac.xorWithKeystream(
        input = whitenedPq2Ct,
        key = ctWhitenKey,
        nonce = outerNonce,
        customization = "FLEX-Q1-CT-WHITEN"
      )

      val usedPskFallback = meta.algoCode == ALGO_PSK_V2
      pq2Ss = if (usedPskFallback) {
        require(meta.pq2CtLen == 0 && meta.inviteId.isNotBlank()) { "Invalid FLEX Q1 PSK-V2 metadata" }
        val inv = pendingInviteLookup(meta.inviteId)
          ?: error("Unknown or expired FLEX Q1 invite (${meta.inviteId})")
        AirMailPrimitives.b64Decode(inv.inviteSecretB64)
      } else {
        val algoName = codeToAlgoName(meta.algoCode)
        require(algoName.equals(local.pq2Algo, ignoreCase = true)) {
          "FLEX Q1 PQ2 algorithm mismatch (got $algoName, expected ${local.pq2Algo})"
        }
        require(rawPq2Ct.isNotEmpty()) { "Empty PQ2 ciphertext" }
        myPq2Priv = AirMailPrimitives.b64Decode(local.pq2PrivB64)
        AirMailPqRegistry.resolveById(algoName).decapsulate(myPq2Priv, rawPq2Ct)
      }

      val combinedIkm = concat(dhSs, pq2Ss)
      val outerKeyData = concat(ephPub, outerNonce, encMeta)
      try {
        outerKey = FlexKmac.kmac256(
          key = combinedIkm,
          data = outerKeyData,
          customization = "FLEX-Q1-OUTER-KEY",
          outLen = 32
        )
      } finally {
        FlexMemory.zeroize(combinedIkm)
      }

      outerNonce2 = FlexKmac.kmac256(
        key = outerKey,
        data = outerNonce,
        customization = "FLEX-Q1-OUTER-NONCE",
        outLen = 12
      )

      val sealedInner = blob.copyOfRange(ctEnd, innerEnd)
      val outerAad = concat("FLEX-Q1-INNER".toByteArray(Charsets.UTF_8), ephPub, encMeta)
      val decryptedInner = AirMailPrimitives.chachaDecrypt(outerKey, outerNonce2, sealedInner, outerAad)

      val rawJsonBytes = if ((meta.flags and FLAG_PADDED_PADME) != 0) {
        FlexPadding.unpad(decryptedInner)
      } else {
        decryptedInner
      }

      val packet = wireJson.decodeFromString(AirMailInnerPacket.serializer(), String(rawJsonBytes, Charsets.UTF_8))
      return FlexQ1UnsealResult(inner = packet, usedPskFallback = usedPskFallback)
    } finally {
      FlexMemory.zeroize(
        myOuterPriv, myPq2Priv, dhSs, pq2Ss, metaKeyMaterial, metaKey, ctWhitenKey, lenMask, outerKey, outerNonce2
      )
    }
  }

  fun unsealFromBinary(
    local: AirMailLocalIdentity,
    blob: ByteArray,
    pendingInviteLookup: (inviteId: String) -> AirMailPendingInvite?
  ): AirMailInnerPacket = unsealFromBinaryDetailed(local, blob, pendingInviteLookup).inner

  private data class DecodedMeta(
    val algoCode: Byte,
    val flags: Int,
    val inviteId: String,
    val pq2CtLen: Int,
    val innerCtLen: Int
  )

  private fun encodeMetaHeader(
    algoCode: Byte,
    flags: Int,
    inviteId: String,
    pq2CtLen: Int,
    innerCtLen: Int
  ): ByteArray {
    val invBytes = inviteId.toByteArray(Charsets.UTF_8)
    require(invBytes.size <= 0xFFFF) { "inviteId too long" }
    val buf = ByteBuffer.allocate(1 + 1 + 1 + 2 + invBytes.size + 4 + 4)
    buf.put(META_VERSION)
    buf.put(algoCode)
    buf.put((flags and 0xFF).toByte())
    buf.putShort(invBytes.size.toShort())
    buf.put(invBytes)
    buf.putInt(pq2CtLen)
    buf.putInt(innerCtLen)
    return buf.array()
  }

  private fun decodeMetaHeader(bytes: ByteArray): DecodedMeta {
    require(bytes.size >= 13) { "FLEX Q1 metadata header too short" }
    val buf = ByteBuffer.wrap(bytes)
    val ver = buf.get()
    require(ver == META_VERSION) { "Unsupported FLEX Q1 metadata version: $ver" }
    val algoCode = buf.get()
    val flags = buf.get().toInt() and 0xFF
    val invLen = buf.short.toInt() and 0xFFFF
    require(buf.remaining() >= invLen + 8) { "Truncated FLEX Q1 metadata header" }
    val invBytes = ByteArray(invLen)
    buf.get(invBytes)
    val pq2CtLen = buf.int
    val innerCtLen = buf.int
    return DecodedMeta(
      algoCode = algoCode,
      flags = flags,
      inviteId = String(invBytes, Charsets.UTF_8),
      pq2CtLen = pq2CtLen,
      innerCtLen = innerCtLen
    )
  }

  private fun algoNameToCode(algoName: String): Byte = when (algoName.uppercase().trim()) {
    "HQC-256" -> ALGO_HQC_256
    "FRODO-1344-SHAKE" -> ALGO_FRODO_1344
    "ML-KEM-768" -> ALGO_ML_KEM_768
    "ML-KEM-1024" -> ALGO_ML_KEM_1024
    AirMailCryptoEngine.OUTER_ALGO_PSK_V2 -> ALGO_PSK_V2
    else -> error("Unsupported FLEX Q1 algorithm: $algoName")
  }

  private fun codeToAlgoName(code: Byte): String = when (code) {
    ALGO_HQC_256 -> "HQC-256"
    ALGO_FRODO_1344 -> "FRODO-1344-SHAKE"
    ALGO_ML_KEM_768 -> "ML-KEM-768"
    ALGO_ML_KEM_1024 -> "ML-KEM-1024"
    ALGO_PSK_V2 -> AirMailCryptoEngine.OUTER_ALGO_PSK_V2
    else -> error("Unknown FLEX Q1 algorithm code: $code")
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
