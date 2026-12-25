package chat.simplex.common.platform

import android.app.Activity
import android.app.Application
import android.content.Context
import android.content.pm.PackageManager
import android.nfc.NdefMessage
import android.nfc.NdefRecord
import android.nfc.NfcAdapter
import android.nfc.Tag
import android.nfc.cardemulation.HostApduService
import android.nfc.tech.IsoDep
import android.nfc.tech.Ndef
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import androidx.compose.runtime.State
import androidx.compose.runtime.mutableStateOf
import java.io.ByteArrayOutputStream
import java.lang.ref.WeakReference
import java.security.MessageDigest
import chat.simplex.common.views.newchat.strIsSimplexLink
import chat.simplex.p2p.FlexPqeCrypto


internal object NfcProtocol {
  val SELECT_NDEF_APP = byteArrayOf(
    0x00, 0xA4.toByte(), 0x04, 0x00, 0x07,
    0xD2.toByte(), 0x76, 0x00, 0x00, 0x85.toByte(), 0x01, 0x01
  )
  val SELECT_FLEX_APP = byteArrayOf(
    0x00, 0xA4.toByte(), 0x04, 0x00, 0x08,
    0xF0.toByte(), 0x53, 0x49, 0x4D, 0x50, 0x4C, 0x45, 0x58
  )
  val SELECT_CC_FILE = byteArrayOf(0x00, 0xA4.toByte(), 0x00, 0x0C, 0x02, 0xE1.toByte(), 0x03)
  val SELECT_NDEF_FILE = byteArrayOf(0x00, 0xA4.toByte(), 0x00, 0x0C, 0x02, 0xE1.toByte(), 0x04)

  // Capability Container для Type 4 Tag (максимальный размер NDEF = 4096 байт под PQ-ключи SimpleX)
  val CC_FILE = byteArrayOf(
    0x00, 0x0F, // CCLEN = 15
    0x20,       // Mapping Version 2.0
    0x00, 0xF0.toByte(), // MLe = 240 байт
    0x00, 0xF0.toByte(), // MLc = 240 байт
    0x04, 0x06,          // NDEF File Control TLV
    0xE1.toByte(), 0x04, // File ID = E104
    0x10, 0x00,          // Max NDEF size = 4096 байт
    0x00,                // Read access: без ограничений
    0xFF.toByte()        // Write access: только чтение
  )

  const val CLA_FLEX: Byte = 0x80.toByte()
  const val INS_VERIFY_EXCHANGE: Byte = 0x02

  val SW_OK = byteArrayOf(0x90.toByte(), 0x00)
  val SW_FILE_NOT_FOUND = byteArrayOf(0x6A, 0x82.toByte())
  val SW_WRONG_LENGTH = byteArrayOf(0x67, 0x00)
  val SW_WRONG_PARAMS = byteArrayOf(0x6B, 0x00)
  val SW_INS_NOT_SUPPORTED = byteArrayOf(0x6D, 0x00)

  fun hashSecurityCode(rawCode: String): ByteArray {
    val normalized = rawCode.filter { it.isLetterOrDigit() }.uppercase()
    val digest = MessageDigest.getInstance("SHA-256")
    return digest.digest("simplex-flex-verify-v1:$normalized".toByteArray(Charsets.UTF_8))
  }

  fun buildNdefFile(uri: String): ByteArray {
    val ndefBytes = NdefMessage(arrayOf(NdefRecord.createUri(uri))).toByteArray()
    val len = ndefBytes.size
    return byteArrayOf(((len shr 8) and 0xFF).toByte(), (len and 0xFF).toByte()) + ndefBytes
  }

  fun isSuccessStatus(response: ByteArray?): Boolean {
    if (response == null || response.size < 2) return false
    return response[response.size - 2] == SW_OK[0] && response[response.size - 1] == SW_OK[1]
  }
}

class FlexNfcHceService : HostApduService() {
  private enum class AppSelection { NONE, NDEF_SHARE, FLEX_VERIFY }
  private enum class NdefFileSelection { NONE, CC, NDEF }

  private var selectedApp = AppSelection.NONE
  private var selectedNdefFile = NdefFileSelection.NONE

  override fun processCommandApdu(commandApdu: ByteArray?, extras: Bundle?): ByteArray {
    if (commandApdu == null || commandApdu.size < 4) {
      return NfcProtocol.SW_WRONG_LENGTH
    }

    // 1. SELECT NDEF Tag Application (NFC Share)
    if (commandApdu.size >= NfcProtocol.SELECT_NDEF_APP.size &&
      commandApdu.copyOfRange(0, NfcProtocol.SELECT_NDEF_APP.size).contentEquals(NfcProtocol.SELECT_NDEF_APP)
    ) {
      val ndefFile = NfcBridge.activeShareNdefFile
      return if (ndefFile != null) {
        selectedApp = AppSelection.NDEF_SHARE
        selectedNdefFile = NdefFileSelection.NONE
        NfcProtocol.SW_OK
      } else {
        selectedApp = AppSelection.NONE
        NfcProtocol.SW_FILE_NOT_FOUND
      }
    }

    // 2. SELECT SimpleX FLEX Application (NFC Verification)
    if (commandApdu.size >= NfcProtocol.SELECT_FLEX_APP.size &&
      commandApdu.copyOfRange(0, NfcProtocol.SELECT_FLEX_APP.size).contentEquals(NfcProtocol.SELECT_FLEX_APP)
    ) {
      return if (NfcBridge.activeVerifyHash != null) {
        selectedApp = AppSelection.FLEX_VERIFY
        selectedNdefFile = NdefFileSelection.NONE
        NfcProtocol.SW_OK
      } else {
        selectedApp = AppSelection.NONE
        NfcProtocol.SW_FILE_NOT_FOUND
      }
    }

    return when (selectedApp) {
      AppSelection.NDEF_SHARE -> handleNdefCommand(commandApdu)
      AppSelection.FLEX_VERIFY -> handleVerifyCommand(commandApdu)
      AppSelection.NONE -> NfcProtocol.SW_FILE_NOT_FOUND
    }
  }

  private fun handleNdefCommand(apdu: ByteArray): ByteArray {
    if (apdu.size >= NfcProtocol.SELECT_CC_FILE.size &&
      apdu.copyOfRange(0, NfcProtocol.SELECT_CC_FILE.size).contentEquals(NfcProtocol.SELECT_CC_FILE)
    ) {
      selectedNdefFile = NdefFileSelection.CC
      return NfcProtocol.SW_OK
    }

    if (apdu.size >= NfcProtocol.SELECT_NDEF_FILE.size &&
      apdu.copyOfRange(0, NfcProtocol.SELECT_NDEF_FILE.size).contentEquals(NfcProtocol.SELECT_NDEF_FILE)
    ) {
      selectedNdefFile = NdefFileSelection.NDEF
      return NfcProtocol.SW_OK
    }

    // READ BINARY (00 B0 P1 P2 Le)
    if (apdu[0] == 0x00.toByte() && apdu[1] == 0xB0.toByte() && apdu.size >= 5) {
      val file = when (selectedNdefFile) {
        NdefFileSelection.CC -> NfcProtocol.CC_FILE
        NdefFileSelection.NDEF -> NfcBridge.activeShareNdefFile ?: return NfcProtocol.SW_FILE_NOT_FOUND
        NdefFileSelection.NONE -> return NfcProtocol.SW_FILE_NOT_FOUND
      }
      val offset = ((apdu[2].toInt() and 0xFF) shl 8) or (apdu[3].toInt() and 0xFF)
      val leRaw = apdu[4].toInt() and 0xFF
      val le = if (leRaw == 0) 256 else leRaw

      if (offset > file.size) return NfcProtocol.SW_WRONG_PARAMS
      if (offset == file.size) return NfcProtocol.SW_OK

      val end = minOf(offset + le, file.size)
      val chunk = file.copyOfRange(offset, end)

      if (selectedNdefFile == NdefFileSelection.NDEF && end >= file.size) {
        NfcBridge.notifyShareTransmitted()
      }
      return chunk + NfcProtocol.SW_OK
    }

    return NfcProtocol.SW_INS_NOT_SUPPORTED
  }

  private fun handleVerifyCommand(apdu: ByteArray): ByteArray {
    val localHash = NfcBridge.activeVerifyHash ?: return NfcProtocol.SW_FILE_NOT_FOUND
    if (apdu[0] == NfcProtocol.CLA_FLEX && apdu[1] == NfcProtocol.INS_VERIFY_EXCHANGE) {
      if (apdu.size < 5) return NfcProtocol.SW_WRONG_LENGTH
      val lc = apdu[4].toInt() and 0xFF
      if (lc != 32 || apdu.size < 5 + lc) return NfcProtocol.SW_WRONG_LENGTH

      val peerHash = apdu.copyOfRange(5, 5 + lc)
      val matched = MessageDigest.isEqual(localHash, peerHash)
      NfcBridge.notifyVerifyResult(matched)
      return localHash + NfcProtocol.SW_OK
    }
    return NfcProtocol.SW_INS_NOT_SUPPORTED
  }

  override fun onDeactivated(reason: Int) {
    selectedApp = AppSelection.NONE
    selectedNdefFile = NdefFileSelection.NONE
  }
}

actual object NfcBridge {
  private val mainHandler = Handler(Looper.getMainLooper())
  private val _state = mutableStateOf<NfcState>(NfcState.Idle)
  actual val state: State<NfcState> = _state

  private var currentActivityRef: WeakReference<Activity>? = null
  private var readerModeActive = false
  private var lifecycleRegistered = false

  @Volatile internal var activeShareNdefFile: ByteArray? = null
  @Volatile internal var activeVerifyHash: ByteArray? = null

  actual val isSupported: Boolean
    get() {
      val ctx = androidAppContext
      val hasNfc = ctx.packageManager.hasSystemFeature(PackageManager.FEATURE_NFC)
      val hasHce = ctx.packageManager.hasSystemFeature(PackageManager.FEATURE_NFC_HOST_CARD_EMULATION)
      return hasNfc && hasHce && NfcAdapter.getDefaultAdapter(ctx) != null
    }

  actual val isEnabled: Boolean
    get() = NfcAdapter.getDefaultAdapter(androidAppContext)?.isEnabled == true

  /** Вызывай один раз из SimplexApp.onCreate() */
  fun init(app: Application) {
    if (lifecycleRegistered) return
    lifecycleRegistered = true
    app.registerActivityLifecycleCallbacks(object : Application.ActivityLifecycleCallbacks {
      override fun onActivityResumed(activity: Activity) {
        currentActivityRef = WeakReference(activity)
      }

      override fun onActivityPaused(activity: Activity) {
        if (currentActivityRef?.get() === activity) {
          disableReaderMode(activity)
        }
      }

      override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) {}
      override fun onActivityStarted(activity: Activity) {}
      override fun onActivityStopped(activity: Activity) {}
      override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) {}
      override fun onActivityDestroyed(activity: Activity) {
        if (currentActivityRef?.get() === activity) {
          currentActivityRef = null
        }
      }
    })
  }

  actual fun startShareEmitting(uri: String) {
    if (!ensureNfcReady()) return
    disableReaderMode()
    activeVerifyHash = null
    activeShareNdefFile = runCatching { NfcProtocol.buildNdefFile(uri) }.getOrNull()
    if (activeShareNdefFile == null) {
      postState(NfcState.Error("Failed to encode contact link for NFC"))
      return
    }
    postState(NfcState.SharingContact(uri))
  }

  actual fun startShareScanning() {
    if (!ensureNfcReady()) return
    val activity = currentActivityRef?.get()
    val adapter = NfcAdapter.getDefaultAdapter(androidAppContext)
    if (activity == null || adapter == null || activity.isFinishing || activity.isDestroyed) {
      postState(NfcState.Error("NFC reader unavailable right now"))
      return
    }

    activeShareNdefFile = null
    activeVerifyHash = null
    postState(NfcState.ScanningContact)

    val flags = NfcAdapter.FLAG_READER_NFC_A or
      NfcAdapter.FLAG_READER_NFC_B or
      NfcAdapter.FLAG_READER_NFC_F or
      NfcAdapter.FLAG_READER_NFC_V

    val extras = Bundle().apply {
      putInt(NfcAdapter.EXTRA_READER_PRESENCE_CHECK_DELAY, 250)
    }

    readerModeActive = true
    adapter.enableReaderMode(activity, { tag ->
      handleShareTagDiscovered(tag)
    }, flags, extras)
  }

  actual fun startVerifyEmitting(securityCode: String) {
    if (!ensureNfcReady()) return
    disableReaderMode()
    activeShareNdefFile = null
    activeVerifyHash = NfcProtocol.hashSecurityCode(securityCode)
    postState(NfcState.VerifyReadyToEmit)
  }

  actual fun startVerifyScanning(securityCode: String) {
    if (!ensureNfcReady()) return
    val activity = currentActivityRef?.get()
    val adapter = NfcAdapter.getDefaultAdapter(androidAppContext)
    if (activity == null || adapter == null || activity.isFinishing || activity.isDestroyed) {
      postState(NfcState.Error("NFC reader unavailable right now"))
      return
    }

    activeShareNdefFile = null
    val localHash = NfcProtocol.hashSecurityCode(securityCode)
    activeVerifyHash = localHash
    postState(NfcState.VerifyScanning)

    val flags = NfcAdapter.FLAG_READER_NFC_A or
      NfcAdapter.FLAG_READER_NFC_B or
      NfcAdapter.FLAG_READER_SKIP_NDEF_CHECK

    val extras = Bundle().apply {
      putInt(NfcAdapter.EXTRA_READER_PRESENCE_CHECK_DELAY, 250)
    }

    readerModeActive = true
    adapter.enableReaderMode(activity, { tag ->
      handleVerifyTagDiscovered(tag, localHash)
    }, flags, extras)
  }

  actual fun stop() {
    activeShareNdefFile = null
    activeVerifyHash = null
    disableReaderMode()
    postState(NfcState.Idle)
  }

  internal fun notifyShareTransmitted() {
    postState(NfcState.ContactShared)
  }

  internal fun notifyVerifyResult(matched: Boolean) {
    postState(if (matched) NfcState.VerifyMatched else NfcState.VerifyMismatch)
  }

  private fun handleShareTagDiscovered(tag: Tag) {
    val uri = readUriFromNdefTag(tag) ?: readUriViaIsoDepType4(tag)
    if (uri != null && isSimplexUri(uri)) {
      disableReaderMode()
      postState(NfcState.ContactReceived(uri))
      } else if (uri != null) {
      postState(NfcState.Error("NFC tag does not contain a SimpleX or Air Message link"))
    } else {
      postState(NfcState.Error("Could not read NFC tag. Hold phones closer together."))
    }
  }

  private fun handleVerifyTagDiscovered(tag: Tag, localHash: ByteArray) {
    val isoDep = IsoDep.get(tag)
    if (isoDep == null) {
      postState(NfcState.Error("Second device is not ready for NFC Verification"))
      return
    }

    try {
      isoDep.connect()
      isoDep.timeout = 3000

      // 1. Выбираем SimpleX FLEX AID на втором телефоне
      val selectCmd = NfcProtocol.SELECT_FLEX_APP + byteArrayOf(0x00)
      val selectResp = isoDep.transceive(selectCmd)
      if (!NfcProtocol.isSuccessStatus(selectResp)) {
        postState(NfcState.Error("Open 'Verify security code' on the second phone first"))
        return
      }

      // 2. Отправляем свой 32-байтный SHA-256 и получаем хеш собеседника в одном APDU
      val verifyCmd = byteArrayOf(
        NfcProtocol.CLA_FLEX,
        NfcProtocol.INS_VERIFY_EXCHANGE,
        0x00,
        0x00,
        localHash.size.toByte()
      ) + localHash + byteArrayOf(0x20)

      val verifyResp = isoDep.transceive(verifyCmd)
      if (!NfcProtocol.isSuccessStatus(verifyResp) || verifyResp.size < 34) {
        postState(NfcState.Error("Verification handshake failed. Try again."))
        return
      }

      val peerHash = verifyResp.copyOfRange(0, 32)
      val matched = MessageDigest.isEqual(localHash, peerHash)
      disableReaderMode()
      postState(if (matched) NfcState.VerifyMatched else NfcState.VerifyMismatch)
    } catch (_: Exception) {
      postState(NfcState.Error("Connection lost. Keep phones touching for 1 second."))
    } finally {
      runCatching { isoDep.close() }
    }
  }

  private fun readUriFromNdefTag(tag: Tag): String? {
    val ndef = Ndef.get(tag) ?: return null
    return try {
      val msg = ndef.cachedNdefMessage ?: run {
        ndef.connect()
        ndef.ndefMessage
      }
      extractUriFromNdefMessage(msg)
    } catch (_: Exception) {
      null
    } finally {
      runCatching { ndef.close() }
    }
  }

  private fun readUriViaIsoDepType4(tag: Tag): String? {
    val isoDep = IsoDep.get(tag) ?: return null
    return try {
      isoDep.connect()
      isoDep.timeout = 3000

      if (!NfcProtocol.isSuccessStatus(isoDep.transceive(NfcProtocol.SELECT_NDEF_APP + byteArrayOf(0x00)))) {
        return null
      }
      if (!NfcProtocol.isSuccessStatus(isoDep.transceive(NfcProtocol.SELECT_NDEF_FILE))) {
        return null
      }

      // Читаем 2 байта длины NDEF
      val lenResp = isoDep.transceive(byteArrayOf(0x00, 0xB0.toByte(), 0x00, 0x00, 0x02))
      if (!NfcProtocol.isSuccessStatus(lenResp) || lenResp.size < 4) return null
      val totalLen = ((lenResp[0].toInt() and 0xFF) shl 8) or (lenResp[1].toInt() and 0xFF)
      if (totalLen <= 0 || totalLen > 4096) return null

      val out = ByteArrayOutputStream(totalLen)
      var offset = 2
      while (out.size() < totalLen) {
        val toRead = minOf(220, totalLen - out.size())
        val readCmd = byteArrayOf(
          0x00, 0xB0.toByte(),
          ((offset shr 8) and 0xFF).toByte(),
          (offset and 0xFF).toByte(),
          toRead.toByte()
        )
        val chunkResp = isoDep.transceive(readCmd)
        if (!NfcProtocol.isSuccessStatus(chunkResp) || chunkResp.size <= 2) return null
        val dataLen = chunkResp.size - 2
        out.write(chunkResp, 0, dataLen)
        offset += dataLen
      }

      extractUriFromNdefMessage(NdefMessage(out.toByteArray()))
    } catch (_: Exception) {
      null
    } finally {
      runCatching { isoDep.close() }
    }
  }

  private fun extractUriFromNdefMessage(msg: NdefMessage?): String? {
    if (msg == null) return null
    for (record in msg.records) {
      val uri = record.toUri()?.toString()
      if (!uri.isNullOrBlank()) return uri
    }
    return null
  }

    private fun isSimplexUri(uri: String): Boolean {
    val trimmed = uri.trim()
    if (trimmed.isEmpty()) return false
    if (FlexPqeCrypto.isAirMessageUri(trimmed)) {
      return true
    }
    if (runCatching { strIsSimplexLink(trimmed) }.getOrDefault(false)) {
      return true
    }
    val lower = trimmed.lowercase()
    return lower.startsWith("simplex:") ||
      lower.startsWith("simplexchat:") ||
      lower.startsWith("https://simplex.chat/") ||
      lower.startsWith("http://simplex.chat/") ||
      lower.contains(".simplex.im/") ||
      lower.contains(".simplexonflux.com/") ||
      ((lower.startsWith("https://") || lower.startsWith("http://")) &&
        (lower.contains("/a#") || lower.contains("/c#") || lower.contains("/i#") || lower.contains("/g#") ||
          lower.contains("/contact#") || lower.contains("/invitation#")))
  }



  private fun ensureNfcReady(): Boolean {
    if (!isSupported) {
      postState(NfcState.Unavailable)
      return false
    }
    if (!isEnabled) {
      postState(NfcState.Disabled)
      return false
    }
    return true
  }

  private fun disableReaderMode(targetActivity: Activity? = currentActivityRef?.get()) {
    if (!readerModeActive) return
    readerModeActive = false
    val activity = targetActivity ?: return
    val adapter = NfcAdapter.getDefaultAdapter(androidAppContext) ?: return
    mainHandler.post {
      runCatching { adapter.disableReaderMode(activity) }
    }
  }

  private fun postState(newState: NfcState) {
    if (Looper.myLooper() == Looper.getMainLooper()) {
      _state.value = newState
    } else {
      mainHandler.post { _state.value = newState }
    }
  }
}
