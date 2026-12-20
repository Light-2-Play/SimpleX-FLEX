package chat.simplex.common.views.call

import SectionSpacer
import SectionView
import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.content.*
import android.content.pm.PackageManager
import android.media.*
import android.os.Build
import android.os.PowerManager
import android.os.PowerManager.PROXIMITY_SCREEN_OFF_WAKE_LOCK
import android.os.PowerManager.WakeLock
import android.view.View
import android.view.ViewGroup
import android.webkit.*
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.*
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.desktop.ui.tooling.preview.Preview
import androidx.compose.foundation.*
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.*
import androidx.compose.runtime.*
import androidx.compose.runtime.snapshots.SnapshotStateList
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.graphics.painter.Painter
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.*
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.ContextCompat
import androidx.lifecycle.*
import androidx.webkit.WebViewAssetLoader
import androidx.webkit.WebViewClientCompat
import chat.simplex.common.helpers.applyAppLocale
import chat.simplex.common.helpers.showAllowPermissionInSettingsAlert
import chat.simplex.common.model.*
import chat.simplex.common.model.ChatController.appPrefs
import chat.simplex.common.platform.*
import chat.simplex.common.ui.theme.*
import chat.simplex.common.views.helpers.*
import chat.simplex.res.*
import com.google.accompanist.permissions.*
import dev.icerock.moko.resources.StringResource
import dev.icerock.moko.resources.compose.painterResource
import dev.icerock.moko.resources.compose.stringResource
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import kotlinx.datetime.Clock
import kotlinx.serialization.encodeToString
import java.io.Closeable

// Should be destroy()'ed and set as null when call is ended. Otherwise, it will be a leak
@SuppressLint("StaticFieldLeak")
private var staticWebView: WebView? = null

// WebView methods must be called on Main thread
fun activeCallDestroyWebView() = withApi {
  platform.androidCallServiceSafeStop()
  staticWebView?.destroy()
  staticWebView = null
  Log.d(TAG, "CallView: webview was destroyed")
}

class ActiveCallState : Closeable {
  val proximityLock: WakeLock? = screenOffWakeLock()
  var wasConnected = false
  val callAudioDeviceManager = CallAudioDeviceManagerInterface.new()
  private var closed = false
  private var audioDeviceManagerStarted = false

  val headTrackingSession: WebRtcHeadTrackingSession = WebRtcHeadTrackingSession(androidAppContext) { nowActive ->
    if (nowActive) {
      ensureAudioDeviceManagerStopped()
    } else if (!closed) {
      ensureAudioDeviceManagerStarted()
      val hasVideo = chatModel.activeCall.value?.hasVideo == true
      callAudioDeviceManager.selectLastExternalDeviceOrDefault(hasVideo, true)
    }
  }

  init {
    headTrackingSession.start()
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && !headTrackingSession.isActive) {
      ensureAudioDeviceManagerStarted()
    }
  }

  fun ensureAudioDeviceManagerStarted() {
    if (!audioDeviceManagerStarted && !closed) {
      audioDeviceManagerStarted = true
      callAudioDeviceManager.start()
    }
  }

  fun ensureAudioDeviceManagerStopped() {
    if (audioDeviceManagerStarted) {
      audioDeviceManagerStarted = false
      runCatching { callAudioDeviceManager.stop() }
    }
  }

  override fun close() {
    if (closed) return
    closed = true
    headTrackingSession.stop()
    CallSoundsPlayer.stop()
    if (wasConnected) {
      CallSoundsPlayer.vibrate()
    }
    ensureAudioDeviceManagerStopped()
    dropAudioManagerOverrides()
    if (proximityLock?.isHeld == true) {
      proximityLock.release()
    }
  }

  private fun screenOffWakeLock(): WakeLock? {
    val pm = (androidAppContext.getSystemService(Context.POWER_SERVICE) as PowerManager)
    return if (pm.isWakeLockLevelSupported(PROXIMITY_SCREEN_OFF_WAKE_LOCK)) {
      pm.newWakeLock(PROXIMITY_SCREEN_OFF_WAKE_LOCK, androidAppContext.packageName + ":proximityLock")
    } else {
      null
    }
  }
}

// Spec: spec/services/calls.md#ActiveCallView
@SuppressLint("SourceLockedOrientationActivity")
@Composable
actual fun ActiveCallView() {
  val call = remember { chatModel.activeCall }.value
  val callState = call?.androidCallState as? ActiveCallState
  val scope = rememberCoroutineScope()

  LaunchedEffect(call) {
    if (call?.callState == CallState.Connected && callState != null && !callState.wasConnected) {
      CallSoundsPlayer.vibrate(2)
      callState.wasConnected = true
    }
  }

  LaunchedEffect(callState, chatModel.activeCallViewIsCollapsed.value) {
    callState ?: return@LaunchedEffect
    if (chatModel.activeCallViewIsCollapsed.value) {
      if (callState.proximityLock?.isHeld == true) callState.proximityLock.release()
    } else {
      delay(1000)
      if (callState.proximityLock?.isHeld == false) callState.proximityLock.acquire()
    }
  }

  val callBackdropState = rememberChatBackdropState()
  val callMenuHostState = rememberLiquidMenuHostState()
  val primary = MaterialTheme.colors.primary
  val hasVideo = call?.hasVideo == true

  CompositionLocalProvider(
    LocalChatBackdrop provides callBackdropState,
    LocalLiquidMenuHost provides callMenuHostState
  ) {
    Box(Modifier.fillMaxSize().background(Color.Black)) {
      // 1. WebRTCView рендерится напрямую без записи в GraphicsLayer (иначе WebView падает на Android)
      WebRTCView(chatModel.callCommand, callState?.headTrackingSession) { apiMsg ->
        Log.d(TAG, "received from WebRTCView: ${apiMsg.resp.javaClass.simpleName}")
        val active = chatModel.activeCall.value
        val activeState = active?.androidCallState as? ActiveCallState
        if (active != null && activeState != null) {
          Log.d(TAG, "has active call $active")
          val callRh = active.remoteHostId
          when (val r = apiMsg.resp) {
            is WCallResponse.Capabilities -> withBGApi {
              val callType = CallType(active.initialCallType, r.capabilities)
              chatModel.controller.apiSendCallInvitation(callRh, active.contact, callType)
              updateActiveCall(active) { it.copy(callState = CallState.InvitationSent, localCapabilities = r.capabilities) }
              if (activeState.headTrackingSession.isActive) {
                activeState.headTrackingSession.enforceSpatialAudioMode()
              } else if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) {
                activeState.ensureAudioDeviceManagerStarted()
              } else {
                activeState.callAudioDeviceManager.selectLastExternalDeviceOrDefault(active.hasVideo, true)
              }
              CallSoundsPlayer.startConnectingCallSound(scope)
              activeCallWaitDeliveryReceipt(scope)
            }
            is WCallResponse.Offer -> withBGApi {
              chatModel.controller.apiSendCallOffer(callRh, active.contact, r.offer, r.iceCandidates, active.initialCallType, r.capabilities)
              updateActiveCall(active) { it.copy(callState = CallState.OfferSent, localCapabilities = r.capabilities) }
              if (activeState.headTrackingSession.isActive) {
                activeState.headTrackingSession.enforceSpatialAudioMode()
              } else if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) {
                activeState.ensureAudioDeviceManagerStarted()
              } else {
                activeState.callAudioDeviceManager.selectLastExternalDeviceOrDefault(active.hasVideo, true)
              }
            }
            is WCallResponse.Answer -> withBGApi {
              chatModel.controller.apiSendCallAnswer(callRh, active.contact, r.answer, r.iceCandidates)
              updateActiveCall(active) { it.copy(callState = CallState.Negotiated) }
              CallSoundsPlayer.stop()
              if (activeState.headTrackingSession.isActive) {
                activeState.headTrackingSession.enforceSpatialAudioMode()
              }
            }
            is WCallResponse.Ice -> withBGApi {
              chatModel.controller.apiSendCallExtraInfo(callRh, active.contact, r.session, r.iceCandidates)
            }
            is WCallResponse.Connection ->
              if (r.state.connectionState == "reconnecting") {
                if (active.callState != CallState.Reconnecting) {
                  CallSoundsPlayer.startConnectingCallSound(scope)
                }
                updateActiveCall(active) { it.copy(callState = CallState.Reconnecting) }
              } else try {
                val callStatus = json.decodeFromString<WebRTCCallStatus>("\"${r.state.connectionState}\"")
                 if (callStatus == WebRTCCallStatus.Connected) {
                  if (active.callState == CallState.Reconnecting) {
                    CallSoundsPlayer.stop()
                  }
                  updateActiveCall(active) { it.copy(callState = CallState.Connected, connectedAt = it.connectedAt ?: Clock.System.now()) }
                  if (activeState.headTrackingSession.isActive) {
                    activeState.headTrackingSession.enforceSpatialAudioMode()
                  }
                }
                withBGApi { chatModel.controller.apiCallStatus(callRh, active.contact, callStatus) }
              } catch (e: Throwable) {
                Log.d(TAG, "call status ${r.state.connectionState} not used")
              }
            is WCallResponse.Connected -> {
              updateActiveCall(active) { it.copy(callState = CallState.Connected, connectionInfo = r.connectionInfo) }
              if (activeState.headTrackingSession.isActive) {
                activeState.headTrackingSession.enforceSpatialAudioMode()
              }
            }
            is WCallResponse.PeerMedia -> {
              updateActiveCall(active) {
                val sources = it.peerMediaSources
                when (r.source) {
                  CallMediaSource.Mic -> it.copy(peerMediaSources = sources.copy(mic = r.enabled))
                  CallMediaSource.Camera -> it.copy(peerMediaSources = sources.copy(camera = r.enabled))
                  CallMediaSource.ScreenAudio -> it.copy(peerMediaSources = sources.copy(screenAudio = r.enabled))
                  CallMediaSource.ScreenVideo -> it.copy(peerMediaSources = sources.copy(screenVideo = r.enabled))
                }
              }
            }
            is WCallResponse.End -> {
              withBGApi { chatModel.callManager.endCall(active) }
            }
            is WCallResponse.Ended -> {
              updateActiveCall(active) { it.copy(callState = CallState.Ended) }
              withBGApi { chatModel.callManager.endCall(active) }
            }
            is WCallResponse.Ok -> when (val cmd = apiMsg.command) {
              is WCallCommand.Answer ->
                updateActiveCall(active) { it.copy(callState = CallState.Negotiated) }
              is WCallCommand.Media -> {
                updateActiveCall(active) {
                  val sources = it.localMediaSources
                  when (cmd.source) {
                    CallMediaSource.Mic -> {
                      val am = androidAppContext.getSystemService(Context.AUDIO_SERVICE) as AudioManager
                      am.isMicrophoneMute = !cmd.enable
                      it.copy(localMediaSources = sources.copy(mic = cmd.enable))
                    }
                    CallMediaSource.Camera -> it.copy(localMediaSources = sources.copy(camera = cmd.enable))
                    CallMediaSource.ScreenAudio -> it.copy(localMediaSources = sources.copy(screenAudio = cmd.enable))
                    CallMediaSource.ScreenVideo -> it.copy(localMediaSources = sources.copy(screenVideo = cmd.enable))
                  }
                }
              }
              is WCallCommand.Camera -> {
                updateActiveCall(active) { it.copy(localCamera = cmd.camera) }
                if (!active.localMediaSources.mic) {
                  chatModel.callCommand.add(WCallCommand.Media(CallMediaSource.Mic, enable = false))
                }
              }
              is WCallCommand.End -> {
                withBGApi { chatModel.callManager.endCall(active) }
              }
              else -> {}
            }
            is WCallResponse.Error -> {
              Log.e(TAG, "ActiveCallView: command error ${r.message}")
            }
          }
        }
      }

      // 2. В аудиозвонке захватываем в буфер преломления чистый Compose-градиент Monet
      if (!hasVideo) {
        Box(
          modifier = Modifier
            .fillMaxSize()
            .captureChatBackdrop(callBackdropState)
            .background(
              Brush.verticalGradient(
                colors = listOf(
                  lerp(Color(0xFF070C12), primary, 0.22f),
                  Color(0xFF060A0F),
                  lerp(Color(0xFF070C12), SimplexGreen, 0.16f)
                )
              )
            )
            .background(
              Brush.radialGradient(
                colors = listOf(
                  primary.copy(alpha = 0.28f),
                  SimplexGreen.copy(alpha = 0.12f),
                  Color.Transparent
                ),
                center = Offset(540f, 520f),
                radius = 900f
              )
            )
        )
      }

      // 3. Стеклянный интерфейс поверх звонка
      val showOverlay = when {
        call == null -> false
        !platform.androidPictureInPictureAllowed() -> true
        !chatModel.activeCallViewIsCollapsed.value -> true
        else -> false
      }
      if (call != null && showOverlay && callState != null) {
        ActiveCallOverlay(call, chatModel, callState.callAudioDeviceManager, callState.headTrackingSession)
      }

      // 4. Оверлей для выпадающего меню выбора аудиоустройства в том же окне
      LiquidMenuOverlay(callMenuHostState)
    }
  }

  KeyChangeEffect(callState, call?.localMediaSources?.hasVideo) {
    if (call != null && call.hasVideo && callState != null && !callState.headTrackingSession.isActive && callState.callAudioDeviceManager.currentDevice.value?.type == AudioDeviceInfo.TYPE_BUILTIN_EARPIECE) {
      callState.callAudioDeviceManager.selectLastExternalDeviceOrDefault(call.hasVideo, true)
    }
  }

  val context = LocalContext.current
  val headTrackingActive = callState?.headTrackingSession?.isActiveState?.value == true
  LaunchedEffect(headTrackingActive) {
    val activity = context as? Activity ?: return@LaunchedEffect
    activity.volumeControlStream = if (headTrackingActive) {
      AudioManager.STREAM_MUSIC
    } else {
      AudioManager.STREAM_VOICE_CALL
    }
  }
  DisposableEffect(Unit) {
    val activity = context as? Activity ?: return@DisposableEffect onDispose {}
    val prevVolumeControlStream = activity.volumeControlStream
    activity.volumeControlStream = if (headTrackingActive) {
      AudioManager.STREAM_MUSIC
    } else {
      AudioManager.STREAM_VOICE_CALL
    }
    chatModel.activeCallViewIsVisible.value = true
    chatModel.callCommand.removeAll { it is WCallCommand.End }
    keepScreenOn(true)
    onDispose {
      activity.volumeControlStream = prevVolumeControlStream
      chatModel.activeCallViewIsVisible.value = false
      chatModel.callCommand.clear()
      keepScreenOn(false)
    }
  }
}

@Composable
private fun ActiveCallOverlay(
  call: Call,
  chatModel: ChatModel,
  callAudioDeviceManager: CallAudioDeviceManagerInterface,
  headTrackingSession: WebRtcHeadTrackingSession
) {
  ActiveCallOverlayLayout(
    call = call,
    devices = remember(callAudioDeviceManager) { callAudioDeviceManager.devices }.value,
    currentDevice = remember(callAudioDeviceManager) { callAudioDeviceManager.currentDevice },
       headTrackingAvailable = headTrackingSession.isAvailableForCallState.value,
    headTrackingActive = headTrackingSession.isActiveState.value,
    remoteTrackCount = headTrackingSession.remoteTrackCountState.value,
    onToggleHeadTracking = { headTrackingSession.toggleForCurrentCall() },
    dismiss = { withBGApi { chatModel.callManager.endCall(call) } },
    toggleAudio = { chatModel.callCommand.add(WCallCommand.Media(CallMediaSource.Mic, enable = !call.localMediaSources.mic)) },
    selectDevice = {
      if (headTrackingSession.isActive) {
        headTrackingSession.toggleForCurrentCall()
      }
      callAudioDeviceManager.selectDevice(it.id)
    },
    toggleVideo = {
      if (ContextCompat.checkSelfPermission(androidAppContext, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) {
        chatModel.callCommand.add(WCallCommand.Media(CallMediaSource.Camera, enable = !call.localMediaSources.camera))
      } else {
        updateActiveCall(call) { it.copy(wantsToEnableCamera = true) }
      }
    },
    toggleSound = {
      if (headTrackingSession.isActive) {
        headTrackingSession.toggleForCurrentCall()
      } else {
        val enableSpeaker = callAudioDeviceManager.currentDevice.value?.type == AudioDeviceInfo.TYPE_BUILTIN_EARPIECE
        val preferredInternalDevice = callAudioDeviceManager.devices.value.firstOrNull { it.type == if (enableSpeaker) AudioDeviceInfo.TYPE_BUILTIN_SPEAKER else AudioDeviceInfo.TYPE_BUILTIN_EARPIECE }
        if (preferredInternalDevice != null) {
          callAudioDeviceManager.selectDevice(preferredInternalDevice.id)
        }
      }
    },
    flipCamera = { chatModel.callCommand.add(WCallCommand.Camera(call.localCamera.flipped)) }
  )
}

@Composable
fun ActiveCallOverlayDisabled(call: Call) {
  ActiveCallOverlayLayout(
    call = call,
    devices = emptyList(),
    currentDevice = remember { mutableStateOf(null) },
    enabled = false,
    dismiss = {},
    toggleAudio = {},
    selectDevice = {},
    toggleVideo = {},
    toggleSound = {},
    flipCamera = {}
  )
}

private fun dropAudioManagerOverrides() {
  val am = androidAppContext.getSystemService(Context.AUDIO_SERVICE) as AudioManager
  am.mode = AudioManager.MODE_NORMAL
  if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
    am.clearCommunicationDevice()
  } else {
    am.isSpeakerphoneOn = false
    am.stopBluetoothSco()
  }
}

@Composable
private fun ActiveCallOverlayLayout(
  call: Call,
  devices: List<AudioDeviceInfo>,
  currentDevice: State<AudioDeviceInfo?>,
  enabled: Boolean = true,
   headTrackingAvailable: Boolean = false,
  headTrackingActive: Boolean = false,
  remoteTrackCount: Int = 0,
  onToggleHeadTracking: (() -> Unit)? = null,
  dismiss: () -> Unit,
  toggleAudio: () -> Unit,
  selectDevice: (AudioDeviceInfo) -> Unit,
  toggleVideo: () -> Unit,
  toggleSound: () -> Unit,
  flipCamera: () -> Unit
) {
  val backdropState = LocalChatBackdrop.current
  val primary = MaterialTheme.colors.primary
  var flipSpinTarget by remember { mutableFloatStateOf(0f) }

  val useLiveBackdrop = !call.hasVideo
  val callGlassTint = remember(primary, useLiveBackdrop) {
    lerp(Color(0xFF0A141C), primary, 0.14f).copy(alpha = if (useLiveBackdrop) 0.42f else 0.64f)
  }
  val dockGlassTint = remember(primary, useLiveBackdrop) {
    lerp(Color(0xFF0A141C), primary, 0.16f).copy(alpha = if (useLiveBackdrop) 0.46f else 0.68f)
  }
  val activeBtnTint = remember(primary) {
    primary.copy(alpha = 0.86f)
  }
  val hangUpTint = remember {
    Color(0xFFFF3B30).copy(alpha = 0.90f)
  }

  val isConnected = call.callState == CallState.Connected
  val connInfo = call.connectionInfo
  val connInfoText = if (connInfo == null) "" else " (${connInfo.text})"
  val encryptionFullText = call.encryptionStatus + connInfoText

  Column(
    modifier = Modifier
      .fillMaxSize()
      .statusBarsPadding()
      .navigationBarsPadding()
  ) {
    // =====================================================================
    // 1. ВЕРХНЯЯ ПЛАВАЮЩАЯ ПАНЕЛЬ (LIQUID CAPSULE)
    // =====================================================================
    Row(
      modifier = Modifier
        .fillMaxWidth()
        .padding(horizontal = 16.dp, vertical = 10.dp),
      verticalAlignment = Alignment.CenterVertically,
      horizontalArrangement = Arrangement.spacedBy(10.dp)
    ) {
      val backInteraction = remember { MutableInteractionSource() }
      LiquidGlassSurface(
        modifier = Modifier
          .size(46.dp)
          .expressivePress(backInteraction, targetScale = 0.90f),
        shape = CircleShape,
        cornerRadius = 23.dp,
        blurRadius = 6.5.dp,
        tintColor = callGlassTint,
        contentColor = Color.White,
        contentAlignment = Alignment.Center,
        useBackdrop = useLiveBackdrop
      ) {
        NavigationButtonBack(onButtonClicked = {
          RichHaptics.perform(HapticPattern.TICK)
          chatModel.activeCallViewIsCollapsed.value = true
        })
      }

      if (call.hasVideo) {
        LiquidGlassSurface(
          modifier = Modifier.weight(1f),
          shape = RoundedCornerShape(24.dp),
          cornerRadius = 24.dp,
          blurRadius = 7.dp,
          tintColor = callGlassTint,
          contentColor = Color.White,
          useBackdrop = useLiveBackdrop
        ) {
          Row(
            modifier = Modifier
              .fillMaxWidth()
              .padding(horizontal = 16.dp, vertical = 9.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
          ) {
            Column(modifier = Modifier.weight(1f)) {
              Text(
                text = call.contact.chatViewName,
                color = Color.White,
                fontSize = 16.sp,
                fontWeight = FontWeight.Bold,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
              )
              Spacer(Modifier.height(1.dp))
              Text(
                text = "${call.callState.text} • $encryptionFullText",
                color = Color.White.copy(alpha = 0.78f),
                fontSize = 11.5.sp,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
              )
            }
            Spacer(Modifier.width(8.dp))
            Box(
              modifier = Modifier
                .size(9.dp)
                .clip(CircleShape)
                .background(if (isConnected) SimplexGreen else primary)
            )
          }
        }
      } else {
        Spacer(Modifier.weight(1f))
        LiquidGlassSurface(
          shape = RoundedCornerShape(percent = 50),
          cornerRadius = 20.dp,
          blurRadius = 6.5.dp,
          tintColor = callGlassTint,
          contentColor = Color.White,
          useBackdrop = useLiveBackdrop
        ) {
          Row(
            modifier = Modifier.padding(horizontal = 13.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(7.dp)
          ) {
            Box(
              modifier = Modifier
                .size(8.dp)
                .clip(CircleShape)
                .background(if (isConnected) SimplexGreen else primary)
            )
            Text(
              text = encryptionFullText,
              color = Color.White.copy(alpha = 0.88f),
              fontSize = 12.sp,
              fontWeight = FontWeight.Medium,
              maxLines = 1,
              overflow = TextOverflow.Ellipsis
            )
          }
        }
      }
    }

    if (headTrackingAvailable && onToggleHeadTracking != null) {
      Row(
        modifier = Modifier
          .fillMaxWidth()
          .padding(horizontal = 16.dp),
        horizontalArrangement = Arrangement.Center
      ) {
        val htInteraction = remember { MutableInteractionSource() }
        LiquidGlassSurface(
          modifier = Modifier
            .expressivePress(htInteraction, targetScale = 0.94f)
            .clickable(
              interactionSource = htInteraction,
              indication = LocalIndication.current
            ) {
              RichHaptics.perform(if (headTrackingActive) HapticPattern.TOGGLE_OFF else HapticPattern.TOGGLE_ON)
              onToggleHeadTracking()
            },
          shape = RoundedCornerShape(percent = 50),
          cornerRadius = 18.dp,
          blurRadius = 6.5.dp,
          tintColor = if (headTrackingActive) primary.copy(alpha = 0.42f) else callGlassTint,
          contentColor = Color.White,
          useBackdrop = useLiveBackdrop
        ) {
          Row(
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp)
          ) {
            Icon(
              painter = painterResource(MR.images.ic_wifi_tethering),
              contentDescription = null,
              tint = if (headTrackingActive) Color.White else Color.White.copy(alpha = 0.65f),
              modifier = Modifier.size(14.dp)
            )
            Text(
              text = when {
                !headTrackingActive -> "3D Head Tracking Paused"
                remoteTrackCount > 1 -> "3D Spatial • $remoteTrackCount"
                else -> "3D Head Tracking ON"
              },
              color = if (headTrackingActive) Color.White else Color.White.copy(alpha = 0.72f),
              fontSize = 11.5.sp,
              fontWeight = FontWeight.SemiBold
            )
          }
        }
      }
    }

    // =====================================================================
    // 2. ЦЕНТРАЛЬНАЯ ОБЛАСТЬ (АВАТАРКА + ВОЛНА В АУДИОЗВОНКЕ)
    // =====================================================================
    if (!call.hasVideo) {
      Spacer(Modifier.weight(1f))

      val pulseTransition = rememberInfiniteTransition(label = "CallHaloPulse")
      val haloScale by pulseTransition.animateFloat(
        initialValue = 1.0f,
        targetValue = if (isConnected) 1.03f else 1.11f,
        animationSpec = infiniteRepeatable(
          animation = tween(durationMillis = if (isConnected) 1900 else 1100, easing = FastOutSlowInEasing),
          repeatMode = RepeatMode.Reverse
        ),
        label = "HaloScale"
      )
      val haloAlpha by pulseTransition.animateFloat(
        initialValue = if (isConnected) 0.26f else 0.44f,
        targetValue = if (isConnected) 0.10f else 0.12f,
        animationSpec = infiniteRepeatable(
          animation = tween(durationMillis = if (isConnected) 1900 else 1100, easing = FastOutSlowInEasing),
          repeatMode = RepeatMode.Reverse
        ),
        label = "HaloAlpha"
      )

      val avatarRingBrush = remember(primary, isConnected) {
        Brush.linearGradient(
          colors = if (isConnected) {
            listOf(SimplexGreen, primary, SimplexGreen.copy(alpha = 0.8f))
          } else {
            listOf(primary, Color.White.copy(alpha = 0.65f), primary.copy(alpha = 0.55f))
          }
        )
      }

      Column(
        modifier = Modifier
          .fillMaxWidth()
          .padding(horizontal = 24.dp),
        horizontalAlignment = Alignment.CenterHorizontally
      ) {
        Box(
          modifier = Modifier.size(198.dp),
          contentAlignment = Alignment.Center
        ) {
          Box(
            modifier = Modifier
              .size(188.dp)
              .graphicsLayer {
                scaleX = haloScale
                scaleY = haloScale
              }
              .clip(CircleShape)
              .background((if (isConnected) SimplexGreen else primary).copy(alpha = haloAlpha))
          )

          Box(
            modifier = Modifier
              .size(174.dp)
              .clip(CircleShape)
              .border(2.5.dp, avatarRingBrush, CircleShape)
              .padding(5.dp),
            contentAlignment = Alignment.Center
          ) {
            ProfileImage(
              size = 160.dp,
              image = call.contact.profile.image,
              icon = call.contact.chatIconName
            )
          }
        }

        Spacer(Modifier.height(18.dp))

        Text(
          text = call.contact.chatViewName,
          color = Color.White,
          fontSize = 26.sp,
          fontWeight = FontWeight.Bold,
          textAlign = TextAlign.Center,
          maxLines = 2,
          overflow = TextOverflow.Ellipsis
        )

        Spacer(Modifier.height(12.dp))

        LiquidGlassSurface(
          shape = RoundedCornerShape(22.dp),
          cornerRadius = 22.dp,
          blurRadius = 7.5.dp,
          tintColor = callGlassTint,
          contentColor = Color.White,
          useBackdrop = useLiveBackdrop
        ) {
          Column(
            modifier = Modifier
              .widthIn(min = 164.dp)
              .padding(horizontal = 18.dp, vertical = 9.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(5.dp)
          ) {
            Text(
              text = call.callState.text,
              color = Color.White,
              fontSize = 14.sp,
              fontWeight = FontWeight.SemiBold,
              fontFamily = if (isConnected) FontFamily.Monospace else FontFamily.Default
            )
            ExpressiveWavyRecordingBar(
              modifier = Modifier.width(124.dp),
              isActive = true,
              color = if (isConnected) SimplexGreen else primary,
              trackColor = Color.White.copy(alpha = 0.22f),
              wavelength = 18.dp,
              amplitude = if (isConnected) 2.2.dp else 3.2.dp,
              strokeWidth = 2.6.dp
            )
          }
        }
      }
    }

    Spacer(Modifier.weight(1f))

    // =====================================================================
    // 3. ПРЕДУПРЕЖДЕНИЕ О ФОНОВЫХ ЗВОНКАХ
    // =====================================================================
    Box(
      modifier = Modifier
        .fillMaxWidth()
        .padding(horizontal = 16.dp),
      contentAlignment = Alignment.BottomCenter
    ) {
      DisabledBackgroundCallsButton(useBackdrop = useLiveBackdrop)
    }

    // =====================================================================
    // 4. ПЛАВАЮЩИЙ СТЕКЛЯННЫЙ ДОК УПРАВЛЕНИЯ ЗВОНКОМ
    // =====================================================================
    @Composable
    fun SelectSoundDevice(size: Dp) {
      val hasMultipleDevices = !(devices.size == 2 &&
        devices.all { it.type == AudioDeviceInfo.TYPE_BUILTIN_EARPIECE || it.type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER } ||
        currentDevice.value == null ||
        devices.none { it.id == currentDevice.value?.id })

      if (!hasMultipleDevices) {
        val isSpeaker = currentDevice.value?.type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER
        ToggleSoundButton(
          enabled = enabled,
          speaker = isSpeaker,
          muted = !call.peerMediaSources.mic,
          activeTint = activeBtnTint,
          onPrimaryColor = MaterialTheme.colors.onPrimary,
          toggleSound = {
            RichHaptics.perform(HapticPattern.SELECTION_CHANGE)
            backdropState?.pushMotionDelta(65f)
            toggleSound()
          },
          size = size
        )
      } else {
        val deviceInteraction = remember { MutableInteractionSource() }
        Box(
          modifier = Modifier
            .size(size)
            .expressivePress(deviceInteraction, targetScale = 0.90f)
            .clip(CircleShape)
            .background(Color.White.copy(alpha = 0.14f))
            .border(0.75.dp, Color.White.copy(alpha = 0.26f), CircleShape),
          contentAlignment = Alignment.Center
        ) {
          ExposedDropDownSettingWithIcon(
            devices.map {
              Triple(
                it,
                if (call.peerMediaSources.mic) it.icon else MR.images.ic_volume_off,
                if (it.name != null) generalGetString(it.name!!) else it.productName.toString()
              )
            },
            currentDevice,
            fontSize = 18.sp,
            boxSize = size,
            listIconSize = 30.dp,
            iconColor = Color.White,
            background = Color.Transparent,
            minWidth = 300.dp,
            onSelected = {
              if (it != null) {
                RichHaptics.perform(HapticPattern.SELECTION_CHANGE)
                backdropState?.pushMotionDelta(65f)
                selectDevice(it)
              }
            }
          )
        }
      }
    }

    BoxWithConstraints(
      modifier = Modifier
        .fillMaxWidth()
        .padding(horizontal = 16.dp, vertical = 14.dp),
      contentAlignment = Alignment.Center
    ) {
      val dockMaxWidth = min(430.dp, maxWidth)
      val innerHorizontalPad = 14.dp
      val availableForButtons = (dockMaxWidth - innerHorizontalPad * 2).coerceAtLeast(180.dp)
      val slotCount = if (call.localMediaSources.camera) 5 else 4
      val gap = 10.dp
      val btnSize = ((availableForButtons - gap * (slotCount - 1)) / slotCount).coerceIn(44.dp, 60.dp)

      Box(
        modifier = Modifier
          .widthIn(max = dockMaxWidth)
          .shadow(elevation = 16.dp, shape = RoundedCornerShape(36.dp), clip = false)
      ) {
        LiquidGlassSurface(
          modifier = Modifier.expressiveContainerSize(),
          shape = RoundedCornerShape(36.dp),
          cornerRadius = 36.dp,
          blurRadius = 9.dp,
          tintColor = dockGlassTint,
          contentColor = Color.White,
          useBackdrop = useLiveBackdrop
        ) {
          Row(
            modifier = Modifier.padding(horizontal = innerHorizontalPad, vertical = 11.dp),
            horizontalArrangement = Arrangement.spacedBy(gap),
            verticalAlignment = Alignment.CenterVertically
          ) {
            // 1. Микрофон
            ToggleMicButton(
              call = call,
              enabled = enabled,
              toggleAudio = {
                RichHaptics.perform(HapticPattern.SELECTION_CHANGE)
                backdropState?.pushMotionDelta(-65f)
                toggleAudio()
              },
              size = btnSize
            )

            // 2. Динамик / аудиоустройство
            SelectSoundDevice(size = btnSize)

            // 3. Переворот камеры
            androidx.compose.animation.AnimatedVisibility(
              visible = call.localMediaSources.camera,
              enter = fadeIn(tween(180)) + scaleIn(initialScale = 0.75f),
              exit = fadeOut(tween(140)) + scaleOut(targetScale = 0.75f)
            ) {
              val flipRotation by animateFloatAsState(
                targetValue = flipSpinTarget,
                animationSpec = spring(dampingRatio = 0.72f, stiffness = 320f),
                label = "CallFlipCameraSpin"
              )
              CallDockButton(
                icon = painterResource(MR.images.ic_flip_camera_android_filled),
                iconText = MR.strings.icon_descr_flip_camera,
                enabled = enabled,
                fillColor = Color.White.copy(alpha = 0.14f),
                iconTint = Color.White,
                size = btnSize,
                iconModifier = Modifier.graphicsLayer { rotationZ = flipRotation },
                action = {
                  RichHaptics.perform(HapticPattern.CLICK)
                  flipSpinTarget += 180f
                  backdropState?.pushMotionDelta(110f)
                  flipCamera()
                }
              )
            }

            // 4. Включить / выключить видеокамеру
            val cameraOn = call.localMediaSources.camera
            CallDockButton(
              icon = painterResource(if (cameraOn) MR.images.ic_videocam_filled else MR.images.ic_videocam_off),
              iconText = if (cameraOn) MR.strings.icon_descr_video_off else MR.strings.icon_descr_video_on,
              enabled = enabled,
              fillColor = if (cameraOn) activeBtnTint else Color.White.copy(alpha = 0.14f),
              iconTint = if (cameraOn) MaterialTheme.colors.onPrimary else Color.White,
              highlightedBorder = cameraOn,
              size = btnSize,
              action = {
                RichHaptics.perform(if (cameraOn) HapticPattern.TOGGLE_OFF else HapticPattern.TOGGLE_ON)
                backdropState?.pushMotionDelta(if (cameraOn) 85f else -85f)
                toggleVideo()
              }
            )

            // 5. Завершить звонок
            CallDockButton(
              icon = painterResource(MR.images.ic_call_end_filled),
              iconText = MR.strings.icon_descr_hang_up,
              enabled = enabled,
              fillColor = hangUpTint,
              iconTint = Color.White,
              highlightedBorder = true,
              size = btnSize,
              iconPaddingPercent = 0.22f,
              action = {
                RichHaptics.perform(HapticPattern.HEAVY_CLICK)
                backdropState?.pushMotionDelta(140f)
                dismiss()
              }
            )
          }
        }
      }
    }
  }
}

@Composable
private fun CallDockButton(
  icon: Painter,
  iconText: StringResource,
  enabled: Boolean = true,
  fillColor: Color,
  iconTint: Color,
  highlightedBorder: Boolean = false,
  size: Dp,
  iconPaddingPercent: Float = 0.24f,
  iconModifier: Modifier = Modifier,
  action: () -> Unit
) {
  val interactionSource = remember { MutableInteractionSource() }
  val animatedFill by animateColorAsState(
    targetValue = if (enabled) fillColor else Color.White.copy(alpha = 0.08f),
    animationSpec = spring(dampingRatio = 0.85f, stiffness = 420f),
    label = "CallBtnFill"
  )
  val animatedTint by animateColorAsState(
    targetValue = if (enabled) iconTint else Color.White.copy(alpha = 0.35f),
    animationSpec = spring(dampingRatio = 0.85f, stiffness = 420f),
    label = "CallBtnTint"
  )

  Box(
    modifier = Modifier
      .size(size)
      .expressivePress(interactionSource = interactionSource, targetScale = 0.88f)
      .clip(CircleShape)
      .background(animatedFill)
      .border(
        width = if (highlightedBorder) 0.9.dp else 0.75.dp,
        color = Color.White.copy(alpha = if (highlightedBorder) 0.48f else 0.24f),
        shape = CircleShape
      )
      .clickable(
        onClick = action,
        role = Role.Button,
        interactionSource = interactionSource,
        indication = LocalIndication.current,
        enabled = enabled
      ),
    contentAlignment = Alignment.Center
  ) {
    Icon(
      painter = icon,
      contentDescription = stringResource(iconText),
      tint = animatedTint,
      modifier = Modifier
        .padding(size * iconPaddingPercent)
        .fillMaxSize()
        .then(iconModifier)
    )
  }
}

@Composable
private fun ToggleMicButton(call: Call, enabled: Boolean = true, toggleAudio: () -> Unit, size: Dp) {
  val micOn = call.localMediaSources.mic
  CallDockButton(
    icon = painterResource(if (micOn) MR.images.ic_mic else MR.images.ic_mic_off),
    iconText = if (micOn) MR.strings.icon_descr_audio_off else MR.strings.icon_descr_audio_on,
    enabled = enabled,
    fillColor = if (micOn) Color.White.copy(alpha = 0.14f) else Color.White.copy(alpha = 0.90f),
    iconTint = if (micOn) Color.White else Color(0xFF0E141A),
    highlightedBorder = !micOn,
    size = size,
    action = toggleAudio
  )
}

@Composable
private fun ToggleSoundButton(
  enabled: Boolean,
  speaker: Boolean,
  muted: Boolean,
  activeTint: Color,
  onPrimaryColor: Color,
  toggleSound: () -> Unit,
  size: Dp
) {
  val icon = when {
    muted -> MR.images.ic_volume_off
    speaker -> MR.images.ic_volume_up
    else -> MR.images.ic_volume_down
  }
  val text = when {
    muted -> MR.strings.icon_descr_sound_muted
    speaker -> MR.strings.icon_descr_speaker_off
    else -> MR.strings.icon_descr_speaker_on
  }
  val isHighlighted = speaker && !muted
  CallDockButton(
    icon = painterResource(icon),
    iconText = text,
    enabled = enabled,
    fillColor = if (isHighlighted) activeTint else Color.White.copy(alpha = 0.14f),
    iconTint = if (isHighlighted) onPrimaryColor else Color.White,
    highlightedBorder = isHighlighted,
    size = size,
    action = toggleSound
  )
}

@Composable
fun controlButtonsBackground(): Color =
  if (chatModel.activeCall.value?.peerMediaSources?.hasVideo == true) Color.Black.copy(0.25f) else Color.White.copy(0.16f)

@Composable
fun AudioCallInfoView(call: Call) {
  Column(horizontalAlignment = Alignment.CenterHorizontally) {
    InfoText(call.contact.chatViewName, style = MaterialTheme.typography.h2)
    InfoText(call.callState.text)

    val connInfo = call.connectionInfo
    val connInfoText = if (connInfo == null) "" else " (${connInfo.text})"
    InfoText(call.encryptionStatus + connInfoText)
  }
}

@Composable
fun VideoCallInfoView(call: Call) {
  Column(horizontalAlignment = Alignment.Start) {
    InfoText(call.callState.text)

    val connInfo = call.connectionInfo
    val connInfoText = if (connInfo == null) "" else " (${connInfo.text})"
    InfoText(call.encryptionStatus + connInfoText)
  }
}

@Composable
fun InfoText(text: String, modifier: Modifier = Modifier, style: TextStyle = MaterialTheme.typography.body2) =
  Text(text, modifier, color = Color.White, style = style)

@Composable
private fun DisabledBackgroundCallsButton(useBackdrop: Boolean = true) {
  var show by remember { mutableStateOf(!platform.androidIsBackgroundCallAllowed()) }
  if (show) {
    val pillInteraction = remember { MutableInteractionSource() }
    LiquidGlassSurface(
      modifier = Modifier
        .padding(bottom = 8.dp)
        .expressivePress(pillInteraction, targetScale = 0.96f)
        .clickable(
          interactionSource = pillInteraction,
          indication = LocalIndication.current
        ) {
          RichHaptics.perform(HapticPattern.CLICK)
          withLongRunningApi {
            show = !platform.androidAskToAllowBackgroundCalls()
          }
        },
      shape = RoundedCornerShape(percent = 50),
      cornerRadius = 22.dp,
      blurRadius = 7.dp,
      tintColor = WarningOrange.copy(alpha = 0.28f),
      contentColor = WarningOrange,
      useBackdrop = useBackdrop
    ) {
      Row(
        modifier = Modifier.padding(start = 14.dp, top = 6.dp, end = 8.dp, bottom = 6.dp),
        verticalAlignment = Alignment.CenterVertically
      ) {
        Text(
          text = stringResource(MR.strings.system_restricted_background_in_call_title),
          color = WarningOrange,
          fontSize = 13.sp,
          fontWeight = FontWeight.Medium
        )
        Spacer(Modifier.width(8.dp))
        IconButton(
          onClick = {
            RichHaptics.perform(HapticPattern.TICK)
            show = false
          },
          modifier = Modifier.size(22.dp)
        ) {
          Icon(painterResource(MR.images.ic_close), null, tint = WarningOrange)
        }
      }
    }
  }
}

@Composable
fun CallPermissionsView(pipActive: Boolean, hasVideo: Boolean, cancel: () -> Unit) {
  val audioPermission = rememberPermissionState(Manifest.permission.RECORD_AUDIO)
  val cameraPermission = rememberPermissionState(Manifest.permission.CAMERA)
  val permissionsState = rememberMultiplePermissionsState(
    permissions = if (hasVideo) {
      listOf(Manifest.permission.CAMERA, Manifest.permission.RECORD_AUDIO)
    } else {
      listOf(Manifest.permission.RECORD_AUDIO)
    }
  )
  val context = LocalContext.current
  val buttonEnabled = remember { mutableStateOf(true) }
  LaunchedEffect(Unit) {
    if (!pipActive) {
      permissionsState.launchMultiplePermissionRequestWithFallback(buttonEnabled, context::showAllowPermissionInSettingsAlert)
    }
  }

  if (pipActive) {
    Column(Modifier.fillMaxSize(), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.SpaceEvenly) {
      if (audioPermission.status is PermissionStatus.Denied) {
        Icon(
          painterResource(MR.images.ic_call_500),
          stringResource(MR.strings.permissions_record_audio),
          Modifier.size(22.dp),
          tint = Color.White
        )
      }
      if (hasVideo && cameraPermission.status is PermissionStatus.Denied) {
        Icon(
          painterResource(MR.images.ic_videocam),
          stringResource(MR.strings.permissions_camera),
          Modifier.size(22.dp),
          tint = Color.White
        )
      }
    }
  } else {
    val permBackdrop = rememberChatBackdropState()
    val primary = MaterialTheme.colors.primary

    CompositionLocalProvider(LocalChatBackdrop provides permBackdrop) {
      Box(Modifier.fillMaxSize()) {
        Box(
          modifier = Modifier
            .fillMaxSize()
            .captureChatBackdrop(permBackdrop)
            .background(Color(0xFF060A0F))
            .background(
              Brush.radialGradient(
                colors = listOf(primary.copy(alpha = 0.24f), Color.Transparent),
                center = Offset(540f, 520f),
                radius = 900f
              )
            )
        )

        Column(
          modifier = Modifier
            .fillMaxSize()
            .statusBarsPadding()
            .navigationBarsPadding()
            .padding(horizontal = 20.dp, vertical = 20.dp),
          horizontalAlignment = Alignment.CenterHorizontally
        ) {
          Spacer(Modifier.height(12.dp))
          Text(
            text = stringResource(MR.strings.permissions_required),
            style = MaterialTheme.typography.h1,
            fontWeight = FontWeight.Bold,
            color = Color.White
          )
          Spacer(Modifier.weight(1f))

          val onClick = {
            RichHaptics.perform(HapticPattern.CLICK)
            if (permissionsState.shouldShowRationale) {
              context.showAllowPermissionInSettingsAlert()
            } else {
              permissionsState.launchMultiplePermissionRequestWithFallback(buttonEnabled, context::showAllowPermissionInSettingsAlert)
            }
          }

          LiquidGlassSurface(
            modifier = Modifier.fillMaxWidth(),
            shape = RoundedCornerShape(28.dp),
            cornerRadius = 28.dp,
            blurRadius = 8.dp,
            tintColor = lerp(Color(0xFF0A141C), primary, 0.14f).copy(alpha = 0.44f),
            contentColor = Color.White
          ) {
            Column(
              modifier = Modifier
                .fillMaxWidth()
                .padding(22.dp),
              horizontalAlignment = Alignment.CenterHorizontally,
              verticalArrangement = Arrangement.spacedBy(16.dp)
            ) {
              Text(
                text = stringResource(MR.strings.permissions_grant),
                textAlign = TextAlign.Center,
                color = Color.White.copy(alpha = 0.88f),
                fontSize = 15.sp
              )
              val text = if (hasVideo && audioPermission.status is PermissionStatus.Denied && cameraPermission.status is PermissionStatus.Denied) {
                stringResource(MR.strings.permissions_camera_and_record_audio)
              } else if (audioPermission.status is PermissionStatus.Denied) {
                stringResource(MR.strings.permissions_record_audio)
              } else if (hasVideo && cameraPermission.status is PermissionStatus.Denied) {
                stringResource(MR.strings.permissions_camera)
              } else null
              if (text != null) {
                GrantPermissionButton(text, buttonEnabled.value, onClick)
              }
            }
          }

          Spacer(Modifier.weight(1f))

          val endInteraction = remember { MutableInteractionSource() }
          LiquidGlassSurface(
            modifier = Modifier
              .fillMaxWidth(0.75f)
              .height(54.dp)
              .expressivePress(endInteraction, targetScale = 0.94f)
              .clickable(
                interactionSource = endInteraction,
                indication = LocalIndication.current
              ) {
                RichHaptics.perform(HapticPattern.HEAVY_CLICK)
                cancel()
              },
            shape = CircleShape,
            cornerRadius = 27.dp,
            blurRadius = 7.dp,
            tintColor = Color(0xFFFF3B30).copy(alpha = 0.86f),
            contentColor = Color.White,
            contentAlignment = Alignment.Center
          ) {
            Text(
              text = stringResource(MR.strings.call_service_notification_end_call),
              fontSize = 16.sp,
              fontWeight = FontWeight.Bold,
              color = Color.White
            )
          }
        }
      }
    }
  }
}

@Composable
private fun GrantPermissionButton(text: String, enabled: Boolean, onClick: () -> Unit) {
  val interactionSource = remember { MutableInteractionSource() }
  LiquidGlassSurface(
    modifier = Modifier
      .expressivePress(interactionSource, targetScale = 0.94f)
      .clickable(
        interactionSource = interactionSource,
        indication = LocalIndication.current,
        enabled = enabled,
        onClick = onClick
      ),
    shape = RoundedCornerShape(percent = 50),
    cornerRadius = 24.dp,
    blurRadius = 6.dp,
    tintColor = WarningOrange.copy(alpha = 0.28f),
    contentColor = WarningOrange
  ) {
    Text(
      text = text,
      modifier = Modifier.padding(horizontal = 20.dp, vertical = 11.dp),
      fontSize = 16.sp,
      fontWeight = FontWeight.SemiBold,
      color = WarningOrange
    )
  }
}

private fun MultiplePermissionsState.launchMultiplePermissionRequestWithFallback(buttonEnabled: MutableState<Boolean>, fallback: () -> Unit) {
  buttonEnabled.value = false
  val lifecycleOwner = ProcessLifecycleOwner.get().lifecycle
  var useFallback = true
  val observer = LifecycleEventObserver { _, event ->
    if (event == Lifecycle.Event.ON_PAUSE) {
      useFallback = false
      buttonEnabled.value = true
    }
  }
  lifecycleOwner.addObserver(observer)
  withBGApi {
    delay(2000)
    if (useFallback && chatModel.activeCall.value != null) {
      fallback()
    }
    buttonEnabled.value = true
  }.invokeOnCompletion {
    withApi {
      lifecycleOwner.removeObserver(observer)
    }
  }
  launchMultiplePermissionRequest()
}

@Composable
fun WebRTCView(
  callCommand: SnapshotStateList<WCallCommand>,
  headTrackingSession: WebRtcHeadTrackingSession? = null,
  onResponse: (WVAPIMessage) -> Unit
) {
  val webView = remember { mutableStateOf<WebView?>(null) }
  fun processCommand(wv: WebView, cmd: WCallCommand) {
    val apiCall = WVAPICall(command = cmd)
    wv.evaluateJavascript("processCommand(${json.encodeToString(apiCall)})", null)
  }
  DisposableEffect(Unit) {
    onDispose {
      webView.value = null
    }
  }
  val wv = webView.value
  if (wv != null) {
    LaunchedEffect(Unit) {
      while (isActive) {
        snapshotFlow { callCommand.isNotEmpty() }.first { it }
        while (callCommand.isNotEmpty()) {
          val cmd = callCommand.removeFirstOrNull()
          Log.d(TAG, "WebRTCView LaunchedEffect executing ${cmd?.javaClass?.simpleName}")
          if (cmd != null) {
            processCommand(wv, cmd)
          }
        }
      }
    }
  }
  val context = LocalContext.current
  val assetLoader = remember(context) {
    WebViewAssetLoader.Builder()
      .addPathHandler("/assets/www/", WebViewAssetLoader.AssetsPathHandler(context))
      .build()
  }

  Box(Modifier.fillMaxSize()) {
    AndroidView(
      factory = {
        try {
          (staticWebView ?: WebView(androidAppContext)).apply {
            reapplyLocale()
            layoutParams = ViewGroup.LayoutParams(
              ViewGroup.LayoutParams.MATCH_PARENT,
              ViewGroup.LayoutParams.MATCH_PARENT,
            )
            this.webChromeClient = object : WebChromeClient() {
              override fun onPermissionRequest(request: PermissionRequest) {
                if (request.origin.toString().startsWith("file:/")) {
                  request.grant(request.resources)
                } else {
                  Log.d(TAG, "Permission request from webview denied.")
                  request.deny()
                }
              }
            }
            this.webViewClient = LocalContentWebViewClient(webView, assetLoader, headTrackingSession)
            this.clearHistory()
            this.clearCache(true)
            this.addJavascriptInterface(WebRTCInterface(onResponse), "WebRTCInterface")
            headTrackingSession?.attachToWebView(this)
            this.setBackgroundColor(android.graphics.Color.BLACK)
            val webViewSettings = this.settings
            webViewSettings.allowFileAccess = true
            webViewSettings.allowContentAccess = true
            webViewSettings.javaScriptEnabled = true
            webViewSettings.mediaPlaybackRequiresUserGesture = false
            webViewSettings.cacheMode = WebSettings.LOAD_NO_CACHE
            if (staticWebView == null) {
              this.loadUrl("file:android_asset/www/android/call.html")
            } else {
              webView.value = this
              headTrackingSession?.injectIntoWebView(this)
            }
          }
        } catch (e: Exception) {
          Log.e(TAG, "Error initializing WebView: ${e.stackTraceToString()}")
          if (e.stackTraceToString().contains("/lib64")) {
            AlertManager.shared.showAlertMsg(generalGetString(MR.strings.error), generalGetString(MR.strings.error_initializing_web_view_wrong_arch).format(e.stackTraceToString()))
          } else {
            AlertManager.shared.showAlertMsg(generalGetString(MR.strings.error), generalGetString(MR.strings.error_initializing_web_view).format(e.stackTraceToString()))
          }
          return@AndroidView View(androidAppContext)
        }
      }
    ) {}
  }
}

class WebRTCInterface(private val onResponse: (WVAPIMessage) -> Unit) {
  @JavascriptInterface
  fun postMessage(message: String) {
    Log.d(TAG, "WebRTCInterface.postMessage")
    try {
      onResponse(json.decodeFromString(message))
    } catch (e: Exception) {
      Log.e(TAG, "failed parsing WebView message")
    }
  }
}

private fun updateActiveCall(initial: Call, transform: (Call) -> Call) {
  val activeCall = chatModel.activeCall.value
  if (activeCall != null && activeCall.contact.apiId == initial.contact.apiId) {
    chatModel.activeCall.value = transform(activeCall)
  } else {
    Log.d(TAG, "withActiveCall: ignoring, not in call with the contact ${activeCall?.contact?.id}")
  }
}

private fun reapplyLocale() {
  mainActivity.get()?.applyAppLocale(appPrefs.appLanguage)
  callActivity.get()?.applyAppLocale(appPrefs.appLanguage)
}

private class LocalContentWebViewClient(
  val webView: MutableState<WebView?>,
  private val assetLoader: WebViewAssetLoader,
  private val headTrackingSession: WebRtcHeadTrackingSession?
) : WebViewClientCompat() {
  override fun shouldInterceptRequest(
    view: WebView,
    request: WebResourceRequest
  ): WebResourceResponse? {
    return assetLoader.shouldInterceptRequest(request.url)
  }

  override fun onPageFinished(view: WebView, url: String) {
    super.onPageFinished(view, url)
    view.evaluateJavascript("sendMessageToNative = (msg) => WebRTCInterface.postMessage(JSON.stringify(msg))", null)
    headTrackingSession?.injectIntoWebView(view)
    webView.value = view
    staticWebView = view
    Log.d(TAG, "WebRTCView: webview ready")
  }
}

@Preview
@Composable
fun PreviewActiveCallOverlayVideo() {
  SimpleXTheme {
    ActiveCallOverlayLayout(
      call = Call(
        remoteHostId = null,
        userProfile = Profile.sampleData,
        contact = Contact.sampleData,
        callState = CallState.Negotiated,
        initialCallType = CallMediaType.Video,
        peerMediaSources = CallMediaSources(),
        callUUID = "",
        connectionInfo = ConnectionInfo(
          RTCIceCandidate(RTCIceCandidateType.Host, "tcp"),
          RTCIceCandidate(RTCIceCandidateType.Host, "tcp")
        ),
        androidCallState = {}
      ),
      devices = emptyList(),
      currentDevice = remember { mutableStateOf(null) },
      dismiss = {},
      toggleAudio = {},
      selectDevice = {},
      toggleVideo = {},
      toggleSound = {},
      flipCamera = {},
    )
  }
}

@Preview
@Composable
fun PreviewActiveCallOverlayAudio() {
  SimpleXTheme {
    ActiveCallOverlayLayout(
      call = Call(
        remoteHostId = null,
        userProfile = Profile.sampleData,
        contact = Contact.sampleData,
        callState = CallState.Negotiated,
        initialCallType = CallMediaType.Audio,
        peerMediaSources = CallMediaSources(),
        callUUID = "",
        connectionInfo = ConnectionInfo(
          RTCIceCandidate(RTCIceCandidateType.Host, "udp"),
          RTCIceCandidate(RTCIceCandidateType.Host, "udp")
        ),
        androidCallState = {}
      ),
      devices = emptyList(),
      currentDevice = remember { mutableStateOf(null) },
      dismiss = {},
      toggleAudio = {},
      selectDevice = {},
      toggleVideo = {},
      toggleSound = {},
      flipCamera = {}
    )
  }
}
