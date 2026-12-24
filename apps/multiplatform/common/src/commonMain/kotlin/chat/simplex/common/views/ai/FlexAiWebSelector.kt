package chat.simplex.common.views.ai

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
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import chat.simplex.common.platform.*
import chat.simplex.common.views.helpers.ModalManager
import chat.simplex.res.*
import dev.icerock.moko.resources.compose.painterResource
import java.io.File

/**
 * Хранит флаг одноразового выбора AI-сервиса для Android и Windows.
 */
object FlexAiServiceChoicePrefs {
  private val _chosenState = mutableStateOf(false)
  val chosenState: State<Boolean> = _chosenState
  private var loaded = false

  private fun markerFile(): File {
    val dir = File(getAppFilePath("flex_settings_dir"))
    if (!dir.exists()) dir.mkdirs()
    return File(dir, "web_ai_service_chosen.txt")
  }

  fun ensureLoaded() {
    if (loaded) return
    loaded = true
    _chosenState.value = runCatching {
      val f = markerFile()
      f.exists() && f.readText().trim() == "true"
    }.getOrDefault(false)
  }

  val isChosen: Boolean
    get() {
      ensureLoaded()
      return _chosenState.value
    }

  fun markChosen() {
    loaded = true
    _chosenState.value = true
    runCatching { markerFile().writeText("true") }
  }
}

/**
 * Единая точка входа в AI Chat (Android + Windows):
 * - первый раз (или при forcePicker = true) показывает выбор сайта;
 * - далее сразу открывает выбранный AI-сайт внутри приложения.
 */
fun openFlexAiSiteFlow(forcePicker: Boolean = false) {
  FlexWebAiStore.ensureLoaded()
  FlexAiServiceChoicePrefs.ensureLoaded()
  if (forcePicker || !FlexAiServiceChoicePrefs.isChosen) {
    ModalManager.fullscreen.showCustomModal { close ->
      FlexAiServicePickerOverlay(
        isFirstChoice = !FlexAiServiceChoicePrefs.isChosen,
        onDismiss = close,
        onSelected = { selectedUrl ->
          close()
          launchFlexAiWebView(selectedUrl)
        }
      )
    }
  } else {
    launchFlexAiWebView()
  }
}

@Composable
fun FlexAiServicePickerOverlay(
  isFirstChoice: Boolean,
  onDismiss: () -> Unit,
  onSelected: (String) -> Unit,
) {
  BackHandler(onBack = onDismiss)
  Box(
    modifier = Modifier
      .fillMaxSize()
      .background(Color.Black.copy(alpha = 0.45f))
      .clickable(
        interactionSource = remember { MutableInteractionSource() },
        indication = null,
        onClick = onDismiss
      ),
    contentAlignment = Alignment.Center
  ) {
    LiquidGlassSurface(
      modifier = Modifier
        .fillMaxWidth()
        .widthIn(max = 520.dp)
        .padding(horizontal = 16.dp, vertical = 24.dp)
        .clickable(
          interactionSource = remember { MutableInteractionSource() },
          indication = null,
          onClick = {}
        ),
      shape = RoundedCornerShape(28.dp),
      cornerRadius = 28.dp,
      blurRadius = 10.dp
    ) {
      FlexAiServicePickerContent(
        isFirstChoice = isFirstChoice,
        onDismiss = onDismiss,
        onSelected = onSelected
      )
    }
  }
}

@Composable
fun FlexAiServicePickerContent(
  isFirstChoice: Boolean,
  onDismiss: () -> Unit,
  onSelected: (String) -> Unit,
) {
  val cfg = FlexWebAiStore.configState.value
  var customUrl by remember(cfg.currentUrl) { mutableStateOf("") }
  val clipboard = LocalClipboardManager.current

  Column(
    modifier = Modifier
      .fillMaxWidth()
      .imePadding()
      .verticalScroll(rememberScrollState())
      .padding(18.dp),
    verticalArrangement = Arrangement.spacedBy(12.dp)
  ) {
    Row(
      modifier = Modifier.fillMaxWidth(),
      verticalAlignment = Alignment.CenterVertically,
      horizontalArrangement = Arrangement.SpaceBetween
    ) {
      Row(
        modifier = Modifier.weight(1f),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp)
      ) {
        FlexAiLiquidCapsuleBadge(
          height = 32.dp,
          minWidth = 46.dp,
          horizontalPadding = 10.dp,
          fontSize = 13.sp,
          letterSpacing = 1.sp
        )
        Column(modifier = Modifier.weight(1f)) {
          Text(
            text = if (isFirstChoice) "Choose AI Service" else "Change AI Service",
            fontSize = 18.sp,
            fontWeight = FontWeight.Bold,
            color = MaterialTheme.colors.onSurface
          )
          Text(
            text = if (isFirstChoice) {
              "Selected once — you can switch anytime later"
            } else {
              "Current: ${cfg.activeProvider.displayName} • ${cfg.displayHost}"
            },
            fontSize = 12.5.sp,
            color = MaterialTheme.colors.secondary,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis
          )
        }
      }
      IconButton(onClick = onDismiss, modifier = Modifier.size(34.dp)) {
        Icon(painterResource(MR.images.ic_close), contentDescription = "Close", tint = MaterialTheme.colors.secondary)
      }
    }

    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
      FlexWebAiSite.entries.forEach { site ->
        val isSelected = !isFirstChoice && cfg.currentUrl.equals(site.url, ignoreCase = true)
        val accent = site.provider.brandAccentColor()
        Row(
          modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(16.dp))
            .background(
              if (isSelected) accent.copy(alpha = 0.16f)
              else MaterialTheme.colors.onSurface.copy(alpha = 0.06f)
            )
            .border(
              width = if (isSelected) 1.dp else 0.dp,
              color = if (isSelected) accent.copy(alpha = 0.7f) else Color.Transparent,
              shape = RoundedCornerShape(16.dp)
            )
            .clickable {
              RichHaptics.perform(HapticPattern.SELECTION_CHANGE)
              val updated = FlexWebAiStore.setActiveUrl(
                site.url,
                providerOverride = site.provider,
                addToSaved = false
              )
              FlexAiServiceChoicePrefs.markChosen()
              onSelected(updated.currentUrl)
            }
            .padding(horizontal = 14.dp, vertical = 11.dp),
          verticalAlignment = Alignment.CenterVertically,
          horizontalArrangement = Arrangement.spacedBy(12.dp)
        ) {
          Column(modifier = Modifier.weight(1f)) {
            Text(
              text = site.label,
              fontSize = 14.5.sp,
              fontWeight = if (isSelected) FontWeight.SemiBold else FontWeight.Medium,
              color = if (isSelected) accent else MaterialTheme.colors.onSurface,
              maxLines = 1,
              overflow = TextOverflow.Ellipsis
            )
            Text(
              text = site.url.removePrefix("https://").removePrefix("http://"),
              fontSize = 12.sp,
              color = MaterialTheme.colors.secondary,
              maxLines = 1,
              overflow = TextOverflow.Ellipsis
            )
          }
          if (isSelected) {
            Icon(
              painter = painterResource(MR.images.ic_check),
              contentDescription = null,
              tint = accent,
              modifier = Modifier.size(18.dp)
            )
          }
        }
      }
    }

    if (cfg.savedLinks.isNotEmpty()) {
      Divider(color = MaterialTheme.colors.onSurface.copy(alpha = 0.10f))
      Text(
        text = "Saved Custom Sites",
        fontSize = 12.sp,
        fontWeight = FontWeight.Bold,
        color = MaterialTheme.colors.primary
      )
      Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        cfg.savedLinks.forEach { saved ->
          Row(
            modifier = Modifier
              .fillMaxWidth()
              .clip(RoundedCornerShape(12.dp))
              .background(MaterialTheme.colors.onSurface.copy(alpha = 0.06f))
              .clickable {
                RichHaptics.perform(HapticPattern.SELECTION_CHANGE)
                val updated = FlexWebAiStore.setActiveUrl(saved, providerOverride = null, addToSaved = false)
                FlexAiServiceChoicePrefs.markChosen()
                onSelected(updated.currentUrl)
              }
              .padding(horizontal = 10.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically
          ) {
            Text(
              text = saved,
              fontSize = 12.5.sp,
              color = MaterialTheme.colors.onSurface,
              maxLines = 1,
              overflow = TextOverflow.Ellipsis,
              modifier = Modifier.weight(1f)
            )
            Icon(
              painter = painterResource(MR.images.ic_close),
              contentDescription = "Remove",
              tint = MaterialTheme.colors.secondary,
              modifier = Modifier
                .size(18.dp)
                .clickable { FlexWebAiStore.removeSavedLink(saved) }
            )
          }
        }
      }
    }

    Divider(color = MaterialTheme.colors.onSurface.copy(alpha = 0.10f))

    Text(
      text = "Or Custom AI URL",
      fontSize = 12.sp,
      fontWeight = FontWeight.Bold,
      color = MaterialTheme.colors.primary
    )
    Row(
      modifier = Modifier.fillMaxWidth(),
      verticalAlignment = Alignment.CenterVertically,
      horizontalArrangement = Arrangement.spacedBy(8.dp)
    ) {
      OutlinedTextField(
        value = customUrl,
        onValueChange = { customUrl = it },
        singleLine = true,
        placeholder = { Text("https://...") },
        modifier = Modifier.weight(1f)
      )
      TextButton(onClick = {
        clipboard.getText()?.text?.trim()?.takeIf { it.isNotEmpty() }?.let { customUrl = it }
      }) {
        Text("Paste")
      }
    }

    Button(
      onClick = {
        val raw = customUrl.trim()
        if (raw.isEmpty()) return@Button
        val normalized = if (raw.startsWith("http://", true) || raw.startsWith("https://", true)) raw else "https://$raw"
        val updated = FlexWebAiStore.setActiveUrl(normalized, providerOverride = null, addToSaved = true)
        FlexAiServiceChoicePrefs.markChosen()
        RichHaptics.perform(HapticPattern.SUCCESS)
        onSelected(updated.currentUrl)
      },
      enabled = customUrl.isNotBlank(),
      shape = RoundedCornerShape(14.dp),
      modifier = Modifier.fillMaxWidth()
    ) {
      Text("Use Custom AI Site")
    }
  }
}
