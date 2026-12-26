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
  const val DHT_SECRET_SIZE = 32

   data class NodeIdentity(
    val x25519Pub: ByteArray,
    val x25519Priv: ByteArray,
    val ed25519Pub: ByteArray,
    val ed25519Priv: ByteArray
  ) {
    /**
     * Формат v2 (без .onion, ~139 символов) или v3 (со встроенным .onion v3 адресом, ~225 символов).
     */
    fun exportOneTimeInvite(oneTimeDhtSecret: ByteArray, onionAddress: String? = null): String {
      require(oneTimeDhtSecret.size == DHT_SECRET_SIZE)
      val cleanOnion = onionAddress?.trim()?.lowercase()?.takeIf { it.endsWith(".onion") && it.length <= 80 }
      val rawBytes = if (cleanOnion == null) {
        ByteBuffer.allocate(1 + X25519_KEY_SIZE + ED25519_KEY_SIZE + DHT_SECRET_SIZE)
          .put(2.toByte())
          .put(x25519Pub)
          .put(ed25519Pub)
          .put(oneTimeDhtSecret)
          .array()
      } else {
        val onionBytes = cleanOnion.toByteArray(Charsets.US_ASCII)
        ByteBuffer.allocate(1 + X25519_KEY_SIZE + ED25519_KEY_SIZE + DHT_SECRET_SIZE + 1 + onionBytes.size)
          .put(3.toByte())
          .put(x25519Pub)
          .put(ed25519Pub)
          .put(oneTimeDhtSecret)
          .put(onionBytes.size.toByte())
          .put(onionBytes)
          .array()
      }
      val encoded = String(UrlBase64.encode(rawBytes), Charsets.US_ASCII).trimEnd('.')
      return "$AIR_URI_SCHEME$encoded"
    }
  }

  data class AirInvite(
    val x25519Pub: ByteArray,
    val ed25519Pub: ByteArray,
    val dhtSecret: ByteArray,
    val onionAddress: String? = null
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

  fun generateOneTimeSecret(): ByteArray = randomBytes(DHT_SECRET_SIZE)

  fun parseInvite(inviteUri: String): AirInvite {
    val trimmed = inviteUri.trim()
    require(isAirMessageUri(trimmed)) { "Not an Air Message link" }
    val clean = trimmed.substring(AIR_URI_SCHEME.length).trim()
    val padCount = (4 - clean.length % 4) % 4
    val raw = UrlBase64.decode(clean + ".".repeat(padCount))
    val baseLen = 1 + X25519_KEY_SIZE + ED25519_KEY_SIZE + DHT_SECRET_SIZE
    require(raw.size >= baseLen && (raw[0] == 2.toByte() || raw[0] == 3.toByte())) {
      "Invalid Air Message link format"
    }
    val buf = ByteBuffer.wrap(raw, 1, raw.size - 1)
    val x = ByteArray(X25519_KEY_SIZE).also { buf.get(it) }
    val ed = ByteArray(ED25519_KEY_SIZE).also { buf.get(it) }
    val sec = ByteArray(DHT_SECRET_SIZE).also { buf.get(it) }
    val onion = if (raw[0] == 3.toByte() && buf.remaining() >= 2) {
      val onionLen = buf.get().toInt() and 0xFF
      if (onionLen in 16..80 && buf.remaining() >= onionLen) {
        ByteArray(onionLen).also { buf.get(it) }.toString(Charsets.US_ASCII)
      } else null
    } else null
    return AirInvite(x, ed, sec, onion)
  }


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

  fun buildHelloTag(dhtSecret: ByteArray, sessionId: Int, bEphXPub: ByteArray): ByteArray {
    val body = ByteBuffer.allocate(4 + X25519_KEY_SIZE).putInt(sessionId).put(bEphXPub).array()
    return hmacSha256(dhtSecret, body).copyOf(16)
  }

  fun verifyHelloTag(dhtSecret: ByteArray, sessionId: Int, bEphXPub: ByteArray, tag: ByteArray): Boolean {
    if (tag.size != 16) return false
    return MessageDigest.isEqual(buildHelloTag(dhtSecret, sessionId, bEphXPub), tag)
  }

  fun offerTranscript(
    sessionId: Int,
    bEphXPub: ByteArray,
    aEphXPub: ByteArray,
    aKemPub: ByteArray
  ): ByteArray {
    val prefix = "airmsg-pq-v2".toByteArray(Charsets.US_ASCII)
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
    dhtSecret: ByteArray
  ): ByteArray {
    val md = MessageDigest.getInstance("SHA-256")
    md.update("AMSS-v1:transcript".toByteArray(Charsets.US_ASCII))
    md.update(ByteBuffer.allocate(4).putInt(sessionId).array())
    md.update(bEphXPub)
    md.update(aEphXPub)
    md.update(aKemPub)
    md.update(kemCt)
    md.update(dhtSecret)
    return md.digest()
  }

  fun buildFinishTag(dhtSecret: ByteArray, sessionId: Int, kemCt: ByteArray): ByteArray {
    val body = ByteBuffer.allocate(4 + kemCt.size).putInt(sessionId).put(kemCt).array()
    return hmacSha256(dhtSecret, body).copyOf(16)
  }

  fun verifyFinishTag(dhtSecret: ByteArray, sessionId: Int, kemCt: ByteArray, tag: ByteArray): Boolean {
    if (tag.size != 16) return false
    return MessageDigest.isEqual(buildFinishTag(dhtSecret, sessionId, kemCt), tag)
  }

  data class EncapsulationResult(val kemCt: ByteArray, val session: PqeSession)

  fun completeInitiatorHandshake(
    sessionId: Int,
    peer: AirInvite,
    bEphX: EphemeralX25519,
    aEphXPub: ByteArray,
    aKemPub: ByteArray
  ): EncapsulationResult {
    val peerKemPub = MLKEMPublicKeyParameters(MLKEMParameters.ml_kem_768, aKemPub)
    val kemRes = MLKEMGenerator(rng).generateEncapsulated(peerKemPub)
    val pqSecret = kemRes.secret
    val kemCt = kemRes.encapsulation

    val xEph = x25519Agree(bEphX.priv, aEphXPub)
    val xStatic = x25519Agree(bEphX.priv, peer.x25519Pub)

    val salt = ByteBuffer.allocate(4 + X25519_KEY_SIZE * 2)
      .putInt(sessionId)
      .put(bEphX.pub)
      .put(aEphXPub)
      .array()
    val ikm = pqSecret + xEph + xStatic + peer.dhtSecret
    val txKey = hkdf(ikm, salt, "airmsg-i2r-v2".toByteArray(), 32)
    val rxKey = hkdf(ikm, salt, "airmsg-r2i-v2".toByteArray(), 32)
    val transcriptHash = computeTranscriptHash(sessionId, bEphX.pub, aEphXPub, aKemPub, kemCt, peer.dhtSecret)

    pqSecret.fill(0)
    xEph.fill(0)
    xStatic.fill(0)
    ikm.fill(0)

    return EncapsulationResult(kemCt, PqeSession(sessionId, txKey, rxKey, transcriptHash))
  }

  fun completeResponderHandshake(
    sessionId: Int,
    self: NodeIdentity,
    dhtSecret: ByteArray,
    bEphXPub: ByteArray,
    aEphX: EphemeralX25519,
    aKemPub: ByteArray,
    aKemPriv: ByteArray,
    kemCt: ByteArray
  ): PqeSession {
    val pqSecret = MLKEMExtractor(
      MLKEMPrivateKeyParameters(MLKEMParameters.ml_kem_768, aKemPriv)
    ).extractSecret(kemCt)
    val xEph = x25519Agree(aEphX.priv, bEphXPub)
    val xStatic = x25519Agree(self.x25519Priv, bEphXPub)

    val salt = ByteBuffer.allocate(4 + X25519_KEY_SIZE * 2)
      .putInt(sessionId)
      .put(bEphXPub)
      .put(aEphX.pub)
      .array()
    val ikm = pqSecret + xEph + xStatic + dhtSecret
    val rxKey = hkdf(ikm, salt, "airmsg-i2r-v2".toByteArray(), 32)
    val txKey = hkdf(ikm, salt, "airmsg-r2i-v2".toByteArray(), 32)
    val transcriptHash = computeTranscriptHash(sessionId, bEphXPub, aEphX.pub, aKemPub, kemCt, dhtSecret)

    pqSecret.fill(0)
    xEph.fill(0)
    xStatic.fill(0)
    ikm.fill(0)

    return PqeSession(sessionId, txKey, rxKey, transcriptHash)
  }

  private fun x25519Agree(priv: ByteArray, pub: ByteArray): ByteArray {
    val out = ByteArray(32)
    X25519Agreement().apply {
      init(X25519PrivateKeyParameters(priv, 0))
      calculateAgreement(X25519PublicKeyParameters(pub, 0), out, 0)
    }
    return out
  }

  fun deriveHourlySalt(dhtSecret: ByteArray, epochHour: Long): ByteArray {
    val info = ByteBuffer.allocate(8).putLong(epochHour).array()
    return hmacSha256(dhtSecret, "bep44-salt".toByteArray() + info).copyOf(16)
  }

  fun deriveRendezvousEd25519(dhtSecret: ByteArray): Pair<ByteArray, ByteArray> {
    val seed = hkdf(dhtSecret, "airmsg-rv-salt".toByteArray(), "airmsg-rv-ed25519-v2".toByteArray(), 32)
    val priv = Ed25519PrivateKeyParameters(seed, 0)
    val pub = priv.generatePublicKey()
    return pub.encoded to priv.encoded
  }

  fun encryptBeacon(dhtSecret: ByteArray, salt: ByteArray, plain: ByteArray): ByteArray {
    val key = hkdf(dhtSecret, salt, "airmsg-beacon-v2".toByteArray(), 32)
    val nonce = ByteArray(12).also { rng.nextBytes(it) }
    val ct = aeadEncrypt(key, nonce, plain, salt)
    return nonce + ct
  }

  fun decryptBeacon(dhtSecret: ByteArray, salt: ByteArray, encrypted: ByteArray): ByteArray? {
    if (encrypted.size < 12 + 16) return null
    val key = hkdf(dhtSecret, salt, "airmsg-beacon-v2".toByteArray(), 32)
    val nonce = encrypted.copyOfRange(0, 12)
    val ct = encrypted.copyOfRange(12, encrypted.size)
    return aeadDecrypt(key, nonce, ct, salt)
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
    cipher.doFinal(out, len)
    return out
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

  fun sha1(vararg chunks: ByteArray): ByteArray {
    val md = MessageDigest.getInstance("SHA-1")
    chunks.forEach { md.update(it) }
    return md.digest()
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

  fun encryptFrame(aad: ByteArray, plaintext: ByteArray): ByteArray {
    val seq = txCounter.getAndIncrement()
    val nonce = ByteBuffer.allocate(12).putInt(0).putLong(seq).array()
    val ct = FlexPqeCrypto.aeadEncrypt(txKey, nonce, plaintext, aad)
    return ByteBuffer.allocate(8 + ct.size).putLong(seq).put(ct).array()
  }

  @Synchronized
  fun decryptFrame(aad: ByteArray, frame: ByteArray): ByteArray? {
    if (frame.size < 8 + 16) return null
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
}
