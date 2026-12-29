package chat.simplex.p2p.mail

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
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
  private val rng = SecureRandom()

  private val inviteJson = Json {
    ignoreUnknownKeys = true
    encodeDefaults = true
  }

  /**
   * Generates a human-friendly 8-character out-of-band unlock code (e.g. "K7M9-P4X2").
   */
  fun generateUnlockCode(): String {
    val sb = StringBuilder(9)
    for (i in 0 until 8) {
      if (i == 4) sb.append('-')
      sb.append(UNLOCK_ALPHABET[rng.nextInt(UNLOCK_ALPHABET.length)])
    }
    return sb.toString()
  }

  /**
   * Normalizes user-entered unlock codes (ignores spaces/dashes and case for generated codes,
   * preserves exact string for longer custom passphrases).
   */
  private fun normalizeSecret(raw: String): String {
    val trimmed = raw.trim()
    val stripped = trimmed.replace("-", "").replace(" ", "")
    return if (stripped.length == 8 && stripped.all { it.isLetterOrDigit() }) {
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
    val (mode, masterSecret, embeddedKeyB64, kdfIter) = if (cleanPass.isNotEmpty()) {
      val norm = normalizeSecret(cleanPass)
      val stretched = stretchPassphrase(norm, salt, AirMailSealedInviteV3.DEFAULT_KDF_ITERATIONS)
      Quad(AirMailSealedInviteV3.MODE_PIN, stretched, null, AirMailSealedInviteV3.DEFAULT_KDF_ITERATIONS)
    } else {
      val ephem = AirMailPrimitives.randomBytes(32)
      Quad(AirMailSealedInviteV3.MODE_LINK, ephem, AirMailPrimitives.b64Encode(ephem), 0)
    }

    val (innerKey, innerNonce) = deriveTierKeyNonce(masterSecret, salt, "FLEX-SQ1-INVITE-L1")
    val (outerKey, outerNonce) = deriveTierKeyNonce(masterSecret, salt, "FLEX-SQ1-INVITE-L2")

    val tier1 = AirMailPrimitives.aesGcmEncrypt(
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
  }

  fun requiresPassphrase(rawUri: String): Boolean {
    val sealed = parseSealed(rawUri) ?: return false
    return sealed.mode == AirMailSealedInviteV3.MODE_PIN
  }

  fun unsealInviteV3(rawUri: String, passphrase: String?): AirMailInviteV3Payload {
    val sealed = parseSealed(rawUri) ?: error("Invalid AirMessage Mail v3 invite format")
    val salt = AirMailPrimitives.b64Decode(sealed.saltB64)
    val tier2 = AirMailPrimitives.b64Decode(sealed.ciphertextB64)

    val masterSecret = when (sealed.mode) {
      AirMailSealedInviteV3.MODE_PIN -> {
        val rawPass = passphrase?.trim().orEmpty()
        require(rawPass.isNotEmpty()) { "Unlock code / passphrase required to decrypt FLEX SQ1 invite" }
        val iter = sealed.kdfIter.coerceIn(10_000, 600_000)
        stretchPassphrase(normalizeSecret(rawPass), salt, iter)
      }
      AirMailSealedInviteV3.MODE_LINK -> {
        val keyB64 = sealed.linkKeyB64 ?: error("Missing ephemeral link key")
        AirMailPrimitives.b64Decode(keyB64)
      }
      else -> error("Unsupported invite protection mode: ${sealed.mode}")
    }

    val (outerKey, outerNonce) = deriveTierKeyNonce(masterSecret, salt, "FLEX-SQ1-INVITE-L2")
    val (innerKey, innerNonce) = deriveTierKeyNonce(masterSecret, salt, "FLEX-SQ1-INVITE-L1")

    val tier1 = try {
      AirMailPrimitives.chachaDecrypt(outerKey, outerNonce, tier2, AAD_OUTER.toByteArray(Charsets.UTF_8))
    } catch (_: Throwable) {
      error("Invalid unlock code or corrupted FLEX SQ1 invite")
    }

    val plainBytes = try {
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
  }

  private fun parseSealed(rawUri: String): AirMailSealedInviteV3? {
    val trimmed = rawUri.trim()
    if (!trimmed.startsWith(AirMailManager.INVITE_PREFIX_V3, ignoreCase = true)) return null
    val b64 = trimmed.substring(AirMailManager.INVITE_PREFIX_V3.length)
    return runCatching {
      val jsonStr = String(AirMailPrimitives.b64Decode(b64), Charsets.UTF_8)
      inviteJson.decodeFromString(AirMailSealedInviteV3.serializer(), jsonStr)
    }.getOrNull()
  }

  private fun stretchPassphrase(pass: String, salt: ByteArray, iterations: Int): ByteArray {
    return runCatching {
      val spec = PBEKeySpec(pass.toCharArray(), salt, iterations, 256)
      SecretKeyFactory.getInstance("PBKDF2WithHmacSHA512").generateSecret(spec).encoded
    }.recoverCatching {
      val spec = PBEKeySpec(pass.toCharArray(), salt, iterations, 256)
      SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).encoded
    }.getOrElse {
      // Pure HKDF fallback if JCA PBKDF2 provider is unavailable
      var acc = AirMailPrimitives.hkdfSha512(
        pass.toByteArray(Charsets.UTF_8),
        salt,
        "FLEX-SQ1-FALLBACK".toByteArray(Charsets.UTF_8),
        32
      )
      repeat(2048) {
        acc = AirMailPrimitives.sha256(acc + salt)
      }
      acc
    }
  }

  private fun deriveTierKeyNonce(master: ByteArray, salt: ByteArray, label: String): Pair<ByteArray, ByteArray> {
    val derived = AirMailPrimitives.hkdfSha512(master, salt, label.toByteArray(Charsets.UTF_8), 44)
    return derived.copyOfRange(0, 32) to derived.copyOfRange(32, 44)
  }

  private data class Quad<A, B, C, D>(val first: A, val second: B, val third: C, val fourth: D)
}
