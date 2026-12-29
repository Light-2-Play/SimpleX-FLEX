package chat.simplex.p2p.mail

import android.os.Build
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

private const val ANDROID_KEYSTORE_PROVIDER = "AndroidKeyStore"
private const val ANDROID_KEK_ALIAS = "simplex_flex_airmail_state_kek_v1"
private const val PROVIDER_ANDROID_KEYSTORE: Byte = 0x01
private val androidKeyLock = Any()

private fun getOrCreateAndroidKek(): SecretKey = synchronized(androidKeyLock) {
  val ks = KeyStore.getInstance(ANDROID_KEYSTORE_PROVIDER).apply { load(null) }
  val existing = runCatching { ks.getKey(ANDROID_KEK_ALIAS, null) as? SecretKey }.getOrNull()
  if (existing != null) return existing

  // Prefer hardware StrongBox (e.g., Titan M2 on Pixel) with seamless fallback to hardware TEE
  if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
    runCatching { generateAndroidKek(useStrongBox = true) }.getOrNull()?.let { return it }
    runCatching { if (ks.containsAlias(ANDROID_KEK_ALIAS)) ks.deleteEntry(ANDROID_KEK_ALIAS) }
  }
  generateAndroidKek(useStrongBox = false)
}

private fun generateAndroidKek(useStrongBox: Boolean): SecretKey {
  val keyGen = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, ANDROID_KEYSTORE_PROVIDER)
  val specBuilder = KeyGenParameterSpec.Builder(
    ANDROID_KEK_ALIAS,
    KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT
  )
    .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
    .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
    .setKeySize(256)
    .setRandomizedEncryptionRequired(true)

  if (useStrongBox && Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
    specBuilder.setIsStrongBoxBacked(true)
  }

  keyGen.init(specBuilder.build())
  return keyGen.generateKey()
}

internal actual fun platformWrapStateDek(dek: ByteArray, aad: ByteArray): Pair<Byte, ByteArray> {
  val kek = getOrCreateAndroidKek()
  val cipher = Cipher.getInstance("AES/GCM/NoPadding")
  cipher.init(Cipher.ENCRYPT_MODE, kek)
  if (aad.isNotEmpty()) cipher.updateAAD(aad)
  val ct = cipher.doFinal(dek)
  val iv = cipher.iv
  require(iv != null && iv.size == 12) { "Android Keystore returned invalid GCM IV" }

  val wrapped = ByteArray(iv.size + ct.size)
  System.arraycopy(iv, 0, wrapped, 0, iv.size)
  System.arraycopy(ct, 0, wrapped, iv.size, ct.size)
  return PROVIDER_ANDROID_KEYSTORE to wrapped
}

internal actual fun platformUnwrapStateDek(providerTag: Byte, wrappedDek: ByteArray, aad: ByteArray): ByteArray {
  require(providerTag == PROVIDER_ANDROID_KEYSTORE) {
    "Unsupported local state key provider on Android: $providerTag"
  }
  require(wrappedDek.size > 12 + 16) { "Truncated wrapped DEK" }

  val kek = getOrCreateAndroidKek()
  val iv = wrappedDek.copyOfRange(0, 12)
  val ct = wrappedDek.copyOfRange(12, wrappedDek.size)

  val cipher = Cipher.getInstance("AES/GCM/NoPadding")
  cipher.init(Cipher.DECRYPT_MODE, kek, GCMParameterSpec(128, iv))
  if (aad.isNotEmpty()) cipher.updateAAD(aad)
  return cipher.doFinal(ct)
}
