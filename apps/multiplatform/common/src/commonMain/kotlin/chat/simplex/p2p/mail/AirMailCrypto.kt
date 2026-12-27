package chat.simplex.p2p.mail

import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.math.BigInteger
import java.security.KeyFactory
import java.security.KeyPairGenerator
import java.security.MessageDigest
import java.security.PrivateKey
import java.security.PublicKey
import java.security.SecureRandom
import java.security.spec.PKCS8EncodedKeySpec
import java.security.spec.X509EncodedKeySpec
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.Mac
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

// =====================================================================
// PLUGGABLE POST-QUANTUM KEM INTERFACE (TIER 1 & TIER 2)
// =====================================================================

data class PqKeyPairBytes(
  val publicKey: ByteArray,
  val privateKey: ByteArray
)

data class PqEncapsulation(
  val ciphertext: ByteArray,
  val sharedSecret: ByteArray
)

interface AirMailPqKem {
  val algorithmId: String
  fun generateKeyPair(): PqKeyPairBytes
  fun encapsulate(peerPublicKey: ByteArray): PqEncapsulation
  fun decapsulate(privateKey: ByteArray, ciphertext: ByteArray): ByteArray
}

/**
 * Reflection-safe JCA/BouncyCastle KEM wrapper (supports Java 24+ ML-KEM and BouncyCastle PQC:
 * ML-KEM-1024, ML-KEM-768, HQC-256, FrodoKEM-1344-SHAKE, NTRU, etc.).
 * You can also bind your existing FlexPqeCrypto directly via AirMailPqRegistry.register(...).
 */
class JcaReflectivePqKem(
  override val algorithmId: String,
  private val jcaKeyAlgo: String,
  private val paramSpecClassName: String? = null,
  private val paramSpecFieldName: String? = null,
  private val providerName: String? = null
) : AirMailPqKem {

  private fun getKpg(): KeyPairGenerator {
    val kpg = if (providerName != null) {
      KeyPairGenerator.getInstance(jcaKeyAlgo, providerName)
    } else {
      KeyPairGenerator.getInstance(jcaKeyAlgo)
    }
    if (paramSpecClassName != null && paramSpecFieldName != null) {
      val cls = Class.forName(paramSpecClassName)
      val spec = cls.getField(paramSpecFieldName).get(null) as java.security.spec.AlgorithmParameterSpec
      kpg.initialize(spec, SecureRandom())
    }
    return kpg
  }

  private fun getKeyFactory(): KeyFactory =
    if (providerName != null) KeyFactory.getInstance(jcaKeyAlgo, providerName)
    else KeyFactory.getInstance(jcaKeyAlgo)

  override fun generateKeyPair(): PqKeyPairBytes {
    val kp = getKpg().generateKeyPair()
    return PqKeyPairBytes(kp.public.encoded, kp.private.encoded)
  }

  override fun encapsulate(peerPublicKey: ByteArray): PqEncapsulation {
    val pubKey = getKeyFactory().generatePublic(X509EncodedKeySpec(peerPublicKey))

    // 1. Try JDK 21+ javax.crypto.KEM API
    runCatching {
      val kemClass = Class.forName("javax.crypto.KEM")
      val kem = if (providerName != null) {
        kemClass.getMethod("getInstance", String::class.java, String::class.java).invoke(null, jcaKeyAlgo, providerName)
      } else {
        kemClass.getMethod("getInstance", String::class.java).invoke(null, jcaKeyAlgo)
      }
      val encapsulator = kemClass.getMethod("newEncapsulator", PublicKey::class.java).invoke(kem, pubKey)
      val encapsulated = encapsulator.javaClass.getMethod("encapsulate").invoke(encapsulator)
      val ct = encapsulated.javaClass.getMethod("encapsulation").invoke(encapsulated) as ByteArray
      val key = encapsulated.javaClass.getMethod("key").invoke(encapsulated) as javax.crypto.SecretKey
      return PqEncapsulation(ct, key.encoded)
    }

    // 2. Fallback to BouncyCastle KEMGenerateSpec via KeyGenerator
    val specCls = Class.forName("org.bouncycastle.jcajce.spec.KEMGenerateSpec")
    val spec = specCls.getConstructor(PublicKey::class.java, String::class.java, Int::class.javaPrimitiveType)
      .newInstance(pubKey, "AES", 256) as java.security.spec.AlgorithmParameterSpec
    val kg = if (providerName != null) {
      KeyGenerator.getInstance(jcaKeyAlgo, providerName)
    } else {
      KeyGenerator.getInstance(jcaKeyAlgo)
    }
    kg.init(spec, SecureRandom())
    val secKey = kg.generateKey()
    val ct = secKey.javaClass.getMethod("getEncapsulation").invoke(secKey) as ByteArray
    return PqEncapsulation(ct, secKey.encoded)
  }

  override fun decapsulate(privateKey: ByteArray, ciphertext: ByteArray): ByteArray {
    val privKey = getKeyFactory().generatePrivate(PKCS8EncodedKeySpec(privateKey))

    // 1. Try JDK 21+ javax.crypto.KEM API
    runCatching {
      val kemClass = Class.forName("javax.crypto.KEM")
      val kem = if (providerName != null) {
        kemClass.getMethod("getInstance", String::class.java, String::class.java).invoke(null, jcaKeyAlgo, providerName)
      } else {
        kemClass.getMethod("getInstance", String::class.java).invoke(null, jcaKeyAlgo)
      }
      val decapsulator = kemClass.getMethod("newDecapsulator", PrivateKey::class.java).invoke(kem, privKey)
      val key = decapsulator.javaClass.getMethod("decapsulate", ByteArray::class.java)
        .invoke(decapsulator, ciphertext) as javax.crypto.SecretKey
      return key.encoded
    }

    // 2. Fallback to BouncyCastle KEMExtractSpec via KeyGenerator
    val specCls = Class.forName("org.bouncycastle.jcajce.spec.KEMExtractSpec")
    val spec = specCls.getConstructor(PrivateKey::class.java, ByteArray::class.java, String::class.java, Int::class.javaPrimitiveType)
      .newInstance(privKey, ciphertext, "AES", 256) as java.security.spec.AlgorithmParameterSpec
    val kg = if (providerName != null) {
      KeyGenerator.getInstance(jcaKeyAlgo, providerName)
    } else {
      KeyGenerator.getInstance(jcaKeyAlgo)
    }
    kg.init(spec, SecureRandom())
    return kg.generateKey().encoded
  }

  companion object {
    fun tryProbe(
      algorithmId: String,
      jcaKeyAlgo: String,
      paramSpecClassName: String? = null,
      paramSpecFieldName: String? = null,
      providerName: String? = null
    ): AirMailPqKem? = runCatching {
      val candidate = JcaReflectivePqKem(algorithmId, jcaKeyAlgo, paramSpecClassName, paramSpecFieldName, providerName)
      val kp = candidate.generateKeyPair()
      val enc = candidate.encapsulate(kp.publicKey)
      val dec = candidate.decapsulate(kp.privateKey, enc.ciphertext)
      if (enc.sharedSecret.contentEquals(dec)) candidate else null
    }.getOrNull()
  }
}

object AirMailPqRegistry {
  @Volatile private var customTier1: AirMailPqKem? = null
  @Volatile private var customTier2: AirMailPqKem? = null

  /**
   * Wire your existing FlexPqeCrypto implementations here for Tier 1 (Inner Ratchet PQ)
   * and Tier 2 (Outer Envelope PQ).
   */
  fun register(tier1Kem: AirMailPqKem, tier2Kem: AirMailPqKem) {
    customTier1 = tier1Kem
    customTier2 = tier2Kem
  }

  val tier1: AirMailPqKem by lazy {
    customTier1
      ?: JcaReflectivePqKem.tryProbe("ML-KEM-1024", "ML-KEM-1024")
      ?: JcaReflectivePqKem.tryProbe(
        "ML-KEM-1024", "ML-KEM",
        "org.bouncycastle.jcajce.spec.MLKEMParameterSpec", "ml_kem_1024", "BC"
      )
      ?: JcaReflectivePqKem.tryProbe(
        "KYBER-1024", "KYBER",
        "org.bouncycastle.pqc.jcajce.spec.KyberParameterSpec", "kyber1024", "BCPQC"
      )
      ?: error("No Tier-1 Post-Quantum KEM registered. Call AirMailPqRegistry.register(...) or add BouncyCastle 1.79+.")
  }

  val tier2: AirMailPqKem by lazy {
    customTier2
      ?: JcaReflectivePqKem.tryProbe(
        "HQC-256", "HQC",
        "org.bouncycastle.pqc.jcajce.spec.HQCParameterSpec", "hqc256", "BCPQC"
      )
      ?: JcaReflectivePqKem.tryProbe(
        "FRODO-1344-SHAKE", "Frodo",
        "org.bouncycastle.pqc.jcajce.spec.FrodoParameterSpec", "frodokem1344shake", "BCPQC"
      )
      ?: JcaReflectivePqKem.tryProbe("ML-KEM-768", "ML-KEM-768")
      ?: JcaReflectivePqKem.tryProbe(
        "ML-KEM-768", "ML-KEM",
        "org.bouncycastle.jcajce.spec.MLKEMParameterSpec", "ml_kem_768", "BC"
      )
      ?: tier1
  }
}

// =====================================================================
// RFC 7748 X25519 (CROSS-PLATFORM ANDROID + DESKTOP JVM)
// =====================================================================

object AirMailX25519 {
  private val P = BigInteger.ONE.shiftLeft(255).subtract(BigInteger.valueOf(19))
  private val A24 = BigInteger.valueOf(121665)
  private val BASE_U = ByteArray(32).apply { this[0] = 9 }
  private val random = SecureRandom()

  data class KeyPair(val privateKey: ByteArray, val publicKey: ByteArray)

  fun generateKeyPair(): KeyPair {
    val priv = ByteArray(32)
    random.nextBytes(priv)
    clamp(priv)
    val pub = scalarMult(priv, BASE_U)
    return KeyPair(priv, pub)
  }

  fun sharedSecret(privateKey: ByteArray, peerPublicKey: ByteArray): ByteArray {
    require(privateKey.size == 32 && peerPublicKey.size == 32) { "X25519 keys must be 32 bytes" }
    val out = scalarMult(privateKey, peerPublicKey)
    var acc = 0
    for (b in out) acc = acc or (b.toInt() and 0xFF)
    check(acc != 0) { "Invalid X25519 low-order peer public key" }
    return out
  }

  private fun clamp(k: ByteArray) {
    k[0] = (k[0].toInt() and 248).toByte()
    k[31] = ((k[31].toInt() and 127) or 64).toByte()
  }

  private fun decodeScalar(k: ByteArray): BigInteger {
    val copy = k.copyOf()
    clamp(copy)
    return decodeLittleEndian(copy)
  }

  private fun decodeUCoord(u: ByteArray): BigInteger {
    val copy = u.copyOf()
    copy[31] = (copy[31].toInt() and 127).toByte()
    return decodeLittleEndian(copy).mod(P)
  }

  private fun decodeLittleEndian(le: ByteArray): BigInteger {
    val be = ByteArray(le.size)
    for (i in le.indices) be[le.size - 1 - i] = le[i]
    return BigInteger(1, be)
  }

  private fun encodeLittleEndian32(v: BigInteger): ByteArray {
    val be = v.mod(P).toByteArray()
    val out = ByteArray(32)
    var outIdx = 0
    for (i in be.size - 1 downTo 0) {
      if (outIdx >= 32) break
      out[outIdx++] = be[i]
    }
    return out
  }

  private fun scalarMult(kBytes: ByteArray, uBytes: ByteArray): ByteArray {
    val k = decodeScalar(kBytes)
    val x1 = decodeUCoord(uBytes)
    var x2 = BigInteger.ONE
    var z2 = BigInteger.ZERO
    var x3 = x1
    var z3 = BigInteger.ONE
    var swap = 0

    for (t in 254 downTo 0) {
      val kt = if (k.testBit(t)) 1 else 0
      swap = swap xor kt
      if (swap == 1) {
        val tx = x2; x2 = x3; x3 = tx
        val tz = z2; z2 = z3; z3 = tz
      }
      swap = kt

      val a = x2.add(z2).mod(P)
      val aa = a.multiply(a).mod(P)
      val b = x2.subtract(z2).mod(P)
      val bb = b.multiply(b).mod(P)
      val e = aa.subtract(bb).mod(P)
      val c = x3.add(z3).mod(P)
      val d = x3.subtract(z3).mod(P)
      val da = d.multiply(a).mod(P)
      val cb = c.multiply(b).mod(P)

      val daPlusCb = da.add(cb).mod(P)
      val daMinusCb = da.subtract(cb).mod(P)
      x3 = daPlusCb.multiply(daPlusCb).mod(P)
      z3 = x1.multiply(daMinusCb.multiply(daMinusCb).mod(P)).mod(P)
      x2 = aa.multiply(bb).mod(P)
      z2 = e.multiply(aa.add(A24.multiply(e).mod(P)).mod(P)).mod(P)
    }

    if (swap == 1) {
      val tx = x2; x2 = x3; x3 = tx
      val tz = z2; z2 = z3; z3 = tz
    }

    val res = x2.multiply(z2.modPow(P.subtract(BigInteger.TWO), P)).mod(P)
    return encodeLittleEndian32(res)
  }
}

// =====================================================================
// HKDF-SHA-512 & DUAL AEAD PRIMITIVES
// =====================================================================

object AirMailPrimitives {
  private val random = SecureRandom()

  fun randomBytes(len: Int): ByteArray = ByteArray(len).also { random.nextBytes(it) }

  fun hmacSha512(key: ByteArray, data: ByteArray): ByteArray {
    val mac = Mac.getInstance("HmacSHA512")
    mac.init(SecretKeySpec(key, "HmacSHA512"))
    return mac.doFinal(data)
  }

  fun hmacSha256(key: ByteArray, data: ByteArray): ByteArray {
    val mac = Mac.getInstance("HmacSHA256")
    mac.init(SecretKeySpec(key, "HmacSHA256"))
    return mac.doFinal(data)
  }

  fun sha256(data: ByteArray): ByteArray = MessageDigest.getInstance("SHA-256").digest(data)

  fun hkdfSha512(ikm: ByteArray, salt: ByteArray, info: ByteArray, length: Int): ByteArray {
    val actualSalt = if (salt.isEmpty()) ByteArray(64) else salt
    val prk = hmacSha512(actualSalt, ikm)
    val out = ByteArray(length)
    var t = ByteArray(0)
    var offset = 0
    var counter = 1
    while (offset < length) {
      val input = ByteArray(t.size + info.size + 1)
      System.arraycopy(t, 0, input, 0, t.size)
      System.arraycopy(info, 0, input, t.size, info.size)
      input[input.lastIndex] = counter.toByte()
      t = hmacSha512(prk, input)
      val toCopy = minOf(t.size, length - offset)
      System.arraycopy(t, 0, out, offset, toCopy)
      offset += toCopy
      counter++
    }
    return out
  }

  fun aesGcmEncrypt(key32: ByteArray, nonce12: ByteArray, plaintext: ByteArray, aad: ByteArray): ByteArray {
    val cipher = Cipher.getInstance("AES/GCM/NoPadding")
    cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(key32, "AES"), GCMParameterSpec(128, nonce12))
    if (aad.isNotEmpty()) cipher.updateAAD(aad)
    return cipher.doFinal(plaintext)
  }

  fun aesGcmDecrypt(key32: ByteArray, nonce12: ByteArray, ciphertext: ByteArray, aad: ByteArray): ByteArray {
    val cipher = Cipher.getInstance("AES/GCM/NoPadding")
    cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(key32, "AES"), GCMParameterSpec(128, nonce12))
    if (aad.isNotEmpty()) cipher.updateAAD(aad)
    return cipher.doFinal(ciphertext)
  }

  /**
   * Tier-2 Outer AEAD: prefers ChaCha20-Poly1305 (independent cipher family from Tier-1 AES-256-GCM)
   * with automatic AES-256-GCM fallback on Android < 9.
   */
  fun outerAeadEncrypt(key32: ByteArray, nonce12: ByteArray, plaintext: ByteArray, aad: ByteArray): Pair<String, ByteArray> {
    val chacha = runCatching {
      val cipher = Cipher.getInstance("ChaCha20-Poly1305")
      cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(key32, "ChaCha20"), IvParameterSpec(nonce12))
      if (aad.isNotEmpty()) cipher.updateAAD(aad)
      "CHACHA20" to cipher.doFinal(plaintext)
    }.getOrNull()
    if (chacha != null) return chacha
    return "AESGCM" to aesGcmEncrypt(key32, nonce12, plaintext, aad)
  }

  fun outerAeadDecrypt(cipherId: String, key32: ByteArray, nonce12: ByteArray, ciphertext: ByteArray, aad: ByteArray): ByteArray {
    return if (cipherId == "CHACHA20") {
      val cipher = Cipher.getInstance("ChaCha20-Poly1305")
      cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(key32, "ChaCha20"), IvParameterSpec(nonce12))
      if (aad.isNotEmpty()) cipher.updateAAD(aad)
      cipher.doFinal(ciphertext)
    } else {
      aesGcmDecrypt(key32, nonce12, ciphertext, aad)
    }
  }

  fun b64Encode(data: ByteArray): String = Base64.getUrlEncoder().withoutPadding().encodeToString(data)
  fun b64Decode(str: String): ByteArray = Base64.getUrlDecoder().decode(str.trim())
}

// =====================================================================
// WIRE FORMATS & IDENTITY / SESSION MODELS
// =====================================================================

@Serializable
data class AirMailLocalIdentity(
  val email: String,
  val displayName: String,
  val idX25519PrivB64: String,
  val idX25519PubB64: String,
  val outerX25519PrivB64: String,
  val outerX25519PubB64: String,
  val pq1Algo: String,
  val pq1PrivB64: String,
  val pq1PubB64: String,
  val pq2Algo: String,
  val pq2PrivB64: String,
  val pq2PubB64: String
) {
  fun toPublicBundle(): AirMailPublicBundle = AirMailPublicBundle(
    email = email,
    displayName = displayName,
    idX25519PubB64 = idX25519PubB64,
    outerX25519PubB64 = outerX25519PubB64,
    pq1Algo = pq1Algo,
    pq1PubB64 = pq1PubB64,
    pq2Algo = pq2Algo,
    pq2PubB64 = pq2PubB64
  )
}

@Serializable
data class AirMailPublicBundle(
  val v: Int = 1,
  val email: String,
  val displayName: String,
  val idX25519PubB64: String,
  val outerX25519PubB64: String,
  val pq1Algo: String,
  val pq1PubB64: String,
  val pq2Algo: String,
  val pq2PubB64: String
)

/**
 * Tier-1 Inner Packet: Double Ratchet header + AES-256-GCM ciphertext.
 * Completely encrypted inside Tier-2 Outer Envelope before touching SMTP/IMAP.
 */
@Serializable
data class AirMailInnerPacket(
  val sessionId: String,
  val senderEmail: String,
  val senderDisplayName: String,
  val isInitial: Boolean = false,
  val initIdX25519PubB64: String? = null,
  val initOuterX25519PubB64: String? = null,
  val initPq1PubB64: String? = null,
  val initPq2PubB64: String? = null,
  val initEphX25519PubB64: String? = null,
  val dhPubB64: String,
  val pq1CtB64: String? = null,
  val pn: Int,
  val n: Int,
  val nonceB64: String,
  val ciphertextB64: String,
  val sentAtMs: Long
)

/**
 * Tier-2 Outer Envelope: Independent Post-Quantum encapsulation + ephemeral X25519 + ChaCha20-Poly1305.
 * This is the ONLY structure placed inside the email body (Base64 armored).
 */
@Serializable
data class AirMailOuterEnvelope(
  val v: Int = 1,
  val blindTag: String,
  val pq2Algo: String,
  val pq2CtB64: String,
  val outerEphPubB64: String,
  val outerCipher: String,
  val outerNonceB64: String,
  val sealedInnerB64: String
)

@Serializable
data class AirMailRatchetSession(
  val sessionId: String,
  val peerEmail: String,
  val peerDisplayName: String,
  val peerIdX25519PubB64: String,
  val peerOuterX25519PubB64: String,
  val peerPq1PubB64: String,
  val peerPq2PubB64: String,
  val blindTag: String,
  var rootKeyB64: String,
  var sendChainKeyB64: String? = null,
  var recvChainKeyB64: String? = null,
  var dhSelfPrivB64: String,
  var dhSelfPubB64: String,
  var dhRemotePubB64: String? = null,
  var currentEpochPq1CtB64: String? = null,
  var pendingInitialHandshake: Boolean = false,
  var initEphPubB64: String? = null,
  var sendCount: Int = 0,
  var recvCount: Int = 0,
  var prevSendCount: Int = 0,
  val skippedKeys: MutableMap<String, String> = mutableMapOf()
)

// =====================================================================
// TWO-TIER PQE + DOUBLE RATCHET ENGINE
// =====================================================================

object AirMailCryptoEngine {
  private const val MAX_SKIPPED_KEYS = 256
  private const val MAX_SKIP_PER_MSG = 64

  private val wireJson = Json {
    ignoreUnknownKeys = true
    encodeDefaults = true
  }

  fun generateLocalIdentity(email: String, displayName: String): AirMailLocalIdentity {
    val idDh = AirMailX25519.generateKeyPair()
    val outerDh = AirMailX25519.generateKeyPair()
    val pq1 = AirMailPqRegistry.tier1
    val pq2 = AirMailPqRegistry.tier2
    val pq1Kp = pq1.generateKeyPair()
    val pq2Kp = pq2.generateKeyPair()
    return AirMailLocalIdentity(
      email = email.trim().lowercase(),
      displayName = displayName.trim().ifEmpty { email.substringBefore("@") },
      idX25519PrivB64 = AirMailPrimitives.b64Encode(idDh.privateKey),
      idX25519PubB64 = AirMailPrimitives.b64Encode(idDh.publicKey),
      outerX25519PrivB64 = AirMailPrimitives.b64Encode(outerDh.privateKey),
      outerX25519PubB64 = AirMailPrimitives.b64Encode(outerDh.publicKey),
      pq1Algo = pq1.algorithmId,
      pq1PrivB64 = AirMailPrimitives.b64Encode(pq1Kp.privateKey),
      pq1PubB64 = AirMailPrimitives.b64Encode(pq1Kp.publicKey),
      pq2Algo = pq2.algorithmId,
      pq2PrivB64 = AirMailPrimitives.b64Encode(pq2Kp.privateKey),
      pq2PubB64 = AirMailPrimitives.b64Encode(pq2Kp.publicKey)
    )
  }

  /**
   * Computes a symmetric blind routing tag (10 hex chars) shared by both peers
   * without leaking email identities to the mail server.
   */
  fun computeBlindTag(myIdPub: ByteArray, peerIdPub: ByteArray): String {
    val a = AirMailPrimitives.b64Encode(myIdPub)
    val b = AirMailPrimitives.b64Encode(peerIdPub)
    val ordered = if (a <= b) "$a|$b" else "$b|$a"
    val digest = AirMailPrimitives.sha256("airmail-blind-tag-v1|$ordered".toByteArray(Charsets.UTF_8))
    return digest.take(5).joinToString("") { "%02x".format(it) }
  }

  /**
   * Initiator (Alice) creates a new PQXDH + Double Ratchet session from Bob's PublicBundle.
   */
  fun initSessionAsInitiator(
    local: AirMailLocalIdentity,
    peer: AirMailPublicBundle
  ): AirMailRatchetSession {
    val myIdPriv = AirMailPrimitives.b64Decode(local.idX25519PrivB64)
    val myIdPub = AirMailPrimitives.b64Decode(local.idX25519PubB64)
    val peerIdPub = AirMailPrimitives.b64Decode(peer.idX25519PubB64)
    val peerPq1Pub = AirMailPrimitives.b64Decode(peer.pq1PubB64)

    val eph = AirMailX25519.generateKeyPair()
    val dh1 = AirMailX25519.sharedSecret(myIdPriv, peerIdPub)
    val dh2 = AirMailX25519.sharedSecret(eph.privateKey, peerIdPub)
    val pq1Enc = AirMailPqRegistry.tier1.encapsulate(peerPq1Pub)

    val ikm = concat(dh1, dh2, pq1Enc.sharedSecret)
    val masterRk = AirMailPrimitives.hkdfSha512(
      ikm = ikm,
      salt = ByteArray(64),
      info = "AirMail-PQXDH-RootKey-v1".toByteArray(Charsets.UTF_8),
      length = 32
    )

    // Initial sending ratchet step
    val dhSelf = AirMailX25519.generateKeyPair()
    val dhStep = AirMailX25519.sharedSecret(dhSelf.privateKey, peerIdPub)
    val (rk1, sendCk) = kdfRootKey(masterRk, dhStep, null)

    val blindTag = computeBlindTag(myIdPub, peerIdPub)
    val sessionId = AirMailPrimitives.b64Encode(AirMailPrimitives.randomBytes(12))

    return AirMailRatchetSession(
      sessionId = sessionId,
      peerEmail = peer.email.trim().lowercase(),
      peerDisplayName = peer.displayName,
      peerIdX25519PubB64 = peer.idX25519PubB64,
      peerOuterX25519PubB64 = peer.outerX25519PubB64,
      peerPq1PubB64 = peer.pq1PubB64,
      peerPq2PubB64 = peer.pq2PubB64,
      blindTag = blindTag,
      rootKeyB64 = AirMailPrimitives.b64Encode(rk1),
      sendChainKeyB64 = AirMailPrimitives.b64Encode(sendCk),
      recvChainKeyB64 = null,
      dhSelfPrivB64 = AirMailPrimitives.b64Encode(dhSelf.privateKey),
      dhSelfPubB64 = AirMailPrimitives.b64Encode(dhSelf.publicKey),
      dhRemotePubB64 = peer.idX25519PubB64,
      currentEpochPq1CtB64 = AirMailPrimitives.b64Encode(pq1Enc.ciphertext),
      pendingInitialHandshake = true,
      initEphPubB64 = AirMailPrimitives.b64Encode(eph.publicKey)
    )
  }

  /**
   * Encrypts plaintext through Tier-1 (Double Ratchet + PQ1) and seals the entire
   * packet inside Tier-2 (Independent PQ2 KEM + Ephemeral X25519 + ChaCha20-Poly1305).
   */
  fun encryptMessage(
    local: AirMailLocalIdentity,
    session: AirMailRatchetSession,
    plaintext: ByteArray
  ): AirMailOuterEnvelope {
    // If we don't have an active sending chain yet (e.g., replying after receiving), perform DH + PQ1 Ratchet
    if (session.sendChainKeyB64 == null) {
      val remoteDhPub = AirMailPrimitives.b64Decode(
        session.dhRemotePubB64 ?: error("Missing remote DH key")
      )
      val newDhSelf = AirMailX25519.generateKeyPair()
      val dhOut = AirMailX25519.sharedSecret(newDhSelf.privateKey, remoteDhPub)
      val peerPq1Pub = AirMailPrimitives.b64Decode(session.peerPq1PubB64)
      val pq1Enc = AirMailPqRegistry.tier1.encapsulate(peerPq1Pub)

      val curRk = AirMailPrimitives.b64Decode(session.rootKeyB64)
      val (nextRk, nextSendCk) = kdfRootKey(curRk, dhOut, pq1Enc.sharedSecret)

      session.prevSendCount = session.sendCount
      session.sendCount = 0
      session.dhSelfPrivB64 = AirMailPrimitives.b64Encode(newDhSelf.privateKey)
      session.dhSelfPubB64 = AirMailPrimitives.b64Encode(newDhSelf.publicKey)
      session.rootKeyB64 = AirMailPrimitives.b64Encode(nextRk)
      session.sendChainKeyB64 = AirMailPrimitives.b64Encode(nextSendCk)
      session.currentEpochPq1CtB64 = AirMailPrimitives.b64Encode(pq1Enc.ciphertext)
    }

    val curSendCk = AirMailPrimitives.b64Decode(session.sendChainKeyB64!!)
    val (nextSendCk, msgKey) = kdfChainKey(curSendCk)
    session.sendChainKeyB64 = AirMailPrimitives.b64Encode(nextSendCk)

    val msgNum = session.sendCount
    session.sendCount = msgNum + 1

    val nonce = AirMailPrimitives.randomBytes(12)
    val aad = "AM-INNER|${session.sessionId}|${session.dhSelfPubB64}|${session.prevSendCount}|$msgNum"
      .toByteArray(Charsets.UTF_8)
    val ct = AirMailPrimitives.aesGcmEncrypt(msgKey, nonce, plaintext, aad)

    val isInitial = session.pendingInitialHandshake
    val inner = AirMailInnerPacket(
      sessionId = session.sessionId,
      senderEmail = local.email,
      senderDisplayName = local.displayName,
      isInitial = isInitial,
      initIdX25519PubB64 = if (isInitial) local.idX25519PubB64 else null,
      initOuterX25519PubB64 = if (isInitial) local.outerX25519PubB64 else null,
      initPq1PubB64 = if (isInitial) local.pq1PubB64 else null,
      initPq2PubB64 = if (isInitial) local.pq2PubB64 else null,
      initEphX25519PubB64 = if (isInitial) session.initEphPubB64 else null,
      dhPubB64 = session.dhSelfPubB64,
      pq1CtB64 = session.currentEpochPq1CtB64,
      pn = session.prevSendCount,
      n = msgNum,
      nonceB64 = AirMailPrimitives.b64Encode(nonce),
      ciphertextB64 = AirMailPrimitives.b64Encode(ct),
      sentAtMs = System.currentTimeMillis()
    )

    return sealOuterTier2(
      blindTag = session.blindTag,
      peerOuterX25519Pub = AirMailPrimitives.b64Decode(session.peerOuterX25519PubB64),
      peerPq2Pub = AirMailPrimitives.b64Decode(session.peerPq2PubB64),
      inner = inner
    )
  }

  /**
   * Unwraps Tier-2 Outer PQ Envelope first (revealing the inner ratchet packet),
   * then decrypts via Tier-1 Double Ratchet (creating the responder session automatically on first email).
   */
  fun decryptEnvelope(
    local: AirMailLocalIdentity,
    envelope: AirMailOuterEnvelope,
    existingSessionLookup: (sessionId: String, senderEmail: String) -> AirMailRatchetSession?
  ): Pair<AirMailRatchetSession, Pair<AirMailInnerPacket, ByteArray>> {
    val inner = unsealOuterTier2(local, envelope)
    var session = existingSessionLookup(inner.sessionId, inner.senderEmail)

    if (session == null) {
      require(inner.isInitial) { "Received non-initial AirMail packet for unknown session ${inner.sessionId}" }
      session = initSessionAsResponder(local, inner)
    } else if (session.pendingInitialHandshake && !inner.isInitial) {
      // Peer replied -> handshake is acknowledged, stop attaching init fields
      session.pendingInitialHandshake = false
      session.initEphPubB64 = null
    }

    val plaintext = decryptInnerDoubleRatchet(local, session, inner)
    return session to (inner to plaintext)
  }

  private fun initSessionAsResponder(
    local: AirMailLocalIdentity,
    inner: AirMailInnerPacket
  ): AirMailRatchetSession {
    val myIdPriv = AirMailPrimitives.b64Decode(local.idX25519PrivB64)
    val myIdPub = AirMailPrimitives.b64Decode(local.idX25519PubB64)
    val myPq1Priv = AirMailPrimitives.b64Decode(local.pq1PrivB64)

    val peerIdPubB64 = inner.initIdX25519PubB64 ?: error("Missing initiator identity key")
    val peerOuterPubB64 = inner.initOuterX25519PubB64 ?: error("Missing initiator outer key")
    val peerPq1PubB64 = inner.initPq1PubB64 ?: error("Missing initiator PQ1 key")
    val peerPq2PubB64 = inner.initPq2PubB64 ?: error("Missing initiator PQ2 key")
    val initEphPubB64 = inner.initEphX25519PubB64 ?: error("Missing initiator ephemeral key")
    val pq1CtB64 = inner.pq1CtB64 ?: error("Missing initiator PQ1 ciphertext")

    val peerIdPub = AirMailPrimitives.b64Decode(peerIdPubB64)
    val initEphPub = AirMailPrimitives.b64Decode(initEphPubB64)
    val pq1Ct = AirMailPrimitives.b64Decode(pq1CtB64)

    val dh1 = AirMailX25519.sharedSecret(myIdPriv, peerIdPub)
    val dh2 = AirMailX25519.sharedSecret(myIdPriv, initEphPub)
    val pq1Ss = AirMailPqRegistry.tier1.decapsulate(myPq1Priv, pq1Ct)

    val ikm = concat(dh1, dh2, pq1Ss)
    val masterRk = AirMailPrimitives.hkdfSha512(
      ikm = ikm,
      salt = ByteArray(64),
      info = "AirMail-PQXDH-RootKey-v1".toByteArray(Charsets.UTF_8),
      length = 32
    )

    // First receiving chain derives from DH(myIdPriv, inner.dhPub)
    val senderDhPub = AirMailPrimitives.b64Decode(inner.dhPubB64)
    val dhStep = AirMailX25519.sharedSecret(myIdPriv, senderDhPub)
    val (rk1, recvCk) = kdfRootKey(masterRk, dhStep, null)

    val blindTag = computeBlindTag(myIdPub, peerIdPub)

    return AirMailRatchetSession(
      sessionId = inner.sessionId,
      peerEmail = inner.senderEmail.trim().lowercase(),
      peerDisplayName = inner.senderDisplayName,
      peerIdX25519PubB64 = peerIdPubB64,
      peerOuterX25519PubB64 = peerOuterPubB64,
      peerPq1PubB64 = peerPq1PubB64,
      peerPq2PubB64 = peerPq2PubB64,
      blindTag = blindTag,
      rootKeyB64 = AirMailPrimitives.b64Encode(rk1),
      sendChainKeyB64 = null,
      recvChainKeyB64 = AirMailPrimitives.b64Encode(recvCk),
      dhSelfPrivB64 = local.idX25519PrivB64,
      dhSelfPubB64 = local.idX25519PubB64,
      dhRemotePubB64 = inner.dhPubB64,
      pendingInitialHandshake = false
    )
  }

  private fun decryptInnerDoubleRatchet(
    local: AirMailLocalIdentity,
    session: AirMailRatchetSession,
    inner: AirMailInnerPacket
  ): ByteArray {
    val aad = "AM-INNER|${inner.sessionId}|${inner.dhPubB64}|${inner.pn}|${inner.n}"
      .toByteArray(Charsets.UTF_8)
    val nonce = AirMailPrimitives.b64Decode(inner.nonceB64)
    val ct = AirMailPrimitives.b64Decode(inner.ciphertextB64)

    // 1. Check skipped message keys first (handles out-of-order emails seamlessly)
    val skippedId = "${inner.dhPubB64}:${inner.n}"
    val cachedMsgKeyB64 = session.skippedKeys.remove(skippedId)
    if (cachedMsgKeyB64 != null) {
      val mk = AirMailPrimitives.b64Decode(cachedMsgKeyB64)
      return AirMailPrimitives.aesGcmDecrypt(mk, nonce, ct, aad)
    }

    // 2. If sender rotated DH key (new ratchet epoch), skip remaining keys from old chain and run DH+PQ1 ratchet
    if (inner.dhPubB64 != session.dhRemotePubB64) {
      skipMessageKeys(session, inner.pn)

      val myDhPriv = AirMailPrimitives.b64Decode(session.dhSelfPrivB64)
      val newRemoteDhPub = AirMailPrimitives.b64Decode(inner.dhPubB64)
      val dhOut = AirMailX25519.sharedSecret(myDhPriv, newRemoteDhPub)

      val pq1Ss = inner.pq1CtB64?.let { ctB64 ->
        val myPq1Priv = AirMailPrimitives.b64Decode(local.pq1PrivB64)
        AirMailPqRegistry.tier1.decapsulate(myPq1Priv, AirMailPrimitives.b64Decode(ctB64))
      }

      val curRk = AirMailPrimitives.b64Decode(session.rootKeyB64)
      val (nextRk, nextRecvCk) = kdfRootKey(curRk, dhOut, pq1Ss)

      session.rootKeyB64 = AirMailPrimitives.b64Encode(nextRk)
      session.recvChainKeyB64 = AirMailPrimitives.b64Encode(nextRecvCk)
      session.dhRemotePubB64 = inner.dhPubB64
      session.recvCount = 0
      // Force our next outgoing message to perform a fresh DH+PQ1 ratchet step
      session.sendChainKeyB64 = null
    }

    // 3. Advance receiving symmetric chain to inner.n
    skipMessageKeys(session, inner.n)
    val curRecvCk = AirMailPrimitives.b64Decode(
      session.recvChainKeyB64 ?: error("Missing receiving chain key")
    )
    val (nextRecvCk, msgKey) = kdfChainKey(curRecvCk)
    session.recvChainKeyB64 = AirMailPrimitives.b64Encode(nextRecvCk)
    session.recvCount += 1

    return AirMailPrimitives.aesGcmDecrypt(msgKey, nonce, ct, aad)
  }

  private fun skipMessageKeys(session: AirMailRatchetSession, until: Int) {
    val ckB64 = session.recvChainKeyB64 ?: return
    val dhB64 = session.dhRemotePubB64 ?: return
    if (until <= session.recvCount) return
    val delta = until - session.recvCount
    require(delta <= MAX_SKIP_PER_MSG) { "Too many skipped email messages ($delta)" }

    var ck = AirMailPrimitives.b64Decode(ckB64)
    while (session.recvCount < until) {
      val (nextCk, mk) = kdfChainKey(ck)
      ck = nextCk
      if (session.skippedKeys.size >= MAX_SKIPPED_KEYS) {
        val oldest = session.skippedKeys.keys.firstOrNull()
        if (oldest != null) session.skippedKeys.remove(oldest)
      }
      session.skippedKeys["$dhB64:${session.recvCount}"] = AirMailPrimitives.b64Encode(mk)
      session.recvCount += 1
    }
    session.recvChainKeyB64 = AirMailPrimitives.b64Encode(ck)
  }

  private fun sealOuterTier2(
    blindTag: String,
    peerOuterX25519Pub: ByteArray,
    peerPq2Pub: ByteArray,
    inner: AirMailInnerPacket
  ): AirMailOuterEnvelope {
    val pq2 = AirMailPqRegistry.tier2
    val pq2Enc = pq2.encapsulate(peerPq2Pub)
    val eph = AirMailX25519.generateKeyPair()
    val dhSs = AirMailX25519.sharedSecret(eph.privateKey, peerOuterX25519Pub)

    val outerKey = AirMailPrimitives.hkdfSha512(
      ikm = concat(dhSs, pq2Enc.sharedSecret),
      salt = blindTag.toByteArray(Charsets.UTF_8),
      info = "AirMail-Tier2-OuterSeal-v1|${pq2.algorithmId}".toByteArray(Charsets.UTF_8),
      length = 32
    )
    val outerNonce = AirMailPrimitives.randomBytes(12)
    val innerBytes = wireJson.encodeToString(inner).toByteArray(Charsets.UTF_8)
    val outerAad = "AM-OUTER|v1|$blindTag|${pq2.algorithmId}|${AirMailPrimitives.b64Encode(eph.publicKey)}"
      .toByteArray(Charsets.UTF_8)
    val (cipherId, sealed) = AirMailPrimitives.outerAeadEncrypt(outerKey, outerNonce, innerBytes, outerAad)

    return AirMailOuterEnvelope(
      v = 1,
      blindTag = blindTag,
      pq2Algo = pq2.algorithmId,
      pq2CtB64 = AirMailPrimitives.b64Encode(pq2Enc.ciphertext),
      outerEphPubB64 = AirMailPrimitives.b64Encode(eph.publicKey),
      outerCipher = cipherId,
      outerNonceB64 = AirMailPrimitives.b64Encode(outerNonce),
      sealedInnerB64 = AirMailPrimitives.b64Encode(sealed)
    )
  }

  private fun unsealOuterTier2(
    local: AirMailLocalIdentity,
    envelope: AirMailOuterEnvelope
  ): AirMailInnerPacket {
    val myOuterPriv = AirMailPrimitives.b64Decode(local.outerX25519PrivB64)
    val myPq2Priv = AirMailPrimitives.b64Decode(local.pq2PrivB64)
    val ephPub = AirMailPrimitives.b64Decode(envelope.outerEphPubB64)
    val pq2Ct = AirMailPrimitives.b64Decode(envelope.pq2CtB64)

    val dhSs = AirMailX25519.sharedSecret(myOuterPriv, ephPub)
    val pq2Ss = AirMailPqRegistry.tier2.decapsulate(myPq2Priv, pq2Ct)

    val outerKey = AirMailPrimitives.hkdfSha512(
      ikm = concat(dhSs, pq2Ss),
      salt = envelope.blindTag.toByteArray(Charsets.UTF_8),
      info = "AirMail-Tier2-OuterSeal-v1|${envelope.pq2Algo}".toByteArray(Charsets.UTF_8),
      length = 32
    )
    val outerNonce = AirMailPrimitives.b64Decode(envelope.outerNonceB64)
    val outerAad = "AM-OUTER|v1|${envelope.blindTag}|${envelope.pq2Algo}|${envelope.outerEphPubB64}"
      .toByteArray(Charsets.UTF_8)
    val innerBytes = AirMailPrimitives.outerAeadDecrypt(
      cipherId = envelope.outerCipher,
      key32 = outerKey,
      nonce12 = outerNonce,
      ciphertext = AirMailPrimitives.b64Decode(envelope.sealedInnerB64),
      aad = outerAad
    )
    return wireJson.decodeFromString(AirMailInnerPacket.serializer(), String(innerBytes, Charsets.UTF_8))
  }

  private fun kdfRootKey(rootKey: ByteArray, dhOut: ByteArray, pq1Ss: ByteArray?): Pair<ByteArray, ByteArray> {
    val ikm = if (pq1Ss != null) concat(dhOut, pq1Ss) else dhOut
    val info = if (pq1Ss != null) "AirMail-DR-RK-PQ1-v1" else "AirMail-DR-RK-v1"
    val derived = AirMailPrimitives.hkdfSha512(ikm, rootKey, info.toByteArray(Charsets.UTF_8), 64)
    return derived.copyOfRange(0, 32) to derived.copyOfRange(32, 64)
  }

  private fun kdfChainKey(chainKey: ByteArray): Pair<ByteArray, ByteArray> {
    val nextCk = AirMailPrimitives.hmacSha512(chainKey, byteArrayOf(0x02)).copyOfRange(0, 32)
    val msgKey = AirMailPrimitives.hmacSha512(chainKey, byteArrayOf(0x01)).copyOfRange(0, 32)
    return nextCk to msgKey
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

  fun armorEnvelope(envelope: AirMailOuterEnvelope): String {
    val jsonBytes = wireJson.encodeToString(envelope).toByteArray(Charsets.UTF_8)
    val b64 = Base64.getEncoder().encodeToString(jsonBytes).chunked(72).joinToString("\r\n")
    return "-----BEGIN AIRMAIL-----\r\n$b64\r\n-----END AIRMAIL-----"
  }

  fun unarmorEnvelope(rawBody: String): AirMailOuterEnvelope? {
    val startMarker = "-----BEGIN AIRMAIL-----"
    val endMarker = "-----END AIRMAIL-----"
    val sIdx = rawBody.indexOf(startMarker)
    if (sIdx < 0) return null
    val eIdx = rawBody.indexOf(endMarker, sIdx + startMarker.length)
    if (eIdx < 0) return null
    val b64 = rawBody.substring(sIdx + startMarker.length, eIdx).replace(Regex("\\s"), "")
    return runCatching {
      val jsonStr = String(Base64.getDecoder().decode(b64), Charsets.UTF_8)
      wireJson.decodeFromString(AirMailOuterEnvelope.serializer(), jsonStr)
    }.getOrNull()
  }
}
