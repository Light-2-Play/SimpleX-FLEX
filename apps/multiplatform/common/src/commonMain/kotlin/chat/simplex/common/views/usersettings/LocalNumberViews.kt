package chat.simplex.common.views.usersettings

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import chat.simplex.common.platform.*
import chat.simplex.res.MR
import dev.icerock.moko.resources.compose.painterResource

/**
 * Own Profile Settings block:
 * - 6–12 char Local Number input
 * - "Share with: Contacts / Verified / Selected" selector
 * - Contact picker when "Selected" is active
 */
@Composable
fun LocalNumberProfileSection(
  availableContacts: List<LocalNumberContactTarget>,
  onConfigChanged: () -> Unit,
  modifier: Modifier = Modifier
) {
  LaunchedEffect(Unit) { LocalNumberManager.ensureLoaded() }

  val config = LocalNumberManager.configState.value
  var numberDraft by remember(config.number) { mutableStateOf(config.number) }
  var shareMode by remember(config.shareMode) { mutableStateOf(config.shareMode) }
  var selectedIds by remember(config.selectedContactIds) { mutableStateOf(config.selectedContactIds) }
  var showContactPicker by remember { mutableStateOf(false) }

  val normalizedDraft = LocalNumberManager.normalize(numberDraft)
  val errorText = LocalNumberManager.validationError(numberDraft)
  val hasUnsavedNumber = normalizedDraft != config.number
  val canSave = errorText == null && hasUnsavedNumber

  Column(
    modifier = modifier
      .fillMaxWidth()
      .padding(horizontal = 16.dp, vertical = 10.dp),
    verticalArrangement = Arrangement.spacedBy(10.dp)
  ) {
    Row(
      modifier = Modifier.fillMaxWidth(),
      verticalAlignment = Alignment.CenterVertically,
      horizontalArrangement = Arrangement.SpaceBetween
    ) {
      Text(
        text = "Local Number",
        fontSize = 15.5.sp,
        fontWeight = FontWeight.SemiBold,
        color = MaterialTheme.colors.onSurface
      )
      Text(
        text = if (normalizedDraft.isEmpty()) "Not set" else "${normalizedDraft.length}/${LocalNumberManager.MAX_LENGTH}",
        fontSize = 12.sp,
        color = if (errorText != null) MaterialTheme.colors.error else MaterialTheme.colors.secondary
      )
    }

    Row(
      modifier = Modifier.fillMaxWidth(),
      verticalAlignment = Alignment.CenterVertically,
      horizontalArrangement = Arrangement.spacedBy(8.dp)
    ) {
      OutlinedTextField(
        value = numberDraft,
        onValueChange = { input ->
          val cleaned = input.filter { it.isLetterOrDigit() || it == '-' || it == ' ' }
          if (LocalNumberManager.normalize(cleaned).length <= LocalNumberManager.MAX_LENGTH) {
            numberDraft = cleaned
          }
        },
        singleLine = true,
        isError = errorText != null,
        placeholder = { Text("6–12 characters (e.g. 482910)") },
        modifier = Modifier.weight(1f),
        shape = RoundedCornerShape(14.dp)
      )

      if (canSave) {
        Button(
          onClick = {
            if (LocalNumberManager.updateConfig(normalizedDraft, shareMode, selectedIds)) {
              RichHaptics.perform(HapticPattern.SUCCESS)
              onConfigChanged()
            }
          },
          shape = RoundedCornerShape(14.dp),
          colors = ButtonDefaults.buttonColors(
            backgroundColor = MaterialTheme.colors.primary,
            contentColor = MaterialTheme.colors.onPrimary
          )
        ) {
          Text("Save", fontWeight = FontWeight.SemiBold)
        }
      }
    }

    if (errorText != null) {
      Text(
        text = errorText,
        fontSize = 12.sp,
        color = MaterialTheme.colors.error
      )
    }

    // "Share with: Contacts / Verified / Selected"
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
      Text(
        text = "Share with:",
        fontSize = 13.sp,
        fontWeight = FontWeight.Medium,
        color = MaterialTheme.colors.secondary
      )

      Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(8.dp)
      ) {
        LocalNumberShareMode.entries.forEach { mode ->
          val active = shareMode == mode
          Box(
            modifier = Modifier
              .weight(1f)
              .clip(CircleShape)
              .background(
                if (active) MaterialTheme.colors.primary.copy(alpha = 0.22f)
                else MaterialTheme.colors.onSurface.copy(alpha = 0.07f)
              )
              .border(
                width = if (active) 1.dp else 0.5.dp,
                color = if (active) MaterialTheme.colors.primary.copy(alpha = 0.65f)
                else MaterialTheme.colors.onSurface.copy(alpha = 0.14f),
                shape = CircleShape
              )
              .clickable {
                RichHaptics.perform(HapticPattern.SELECTION_CHANGE)
                shareMode = mode
                if (mode == LocalNumberShareMode.SELECTED) {
                  showContactPicker = true
                }
                if (LocalNumberManager.isValidOrEmpty(normalizedDraft)) {
                  LocalNumberManager.updateConfig(normalizedDraft, mode, selectedIds)
                  onConfigChanged()
                }
              }
              .padding(vertical = 8.dp),
            contentAlignment = Alignment.Center
          ) {
            Text(
              text = mode.label,
              fontSize = 12.5.sp,
              fontWeight = if (active) FontWeight.SemiBold else FontWeight.Normal,
              color = if (active) MaterialTheme.colors.primary else MaterialTheme.colors.onSurface
            )
          }
        }
      }
    }

    AnimatedVisibility(visible = shareMode == LocalNumberShareMode.SELECTED) {
      Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Row(
          modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(12.dp))
            .background(MaterialTheme.colors.onSurface.copy(alpha = 0.06f))
            .clickable {
              RichHaptics.perform(HapticPattern.CLICK)
              showContactPicker = !showContactPicker
            }
            .padding(horizontal = 12.dp, vertical = 10.dp),
          verticalAlignment = Alignment.CenterVertically,
          horizontalArrangement = Arrangement.SpaceBetween
        ) {
          Text(
            text = "Selected contacts (${selectedIds.size})",
            fontSize = 13.5.sp,
            fontWeight = FontWeight.Medium,
            color = MaterialTheme.colors.onSurface
          )
          Text(
            text = if (showContactPicker) "Hide" else "Choose",
            fontSize = 13.sp,
            fontWeight = FontWeight.SemiBold,
            color = MaterialTheme.colors.primary
          )
        }

        AnimatedVisibility(visible = showContactPicker) {
          Column(
            modifier = Modifier
              .fillMaxWidth()
              .clip(RoundedCornerShape(14.dp))
              .background(MaterialTheme.colors.surface)
              .border(0.75.dp, MaterialTheme.colors.onSurface.copy(alpha = 0.12f), RoundedCornerShape(14.dp))
              .padding(vertical = 4.dp)
          ) {
            if (availableContacts.isEmpty()) {
              Text(
                text = "No contacts available yet",
                fontSize = 12.5.sp,
                color = MaterialTheme.colors.secondary,
                modifier = Modifier.padding(12.dp)
              )
            } else {
              availableContacts.forEach { contact ->
                val checked = contact.contactId in selectedIds
                Row(
                  modifier = Modifier
                    .fillMaxWidth()
                    .clickable {
                      RichHaptics.perform(HapticPattern.TICK)
                      val updated = if (checked) selectedIds - contact.contactId else selectedIds + contact.contactId
                      selectedIds = updated
                      if (LocalNumberManager.isValidOrEmpty(normalizedDraft)) {
                        LocalNumberManager.updateConfig(normalizedDraft, shareMode, updated)
                        onConfigChanged()
                      }
                    }
                    .padding(horizontal = 12.dp, vertical = 8.dp),
                  verticalAlignment = Alignment.CenterVertically,
                  horizontalArrangement = Arrangement.SpaceBetween
                ) {
                  Text(
                    text = contact.displayName + if (contact.isVerified) " ✓" else "",
                    fontSize = 13.5.sp,
                    color = MaterialTheme.colors.onSurface,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f)
                  )
                  Checkbox(
                    checked = checked,
                    onCheckedChange = null
                  )
                }
              }
            }
          }
        }
      }
    }

    Text(
      text = "Shared peer-to-peer with eligible SimpleX FLEX users. Contacts who receive your Local Number can see it in your profile and call you via WebRTC from Search.",
      fontSize = 12.sp,
      color = MaterialTheme.colors.secondary
    )
  }
}

/**
 * Shown inside "Search or Paste SimpleX Link" when the query matches a contact's Local Number.
 */
@Composable
fun LocalNumberSearchCallBanner(
  query: String,
  resolveDisplayName: (Long) -> String?,
  onStartVoiceCall: (Long) -> Unit,
  onStartVideoCall: (Long) -> Unit,
  modifier: Modifier = Modifier
) {
  LaunchedEffect(Unit) { LocalNumberManager.ensureLoaded() }
  val matches = remember(query, LocalNumberManager.peerNumbersByContactId.size) {
    LocalNumberManager.findPeersByExactNumber(query)
  }
  if (matches.isEmpty()) return

  Column(
    modifier = modifier
      .fillMaxWidth()
      .padding(horizontal = 12.dp, vertical = 6.dp),
    verticalArrangement = Arrangement.spacedBy(8.dp)
  ) {
    matches.forEach { peer ->
      val name = resolveDisplayName(peer.contactId) ?: return@forEach
      Row(
        modifier = Modifier
          .fillMaxWidth()
          .clip(RoundedCornerShape(16.dp))
          .background(MaterialTheme.colors.primary.copy(alpha = 0.12f))
          .border(0.85.dp, MaterialTheme.colors.primary.copy(alpha = 0.35f), RoundedCornerShape(16.dp))
          .padding(horizontal = 14.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween
      ) {
        Column(modifier = Modifier.weight(1f).padding(end = 8.dp)) {
          Text(
            text = name,
            fontSize = 15.sp,
            fontWeight = FontWeight.SemiBold,
            color = MaterialTheme.colors.onSurface,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis
          )
          Text(
            text = "Local Number: ${peer.rawNumber}",
            fontSize = 12.5.sp,
            color = MaterialTheme.colors.primary
          )
        }
        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
          IconButton(
            onClick = {
              RichHaptics.perform(HapticPattern.CLICK)
              onStartVoiceCall(peer.contactId)
            }
          ) {
            Icon(
              painter = painterResource(MR.images.ic_call),
              contentDescription = "Voice Call",
              tint = MaterialTheme.colors.primary
            )
          }
          IconButton(
            onClick = {
              RichHaptics.perform(HapticPattern.CLICK)
              onStartVideoCall(peer.contactId)
            }
          ) {
            Icon(
              painter = painterResource(MR.images.ic_videocam),
              contentDescription = "Video Call",
              tint = MaterialTheme.colors.primary
            )
          }
        }
      }
    }
  }
}

/**
 * Shown inside a contact's profile screen within a chat when that contact shared their Local Number.
 */
@Composable
fun ContactLocalNumberSection(
  contactId: Long,
  onStartVoiceCall: () -> Unit,
  onStartVideoCall: () -> Unit,
  modifier: Modifier = Modifier
) {
  LaunchedEffect(Unit) { LocalNumberManager.ensureLoaded() }
  val number = LocalNumberManager.peerNumbersByContactId[contactId]?.rawNumber ?: return
  val clipboard = LocalClipboardManager.current
  var copied by remember(number) { mutableStateOf(false) }

  Row(
    modifier = modifier
      .fillMaxWidth()
      .padding(horizontal = 16.dp, vertical = 10.dp),
    verticalAlignment = Alignment.CenterVertically,
    horizontalArrangement = Arrangement.SpaceBetween
  ) {
    Column(
      modifier = Modifier
        .weight(1f)
        .clickable {
          RichHaptics.perform(HapticPattern.CLICK)
          clipboard.setText(AnnotatedString(number))
          copied = true
        }
    ) {
      Text(
        text = "Local Number",
        fontSize = 12.5.sp,
        color = MaterialTheme.colors.secondary
      )
      Text(
        text = if (copied) "$number • Copied" else number,
        fontSize = 15.5.sp,
        fontWeight = FontWeight.SemiBold,
        color = MaterialTheme.colors.onSurface
      )
    }
    Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
      IconButton(
        onClick = {
          RichHaptics.perform(HapticPattern.CLICK)
          onStartVoiceCall()
        }
      ) {
        Icon(
          painter = painterResource(MR.images.ic_call),
          contentDescription = "Voice Call",
          tint = MaterialTheme.colors.primary
        )
      }
      IconButton(
        onClick = {
          RichHaptics.perform(HapticPattern.CLICK)
          onStartVideoCall()
        }
      ) {
        Icon(
          painter = painterResource(MR.images.ic_videocam),
          contentDescription = "Video Call",
          tint = MaterialTheme.colors.primary
        )
      }
    }
  }
}
