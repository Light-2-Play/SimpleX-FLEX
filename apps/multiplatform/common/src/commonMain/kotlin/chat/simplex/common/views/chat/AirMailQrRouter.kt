package chat.simplex.common.views.chat

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import chat.simplex.common.platform.*
import chat.simplex.common.ui.theme.*
import chat.simplex.common.views.helpers.*
import chat.simplex.p2p.AirMessageManager
import chat.simplex.p2p.FlexPqeCrypto
import chat.simplex.p2p.mail.AirMailBridge
import chat.simplex.p2p.mail.AirMailManager
import chat.simplex.p2p.mail.AirMailRatchetSession
import kotlinx.coroutines.*

object AirMailQrRouter {
  private val ioScope = CoroutineScope(SupervisorJob() + Dispatchers.IO + CoroutineExceptionHandler { _, _ -> })
  private val AIRMAIL_URI_REGEX = Regex("""airmail://v[123]#[^\s]+""", RegexOption.IGNORE_CASE)
  private val AIRMSG_URI_REGEX = Regex("""airmsg://[^\s]+""", RegexOption.IGNORE_CASE)

  /**
   * Optional UI hook to immediately open an AirMessage Onion v3 chat once created
   * (e.g. bind `AirMessageBridge::openNativeChat` at app startup if available).
   */
  @Volatile
  var onAirMessageChatReady: ((chatId: String) -> Unit)? = null

  fun extractAirMailUri(raw: String?): String? {
    val compact = raw?.replace("\r", "")?.replace("\n", "")?.trim() ?: return null
    if (AirMailManager.isAirMailInviteUri(compact)) return compact
    return AIRMAIL_URI_REGEX.find(compact)?.value
  }

  fun extractAirMsgUri(raw: String?): String? {
    val compact = raw?.replace("\r", "")?.replace("\n", "")?.trim() ?: return null
    if (FlexPqeCrypto.isAirMessageUri(compact)) return compact
    return AIRMSG_URI_REGEX.find(compact)?.value
  }

  fun normalizeScannedLink(raw: String?): String? =
    extractAirMailUri(raw) ?: extractAirMsgUri(raw)

  /**
   * Unified entry point for QR scanner and "Connect via link".
   * Handles AirMessage Mail (`airmail://v1#`, `v2#`, `v3#`) and AirMessage Onion v3 (`airmsg://`).
   */
  fun tryHandleScannedUri(
    rawScanned: String?,
    onDismissScanner: (() -> Unit)? = null,
    onConnected: (AirMailRatchetSession) -> Unit = {}
  ): Boolean {
    val airMailUri = extractAirMailUri(rawScanned)
    if (airMailUri != null) {
      onDismissScanner?.invoke()
      if (AirMailManager.isInvitePassphraseRequired(airMailUri)) {
        openUnlockCodeModal(uri = airMailUri, onConnected = onConnected)
      } else {
        connectWithMailboxGuard(
          uri = airMailUri,
          passphrase = null,
          replaceExistingAccount = false,
          onConnected = onConnected
        )
      }
      return true
    }

    val airMsgUri = extractAirMsgUri(rawScanned)
    if (airMsgUri != null) {
      onDismissScanner?.invoke()
      val parsed = runCatching { FlexPqeCrypto.parseInvite(airMsgUri) }
      parsed.onFailure { err ->
        RichHaptics.perform(HapticPattern.ERROR)
        showToast(err.message ?: "Invalid or legacy AirMessage link")
        return true
      }

      RichHaptics.perform(HapticPattern.SUCCESS)
      showToast("Connecting AirMessage Onion v3...")
      AirMessageManager.connectFromInviteUri(
        inviteUri = airMsgUri,
        onChatReady = { chatId ->
          ModalManager.start.closeModals()
          ModalManager.end.closeModals()
          onAirMessageChatReady?.invoke(chatId)
        }
      )
      return true
    }

    return false
  }

  private fun connectWithMailboxGuard(
    uri: String,
    passphrase: String?,
    replaceExistingAccount: Boolean,
    onConnected: (AirMailRatchetSession) -> Unit
  ) {
    ioScope.launch {
      val res = AirMailManager.connectFromInviteUri(
        rawUri = uri,
        passphrase = passphrase,
        replaceExistingAccount = replaceExistingAccount
      )
      withContext(Dispatchers.Main) {
        res.onSuccess { session ->
          RichHaptics.perform(HapticPattern.SUCCESS)
          showToast("Connected: ${session.peerDisplayName} (AirMessage Mail)")
          onConnected(session)
          AirMailBridge.openNativeChat(session.sessionId)
        }.onFailure { err ->
          val msg = err.message.orEmpty()
          if (!replaceExistingAccount && msg.contains("Confirm switching mailbox", ignoreCase = true)) {
            AlertManager.shared.showAlertDialog(
              title = "Switch AirMessage Mail mailbox?",
              text = msg,
              confirmText = "Switch & Connect",
              onConfirm = {
                connectWithMailboxGuard(
                  uri = uri,
                  passphrase = passphrase,
                  replaceExistingAccount = true,
                  onConnected = onConnected
                )
              },
              destructive = true
            )
          } else {
            RichHaptics.perform(HapticPattern.ERROR)
            showToast(msg.ifBlank { "Failed to connect AirMessage Mail invite" })
          }
        }
      }
    }
  }

  private fun openUnlockCodeModal(
    uri: String,
    onConnected: (AirMailRatchetSession) -> Unit
  ) {
    ModalManager.end.showModalCloseable { close ->
      var code by remember { mutableStateOf("") }
      var errorText by remember { mutableStateOf<String?>(null) }
      var isDecrypting by remember { mutableStateOf(false) }

      Box(
        modifier = Modifier
          .fillMaxSize()
          .imePadding()
          .verticalScroll(rememberScrollState())
          .padding(DEFAULT_PADDING),
        contentAlignment = Alignment.Center
      ) {
        Column(
          modifier = Modifier
            .fillMaxWidth()
            .widthIn(max = 460.dp),
          horizontalAlignment = Alignment.CenterHorizontally,
          verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
          Text(
            text = "FLEX SQ1 Invite Code",
            style = MaterialTheme.typography.h1,
            fontWeight = FontWeight.SemiBold,
            textAlign = TextAlign.Center,
            modifier = Modifier.fillMaxWidth()
          )
          Text(
            text = "This AirMessage Mail v3 link is protected. Enter the unlock code shared by the sender.",
            style = MaterialTheme.typography.body2,
            color = MaterialTheme.colors.secondary,
            textAlign = TextAlign.Center,
            modifier = Modifier.fillMaxWidth()
          )

          OutlinedTextField(
            value = code,
            onValueChange = {
              code = it
              errorText = null
            },
            label = { Text("Unlock code (e.g. K7M9-P4X2-R8Q3)") },
            singleLine = true,
            enabled = !isDecrypting,
            modifier = Modifier.fillMaxWidth()
          )

          if (errorText != null) {
            Text(
              text = errorText!!,
              fontSize = 13.sp,
              textAlign = TextAlign.Center,
              color = MaterialTheme.colors.error,
              modifier = Modifier.fillMaxWidth()
            )
          }

          Button(
            onClick = {
              if (isDecrypting) return@Button
              isDecrypting = true
              errorText = null
              val trimmedCode = code.trim()
              ioScope.launch {
                val res = AirMailManager.connectFromInviteUri(
                  rawUri = uri,
                  passphrase = trimmedCode,
                  replaceExistingAccount = false
                )
                withContext(Dispatchers.Main) {
                  isDecrypting = false
                  res.onSuccess { session ->
                    RichHaptics.perform(HapticPattern.SUCCESS)
                    showToast("Connected: ${session.peerDisplayName} (AirMessage Mail)")
                    close()
                    onConnected(session)
                    AirMailBridge.openNativeChat(session.sessionId)
                  }.onFailure { err ->
                    val msg = err.message.orEmpty()
                    if (msg.contains("Confirm switching mailbox", ignoreCase = true)) {
                      close()
                      connectWithMailboxGuard(
                        uri = uri,
                        passphrase = trimmedCode,
                        replaceExistingAccount = false,
                        onConnected = onConnected
                      )
                    } else {
                      RichHaptics.perform(HapticPattern.ERROR)
                      errorText = msg.ifBlank { "Invalid unlock code" }
                    }
                  }
                }
              }
            },
            enabled = !isDecrypting && code.isNotBlank(),
            modifier = Modifier.fillMaxWidth(),
            shape = RoundedCornerShape(14.dp)
          ) {
            Text(if (isDecrypting) "Decrypting..." else "Decrypt & Connect")
          }
        }
      }
    }
  }
}
