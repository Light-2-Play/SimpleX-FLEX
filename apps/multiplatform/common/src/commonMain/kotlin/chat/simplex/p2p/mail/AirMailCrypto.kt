package chat.simplex.p2p.mail

import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import org.bouncycastle.crypto.agreement.X25519Agreement
import org.bouncycastle.crypto.generators.Ed25519KeyPairGenerator
import org.bouncycastle.crypto.generators.X25519KeyPairGenerator
import org.bouncycastle.crypto.modes.ChaCha20Poly1305
import org.bouncycastle.crypto.params.*
import org.bouncycastle.crypto.signers.Ed25519Signer
import org.bouncycastle.pqc.crypto.mlkem.*
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

// =====================================================================
// TWO-TIER POST-QUANTUM KEM REGISTRY (BOUNCYCASTLE LIGHTWEIGHT API)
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

class BcMlKem(
  override val algorithmId: String,
  private val params: MLKEMParameters
) : AirMailPqKem {
  private val rng = SecureRandom()

  override fun generateKeyPair(): PqKeyPairBytes {
    val gen = MLKEMKeyPairGenerator().apply {
      init(MLKEMKeyGenerationParameters(rng, params))
    }
    val kp = gen.generateKeyPair()
    return PqKeyPairBytes(
      publicKey = (kp.public as MLKEMPublicKeyParameters).encoded,
      privateKey = (kp.private as MLKEMPrivateKeyParameters).encoded
    )
  }

  override fun encapsulate(peerPublicKey: ByteArray): PqEncapsulation {
    val pub = MLKEMPublicKeyParameters(params, peerPublicKey)
    val res = MLKEMGenerator(rng).generateEncapsulated(pub)
    return PqEncapsulation(ciphertext = res.encapsulation, sharedSecret = res.secret)
  }

  override fun decapsulate(privateKey: ByteArray, ciphertext: ByteArray): ByteArray {
    val priv = MLKEMPrivateKeyParameters(params, privateKey)
    return MLKEMExtractor(priv).extractSecret(ciphertext)
  }
}

private class ReflectiveBcLightweightKem(
  override val algorithmId: String,
  private val pkg: String,
  private val prefix: String,
  private val paramField: String
) : AirMailPqKem {
  private val rng = SecureRandom()
  private val paramsClass = Class.forName("$pkg.${prefix}Parameters")
  private val paramObj = paramsClass.getField(paramField).get(null)
  private val kpgClass = Class.forName("$pkg.${prefix}KeyPairGenerator")
  private val kpgParamClass = Class.forName("$pkg.${prefix}KeyGenerationParameters")
  private val pubClass = Class.forName("$pkg.${prefix}PublicKeyParameters")
  private val privClass = Class.forName("$pkg.${prefix}PrivateKeyParameters")
  private val kemGenClass = Class.forName("$pkg.${prefix}KEMGenerator")
  private val kemExtClass = Class.forName("$pkg.${prefix}KEMExtractor")

  override fun generateKeyPair(): PqKeyPairBytes {
    val gen = kpgClass.getDeclaredConstructor().newInstance()
    val genParams = kpgParamClass.getConstructor(SecureRandom::class.java, paramsClass).newInstance(rng, paramObj)
    kpgClass.methods.first { it.name == "init" && it.parameterCount == 1 }.invoke(gen, genParams)
    val kp = kpgClass.getMethod("generateKeyPair").invoke(gen)
    val pub = kp.javaClass.getMethod("getPublic").invoke(kp)
    val priv = kp.javaClass.getMethod("getPrivate").invoke(kp)
    val pubBytes = pub.javaClass.getMethod("getEncoded").invoke(pub) as ByteArray
    val privBytes = priv.javaClass.getMethod("getEncoded").invoke(priv) as ByteArray
    return PqKeyPairBytes(pubBytes, privBytes)
  }

  override fun encapsulate(peerPublicKey: ByteArray): PqEncapsulation {
    val pub = pubClass.getConstructor(paramsClass, ByteArray::class.java).newInstance(paramObj, peerPublicKey)
    val kemGen = kemGenClass.getConstructor(SecureRandom::class.java).newInstance(rng)
    val res = kemGenClass.methods.first { it.name == "generateEncapsulated" && it.parameterCount == 1 }
      .invoke(kemGen, pub)
    val ct = res.javaClass.getMethod("getEncapsulation").invoke(res) as ByteArray
    val ss = res.javaClass.getMethod("getSecret").invoke(res) as ByteArray
    return PqEncapsulation(ct, ss)
  }

  override fun decapsulate(privateKey: ByteArray, ciphertext: ByteArray): ByteArray {
    val priv = privClass.getConstructor(paramsClass, ByteArray::class.java).newInstance(paramObj, privateKey)
    val ext = kemExtClass.getConstructor(privClass).newInstance(priv)
    return kemExtClass.getMethod("extractSecret", ByteArray::class.java).invoke(ext, ciphertext) as ByteArray
  }

  companion object {
    fun tryProbe(id: String, pkg: String, prefix: String, paramField: String): AirMailPqKem? = runCatching {
      val kem = ReflectiveBcLightweightKem(id, pkg, prefix, paramField)
      val kp = kem.generateKeyPair()
      val enc = kem.encapsulate(kp.publicKey)
      val dec = kem.decapsulate(kp.privateKey, enc.ciphertext)
      val ok = enc.sharedSecret.contentEquals(dec)
      FlexMemory.zeroize(kp.privateKey, enc.sharedSecret, dec)
      if (ok) kem else null
    }.getOrNull()
  }
}

object AirMailPqRegistry {
  private val mlKem1024: AirMailPqKem by lazy { BcMlKem("ML-KEM-1024", MLKEMParameters.ml_kem_1024) }
  private val mlKem768: AirMailPqKem by lazy { BcMlKem("ML-KEM-768", MLKEMParameters.ml_kem_768) }
  private val hqc256: AirMailPqKem? by lazy {
    ReflectiveBcLightweightKem.tryProbe("HQC-256", "org.bouncycastle.pqc.crypto.hqc", "HQC", "hqc256")
  }
  private val frodo1344: AirMailPqKem? by lazy {
    ReflectiveBcLightweightKem.tryProbe("FRODO-1344-SHAKE", "org.bouncycastle.pqc.crypto.frodo", "Frodo", "frodokem1344shake")
  }

  val tier1Default: AirMailPqKem get() = mlKem1024
  val tier2Default: AirMailPqKem get() = hqc256 ?: frodo1344 ?: mlKem768

  fun resolveById(algoId: String): AirMailPqKem = when (algoId.uppercase().trim()) {
    "ML-KEM-1024" -> mlKem1024
    "ML-KEM-768" -> mlKem768
    "HQC-256" -> hqc256 ?: error("HQC-256 is not available in this build")
    "FRODO-1344-SHAKE" -> frodo1344 ?: error("FRODO-1344-SHAKE is not available in this build")
    else -> error("Unsupported AirMessage Mail PQ algorithm: $algoId")
  }
}

// =====================================================================
// CRYPTO PRIMITIVES (BC X25519 + Ed25519 + ChaCha20-Poly1305 + AES-GCM)
// =====================================================================

object AirMailPrimitives {
  private val rng = SecureRandom()

  data class KeyPair32(val privateKey: ByteArray, val publicKey: ByteArray)

  fun randomBytes(len: Int): ByteArray = ByteArray(len).also { rng.nextBytes(it) }

  fun generateX25519(): KeyPair32 {
    val gen = X25519KeyPairGenerator().apply { init(X25519KeyGenerationParameters(rng)) }
    val kp = gen.generateKeyPair()
    return KeyPair32(
      privateKey = (kp.private as X25519PrivateKeyParameters).encoded,
      publicKey = (kp.public as X25519PublicKeyParameters).encoded
    )
  }

  fun x25519Agree(priv: ByteArray, pub: ByteArray): ByteArray {
    require(priv.size == 32 && pub.size == 32) { "X25519 keys must be 32 bytes" }
    val out = ByteArray(32)
    X25519Agreement().apply {
      init(X25519PrivateKeyParameters(priv, 0))
      calculateAgreement(X25519PublicKeyParameters(pub, 0), out, 0)
    }
    var acc = 0
    for (b in out) acc = acc or (b.toInt() and 0xFF)
    check(acc != 0) { "Invalid X25519 low-order key" }
    return out
  }

  fun generateEd25519(): KeyPair32 {
    val gen = Ed25519KeyPairGenerator().apply { init(Ed25519KeyGenerationParameters(rng)) }
    val kp = gen.generateKeyPair()
    return KeyPair32(
      privateKey = (kp.private as Ed25519PrivateKeyParameters).encoded,
      publicKey = (kp.public as Ed25519PublicKeyParameters).encoded
    )
  }

  fun ed25519Sign(priv: ByteArray, message: ByteArray): ByteArray {
    val signer = Ed25519Signer()
    signer.init(true, Ed25519PrivateKeyParameters(priv, 0))
    signer.update(message, 0, message.size)
    return signer.generateSignature()
  }

  fun ed25519Verify(pub: ByteArray, message: ByteArray, sig: ByteArray): Boolean {
    if (pub.size != 32 || sig.size != 64) return false
    val verifier = Ed25519Signer()
    verifier.init(false, Ed25519PublicKeyParameters(pub, 0))
    verifier.update(message, 0, message.size)
    return verifier.verifySignature(sig)
  }

  fun hmacSha512(key: ByteArray, data: ByteArray): ByteArray {
    val mac = Mac.getInstance("HmacSHA512")
    mac.init(SecretKeySpec(key, "HmacSHA512"))
    return mac.doFinal(data)
  }

  fun sha256(data: ByteArray): ByteArray = MessageDigest.getInstance("SHA-256").digest(data)

  fun hkdfSha512(ikm: ByteArray, salt: ByteArray, info: ByteArray, length: Int): ByteArray {
    val zeroSalt = if (salt.isEmpty()) ByteArray(64) else null
    val actualSalt = zeroSalt ?: salt
    val prk = hmacSha512(actualSalt, ikm)
    val out = ByteArray(length)
    var t = ByteArray(0)
    var offset = 0
    var counter = 1
    try {
      while (offset < length) {
        val input = ByteArray(t.size + info.size + 1)
        System.arraycopy(t, 0, input, 0, t.size)
        System.arraycopy(info, 0, input, t.size, info.size)
        input[input.lastIndex] = counter.toByte()
        val prevT = t
        t = hmacSha512(prk, input)
        FlexMemory.zeroize(prevT, input)
        val toCopy = minOf(t.size, length - offset)
        System.arraycopy(t, 0, out, offset, toCopy)
        offset += toCopy
        counter++
      }
      return out
    } finally {
      FlexMemory.zeroize(prk, t, zeroSalt)
    }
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

  fun chachaEncrypt(key32: ByteArray, nonce12: ByteArray, plaintext: ByteArray, aad: ByteArray): ByteArray {
    val cipher = ChaCha20Poly1305()
    cipher.init(true, AEADParameters(KeyParameter(key32), 128, nonce12, aad))
    val out = ByteArray(cipher.getOutputSize(plaintext.size))
    val len = cipher.processBytes(plaintext, 0, plaintext.size, out, 0)
    val finalLen = cipher.doFinal(out, len)
    return out.copyOf(len + finalLen)
  }

  fun chachaDecrypt(key32: ByteArray, nonce12: ByteArray, ciphertext: ByteArray, aad: ByteArray): ByteArray {
    val cipher = ChaCha20Poly1305()
    cipher.init(false, AEADParameters(KeyParameter(key32), 128, nonce12, aad))
    val out = ByteArray(cipher.getOutputSize(ciphertext.size))
    val len = cipher.processBytes(ciphertext, 0, ciphertext.size, out, 0)
    val finalLen = cipher.doFinal(out, len)
    return out.copyOf(len + finalLen)
  }

  fun b64Encode(data: ByteArray): String = Base64.getUrlEncoder().withoutPadding().encodeToString(data)
  fun b64Decode(str: String): ByteArray = Base64.getUrlDecoder().decode(str.trim())
}

// =====================================================================
// IDENTITY, ONE-TIME INVITES, WIRE PACKETS & DOUBLE RATCHET SESSION
// =====================================================================

@Serializable
data class AirMailLocalIdentity(
  val email: String,
  val displayName: String,
  val ed25519PrivB64: String,
  val ed25519PubB64: String,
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
    ed25519PubB64 = ed25519PubB64,
    idX25519PubB64 = idX25519PubB64,
    outerX25519PubB64 = outerX25519PubB64,
    pq1Algo = pq1Algo,
    pq1PubB64 = pq1PubB64,
    pq2Algo = pq2Algo,
    pq2PubB64 = pq2PubB64
  )
}

/**
 * Legacy v1 full public bundle (kept for backward compatibility).
 */
@Serializable
data class AirMailPublicBundle(
  val v: Int = 1,
  val email: String,
  val displayName: String,
  val ed25519PubB64: String,
  val idX25519PubB64: String,
  val outerX25519PubB64: String,
  val pq1Algo: String,
  val pq1PubB64: String,
  val pq2Algo: String,
  val pq2PubB64: String
)

/**
 * Local private record for each freshly generated one-time invite link.
 */
@Serializable
data class AirMailPendingInvite(
  val inviteId: String,
  val inviteSecretB64: String,
  val inviteDhPrivB64: String,
  val inviteDhPubB64: String,
  val createdAtMs: Long = 0L
)

/**
 * Compact v2 invite (~430 chars encoded) — fits easily in crisp QR codes & single NFC tap,
 * carries a unique per-link 256-bit quantum-resistant secret + ephemeral X25519 pre-key.
 */
@Serializable
data class AirMailCompactInvite(
  val v: Int = 2,
  val id: String,
  val e: String,
  val n: String,
  val ed: String,
  val x: String,
  val ox: String,
  val dh: String,
  val s: String,
  val p1: String,
  val p2: String
)

@Serializable
data class AirMailInnerPacket(
  val sessionId: String,
  val senderEmail: String,
  val senderDisplayName: String,
  val isInitial: Boolean = false,
  val inviteId: String? = null,
  val initEd25519PubB64: String? = null,
  val initIdX25519PubB64: String? = null,
  val initOuterX25519PubB64: String? = null,
  val initPq1Algo: String? = null,
  val initPq1PubB64: String? = null,
  val initPq2Algo: String? = null,
  val initPq2PubB64: String? = null,
  val initEphX25519PubB64: String? = null,
  val initSigB64: String? = null,
  val dhPubB64: String,
  val pq1Algo: String,
  val pq1CtB64: String? = null,
  val pn: Int,
  val n: Int,
  val nonceB64: String,
  val ciphertextB64: String,
  val sentAtMs: Long,
  val pqUpgradeSigB64: String? = null
)

@Serializable
data class AirMailOuterEnvelope(
  val v: Int = 1,
  val blindTag: String,
  val pq2Algo: String,
  val pq2CtB64: String,
  val outerEphPubB64: String,
  val outerNonceB64: String,
  val sealedInnerB64: String
)

@Serializable
data class AirMailRatchetSession(
  val sessionId: String,
  val peerEmail: String,
  val peerDisplayName: String,
  val peerEd25519PubB64: String,
  val peerIdX25519PubB64: String,
  val peerOuterX25519PubB64: String,
  var peerPq1Algo: String,
  var peerPq1PubB64: String,
  var peerPq2Algo: String,
  var peerPq2PubB64: String,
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
  val skippedKeys: MutableMap<String, String> = mutableMapOf(),
  val inviteId: String = "",
  val inviteSecretB64: String = "",
  var sendOwnPqUpgrade: Boolean = false
)

// =====================================================================
// DOUBLE RATCHET + TWO-TIER PQE ENGINE
// =====================================================================

object AirMailCryptoEngine {
  const val OUTER_ALGO_PSK_V2 = "PSK-X25519"
  private const val MAX_SKIPPED_KEYS = 1024
  private const val MAX_SKIP_PER_MSG = 128

  private val wireJson = Json {
    ignoreUnknownKeys = true
    encodeDefaults = true
  }

  fun generateLocalIdentity(email: String, displayName: String): AirMailLocalIdentity {
    val ed = AirMailPrimitives.generateEd25519()
    val idDh = AirMailPrimitives.generateX25519()
    val outerDh = AirMailPrimitives.generateX25519()
    val pq1 = AirMailPqRegistry.tier1Default
    val pq2 = AirMailPqRegistry.tier2Default
    val pq1Kp = pq1.generateKeyPair()
    val pq2Kp = pq2.generateKeyPair()

    try {
      return AirMailLocalIdentity(
        email = email.trim().lowercase(),
        displayName = displayName.trim().ifEmpty { email.substringBefore("@") },
        ed25519PrivB64 = AirMailPrimitives.b64Encode(ed.privateKey),
        ed25519PubB64 = AirMailPrimitives.b64Encode(ed.publicKey),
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
    } finally {
      FlexMemory.zeroize(ed.privateKey, idDh.privateKey, outerDh.privateKey, pq1Kp.privateKey, pq2Kp.privateKey)
    }
  }

  /**
   * Generates a unique one-time secret + ephemeral X25519 pre-key locally for every new invite link.
   */
  fun generatePendingInvite(): AirMailPendingInvite {
    val dh = AirMailPrimitives.generateX25519()
    val secret = AirMailPrimitives.randomBytes(32)
    try {
      return AirMailPendingInvite(
        inviteId = AirMailPrimitives.b64Encode(AirMailPrimitives.randomBytes(12)),
        inviteSecretB64 = AirMailPrimitives.b64Encode(secret),
        inviteDhPrivB64 = AirMailPrimitives.b64Encode(dh.privateKey),
        inviteDhPubB64 = AirMailPrimitives.b64Encode(dh.publicKey),
        createdAtMs = System.currentTimeMillis()
      )
    } finally {
      FlexMemory.zeroize(dh.privateKey, secret)
    }
  }

  fun buildCompactInvite(
    local: AirMailLocalIdentity,
    invite: AirMailPendingInvite,
    displayNameOverride: String? = null
  ): AirMailCompactInvite = AirMailCompactInvite(
    v = 2,
    id = invite.inviteId,
    e = local.email,
    n = displayNameOverride?.trim().orEmpty().ifEmpty { local.displayName },
    ed = local.ed25519PubB64,
    x = local.idX25519PubB64,
    ox = local.outerX25519PubB64,
    dh = invite.inviteDhPubB64,
    s = invite.inviteSecretB64,
    p1 = local.pq1Algo,
    p2 = local.pq2Algo
  )

  fun computeBlindTag(myIdPub: ByteArray, peerIdPub: ByteArray, inviteId: String = ""): String {
    val a = AirMailPrimitives.b64Encode(myIdPub)
    val b = AirMailPrimitives.b64Encode(peerIdPub)
    val ordered = if (a <= b) "$a|$b" else "$b|$a"
    val suffix = if (inviteId.isNotBlank()) "|$inviteId" else ""
    val digest = AirMailPrimitives.sha256("airmail-blind-tag-v1|$ordered$suffix".toByteArray(Charsets.UTF_8))
    return digest.take(5).joinToString("") { "%02x".format(it) }
  }

  /**
   * Unique 6-group Safety Code preview for a newly generated invite link (changes on every new invite).
   */
  fun computeInviteSafetyCode(local: AirMailLocalIdentity, invite: AirMailPendingInvite): String {
    val raw = "airmail-invite-code-v2|${local.ed25519PubB64}|${invite.inviteId}|${invite.inviteSecretB64}"
    val hash = AirMailPrimitives.sha256(raw.toByteArray(Charsets.UTF_8))
    return hash.take(12).joinToString("") { "%02X".format(it) }.chunked(4).joinToString(" ")
  }

  /**
   * Computes a human-verifiable 6-group Safety Code bound to both peers' Ed25519 + X25519 identities
   * and the unique per-invite secret. Both initial and upgrade PQ1/PQ2 keys are signed by Ed25519.
   */
  fun computeSafetyFingerprint(local: AirMailLocalIdentity, session: AirMailRatchetSession): String {
    val mine = "${local.ed25519PubB64}:${local.idX25519PubB64}"
    val theirs = "${session.peerEd25519PubB64}:${session.peerIdX25519PubB64}"
    val ordered = if (mine <= theirs) "$mine|$theirs" else "$theirs|$mine"
    val hash = if (session.inviteId.isNotBlank() && session.inviteSecretB64.isNotBlank()) {
      AirMailPrimitives.sha256(
        "airmail-safety-v2|$ordered|${session.inviteId}|${session.inviteSecretB64}".toByteArray(Charsets.UTF_8)
      )
    } else {
      AirMailPrimitives.sha256("airmail-safety-v1|$ordered".toByteArray(Charsets.UTF_8))
    }
    return hash.take(12).joinToString("") { "%02X".format(it) }.chunked(4).joinToString(" ")
  }

  /**
   * Initiates a session from a compact v2/v3 invite with unique per-link 256-bit secret.
   */
  fun initSessionFromCompactInvite(
    local: AirMailLocalIdentity,
    peer: AirMailCompactInvite
  ): AirMailRatchetSession {
    val myIdPriv = AirMailPrimitives.b64Decode(local.idX25519PrivB64)
    val myIdPub = AirMailPrimitives.b64Decode(local.idX25519PubB64)
    val peerIdPub = AirMailPrimitives.b64Decode(peer.x)
    val peerInviteDhPub = AirMailPrimitives.b64Decode(peer.dh)
    val inviteSecret = AirMailPrimitives.b64Decode(peer.s)
    require(inviteSecret.size >= 32) { "Invalid invite secret" }

    val eph = AirMailPrimitives.generateX25519()
    val dhSelf = AirMailPrimitives.generateX25519()
    var dh1: ByteArray? = null
    var dh2: ByteArray? = null
    var dh3: ByteArray? = null
    var ikm: ByteArray? = null
    var masterRk: ByteArray? = null
    var dhStep: ByteArray? = null
    var rk1: ByteArray? = null
    var sendCk: ByteArray? = null

    try {
      dh1 = AirMailPrimitives.x25519Agree(myIdPriv, peerIdPub)
      dh2 = AirMailPrimitives.x25519Agree(eph.privateKey, peerIdPub)
      dh3 = AirMailPrimitives.x25519Agree(eph.privateKey, peerInviteDhPub)

      ikm = concat(dh1, dh2, dh3, inviteSecret)
      masterRk = AirMailPrimitives.hkdfSha512(
        ikm = ikm,
        salt = peer.id.toByteArray(Charsets.UTF_8),
        info = "AirMail-V2-PSK-RootKey|${peer.p1}".toByteArray(Charsets.UTF_8),
        length = 32
      )

      dhStep = AirMailPrimitives.x25519Agree(dhSelf.privateKey, peerInviteDhPub)
      val stepPair = kdfRootKey(masterRk, dhStep, inviteSecret)
      rk1 = stepPair.first
      sendCk = stepPair.second

      val blindTag = computeBlindTag(myIdPub, peerIdPub, peer.id)
      val sessionId = AirMailPrimitives.b64Encode(AirMailPrimitives.randomBytes(12))

      return AirMailRatchetSession(
        sessionId = sessionId,
        peerEmail = peer.e.trim().lowercase(),
        peerDisplayName = peer.n.trim().ifEmpty { peer.e.substringBefore("@") },
        peerEd25519PubB64 = peer.ed,
        peerIdX25519PubB64 = peer.x,
        peerOuterX25519PubB64 = peer.ox,
        peerPq1Algo = peer.p1,
        peerPq1PubB64 = "",
        peerPq2Algo = peer.p2,
        peerPq2PubB64 = "",
        blindTag = blindTag,
        rootKeyB64 = AirMailPrimitives.b64Encode(rk1),
        sendChainKeyB64 = AirMailPrimitives.b64Encode(sendCk),
        recvChainKeyB64 = null,
        dhSelfPrivB64 = AirMailPrimitives.b64Encode(dhSelf.privateKey),
        dhSelfPubB64 = AirMailPrimitives.b64Encode(dhSelf.publicKey),
        dhRemotePubB64 = peer.dh,
        currentEpochPq1CtB64 = null,
        pendingInitialHandshake = true,
        initEphPubB64 = AirMailPrimitives.b64Encode(eph.publicKey),
        inviteId = peer.id,
        inviteSecretB64 = peer.s,
        sendOwnPqUpgrade = false
      )
    } finally {
      FlexMemory.zeroize(myIdPriv, inviteSecret, eph.privateKey, dhSelf.privateKey, dh1, dh2, dh3, ikm, masterRk, dhStep, rk1, sendCk)
    }
  }

  /**
   * Legacy v1 session initializer (for backward compatibility with old v1 links).
   */
  fun initSessionAsInitiator(
    local: AirMailLocalIdentity,
    peer: AirMailPublicBundle
  ): AirMailRatchetSession {
    val myIdPriv = AirMailPrimitives.b64Decode(local.idX25519PrivB64)
    val myIdPub = AirMailPrimitives.b64Decode(local.idX25519PubB64)
    val peerIdPub = AirMailPrimitives.b64Decode(peer.idX25519PubB64)
    val peerPq1Pub = AirMailPrimitives.b64Decode(peer.pq1PubB64)
    val pq1Kem = AirMailPqRegistry.resolveById(peer.pq1Algo)

    val eph = AirMailPrimitives.generateX25519()
    val dhSelf = AirMailPrimitives.generateX25519()
    var dh1: ByteArray? = null
    var dh2: ByteArray? = null
    var pq1Ss: ByteArray? = null
    var ikm: ByteArray? = null
    var masterRk: ByteArray? = null
    var dhStep: ByteArray? = null
    var rk1: ByteArray? = null
    var sendCk: ByteArray? = null

    try {
      dh1 = AirMailPrimitives.x25519Agree(myIdPriv, peerIdPub)
      dh2 = AirMailPrimitives.x25519Agree(eph.privateKey, peerIdPub)
      val pq1Enc = pq1Kem.encapsulate(peerPq1Pub)
      pq1Ss = pq1Enc.sharedSecret

      ikm = concat(dh1, dh2, pq1Ss)
      masterRk = AirMailPrimitives.hkdfSha512(
        ikm = ikm,
        salt = ByteArray(64),
        info = "AirMail-PQXDH-RootKey-v1|${peer.pq1Algo}".toByteArray(Charsets.UTF_8),
        length = 32
      )

      dhStep = AirMailPrimitives.x25519Agree(dhSelf.privateKey, peerIdPub)
      val stepPair = kdfRootKey(masterRk, dhStep, null)
      rk1 = stepPair.first
      sendCk = stepPair.second

      val blindTag = computeBlindTag(myIdPub, peerIdPub)
      val sessionId = AirMailPrimitives.b64Encode(AirMailPrimitives.randomBytes(12))

      return AirMailRatchetSession(
        sessionId = sessionId,
        peerEmail = peer.email.trim().lowercase(),
        peerDisplayName = peer.displayName,
        peerEd25519PubB64 = peer.ed25519PubB64,
        peerIdX25519PubB64 = peer.idX25519PubB64,
        peerOuterX25519PubB64 = peer.outerX25519PubB64,
        peerPq1Algo = peer.pq1Algo,
        peerPq1PubB64 = peer.pq1PubB64,
        peerPq2Algo = peer.pq2Algo,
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
    } finally {
      FlexMemory.zeroize(myIdPriv, eph.privateKey, dhSelf.privateKey, dh1, dh2, pq1Ss, ikm, masterRk, dhStep, rk1, sendCk)
    }
  }

  fun encryptMessage(
    local: AirMailLocalIdentity,
    session: AirMailRatchetSession,
    plaintext: ByteArray
  ): AirMailOuterEnvelope {
    if (session.sendChainKeyB64 == null) {
      val remoteDhPub = AirMailPrimitives.b64Decode(
        session.dhRemotePubB64 ?: error("Missing remote DH key")
      )
      val newDhSelf = AirMailPrimitives.generateX25519()
      var dhOut: ByteArray? = null
      var pq1Ss: ByteArray? = null
      var curRk: ByteArray? = null
      var nextRk: ByteArray? = null
      var nextSendCk: ByteArray? = null
      try {
        dhOut = AirMailPrimitives.x25519Agree(newDhSelf.privateKey, remoteDhPub)

        val pq1CtB64: String?
        if (session.peerPq1PubB64.isNotBlank()) {
          val pq1Kem = AirMailPqRegistry.resolveById(session.peerPq1Algo)
          val pq1Enc = pq1Kem.encapsulate(AirMailPrimitives.b64Decode(session.peerPq1PubB64))
          pq1Ss = pq1Enc.sharedSecret
          pq1CtB64 = AirMailPrimitives.b64Encode(pq1Enc.ciphertext)
        } else if (session.inviteSecretB64.isNotBlank()) {
          pq1Ss = AirMailPrimitives.b64Decode(session.inviteSecretB64)
          pq1CtB64 = null
        } else {
          pq1Ss = null
          pq1CtB64 = null
        }

        curRk = AirMailPrimitives.b64Decode(session.rootKeyB64)
        val rkPair = kdfRootKey(curRk, dhOut, pq1Ss)
        nextRk = rkPair.first
        nextSendCk = rkPair.second

        session.prevSendCount = session.sendCount
        session.sendCount = 0
        session.dhSelfPrivB64 = AirMailPrimitives.b64Encode(newDhSelf.privateKey)
        session.dhSelfPubB64 = AirMailPrimitives.b64Encode(newDhSelf.publicKey)
        session.rootKeyB64 = AirMailPrimitives.b64Encode(nextRk)
        session.sendChainKeyB64 = AirMailPrimitives.b64Encode(nextSendCk)
        session.currentEpochPq1CtB64 = pq1CtB64
      } finally {
        FlexMemory.zeroize(newDhSelf.privateKey, dhOut, pq1Ss, curRk, nextRk, nextSendCk)
      }
    }

    val curSendCk = AirMailPrimitives.b64Decode(session.sendChainKeyB64!!)
    var nextSendCk: ByteArray? = null
    var msgKey: ByteArray? = null
    var edPriv: ByteArray? = null

    try {
      val ckPair = kdfChainKey(curSendCk)
      nextSendCk = ckPair.first
      msgKey = ckPair.second
      session.sendChainKeyB64 = AirMailPrimitives.b64Encode(nextSendCk)

      val msgNum = session.sendCount
      session.sendCount = msgNum + 1

      val nonce = AirMailPrimitives.randomBytes(12)
      val aad = "AM-INNER|${session.sessionId}|${session.dhSelfPubB64}|${session.prevSendCount}|$msgNum"
        .toByteArray(Charsets.UTF_8)
      val ct = AirMailPrimitives.aesGcmEncrypt(msgKey, nonce, plaintext, aad)

      val isInitial = session.pendingInitialHandshake
      val isV2Init = isInitial && session.inviteId.isNotBlank() && session.inviteSecretB64.isNotBlank()
      val attachOwnPq = isInitial || session.sendOwnPqUpgrade

      if (isInitial || session.sendOwnPqUpgrade) {
        edPriv = AirMailPrimitives.b64Decode(local.ed25519PrivB64)
      }

      val initSigB64 = if (isV2Init) {
        val transcript = buildInitTranscriptV2(
          sessionId = session.sessionId,
          inviteId = session.inviteId,
          inviteSecretB64 = session.inviteSecretB64,
          idX25519Pub = local.idX25519PubB64,
          outerX25519Pub = local.outerX25519PubB64,
          pq1Pub = local.pq1PubB64,
          pq2Pub = local.pq2PubB64,
          ephPub = session.initEphPubB64.orEmpty(),
          dhPub = session.dhSelfPubB64
        )
        AirMailPrimitives.b64Encode(AirMailPrimitives.ed25519Sign(edPriv!!, transcript))
      } else if (isInitial) {
        val transcript = buildInitTranscript(
          sessionId = session.sessionId,
          idX25519Pub = local.idX25519PubB64,
          outerX25519Pub = local.outerX25519PubB64,
          pq1Pub = local.pq1PubB64,
          pq2Pub = local.pq2PubB64,
          ephPub = session.initEphPubB64.orEmpty(),
          dhPub = session.dhSelfPubB64,
          pq1Ct = session.currentEpochPq1CtB64.orEmpty()
        )
        AirMailPrimitives.b64Encode(AirMailPrimitives.ed25519Sign(edPriv!!, transcript))
      } else null

      // Authenticate responder's PQ1/PQ2 key upgrade with Ed25519 signature bound to session & peer
      val pqUpgradeSigB64 = if (session.sendOwnPqUpgrade && !isInitial) {
        val upgradeTranscript = buildPqUpgradeTranscript(
          sessionId = session.sessionId,
          peerEd25519Pub = session.peerEd25519PubB64,
          pq1Algo = local.pq1Algo,
          pq1Pub = local.pq1PubB64,
          pq2Algo = local.pq2Algo,
          pq2Pub = local.pq2PubB64
        )
        AirMailPrimitives.b64Encode(AirMailPrimitives.ed25519Sign(edPriv!!, upgradeTranscript))
      } else null

      val inner = AirMailInnerPacket(
        sessionId = session.sessionId,
        senderEmail = local.email,
        senderDisplayName = local.displayName,
        isInitial = isInitial,
        inviteId = if (isV2Init) session.inviteId else null,
        initEd25519PubB64 = if (isInitial) local.ed25519PubB64 else null,
        initIdX25519PubB64 = if (isInitial) local.idX25519PubB64 else null,
        initOuterX25519PubB64 = if (isInitial) local.outerX25519PubB64 else null,
        initPq1Algo = if (attachOwnPq) local.pq1Algo else null,
        initPq1PubB64 = if (attachOwnPq) local.pq1PubB64 else null,
        initPq2Algo = if (attachOwnPq) local.pq2Algo else null,
        initPq2PubB64 = if (attachOwnPq) local.pq2PubB64 else null,
        initEphX25519PubB64 = if (isInitial) session.initEphPubB64 else null,
        initSigB64 = initSigB64,
        dhPubB64 = session.dhSelfPubB64,
        pq1Algo = session.peerPq1Algo,
        pq1CtB64 = session.currentEpochPq1CtB64,
        pn = session.prevSendCount,
        n = msgNum,
        nonceB64 = AirMailPrimitives.b64Encode(nonce),
        ciphertextB64 = AirMailPrimitives.b64Encode(ct),
        sentAtMs = System.currentTimeMillis(),
        pqUpgradeSigB64 = pqUpgradeSigB64
      )

      return FlexQ1Engine.sealEnvelope(
        session = session,
        inner = inner
      )
    } finally {
      FlexMemory.zeroize(curSendCk, nextSendCk, msgKey, edPriv)
    }
  }

  /**
   * Transactional decryption:
   * - Never mutates an existing [AirMailRatchetSession] until inner Double Ratchet AEAD succeeds.
   * - Clears [sendOwnPqUpgrade] ONLY when the outer layer genuinely used Tier-2 PQ KEM (not PSK fallback).
   * - Verifies Ed25519 signature on PQ1/PQ2 key upgrades when present.
   */
  fun decryptEnvelope(
    local: AirMailLocalIdentity,
    envelope: AirMailOuterEnvelope,
    existingSessionLookup: (sessionId: String, senderEmail: String) -> AirMailRatchetSession?,
    pendingInviteLookup: (inviteId: String) -> AirMailPendingInvite? = { null }
  ): Pair<AirMailRatchetSession, Pair<AirMailInnerPacket, ByteArray>> {
    val (inner, usedPskFallback) = unsealOuterTier2Detailed(local, envelope, pendingInviteLookup)
    val existing = existingSessionLookup(inner.sessionId, inner.senderEmail)

    if (existing == null) {
      require(inner.isInitial) { "Received non-initial AirMessage Mail packet for unknown session" }
      val newSession = if (!inner.inviteId.isNullOrBlank()) {
        val pendingInvite = pendingInviteLookup(inner.inviteId)
          ?: error("Unknown or expired AirMessage Mail invite (${inner.inviteId})")
        initSessionAsResponderV2(local, inner, pendingInvite)
      } else {
        initSessionAsResponder(local, inner)
      }
      val plaintext = decryptInnerDoubleRatchet(local, newSession, inner)
      return newSession to (inner to plaintext)
    }

    // Operate strictly on an isolated deep copy; commit only after AEAD authentication succeeds
    val working = existing.copy(skippedKeys = existing.skippedKeys.toMutableMap())
    val plaintext = decryptInnerDoubleRatchet(local, working, inner)

    // Authenticated post-AEAD state transitions
    if (working.pendingInitialHandshake && !inner.isInitial) {
      working.pendingInitialHandshake = false
      working.initEphPubB64 = null
    }
    if (working.sendOwnPqUpgrade && !usedPskFallback) {
      working.sendOwnPqUpgrade = false
    }

    val wantsPq1Upgrade = working.peerPq1PubB64.isBlank() && !inner.initPq1PubB64.isNullOrBlank()
    val wantsPq2Upgrade = working.peerPq2PubB64.isBlank() && !inner.initPq2PubB64.isNullOrBlank()
    if (wantsPq1Upgrade || wantsPq2Upgrade) {
      val nextPq1Algo = inner.initPq1Algo ?: working.peerPq1Algo
      val nextPq1Pub = inner.initPq1PubB64 ?: working.peerPq1PubB64
      val nextPq2Algo = inner.initPq2Algo ?: working.peerPq2Algo
      val nextPq2Pub = inner.initPq2PubB64 ?: working.peerPq2PubB64

      if (!inner.pqUpgradeSigB64.isNullOrBlank()) {
        val upgradeTranscript = buildPqUpgradeTranscript(
          sessionId = working.sessionId,
          peerEd25519Pub = local.ed25519PubB64,
          pq1Algo = nextPq1Algo,
          pq1Pub = nextPq1Pub,
          pq2Algo = nextPq2Algo,
          pq2Pub = nextPq2Pub
        )
        check(
          AirMailPrimitives.ed25519Verify(
            AirMailPrimitives.b64Decode(working.peerEd25519PubB64),
            upgradeTranscript,
            AirMailPrimitives.b64Decode(inner.pqUpgradeSigB64)
          )
        ) { "Invalid Ed25519 signature on PQ1/PQ2 key upgrade" }
      }

      if (wantsPq1Upgrade) {
        working.peerPq1Algo = nextPq1Algo
        working.peerPq1PubB64 = nextPq1Pub
      }
      if (wantsPq2Upgrade) {
        working.peerPq2Algo = nextPq2Algo
        working.peerPq2PubB64 = nextPq2Pub
      }
    }

    applyRatchetState(existing, working)
    return existing to (inner to plaintext)
  }

  private fun applyRatchetState(target: AirMailRatchetSession, src: AirMailRatchetSession) {
    target.peerPq1Algo = src.peerPq1Algo
    target.peerPq1PubB64 = src.peerPq1PubB64
    target.peerPq2Algo = src.peerPq2Algo
    target.peerPq2PubB64 = src.peerPq2PubB64
    target.rootKeyB64 = src.rootKeyB64
    target.sendChainKeyB64 = src.sendChainKeyB64
    target.recvChainKeyB64 = src.recvChainKeyB64
    target.dhSelfPrivB64 = src.dhSelfPrivB64
    target.dhSelfPubB64 = src.dhSelfPubB64
    target.dhRemotePubB64 = src.dhRemotePubB64
    target.currentEpochPq1CtB64 = src.currentEpochPq1CtB64
    target.pendingInitialHandshake = src.pendingInitialHandshake
    target.initEphPubB64 = src.initEphPubB64
    target.sendCount = src.sendCount
    target.recvCount = src.recvCount
    target.prevSendCount = src.prevSendCount
    target.sendOwnPqUpgrade = src.sendOwnPqUpgrade
    target.skippedKeys.clear()
    target.skippedKeys.putAll(src.skippedKeys)
  }

  private fun initSessionAsResponderV2(
    local: AirMailLocalIdentity,
    inner: AirMailInnerPacket,
    invite: AirMailPendingInvite
  ): AirMailRatchetSession {
    val peerEdPubB64 = inner.initEd25519PubB64 ?: error("Missing initiator Ed25519 key")
    val peerIdPubB64 = inner.initIdX25519PubB64 ?: error("Missing initiator X25519 key")
    val peerOuterPubB64 = inner.initOuterX25519PubB64 ?: error("Missing initiator outer key")
    val peerPq1Algo = inner.initPq1Algo ?: local.pq1Algo
    val peerPq1PubB64 = inner.initPq1PubB64 ?: error("Missing initiator PQ1 key")
    val peerPq2Algo = inner.initPq2Algo ?: local.pq2Algo
    val peerPq2PubB64 = inner.initPq2PubB64 ?: error("Missing initiator PQ2 key")
    val initEphPubB64 = inner.initEphX25519PubB64 ?: error("Missing initiator ephemeral key")
    val initSigB64 = inner.initSigB64 ?: error("Missing initiator Ed25519 signature")

    val transcript = buildInitTranscriptV2(
      sessionId = inner.sessionId,
      inviteId = invite.inviteId,
      inviteSecretB64 = invite.inviteSecretB64,
      idX25519Pub = peerIdPubB64,
      outerX25519Pub = peerOuterPubB64,
      pq1Pub = peerPq1PubB64,
      pq2Pub = peerPq2PubB64,
      ephPub = initEphPubB64,
      dhPub = inner.dhPubB64
    )
    check(
      AirMailPrimitives.ed25519Verify(
        AirMailPrimitives.b64Decode(peerEdPubB64),
        transcript,
        AirMailPrimitives.b64Decode(initSigB64)
      )
    ) { "Invalid initiator Ed25519 signature (v2)" }

    val myIdPriv = AirMailPrimitives.b64Decode(local.idX25519PrivB64)
    val myIdPub = AirMailPrimitives.b64Decode(local.idX25519PubB64)
    val inviteDhPriv = AirMailPrimitives.b64Decode(invite.inviteDhPrivB64)
    val inviteSecret = AirMailPrimitives.b64Decode(invite.inviteSecretB64)
    val peerIdPub = AirMailPrimitives.b64Decode(peerIdPubB64)
    val initEphPub = AirMailPrimitives.b64Decode(initEphPubB64)

    var dh1: ByteArray? = null
    var dh2: ByteArray? = null
    var dh3: ByteArray? = null
    var ikm: ByteArray? = null
    var masterRk: ByteArray? = null
    var dhStep: ByteArray? = null
    var rk1: ByteArray? = null
    var recvCk: ByteArray? = null

    try {
      dh1 = AirMailPrimitives.x25519Agree(myIdPriv, peerIdPub)
      dh2 = AirMailPrimitives.x25519Agree(myIdPriv, initEphPub)
      dh3 = AirMailPrimitives.x25519Agree(inviteDhPriv, initEphPub)

      ikm = concat(dh1, dh2, dh3, inviteSecret)
      masterRk = AirMailPrimitives.hkdfSha512(
        ikm = ikm,
        salt = invite.inviteId.toByteArray(Charsets.UTF_8),
        info = "AirMail-V2-PSK-RootKey|${local.pq1Algo}".toByteArray(Charsets.UTF_8),
        length = 32
      )

      val senderDhPub = AirMailPrimitives.b64Decode(inner.dhPubB64)
      dhStep = AirMailPrimitives.x25519Agree(inviteDhPriv, senderDhPub)
      val rkPair = kdfRootKey(masterRk, dhStep, inviteSecret)
      rk1 = rkPair.first
      recvCk = rkPair.second

      val blindTag = computeBlindTag(myIdPub, peerIdPub, invite.inviteId)

      return AirMailRatchetSession(
        sessionId = inner.sessionId,
        peerEmail = inner.senderEmail.trim().lowercase(),
        peerDisplayName = inner.senderDisplayName,
        peerEd25519PubB64 = peerEdPubB64,
        peerIdX25519PubB64 = peerIdPubB64,
        peerOuterX25519PubB64 = peerOuterPubB64,
        peerPq1Algo = peerPq1Algo,
        peerPq1PubB64 = peerPq1PubB64,
        peerPq2Algo = peerPq2Algo,
        peerPq2PubB64 = peerPq2PubB64,
        blindTag = blindTag,
        rootKeyB64 = AirMailPrimitives.b64Encode(rk1),
        sendChainKeyB64 = null,
        recvChainKeyB64 = AirMailPrimitives.b64Encode(recvCk),
        dhSelfPrivB64 = invite.inviteDhPrivB64,
        dhSelfPubB64 = invite.inviteDhPubB64,
        dhRemotePubB64 = inner.dhPubB64,
        pendingInitialHandshake = false,
        inviteId = invite.inviteId,
        inviteSecretB64 = invite.inviteSecretB64,
        sendOwnPqUpgrade = true
      )
    } finally {
      FlexMemory.zeroize(myIdPriv, inviteDhPriv, inviteSecret, dh1, dh2, dh3, ikm, masterRk, dhStep, rk1, recvCk)
    }
  }

  private fun initSessionAsResponder(
    local: AirMailLocalIdentity,
    inner: AirMailInnerPacket
  ): AirMailRatchetSession {
    val peerEdPubB64 = inner.initEd25519PubB64 ?: error("Missing initiator Ed25519 key")
    val peerIdPubB64 = inner.initIdX25519PubB64 ?: error("Missing initiator X25519 key")
    val peerOuterPubB64 = inner.initOuterX25519PubB64 ?: error("Missing initiator outer key")
    val peerPq1Algo = inner.initPq1Algo ?: local.pq1Algo
    val peerPq1PubB64 = inner.initPq1PubB64 ?: error("Missing initiator PQ1 key")
    val peerPq2Algo = inner.initPq2Algo ?: local.pq2Algo
    val peerPq2PubB64 = inner.initPq2PubB64 ?: error("Missing initiator PQ2 key")
    val initEphPubB64 = inner.initEphX25519PubB64 ?: error("Missing initiator ephemeral key")
    val initSigB64 = inner.initSigB64 ?: error("Missing initiator Ed25519 signature")
    val pq1CtB64 = inner.pq1CtB64 ?: error("Missing initiator PQ1 ciphertext")

    require(inner.pq1Algo.equals(local.pq1Algo, ignoreCase = true)) {
      "Initiator PQ1 algorithm mismatch (${inner.pq1Algo} != ${local.pq1Algo})"
    }

    val transcript = buildInitTranscript(
      sessionId = inner.sessionId,
      idX25519Pub = peerIdPubB64,
      outerX25519Pub = peerOuterPubB64,
      pq1Pub = peerPq1PubB64,
      pq2Pub = peerPq2PubB64,
      ephPub = initEphPubB64,
      dhPub = inner.dhPubB64,
      pq1Ct = pq1CtB64
    )
    check(
      AirMailPrimitives.ed25519Verify(
        AirMailPrimitives.b64Decode(peerEdPubB64),
        transcript,
        AirMailPrimitives.b64Decode(initSigB64)
      )
    ) { "Invalid initiator Ed25519 signature" }

    val myIdPriv = AirMailPrimitives.b64Decode(local.idX25519PrivB64)
    val myIdPub = AirMailPrimitives.b64Decode(local.idX25519PubB64)
    val myPq1Priv = AirMailPrimitives.b64Decode(local.pq1PrivB64)
    val peerIdPub = AirMailPrimitives.b64Decode(peerIdPubB64)
    val initEphPub = AirMailPrimitives.b64Decode(initEphPubB64)
    val pq1Ct = AirMailPrimitives.b64Decode(pq1CtB64)

    var dh1: ByteArray? = null
    var dh2: ByteArray? = null
    var pq1Ss: ByteArray? = null
    var ikm: ByteArray? = null
    var masterRk: ByteArray? = null
    var dhStep: ByteArray? = null
    var rk1: ByteArray? = null
    var recvCk: ByteArray? = null

    try {
      dh1 = AirMailPrimitives.x25519Agree(myIdPriv, peerIdPub)
      dh2 = AirMailPrimitives.x25519Agree(myIdPriv, initEphPub)
      pq1Ss = AirMailPqRegistry.resolveById(inner.pq1Algo).decapsulate(myPq1Priv, pq1Ct)

      ikm = concat(dh1, dh2, pq1Ss)
      masterRk = AirMailPrimitives.hkdfSha512(
        ikm = ikm,
        salt = ByteArray(64),
        info = "AirMail-PQXDH-RootKey-v1|${inner.pq1Algo}".toByteArray(Charsets.UTF_8),
        length = 32
      )

      val senderDhPub = AirMailPrimitives.b64Decode(inner.dhPubB64)
      dhStep = AirMailPrimitives.x25519Agree(myIdPriv, senderDhPub)
      val rkPair = kdfRootKey(masterRk, dhStep, null)
      rk1 = rkPair.first
      recvCk = rkPair.second

      val blindTag = computeBlindTag(myIdPub, peerIdPub)

      return AirMailRatchetSession(
        sessionId = inner.sessionId,
        peerEmail = inner.senderEmail.trim().lowercase(),
        peerDisplayName = inner.senderDisplayName,
        peerEd25519PubB64 = peerEdPubB64,
        peerIdX25519PubB64 = peerIdPubB64,
        peerOuterX25519PubB64 = peerOuterPubB64,
        peerPq1Algo = peerPq1Algo,
        peerPq1PubB64 = peerPq1PubB64,
        peerPq2Algo = peerPq2Algo,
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
    } finally {
      FlexMemory.zeroize(myIdPriv, myPq1Priv, dh1, dh2, pq1Ss, ikm, masterRk, dhStep, rk1, recvCk)
    }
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

    val skippedId = "${inner.dhPubB64}:${inner.n}"
    val cachedMsgKeyB64 = session.skippedKeys.remove(skippedId)
    if (cachedMsgKeyB64 != null) {
      val mk = AirMailPrimitives.b64Decode(cachedMsgKeyB64)
      try {
        return AirMailPrimitives.aesGcmDecrypt(mk, nonce, ct, aad)
      } finally {
        FlexMemory.zeroize(mk)
      }
    }

    if (inner.dhPubB64 != session.dhRemotePubB64) {
      skipMessageKeys(session, inner.pn)

      val myDhPriv = AirMailPrimitives.b64Decode(session.dhSelfPrivB64)
      val newRemoteDhPub = AirMailPrimitives.b64Decode(inner.dhPubB64)
      var dhOut: ByteArray? = null
      var myPq1Priv: ByteArray? = null
      var pq1Ss: ByteArray? = null
      var curRk: ByteArray? = null
      var nextRk: ByteArray? = null
      var nextRecvCk: ByteArray? = null

      try {
        dhOut = AirMailPrimitives.x25519Agree(myDhPriv, newRemoteDhPub)

        pq1Ss = when {
          inner.pq1CtB64 != null -> {
            require(inner.pq1Algo.equals(local.pq1Algo, ignoreCase = true)) {
              "PQ1 algorithm mismatch (${inner.pq1Algo} != ${local.pq1Algo})"
            }
            myPq1Priv = AirMailPrimitives.b64Decode(local.pq1PrivB64)
            AirMailPqRegistry.resolveById(inner.pq1Algo).decapsulate(myPq1Priv, AirMailPrimitives.b64Decode(inner.pq1CtB64))
          }
          session.inviteSecretB64.isNotBlank() -> AirMailPrimitives.b64Decode(session.inviteSecretB64)
          else -> null
        }

        curRk = AirMailPrimitives.b64Decode(session.rootKeyB64)
        val rkPair = kdfRootKey(curRk, dhOut, pq1Ss)
        nextRk = rkPair.first
        nextRecvCk = rkPair.second

        session.rootKeyB64 = AirMailPrimitives.b64Encode(nextRk)
        session.recvChainKeyB64 = AirMailPrimitives.b64Encode(nextRecvCk)
        session.dhRemotePubB64 = inner.dhPubB64
        session.recvCount = 0
        session.sendChainKeyB64 = null
      } finally {
        FlexMemory.zeroize(myDhPriv, myPq1Priv, dhOut, pq1Ss, curRk, nextRk, nextRecvCk)
      }
    }

    skipMessageKeys(session, inner.n)
    val curRecvCk = AirMailPrimitives.b64Decode(
      session.recvChainKeyB64 ?: error("Missing receiving chain key")
    )
    var nextRecvCk: ByteArray? = null
    var msgKey: ByteArray? = null
    try {
      val ckPair = kdfChainKey(curRecvCk)
      nextRecvCk = ckPair.first
      msgKey = ckPair.second
      session.recvChainKeyB64 = AirMailPrimitives.b64Encode(nextRecvCk)
      session.recvCount += 1

      return AirMailPrimitives.aesGcmDecrypt(msgKey, nonce, ct, aad)
    } finally {
      FlexMemory.zeroize(curRecvCk, nextRecvCk, msgKey)
    }
  }

  private fun skipMessageKeys(session: AirMailRatchetSession, until: Int) {
    val ckB64 = session.recvChainKeyB64 ?: return
    val dhB64 = session.dhRemotePubB64 ?: return
    if (until <= session.recvCount) return
    val delta = until - session.recvCount
    require(delta <= MAX_SKIP_PER_MSG) { "Too many skipped email messages ($delta)" }

    var ck = AirMailPrimitives.b64Decode(ckB64)
    try {
      while (session.recvCount < until) {
        val (nextCk, mk) = kdfChainKey(ck)
        FlexMemory.zeroize(ck)
        ck = nextCk
        if (session.skippedKeys.size >= MAX_SKIPPED_KEYS) {
          val oldest = session.skippedKeys.keys.firstOrNull()
          if (oldest != null) session.skippedKeys.remove(oldest)
        }
        session.skippedKeys["$dhB64:${session.recvCount}"] = AirMailPrimitives.b64Encode(mk)
        FlexMemory.zeroize(mk)
        session.recvCount += 1
      }
      session.recvChainKeyB64 = AirMailPrimitives.b64Encode(ck)
    } finally {
      FlexMemory.zeroize(ck)
    }
  }

  private fun unsealOuterTier2Detailed(
    local: AirMailLocalIdentity,
    envelope: AirMailOuterEnvelope,
    pendingInviteLookup: (inviteId: String) -> AirMailPendingInvite?
  ): Pair<AirMailInnerPacket, Boolean> {
    if (envelope.v == FlexQ1Engine.ENVELOPE_VERSION || envelope.pq2Algo == FlexQ1Engine.PROTOCOL_ID) {
      val res = FlexQ1Engine.unsealEnvelopeDetailed(local, envelope, pendingInviteLookup)
      return res.inner to res.usedPskFallback
    }
    val myOuterPriv = AirMailPrimitives.b64Decode(local.outerX25519PrivB64)
    val ephPub = AirMailPrimitives.b64Decode(envelope.outerEphPubB64)
    var dhSs: ByteArray? = null
    var myPq2Priv: ByteArray? = null
    var pq2Ss: ByteArray? = null
    var ikm: ByteArray? = null
    var outerKey: ByteArray? = null

    try {
      dhSs = AirMailPrimitives.x25519Agree(myOuterPriv, ephPub)
      val outerNonce = AirMailPrimitives.b64Decode(envelope.outerNonceB64)

      val outerAad: ByteArray
      val usedPskFallback: Boolean

      if (envelope.pq2Algo == OUTER_ALGO_PSK_V2) {
        usedPskFallback = true
        val inviteId = envelope.pq2CtB64
        val invite = pendingInviteLookup(inviteId)
          ?: error("Unknown or expired AirMessage Mail invite ($inviteId)")
        pq2Ss = AirMailPrimitives.b64Decode(invite.inviteSecretB64)
        ikm = concat(dhSs, pq2Ss)
        outerKey = AirMailPrimitives.hkdfSha512(
          ikm = ikm,
          salt = envelope.blindTag.toByteArray(Charsets.UTF_8),
          info = "AirMail-Tier2-OuterSeal-v2-PSK|$inviteId".toByteArray(Charsets.UTF_8),
          length = 32
        )
        outerAad = "AM-OUTER|v2|${envelope.blindTag}|$OUTER_ALGO_PSK_V2|$inviteId|${envelope.outerEphPubB64}"
          .toByteArray(Charsets.UTF_8)
      } else {
        usedPskFallback = false
        require(envelope.pq2Algo.equals(local.pq2Algo, ignoreCase = true)) {
          "Legacy PQ2 algorithm mismatch (${envelope.pq2Algo} != ${local.pq2Algo})"
        }
        myPq2Priv = AirMailPrimitives.b64Decode(local.pq2PrivB64)
        val pq2Ct = AirMailPrimitives.b64Decode(envelope.pq2CtB64)
        pq2Ss = AirMailPqRegistry.resolveById(envelope.pq2Algo).decapsulate(myPq2Priv, pq2Ct)
        ikm = concat(dhSs, pq2Ss)
        outerKey = AirMailPrimitives.hkdfSha512(
          ikm = ikm,
          salt = envelope.blindTag.toByteArray(Charsets.UTF_8),
          info = "AirMail-Tier2-OuterSeal-v1|${envelope.pq2Algo}".toByteArray(Charsets.UTF_8),
          length = 32
        )
        outerAad = "AM-OUTER|v1|${envelope.blindTag}|${envelope.pq2Algo}|${envelope.outerEphPubB64}"
          .toByteArray(Charsets.UTF_8)
      }

      val innerBytes = AirMailPrimitives.chachaDecrypt(
        key32 = outerKey,
        nonce12 = outerNonce,
        ciphertext = AirMailPrimitives.b64Decode(envelope.sealedInnerB64),
        aad = outerAad
      )
      val packet = wireJson.decodeFromString(AirMailInnerPacket.serializer(), String(innerBytes, Charsets.UTF_8))
      return packet to usedPskFallback
    } finally {
      FlexMemory.zeroize(myOuterPriv, myPq2Priv, dhSs, pq2Ss, ikm, outerKey)
    }
  }

  private fun buildInitTranscript(
    sessionId: String,
    idX25519Pub: String,
    outerX25519Pub: String,
    pq1Pub: String,
    pq2Pub: String,
    ephPub: String,
    dhPub: String,
    pq1Ct: String
  ): ByteArray =
    "AM-INIT-V1|$sessionId|$idX25519Pub|$outerX25519Pub|$pq1Pub|$pq2Pub|$ephPub|$dhPub|$pq1Ct"
      .toByteArray(Charsets.UTF_8)

  private fun buildInitTranscriptV2(
    sessionId: String,
    inviteId: String,
    inviteSecretB64: String,
    idX25519Pub: String,
    outerX25519Pub: String,
    pq1Pub: String,
    pq2Pub: String,
    ephPub: String,
    dhPub: String
  ): ByteArray =
    "AM-INIT-V2|$sessionId|$inviteId|$inviteSecretB64|$idX25519Pub|$outerX25519Pub|$pq1Pub|$pq2Pub|$ephPub|$dhPub"
      .toByteArray(Charsets.UTF_8)

  private fun buildPqUpgradeTranscript(
    sessionId: String,
    peerEd25519Pub: String,
    pq1Algo: String,
    pq1Pub: String,
    pq2Algo: String,
    pq2Pub: String
  ): ByteArray =
    "AM-PQ-UPGRADE-V1|$sessionId|$peerEd25519Pub|$pq1Algo|$pq1Pub|$pq2Algo|$pq2Pub"
      .toByteArray(Charsets.UTF_8)

  private fun kdfRootKey(rootKey: ByteArray, dhOut: ByteArray, pq1Ss: ByteArray?): Pair<ByteArray, ByteArray> {
    val ikm = if (pq1Ss != null) concat(dhOut, pq1Ss) else dhOut
    val info = if (pq1Ss != null) "AirMail-DR-RK-PQ1-v1" else "AirMail-DR-RK-v1"
    val derived = AirMailPrimitives.hkdfSha512(ikm, rootKey, info.toByteArray(Charsets.UTF_8), 64)
    try {
      return derived.copyOfRange(0, 32) to derived.copyOfRange(32, 64)
    } finally {
      if (ikm !== dhOut) FlexMemory.zeroize(ikm)
      FlexMemory.zeroize(derived)
    }
  }

  private fun kdfChainKey(chainKey: ByteArray): Pair<ByteArray, ByteArray> {
    val rawCk = AirMailPrimitives.hmacSha512(chainKey, byteArrayOf(0x02))
    val rawMk = AirMailPrimitives.hmacSha512(chainKey, byteArrayOf(0x01))
    try {
      return rawCk.copyOfRange(0, 32) to rawMk.copyOfRange(0, 32)
    } finally {
      FlexMemory.zeroize(rawCk, rawMk)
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
