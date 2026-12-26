package chat.simplex.common.views.usersettings

import SectionBottomSpacer
import androidx.compose.desktop.ui.tooling.preview.Preview
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import chat.simplex.common.model.*
import chat.simplex.common.platform.*
import chat.simplex.common.ui.theme.*
import chat.simplex.common.views.*
import chat.simplex.common.views.helpers.*
import chat.simplex.common.views.onboarding.ReadableText
import chat.simplex.res.*
import dev.icerock.moko.resources.compose.painterResource
import dev.icerock.moko.resources.compose.stringResource
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.net.URI

@Composable
fun UserProfileView(chatModel: ChatModel, close: () -> Unit) {
  val u = remember { chatModel.currentUser }
  val user = u.value
  KeyChangeEffect(u.value?.remoteHostId, u.value?.userId) {
    close()
  }

  if (user != null) {
    var profile by remember { mutableStateOf(user.profile.toProfile()) }
    val activeRh = chatModel.remoteHostId()
    val availableContacts = remember(chatModel.chats.value, activeRh) {
      chatModel.chats.value.mapNotNull { chat ->
        val ci = chat.chatInfo
        if (chat.remoteHostId == activeRh && ci is ChatInfo.Direct && !ci.isAirMessage && ci.contact.active && !ci.contact.chatDeleted) {
          LocalNumberContactTarget(
            contactId = ci.contact.contactId,
            displayName = ci.contact.displayName,
            isVerified = ci.contact.verified
          )
        } else null
      }.sortedBy { it.displayName.lowercase() }
    }

    UserProfileLayout(
      profile = profile,
      availableContacts = availableContacts,
      onLocalNumberChanged = { StorySyncManager.syncLocalNumberNow(chatModel) },
      close = close,
      saveProfile = { displayName, fullName, shortDescr, description, image ->
        withBGApi {
          val updatedProfile = profile.copy(
            displayName = displayName.trim(),
            fullName = fullName.trim(),
            shortDescr = shortDescr.trim().ifEmpty { null },
            description = description.trim().ifEmpty { null },
            image = image
          )
          val updated = chatModel.controller.apiUpdateProfile(user.remoteHostId, updatedProfile)
          if (updated != null) {
            val (newProfile, _) = updated
            val prevHadGif = HdGifAvatarManager.getGifFileSync(profile.image) != null
            val newGifFile = HdGifAvatarManager.getGifFileSync(newProfile.image)
            if (newGifFile != null && newProfile.image != null) {
              StorySyncManager.broadcastGifAvatar(chatModel, newGifFile, avatarKey(newProfile.image), newProfile.image)
            } else if (prevHadGif) {
              StorySyncManager.broadcastGifAvatarDeletion(chatModel)
            }
            chatModel.updateCurrentUser(user.remoteHostId, newProfile)
            profile = newProfile
            close()
          }
        }
      }
    )
  }
}



@Composable
fun UserProfileLayout(
  profile: Profile,
  availableContacts: List<LocalNumberContactTarget> = emptyList(),
  onLocalNumberChanged: () -> Unit = {},
  close: () -> Unit,
  saveProfile: (String, String, String, String, String?) -> Unit,
) {

  val bottomSheetModalState = rememberModalBottomSheetState(initialValue = ModalBottomSheetValue.Hidden)
  val displayName = remember { mutableStateOf(profile.displayName) }
  val fullName = remember { mutableStateOf(profile.fullName) }
  val shortDescr = remember { mutableStateOf(profile.shortDescr ?: "") }
  val description = remember { mutableStateOf(profile.description ?: "") }
  val chosenImage = rememberSaveable { mutableStateOf<URI?>(null) }
  val profileImage = rememberSaveable { mutableStateOf(profile.image) }
  val scope = rememberCoroutineScope()
  val scrollState = rememberScrollState()
  val keyboardState by getKeyboardState()
  var savedKeyboardState by remember { mutableStateOf(keyboardState) }
  val focusRequester = remember { FocusRequester() }
  val descrFocusRequester = remember { FocusRequester() }
  var editingDescription by remember { mutableStateOf(false) }
  var compressingAvatar by remember { mutableStateOf(false) }
  var showAvatarPreview by remember { mutableStateOf(false) }

  if (showAvatarPreview && profileImage.value != null) {
    AvatarPreviewDialog(
      image = profileImage.value!!,
      title = displayName.value.trim().ifEmpty { profile.displayName },
      onDismiss = { showAvatarPreview = false }
    )
  }

  ModalBottomSheetLayout(
    scrimColor = Color.Black.copy(alpha = 0.12F),
    sheetContent = {
      GetImageBottomSheet(
        chosenImage,
       onImageChange = { bitmap ->
     val pickedUri = chosenImage.value
     scope.launch {
       compressingAvatar = true
       try {
         val prepared = prepareAvatarFromUri(
           uri = pickedUri,
           fallbackBitmap = bitmap,
           maxStaticDataSize = 12500,
           maxGifBytes = MAX_GIF_AVATAR_BYTES
         )
         if (prepared.gifTooLargeFallback) {
           showToast("GIF exceeds 4 MB limit, saved as image")
         }
         profileImage.value = prepared.staticImage
       } finally {
         compressingAvatar = false
       }
     }
   },
        hideBottomSheet = {
          scope.launch { bottomSheetModalState.hide() }
        }
      )
    },
    sheetState = bottomSheetModalState,
    sheetShape = RoundedCornerShape(topStart = 18.dp, topEnd = 18.dp)
  ) {
    fun dataUnchanged(): Boolean =
      displayName.value.trim() == profile.displayName &&
          fullName.value.trim() == profile.fullName &&
          shortDescr.value.trim() == (profile.shortDescr ?: "") &&
          description.value.trim() == (profile.description ?: "") &&
          profile.image == profileImage.value

    fun onClose(close: () -> Unit): Boolean = if (dataUnchanged() || !canSaveProfile(displayName.value, shortDescr.value, profile)) {
      chatModel.centerPanelBackgroundClickHandler = null
      close()
      false
    } else {
      showUnsavedChangesAlert(
        {
          chatModel.centerPanelBackgroundClickHandler = null
          saveProfile(displayName.value, fullName.value, shortDescr.value, description.value, profileImage.value)
        },
        {
          chatModel.centerPanelBackgroundClickHandler = null
          close()
        }
      )
      true
    }

    DisposableEffect(Unit) {
      onDispose { chatModel.centerPanelBackgroundClickHandler = null }
    }
    LaunchedEffect(Unit) {
      chatModel.centerPanelBackgroundClickHandler = {
        onClose(close = { ModalManager.start.closeModals() })
      }
    }
    LaunchedEffect(editingDescription) {
      if (editingDescription) {
        delay(200)
        descrFocusRequester.requestFocus()
      }
    }

    ModalView(close = if (editingDescription) ({ editingDescription = false }) else ({ onClose(close) })) {
      if (editingDescription) {
        val oneHandUI = remember { ChatController.appPrefs.oneHandUI.state }
        Column(Modifier.fillMaxSize().imePadding().padding(horizontal = DEFAULT_PADDING)) {
          if (oneHandUI.value) {
            Spacer(Modifier.padding(top = DEFAULT_PADDING + 5.dp).windowInsetsTopHeight(WindowInsets.statusBars))
          } else {
            Spacer(Modifier.statusBarsPadding().padding(top = AppBarHeight * fontSizeSqrtMultiplier))
          }
          AppBarTitle(stringResource(MR.strings.profile_description__field), withPadding = false)
          Box(Modifier.weight(1f, fill = false).padding(bottom = DEFAULT_PADDING)) {
            TextEditor(
              description,
              Modifier.heightIn(min = 140.dp),
              placeholder = stringResource(MR.strings.enter_description_optional),
              contentPadding = PaddingValues(),
              focusRequester = descrFocusRequester,
              maxLines = Int.MAX_VALUE
            )
          }
          if (oneHandUI.value) {
            Spacer(Modifier.navigationBarsPadding().padding(bottom = AppBarHeight * fontSizeSqrtMultiplier))
          } else {
            Spacer(Modifier.windowInsetsBottomHeight(WindowInsets.systemBars))
          }
        }
        return@ModalView
      }

      ColumnWithScrollBar(
        Modifier.padding(horizontal = DEFAULT_PADDING),
      ) {
        AppBarTitle(stringResource(MR.strings.your_current_profile), withPadding = false)
        ReadableText(generalGetString(MR.strings.your_profile_is_stored_on_device_and_shared_only_with_contacts_simplex_cannot_see_it), TextAlign.Center)
        Column(
          Modifier.fillMaxWidth()
        ) {
          Column(
            Modifier
              .fillMaxWidth()
              .padding(bottom = 24.dp),
            horizontalAlignment = Alignment.CenterHorizontally
          ) {
            Box(contentAlignment = Alignment.TopEnd) {
              Box(contentAlignment = Alignment.Center) {
                // story-контейнер для собственного профиля (contactId = null)
                StoryAvatarContainer(
                  contactId = null,
                  avatarSize = 108.dp
                ) {
                  ProfileImage(
                    90.dp,
                    profileImage.value,
                    color = MaterialTheme.colors.secondary.copy(alpha = 0.1f),
                    modifier = Modifier.centeredIn(108.dp)
                  )
                }
                if (compressingAvatar) {
                  CircularProgressIndicator(
                    modifier = Modifier.size(32.dp),
                    strokeWidth = 2.5.dp,
                    color = MaterialTheme.colors.primary
                  )
                } else {
                  EditImageButton { scope.launch { bottomSheetModalState.show() } }
                }
              }
              if (profileImage.value != null && !compressingAvatar) {
                DeleteImageButton { profileImage.value = null }
              }
            }

            if (profileImage.value != null && !compressingAvatar) {
              Spacer(Modifier.height(6.dp))
             val isGif = isGifBase64(profileImage.value) || HdGifAvatarManager.rememberGifFile(profileImage.value) != null
              Text(
                text = if (isGif) "Preview GIF" else "Preview",
                color = MaterialTheme.colors.primary,
                fontSize = 13.sp,
                modifier = Modifier
                  .clip(RoundedCornerShape(12.dp))
                  .clickable { showAvatarPreview = true }
                  .padding(horizontal = 12.dp, vertical = 4.dp)
              )
            }
          }

          // =====================================================================
          // 2. РАЗДЕЛ TEMPORARY CONTENT (ФОТО И ВИДЕО СТОРИС 1h..24h)
          // =====================================================================
          TemporaryContentProfileSection()
          Spacer(Modifier.height(18.dp))

          // 3. Поля профиля
          Row(Modifier.padding(bottom = DEFAULT_PADDING_HALF).fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
            Text(
              stringResource(MR.strings.display_name__field),
              fontSize = 16.sp
            )
            if (!isValidNewProfileName(displayName.value, profile)) {
              Spacer(Modifier.width(DEFAULT_PADDING_HALF))
              IconButton({ showInvalidNameAlert(mkValidName(displayName.value), displayName) }, Modifier.size(20.dp)) {
                Icon(painterResource(MR.images.ic_info), null, tint = MaterialTheme.colors.error)
              }
            }
          }
          ProfileNameField(displayName, "", { isValidNewProfileName(it, profile) }, focusRequester)
          if (showFullName(profile)) {
            Spacer(Modifier.height(DEFAULT_PADDING))
            Text(
              stringResource(MR.strings.full_name__field),
              fontSize = 16.sp,
              modifier = Modifier.padding(bottom = DEFAULT_PADDING_HALF)
            )
            ProfileNameField(fullName)
          }

          Spacer(Modifier.height(DEFAULT_PADDING))

          Row(Modifier.padding(bottom = DEFAULT_PADDING_HALF).fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
            Text(
              stringResource(MR.strings.short_descr__field),
              fontSize = 16.sp,
            )
            if (!bioFitsLimit(shortDescr.value)) {
              Spacer(Modifier.size(DEFAULT_PADDING_HALF))
              IconButton(
                onClick = { AlertManager.shared.showAlertMsg(title = generalGetString(MR.strings.bio_too_large)) },
                Modifier.size(20.dp)
              ) {
                Icon(painterResource(MR.images.ic_info), null, tint = MaterialTheme.colors.error)
              }
            }
          }
          ProfileNameField(shortDescr)

          Spacer(Modifier.height(DEFAULT_PADDING))
          Text(
            stringResource(if (description.value.isBlank()) MR.strings.add_description else MR.strings.edit_description),
            color = MaterialTheme.colors.primary,
            modifier = Modifier.clickable { editingDescription = true }
          )

          Spacer(Modifier.height(DEFAULT_PADDING))
          val enabled = !dataUnchanged() && canSaveProfile(displayName.value, shortDescr.value, profile)
          val saveModifier: Modifier = Modifier.clickable(enabled) { saveProfile(displayName.value, fullName.value, shortDescr.value, description.value, profileImage.value) }
          val saveColor: Color = if (enabled) MaterialTheme.colors.primary else MaterialTheme.colors.secondary
          Text(
            stringResource(MR.strings.save_and_notify_contacts),
            modifier = saveModifier,
            color = saveColor
          )
                    Spacer(Modifier.height(22.dp))
          LiquidSettingsCard(
            modifier = Modifier.fillMaxWidth(),
            cornerRadius = 24.dp,
            rimWidth = 7.5.dp,
            backgroundColor = MaterialTheme.colors.surface
          ) {
            LocalNumberProfileSection(
              availableContacts = availableContacts,
              onConfigChanged = onLocalNumberChanged
            )
          }

        }
        Spacer(Modifier.height(DEFAULT_BOTTOM_BUTTON_PADDING))
        if (savedKeyboardState != keyboardState) {
          LaunchedEffect(keyboardState) {
            scope.launch {
              savedKeyboardState = keyboardState
              scrollState.animateScrollTo(scrollState.maxValue)
            }
          }
        }
        SectionBottomSpacer()
      }
    }
  }
}

@Composable
fun EditImageButton(click: () -> Unit) {
  IconButton(
    onClick = click,
    modifier = Modifier.size(30.dp)
  ) {
    Icon(
      painterResource(MR.images.ic_photo_camera),
      contentDescription = stringResource(MR.strings.edit_image),
      tint = MaterialTheme.colors.primary,
      modifier = Modifier.size(30.dp)
    )
  }
}

@Composable
fun DeleteImageButton(click: () -> Unit) {
  IconButton(onClick = click) {
    Icon(
      painterResource(MR.images.ic_close),
      contentDescription = stringResource(MR.strings.delete_image),
      tint = MaterialTheme.colors.primary,
    )
  }
}

private fun showUnsavedChangesAlert(save: () -> Unit, revert: () -> Unit) {
  AlertManager.shared.showAlertDialogStacked(
    title = generalGetString(MR.strings.save_preferences_question),
    confirmText = generalGetString(MR.strings.save_and_notify_contacts),
    dismissText = generalGetString(MR.strings.exit_without_saving),
    onConfirm = save,
    onDismiss = revert,
  )
}

private fun isValidNewProfileName(displayName: String, profile: Profile): Boolean =
  displayName == profile.displayName || isValidDisplayName(displayName.trim())

private fun showFullName(profile: Profile): Boolean =
  profile.fullName.trim().isNotEmpty() && profile.fullName.trim() != profile.displayName.trim()

private fun canSaveProfile(displayName: String, shortDescr: String, profile: Profile): Boolean =
  displayName.trim().isNotEmpty() && isValidNewProfileName(displayName, profile) && bioFitsLimit(shortDescr)

@Preview
@Composable
fun PreviewUserProfileLayoutEditOff() {
  SimpleXTheme {
    UserProfileLayout(
      profile = Profile.sampleData,
      close = {},
      saveProfile = { _, _, _, _, _ -> }
    )
  }
}

@Preview
@Composable
fun PreviewUserProfileLayoutEditOn() {
  SimpleXTheme {
    UserProfileLayout(
      profile = Profile.sampleData,
      close = {},
      saveProfile = { _, _, _, _, _ -> }
    )
  }
}
