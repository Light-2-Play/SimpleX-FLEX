package chat.simplex.p2p

import org.bouncycastle.crypto.agreement.X25519Agreement
import org.bouncycastle.crypto.digests.SHA256Digest
import org.bouncycastle.crypto.generators.Ed25519KeyPairGenerator
import org.bouncycastle.crypto.generators.HKDFBytesGenerator
import org.bouncycastle.crypto.generators.X25519KeyPairGenerator
import org.bouncycastle.crypto.macs.HMac
import org.bouncycastle.crypto.modes.ChaCha20Poly1305
import org.bouncycastle.crypto.params.*
import org.bouncycastle.crypto.signers.Ed25519Signer
import org.bouncycastle.pqc.crypto.mlkem.*
import org.bouncycastle.util.encoders.UrlBase64
import java.nio.ByteBuffer
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.concurrent.atomic.AtomicLong

object FlexPqeCrypto {
  private val rng = SecureRandom()

  const val AIR_URI_SCHEME = "airmsg://"
  const val MLKEM_PUB_SIZE = 1184
  const val MLKEM_CT_SIZE = 1088
  const val X25519_KEY_SIZE = 32
  const val ED25519_KEY_SIZE = 32
  const val CHANNEL_SECRET_SIZE = 32

  data class NodeIdentity(
    val x25519Pub: ByteArray,
    val x25519Priv: ByteArray,
    val ed25519Pub: ByteArray,
    val ed25519Priv: ByteArray
  ) {
    /**
     * Одноразовая ссылка AirMessage v3 со встроенным .onion v3 адресом хоста.
     */
    fun exportOneTimeInvite(channelSecret: ByteArray, onionAddress: String): String {
      require(channelSecret.size == CHANNEL_SECRET_SIZE)
      val cleanOnion = onionAddress.trim().lowercase()
      require(cleanOnion.endsWith(".onion") && cleanOnion.length in 22..80) {
        "Invalid Onion v3 address: $onionAddress"
      }
      val onionBytes = cleanOnion.toByteArray(Charsets.US_ASCII)
      val buf = ByteBuffer.allocate(
        1 + X25519_KEY_SIZE + ED25519_KEY_SIZE + CHANNEL_SECRET_SIZE + 1 + onionBytes.size
      )
      buf.put(3.toByte())
      buf.put(x25519Pub)
      buf.put(ed25519Pub)
      buf.put(channelSecret)
      buf.put(onionBytes.size.toByte())
      buf.put(onionBytes)
      val encoded = String(UrlBase64.encode(buf.array()), Charsets.US_ASCII).trimEnd('.')
      return "$AIR_URI_SCHEME$encoded"
    }
  }

  data class AirInvite(
    val x25519Pub: ByteArray,
    val ed25519Pub: ByteArray,
    val channelSecret: ByteArray,
    val onionAddress: String
  )

  fun isAirMessageUri(text: String): Boolean =
    text.trim().startsWith(AIR_URI_SCHEME, ignoreCase = true)

  fun generateIdentity(): NodeIdentity {
    val xGen = X25519KeyPairGenerator().apply { init(X25519KeyGenerationParameters(rng)) }
    val xKp = xGen.generateKeyPair()
    val xPub = (xKp.public as X25519PublicKeyParameters).encoded
    val xPriv = (xKp.private as X25519PrivateKeyParameters).encoded

    val edGen = Ed25519KeyPairGenerator().apply { init(Ed25519KeyGenerationParameters(rng)) }
    val edKp = edGen.generateKeyPair()
    val edPub = (edKp.public as Ed25519PublicKeyParameters).encoded
    val edPriv = (edKp.private as Ed25519PrivateKeyParameters).encoded

    return NodeIdentity(xPub, xPriv, edPub, edPriv)
  }

  fun generateOneTimeSecret(): ByteArray = randomBytes(CHANNEL_SECRET_SIZE)

  fun parseInvite(inviteUri: String): AirInvite {
    val trimmed = inviteUri.trim()
    require(isAirMessageUri(trimmed)) { "Not an AirMessage link" }
    val clean = trimmed.substring(AIR_URI_SCHEME.length).trim()
    val padCount = (4 - clean.length % 4) % 4
    val raw = UrlBase64.decode(clean + ".".repeat(padCount))
    val baseLen = 1 + X25519_KEY_SIZE + ED25519_KEY_SIZE + CHANNEL_SECRET_SIZE
    require(raw.size > baseLen + 2 && raw[0] == 3.toByte()) {
      "Legacy or invalid link: generate a new Onion v3 AirMessage invite"
    }
    val buf = ByteBuffer.wrap(raw, 1, raw.size - 1)
    val x = ByteArray(X25519_KEY_SIZE).also { buf.get(it) }
    val ed = ByteArray(ED25519_KEY_SIZE).also { buf.get(it) }
    val sec = ByteArray(CHANNEL_SECRET_SIZE).also { buf.get(it) }
    val onionLen = buf.get().toInt() and 0xFF
    require(onionLen in 22..80 && buf.remaining() >= onionLen) {
      "Invalid Onion v3 address inside invite"
    }
    val onion = ByteArray(onionLen).also { buf.get(it) }.toString(Charsets.US_ASCII)
    require(onion.endsWith(".onion")) { "Not a valid .onion address" }
    return AirInvite(x, ed, sec, onion)
  }

  // --- Ephemeral hybrid PQE handshake (ML-KEM-768 + X25519 + Ed25519) ---

  data class EphemeralX25519(val pub: ByteArray, val priv: ByteArray)
  data class EphemeralMlKem(val pub: ByteArray, val priv: ByteArray)

  fun generateEphemeralX25519(): EphemeralX25519 {
    val gen = X25519KeyPairGenerator().apply { init(X25519KeyGenerationParameters(rng)) }
    val kp = gen.generateKeyPair()
    return EphemeralX25519(
      pub = (kp.public as X25519PublicKeyParameters).encoded,
      priv = (kp.private as X25519PrivateKeyParameters).encoded
    )
  }

  fun generateEphemeralMlKem(): EphemeralMlKem {
    val gen = MLKEMKeyPairGenerator().apply {
      init(MLKEMKeyGenerationParameters(rng, MLKEMParameters.ml_kem_768))
    }
    val kp = gen.generateKeyPair()
    return EphemeralMlKem(
      pub = (kp.public as MLKEMPublicKeyParameters).encoded,
      priv = (kp.private as MLKEMPrivateKeyParameters).encoded
    )
  }

  fun buildHelloTag(channelSecret: ByteArray, sessionId: Int, bEphXPub: ByteArray): ByteArray {
    val body = ByteBuffer.allocate(4 + X25519_KEY_SIZE).putInt(sessionId).put(bEphXPub).array()
    return hmacSha256(channelSecret, body).copyOf(16)
  }

  fun verifyHelloTag(channelSecret: ByteArray, sessionId: Int, bEphXPub: ByteArray, tag: ByteArray): Boolean {
    if (tag.size != 16) return false
    return MessageDigest.isEqual(buildHelloTag(channelSecret, sessionId, bEphXPub), tag)
  }

  fun offerTranscript(
    sessionId: Int,
    bEphXPub: ByteArray,
    aEphXPub: ByteArray,
    aKemPub: ByteArray
  ): ByteArray {
    val prefix = "airmsg-pq-onion-v3".toByteArray(Charsets.US_ASCII)
    return ByteBuffer.allocate(prefix.size + 4 + X25519_KEY_SIZE + X25519_KEY_SIZE + MLKEM_PUB_SIZE)
      .put(prefix)
      .putInt(sessionId)
      .put(bEphXPub)
      .put(aEphXPub)
      .put(aKemPub)
      .array()
  }

  fun computeTranscriptHash(
    sessionId: Int,
    bEphXPub: ByteArray,
    aEphXPub: ByteArray,
    aKemPub: ByteArray,
    kemCt: ByteArray,
    channelSecret: ByteArray,
    hostX25519Pub: ByteArray? = null,
    hostEd25519Pub: ByteArray? = null
  ): ByteArray {
    val md = MessageDigest.getInstance("SHA-256")
    md.update("AMSS-v2:transcript".toByteArray(Charsets.US_ASCII))
    md.update(ByteBuffer.allocate(4).putInt(sessionId).array())
    md.update(bEphXPub)
    md.update(aEphXPub)
    md.update(aKemPub)
    md.update(kemCt)
    if (hostX25519Pub != null) md.update(hostX25519Pub)
    if (hostEd25519Pub != null) md.update(hostEd25519Pub)
    md.update(channelSecret)
    return md.digest()
  }

  fun buildFinishTag(channelSecret: ByteArray, sessionId: Int, kemCt: ByteArray): ByteArray {
    val body = ByteBuffer.allocate(4 + kemCt.size).putInt(sessionId).put(kemCt).array()
    return hmacSha256(channelSecret, body).copyOf(16)
  }

  fun verifyFinishTag(channelSecret: ByteArray, sessionId: Int, kemCt: ByteArray, tag: ByteArray): Boolean {
    if (tag.size != 16) return false
    return MessageDigest.isEqual(buildFinishTag(channelSecret, sessionId, kemCt), tag)
  }

  data class EncapsulationResult(val kemCt: ByteArray, val session: PqeSession)

  fun completeInitiatorHandshake(
    sessionId: Int,
    peer: AirInvite,
    bEphX: EphemeralX25519,
    aEphXPub: ByteArray,
    aKemPub: ByteArray
  ): EncapsulationResult {
    require(aEphXPub.size == X25519_KEY_SIZE) { "Invalid responder X25519 key length" }
    require(aKemPub.size == MLKEM_PUB_SIZE) { "Invalid ML-KEM-768 public key length" }

    val peerKemPub = MLKEMPublicKeyParameters(MLKEMParameters.ml_kem_768, aKemPub)
    val kemRes = MLKEMGenerator(rng).generateEncapsulated(peerKemPub)
    val pqSecret = kemRes.secret
    val kemCt = kemRes.encapsulation

    var xEph: ByteArray? = null
    var xStatic: ByteArray? = null
    var ikm: ByteArray? = null

    try {
      xEph = x25519Agree(bEphX.priv, aEphXPub)
      xStatic = x25519Agree(bEphX.priv, peer.x25519Pub)

      val transcriptHash = computeTranscriptHash(
        sessionId = sessionId,
        bEphXPub = bEphX.pub,
        aEphXPub = aEphXPub,
        aKemPub = aKemPub,
        kemCt = kemCt,
        channelSecret = peer.channelSecret,
        hostX25519Pub = peer.x25519Pub,
        hostEd25519Pub = peer.ed25519Pub
      )
      ikm = pqSecret + xEph + xStatic + peer.channelSecret
      val txKey = hkdf(ikm, transcriptHash, "airmsg-i2r-v3".toByteArray(), 32)
      val rxKey = hkdf(ikm, transcriptHash, "airmsg-r2i-v3".toByteArray(), 32)

      return EncapsulationResult(kemCt, PqeSession(sessionId, txKey, rxKey, transcriptHash))
    } finally {
      pqSecret.fill(0)
      xEph?.fill(0)
      xStatic?.fill(0)
      ikm?.fill(0)
    }
  }

  fun completeResponderHandshake(
    sessionId: Int,
    self: NodeIdentity,
    channelSecret: ByteArray,
    bEphXPub: ByteArray,
    aEphX: EphemeralX25519,
    aKemPub: ByteArray,
    aKemPriv: ByteArray,
    kemCt: ByteArray
  ): PqeSession {
    require(bEphXPub.size == X25519_KEY_SIZE) { "Invalid initiator X25519 key length" }
    require(aKemPub.size == MLKEM_PUB_SIZE) { "Invalid ML-KEM-768 public key length" }
    require(kemCt.size == MLKEM_CT_SIZE) { "Invalid ML-KEM-768 ciphertext length" }

    val pqSecret = MLKEMExtractor(
      MLKEMPrivateKeyParameters(MLKEMParameters.ml_kem_768, aKemPriv)
    ).extractSecret(kemCt)
    var xEph: ByteArray? = null
    var xStatic: ByteArray? = null
    var ikm: ByteArray? = null

    try {
      xEph = x25519Agree(aEphX.priv, bEphXPub)
      xStatic = x25519Agree(self.x25519Priv, bEphXPub)

      val transcriptHash = computeTranscriptHash(
        sessionId = sessionId,
        bEphXPub = bEphXPub,
        aEphXPub = aEphX.pub,
        aKemPub = aKemPub,
        kemCt = kemCt,
        channelSecret = channelSecret,
        hostX25519Pub = self.x25519Pub,
        hostEd25519Pub = self.ed25519Pub
      )
      ikm = pqSecret + xEph + xStatic + channelSecret
      val rxKey = hkdf(ikm, transcriptHash, "airmsg-i2r-v3".toByteArray(), 32)
      val txKey = hkdf(ikm, transcriptHash, "airmsg-r2i-v3".toByteArray(), 32)

      return PqeSession(sessionId, txKey, rxKey, transcriptHash)
    } finally {
      pqSecret.fill(0)
      xEph?.fill(0)
      xStatic?.fill(0)
      ikm?.fill(0)
    }
  }

  private fun x25519Agree(priv: ByteArray, pub: ByteArray): ByteArray {
    require(priv.size == X25519_KEY_SIZE && pub.size == X25519_KEY_SIZE) {
      "X25519 keys must be 32 bytes"
    }
    val out = ByteArray(32)
    X25519Agreement().apply {
      init(X25519PrivateKeyParameters(priv, 0))
      calculateAgreement(X25519PublicKeyParameters(pub, 0), out, 0)
    }
    var acc = 0
    for (b in out) acc = acc or (b.toInt() and 0xFF)
    check(acc != 0) { "Invalid X25519 low-order public key" }
    return out
  }

  fun ed25519Sign(privKey: ByteArray, message: ByteArray): ByteArray {
    val signer = Ed25519Signer()
    signer.init(true, Ed25519PrivateKeyParameters(privKey, 0))
    signer.update(message, 0, message.size)
    return signer.generateSignature()
  }

  fun ed25519Verify(pubKey: ByteArray, message: ByteArray, sig: ByteArray): Boolean {
    if (sig.size != 64 || pubKey.size != 32) return false
    val verifier = Ed25519Signer()
    verifier.init(false, Ed25519PublicKeyParameters(pubKey, 0))
    verifier.update(message, 0, message.size)
    return verifier.verifySignature(sig)
  }

  fun aeadEncrypt(key: ByteArray, nonce12: ByteArray, plain: ByteArray, aad: ByteArray): ByteArray {
    val cipher = ChaCha20Poly1305()
    cipher.init(true, AEADParameters(KeyParameter(key), 128, nonce12, aad))
    val out = ByteArray(cipher.getOutputSize(plain.size))
    val len = cipher.processBytes(plain, 0, plain.size, out, 0)
    val finalLen = cipher.doFinal(out, len)
    return out.copyOf(len + finalLen)
  }

  fun aeadDecrypt(key: ByteArray, nonce12: ByteArray, ct: ByteArray, aad: ByteArray): ByteArray? = runCatching {
    val cipher = ChaCha20Poly1305()
    cipher.init(false, AEADParameters(KeyParameter(key), 128, nonce12, aad))
    val out = ByteArray(cipher.getOutputSize(ct.size))
    val len = cipher.processBytes(ct, 0, ct.size, out, 0)
    val finalLen = cipher.doFinal(out, len)
    out.copyOf(len + finalLen)
  }.getOrNull()

  fun hkdf(ikm: ByteArray, salt: ByteArray, info: ByteArray, outLen: Int): ByteArray {
    val gen = HKDFBytesGenerator(SHA256Digest())
    gen.init(HKDFParameters(ikm, salt, info))
    return ByteArray(outLen).also { gen.generateBytes(it, 0, outLen) }
  }

  fun hmacSha256(key: ByteArray, data: ByteArray): ByteArray {
    val mac = HMac(SHA256Digest())
    mac.init(KeyParameter(key))
    mac.update(data, 0, data.size)
    return ByteArray(mac.macSize).also { mac.doFinal(it, 0) }
  }

  fun randomBytes(size: Int): ByteArray = ByteArray(size).also { rng.nextBytes(it) }
}

class PqeSession(
  val sessionId: Int,
  private val txKey: ByteArray,
  private val rxKey: ByteArray,
  val transcriptHash: ByteArray
) {
  private val txCounter = AtomicLong(1L)
  private var maxRxSeq = 0L
  private var replayMask = 0L
  @Volatile private var closed = false

  @Synchronized
  fun encryptFrame(aad: ByteArray, plaintext: ByteArray): ByteArray {
    check(!closed) { "PqeSession is closed" }
    val seq = txCounter.getAndIncrement()
    check(seq > 0L && seq < Long.MAX_VALUE - 16L) { "PqeSession nonce space exhausted; rekey required" }
    val nonce = ByteBuffer.allocate(12).putInt(0).putLong(seq).array()
    val ct = FlexPqeCrypto.aeadEncrypt(txKey, nonce, plaintext, aad)
    return ByteBuffer.allocate(8 + ct.size).putLong(seq).put(ct).array()
  }

  @Synchronized
  fun decryptFrame(aad: ByteArray, frame: ByteArray): ByteArray? {
    if (closed || frame.size < 8 + 16) return null
    val seq = ByteBuffer.wrap(frame, 0, 8).long
    if (seq <= 0L) return null

    if (seq <= maxRxSeq) {
      val diff = maxRxSeq - seq
      if (diff >= 64L || ((replayMask ushr diff.toInt()) and 1L) != 0L) return null
    }

    val nonce = ByteBuffer.allocate(12).putInt(0).putLong(seq).array()
    val ct = frame.copyOfRange(8, frame.size)
    val plain = FlexPqeCrypto.aeadDecrypt(rxKey, nonce, ct, aad) ?: return null

    if (seq > maxRxSeq) {
      val shift = seq - maxRxSeq
      replayMask = if (shift >= 64L) 1L else (replayMask shl shift.toInt()) or 1L
      maxRxSeq = seq
    } else {
      val diff = (maxRxSeq - seq).toInt()
      replayMask = replayMask or (1L shl diff)
    }
    return plain
  }

  @Synchronized
  fun close() {
    if (closed) return
    closed = true
    txKey.fill(0)
    rxKey.fill(0)
  }
}
