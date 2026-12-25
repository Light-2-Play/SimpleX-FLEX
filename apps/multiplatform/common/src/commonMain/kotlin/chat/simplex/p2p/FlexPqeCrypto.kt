package chat.simplex.p2p

import org.bouncycastle.crypto.agreement.X25519Agreement
import org.bouncycastle.crypto.digests.SHA256Digest
import org.bouncycastle.crypto.generators.Ed25519KeyPairGenerator
import org.bouncycastle.crypto.generators.HKDFBytesGenerator
import org.bouncycastle.crypto.generators.MLKEMKeyPairGenerator
import org.bouncycastle.crypto.generators.X25519KeyPairGenerator
import org.bouncycastle.crypto.kems.MLKEMExtractor
import org.bouncycastle.crypto.kems.MLKEMGenerator
import org.bouncycastle.crypto.macs.HMac
import org.bouncycastle.crypto.modes.ChaCha20Poly1305
import org.bouncycastle.crypto.params.*
import org.bouncycastle.crypto.signers.Ed25519Signer
import org.bouncycastle.util.encoders.UrlBase64
import java.nio.ByteBuffer
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.concurrent.atomic.AtomicLong

object FlexPqeCrypto {
  private val rng = SecureRandom()

  const val MLKEM_PUB_SIZE = 1184
  const val MLKEM_CT_SIZE = 1088
  const val X25519_KEY_SIZE = 32
  const val ED25519_KEY_SIZE = 32
  const val DHT_SECRET_SIZE = 32

  data class NodeIdentity(
    val mlKemPub: ByteArray,
    val mlKemPriv: ByteArray,
    val x25519Pub: ByteArray,
    val x25519Priv: ByteArray,
    val ed25519Pub: ByteArray,
    val ed25519Priv: ByteArray,
    val dhtSecret: ByteArray
  ) {
    fun exportInvite(): String {
      val buf = ByteBuffer.allocate(1 + MLKEM_PUB_SIZE + X25519_KEY_SIZE + ED25519_KEY_SIZE + DHT_SECRET_SIZE)
      buf.put(1.toByte()) // protocol version
      buf.put(mlKemPub)
      buf.put(x25519Pub)
      buf.put(ed25519Pub)
      buf.put(dhtSecret)
      val encoded = String(UrlBase64.encode(buf.array()), Charsets.US_ASCII).trimEnd('.')
      return "flexp2p://$encoded"
    }
  }

  fun deriveRendezvousEd25519(dhtSecret: ByteArray): Pair<ByteArray, ByteArray> {
    val seed = hkdf(dhtSecret, "flex-rv-salt".toByteArray(), "flex-rv-ed25519-v1".toByteArray(), 32)
    val priv = Ed25519PrivateKeyParameters(seed, 0)
    val pub = priv.generatePublicKey()
    return pub.encoded to priv.encoded
  }

  
  data class PeerInvite(
    val mlKemPub: ByteArray,
    val x25519Pub: ByteArray,
    val ed25519Pub: ByteArray,
    val dhtSecret: ByteArray
  )

  fun generateIdentity(): NodeIdentity {
    val kemGen = MLKEMKeyPairGenerator().apply {
      init(MLKEMKeyGenerationParameters(rng, MLKEMParameters.ml_kem_768))
    }
    val kemKp = kemGen.generateKeyPair()
    val mlKemPub = (kemKp.public as MLKEMPublicKeyParameters).encoded
    val mlKemPriv = (kemKp.private as MLKEMPrivateKeyParameters).encoded

    val xGen = X25519KeyPairGenerator().apply { init(X25519KeyGenerationParameters(rng)) }
    val xKp = xGen.generateKeyPair()
    val xPub = (xKp.public as X25519PublicKeyParameters).encoded
    val xPriv = (xKp.private as X25519PrivateKeyParameters).encoded

    val edGen = Ed25519KeyPairGenerator().apply { init(Ed25519KeyGenerationParameters(rng)) }
    val edKp = edGen.generateKeyPair()
    val edPub = (edKp.public as Ed25519PublicKeyParameters).encoded
    val edPriv = (edKp.private as Ed25519PrivateKeyParameters).encoded

    val secret = ByteArray(DHT_SECRET_SIZE).also { rng.nextBytes(it) }
    return NodeIdentity(mlKemPub, mlKemPriv, xPub, xPriv, edPub, edPriv, secret)
  }

  fun parseInvite(inviteUri: String): PeerInvite {
    val clean = inviteUri.trim().removePrefix("flexp2p://")
    val padCount = (4 - clean.length % 4) % 4
    val raw = UrlBase64.decode(clean + ".".repeat(padCount))
    val expected = 1 + MLKEM_PUB_SIZE + X25519_KEY_SIZE + ED25519_KEY_SIZE + DHT_SECRET_SIZE
    require(raw.size == expected && raw[0] == 1.toByte()) {
      "Invalid invite format (length=${raw.size}, expected=$expected)"
    }
    val buf = ByteBuffer.wrap(raw, 1, raw.size - 1)
    val kem = ByteArray(MLKEM_PUB_SIZE).also { buf.get(it) }
    val x = ByteArray(X25519_KEY_SIZE).also { buf.get(it) }
    val ed = ByteArray(ED25519_KEY_SIZE).also { buf.get(it) }
    val sec = ByteArray(DHT_SECRET_SIZE).also { buf.get(it) }
    return PeerInvite(kem, x, ed, sec)
  }

  // --- Hybrid handshake (ML-KEM-768 + X25519) ---

  data class HandshakeInitResult(
    val packetPayload: ByteArray, // 4B sessionId + 32B ephX25519 + 1088B mlKemCt + 16B authTag = 1140B
    val session: PqeSession
  )

  fun initiateHandshake(peer: PeerInvite, sessionId: Int): HandshakeInitResult {
    // 1. Post-quantum encapsulation (ML-KEM-768)
    val peerKemPub = MLKEMPublicKeyParameters(MLKEMParameters.ml_kem_768, peer.mlKemPub)
    val kemRes = MLKEMGenerator(rng).generateEncapsulated(peerKemPub)
    val pqSecret = kemRes.secret          // 32 bytes
    val kemCt = kemRes.encapsulation      // 1088 bytes

    // 2. Classical ephemeral X25519
    val ephGen = X25519KeyPairGenerator().apply { init(X25519KeyGenerationParameters(rng)) }
    val ephKp = ephGen.generateKeyPair()
    val ephPriv = ephKp.private as X25519PrivateKeyParameters
    val ephPub = (ephKp.public as X25519PublicKeyParameters).encoded

    val xSecret = ByteArray(32)
    X25519Agreement().apply {
      init(ephPriv)
      calculateAgreement(X25519PublicKeyParameters(peer.x25519Pub, 0), xSecret, 0)
    }

    // 3. Pre-authentication tag (16B HMAC) to reject unauthenticated UDP traffic cheaply
    val body = ByteBuffer.allocate(4 + X25519_KEY_SIZE + MLKEM_CT_SIZE)
      .putInt(sessionId)
      .put(ephPub)
      .put(kemCt)
      .array()
    val authTag = hmacSha256(peer.dhtSecret, body).copyOf(16)
    val payload = body + authTag

    // 4. Derive directional session keys via HKDF-SHA256
    val ikm = pqSecret + xSecret + peer.dhtSecret
    val salt = body.copyOf(36)
    val txKey = hkdf(ikm, salt, "flex-p2p-i2r-v1".toByteArray(), 32)
    val rxKey = hkdf(ikm, salt, "flex-p2p-r2i-v1".toByteArray(), 32)

    pqSecret.fill(0)
    xSecret.fill(0)
    ikm.fill(0)

    return HandshakeInitResult(payload, PqeSession(sessionId, txKey, rxKey))
  }

  fun acceptHandshake(self: NodeIdentity, payload: ByteArray): PqeSession? {
    if (payload.size != 4 + X25519_KEY_SIZE + MLKEM_CT_SIZE + 16) return null
    val bodyLen = payload.size - 16
    val body = payload.copyOfRange(0, bodyLen)
    val tag = payload.copyOfRange(bodyLen, payload.size)

    val expectedTag = hmacSha256(self.dhtSecret, body).copyOf(16)
    if (!MessageDigest.isEqual(tag, expectedTag)) return null

    val buf = ByteBuffer.wrap(body)
    val sessionId = buf.int
    val ephPub = ByteArray(X25519_KEY_SIZE).also { buf.get(it) }
    val kemCt = ByteArray(MLKEM_CT_SIZE).also { buf.get(it) }

    val selfKemPriv = MLKEMPrivateKeyParameters(MLKEMParameters.ml_kem_768, self.mlKemPriv)
    val pqSecret = MLKEMExtractor(selfKemPriv).extractSecret(kemCt)

    val xSecret = ByteArray(32)
    X25519Agreement().apply {
      init(X25519PrivateKeyParameters(self.x25519Priv, 0))
      calculateAgreement(X25519PublicKeyParameters(ephPub, 0), xSecret, 0)
    }

    val ikm = pqSecret + xSecret + self.dhtSecret
    val salt = body.copyOf(36)
    val rxKey = hkdf(ikm, salt, "flex-p2p-i2r-v1".toByteArray(), 32)
    val txKey = hkdf(ikm, salt, "flex-p2p-r2i-v1".toByteArray(), 32)

    pqSecret.fill(0)
    xSecret.fill(0)
    ikm.fill(0)

    return PqeSession(sessionId, txKey, rxKey)
  }

  // --- BEP 44: time-rotated salt, beacon encryption, and Ed25519 signing ---

  fun deriveHourlySalt(dhtSecret: ByteArray, epochHour: Long): ByteArray {
    val info = ByteBuffer.allocate(8).putLong(epochHour).array()
    return hmacSha256(dhtSecret, "bep44-salt".toByteArray() + info).copyOf(16)
  }

  fun encryptBeacon(dhtSecret: ByteArray, salt: ByteArray, plain: ByteArray): ByteArray {
    val key = hkdf(dhtSecret, salt, "flex-beacon-v1".toByteArray(), 32)
    val nonce = ByteArray(12).also { rng.nextBytes(it) }
    val ct = aeadEncrypt(key, nonce, plain, salt)
    return nonce + ct
  }

  fun decryptBeacon(dhtSecret: ByteArray, salt: ByteArray, encrypted: ByteArray): ByteArray? {
    if (encrypted.size < 12 + 16) return null
    val key = hkdf(dhtSecret, salt, "flex-beacon-v1".toByteArray(), 32)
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
    if (sig.size != 64) return false
    val verifier = Ed25519Signer()
    verifier.init(false, Ed25519PublicKeyParameters(pubKey, 0))
    verifier.update(message, 0, message.size)
    return verifier.verifySignature(sig)
  }

  // --- Core cryptographic primitives ---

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

/**
 * Encrypted session with 64-packet sliding-window replay protection.
 */
class PqeSession(
  val sessionId: Int,
  private val txKey: ByteArray,
  private val rxKey: ByteArray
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
