package chat.simplex.common.views.chat

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import chat.simplex.common.platform.*
import chat.simplex.common.ui.theme.*
import chat.simplex.common.views.helpers.*
import chat.simplex.p2p.mail.AirMailManager
import chat.simplex.p2p.mail.AirMailRatchetSession

object AirMailQrRouter {

  fun normalizeScannedLink(raw: String?): String? {
    val cleaned = raw
      ?.replace("\r", "")
      ?.replace("\n", "")
      ?.trim()
      ?: return null
    return if (AirMailManager.isAirMailInviteUri(cleaned)) cleaned else null
  }

  /**
   * Call this at the top of SimpleX QR scanner / URI link handler.
   * Returns true if the scanned QR belongs to AirMessage Mail (v1 / v2 / v3) and was handled.
   */
  fun tryHandleScannedUri(
    rawScanned: String?,
    onDismissScanner: (() -> Unit)? = null,
    onConnected: (AirMailRatchetSession) -> Unit = {}
  ): Boolean {
    val uri = normalizeScannedLink(rawScanned) ?: return false
    onDismissScanner?.invoke()

    if (AirMailManager.isInvitePassphraseRequired(uri)) {
      openUnlockCodeModal(uri = uri, onConnected = onConnected)
      return true
    }

    connectWithMailboxGuard(
      uri = uri,
      passphrase = null,
      replaceExistingAccount = false,
      onConnected = onConnected
    )
    return true
  }

  private fun connectWithMailboxGuard(
    uri: String,
    passphrase: String?,
    replaceExistingAccount: Boolean,
    onConnected: (AirMailRatchetSession) -> Unit
  ) {
    val res = AirMailManager.connectFromInviteUri(
      rawUri = uri,
      passphrase = passphrase,
      replaceExistingAccount = replaceExistingAccount
    )

    res.onSuccess { session ->
      RichHaptics.perform(HapticPattern.SUCCESS)
      showToast("Connected: ${session.peerDisplayName} (AirMessage Mail)")
      onConnected(session)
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

  private fun openUnlockCodeModal(
    uri: String,
    onConnected: (AirMailRatchetSession) -> Unit
  ) {
    ModalManager.end.showModalCloseable { close ->
      var code by remember { mutableStateOf("") }
      var errorText by remember { mutableStateOf<String?>(null) }

      Column(
        modifier = Modifier
          .fillMaxSize()
          .padding(DEFAULT_PADDING),
        verticalArrangement = Arrangement.spacedBy(12.dp)
      ) {
        Text(
          text = "FLEX SQ1 Invite Code",
          style = MaterialTheme.typography.h1,
          fontWeight = FontWeight.SemiBold
        )
        Text(
          text = "This AirMessage Mail v3 link is protected. Enter the unlock code shared by the sender.",
          style = MaterialTheme.typography.body2,
          color = MaterialTheme.colors.secondary
        )

        OutlinedTextField(
          value = code,
          onValueChange = {
            code = it
            errorText = null
          },
          label = { Text("Unlock code (e.g. K7M9-P4X2)") },
          singleLine = true,
          modifier = Modifier.fillMaxWidth()
        )

        if (errorText != null) {
          Text(
            text = errorText!!,
            fontSize = 13.sp,
            color = MaterialTheme.colors.error
          )
        }

        Button(
          onClick = {
            val res = AirMailManager.connectFromInviteUri(
              rawUri = uri,
              passphrase = code.trim(),
              replaceExistingAccount = false
            )
            res.onSuccess { session ->
              RichHaptics.perform(HapticPattern.SUCCESS)
              showToast("Connected: ${session.peerDisplayName} (AirMessage Mail)")
              close()
              onConnected(session)
            }.onFailure { err ->
              val msg = err.message.orEmpty()
              if (msg.contains("Confirm switching mailbox", ignoreCase = true)) {
                close()
                connectWithMailboxGuard(
                  uri = uri,
                  passphrase = code.trim(),
                  replaceExistingAccount = false,
                  onConnected = onConnected
                )
              } else {
                RichHaptics.perform(HapticPattern.ERROR)
                errorText = msg.ifBlank { "Invalid unlock code" }
              }
            }
          },
          enabled = code.isNotBlank(),
          modifier = Modifier.fillMaxWidth(),
          shape = RoundedCornerShape(14.dp)
        ) {
          Text("Decrypt & Connect")
        }
      }
    }
  }
}
