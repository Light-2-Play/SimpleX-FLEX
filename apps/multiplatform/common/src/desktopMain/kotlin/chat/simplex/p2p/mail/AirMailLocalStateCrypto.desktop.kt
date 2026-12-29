package chat.simplex.p2p.mail

import chat.simplex.common.platform.getAppFilePath
import java.io.File
import java.io.FileOutputStream

private const val PROVIDER_DESKTOP_KEYFILE: Byte = 0x02
private val desktopKeyLock = Any()

private fun desktopKekFile(): File =
  File(getAppFilePath("flex_settings_dir/.keystore")).apply { mkdirs() }
    .let { File(it, "flex_local_kek.bin") }

private fun loadOrCreateDesktopKek(): ByteArray = synchronized(desktopKeyLock) {
  val f = desktopKekFile()
  if (f.exists()) {
    val existing = runCatching { f.readBytes() }.getOrNull()
    if (existing != null && existing.size == 32) {
      return existing
    }
  }
  val fresh = AirMailPrimitives.randomBytes(32)
  val tmp = File(f.parentFile, "${f.name}.tmp")
  FileOutputStream(tmp).use { fos ->
    fos.write(fresh)
    fos.flush()
    runCatching { fos.fd.sync() }
  }
  AirMailLocalStateCrypto.restrictOwnerOnly(tmp)
  if (f.exists()) f.delete()
  if (!tmp.renameTo(f)) {
    f.writeBytes(fresh)
    tmp.delete()
  }
  AirMailLocalStateCrypto.restrictOwnerOnly(f)
  fresh
}

internal actual fun platformWrapStateDek(dek: ByteArray, aad: ByteArray): Pair<Byte, ByteArray> {
  val kek = loadOrCreateDesktopKek()
  try {
    val iv = AirMailPrimitives.randomBytes(12)
    val ct = AirMailPrimitives.aesGcmEncrypt(kek, iv, dek, aad)
    val wrapped = ByteArray(iv.size + ct.size)
    System.arraycopy(iv, 0, wrapped, 0, iv.size)
    System.arraycopy(ct, 0, wrapped, iv.size, ct.size)
    return PROVIDER_DESKTOP_KEYFILE to wrapped
  } finally {
    FlexMemory.zeroize(kek)
  }
}

internal actual fun platformUnwrapStateDek(providerTag: Byte, wrappedDek: ByteArray, aad: ByteArray): ByteArray {
  require(providerTag == PROVIDER_DESKTOP_KEYFILE) {
    "Unsupported local state key provider on Desktop: $providerTag"
  }
  require(wrappedDek.size > 12 + 16) { "Truncated wrapped DEK" }

  val kek = loadOrCreateDesktopKek()
  try {
    val iv = wrappedDek.copyOfRange(0, 12)
    val ct = wrappedDek.copyOfRange(12, wrappedDek.size)
    return AirMailPrimitives.aesGcmDecrypt(kek, iv, ct, aad)
  } finally {
    FlexMemory.zeroize(kek)
  }
}
