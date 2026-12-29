package chat.simplex.p2p.mail

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import org.bouncycastle.crypto.digests.SHA512Digest
import org.bouncycastle.crypto.generators.PKCS5S2ParametersGenerator
import org.bouncycastle.crypto.params.KeyParameter
import java.security.SecureRandom
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.PBEKeySpec

@Serializable
data class AirMailInviteImapBootstrap(
  val email: String,
  val username: String,
  val appPassword: String,
  val imapHost: String,
  val imapPort: Int = 993,
  val draftsFolderOverride: String = "",
  val maxChunkBytes: Int = AirMailChunker.DEFAULT_RAW_CHUNK_BYTES
)

@Serializable
data class AirMailInviteV3Payload(
  val v: Int = 3,
  val compactInvite: AirMailCompactInvite,
  val imap: AirMailInviteImapBootstrap? = null,
  val channelScopeId: String = "",
  val defaultStealthPreset: AirMailStealthPreset = AirMailStealthPreset.OFF,
  val createdAtMs: Long = System.currentTimeMillis(),
  val expiresAtMs: Long = 0L
)

@Serializable
data class AirMailSealedInviteV3(
  val v: Int = 3,
  val alg: String = "FLEX-SQ1-Q1",
  val mode: String = MODE_PIN, // PIN (passphrase/unlock code) | LINK (embedded ephemeral key)
  val kdfIter: Int = DEFAULT_KDF_ITERATIONS,
  val saltB64: String,
  val linkKeyB64: String? = null,
  val ciphertextB64: String
) {
  companion object {
    const val MODE_PIN = "PIN"
    const val MODE_LINK = "LINK"
    const val DEFAULT_KDF_ITERATIONS = 120_000
  }
}

/**
 * Seals and unseals AirMessage Mail v3 invite links with FLEX SQ1 / Q1 2-Tier AEAD:
 *   Tier 1 (Inner): AES-256-GCM
 *   Tier 2 (Outer): ChaCha20-Poly1305 (independent derived key & nonce)
 */
object AirMailInviteCrypto {
  private const val UNLOCK_ALPHABET = "ABCDEFGHJKLMNPQRSTUVWXYZ23456789"
  private const val AAD_INNER = "FLEX-SQ1-Q1|INVITE-V3|L1"
  private const val AAD_OUTER = "FLEX-SQ1-Q1|INVITE-V3|L2"
  private const val MAX_INVITE_URI_CHARS = 32_768
  private val rng = SecureRandom()

  private val inviteJson = Json {
    ignoreUnknownKeys = true
    encodeDefaults = true
  }

  /**
   * Generates a 12-character out-of-band unlock code (60 bits of entropy, e.g. "K7M9-P4X2-R8Q3").
   */
  fun generateUnlockCode(): String {
    val sb = StringBuilder(14)
    for (i in 0 until 12) {
      if (i == 4 || i == 8) sb.append('-')
      sb.append(UNLOCK_ALPHABET[rng.nextInt(UNLOCK_ALPHABET.length)])
    }
    return sb.toString()
  }

  /**
   * Normalizes generated 8- or 12-character unlock codes (ignores spaces/dashes/case),
   * while preserving exact string for custom passphrases.
   */
  private fun normalizeSecret(raw: String): String {
    val trimmed = raw.trim()
    val stripped = trimmed.replace("-", "").replace(" ", "")
    return if ((stripped.length == 8 || stripped.length == 12) && stripped.all { it.isLetterOrDigit() }) {
      stripped.uppercase()
    } else {
      trimmed
    }
  }

  fun sealInviteV3(
    payload: AirMailInviteV3Payload,
    passphrase: String?
  ): Pair<String, String?> {
    val plainBytes = inviteJson.encodeToString(AirMailInviteV3Payload.serializer(), payload)
      .toByteArray(Charsets.UTF_8)
    val salt = AirMailPrimitives.randomBytes(32)

    val cleanPass = passphrase?.trim().orEmpty()
    var masterSecret: ByteArray? = null
    var innerKey: ByteArray? = null
    var innerNonce: ByteArray? = null
    var outerKey: ByteArray? = null
    var outerNonce: ByteArray? = null
    var tier1: ByteArray? = null

    try {
      val (mode, secretBytes, embeddedKeyB64, kdfIter) = if (cleanPass.isNotEmpty()) {
        val norm = normalizeSecret(cleanPass)
        val stretched = stretchPassphrase(norm, salt, AirMailSealedInviteV3.DEFAULT_KDF_ITERATIONS)
        Quad(AirMailSealedInviteV3.MODE_PIN, stretched, null, AirMailSealedInviteV3.DEFAULT_KDF_ITERATIONS)
      } else {
        val ephem = AirMailPrimitives.randomBytes(32)
        Quad(AirMailSealedInviteV3.MODE_LINK, ephem, AirMailPrimitives.b64Encode(ephem), 0)
      }
      masterSecret = secretBytes

      val innerPair = deriveTierKeyNonce(masterSecret, salt, "FLEX-SQ1-INVITE-L1")
      innerKey = innerPair.first
      innerNonce = innerPair.second
      val outerPair = deriveTierKeyNonce(masterSecret, salt, "FLEX-SQ1-INVITE-L2")
      outerKey = outerPair.first
      outerNonce = outerPair.second

      tier1 = AirMailPrimitives.aesGcmEncrypt(
        innerKey,
        innerNonce,
        plainBytes,
        AAD_INNER.toByteArray(Charsets.UTF_8)
      )
      val tier2 = AirMailPrimitives.chachaEncrypt(
        outerKey,
        outerNonce,
        tier1,
        AAD_OUTER.toByteArray(Charsets.UTF_8)
      )

      val sealed = AirMailSealedInviteV3(
        v = 3,
        alg = "FLEX-SQ1-Q1",
        mode = mode,
        kdfIter = kdfIter,
        saltB64 = AirMailPrimitives.b64Encode(salt),
        linkKeyB64 = embeddedKeyB64,
        ciphertextB64 = AirMailPrimitives.b64Encode(tier2)
      )

      val sealedBytes = inviteJson.encodeToString(AirMailSealedInviteV3.serializer(), sealed)
        .toByteArray(Charsets.UTF_8)
      val uri = AirMailManager.INVITE_PREFIX_V3 + AirMailPrimitives.b64Encode(sealedBytes)
      return uri to cleanPass.ifEmpty { null }
    } finally {
      FlexMemory.zeroize(plainBytes, masterSecret, innerKey, innerNonce, outerKey, outerNonce, tier1)
    }
  }

  fun requiresPassphrase(rawUri: String): Boolean {
    val sealed = parseSealed(rawUri) ?: return false
    return sealed.mode == AirMailSealedInviteV3.MODE_PIN
  }

  fun unsealInviteV3(rawUri: String, passphrase: String?): AirMailInviteV3Payload {
    val sealed = parseSealed(rawUri) ?: error("Invalid AirMessage Mail v3 invite format")
    require(sealed.v == 3 && sealed.alg == "FLEX-SQ1-Q1") {
      "Unsupported AirMessage Mail invite version or algorithm"
    }
    val salt = AirMailPrimitives.b64Decode(sealed.saltB64)
    require(salt.size == 32) { "Invalid FLEX SQ1 invite salt" }
    val tier2 = AirMailPrimitives.b64Decode(sealed.ciphertextB64)
    require(tier2.size >= 32) { "Truncated FLEX SQ1 invite payload" }

    var masterSecret: ByteArray? = null
    var outerKey: ByteArray? = null
    var outerNonce: ByteArray? = null
    var innerKey: ByteArray? = null
    var innerNonce: ByteArray? = null
    var tier1: ByteArray? = null
    var plainBytes: ByteArray? = null

    try {
      masterSecret = when (sealed.mode) {
        AirMailSealedInviteV3.MODE_PIN -> {
          val rawPass = passphrase?.trim().orEmpty()
          require(rawPass.isNotEmpty()) { "Unlock code / passphrase required to decrypt FLEX SQ1 invite" }
          val iter = sealed.kdfIter.coerceIn(60_000, 600_000)
          stretchPassphrase(normalizeSecret(rawPass), salt, iter)
        }
        AirMailSealedInviteV3.MODE_LINK -> {
          val keyB64 = sealed.linkKeyB64 ?: error("Missing ephemeral link key")
          AirMailPrimitives.b64Decode(keyB64).also {
            require(it.size == 32) { "Invalid ephemeral link key size" }
          }
        }
        else -> error("Unsupported invite protection mode: ${sealed.mode}")
      }

      val outerPair = deriveTierKeyNonce(masterSecret, salt, "FLEX-SQ1-INVITE-L2")
      outerKey = outerPair.first
      outerNonce = outerPair.second
      val innerPair = deriveTierKeyNonce(masterSecret, salt, "FLEX-SQ1-INVITE-L1")
      innerKey = innerPair.first
      innerNonce = innerPair.second

      tier1 = try {
        AirMailPrimitives.chachaDecrypt(outerKey, outerNonce, tier2, AAD_OUTER.toByteArray(Charsets.UTF_8))
      } catch (_: Throwable) {
        error("Invalid unlock code or corrupted FLEX SQ1 invite")
      }

      plainBytes = try {
        AirMailPrimitives.aesGcmDecrypt(innerKey, innerNonce, tier1, AAD_INNER.toByteArray(Charsets.UTF_8))
      } catch (_: Throwable) {
        error("Invalid unlock code or tampered invite payload")
      }

      val payload = inviteJson.decodeFromString(
        AirMailInviteV3Payload.serializer(),
        String(plainBytes, Charsets.UTF_8)
      )
      if (payload.expiresAtMs > 0L && System.currentTimeMillis() > payload.expiresAtMs) {
        error("This AirMessage Mail invite link has expired")
      }
      return payload
    } finally {
      FlexMemory.zeroize(masterSecret, outerKey, outerNonce, innerKey, innerNonce, tier1, plainBytes)
    }
  }

  private fun parseSealed(rawUri: String): AirMailSealedInviteV3? {
    val trimmed = rawUri.trim()
    if (trimmed.length > MAX_INVITE_URI_CHARS) return null
    if (!trimmed.startsWith(AirMailManager.INVITE_PREFIX_V3, ignoreCase = true)) return null
    val b64 = trimmed.substring(AirMailManager.INVITE_PREFIX_V3.length)
    return runCatching {
      val jsonStr = String(AirMailPrimitives.b64Decode(b64), Charsets.UTF_8)
      inviteJson.decodeFromString(AirMailSealedInviteV3.serializer(), jsonStr)
    }.getOrNull()
  }

  /**
   * Full-strength PBKDF2-HMAC-SHA512 using JCA with BouncyCastle lightweight API fallback
   * (zero weak SHA-256 fallback).
   */
  private fun stretchPassphrase(pass: String, salt: ByteArray, iterations: Int): ByteArray {
    val chars = pass.toCharArray()
    try {
      return runCatching {
        val spec = PBEKeySpec(chars, salt, iterations, 256)
        try {
          SecretKeyFactory.getInstance("PBKDF2WithHmacSHA512").generateSecret(spec).encoded
        } finally {
          spec.clearPassword()
        }
      }.getOrElse {
        val passBytes = pass.toByteArray(Charsets.UTF_8)
        try {
          val gen = PKCS5S2ParametersGenerator(SHA512Digest())
          gen.init(passBytes, salt, iterations)
          (gen.generateDerivedMacParameters(256) as KeyParameter).key
        } finally {
          FlexMemory.zeroize(passBytes)
        }
      }
    } finally {
      chars.fill('\u0000')
    }
  }

  private fun deriveTierKeyNonce(master: ByteArray, salt: ByteArray, label: String): Pair<ByteArray, ByteArray> {
    val derived = AirMailPrimitives.hkdfSha512(master, salt, label.toByteArray(Charsets.UTF_8), 44)
    try {
      return derived.copyOfRange(0, 32) to derived.copyOfRange(32, 44)
    } finally {
      FlexMemory.zeroize(derived)
    }
  }

  private data class Quad<A, B, C, D>(val first: A, val second: B, val third: C, val fourth: D)
}
