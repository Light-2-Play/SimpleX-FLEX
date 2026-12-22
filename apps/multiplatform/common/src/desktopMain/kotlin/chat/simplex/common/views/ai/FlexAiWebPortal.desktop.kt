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
import chat.simplex.common.views.chatlist.ByeDpiBridge
import chat.simplex.common.views.helpers.ModalManager
import java.awt.Desktop
import java.io.File
import java.net.URI

actual fun launchFlexAiWebView(initialUrl: String?) {
  FlexWebAiStore.ensureLoaded()
  if (!initialUrl.isNullOrBlank()) {
    FlexWebAiStore.setActiveUrl(initialUrl)
  }
  ModalManager.center.showCustomModal { close ->
    DesktopWebAiPortalDialog(close = close)
  }
}

@Composable
private fun DesktopWebAiPortalDialog(close: () -> Unit) {
  val cfg = FlexWebAiStore.configState.value
  var urlText by remember(cfg.currentUrl) { mutableStateOf(cfg.currentUrl) }
  var providerOverride by remember { mutableStateOf<AiProvider?>(null) }
  var useVpnProxy by remember { mutableStateOf(ByeDpiBridge.isRunning.value) }
  val clipboard = LocalClipboardManager.current

  Box(
    modifier = Modifier
      .fillMaxSize()
      .background(Color.Black.copy(alpha = 0.45f))
      .clickable(
        interactionSource = remember { MutableInteractionSource() },
        indication = null,
        onClick = close
      ),
    contentAlignment = Alignment.Center
  ) {
    LiquidGlassSurface(
      modifier = Modifier
        .widthIn(min = 380.dp, max = 560.dp)
        .padding(20.dp)
        .clickable(
          interactionSource = remember { MutableInteractionSource() },
          indication = null,
          onClick = {}
        ),
      shape = RoundedCornerShape(28.dp),
      cornerRadius = 28.dp,
      blurRadius = 10.dp
    ) {
      Column(
        modifier = Modifier
          .fillMaxWidth()
          .verticalScroll(rememberScrollState())
          .padding(20.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
      ) {
        Row(
          modifier = Modifier.fillMaxWidth(),
          verticalAlignment = Alignment.CenterVertically,
          horizontalArrangement = Arrangement.SpaceBetween
        ) {
          Column(Modifier.weight(1f)) {
            Text(
              text = "FLEX AI Portal",
              fontSize = 18.sp,
              fontWeight = FontWeight.Bold,
              color = MaterialTheme.colors.onSurface
            )
            Text(
              text = "${cfg.activeProvider.displayName} • ${cfg.displayHost}",
              fontSize = 12.5.sp,
              color = MaterialTheme.colors.secondary,
              maxLines = 1,
              overflow = TextOverflow.Ellipsis
            )
          }
          TextButton(onClick = close) {
            Text("Close", color = MaterialTheme.colors.secondary)
          }
        }

        Button(
          onClick = {
            close()
            ModalManager.fullscreen.showCustomModal { aiClose ->
              FlexAiChatView(close = aiClose)
            }
          },
          shape = RoundedCornerShape(16.dp),
          modifier = Modifier.fillMaxWidth(),
          colors = ButtonDefaults.buttonColors(
            backgroundColor = MaterialTheme.colors.primary,
            contentColor = MaterialTheme.colors.onPrimary
          )
        ) {
          Text("Open Built-in AI Chat (inside SimpleX FLEX)", fontWeight = FontWeight.SemiBold)
        }

        Divider(color = MaterialTheme.colors.onSurface.copy(alpha = 0.12f))

        Text(
          text = "Web AI Link",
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
            value = urlText,
            onValueChange = { urlText = it },
            singleLine = true,
            placeholder = { Text("https://gemini.google.com/app") },
            modifier = Modifier.weight(1f)
          )
          TextButton(onClick = {
            clipboard.getText()?.text?.trim()?.takeIf { it.isNotEmpty() }?.let { urlText = it }
          }) {
            Text("Paste")
          }
        }

        Text(
          text = "AI Providers",
          fontSize = 12.sp,
          fontWeight = FontWeight.Bold,
          color = MaterialTheme.colors.primary
        )

        Row(
          modifier = Modifier
            .fillMaxWidth()
            .horizontalScroll(rememberScrollState()),
          horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
          FlexWebAiSite.entries.forEach { site ->
            val selected = cfg.currentUrl.equals(site.url, ignoreCase = true)
            Box(
              modifier = Modifier
                .clip(RoundedCornerShape(16.dp))
                .background(
                  if (selected) MaterialTheme.colors.primary.copy(alpha = 0.22f)
                  else MaterialTheme.colors.onSurface.copy(alpha = 0.08f)
                )
                .clickable {
                  val updated = FlexWebAiStore.setActiveUrl(site.url, providerOverride = site.provider, addToSaved = false)
                  urlText = updated.currentUrl
                  providerOverride = site.provider
                }
                .padding(horizontal = 12.dp, vertical = 7.dp)
            ) {
              Text(
                text = site.label,
                fontSize = 13.sp,
                fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
                color = if (selected) MaterialTheme.colors.primary else MaterialTheme.colors.onSurface
              )
            }
          }
        }

        if (cfg.savedLinks.isNotEmpty()) {
          Text(
            text = "Saved Links",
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
                    urlText = saved
                    providerOverride = null
                  }
                  .padding(horizontal = 10.dp, vertical = 6.dp),
                verticalAlignment = Alignment.CenterVertically
              ) {
                Text(
                  text = saved,
                  fontSize = 12.5.sp,
                  maxLines = 1,
                  overflow = TextOverflow.Ellipsis,
                  modifier = Modifier.weight(1f)
                )
                Text(
                  text = "✕",
                  fontSize = 13.sp,
                  color = MaterialTheme.colors.secondary,
                  modifier = Modifier
                    .clickable { FlexWebAiStore.removeSavedLink(saved) }
                    .padding(horizontal = 6.dp)
                )
              }
            }
          }
        }

        if (ByeDpiBridge.isRunning.value) {
          Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
          ) {
            Text(
              text = "Route Web AI window via In-App VPN (:20808)",
              fontSize = 13.sp,
              color = MaterialTheme.colors.onSurface,
              modifier = Modifier.weight(1f)
            )
            LiquidSwitch(
              checked = useVpnProxy,
              onCheckedChange = { useVpnProxy = it }
            )
          }
        }

        Row(
          modifier = Modifier.fillMaxWidth(),
          horizontalArrangement = Arrangement.End,
          verticalAlignment = Alignment.CenterVertically
        ) {
          OutlinedButton(
            onClick = {
              val updated = FlexWebAiStore.setActiveUrl(urlText, providerOverride = providerOverride, addToSaved = true)
              openInSystemBrowser(updated.currentUrl)
              close()
            },
            shape = RoundedCornerShape(14.dp)
          ) {
            Text("Browser")
          }
          Spacer(Modifier.width(8.dp))
          Button(
            onClick = {
              val updated = FlexWebAiStore.setActiveUrl(urlText, providerOverride = providerOverride, addToSaved = true)
              launchIsolatedAppWindow(updated.currentUrl, useSocksProxy = useVpnProxy && ByeDpiBridge.isRunning.value)
              close()
            },
            shape = RoundedCornerShape(14.dp)
          ) {
            Text("Open App Window")
          }
        }
      }
    }
  }
}

private fun launchIsolatedAppWindow(url: String, useSocksProxy: Boolean) {
  val browserExe = findChromiumBrowserExecutable()
  if (browserExe == null) {
    openInSystemBrowser(url)
    return
  }
  val profileDir = File(getAppFilePath("flex_settings_dir"), "web_ai_profile").apply { mkdirs() }
  val cmd = mutableListOf(
    browserExe.absolutePath,
    "--app=$url",
    "--user-data-dir=${profileDir.absolutePath}",
    "--window-size=1120,780"
  )
  if (useSocksProxy) {
    cmd.add("--proxy-server=socks5://127.0.0.1:20808")
  }
  runCatching {
    ProcessBuilder(cmd).start()
  }.onFailure {
    openInSystemBrowser(url)
  }
}

private fun findChromiumBrowserExecutable(): File? {
  val programFiles = System.getenv("ProgramFiles") ?: "C:\\Program Files"
  val programFilesX86 = System.getenv("ProgramFiles(x86)") ?: "C:\\Program Files (x86)"
  val localAppData = System.getenv("LOCALAPPDATA") ?: ""
  val candidates = listOf(
    File(programFilesX86, "Microsoft\\Edge\\Application\\msedge.exe"),
    File(programFiles, "Microsoft\\Edge\\Application\\msedge.exe"),
    File(programFiles, "Google\\Chrome\\Application\\chrome.exe"),
    File(programFilesX86, "Google\\Chrome\\Application\\chrome.exe"),
    File(localAppData, "Google\\Chrome\\Application\\chrome.exe"),
    File(programFiles, "BraveSoftware\\Brave-Browser\\Application\\brave.exe"),
    File(localAppData, "BraveSoftware\\Brave-Browser\\Application\\brave.exe")
  )
  return candidates.firstOrNull { it.exists() && it.isFile }
}

private fun openInSystemBrowser(url: String) {
  runCatching {
    if (Desktop.isDesktopSupported()) {
      Desktop.getDesktop().browse(URI(url))
    }
  }
}
