package chat.simplex.app.views.call

import android.Manifest
import android.app.*
import android.content.*
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.graphics.Rect
import android.os.*
import android.util.Rational
import android.view.*
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.trackPipAnimationHintView
import androidx.compose.desktop.ui.tooling.preview.Preview
import androidx.compose.foundation.Image
import androidx.compose.foundation.LocalIndication
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.painter.Painter
import androidx.compose.ui.platform.*
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import chat.simplex.app.*
import chat.simplex.app.R
import chat.simplex.app.TAG
import chat.simplex.app.model.NtfManager
import chat.simplex.app.model.NtfManager.AcceptCallAction
import chat.simplex.common.AppLock
import chat.simplex.common.helpers.applyAppLocale
import chat.simplex.common.model.*
import chat.simplex.common.model.ChatController.appPrefs
import chat.simplex.common.platform.*
import chat.simplex.common.platform.chatModel
import chat.simplex.common.ui.theme.*
import chat.simplex.common.views.call.*
import chat.simplex.common.views.helpers.*
import chat.simplex.res.*
import com.google.accompanist.permissions.rememberMultiplePermissionsState
import dev.icerock.moko.resources.compose.stringResource
import kotlinx.coroutines.launch
import kotlinx.datetime.Clock
import java.lang.ref.WeakReference
import java.util.*
import chat.simplex.common.platform.chatModel as m

class CallActivity : ComponentActivity(), ServiceConnection {

  var boundService: CallService? = null

  override fun onCreate(savedInstanceState: Bundle?) {
    applyAppLocale(appPrefs.appLanguage)
    super.onCreate(savedInstanceState)
    enableEdgeToEdge()
    callActivity = WeakReference(this)
    when (intent?.action) {
      AcceptCallAction -> {
        val remoteHostId = intent.getLongExtra("remoteHostId", -1).takeIf { it != -1L }
        val chatId = intent.getStringExtra("chatId")
        val invitation = (m.callInvitations.values + m.activeCallInvitation.value).lastOrNull {
          it?.remoteHostId == remoteHostId && it?.contact?.id == chatId
        }
        if (invitation != null) {
          m.callManager.acceptIncomingCall(invitation = invitation)
        }
      }
    }

    setContent { CallActivityView() }

    if (isOnLockScreenNow()) {
      unlockForIncomingCall()
    }
  }

  override fun onDestroy() {
    super.onDestroy()
    (mainActivity.get() ?: this).applyAppLocale(appPrefs.appLanguage)
    if (isOnLockScreenNow()) {
      lockAfterIncomingCall()
    }
    try {
      unbindService(this)
    } catch (e: Exception) {
      Log.i(TAG, "Unable to unbind service: " + e.stackTraceToString())
    }
  }

  private fun isOnLockScreenNow() = getKeyguardManager(this).isKeyguardLocked

  fun setPipParams(video: Boolean, sourceRectHint: Rect? = null, viewRatio: Rational? = null) {
    val builder = PictureInPictureParams.Builder()
      .setAspectRatio(viewRatio?.coerceIn(Rational(100, 239)..Rational(239, 100)))
      .setSourceRectHint(sourceRectHint)
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
      builder.setAutoEnterEnabled(video)
    }
    setPictureInPictureParams(builder.build())
  }

  override fun onPictureInPictureModeChanged(isInPictureInPictureMode: Boolean, newConfig: Configuration) {
    super.onPictureInPictureModeChanged(isInPictureInPictureMode, newConfig)
    m.activeCallViewIsCollapsed.value = isInPictureInPictureMode
    val layoutType = if (!isInPictureInPictureMode) {
      LayoutType.Default
    } else {
      LayoutType.RemoteVideo
    }
    m.callCommand.add(WCallCommand.Layout(layoutType))
  }

  private fun hasGrantedPermissions(): Boolean {
    val grantedAudio = ContextCompat.checkSelfPermission(this, android.Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
    val grantedCamera = !callHasVideo() || ContextCompat.checkSelfPermission(this, android.Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED
    return grantedAudio && grantedCamera
  }

  @Deprecated("Was deprecated in OS")
  override fun onBackPressed() {
    if (isOnLockScreenNow()) {
      super.onBackPressed()
    } else if (!hasGrantedPermissions() && !callHasVideo()) {
      val call = m.activeCall.value
      if (call != null) {
        withBGApi { chatModel.callManager.endCall(call) }
      }
    } else {
      m.activeCallViewIsCollapsed.value = true
    }
  }

  override fun onPictureInPictureRequested(): Boolean {
    Log.d(TAG, "Requested picture-in-picture from the system")
    return super.onPictureInPictureRequested()
  }

  override fun onUserLeaveHint() {
    super.onUserLeaveHint()
    if (Build.VERSION.SDK_INT <= Build.VERSION_CODES.R && callHasVideo() && platform.androidPictureInPictureAllowed()) {
      enterPictureInPictureMode()
    }
  }

  override fun onResume() {
    super.onResume()
    m.activeCallViewIsCollapsed.value = false
  }

  private fun unlockForIncomingCall() {
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) {
      setShowWhenLocked(true)
      setTurnScreenOn(true)
    } else {
      window.addFlags(activityFlags)
    }
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
      getKeyguardManager(this).requestDismissKeyguard(this, null)
    }
  }

  private fun lockAfterIncomingCall() {
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) {
      setShowWhenLocked(false)
      setTurnScreenOn(false)
    } else {
      window.clearFlags(activityFlags)
    }
  }

  fun startServiceAndBind() {
    bindService(CallService.startService(), this, 0)
  }

  override fun onServiceConnected(name: ComponentName?, service: IBinder?) {
    boundService = (service as CallService.CallServiceBinder).getService()
  }

  override fun onServiceDisconnected(name: ComponentName?) {
    boundService = null
  }

  companion object {
    const val activityFlags = WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON or WindowManager.LayoutParams.FLAG_ALLOW_LOCK_WHILE_SCREEN_ON
  }
}

fun getKeyguardManager(context: Context): KeyguardManager =
  context.getSystemService(Context.KEYGUARD_SERVICE) as KeyguardManager

private fun callHasVideo() = m.activeCall.value?.hasVideo == true || m.activeCallInvitation.value?.callType?.media == CallMediaType.Video

@Composable
fun CallActivityView() {
  val switchingCall = m.switchingCall.value
  val invitation = m.activeCallInvitation.value
  val call = remember { m.activeCall }.value
  val showCallView = m.showCallView.value
  val activity = LocalContext.current as CallActivity
  LaunchedEffect(Unit) {
    snapshotFlow { m.activeCallViewIsCollapsed.value }
      .collect { collapsed ->
        when {
          collapsed -> {
            if (!platform.androidPictureInPictureAllowed() || !callHasVideo()) {
              activity.moveTaskToBack(true)
              activity.startActivity(Intent(activity, MainActivity::class.java))
            } else if (!activity.isInPictureInPictureMode && activity.lifecycle.currentState == Lifecycle.State.RESUMED) {
              activity.startActivity(Intent(activity, MainActivity::class.java))
              activity.enterPictureInPictureMode()
            }
          }
          callHasVideo() && !platform.androidPictureInPictureAllowed() -> {
            platform.androidStartCallActivity(false)
          }
          activity.isInPictureInPictureMode -> {
            platform.androidStartCallActivity(false)
          }
        }
      }
  }
  SimpleXTheme {
    var prevCall by remember { mutableStateOf(call) }
    KeyChangeEffect(m.activeCall.value, remember { appPrefs.appLanguage.state }.value) {
      if (m.activeCall.value != null) {
        prevCall = m.activeCall.value
        activity.boundService?.updateNotification()
      }
    }
    Box(Modifier.background(Color.Black)) {
      if (call != null) {
        val permissionsState = rememberMultiplePermissionsState(
          permissions = if (callHasVideo()) {
            listOf(Manifest.permission.CAMERA, Manifest.permission.RECORD_AUDIO)
          } else {
            listOf(Manifest.permission.RECORD_AUDIO)
          }
        )
        if (permissionsState.allPermissionsGranted || call.callState == CallState.Connected) {
          ActiveCallView()
          LaunchedEffect(Unit) {
            activity.startServiceAndBind()
          }
        }
        if ((!permissionsState.allPermissionsGranted && call.callState != CallState.Connected) || call.wantsToEnableCamera) {
          CallPermissionsView(remember { m.activeCallViewIsCollapsed }.value, callHasVideo() || call.wantsToEnableCamera) {
            withBGApi { chatModel.callManager.endCall(call) }
          }
          val cameraAndMicPermissions = rememberMultiplePermissionsState(permissions = listOf(Manifest.permission.CAMERA, Manifest.permission.RECORD_AUDIO))
          DisposableEffect(cameraAndMicPermissions.allPermissionsGranted) {
            onDispose {
              if (call.wantsToEnableCamera && cameraAndMicPermissions.allPermissionsGranted) {
                val activeCall = chatModel.activeCall.value
                if (activeCall != null && activeCall.contact.apiId == call.contact.apiId) {
                  chatModel.activeCall.value = activeCall.copy(wantsToEnableCamera = false)
                  chatModel.callCommand.add(WCallCommand.Media(CallMediaSource.Camera, enable = true))
                }
              }
            }
          }
        }
        val view = LocalView.current
        if (callHasVideo()) {
          val scope = rememberCoroutineScope()
          LaunchedEffect(Unit) {
            scope.launch {
              activity.setPipParams(callHasVideo(), viewRatio = Rational(view.width, view.height))
              activity.trackPipAnimationHintView(view)
            }
          }
        }
      } else if (prevCall != null) {
        prevCall?.let { ActiveCallOverlayDisabled(it) }
      }
      if (invitation != null) {
        if (call == null) {
          Surface(
            Modifier.fillMaxSize(),
            color = MaterialTheme.colors.background,
            contentColor = LocalContentColor.current
          ) {
            IncomingCallLockScreenAlert(invitation, m)
          }
        } else {
          IncomingCallAlertView(invitation, m)
        }
      }
    }
    if (!m.activeCallViewIsCollapsed.value) {
      AlertManager.shared.showInView()
    }
  }
  LaunchedEffect(invitation, call, switchingCall, showCallView) {
    if (!switchingCall && invitation == null && (!showCallView || call == null)) {
      Log.d(TAG, "CallActivityView: finishing activity")
      activity.finish()
    }
  }
}

/**
 * Related to lockscreen — Liquid Glass + Material 3 Expressive
 */
@Composable
fun IncomingCallLockScreenAlert(invitation: RcvCallInvitation, chatModel: ChatModel) {
  val cm = chatModel.callManager
  val callOnLockScreen by remember { mutableStateOf(chatModel.controller.appPrefs.callOnLockScreen.get()) }
  val context = LocalContext.current
  DisposableEffect(Unit) {
    onDispose {
      ntfManager.cancelCallNotification()
    }
  }
  IncomingCallLockScreenAlertLayout(
    invitation,
    callOnLockScreen,
    chatModel,
    rejectCall = { cm.endCall(invitation = invitation) },
    ignoreCall = {
      chatModel.activeCallInvitation.value = null
      ntfManager.cancelCallNotification()
    },
    acceptCall = {
      AppLock.recheckAuthState()
      cm.acceptIncomingCall(invitation = invitation)
    },
    openApp = {
      val intent = Intent(context, MainActivity::class.java)
        .setAction(NtfManager.OpenChatAction)
        .putExtra("userId", invitation.user.userId)
        .putExtra("chatId", invitation.contact.id)
      context.startActivity(intent)
      if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
        getKeyguardManager(context).requestDismissKeyguard((context as Activity), null)
      }
      (context as Activity).finish()
    }
  )
}

@Composable
fun IncomingCallLockScreenAlertLayout(
  invitation: RcvCallInvitation,
  callOnLockScreen: CallOnLockScreen?,
  chatModel: ChatModel,
  rejectCall: () -> Unit,
  ignoreCall: () -> Unit,
  acceptCall: () -> Unit,
  openApp: () -> Unit
) {
  val backdropState = rememberChatBackdropState()
  val primary = MaterialTheme.colors.primary
  val isLight = MaterialTheme.colors.isLight

  CompositionLocalProvider(LocalChatBackdrop provides backdropState) {
    Box(Modifier.fillMaxSize()) {
      // Захватываемый фон с мягким градиентным свечением Monet
      Box(
        modifier = Modifier
          .fillMaxSize()
          .captureChatBackdrop(backdropState)
          .background(MaterialTheme.colors.background)
          .background(
            Brush.radialGradient(
              colors = listOf(
                primary.copy(alpha = if (isLight) 0.16f else 0.24f),
                SimplexGreen.copy(alpha = if (isLight) 0.08f else 0.12f),
                Color.Transparent
              ),
              center = Offset(540f, 520f),
              radius = 950f
            )
          )
      )

      Column(
        Modifier
          .fillMaxSize()
          .statusBarsPadding()
          .navigationBarsPadding()
          .padding(horizontal = 24.dp, vertical = 28.dp),
        horizontalAlignment = Alignment.CenterHorizontally
      ) {
        IncomingCallInfo(invitation, chatModel)
        Spacer(Modifier.fillMaxHeight().weight(1f))

        if (callOnLockScreen == CallOnLockScreen.ACCEPT) {
          val avatarRingBrush = remember(primary) {
            Brush.linearGradient(listOf(primary, SimplexGreen.copy(alpha = 0.85f), primary))
          }

          Box(
            modifier = Modifier
              .size(176.dp)
              .clip(CircleShape)
              .border(2.5.dp, avatarRingBrush, CircleShape)
              .padding(6.dp),
            contentAlignment = Alignment.Center
          ) {
            if (chatModel.controller.appPrefs.notificationPreviewMode.get() == NotificationPreviewMode.HIDDEN.name) {
              ProfileImage(size = 160.dp)
            } else {
              ProfileImage(
                size = 160.dp,
                image = invitation.contact.profile.image,
                icon = invitation.contact.chatIconName
              )
            }
          }

          if (chatModel.controller.appPrefs.notificationPreviewMode.get() != NotificationPreviewMode.HIDDEN.name) {
            Spacer(Modifier.height(14.dp))
            Text(
              invitation.contact.chatViewName,
              style = MaterialTheme.typography.h2,
              fontWeight = FontWeight.Bold
            )
          }

          Spacer(Modifier.height(16.dp))
          ExpressiveWavyRecordingBar(
            modifier = Modifier.width(150.dp),
            isActive = true,
            color = SimplexGreen,
            wavelength = 20.dp,
            amplitude = 3.dp,
            strokeWidth = 2.8.dp
          )

          Spacer(Modifier.fillMaxHeight().weight(1f))

          Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceEvenly,
            verticalAlignment = Alignment.CenterVertically
          ) {
            LockScreenCallButton(
              text = stringResource(MR.strings.reject),
              icon = painterResource(R.drawable.ic_call_end_filled),
              color = Color(0xFFFF4D4F),
              isPrimaryAction = true,
              action = rejectCall
            )
            LockScreenCallButton(
              text = stringResource(MR.strings.ignore),
              icon = painterResource(R.drawable.ic_close),
              color = primary,
              action = ignoreCall
            )
            LockScreenCallButton(
              text = stringResource(MR.strings.accept),
              icon = painterResource(R.drawable.ic_check_filled),
              color = SimplexGreen,
              isPrimaryAction = true,
              action = acceptCall
            )
          }
        } else if (callOnLockScreen == CallOnLockScreen.SHOW) {
          SimpleXLogo()
          Text(stringResource(MR.strings.open_simplex_chat_to_accept_call), textAlign = TextAlign.Center, lineHeight = 22.sp)
          Spacer(Modifier.height(8.dp))
          Text(stringResource(MR.strings.allow_accepting_calls_from_lock_screen), textAlign = TextAlign.Center, style = MaterialTheme.typography.body2, lineHeight = 22.sp)
          Spacer(Modifier.fillMaxHeight().weight(1f))
          LiquidGlassSurface(
            modifier = Modifier.fillMaxWidth(0.72f),
            shape = CircleShape,
            cornerRadius = 28.dp,
            blurRadius = 8.dp,
            tintColor = primary.copy(alpha = 0.88f),
            contentColor = MaterialTheme.colors.onPrimary,
            contentAlignment = Alignment.Center
          ) {
            Row(
              modifier = Modifier
                .fillMaxWidth()
                .clickable(onClick = openApp)
                .padding(vertical = 14.dp, horizontal = 24.dp),
              horizontalArrangement = Arrangement.Center,
              verticalAlignment = Alignment.CenterVertically
            ) {
              Icon(
                painter = painterResource(R.drawable.ic_check_filled),
                contentDescription = null,
                tint = MaterialTheme.colors.onPrimary,
                modifier = Modifier.size(20.dp)
              )
              Spacer(Modifier.width(8.dp))
              Text(
                text = stringResource(MR.strings.open_verb),
                fontWeight = FontWeight.Bold,
                fontSize = 15.sp,
                color = MaterialTheme.colors.onPrimary
              )
            }
          }
        }
      }
    }
  }
}

@Composable
private fun SimpleXLogo() {
  Image(
    painter = painterResource(if (isInDarkTheme()) R.drawable.logo_light else R.drawable.logo),
    contentDescription = stringResource(MR.strings.image_descr_simplex_logo),
    modifier = Modifier
      .padding(vertical = DEFAULT_PADDING)
      .fillMaxWidth(0.80f)
  )
}

@Composable
private fun LockScreenCallButton(
  text: String,
  icon: Painter,
  color: Color,
  isPrimaryAction: Boolean = false,
  action: () -> Unit
) {
  val view = LocalView.current
  val interactionSource = remember { MutableInteractionSource() }
  val isLight = MaterialTheme.colors.isLight
  val glassTint = if (isPrimaryAction) {
    color.copy(alpha = if (isLight) 0.24f else 0.30f)
  } else {
    color.copy(alpha = if (isLight) 0.14f else 0.20f)
  }

  Column(
    modifier = Modifier.defaultMinSize(minWidth = 76.dp),
    horizontalAlignment = Alignment.CenterHorizontally
  ) {
    LiquidGlassSurface(
      modifier = Modifier
        .size(68.dp)
        .expressivePress(interactionSource = interactionSource, targetScale = 0.88f)
        .border(
          width = 1.dp,
          color = color.copy(alpha = if (isPrimaryAction) 0.55f else 0.35f),
          shape = CircleShape
        )
        .clickable(
          interactionSource = interactionSource,
          indication = LocalIndication.current
        ) {
          view.performHapticFeedback(
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
              HapticFeedbackConstants.CONTEXT_CLICK
            } else {
              HapticFeedbackConstants.KEYBOARD_TAP
            }
          )
          action()
        },
      shape = CircleShape,
      cornerRadius = 34.dp,
      blurRadius = 7.dp,
      tintColor = glassTint,
      contentColor = color,
      contentAlignment = Alignment.Center
    ) {
      Icon(
        painter = icon,
        contentDescription = text,
        tint = color,
        modifier = Modifier.size(30.dp)
      )
    }
    Spacer(Modifier.height(10.dp))
    Text(
      text = text,
      style = MaterialTheme.typography.body2,
      fontWeight = FontWeight.Medium,
      color = MaterialTheme.colors.onSurface.copy(alpha = 0.82f)
    )
  }
}

@Preview
@Composable
fun PreviewIncomingCallLockScreenAlert() {
  SimpleXTheme(true) {
    Surface(
      Modifier.fillMaxSize(),
      color = MaterialTheme.colors.background,
      contentColor = LocalContentColor.current
    ) {
      IncomingCallLockScreenAlertLayout(
        invitation = RcvCallInvitation(
          callUUID = "",
          remoteHostId = null,
          user = User.sampleData,
          contact = Contact.sampleData,
          callType = CallType(media = CallMediaType.Audio, capabilities = CallCapabilities(encryption = false)),
          sharedKey = null,
          callTs = Clock.System.now()
        ),
        callOnLockScreen = null,
        chatModel = SimplexApp.context.chatModel,
        rejectCall = {},
        ignoreCall = {},
        acceptCall = {},
        openApp = {},
      )
    }
  }
}
