package chat.simplex.p2p

import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.security.MessageDigest

/**
 * AirMessage Security Standard v1 (AMSS-v1)
 * Единый детерминированный код сверки ключей и защита от MITM (TOFU Key Pinning).
 */
object AirMessageSecurity {
  const val STANDARD_ID = "AMSS-v1"
  private const val DOMAIN_IDENTITY = "AirMessage-Security-Standard-v1:identity"
  private const val DOMAIN_SESSION = "AirMessage-Security-Standard-v1:session"
  private const val VERIFY_URI_PREFIX = "airverify://v1/"

  // Ровно 64 однозначных кроссплатформенных эмодзи (6 бит на символ -> 0 перекоса по модулю)
  private val SAS_EMOJIS = listOf(
    "🔑", "🛡️", "🔒", "⚡", "🔥", "❄️", "🌊", "🌙",
    "☀️", "⭐", "🍀", "🌵", "🌲", "🍄", "🌸", "🍎",
    "🍋", "🍉", "🍇", "🍒", "🦊", "🐺", "🦁", "🐯",
    "🐻", "🐼", "🦉", "🦅", "🐬", "🐳", "🐙", "🦋",
    "🚀", "⚓", "🧭", "🎸", "🎯", "🎲", "💎", "👑",
    "🎈", "🔔", "💡", "🧲", "🔭", "🔬", "⚖️", "⏳",
    "🏔️", "🌋", "🏝️", "🏰", "🌉", "🚂", "⛵", "✈️",
    "🛸", "🪐", "🌈", "☄️", "🎵", "📚", "🧰", "🪁"
  )

  data class SafetyCode(
    val standard: String = STANDARD_ID,
    val digest: ByteArray,
    val numeric60: String,      // 12 групп по 5 цифр (формат Signal/SimpleX)
    val emojiSas: String,       // 6 эмодзи для быстрой сверки (36 бит)
    val hexFingerprint: String, // 8 групп по 4 hex-символа (128 бит)
    val qrVerifyUri: String,    // airverify://v1/<hex> для сверки через QR
    val sessionBound: Boolean   // true, если привязан хэш активного ML-KEM-768 handshake
  )

  enum class KeyPinCheck {
    FIRST_SEEN, // Первое соединение: ключи нужно сохранить (закрепить)
    MATCHED,    // Ключи совпадают с закреплёнными
    CHANGED     // ВНИМАНИЕ: ключи изменились (возможна MITM-атака или переустановка у собеседника)
  }

  /**
   * Вычисляет единый секретный код безопасности AMSS-v1.
   * Возвращает null, если ключи собеседника ещё не получены после рукопожатия.
   */
  fun computeSafetyCode(
    myEd25519Pub: ByteArray,
    myX25519Pub: ByteArray,
    peerEd25519Pub: ByteArray,
    peerX25519Pub: ByteArray,
    dhtSecret: ByteArray,
    sessionTranscriptHash: ByteArray? = null
  ): SafetyCode? {
    if (myEd25519Pub.size != 32 || myX25519Pub.size != 32) return null
    if (peerEd25519Pub.size != 32 || peerX25519Pub.size != 32) return null
    if (dhtSecret.size < 32) return null

    val myBlob = myEd25519Pub + myX25519Pub
    val peerBlob = peerEd25519Pub + peerX25519Pub
    val (lowId, highId) = if (compareUnsigned(myBlob, peerBlob) <= 0) {
      myBlob to peerBlob
    } else {
      peerBlob to myBlob
    }

    val identityDigest = sha256Structured(
      DOMAIN_IDENTITY.toByteArray(Charsets.UTF_8),
      lowId,
      highId,
      dhtSecret
    )

    val hasSession = sessionTranscriptHash != null && sessionTranscriptHash.size == 32
    val finalDigest = if (hasSession) {
      sha256Structured(
        DOMAIN_SESSION.toByteArray(Charsets.UTF_8),
        identityDigest,
        sessionTranscriptHash!!
      )
    } else {
      identityDigest
    }

    return SafetyCode(
      digest = finalDigest,
      numeric60 = formatNumeric60(finalDigest),
      emojiSas = formatEmojiSas(finalDigest),
      hexFingerprint = formatHexGrouped(finalDigest, bytesCount = 16),
      qrVerifyUri = VERIFY_URI_PREFIX + toHex(finalDigest),
      sessionBound = hasSession
    )
  }

  /**
   * Проверка закреплённых ключей (TOFU) для обнаружения подмены ключей (MITM).
   */
  fun checkPinnedKeys(
    savedEd25519Pub: ByteArray,
    savedX25519Pub: ByteArray,
    incomingEd25519Pub: ByteArray,
    incomingX25519Pub: ByteArray
  ): KeyPinCheck {
    if (incomingEd25519Pub.size != 32 || incomingX25519Pub.size != 32) {
      return KeyPinCheck.CHANGED
    }
    if (savedEd25519Pub.isEmpty() && savedX25519Pub.isEmpty()) {
      return KeyPinCheck.FIRST_SEEN
    }
    val edOk = MessageDigest.isEqual(savedEd25519Pub, incomingEd25519Pub)
    val xOk = MessageDigest.isEqual(savedX25519Pub, incomingX25519Pub)
    return if (edOk && xOk) KeyPinCheck.MATCHED else KeyPinCheck.CHANGED
  }

  /**
   * Проверяет отсканированный QR или вставленную строку в constant-time:
   * - `airverify://v1/<64 hex>` (256 бит)
   * - 60-значный цифровой код (`numeric60`)
   * - 32-символьный hex-отпечаток (`hexFingerprint`, 128 бит)
   */
  fun verifyScannedCode(localCode: SafetyCode, scannedText: String): Boolean {
    val trimmed = scannedText.trim()
    if (trimmed.startsWith(VERIFY_URI_PREFIX, ignoreCase = true)) {
      val hexPart = trimmed.substring(VERIFY_URI_PREFIX.length).trim()
      val remoteDigest = fromHexOrNull(hexPart, expectedBytes = 32) ?: return false
      return MessageDigest.isEqual(localCode.digest, remoteDigest)
    }

    val digitsOnly = trimmed.filter { it.isDigit() }
    val localDigits = localCode.numeric60.filter { it.isDigit() }
    if (digitsOnly.length == 60 && trimmed.all { it.isDigit() || it.isWhitespace() || it == '-' }) {
      return MessageDigest.isEqual(
        digitsOnly.toByteArray(Charsets.US_ASCII),
        localDigits.toByteArray(Charsets.US_ASCII)
      )
    }

    val hexOnly = trimmed.filter { it.isLetterOrDigit() }
    if (hexOnly.length == 32) {
      val remotePrefix = fromHexOrNull(hexOnly, expectedBytes = 16) ?: return false
      return MessageDigest.isEqual(localCode.digest.copyOf(16), remotePrefix)
    }

    if (hexOnly.length == 64) {
      val remoteFull = fromHexOrNull(hexOnly, expectedBytes = 32) ?: return false
      return MessageDigest.isEqual(localCode.digest, remoteFull)
    }

    return false
  }

  private fun sha256Structured(vararg parts: ByteArray): ByteArray {
    val baos = ByteArrayOutputStream()
    DataOutputStream(baos).use { out ->
      for (part in parts) {
        out.writeInt(part.size)
        out.write(part)
      }
    }
    return MessageDigest.getInstance("SHA-256").digest(baos.toByteArray())
  }

  private fun formatNumeric60(digest: ByteArray): String {
    val md = MessageDigest.getInstance("SHA-256")
    val b1 = md.digest(digest + byteArrayOf(0x01))
    val b2 = md.digest(digest + byteArrayOf(0x02))
    val expanded = b1 + b2

    val groups = ArrayList<String>(12)
    for (i in 0 until 12) {
      val off = i * 5
      val v = ((expanded[off].toLong() and 0xFFL) shl 32) or
        ((expanded[off + 1].toLong() and 0xFFL) shl 24) or
        ((expanded[off + 2].toLong() and 0xFFL) shl 16) or
        ((expanded[off + 3].toLong() and 0xFFL) shl 8) or
        (expanded[off + 4].toLong() and 0xFFL)
      groups.add("%05d".format(v % 100_000L))
    }
    return groups.chunked(4).joinToString("\n") { it.joinToString(" ") }
  }

  private fun formatEmojiSas(digest: ByteArray): String {
    val indices = IntArray(6) { i -> digest[i].toInt() and 0x3F }
    return indices.joinToString(" ") { SAS_EMOJIS[it] }
  }

  private fun formatHexGrouped(digest: ByteArray, bytesCount: Int): String =
    digest.take(bytesCount).chunked(2).joinToString(" ") { pair ->
      pair.joinToString("") { b -> "%02X".format(b.toInt() and 0xFF) }
    }

  private fun compareUnsigned(a: ByteArray, b: ByteArray): Int {
    val minLen = minOf(a.size, b.size)
    for (i in 0 until minLen) {
      val va = a[i].toInt() and 0xFF
      val vb = b[i].toInt() and 0xFF
      if (va != vb) return va - vb
    }
    return a.size - b.size
  }

  private fun toHex(bytes: ByteArray): String =
    bytes.joinToString("") { "%02x".format(it.toInt() and 0xFF) }

  private fun isHexChar(c: Char): Boolean =
    (c in '0'..'9') || (c in 'a'..'f') || (c in 'A'..'F')

  private fun fromHexOrNull(hex: String, expectedBytes: Int): ByteArray? {
    if (hex.length != expectedBytes * 2 || !hex.all(::isHexChar)) return null
    return runCatching {
      ByteArray(expectedBytes) { i ->
        hex.substring(i * 2, i * 2 + 2).toInt(16).toByte()
      }
    }.getOrNull()
  }
}
