package chat.simplex.common.views.chat

import SectionBottomSpacer
import androidx.compose.foundation.*
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import chat.simplex.common.platform.*
import chat.simplex.common.ui.theme.*
import chat.simplex.common.views.helpers.*
import chat.simplex.common.views.newchat.*
import chat.simplex.res.*
import dev.icerock.moko.resources.StringResource
import dev.icerock.moko.resources.compose.painterResource
import dev.icerock.moko.resources.compose.stringResource
import kotlinx.coroutines.delay

@Composable
fun VerifyCodeView(
  displayName: String,
  connectionCode: String?,
  connectionVerified: Boolean,
  verify: suspend (String?) -> Pair<Boolean, String>?,
  close: () -> Unit,
  verifyDescription: StringResource = MR.strings.to_verify_compare,
) {
  if (connectionCode != null) {
    VerifyCodeLayout(
      displayName = displayName,
      connectionCode = connectionCode,
      connectionVerified = connectionVerified,
      verifyDescription = verifyDescription,
      verifyCode = { newCode ->
        val res = verify(newCode)
        if (res != null) {
          val (verified) = res
          if (verified) close()
          verified
        } else {
          false
        }
      }
    )
  }
}

@Composable
private fun VerifyCodeLayout(
  displayName: String,
  connectionCode: String,
  connectionVerified: Boolean,
  verifyDescription: StringResource,
  verifyCode: suspend (String?) -> Boolean,
) {
  val content: @Composable () -> Unit = {
    ColumnWithScrollBar(Modifier.padding(horizontal = DEFAULT_PADDING)) {
      AppBarTitle(stringResource(MR.strings.security_code), withPadding = false)

      Row(
        modifier = Modifier
          .fillMaxWidth()
          .padding(bottom = DEFAULT_PADDING_HALF),
        horizontalArrangement = Arrangement.Center,
        verticalAlignment = Alignment.CenterVertically
      ) {
        if (connectionVerified) {
          Icon(
            painter = painterResource(MR.images.ic_verified_user),
            contentDescription = null,
            modifier = Modifier.padding(end = 6.dp).size(20.dp),
            tint = MaterialTheme.colors.primary
          )
        }
        Text(
          text = if (connectionVerified) "$displayName is verified" else "$displayName is not verified",
          style = MaterialTheme.typography.subtitle1,
          fontWeight = FontWeight.Medium,
          color = MaterialTheme.colors.onSurface
        )
      }

      ExpressiveVerificationQRCodeCard(
        verificationUri = connectionCode,
        safetyNumberShort = splitToParts(connectionCode, 18),
        isVerified = connectionVerified,
           onScanOtherClick = if (appPlatform.isAndroid) {
          {
            ModalManager.end.showModalCloseable { close ->
              ScanCodeView(verifyCode, close)
            }
          }
        } else null,
        onConfirmVerification = {
          withApi {
            val verified = verifyCode(connectionCode)
            if (!verified) {
              AlertManager.shared.showAlertMsg(
                title = generalGetString(MR.strings.incorrect_code)
              )
            }
          }
        },
        onClearVerification = {
          withApi { verifyCode(null) }
        }
      )

      Text(
        text = generalGetString(verifyDescription),
        style = MaterialTheme.typography.body2,
        color = MaterialTheme.colors.onSurface.copy(alpha = 0.68f),
        textAlign = TextAlign.Center,
        modifier = Modifier
          .fillMaxWidth()
          .padding(horizontal = 8.dp, vertical = DEFAULT_PADDING)
      )

      SectionBottomSpacer()
    }
  }

  if (LocalLiquidSettings.current != null) {
    content()
  } else {
    LiquidSettingsHost {
      content()
    }
  }
}

@Composable
private fun ExpressiveVerificationQRCodeCard(
  verificationUri: String,
  safetyNumberShort: String,
  isVerified: Boolean,
  onScanOtherClick: (() -> Unit)?,
  onConfirmVerification: () -> Unit,
  onClearVerification: () -> Unit
) {
  val clipboardManager = LocalClipboardManager.current
  val isLight = MaterialTheme.colors.isLight
  val primary = MaterialTheme.colors.primary
  val dynamic = LocalFlexDynamicPalette.current

  var copiedRecently by remember { mutableStateOf(false) }
  LaunchedEffect(copiedRecently) {
    if (copiedRecently) {
      delay(1800L)
      copiedRecently = false
    }
  }

  val cardBg = if (dynamic != null) {
    if (isLight) dynamic.surfaceContainerLowest else dynamic.surfaceContainer
  } else {
    lerp(MaterialTheme.colors.surface, primary, if (isLight) 0.055f else 0.11f)
  }

  val safetyBlockBg = if (dynamic != null) {
    dynamic.surfaceContainerHigh.copy(alpha = if (isLight) 0.85f else 0.90f)
  } else {
    primary.copy(alpha = if (isLight) 0.08f else 0.14f)
  }

  // В режиме Bold второстепенная кнопка использует контрастный tertiaryContainer
  val secondaryBtnBg = when {
    dynamic != null && dynamic.hasContrastingTertiary -> dynamic.tertiaryContainer
    dynamic != null -> dynamic.primaryContainer
    else -> lerp(MaterialTheme.colors.surface, primary, if (isLight) 0.14f else 0.22f)
  }
  val secondaryBtnContent = when {
    dynamic != null && dynamic.hasContrastingTertiary -> dynamic.onTertiaryContainer
    dynamic != null -> dynamic.onPrimaryContainer
    else -> primary
  }

  val statusBg = when {
    isVerified -> Color(0xFF4CAF50).copy(alpha = if (isLight) 0.16f else 0.24f)
    dynamic != null && dynamic.hasContrastingTertiary -> dynamic.tertiaryContainer.copy(alpha = 0.88f)
    dynamic != null -> dynamic.primaryContainer.copy(alpha = 0.85f)
    else -> primary.copy(alpha = 0.12f)
  }
  val statusContent = when {
    isVerified -> if (isLight) Color(0xFF2E7D32) else Color(0xFF81C784)
    dynamic != null && dynamic.hasContrastingTertiary -> dynamic.onTertiaryContainer
    dynamic != null -> dynamic.onPrimaryContainer
    else -> primary
  }

  LiquidSettingsCard(
    modifier = Modifier
      .fillMaxWidth()
      .padding(horizontal = 4.dp, vertical = 6.dp),
    cornerRadius = 30.dp,
    rimWidth = 8.dp,
    backgroundColor = cardBg
  ) {
    Column(
      modifier = Modifier
        .fillMaxWidth()
        .padding(18.dp),
      horizontalAlignment = Alignment.CenterHorizontally,
      verticalArrangement = Arrangement.spacedBy(14.dp)
    ) {
      // Статусная пилюля
      Box(
        modifier = Modifier
          .clip(RoundedCornerShape(percent = 50))
          .background(statusBg)
          .border(0.75.dp, statusContent.copy(alpha = 0.22f), RoundedCornerShape(percent = 50))
          .padding(horizontal = 14.dp, vertical = 6.dp)
      ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
          Icon(
            painter = painterResource(if (isVerified) MR.images.ic_verified_user else MR.images.ic_lock_filled),
            contentDescription = null,
            tint = statusContent,
            modifier = Modifier.size(16.dp)
          )
          Spacer(Modifier.width(6.dp))
          Text(
            text = if (isVerified) "KEYS VERIFIED" else "END-TO-END ENCRYPTION",
            fontSize = 11.5.sp,
            fontWeight = FontWeight.Bold,
            letterSpacing = 0.8.sp,
            color = statusContent
          )
        }
      }

      // Универсальный Liquid Capsule QR Code для верификации
      LiquidQRCode(
        content = verificationUri,
        mode = LiquidQRCodeMode.VERIFICATION,
        size = 240.dp,
        showStyleToggle = true,
        onClick = {
          clipboardManager.setText(AnnotatedString(verificationUri))
          copiedRecently = true
        }
      )

      // Блок Safety Number с тактильным откликом и подтверждением копирования
      val copyInteraction = remember { MutableInteractionSource() }
      val safetyShape = RoundedCornerShape(18.dp)
      Box(
        modifier = Modifier
          .fillMaxWidth()
          .expressivePress(copyInteraction, targetScale = 0.97f)
          .clip(safetyShape)
          .background(safetyBlockBg)
          .border(0.75.dp, primary.copy(alpha = 0.16f), safetyShape)
          .clickable(
            interactionSource = copyInteraction,
            indication = LocalIndication.current
          ) {
            RichHaptics.perform(HapticPattern.CLICK)
            clipboardManager.setText(AnnotatedString(verificationUri))
            copiedRecently = true
          }
      ) {
        Column(
          modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 11.dp, horizontal = 12.dp),
          horizontalAlignment = Alignment.CenterHorizontally
        ) {
          Text(
            text = safetyNumberShort,
            fontFamily = FontFamily.Monospace,
            fontSize = 13.sp,
            fontWeight = FontWeight.Medium,
            color = MaterialTheme.colors.onSurface,
            textAlign = TextAlign.Center
          )
          Spacer(Modifier.height(4.dp))
          Text(
            text = if (copiedRecently) "Copied to clipboard" else "Tap to copy safety number",
            fontSize = 11.sp,
            fontWeight = if (copiedRecently) FontWeight.SemiBold else FontWeight.Normal,
            color = primary.copy(alpha = 0.88f)
          )
        }
      }

      // Кнопки действий
      Column(
        modifier = Modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(9.dp)
      ) {
        if (onScanOtherClick != null) {
          val scanInteraction = remember { MutableInteractionSource() }
          Box(
            modifier = Modifier
              .fillMaxWidth()
              .height(48.dp)
              .expressivePress(scanInteraction, targetScale = 0.96f)
              .clip(RoundedCornerShape(percent = 50))
              .background(primary)
              .border(0.75.dp, Color.White.copy(alpha = 0.30f), RoundedCornerShape(percent = 50))
              .clickable(
                interactionSource = scanInteraction,
                indication = LocalIndication.current
              ) {
                RichHaptics.perform(HapticPattern.CLICK)
                onScanOtherClick()
              },
            contentAlignment = Alignment.Center
          ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
              Icon(
                painter = painterResource(MR.images.ic_qr_code),
                contentDescription = null,
                tint = MaterialTheme.colors.onPrimary,
                modifier = Modifier.size(18.dp)
              )
              Spacer(Modifier.width(8.dp))
              Text(
                text = "Scan Contact's QR Code",
                color = MaterialTheme.colors.onPrimary,
                fontSize = 14.5.sp,
                fontWeight = FontWeight.SemiBold
              )
            }
          }
        }

        if (!isVerified) {
          val confirmInteraction = remember { MutableInteractionSource() }
          Box(
            modifier = Modifier
              .fillMaxWidth()
              .height(46.dp)
              .expressivePress(confirmInteraction, targetScale = 0.96f)
              .clip(RoundedCornerShape(percent = 50))
              .background(secondaryBtnBg)
              .border(0.75.dp, secondaryBtnContent.copy(alpha = 0.18f), RoundedCornerShape(percent = 50))
              .clickable(
                interactionSource = confirmInteraction,
                indication = LocalIndication.current
              ) {
                RichHaptics.perform(HapticPattern.TOGGLE_ON)
                onConfirmVerification()
              },
            contentAlignment = Alignment.Center
          ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
              Icon(
                painter = painterResource(MR.images.ic_check_filled),
                contentDescription = null,
                tint = secondaryBtnContent,
                modifier = Modifier.size(18.dp)
              )
              Spacer(Modifier.width(8.dp))
              Text(
                text = "Mark as Verified",
                color = secondaryBtnContent,
                fontSize = 14.5.sp,
                fontWeight = FontWeight.SemiBold
              )
            }
          }
        } else {
          val clearInteraction = remember { MutableInteractionSource() }
          val errorColor = MaterialTheme.colors.error
          Box(
            modifier = Modifier
              .fillMaxWidth()
              .height(46.dp)
              .expressivePress(clearInteraction, targetScale = 0.96f)
              .clip(RoundedCornerShape(percent = 50))
              .background(errorColor.copy(alpha = if (isLight) 0.10f else 0.18f))
              .border(1.dp, errorColor.copy(alpha = 0.42f), RoundedCornerShape(percent = 50))
              .clickable(
                interactionSource = clearInteraction,
                indication = LocalIndication.current
              ) {
                RichHaptics.perform(HapticPattern.TOGGLE_OFF)
                onClearVerification()
              },
            contentAlignment = Alignment.Center
          ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
              Icon(
                painter = painterResource(MR.images.ic_close),
                contentDescription = null,
                tint = errorColor,
                modifier = Modifier.size(16.dp)
              )
              Spacer(Modifier.width(8.dp))
              Text(
                text = "Clear Verification",
                color = errorColor,
                fontSize = 14.5.sp,
                fontWeight = FontWeight.Medium
              )
            }
          }
        }
      }
    }
  }
}

private fun splitToParts(s: String, length: Int): String {
  if (length >= s.length) return s
  return (0..(s.length - 1) / length)
    .map { s.drop(it * length).take(length) }
    .joinToString(separator = "\n")
}
