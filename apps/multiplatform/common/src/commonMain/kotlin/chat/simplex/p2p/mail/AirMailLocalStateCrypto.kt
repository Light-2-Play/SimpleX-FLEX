package chat.simplex.p2p.mail

import java.io.File
import java.io.FileOutputStream
import java.nio.ByteBuffer
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.nio.file.attribute.PosixFilePermission

internal expect fun platformWrapStateDek(dek: ByteArray, aad: ByteArray): Pair<Byte, ByteArray>
internal expect fun platformUnwrapStateDek(providerTag: Byte, wrappedDek: ByteArray, aad: ByteArray): ByteArray

/**
 * Authenticated local at-rest encryption for AirMessage Mail & FLEX SQ1 JSON states.
 *
 * Binary container layout (FXLS v1):
 *   [4B magic "FXLS"]
 *   [1B version = 0x01]
 *   [1B providerTag (0x01=AndroidKeystore, 0x02=DesktopKeyfile)]
 *   [2B wrappedDekLen (unsigned big-endian)]
 *   [N B wrappedDek (KEK-wrapped fresh 32-byte DEK)]
 *   [12B payloadNonce]
 *   [M B AES-256-GCM(DEK, payloadNonce, plaintextUtf8, aad = header || purpose)]
 */
object AirMailLocalStateCrypto {
  private val MAGIC = byteArrayOf(0x46, 0x58, 0x4C, 0x53) // "FXLS"
  private const val VERSION: Byte = 0x01
  private const val DEK_BYTES = 32
  private const val NONCE_BYTES = 12
  private const val MIN_WRAPPED_DEK_BYTES = 16
  private const val MAX_WRAPPED_DEK_BYTES = 4096

  fun isEncryptedContainer(bytes: ByteArray): Boolean =
    bytes.size >= 5 &&
      bytes[0] == MAGIC[0] &&
      bytes[1] == MAGIC[1] &&
      bytes[2] == MAGIC[2] &&
      bytes[3] == MAGIC[3]

  /**
   * Reads and decrypts [target].
   * - Automatically migrates legacy plaintext JSON files to encrypted format in place.
   * - Falls back to [target].bak if the primary file was truncated during a crash.
   */
  fun readStateText(target: File, purpose: String): String? {
    val backup = backupFileFor(target)
    if (target.exists()) {
      val primary = readSingleFile(target, purpose, allowLegacyMigration = true)
      if (primary != null) return primary
    }
    if (backup.exists()) {
      val recovered = readSingleFile(backup, purpose, allowLegacyMigration = false)
      if (recovered != null) {
        runCatching { writeStateText(target, purpose, recovered) }
        return recovered
      }
    }
    return null
  }

  /**
   * Encrypts [plaintextJson] with a fresh per-write 256-bit DEK wrapped by the platform Key Vault,
   * fsyncs to a temporary file, rotates the previous encrypted copy to `.bak`, and replaces [target] atomically.
   */
  fun writeStateText(target: File, purpose: String, plaintextJson: String) {
    val parent = target.parentFile ?: error("Missing parent directory for ${target.path}")
    parent.mkdirs()

    val plainBytes = plaintextJson.toByteArray(Charsets.UTF_8)
    val dek = AirMailPrimitives.randomBytes(DEK_BYTES)
    val payloadNonce = AirMailPrimitives.randomBytes(NONCE_BYTES)
    val kekAad = "FXLS-KEK-V1|$purpose".toByteArray(Charsets.UTF_8)

    val containerBytes: ByteArray
    try {
      val (providerTag, wrappedDek) = platformWrapStateDek(dek, kekAad)
      require(wrappedDek.size in MIN_WRAPPED_DEK_BYTES..MAX_WRAPPED_DEK_BYTES) {
        "Unexpected wrapped DEK size (${wrappedDek.size})"
      }

      val headerBuf = ByteBuffer.allocate(4 + 1 + 1 + 2 + wrappedDek.size + NONCE_BYTES)
      headerBuf.put(MAGIC)
      headerBuf.put(VERSION)
      headerBuf.put(providerTag)
      headerBuf.putShort(wrappedDek.size.toShort())
      headerBuf.put(wrappedDek)
      headerBuf.put(payloadNonce)
      val header = headerBuf.array()

      val payloadAad = concat(header, purpose.toByteArray(Charsets.UTF_8))
      val payloadCt = AirMailPrimitives.aesGcmEncrypt(dek, payloadNonce, plainBytes, payloadAad)
      containerBytes = concat(header, payloadCt)
    } finally {
      FlexMemory.zeroize(dek, plainBytes)
    }

    val tmp = File(parent, "${target.name}.tmp")
    val backup = backupFileFor(target)
    try {
      FileOutputStream(tmp).use { fos ->
        fos.write(containerBytes)
        fos.flush()
        runCatching { fos.fd.sync() }
      }
      restrictOwnerOnly(tmp)

      // Keep last known-good encrypted copy as .bak before swapping
      if (target.exists()) {
        val prevHead = runCatching {
          target.inputStream().use { inp -> ByteArray(5).also { inp.read(it) } }
        }.getOrNull()
        if (prevHead != null && isEncryptedContainer(prevHead)) {
          runCatching {
            Files.copy(target.toPath(), backup.toPath(), StandardCopyOption.REPLACE_EXISTING)
            restrictOwnerOnly(backup)
          }
        }
      }

      moveReplacing(tmp, target)
      restrictOwnerOnly(target)
    } catch (t: Throwable) {
      runCatching { tmp.delete() }
      throw t
    }
  }

  private fun readSingleFile(file: File, purpose: String, allowLegacyMigration: Boolean): String? {
    val raw = runCatching { file.readBytes() }.getOrNull() ?: return null
    if (raw.isEmpty()) return null

    if (isEncryptedContainer(raw)) {
      return runCatching { decryptContainer(raw, purpose) }.getOrNull()
    }

    // Backward-compatible auto-migration from legacy plaintext JSON
    val legacyText = String(raw, Charsets.UTF_8)
    val trimmed = legacyText.trimStart()
    if (!trimmed.startsWith("{")) return null

    if (allowLegacyMigration) {
      runCatching { writeStateText(file, purpose, legacyText) }
    }
    return legacyText
  }

  private fun decryptContainer(raw: ByteArray, purpose: String): String {
    require(raw.size >= 8 + MIN_WRAPPED_DEK_BYTES + NONCE_BYTES + 16) {
      "Encrypted state container too short"
    }
    require(raw[4] == VERSION) { "Unsupported FXLS container version: ${raw[4]}" }

    val providerTag = raw[5]
    val wrappedLen = ((raw[6].toInt() and 0xFF) shl 8) or (raw[7].toInt() and 0xFF)
    require(wrappedLen in MIN_WRAPPED_DEK_BYTES..MAX_WRAPPED_DEK_BYTES) {
      "Invalid wrapped DEK length: $wrappedLen"
    }

    val headerLen = 8 + wrappedLen + NONCE_BYTES
    require(headerLen + 16 <= raw.size) { "Truncated FXLS state container" }

    val header = raw.copyOfRange(0, headerLen)
    val wrappedDek = raw.copyOfRange(8, 8 + wrappedLen)
    val payloadNonce = raw.copyOfRange(8 + wrappedLen, headerLen)
    val payloadCt = raw.copyOfRange(headerLen, raw.size)

    val kekAad = "FXLS-KEK-V1|$purpose".toByteArray(Charsets.UTF_8)
    val dek = platformUnwrapStateDek(providerTag, wrappedDek, kekAad)
    var plainBytes: ByteArray? = null
    try {
      require(dek.size == DEK_BYTES) { "Invalid unwrapped DEK length" }
      val payloadAad = concat(header, purpose.toByteArray(Charsets.UTF_8))
      plainBytes = AirMailPrimitives.aesGcmDecrypt(dek, payloadNonce, payloadCt, payloadAad)
      return String(plainBytes, Charsets.UTF_8)
    } finally {
      FlexMemory.zeroize(dek, plainBytes)
    }
  }

  private fun backupFileFor(target: File): File = File(target.parentFile, "${target.name}.bak")

  private fun moveReplacing(src: File, dst: File) {
    val moved = runCatching {
      Files.move(src.toPath(), dst.toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
      true
    }.recoverCatching {
      Files.move(src.toPath(), dst.toPath(), StandardCopyOption.REPLACE_EXISTING)
      true
    }.getOrDefault(false)

    if (!moved) {
      if (dst.exists()) dst.delete()
      if (!src.renameTo(dst)) {
        dst.writeBytes(src.readBytes())
        src.delete()
      }
    }
  }

  internal fun restrictOwnerOnly(file: File) {
    runCatching {
      file.setReadable(false, false)
      file.setReadable(true, true)
      file.setWritable(false, false)
      file.setWritable(true, true)
      file.setExecutable(false, false)
    }
    runCatching {
      Files.setPosixFilePermissions(
        file.toPath(),
        setOf(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE)
      )
    }
  }

  private fun concat(a: ByteArray, b: ByteArray): ByteArray {
    val out = ByteArray(a.size + b.size)
    System.arraycopy(a, 0, out, 0, a.size)
    System.arraycopy(b, 0, out, a.size, b.size)
    return out
  }
}
