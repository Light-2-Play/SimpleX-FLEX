package chat.simplex.common.views.usersettings

import SectionBottomSpacer
import SectionDividerSpaced
import androidx.compose.animation.*
import androidx.compose.animation.core.*
import androidx.compose.foundation.*
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Image
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.Person
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Schedule
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.Videocam
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.graphics.vector.rememberVectorPainter
import androidx.compose.ui.input.nestedscroll.NestedScrollConnection
import androidx.compose.ui.input.nestedscroll.NestedScrollSource
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInWindow
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import chat.simplex.common.model.*
import chat.simplex.common.platform.*
import chat.simplex.common.ui.theme.*
import chat.simplex.common.views.helpers.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import kotlin.math.abs

val LocalStoryVideoPlayer = compositionLocalOf<(@Composable (filePath: String, modifier: Modifier) -> Unit)?> { null }
val LocalStoryImageViewer = compositionLocalOf<(@Composable (filePath: String, modifier: Modifier) -> Unit)?> { null }

object TemporaryContentPickerBridge {
  var pickMedia: ((TemporaryMediaType, (String?) -> Unit) -> Unit)? = null
}

private val STORY_REACTION_EMOJIS = listOf(
  "❤️", "🔥", "😂", "😍", "😮", "😢", "👏", "👍",
  "👎", "🎉", "💯", "🙏", "🤯", "🥳", "😎", "💔"
)

private val MEDIA_TYPES = TemporaryMediaType.values().toList()
private val AUDIENCES = TemporaryAudience.values().toList()
private val VIDEO_RESOLUTIONS = TemporaryVideoResolution.values().toList()
private val DURATIONS_ROWS = TemporaryDuration.values().toList().chunked(3)
private val REACTION_OPTIONS = listOf(true to "Allows Reactions", false to "Restrict Reactions")

/**
 * Temporary Content (фото/видео) поддерживается только для нативных SimpleX-контактов.
 * Чаты протокола AirMessage Mail исключаются полностью.
 */
private fun isEligibleTemporaryContentDirectChat(chat: Chat, activeRhId: Long?): Contact? {
  if (chat.remoteHostId != activeRhId) return null
  val ci = chat.chatInfo as? ChatInfo.Direct ?: return null
  if (ci.isAirMail || ci.isAirMessage) return null
  val contact = ci.contact
  if (contact.contactId <= 0L || contact.isAirMailContact || contact.isAirMessageContact) return null
  return contact
}

private class AnchorOffsetHolder {
  var center: Offset = Offset.Zero
}

private class OverlayBoundsHolder {
  var origin: Offset = Offset.Zero
  var size: IntSize = IntSize.Zero
}

private object StoryThumbnailCache {
  private val lock = Any()
  private val map = object : LinkedHashMap<String, ImageBitmap>(32, 0.75f, true) {
    override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, ImageBitmap>?): Boolean = size > 32
  }

  fun get(path: String?): ImageBitmap? {
    if (path == null) return null
    return synchronized(lock) { map[path] }
  }

  fun put(path: String, bmp: ImageBitmap) {
    synchronized(lock) { map[path] = bmp }
  }
}

@Composable
private fun rememberStoryThumbnail(filePath: String?): ImageBitmap? {
  val bitmap by produceState(initialValue = StoryThumbnailCache.get(filePath), key1 = filePath) {
    if (filePath == null) {
      value = null
      return@produceState
    }
    StoryThumbnailCache.get(filePath)?.let {
      value = it
      return@produceState
    }
    val loaded = withContext(Dispatchers.IO) {
      loadStoryThumbnailSafe(filePath)
    }
    if (loaded != null) {
      StoryThumbnailCache.put(filePath, loaded)
    }
    value = loaded
  }
  return bitmap
}

// =====================================================================
// 1. СЕКЦИЯ В ПРОФИЛЕ ("TEMPORARY CONTENT") — LIQUID GLASS CARD
// =====================================================================
@Composable
fun TemporaryContentProfileSection() {
  val items by TemporaryContentManager.items.collectAsState()
  var showAddDialog by remember { mutableStateOf(false) }
  var addAnchorInWindow by remember { mutableStateOf<Offset?>(null) }
  val headerAddAnchor = remember { AnchorOffsetHolder() }
  var viewingStartIndex by remember { mutableStateOf<Int?>(null) }
  var nowMillis by remember { mutableStateOf(System.currentTimeMillis()) }

  val myStories = remember(items) {
    TemporaryContentManager.getActiveItemsFor(null)
  }

  LaunchedEffect(Unit) {
    TemporaryContentManager.reload()
    StorySyncManager.syncAllStoriesNow(chatModel)
    while (true) {
      delay(15_000L)
      TemporaryContentManager.purgeExpired()
      nowMillis = System.currentTimeMillis()
    }
  }

  val isLight = MaterialTheme.colors.isLight
  val primary = MaterialTheme.colors.primary
  val surface = MaterialTheme.colors.surface
  val dynamic = LocalFlexDynamicPalette.current
  val cardBg = remember(isLight, primary, surface, dynamic) {
    if (dynamic != null) {
      if (isLight) dynamic.surfaceContainerLowest else dynamic.surfaceContainer
    } else if (isLight) {
      lerp(Color.White, primary, 0.055f)
    } else {
      lerp(surface, primary, 0.12f)
    }
  }

  val openAddFromAnchor: (Offset?) -> Unit = { anchor ->
    if (myStories.size >= 4) {
      RichHaptics.perform(HapticPattern.WARNING)
      AlertManager.shared.showAlertMsg(
        "Limit reached",
        "You can publish a maximum of 4 Temporary Content items at the same time."
      )
    } else {
      RichHaptics.perform(HapticPattern.CLICK)
      addAnchorInWindow = anchor
      showAddDialog = true
    }
  }

  LiquidSettingsCard(
    modifier = Modifier
      .fillMaxWidth()
      .padding(vertical = 4.dp),
    cornerRadius = 26.dp,
    rimWidth = 8.5.dp,
    backgroundColor = cardBg
  ) {
    Column(
      modifier = Modifier
        .fillMaxWidth()
        .padding(vertical = 14.dp)
    ) {
      Row(
        modifier = Modifier
          .fillMaxWidth()
          .padding(horizontal = 16.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween
      ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
          val iconShape = remember { RoundedCornerShape(13.dp) }
          Box(
            modifier = Modifier
              .size(38.dp)
              .clip(iconShape)
              .background(primary.copy(alpha = if (isLight) 0.14f else 0.22f))
              .border(
                width = 0.75.dp,
                color = primary.copy(alpha = 0.28f),
                shape = iconShape
              ),
            contentAlignment = Alignment.Center
          ) {
            Icon(
              painter = rememberVectorPainter(Icons.Default.Schedule),
              contentDescription = null,
              tint = primary,
              modifier = Modifier.size(20.dp)
            )
          }
          Spacer(Modifier.width(12.dp))
          Column {
            Text(
              text = "Temporary Content",
              fontSize = 16.sp,
              fontWeight = FontWeight.Bold,
              color = MaterialTheme.colors.onSurface
            )
            Text(
              text = if (myStories.isEmpty()) "Auto-expiring photos & videos" else "${myStories.size} active • auto-delete enabled",
              fontSize = 12.sp,
              color = MaterialTheme.colors.onSurface.copy(alpha = 0.62f)
            )
          }
        }

        val addInteraction = remember { MutableInteractionSource() }
        Box(
          modifier = Modifier
            .onGloballyPositioned { coords ->
              headerAddAnchor.center = coords.boundsInWindow().center
            }
            .expressivePress(addInteraction, targetScale = 0.92f)
            .clip(CircleShape)
            .background(primary.copy(alpha = 0.92f))
            .border(0.75.dp, Color.White.copy(alpha = 0.35f), CircleShape)
            .clickable(
              interactionSource = addInteraction,
              indication = LocalIndication.current,
              onClick = { openAddFromAnchor(headerAddAnchor.center) }
            )
        ) {
          Row(
            modifier = Modifier.padding(horizontal = 14.dp, vertical = 7.dp),
            verticalAlignment = Alignment.CenterVertically
          ) {
            Icon(
              painter = rememberVectorPainter(Icons.Default.Add),
              contentDescription = "Add Temporary Content",
              tint = MaterialTheme.colors.onPrimary,
              modifier = Modifier.size(16.dp)
            )
            Spacer(Modifier.width(4.dp))
            Text(
              text = "Add",
              fontSize = 13.sp,
              fontWeight = FontWeight.SemiBold,
              color = MaterialTheme.colors.onPrimary
            )
          }
        }
      }

      Spacer(Modifier.height(14.dp))

      LazyRow(
        contentPadding = PaddingValues(horizontal = 16.dp),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        verticalAlignment = Alignment.CenterVertically
      ) {
        item {
          AddStoryCardTile(onClick = { anchor -> openAddFromAnchor(anchor) })
        }

        itemsIndexed(myStories, key = { _, item -> item.id }) { index, item ->
          TemporaryStoryTile(
            item = item,
            nowMillis = nowMillis,
            onClick = {
              RichHaptics.perform(HapticPattern.CLICK)
              viewingStartIndex = index
            }
          )
        }
      }
    }
  }

  val menuHost = LocalLiquidMenuHost.current
  val hostBackdrop = LocalChatBackdrop.current
  if (menuHost != null) {
    DisposableEffect(showAddDialog, addAnchorInWindow, menuHost, hostBackdrop) {
      if (showAddDialog) {
        hostBackdrop?.freezeCapture = true
        hostBackdrop?.invalidateFrozenCapture()
        menuHost.fullScreenOverlay = {
          AddTemporaryContentOverlay(
            anchorInWindow = addAnchorInWindow,
            onDismiss = { showAddDialog = false },
            onPublished = {
              showAddDialog = false
              nowMillis = System.currentTimeMillis()
            }
          )
        }
      } else {
        hostBackdrop?.freezeCapture = false
        hostBackdrop?.invalidateFrozenCapture()
        menuHost.fullScreenOverlay = null
      }
      onDispose {
        hostBackdrop?.freezeCapture = false
        hostBackdrop?.invalidateFrozenCapture()
        menuHost.fullScreenOverlay = null
      }
    }
  } else if (showAddDialog) {
    Dialog(
      onDismissRequest = { showAddDialog = false },
      properties = DialogProperties(usePlatformDefaultWidth = false)
    ) {
      AddTemporaryContentOverlay(
        anchorInWindow = addAnchorInWindow,
        onDismiss = { showAddDialog = false },
        onPublished = {
          showAddDialog = false
          nowMillis = System.currentTimeMillis()
        }
      )
    }
  }

  val startIdx = viewingStartIndex
  if (startIdx != null && myStories.isNotEmpty()) {
    val scope = rememberCoroutineScope()
    TemporaryContentStoryViewer(
      items = myStories,
      initialIndex = startIdx.coerceIn(0, myStories.lastIndex),
      onDismiss = { viewingStartIndex = null },
      onDeleteStory = { idToDelete ->
        val isMyStory = TemporaryContentManager.items.value.find { it.id == idToDelete }?.authorContactId == null
        TemporaryContentManager.removeContent(idToDelete)
        if (isMyStory) {
          scope.launch { StorySyncManager.broadcastStoryDeletion(chatModel, idToDelete) }
        }
      }
    )
  }
}

// =====================================================================
// 2. ПЛИТКИ КАРУСЕЛИ
// =====================================================================
@Composable
private fun AddStoryCardTile(onClick: (Offset) -> Unit) {
  val primary = MaterialTheme.colors.primary
  val isLight = MaterialTheme.colors.isLight
  val interactionSource = remember { MutableInteractionSource() }
  val tileShape = remember { RoundedCornerShape(22.dp) }
  val tileAnchor = remember { AnchorOffsetHolder() }
  val rimBrush = remember(isLight, primary) {
    Brush.linearGradient(
      colors = listOf(
        primary.copy(alpha = 0.55f),
        Color.White.copy(alpha = if (isLight) 0.70f else 0.25f),
        primary.copy(alpha = 0.30f)
      )
    )
  }

  Column(
    horizontalAlignment = Alignment.CenterHorizontally,
    modifier = Modifier.width(78.dp)
  ) {
    Box(
      modifier = Modifier
        .size(74.dp)
        .onGloballyPositioned { coords ->
          tileAnchor.center = coords.boundsInWindow().center
        }
        .expressivePress(interactionSource, targetScale = 0.92f)
        .clip(tileShape)
        .background(primary.copy(alpha = if (isLight) 0.10f else 0.16f))
        .border(width = 1.25.dp, brush = rimBrush, shape = tileShape)
        .clickable(
          interactionSource = interactionSource,
          indication = LocalIndication.current,
          onClick = { onClick(tileAnchor.center) }
        ),
      contentAlignment = Alignment.Center
    ) {
      Icon(
        painter = rememberVectorPainter(Icons.Default.Add),
        contentDescription = null,
        tint = primary,
        modifier = Modifier.size(28.dp)
      )
    }
    Spacer(Modifier.height(6.dp))
    Text(
      text = "New",
      fontSize = 11.5.sp,
      fontWeight = FontWeight.Medium,
      color = MaterialTheme.colors.onSurface.copy(alpha = 0.75f)
    )
  }
}

@Composable
private fun TemporaryStoryTile(
  item: TemporaryContentItem,
  nowMillis: Long,
  onClick: () -> Unit
) {
  val primary = MaterialTheme.colors.primary
  val dynamic = LocalFlexDynamicPalette.current
  val ringAccent = dynamic?.tertiary ?: lerp(primary, Color(0xFFFF6D00), 0.38f)
  val interactionSource = remember { MutableInteractionSource() }
  val outerShape = remember { RoundedCornerShape(22.dp) }
  val innerShape = remember { RoundedCornerShape(18.5.dp) }
  val ringBrush = remember(primary, ringAccent) {
    Brush.linearGradient(
      colors = listOf(primary, ringAccent, primary.copy(alpha = 0.75f))
    )
  }

  val thumbnailBitmap = rememberStoryThumbnail(item.filePath)

  Column(
    horizontalAlignment = Alignment.CenterHorizontally,
    modifier = Modifier.width(78.dp)
  ) {
    Box(
      modifier = Modifier
        .size(74.dp)
        .expressivePress(interactionSource, targetScale = 0.92f)
        .clip(outerShape)
        .border(2.5.dp, ringBrush, outerShape)
        .padding(3.5.dp)
        .clip(innerShape)
        .background(Color(0xFF1E1E24))
        .clickable(
          interactionSource = interactionSource,
          indication = LocalIndication.current,
          onClick = onClick
        ),
      contentAlignment = Alignment.Center
    ) {
      if (thumbnailBitmap != null) {
        Image(
          bitmap = thumbnailBitmap,
          contentDescription = null,
          contentScale = ContentScale.Crop,
          modifier = Modifier.fillMaxSize()
        )
      } else {
        Icon(
          painter = rememberVectorPainter(
            if (item.mediaType == TemporaryMediaType.VIDEO) Icons.Default.Videocam else Icons.Default.Image
          ),
          contentDescription = null,
          tint = Color.White.copy(alpha = 0.85f),
          modifier = Modifier.size(26.dp)
        )
      }

      if (item.mediaType == TemporaryMediaType.VIDEO) {
        Box(
          modifier = Modifier
            .align(Alignment.TopEnd)
            .padding(4.dp)
            .size(19.dp)
            .clip(CircleShape)
            .background(Color.Black.copy(alpha = 0.52f))
            .border(0.6.dp, Color.White.copy(alpha = 0.4f), CircleShape),
          contentAlignment = Alignment.Center
        ) {
          Icon(
            painter = rememberVectorPainter(Icons.Default.PlayArrow),
            contentDescription = null,
            tint = Color.White,
            modifier = Modifier.size(12.dp)
          )
        }
      }
    }

    Spacer(Modifier.height(6.dp))

    Text(
      text = item.remainingTimeText(nowMillis),
      fontSize = 11.sp,
      fontWeight = FontWeight.SemiBold,
      fontFamily = FontFamily.Monospace,
      color = primary,
      maxLines = 1
    )
  }
}

// =====================================================================
// 3. ОКНО СОЗДАНИЯ TEMPORARY CONTENT — ОПТИМИЗИРОВАННЫЙ LIQUID CAPSULE / ULTRA
// =====================================================================
@Composable
private fun AddTemporaryContentOverlay(
  anchorInWindow: Offset? = null,
  onDismiss: () -> Unit,
  onPublished: () -> Unit
) {
  var selectedDuration by remember { mutableStateOf(TemporaryDuration.HOURS_24) }
  var selectedMediaType by remember { mutableStateOf(TemporaryMediaType.PHOTO) }
  var selectedAudience by remember { mutableStateOf(TemporaryAudience.CONTACTS) }
  var selectedPrivateContactIds by remember { mutableStateOf<Set<Long>>(emptySet()) }
  var allowReactions by remember { mutableStateOf(true) }
  var selectedFilePath by remember { mutableStateOf<String?>(null) }

  // Изолированные состояния: ввод текста и прогресс загрузки не пересобирают весь диалог и LiquidGlassSurface
  val captionState = remember { mutableStateOf("") }
  val uploadProgressState = remember { mutableIntStateOf(0) }
  val uploadStatusState = remember { mutableStateOf("") }

  var selectedResolution by remember { mutableStateOf(TemporaryVideoResolution.FHD_1080) }
  var selectedColorMode by remember { mutableStateOf(TemporaryVideoColorMode.HDR) }
  var videoSpecs by remember { mutableStateOf<VideoSourceSpecs?>(null) }

  var showResolutionPopup by remember { mutableStateOf(false) }
  var showColorModePopup by remember { mutableStateOf(false) }
  var showPrivateContactsPopup by remember { mutableStateOf(false) }

  var isUploading by remember { mutableStateOf(false) }
  var isClosing by remember { mutableStateOf(false) }
  val coroutineScope = rememberCoroutineScope()

  // Асинхронная загрузка миниатюры и размера файла на Dispatchers.IO (0 фризов на UI-потоке)
  var previewBitmap by remember { mutableStateOf<ImageBitmap?>(null) }
  var selectedFileKb by remember { mutableStateOf<Long?>(null) }

  LaunchedEffect(selectedFilePath, selectedMediaType) {
    val path = selectedFilePath
    if (path == null) {
      previewBitmap = null
      selectedFileKb = null
      videoSpecs = null
    } else {
      val (thumb, kb, specs) = withContext(Dispatchers.IO) {
        val file = File(path)
        val sizeKb = try { file.length() / 1024L } catch (_: Exception) { 0L }
        val bmp = StoryThumbnailCache.get(path) ?: loadStoryThumbnailSafe(path)?.also {
          StoryThumbnailCache.put(path, it)
        }
        val vSpecs = if (selectedMediaType == TemporaryMediaType.VIDEO) inspectVideoSpecs(file) else null
        Triple(bmp, sizeKb, vSpecs)
      }
      previewBitmap = thumb
      selectedFileKb = kb
      videoSpecs = specs
    }
  }

  val isLiquidSupported = LiquidCapsuleConfig.isLiquidCapsuleSupported
  val backdropState = if (isLiquidSupported) LocalChatBackdrop.current else null
  val hasLiveBackdrop = backdropState != null
  val ultraMode = LiquidCapsuleConfig.ultraModeState.value

  val primary = MaterialTheme.colors.primary
  val isLight = MaterialTheme.colors.isLight
  val dynamic = LocalFlexDynamicPalette.current
  val tertiaryAccent = dynamic?.takeIf { it.hasContrastingTertiary }?.tertiary ?: primary

  val dialogShape = remember { RoundedCornerShape(32.dp) }
  val pickerShape = remember { RoundedCornerShape(22.dp) }
  val toggleTrackShape = remember { RoundedCornerShape(20.dp) }
  val toggleChipShape = remember { RoundedCornerShape(16.dp) }
  val headerIconShape = remember { RoundedCornerShape(14.dp) }
  val previewThumbShape = remember { RoundedCornerShape(12.dp) }

  val dialogBlur = if (ultraMode) 9.dp else 9.5.dp
  val popupBlur = if (ultraMode) 8.dp else 9.dp

  val dialogTint = remember(isLight, primary, hasLiveBackdrop, dynamic) {
    if (dynamic != null) {
      val base = if (isLight) dynamic.surfaceContainerLowest else dynamic.surfaceContainer
      val mix = when (dynamic.styleHint) {
        DynamicColorStyleHint.NEUTRAL -> 0.04f
        DynamicColorStyleHint.SOFT -> 0.10f
        DynamicColorStyleHint.BRIGHT -> 0.16f
        DynamicColorStyleHint.BOLD -> 0.14f
      }
      lerp(base, if (isLight) dynamic.primaryContainer else primary, mix)
        .copy(alpha = if (hasLiveBackdrop) (if (isLight) 0.30f else 0.36f) else 0.98f)
    } else if (isLight) {
      lerp(Color(0xFFF3FAFF), primary, 0.11f).copy(alpha = if (hasLiveBackdrop) 0.28f else 0.94f)
    } else {
      lerp(Color(0xFF0A141C), primary, 0.16f).copy(alpha = if (hasLiveBackdrop) 0.34f else 0.95f)
    }
  }

  val popupTint = remember(isLight, primary, hasLiveBackdrop, dynamic) {
    if (dynamic != null) {
      dynamic.surfaceContainerHigh.copy(alpha = if (hasLiveBackdrop) 0.78f else 0.98f)
    } else if (isLight) {
      lerp(Color(0xFFF5FAFF), primary, 0.08f).copy(alpha = if (hasLiveBackdrop) 0.72f else 0.96f)
    } else {
      lerp(Color(0xFF0C1620), primary, 0.16f).copy(alpha = if (hasLiveBackdrop) 0.76f else 0.96f)
    }
  }

  val cardSheenBrush = remember(isLight, primary, tertiaryAccent, isLiquidSupported) {
    if (!isLiquidSupported) {
      Brush.verticalGradient(listOf(Color.Transparent, Color.Transparent))
    } else if (isLight) {
      Brush.verticalGradient(
        listOf(
          Color.White.copy(alpha = 0.36f),
          Color.Transparent,
          tertiaryAccent.copy(alpha = 0.07f)
        )
      )
    } else {
      Brush.verticalGradient(
        listOf(
          Color.White.copy(alpha = 0.10f),
          Color.Transparent,
          Color.Black.copy(alpha = 0.16f)
        )
      )
    }
  }

  val glassTrackBg = remember(isLight, primary, dynamic, hasLiveBackdrop) {
    if (dynamic != null) {
      dynamic.surfaceContainerHigh.copy(alpha = if (hasLiveBackdrop) 0.42f else 0.90f)
    } else if (isLight) {
      lerp(Color.White, primary, 0.08f).copy(alpha = 0.34f)
    } else {
      lerp(Color(0xFF0E1821), primary, 0.14f).copy(alpha = 0.38f)
    }
  }

  val cancelBg = remember(dynamic, glassTrackBg, hasLiveBackdrop) {
    if (dynamic != null && dynamic.hasContrastingTertiary) {
      dynamic.tertiaryContainer.copy(alpha = if (hasLiveBackdrop) 0.80f else 1f)
    } else {
      glassTrackBg
    }
  }
  val cancelContentColor = if (dynamic != null && dynamic.hasContrastingTertiary) {
    dynamic.onTertiaryContainer
  } else {
    MaterialTheme.colors.onSurface
  }

  val pillBorderBrush = remember(isLight, primary, tertiaryAccent) {
    Brush.linearGradient(
      colors = if (isLight) {
        listOf(
          Color.White.copy(alpha = 0.88f),
          primary.copy(alpha = 0.28f),
          tertiaryAccent.copy(alpha = 0.36f)
        )
      } else {
        listOf(
          Color.White.copy(alpha = 0.32f),
          primary.copy(alpha = 0.34f),
          tertiaryAccent.copy(alpha = 0.22f)
        )
      }
    )
  }

  val selectedChipBorderBrush = remember(primary) {
    Brush.linearGradient(listOf(Color.White.copy(alpha = 0.52f), primary))
  }

  val boundsHolder = remember { OverlayBoundsHolder() }
  val revealAnim = remember { Animatable(0f) }

  LaunchedEffect(Unit) {
    withFrameNanos { }
    if (revealAnim.value == 0f && !isClosing) {
      backdropState?.pushMotionDelta(-140f)
      revealAnim.animateTo(
        targetValue = 1f,
        animationSpec = spring(dampingRatio = 0.74f, stiffness = 320f)
      )
    }
  }

  val requestDismiss: () -> Unit = {
    if (!isUploading && !isClosing) {
      isClosing = true
      RichHaptics.perform(HapticPattern.TICK)
      coroutineScope.launch {
        backdropState?.pushMotionDelta(120f)
        revealAnim.animateTo(
          targetValue = 0f,
          animationSpec = tween(durationMillis = 200, easing = FastOutSlowInEasing)
        )
        onDismiss()
      }
    }
  }

  if (appPlatform.isAndroid) {
    BackHandler {
      when {
        showResolutionPopup -> showResolutionPopup = false
        showColorModePopup -> showColorModePopup = false
        showPrivateContactsPopup -> showPrivateContactsPopup = false
        else -> requestDismiss()
      }
    }
  }

  val dialogScrollRipple = remember(backdropState) {
    object : NestedScrollConnection {
      override fun onPostScroll(
        consumed: Offset,
        available: Offset,
        source: NestedScrollSource
      ): Offset {
        val delta = consumed.y + available.y * 0.3f
        if (abs(delta) > 1.5f) {
          backdropState?.pushMotionDelta(delta * 1.15f)
        }
        return Offset.Zero
      }
    }
  }

  val scrimMaxAlpha = if (isLight) 0.22f else 0.42f

  // Скрим, тень и трансформация читают revealAnim.value строго в фазе отрисовки (0 рекомпозиций при анимации)
  Box(
    modifier = Modifier
      .fillMaxSize()
      .drawBehind {
        val p = revealAnim.value
        if (p > 0.001f) {
          drawRect(Color.Black.copy(alpha = scrimMaxAlpha * p))
        }
      }
      .onGloballyPositioned { coords ->
        boundsHolder.origin = coords.positionInWindow()
        boundsHolder.size = coords.size
      }
      .clickable(
        interactionSource = remember { MutableInteractionSource() },
        indication = null,
        onClick = requestDismiss
      )
      .imePadding()
      .statusBarsPadding()
      .navigationBarsPadding(),
    contentAlignment = Alignment.Center
  ) {
    Box(
      modifier = Modifier
        .fillMaxWidth()
        .padding(horizontal = 18.dp, vertical = 14.dp)
        .graphicsLayer {
          val p = revealAnim.value
          val oSize = boundsHolder.size
          val oOrigin = boundsHolder.origin
          val targetCenterX = oOrigin.x + oSize.width * 0.5f
          val targetCenterY = oOrigin.y + oSize.height * 0.5f
          val dX = if (anchorInWindow != null && oSize.width > 0) {
            anchorInWindow.x - targetCenterX
          } else {
            0f
          }
          val dY = if (anchorInWindow != null && oSize.height > 0) {
            anchorInWindow.y - targetCenterY
          } else {
            72f
          }
          val invP = 1f - p
          translationX = dX * invP
          translationY = dY * invP
          val s = (0.14f + 0.86f * p).coerceAtLeast(0.05f)
          scaleX = s
          scaleY = s
          alpha = (p * 2.5f).coerceIn(0f, 1f)
          shadowElevation = 18.dp.toPx()
          shape = dialogShape
          clip = false
        }
        .clickable(
          interactionSource = remember { MutableInteractionSource() },
          indication = null,
          onClick = {}
        )
    ) {
      LiquidGlassSurface(
        modifier = Modifier.fillMaxWidth(),
        shape = dialogShape,
        cornerRadius = 32.dp,
        blurRadius = dialogBlur,
        tintColor = dialogTint,
        useBackdrop = hasLiveBackdrop
      ) {
        Column(
          modifier = Modifier
            .fillMaxWidth()
            .background(cardSheenBrush)
            .nestedScroll(dialogScrollRipple)
            .verticalScroll(rememberScrollState())
            .padding(20.dp)
        ) {
          // Заголовок
          Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
          ) {
            Row(
              modifier = Modifier.weight(1f),
              verticalAlignment = Alignment.CenterVertically
            ) {
              Box(
                modifier = Modifier
                  .size(40.dp)
                  .clip(headerIconShape)
                  .background(primary.copy(alpha = if (isLight) 0.16f else 0.24f))
                  .border(0.8.dp, pillBorderBrush, headerIconShape),
                contentAlignment = Alignment.Center
              ) {
                Icon(
                  painter = rememberVectorPainter(Icons.Default.Schedule),
                  contentDescription = null,
                  tint = primary,
                  modifier = Modifier.size(20.dp)
                )
              }
              Spacer(Modifier.width(12.dp))
              Column {
                Text(
                  text = "New Temporary Content",
                  fontSize = 18.5.sp,
                  fontWeight = FontWeight.Bold,
                  color = MaterialTheme.colors.onSurface
                )
                Text(
                  text = "Photo or video with auto-delete",
                  fontSize = 12.5.sp,
                  color = MaterialTheme.colors.onSurface.copy(alpha = 0.70f)
                )
              }
            }

            Spacer(Modifier.width(8.dp))

            val closeBtnInteraction = remember { MutableInteractionSource() }
            Box(
              modifier = Modifier
                .size(36.dp)
                .expressivePress(closeBtnInteraction, targetScale = 0.88f)
                .clip(CircleShape)
                .background(cancelBg)
                .border(0.8.dp, pillBorderBrush, CircleShape)
                .clickable(
                  interactionSource = closeBtnInteraction,
                  indication = LocalIndication.current,
                  enabled = !isUploading,
                  onClick = requestDismiss
                ),
              contentAlignment = Alignment.Center
            ) {
              Icon(
                painter = rememberVectorPainter(Icons.Default.Close),
                contentDescription = "Close",
                tint = cancelContentColor.copy(alpha = 0.90f),
                modifier = Modifier.size(17.dp)
              )
            }
          }

          Spacer(Modifier.height(16.dp))

          // Переключатель Photo / Video
          Row(
            modifier = Modifier
              .fillMaxWidth()
              .clip(toggleTrackShape)
              .background(glassTrackBg)
              .border(0.8.dp, pillBorderBrush, toggleTrackShape)
              .padding(4.dp),
            horizontalArrangement = Arrangement.spacedBy(6.dp)
          ) {
            MEDIA_TYPES.forEach { type ->
              val isSelected = selectedMediaType == type
              val interactionSource = remember { MutableInteractionSource() }
              val chipBg by animateColorAsState(
                targetValue = if (isSelected) primary.copy(alpha = 0.88f) else Color.Transparent,
                animationSpec = spring(dampingRatio = 0.82f, stiffness = 460f)
              )

              Box(
                modifier = Modifier
                  .weight(1f)
                  .expressivePress(interactionSource, targetScale = 0.94f)
                  .clip(toggleChipShape)
                  .background(chipBg)
                  .then(
                    if (isSelected) {
                      Modifier.border(0.75.dp, Color.White.copy(alpha = 0.48f), toggleChipShape)
                    } else {
                      Modifier
                    }
                  )
                  .clickable(
                    interactionSource = interactionSource,
                    indication = LocalIndication.current,
                    enabled = !isUploading
                  ) {
                    if (selectedMediaType != type) {
                      RichHaptics.perform(HapticPattern.SELECTION_CHANGE)
                      selectedMediaType = type
                      selectedFilePath = null
                      videoSpecs = null
                    }
                  }
              ) {
                Row(
                  modifier = Modifier
                    .fillMaxWidth()
                    .padding(vertical = 10.dp),
                  horizontalArrangement = Arrangement.Center,
                  verticalAlignment = Alignment.CenterVertically
                ) {
                  Icon(
                    painter = rememberVectorPainter(
                      if (type == TemporaryMediaType.PHOTO) Icons.Default.Image else Icons.Default.Videocam
                    ),
                    contentDescription = null,
                    tint = if (isSelected) MaterialTheme.colors.onPrimary else primary,
                    modifier = Modifier.size(18.dp)
                  )
                  Spacer(Modifier.width(7.dp))
                  Text(
                    text = if (type == TemporaryMediaType.PHOTO) "Photo" else "Video",
                    fontSize = 14.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = if (isSelected) MaterialTheme.colors.onPrimary else MaterialTheme.colors.onSurface
                  )
                }
              }
            }
          }

          Spacer(Modifier.height(12.dp))

          // Карточка выбора медиа
          val pickerInteraction = remember { MutableInteractionSource() }
          Box(
            modifier = Modifier
              .fillMaxWidth()
              .expressivePress(pickerInteraction, targetScale = 0.96f)
              .clip(pickerShape)
              .background(
                if (selectedFilePath != null) primary.copy(alpha = if (isLight) 0.16f else 0.24f)
                else glassTrackBg
              )
              .border(1.dp, pillBorderBrush, pickerShape)
              .clickable(
                interactionSource = pickerInteraction,
                indication = LocalIndication.current,
                enabled = !isUploading
              ) {
                RichHaptics.perform(HapticPattern.CLICK)
                TemporaryContentPickerBridge.pickMedia?.invoke(selectedMediaType) { path ->
                  selectedFilePath = path
                }
              }
          ) {
            Row(
              modifier = Modifier
                .fillMaxWidth()
                .padding(vertical = 14.dp, horizontal = 16.dp),
              verticalAlignment = Alignment.CenterVertically,
              horizontalArrangement = Arrangement.Center
            ) {
              val bmp = previewBitmap
              if (bmp != null) {
                Image(
                  bitmap = bmp,
                  contentDescription = null,
                  contentScale = ContentScale.Crop,
                  modifier = Modifier
                    .size(40.dp)
                    .clip(previewThumbShape)
                    .border(1.dp, Color.White.copy(alpha = 0.45f), previewThumbShape)
                )
                Spacer(Modifier.width(12.dp))
              } else {
                Icon(
                  painter = rememberVectorPainter(
                    when {
                      selectedFilePath != null -> Icons.Default.Check
                      selectedMediaType == TemporaryMediaType.VIDEO -> Icons.Default.Videocam
                      else -> Icons.Default.Image
                    }
                  ),
                  contentDescription = null,
                  tint = primary,
                  modifier = Modifier.size(22.dp)
                )
                Spacer(Modifier.width(10.dp))
              }
              Text(
                text = if (selectedFilePath != null) {
                  val kb = selectedFileKb
                  if (kb != null) "Media selected ($kb KB)" else "Media selected"
                } else {
                  "Tap to choose ${if (selectedMediaType == TemporaryMediaType.PHOTO) "Photo" else "Video"}"
                },
                fontSize = 14.sp,
                fontWeight = FontWeight.SemiBold,
                color = primary
              )
            }
          }

          // НАСТРОЙКИ ВИДЕО: выплывающие меню Resolution (HD/FHD/QHD) и Color (SDR/HDR)
          AnimatedVisibility(
            visible = selectedMediaType == TemporaryMediaType.VIDEO,
            enter = fadeIn(tween(180)) + expandVertically(tween(220, easing = FastOutSlowInEasing)),
            exit = fadeOut(tween(140)) + shrinkVertically(tween(180, easing = FastOutSlowInEasing))
          ) {
            Column(modifier = Modifier.fillMaxWidth()) {
              Spacer(Modifier.height(14.dp))
              Text(
                text = "VIDEO QUALITY",
                fontSize = 11.sp,
                fontWeight = FontWeight.Bold,
                letterSpacing = 1.sp,
                color = primary
              )
              Spacer(Modifier.height(8.dp))
              Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
              ) {
                LiquidDropdownTriggerButton(
                  label = "Resolution",
                  valueText = "${selectedResolution.label} (${selectedResolution.shortSidePx}p)",
                  enabled = !isUploading,
                  glassBg = glassTrackBg,
                  borderBrush = pillBorderBrush,
                  modifier = Modifier.weight(1.25f),
                  onClick = {
                    RichHaptics.perform(HapticPattern.CLICK)
                    showResolutionPopup = true
                  }
                )
                LiquidDropdownTriggerButton(
                  label = "Color",
                  valueText = selectedColorMode.label,
                  enabled = !isUploading,
                  glassBg = glassTrackBg,
                  borderBrush = pillBorderBrush,
                  modifier = Modifier.weight(0.95f),
                  onClick = {
                    RichHaptics.perform(HapticPattern.CLICK)
                    showColorModePopup = true
                  }
                )
              }

              videoSpecs?.let { specs ->
                Spacer(Modifier.height(6.dp))
                val resAction = if (specs.shortSidePx > selectedResolution.shortSidePx) {
                  "downscale to ${selectedResolution.shortSidePx}p"
                } else {
                  "keep ${specs.shortSidePx}p"
                }
                val colorAction = when {
                  specs.isHdr && selectedColorMode == TemporaryVideoColorMode.HDR -> "keep HDR metadata"
                  specs.isHdr && selectedColorMode == TemporaryVideoColorMode.SDR -> "convert HDR → SDR"
                  else -> "SDR source"
                }
                Text(
                  text = "Source: ${specs.shortSidePx}p ${if (specs.isHdr) "HDR" else "SDR"} • $resAction, $colorAction",
                  fontSize = 11.5.sp,
                  color = MaterialTheme.colors.onSurface.copy(alpha = 0.68f),
                  modifier = Modifier.padding(horizontal = 4.dp)
                )
              }
            }
          }

          Spacer(Modifier.height(16.dp))

          // SHARE WITH (Verified / Contacts / Private Share)
          Text(
            text = "SHARE WITH",
            fontSize = 11.sp,
            fontWeight = FontWeight.Bold,
            letterSpacing = 1.sp,
            color = primary
          )
          Spacer(Modifier.height(8.dp))
          Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(6.dp)
          ) {
            AUDIENCES.forEach { aud ->
              LiquidChoiceChip(
                text = aud.label,
                selected = selectedAudience == aud,
                enabled = !isUploading,
                glassBg = glassTrackBg,
                borderBrush = pillBorderBrush,
                selectedBorderBrush = selectedChipBorderBrush,
                modifier = Modifier.weight(1f),
                onClick = {
                  RichHaptics.perform(HapticPattern.SELECTION_CHANGE)
                  selectedAudience = aud
                  if (aud == TemporaryAudience.PRIVATE_SHARE) {
                    showPrivateContactsPopup = true
                  }
                }
              )
            }
          }

          AnimatedVisibility(
            visible = selectedAudience == TemporaryAudience.PRIVATE_SHARE,
            enter = fadeIn(tween(160)) + expandVertically(tween(200)),
            exit = fadeOut(tween(130)) + shrinkVertically(tween(160))
          ) {
            PrivateShareRecipientsSummaryBar(
              selectedContactIds = selectedPrivateContactIds,
              enabled = !isUploading,
              glassTrackBg = glassTrackBg,
              pillBorderBrush = pillBorderBrush,
              onClick = {
                RichHaptics.perform(HapticPattern.CLICK)
                showPrivateContactsPopup = true
              }
            )
          }

          Spacer(Modifier.height(14.dp))

          // REACTIONS
          Text(
            text = "REACTIONS",
            fontSize = 11.sp,
            fontWeight = FontWeight.Bold,
            letterSpacing = 1.sp,
            color = primary
          )
          Spacer(Modifier.height(8.dp))
          Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(6.dp)
          ) {
            REACTION_OPTIONS.forEach { (allowed, label) ->
              LiquidChoiceChip(
                text = label,
                selected = allowReactions == allowed,
                enabled = !isUploading,
                glassBg = glassTrackBg,
                borderBrush = pillBorderBrush,
                selectedBorderBrush = selectedChipBorderBrush,
                modifier = Modifier.weight(1f),
                onClick = {
                  RichHaptics.perform(HapticPattern.SELECTION_CHANGE)
                  allowReactions = allowed
                }
              )
            }
          }

          Spacer(Modifier.height(14.dp))

          // AUTO-DELETE AFTER
          Text(
            text = "AUTO-DELETE AFTER",
            fontSize = 11.sp,
            fontWeight = FontWeight.Bold,
            letterSpacing = 1.sp,
            color = primary
          )
          Spacer(Modifier.height(8.dp))

          Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
            DURATIONS_ROWS.forEach { rowItems ->
              Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(6.dp)
              ) {
                rowItems.forEach { duration ->
                  LiquidChoiceChip(
                    text = duration.label,
                    selected = selectedDuration == duration,
                    enabled = !isUploading,
                    glassBg = glassTrackBg,
                    borderBrush = pillBorderBrush,
                    selectedBorderBrush = selectedChipBorderBrush,
                    modifier = Modifier.weight(1f),
                    onClick = {
                      RichHaptics.perform(HapticPattern.SELECTION_CHANGE)
                      selectedDuration = duration
                    }
                  )
                }
                repeat(3 - rowItems.size) {
                  Spacer(modifier = Modifier.weight(1f))
                }
              }
            }
          }

          Spacer(Modifier.height(14.dp))

          // Изолированное поле подписи (ввод символов не пересобирает LiquidGlassSurface и чипы)
          TemporaryCaptionInputField(
            captionState = captionState,
            enabled = !isUploading,
            glassTrackBg = glassTrackBg,
            pillBorderBrush = pillBorderBrush
          )

          Spacer(Modifier.height(18.dp))

          if (isUploading) {
            TemporaryUploadProgressBlock(
              progressState = uploadProgressState,
              statusState = uploadStatusState
            )
          } else {
            val cancelInteraction = remember { MutableInteractionSource() }
            val publishInteraction = remember { MutableInteractionSource() }
            Row(
              modifier = Modifier.fillMaxWidth(),
              horizontalArrangement = Arrangement.spacedBy(10.dp),
              verticalAlignment = Alignment.CenterVertically
            ) {
              Box(
                modifier = Modifier
                  .weight(1f)
                  .expressivePress(cancelInteraction, targetScale = 0.94f)
                  .clip(CircleShape)
                  .background(cancelBg)
                  .border(0.8.dp, pillBorderBrush, CircleShape)
                  .clickable(
                    interactionSource = cancelInteraction,
                    indication = LocalIndication.current,
                    onClick = requestDismiss
                  )
                  .padding(vertical = 12.dp),
                contentAlignment = Alignment.Center
              ) {
                Text(
                  text = "Cancel",
                  color = cancelContentColor,
                  fontSize = 14.5.sp,
                  fontWeight = FontWeight.SemiBold
                )
              }

              val privateTargetsValid = selectedAudience != TemporaryAudience.PRIVATE_SHARE || selectedPrivateContactIds.isNotEmpty()
              val canPublish = selectedFilePath != null && privateTargetsValid
              Box(
                modifier = Modifier
                  .weight(1.25f)
                  .expressivePress(publishInteraction, targetScale = 0.94f)
                  .clip(CircleShape)
                  .background(
                    if (canPublish) primary.copy(alpha = 0.90f)
                    else primary.copy(alpha = 0.28f)
                  )
                  .border(
                    width = 0.85.dp,
                    color = Color.White.copy(alpha = if (canPublish) 0.45f else 0.16f),
                    shape = CircleShape
                  )
                  .clickable(
                    interactionSource = publishInteraction,
                    indication = LocalIndication.current,
                    enabled = canPublish
                  ) {
                    val rawPath = selectedFilePath ?: return@clickable
                    val activeRhId = chatModel.remoteHostId()
                    val eligiblePrivateIds = if (selectedAudience == TemporaryAudience.PRIVATE_SHARE) {
                      chatModel.chats.value
                        .mapNotNull { isEligibleTemporaryContentDirectChat(it, activeRhId) }
                        .filter { it.contactId in selectedPrivateContactIds && it.active && it.ready && !it.chatDeleted }
                        .map { it.contactId }
                        .toSet()
                    } else {
                      emptySet()
                    }
                    if (selectedAudience == TemporaryAudience.PRIVATE_SHARE && eligiblePrivateIds.isEmpty()) {
                      RichHaptics.perform(HapticPattern.WARNING)
                      showToast("Select at least one active SimpleX contact")
                      return@clickable
                    }

                    RichHaptics.perform(HapticPattern.CLICK)

                    val newItem = TemporaryContentManager.addContentFromFilePath(
                      sourcePath = rawPath,
                      mediaType = selectedMediaType,
                      duration = selectedDuration,
                      caption = captionState.value.trim(),
                      audience = selectedAudience,
                      allowReactions = allowReactions,
                      targetContactIds = eligiblePrivateIds
                    ) ?: return@clickable

                    val exportOpts = TemporaryVideoExportOptions(
                      resolution = selectedResolution,
                      colorMode = selectedColorMode
                    )

                    isUploading = true
                    coroutineScope.launch {
                      val mediaFile = File(newItem.filePath)
                      val success = StorySyncManager.publishAndBroadcastStoryWithProgress(
                        file = mediaFile,
                        item = newItem,
                        videoOptions = exportOpts
                      ) { pct, status ->
                        uploadProgressState.intValue = pct
                        uploadStatusState.value = status
                      }

                      if (success) {
                        RichHaptics.perform(HapticPattern.SUCCESS)
                        backdropState?.pushMotionDelta(120f)
                        revealAnim.animateTo(
                          targetValue = 0f,
                          animationSpec = tween(durationMillis = 200, easing = FastOutSlowInEasing)
                        )
                        onPublished()
                      } else {
                        TemporaryContentManager.removeContent(newItem.id)
                        RichHaptics.perform(HapticPattern.ERROR)
                        uploadStatusState.value = "Failed to upload"
                        delay(1500L)
                        isUploading = false
                      }
                    }
                  }
                  .padding(vertical = 12.dp),
                contentAlignment = Alignment.Center
              ) {
                Text(
                  text = "Publish",
                  color = if (canPublish) MaterialTheme.colors.onPrimary else MaterialTheme.colors.onSurface.copy(alpha = 0.45f),
                  fontSize = 14.5.sp,
                  fontWeight = FontWeight.Bold
                )
              }
            }
          }
        }
      }
    }

    // -----------------------------------------------------------------
    // ВЫПЛЫВАЮЩЕЕ ОКНО ВЫБОРА RESOLUTION (HD / FHD / QHD)
    // -----------------------------------------------------------------
    LiquidFloatingSelectionPopup(
      visible = showResolutionPopup,
      title = "Video Resolution",
      subtitle = "Downscales only if source video is higher",
      popupTint = popupTint,
      blurRadius = popupBlur,
      borderBrush = pillBorderBrush,
      hasLiveBackdrop = hasLiveBackdrop,
      onDismiss = { showResolutionPopup = false }
    ) {
      Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        VIDEO_RESOLUTIONS.forEach { res ->
          val isSelected = selectedResolution == res
          val hint = when {
            videoSpecs == null -> "${res.shortSidePx}p max"
            videoSpecs!!.shortSidePx > res.shortSidePx -> "Downscale ${videoSpecs!!.shortSidePx}p → ${res.shortSidePx}p"
            else -> "Keep original (${videoSpecs!!.shortSidePx}p)"
          }
          LiquidPopupOptionRow(
            title = "${res.label} (${res.shortSidePx}p)",
            subtitle = hint,
            selected = isSelected,
            glassBg = glassTrackBg,
            borderBrush = pillBorderBrush,
            onClick = {
              RichHaptics.perform(HapticPattern.SELECTION_CHANGE)
              selectedResolution = res
              showResolutionPopup = false
            }
          )
        }
      }
    }

    // -----------------------------------------------------------------
    // ВЫПЛЫВАЮЩЕЕ ОКНО ВЫБОРА SDR / HDR
    // -----------------------------------------------------------------
    LiquidFloatingSelectionPopup(
      visible = showColorModePopup,
      title = "Color Range",
      subtitle = videoSpecs?.let {
        if (it.isHdr) "Detected HDR metadata in video" else "Source video is standard SDR"
      } ?: "Applies regardless of resolution",
      popupTint = popupTint,
      blurRadius = popupBlur,
      borderBrush = pillBorderBrush,
      hasLiveBackdrop = hasLiveBackdrop,
      onDismiss = { showColorModePopup = false }
    ) {
      Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        LiquidPopupOptionRow(
          title = "HDR",
          subtitle = "Keep HDR metadata if present (SDR stays as-is)",
          selected = selectedColorMode == TemporaryVideoColorMode.HDR,
          glassBg = glassTrackBg,
          borderBrush = pillBorderBrush,
          onClick = {
            RichHaptics.perform(HapticPattern.SELECTION_CHANGE)
            selectedColorMode = TemporaryVideoColorMode.HDR
            showColorModePopup = false
          }
        )
        LiquidPopupOptionRow(
          title = "SDR",
          subtitle = "Tone-map HDR video to standard SDR if needed",
          selected = selectedColorMode == TemporaryVideoColorMode.SDR,
          glassBg = glassTrackBg,
          borderBrush = pillBorderBrush,
          onClick = {
            RichHaptics.perform(HapticPattern.SELECTION_CHANGE)
            selectedColorMode = TemporaryVideoColorMode.SDR
            showColorModePopup = false
          }
        )
      }
    }

    // -----------------------------------------------------------------
    // ВЫПЛЫВАЮЩЕЕ ОКНО ВЫБОРА КОНТАКТОВ ДЛЯ PRIVATE SHARE
    // -----------------------------------------------------------------
    LiquidFloatingSelectionPopup(
      visible = showPrivateContactsPopup,
      title = "Private Share",
      subtitle = if (selectedPrivateContactIds.isEmpty()) {
        "Choose SimpleX contacts to receive this Temporary Content"
      } else {
        "${selectedPrivateContactIds.size} contact(s) selected"
      },
      popupTint = popupTint,
      blurRadius = popupBlur,
      borderBrush = pillBorderBrush,
      hasLiveBackdrop = hasLiveBackdrop,
      onDismiss = { showPrivateContactsPopup = false }
    ) {
      PrivateShareContactsPickerContent(
        selectedContactIds = selectedPrivateContactIds,
        glassTrackBg = glassTrackBg,
        pillBorderBrush = pillBorderBrush,
        onToggleContact = { contactId ->
          selectedPrivateContactIds = if (contactId in selectedPrivateContactIds) {
            selectedPrivateContactIds - contactId
          } else {
            selectedPrivateContactIds + contactId
          }
        },
        onDone = { showPrivateContactsPopup = false }
      )
    }
  }
}

@Composable
private fun TemporaryCaptionInputField(
  captionState: MutableState<String>,
  enabled: Boolean,
  glassTrackBg: Color,
  pillBorderBrush: Brush
) {
  val primary = MaterialTheme.colors.primary
  val captionShape = remember { RoundedCornerShape(18.dp) }
  TextField(
    value = captionState.value,
    onValueChange = { if (it.length <= 140) captionState.value = it },
    placeholder = { Text("Add a caption (optional)...", fontSize = 13.5.sp) },
    singleLine = true,
    enabled = enabled,
    colors = TextFieldDefaults.textFieldColors(
      textColor = MaterialTheme.colors.onSurface,
      placeholderColor = MaterialTheme.colors.onSurface.copy(alpha = 0.60f),
      backgroundColor = glassTrackBg,
      focusedIndicatorColor = Color.Transparent,
      unfocusedIndicatorColor = Color.Transparent,
      disabledIndicatorColor = Color.Transparent,
      cursorColor = primary
    ),
    modifier = Modifier
      .fillMaxWidth()
      .clip(captionShape)
      .border(0.85.dp, pillBorderBrush, captionShape)
  )
}

@Composable
private fun TemporaryUploadProgressBlock(
  progressState: State<Int>,
  statusState: State<String>
) {
  val primary = MaterialTheme.colors.primary
  val uploadProgress = progressState.value
  val uploadStatus = statusState.value
  Column(
    modifier = Modifier.fillMaxWidth(),
    horizontalAlignment = Alignment.CenterHorizontally
  ) {
    ExpressiveWavyRecordingBar(
      isActive = true,
      progress = (uploadProgress.toFloat() / 100f).coerceIn(0.06f, 1f),
      color = primary,
      trackColor = primary.copy(alpha = 0.24f),
      wavelength = 22.dp,
      amplitude = 3.5.dp,
      strokeWidth = 3.4.dp
    )
    Spacer(Modifier.height(10.dp))
    Text(
      text = "$uploadStatus ($uploadProgress%)",
      fontSize = 13.5.sp,
      fontWeight = FontWeight.Bold,
      color = primary
    )
  }
}

@Composable
private fun PrivateShareRecipientsSummaryBar(
  selectedContactIds: Set<Long>,
  enabled: Boolean,
  glassTrackBg: Color,
  pillBorderBrush: Brush,
  onClick: () -> Unit
) {
  val primary = MaterialTheme.colors.primary
  val isLight = MaterialTheme.colors.isLight
  val chats = chatModel.chats.value
  val activeRhId = chatModel.remoteHostId()
  val selectedNames = remember(chats, activeRhId, selectedContactIds) {
    if (selectedContactIds.isEmpty()) emptyList()
    else chats
      .mapNotNull { isEligibleTemporaryContentDirectChat(it, activeRhId) }
      .filter { it.contactId in selectedContactIds }
      .distinctBy { it.contactId }
      .map { it.displayName }
      .sortedBy { it.lowercase() }
  }
  val editRecipientsInteraction = remember { MutableInteractionSource() }
  val recipientsShape = remember { RoundedCornerShape(16.dp) }

  Row(
    modifier = Modifier
      .fillMaxWidth()
      .padding(top = 8.dp)
      .expressivePress(editRecipientsInteraction, targetScale = 0.97f)
      .clip(recipientsShape)
      .background(
        if (selectedNames.isNotEmpty()) primary.copy(alpha = if (isLight) 0.14f else 0.22f)
        else glassTrackBg
      )
      .border(0.8.dp, pillBorderBrush, recipientsShape)
      .clickable(
        interactionSource = editRecipientsInteraction,
        indication = LocalIndication.current,
        enabled = enabled,
        onClick = onClick
      )
      .padding(horizontal = 12.dp, vertical = 10.dp),
    verticalAlignment = Alignment.CenterVertically,
    horizontalArrangement = Arrangement.SpaceBetween
  ) {
    Row(
      modifier = Modifier.weight(1f),
      verticalAlignment = Alignment.CenterVertically,
      horizontalArrangement = Arrangement.spacedBy(8.dp)
    ) {
      Icon(
        painter = rememberVectorPainter(Icons.Default.Lock),
        contentDescription = null,
        tint = primary,
        modifier = Modifier.size(16.dp)
      )
      Text(
        text = when {
          selectedNames.isEmpty() -> "Tap to choose contacts..."
          selectedNames.size <= 2 -> "Selected: ${selectedNames.joinToString(", ")}"
          else -> "Selected: ${selectedNames.take(2).joinToString(", ")} +${selectedNames.size - 2}"
        },
        fontSize = 12.5.sp,
        fontWeight = FontWeight.SemiBold,
        color = if (selectedNames.isEmpty()) MaterialTheme.colors.onSurface.copy(alpha = 0.70f) else primary,
        maxLines = 1,
        overflow = TextOverflow.Ellipsis
      )
    }
    Text(
      text = if (selectedNames.isEmpty()) "Choose" else "Edit (${selectedNames.size})",
      fontSize = 11.5.sp,
      fontWeight = FontWeight.Bold,
      color = primary
    )
  }
}

@Composable
private fun PrivateShareContactsPickerContent(
  selectedContactIds: Set<Long>,
  glassTrackBg: Color,
  pillBorderBrush: Brush,
  onToggleContact: (Long) -> Unit,
  onDone: () -> Unit
) {
  val primary = MaterialTheme.colors.primary
  val isLight = MaterialTheme.colors.isLight
  val chats = chatModel.chats.value
  val activeRhId = chatModel.remoteHostId()
  val availableContacts = remember(chats, activeRhId) {
    chats
      .mapNotNull { isEligibleTemporaryContentDirectChat(it, activeRhId) }
      .filter { it.active && it.ready && it.sndReady && !it.chatDeleted }
      .distinctBy { it.contactId }
      .sortedBy { it.displayName.lowercase() }
  }
  val pickedBorderBrush = remember(primary) {
    Brush.linearGradient(listOf(primary, Color.White.copy(alpha = 0.5f)))
  }
  val rowShape = remember { RoundedCornerShape(18.dp) }

  Column(modifier = Modifier.fillMaxWidth()) {
    if (availableContacts.isEmpty()) {
      Box(
        modifier = Modifier
          .fillMaxWidth()
          .padding(vertical = 22.dp),
        contentAlignment = Alignment.Center
      ) {
        Text(
          text = "No active SimpleX contacts available",
          fontSize = 13.5.sp,
          color = MaterialTheme.colors.onSurface.copy(alpha = 0.65f)
        )
      }
    } else {
      LazyColumn(
        modifier = Modifier
          .fillMaxWidth()
          .heightIn(max = 280.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp)
      ) {
        items(availableContacts, key = { it.contactId }) { contact ->
          val isPicked = contact.contactId in selectedContactIds
          val rowInteraction = remember { MutableInteractionSource() }
          val initial = contact.displayName.trim().firstOrNull()?.uppercaseChar()?.toString() ?: "?"

          Row(
            modifier = Modifier
              .fillMaxWidth()
              .expressivePress(rowInteraction, targetScale = 0.97f)
              .clip(rowShape)
              .background(
                if (isPicked) primary.copy(alpha = if (isLight) 0.16f else 0.28f)
                else glassTrackBg
              )
              .border(
                width = if (isPicked) 1.dp else 0.75.dp,
                brush = if (isPicked) pickedBorderBrush else pillBorderBrush,
                shape = rowShape
              )
              .clickable(
                interactionSource = rowInteraction,
                indication = LocalIndication.current
              ) {
                RichHaptics.perform(HapticPattern.SELECTION_CHANGE)
                onToggleContact(contact.contactId)
              }
              .padding(horizontal = 12.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically
          ) {
            Box(
              modifier = Modifier
                .size(34.dp)
                .clip(CircleShape)
                .background(primary.copy(alpha = if (isPicked) 0.85f else 0.18f)),
              contentAlignment = Alignment.Center
            ) {
              Text(
                text = initial,
                fontSize = 14.sp,
                fontWeight = FontWeight.Bold,
                color = if (isPicked) MaterialTheme.colors.onPrimary else primary
              )
            }
            Spacer(Modifier.width(12.dp))
            Column(modifier = Modifier.weight(1f)) {
              Text(
                text = contact.displayName,
                fontSize = 14.sp,
                fontWeight = FontWeight.SemiBold,
                color = MaterialTheme.colors.onSurface,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
              )
              if (contact.fullName.isNotBlank() && contact.fullName != contact.displayName) {
                Text(
                  text = contact.fullName,
                  fontSize = 11.5.sp,
                  color = MaterialTheme.colors.onSurface.copy(alpha = 0.60f),
                  maxLines = 1,
                  overflow = TextOverflow.Ellipsis
                )
              }
            }
            Box(
              modifier = Modifier
                .size(24.dp)
                .clip(CircleShape)
                .background(if (isPicked) primary else Color.Transparent)
                .border(
                  width = 1.5.dp,
                  color = if (isPicked) primary else MaterialTheme.colors.onSurface.copy(alpha = 0.35f),
                  shape = CircleShape
                ),
              contentAlignment = Alignment.Center
            ) {
              if (isPicked) {
                Icon(
                  painter = rememberVectorPainter(Icons.Default.Check),
                  contentDescription = null,
                  tint = MaterialTheme.colors.onPrimary,
                  modifier = Modifier.size(15.dp)
                )
              }
            }
          }
        }
      }
    }

    Spacer(Modifier.height(14.dp))

    val doneInteraction = remember { MutableInteractionSource() }
    Box(
      modifier = Modifier
        .fillMaxWidth()
        .expressivePress(doneInteraction, targetScale = 0.96f)
        .clip(CircleShape)
        .background(primary.copy(alpha = 0.92f))
        .clickable(
          interactionSource = doneInteraction,
          indication = LocalIndication.current
        ) {
          RichHaptics.perform(HapticPattern.CLICK)
          onDone()
        }
        .padding(vertical = 11.dp),
      contentAlignment = Alignment.Center
    ) {
      Text(
        text = "Done",
        fontSize = 14.sp,
        fontWeight = FontWeight.Bold,
        color = MaterialTheme.colors.onPrimary
      )
    }
  }
}

@Composable
private fun LiquidDropdownTriggerButton(
  label: String,
  valueText: String,
  enabled: Boolean,
  glassBg: Color,
  borderBrush: Brush,
  modifier: Modifier = Modifier,
  onClick: () -> Unit
) {
  val primary = MaterialTheme.colors.primary
  val interaction = remember { MutableInteractionSource() }
  val shape = remember { RoundedCornerShape(18.dp) }

  Row(
    modifier = modifier
      .expressivePress(interaction, targetScale = 0.95f)
      .clip(shape)
      .background(glassBg)
      .border(0.85.dp, borderBrush, shape)
      .clickable(
        interactionSource = interaction,
        indication = LocalIndication.current,
        enabled = enabled,
        onClick = onClick
      )
      .padding(horizontal = 12.dp, vertical = 9.dp),
    verticalAlignment = Alignment.CenterVertically,
    horizontalArrangement = Arrangement.SpaceBetween
  ) {
    Column(modifier = Modifier.weight(1f)) {
      Text(
        text = label,
        fontSize = 10.sp,
        fontWeight = FontWeight.Medium,
        color = MaterialTheme.colors.onSurface.copy(alpha = 0.62f),
        maxLines = 1
      )
      Text(
        text = valueText,
        fontSize = 13.sp,
        fontWeight = FontWeight.Bold,
        color = primary,
        maxLines = 1,
        overflow = TextOverflow.Ellipsis
      )
    }
    Icon(
      painter = rememberVectorPainter(Icons.Default.KeyboardArrowDown),
      contentDescription = null,
      tint = primary,
      modifier = Modifier.size(18.dp)
    )
  }
}

@Composable
private fun BoxScope.LiquidFloatingSelectionPopup(
  visible: Boolean,
  title: String,
  subtitle: String,
  popupTint: Color,
  blurRadius: Dp,
  borderBrush: Brush,
  hasLiveBackdrop: Boolean,
  onDismiss: () -> Unit,
  content: @Composable () -> Unit
) {
  AnimatedVisibility(
    visible = visible,
    enter = fadeIn(tween(180)) + scaleIn(
      initialScale = 0.88f,
      animationSpec = spring(dampingRatio = 0.78f, stiffness = 420f)
    ),
    exit = fadeOut(tween(140)) + scaleOut(targetScale = 0.90f, animationSpec = tween(140)),
    modifier = Modifier.fillMaxSize()
  ) {
    val popupShape = remember { RoundedCornerShape(28.dp) }
    Box(
      modifier = Modifier
        .fillMaxSize()
        .background(Color.Black.copy(alpha = 0.36f))
        .clickable(
          interactionSource = remember { MutableInteractionSource() },
          indication = null,
          onClick = onDismiss
        ),
      contentAlignment = Alignment.Center
    ) {
      Box(
        modifier = Modifier
          .fillMaxWidth()
          .padding(horizontal = 28.dp)
          .graphicsLayer {
            shadowElevation = 20.dp.toPx()
            shape = popupShape
            clip = false
          }
          .clickable(
            interactionSource = remember { MutableInteractionSource() },
            indication = null,
            onClick = {}
          )
      ) {
        LiquidGlassSurface(
          modifier = Modifier.fillMaxWidth(),
          shape = popupShape,
          cornerRadius = 28.dp,
          blurRadius = blurRadius,
          tintColor = popupTint,
          useBackdrop = hasLiveBackdrop
        ) {
          Column(
            modifier = Modifier
              .fillMaxWidth()
              .border(0.9.dp, borderBrush, popupShape)
              .padding(18.dp)
          ) {
            Row(
              modifier = Modifier.fillMaxWidth(),
              verticalAlignment = Alignment.CenterVertically,
              horizontalArrangement = Arrangement.SpaceBetween
            ) {
              Column(modifier = Modifier.weight(1f)) {
                Text(
                  text = title,
                  fontSize = 16.5.sp,
                  fontWeight = FontWeight.Bold,
                  color = MaterialTheme.colors.onSurface
                )
                Text(
                  text = subtitle,
                  fontSize = 11.5.sp,
                  color = MaterialTheme.colors.onSurface.copy(alpha = 0.65f)
                )
              }
              IconButton(
                onClick = onDismiss,
                modifier = Modifier.size(32.dp)
              ) {
                Icon(
                  painter = rememberVectorPainter(Icons.Default.Close),
                  contentDescription = "Close",
                  tint = MaterialTheme.colors.onSurface.copy(alpha = 0.75f),
                  modifier = Modifier.size(17.dp)
                )
              }
            }
            Spacer(Modifier.height(14.dp))
            content()
          }
        }
      }
    }
  }
}

@Composable
private fun LiquidPopupOptionRow(
  title: String,
  subtitle: String,
  selected: Boolean,
  glassBg: Color,
  borderBrush: Brush,
  onClick: () -> Unit
) {
  val primary = MaterialTheme.colors.primary
  val isLight = MaterialTheme.colors.isLight
  val interaction = remember { MutableInteractionSource() }
  val shape = remember { RoundedCornerShape(18.dp) }
  val selectedBorderBrush = remember(primary) {
    Brush.linearGradient(listOf(primary, Color.White.copy(alpha = 0.45f)))
  }

  Row(
    modifier = Modifier
      .fillMaxWidth()
      .expressivePress(interaction, targetScale = 0.96f)
      .clip(shape)
      .background(
        if (selected) primary.copy(alpha = if (isLight) 0.16f else 0.28f)
        else glassBg
      )
      .border(
        width = if (selected) 1.dp else 0.75.dp,
        brush = if (selected) selectedBorderBrush else borderBrush,
        shape = shape
      )
      .clickable(
        interactionSource = interaction,
        indication = LocalIndication.current,
        onClick = onClick
      )
      .padding(horizontal = 14.dp, vertical = 11.dp),
    verticalAlignment = Alignment.CenterVertically,
    horizontalArrangement = Arrangement.SpaceBetween
  ) {
    Column(modifier = Modifier.weight(1f).padding(end = 10.dp)) {
      Text(
        text = title,
        fontSize = 14.5.sp,
        fontWeight = if (selected) FontWeight.Bold else FontWeight.SemiBold,
        color = if (selected) primary else MaterialTheme.colors.onSurface
      )
      Text(
        text = subtitle,
        fontSize = 11.5.sp,
        color = MaterialTheme.colors.onSurface.copy(alpha = 0.64f)
      )
    }
    if (selected) {
      Box(
        modifier = Modifier
          .size(24.dp)
          .clip(CircleShape)
          .background(primary),
        contentAlignment = Alignment.Center
      ) {
        Icon(
          painter = rememberVectorPainter(Icons.Default.Check),
          contentDescription = null,
          tint = MaterialTheme.colors.onPrimary,
          modifier = Modifier.size(15.dp)
        )
      }
    }
  }
}

@Composable
private fun LiquidChoiceChip(
  text: String,
  selected: Boolean,
  enabled: Boolean,
  glassBg: Color,
  borderBrush: Brush,
  selectedBorderBrush: Brush,
  modifier: Modifier = Modifier,
  onClick: () -> Unit
) {
  val primary = MaterialTheme.colors.primary
  val interactionSource = remember { MutableInteractionSource() }
  val bgColor by animateColorAsState(
    targetValue = if (selected) primary.copy(alpha = 0.88f) else glassBg,
    animationSpec = spring(dampingRatio = 0.85f, stiffness = 450f)
  )
  val textColor by animateColorAsState(
    targetValue = if (selected) MaterialTheme.colors.onPrimary else MaterialTheme.colors.onSurface,
    animationSpec = spring(dampingRatio = 0.85f, stiffness = 450f)
  )

  Box(
    modifier = modifier
      .expressivePress(interactionSource, targetScale = 0.93f)
      .clip(CircleShape)
      .background(bgColor)
      .border(
        width = 0.75.dp,
        brush = if (selected) selectedBorderBrush else borderBrush,
        shape = CircleShape
      )
      .clickable(
        interactionSource = interactionSource,
        indication = LocalIndication.current,
        enabled = enabled,
        onClick = onClick
      ),
    contentAlignment = Alignment.Center
  ) {
    Text(
      text = text,
      fontSize = 11.sp,
      fontWeight = if (selected) FontWeight.Bold else FontWeight.Medium,
      color = textColor,
      textAlign = TextAlign.Center,
      maxLines = 1,
      overflow = TextOverflow.Ellipsis,
      modifier = Modifier.padding(vertical = 8.dp, horizontal = 5.dp)
    )
  }
}

// =====================================================================
// 4. ПОЛНОЭКРАННЫЙ ПРОСМОТРЩИК TEMPORARY CONTENT (LIQUID GLASS + M3 EXPRESSIVE)
// =====================================================================
@Composable
fun TemporaryContentStoryViewer(
  items: List<TemporaryContentItem>,
  initialIndex: Int,
  onDismiss: () -> Unit,
  onDeleteStory: (String) -> Unit = {}
) {
  val liveItems by TemporaryContentManager.items.collectAsState()
  var currentIndex by remember { mutableStateOf(initialIndex.coerceIn(0, items.lastIndex)) }
  val safeIndex = currentIndex.coerceIn(0, (items.size - 1).coerceAtLeast(0))
  val baseItem = items.getOrNull(safeIndex) ?: run {
    onDismiss()
    return
  }
  val currentItem = remember(baseItem, liveItems) {
    liveItems.firstOrNull { it.id == baseItem.id } ?: baseItem
  }

  var showReactionPicker by remember(currentItem.id) { mutableStateOf(false) }
  var showFullEmojiPicker by remember(currentItem.id) { mutableStateOf(false) }
  val recentEmojis by StoryEmojiCatalog.recent.collectAsState()
  val quickBarEmojis = remember(recentEmojis) {
    (recentEmojis + STORY_REACTION_EMOJIS).distinct().take(20)
  }

  val now = System.currentTimeMillis()
  val primary = MaterialTheme.colors.primary
  val storyLiquidTint = remember { Color(0xFF0A141C).copy(alpha = 0.42f) }
  val activeLiquidTint = remember(primary) { primary.copy(alpha = 0.76f) }

  fun onToggleReaction(emoji: String) {
    val added = TemporaryContentManager.toggleLocalReaction(currentItem.id, emoji) ?: return
    if (added) {
      StoryEmojiCatalog.recordRecent(emoji)
    }
    RichHaptics.perform(if (added) HapticPattern.SELECTION_CHANGE else HapticPattern.TICK)
    StorySyncManager.sendStoryReaction(chatModel, currentItem, emoji, added)
  }

  val mySelectedEmojis = remember(currentItem.reactions) {
    currentItem.reactions.filter { it.senderContactId == null }.map { it.emoji }.toSet()
  }

  Dialog(
    onDismissRequest = {
      when {
        showFullEmojiPicker -> showFullEmojiPicker = false
        showReactionPicker -> showReactionPicker = false
        else -> onDismiss()
      }
    },
    properties = DialogProperties(usePlatformDefaultWidth = false)
  ) {
    val storyBackdropState = rememberChatBackdropState()
    CompositionLocalProvider(LocalChatBackdrop provides storyBackdropState) {
      Box(
        modifier = Modifier
          .fillMaxSize()
          .background(Color.Black)
          .pointerInput(safeIndex, items.size, showReactionPicker, showFullEmojiPicker) {
            detectTapGestures { offset ->
              if (showFullEmojiPicker) {
                showFullEmojiPicker = false
                return@detectTapGestures
              }
              if (showReactionPicker) {
                showReactionPicker = false
                return@detectTapGestures
              }
              if (offset.x < size.width * 0.35f) {
                if (safeIndex > 0) {
                  RichHaptics.perform(HapticPattern.TICK)
                  currentIndex = safeIndex - 1
                }
              } else {
                if (safeIndex < items.lastIndex) {
                  RichHaptics.perform(HapticPattern.TICK)
                  currentIndex = safeIndex + 1
                } else {
                  onDismiss()
                }
              }
            }
          }
      ) {
        val isFileReady by produceState(initialValue = false, key1 = currentItem.filePath) {
          value = withContext(Dispatchers.IO) {
            val f = File(currentItem.filePath)
            f.exists() && f.length() > 512L
          }
        }

        Box(Modifier.fillMaxSize().captureChatBackdrop(storyBackdropState)) {
          if (currentItem.mediaType == TemporaryMediaType.VIDEO) {
            val videoPlayer = LocalStoryVideoPlayer.current
            if (isFileReady) {
              if (videoPlayer != null) {
                videoPlayer(currentItem.filePath, Modifier.fillMaxSize())
              } else {
                PlatformStoryMediaView(currentItem.filePath, TemporaryMediaType.VIDEO, Modifier.fillMaxSize())
              }
            } else {
              Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                CircularProgressIndicator(color = Color.White)
              }
            }
          } else {
            val imageViewer = LocalStoryImageViewer.current
            if (isFileReady) {
              if (imageViewer != null) {
                imageViewer(currentItem.filePath, Modifier.fillMaxSize())
              } else {
                PlatformStoryMediaView(currentItem.filePath, TemporaryMediaType.PHOTO, Modifier.fillMaxSize())
              }
            } else {
              Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                CircularProgressIndicator(color = Color.White)
              }
            }
          }
        }

        Box(
          modifier = Modifier
            .fillMaxWidth()
            .height(140.dp)
            .align(Alignment.TopCenter)
            .background(
              Brush.verticalGradient(
                listOf(Color.Black.copy(alpha = 0.48f), Color.Transparent)
              )
            )
        )
        Box(
          modifier = Modifier
            .fillMaxWidth()
            .height(180.dp)
            .align(Alignment.BottomCenter)
            .background(
              Brush.verticalGradient(
                listOf(Color.Transparent, Color.Black.copy(alpha = 0.56f))
              )
            )
        )

        Column(
          modifier = Modifier
            .fillMaxWidth()
            .align(Alignment.TopCenter)
            .statusBarsPadding()
            .padding(top = 14.dp, start = 16.dp, end = 16.dp)
        ) {
          Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            verticalAlignment = Alignment.CenterVertically
          ) {
            items.forEachIndexed { idx, it ->
              if (idx == safeIndex) {
                ExpressiveWavyRecordingBar(
                  modifier = Modifier.weight(1f),
                  isActive = true,
                  progress = it.remainingProgress(now).coerceIn(0.08f, 1f),
                  color = Color.White,
                  trackColor = Color.White.copy(alpha = 0.30f),
                  wavelength = 18.dp,
                  amplitude = 2.0.dp,
                  strokeWidth = 2.6.dp
                )
              } else {
                val filled = idx < safeIndex
                Box(
                  modifier = Modifier
                    .weight(1f)
                    .height(3.2.dp)
                    .clip(CircleShape)
                    .background(if (filled) Color.White else Color.White.copy(alpha = 0.30f))
                )
              }
            }
          }

          Spacer(Modifier.height(12.dp))

          Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
          ) {
            LiquidGlassSurface(
              shape = RoundedCornerShape(percent = 50),
              cornerRadius = 18.dp,
              blurRadius = 5.5.dp,
              tintColor = storyLiquidTint,
              contentColor = Color.White
            ) {
              Row(
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier.padding(horizontal = 12.dp, vertical = 7.dp)
              ) {
                Icon(rememberVectorPainter(Icons.Default.Schedule), null, tint = Color.White, modifier = Modifier.size(16.dp))
                Spacer(Modifier.width(6.dp))
                val authorLabel = currentItem.authorDisplayName ?: "You"
                Text("$authorLabel • ${currentItem.remainingTimeText(now)}", color = Color.White, fontSize = 13.sp, fontWeight = FontWeight.Bold)
              }
            }

            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
              val deleteInteraction = remember { MutableInteractionSource() }
              LiquidGlassSurface(
                modifier = Modifier
                  .size(38.dp)
                  .expressivePress(deleteInteraction, targetScale = 0.88f),
                shape = CircleShape,
                cornerRadius = 19.dp,
                blurRadius = 5.5.dp,
                tintColor = storyLiquidTint,
                contentColor = Color.White,
                contentAlignment = Alignment.Center
              ) {
                IconButton(
                  onClick = {
                    RichHaptics.perform(HapticPattern.TOGGLE_OFF)
                    onDeleteStory(currentItem.id)
                    if (items.size <= 1) onDismiss()
                  },
                  interactionSource = deleteInteraction
                ) {
                  Icon(rememberVectorPainter(Icons.Default.Delete), null, tint = Color(0xFFFF6961), modifier = Modifier.size(18.dp))
                }
              }

              val closeInteraction = remember { MutableInteractionSource() }
              LiquidGlassSurface(
                modifier = Modifier
                  .size(38.dp)
                  .expressivePress(closeInteraction, targetScale = 0.88f),
                shape = CircleShape,
                cornerRadius = 19.dp,
                blurRadius = 5.5.dp,
                tintColor = storyLiquidTint,
                contentColor = Color.White,
                contentAlignment = Alignment.Center
              ) {
                IconButton(
                  onClick = {
                    RichHaptics.perform(HapticPattern.TICK)
                    onDismiss()
                  },
                  interactionSource = closeInteraction
                ) {
                  Icon(rememberVectorPainter(Icons.Default.Close), null, tint = Color.White, modifier = Modifier.size(18.dp))
                }
              }
            }
          }
        }

        Column(
          modifier = Modifier
            .fillMaxWidth()
            .align(Alignment.BottomStart)
            .navigationBarsPadding()
            .padding(start = 16.dp, end = 16.dp, bottom = 20.dp),
          verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
          if (currentItem.caption.isNotBlank()) {
            Box(
              modifier = Modifier.fillMaxWidth(),
              contentAlignment = Alignment.Center
            ) {
              LiquidGlassSurface(
                shape = RoundedCornerShape(18.dp),
                cornerRadius = 18.dp,
                blurRadius = 6.dp,
                tintColor = storyLiquidTint,
                contentColor = Color.White
              ) {
                Text(
                  text = currentItem.caption,
                  color = Color.White,
                  fontSize = 15.sp,
                  textAlign = TextAlign.Center,
                  maxLines = 4,
                  modifier = Modifier.padding(horizontal = 16.dp, vertical = 10.dp)
                )
              }
            }
          }

          if (currentItem.allowReactions) {
            val groupedReactions = remember(currentItem.reactions) {
              currentItem.reactions
                .groupBy { it.emoji }
                .map { (emoji, list) ->
                  Triple(
                    emoji,
                    list.size,
                    list.any { it.senderContactId == null }
                  )
                }
            }

            AnimatedVisibility(
              visible = showReactionPicker && !showFullEmojiPicker,
              enter = fadeIn(tween(180)) + expandVertically(expandFrom = Alignment.Bottom),
              exit = fadeOut(tween(150)) + shrinkVertically(shrinkTowards = Alignment.Bottom)
            ) {
              LiquidGlassSurface(
                shape = RoundedCornerShape(percent = 50),
                cornerRadius = 24.dp,
                blurRadius = 6.5.dp,
                tintColor = Color(0xFF0A141C).copy(alpha = 0.56f),
                contentColor = Color.White,
                modifier = Modifier
                  .pointerInput(Unit) {
                    detectTapGestures { }
                  }
              ) {
                LazyRow(
                  contentPadding = PaddingValues(horizontal = 10.dp, vertical = 6.dp),
                  horizontalArrangement = Arrangement.spacedBy(6.dp),
                  verticalAlignment = Alignment.CenterVertically
                ) {
                  item(key = "open_full_emoji_search") {
                    val searchBtnInteraction = remember { MutableInteractionSource() }
                    Box(
                      modifier = Modifier
                        .size(36.dp)
                        .expressivePress(searchBtnInteraction, targetScale = 0.85f)
                        .clip(CircleShape)
                        .background(primary.copy(alpha = 0.82f))
                        .clickable(
                          interactionSource = searchBtnInteraction,
                          indication = LocalIndication.current
                        ) {
                          RichHaptics.perform(HapticPattern.CLICK)
                          showReactionPicker = false
                          showFullEmojiPicker = true
                        },
                      contentAlignment = Alignment.Center
                    ) {
                      Icon(
                        imageVector = Icons.Default.Search,
                        contentDescription = "Search all emojis",
                        tint = MaterialTheme.colors.onPrimary,
                        modifier = Modifier.size(18.dp)
                      )
                    }
                  }

                  items(quickBarEmojis, key = { it }) { emoji ->
                    val alreadySelected = emoji in mySelectedEmojis
                    val emojiInteraction = remember { MutableInteractionSource() }
                    Box(
                      modifier = Modifier
                        .size(36.dp)
                        .expressivePress(emojiInteraction, targetScale = 0.85f)
                        .clip(CircleShape)
                        .background(
                          if (alreadySelected) primary.copy(alpha = 0.45f) else Color.Transparent
                        )
                        .clickable(
                          interactionSource = emojiInteraction,
                          indication = LocalIndication.current
                        ) {
                          onToggleReaction(emoji)
                          showReactionPicker = false
                        },
                      contentAlignment = Alignment.Center
                    ) {
                      Text(
                        text = emoji,
                        fontSize = 21.sp
                      )
                    }
                  }
                }
              }
            }

            Row(
              modifier = Modifier
                .fillMaxWidth()
                .horizontalScroll(rememberScrollState()),
              horizontalArrangement = Arrangement.spacedBy(8.dp),
              verticalAlignment = Alignment.CenterVertically
            ) {
              val pickerBtnInteraction = remember { MutableInteractionSource() }
              LiquidGlassSurface(
                shape = RoundedCornerShape(percent = 50),
                cornerRadius = 20.dp,
                blurRadius = 5.5.dp,
                tintColor = if (showReactionPicker || showFullEmojiPicker) activeLiquidTint else storyLiquidTint,
                contentColor = if (showReactionPicker || showFullEmojiPicker) MaterialTheme.colors.onPrimary else Color.White,
                modifier = Modifier
                  .expressivePress(pickerBtnInteraction, targetScale = 0.90f)
                  .clickable(
                    interactionSource = pickerBtnInteraction,
                    indication = LocalIndication.current
                  ) {
                    RichHaptics.perform(HapticPattern.CLICK)
                    if (showFullEmojiPicker) {
                      showFullEmojiPicker = false
                    } else {
                      showReactionPicker = !showReactionPicker
                    }
                  }
              ) {
                Row(
                  modifier = Modifier.padding(horizontal = 12.dp, vertical = 7.dp),
                  verticalAlignment = Alignment.CenterVertically,
                  horizontalArrangement = Arrangement.spacedBy(4.dp)
                ) {
                  Text(
                    text = "😊",
                    fontSize = 15.sp
                  )
                  Icon(
                    painter = rememberVectorPainter(
                      if (showReactionPicker || showFullEmojiPicker) Icons.Default.Close else Icons.Default.Add
                    ),
                    contentDescription = "Add reaction",
                    tint = if (showReactionPicker || showFullEmojiPicker) MaterialTheme.colors.onPrimary else Color.White,
                    modifier = Modifier.size(14.dp)
                  )
                }
              }

              groupedReactions.forEach { (emoji, count, isMine) ->
                val textColor = if (isMine) MaterialTheme.colors.onPrimary else Color.White
                val pillInteraction = remember { MutableInteractionSource() }

                LiquidGlassSurface(
                  shape = RoundedCornerShape(percent = 50),
                  cornerRadius = 20.dp,
                  blurRadius = 5.5.dp,
                  tintColor = if (isMine) activeLiquidTint else storyLiquidTint,
                  contentColor = textColor,
                  modifier = Modifier
                    .expressivePress(pillInteraction, targetScale = 0.90f)
                    .clickable(
                      interactionSource = pillInteraction,
                      indication = LocalIndication.current
                    ) { onToggleReaction(emoji) }
                ) {
                  Row(
                    modifier = Modifier.padding(horizontal = 11.dp, vertical = 6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(5.dp)
                  ) {
                    Text(
                      text = emoji,
                      fontSize = 15.sp
                    )
                    Text(
                      text = count.toString(),
                      fontSize = 12.5.sp,
                      fontWeight = FontWeight.Bold,
                      color = textColor
                    )
                  }
                }
              }
            }
          } else if (currentItem.authorContactId == null) {
            LiquidGlassSurface(
              shape = RoundedCornerShape(percent = 50),
              cornerRadius = 18.dp,
              blurRadius = 5.5.dp,
              tintColor = storyLiquidTint,
              contentColor = Color.White
            ) {
              Row(
                modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp)
              ) {
                Icon(
                  painter = rememberVectorPainter(Icons.Default.Lock),
                  contentDescription = null,
                  tint = Color.White.copy(alpha = 0.75f),
                  modifier = Modifier.size(13.dp)
                )
                Text(
                  text = "Reactions restricted",
                  color = Color.White.copy(alpha = 0.85f),
                  fontSize = 12.sp,
                  fontWeight = FontWeight.Medium
                )
              }
            }
          }
        }

        StoryReactionEmojiPickerOverlay(
          visible = showFullEmojiPicker && currentItem.allowReactions,
          selectedEmojis = mySelectedEmojis,
          onEmojiSelected = { emoji -> onToggleReaction(emoji) },
          onDismiss = { showFullEmojiPicker = false }
        )
      }
    }
  }
}

// =====================================================================
// 5. ГЛАВНЫЙ ЭКРАН ВСЕХ ИСТОРИЙ — ОПТИМИЗИРОВАННЫЙ BACKDROP + ASYNC THUMBS
// =====================================================================
@Composable
fun AllStoriesFeedView(close: () -> Unit) {
  val items by TemporaryContentManager.items.collectAsState()
  var showAddDialog by remember { mutableStateOf(false) }
  var addAnchorInWindow by remember { mutableStateOf<Offset?>(null) }
  val rowIconAnchor = remember { AnchorOffsetHolder() }
  val plusBtnAnchor = remember { AnchorOffsetHolder() }
  var nowMillis by remember { mutableStateOf(System.currentTimeMillis()) }
  var viewingStories by remember { mutableStateOf<List<TemporaryContentItem>?>(null) }
  var isReloading by remember { mutableStateOf(false) }
  val scope = rememberCoroutineScope()

  LaunchedEffect(Unit) {
    TemporaryContentManager.reload()
    StorySyncManager.syncAllStoriesNow(chatModel)
    while (true) {
      delay(8_000L)
      if (!showAddDialog) {
        StorySyncManager.syncAllStoriesNow(chatModel)
        nowMillis = System.currentTimeMillis()
      }
    }
  }

  val myStories = remember(items) {
    items.filter { it.authorContactId == null }.sortedBy { it.createdAtMillis }
  }
  val contactStories = remember(items) {
    items.filter { val id = it.authorContactId; id != null && id > 0L }
      .groupBy { it.authorContactId }
      .values.map { list -> list.sortedBy { it.createdAtMillis } }
      .sortedByDescending { it.last().createdAtMillis }
  }

  val isLight = MaterialTheme.colors.isLight
  val primary = MaterialTheme.colors.primary
  val surface = MaterialTheme.colors.surface
  val dynamic = LocalFlexDynamicPalette.current
  val ringAccent = dynamic?.tertiary ?: lerp(primary, Color(0xFFFF6D00), 0.38f)
  val cardBg = remember(isLight, primary, surface, dynamic) {
    if (dynamic != null) {
      if (isLight) dynamic.surfaceContainerLowest else dynamic.surfaceContainer
    } else if (isLight) {
      lerp(Color.White, primary, 0.055f)
    } else {
      lerp(surface, primary, 0.12f)
    }
  }
  val reloadCardBg = remember(cardBg, primary, isLight) {
    lerp(cardBg, primary, if (isLight) 0.10f else 0.18f)
  }
  val activeRingBrush = remember(primary, ringAccent) {
    Brush.linearGradient(listOf(primary, ringAccent))
  }
  val openAddFromAnchor: (Offset?) -> Unit = { anchor ->
    if (myStories.size >= 4) {
      RichHaptics.perform(HapticPattern.WARNING)
      AlertManager.shared.showAlertMsg(
        "Limit reached",
        "You can publish a maximum of 4 Temporary Content items at the same time."
      )
    } else {
      RichHaptics.perform(HapticPattern.CLICK)
      addAnchorInWindow = anchor
      showAddDialog = true
    }
  }

  val feedBackdropState = rememberChatBackdropState()
  LaunchedEffect(showAddDialog, isLight) {
    feedBackdropState.freezeCapture = showAddDialog
    feedBackdropState.invalidateFrozenCapture()
  }

  Box(Modifier.fillMaxSize()) {
    Box(
      Modifier
        .fillMaxSize()
        .captureChatBackdrop(if (showAddDialog) feedBackdropState else null)
        .background(MaterialTheme.colors.background)
    ) {
      ModalView(close = close, cardScreen = true) {
        ColumnWithScrollBar {
          Column(
            modifier = Modifier
              .fillMaxWidth()
              .padding(horizontal = 18.dp, vertical = 14.dp)
          ) {
            Text(
              text = "Temporary Content",
              style = MaterialTheme.typography.h1,
              fontWeight = FontWeight.Bold,
              color = MaterialTheme.colors.onSurface
            )

            Spacer(Modifier.height(10.dp))

            val reloadInteraction = remember { MutableInteractionSource() }
            LiquidSettingsCard(
              modifier = Modifier
                .wrapContentWidth()
                .expressivePress(reloadInteraction, targetScale = 0.93f),
              cornerRadius = 20.dp,
              rimWidth = 6.dp,
              backgroundColor = reloadCardBg
            ) {
              Row(
                modifier = Modifier
                  .clickable(
                    interactionSource = reloadInteraction,
                    indication = LocalIndication.current,
                    enabled = !isReloading
                  ) {
                    isReloading = true
                    RichHaptics.perform(HapticPattern.CLICK)
                    scope.launch {
                      TemporaryContentManager.reload()
                      StorySyncManager.syncAllStoriesNow(chatModel)
                      delay(600L)
                      isReloading = false
                      RichHaptics.perform(HapticPattern.SUCCESS)
                    }
                  }
                  .padding(horizontal = 14.dp, vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically
              ) {
                if (isReloading) {
                  CircularProgressIndicator(
                    color = primary,
                    strokeWidth = 2.dp,
                    modifier = Modifier.size(16.dp)
                  )
                } else {
                  Icon(
                    imageVector = Icons.Default.Refresh,
                    contentDescription = "Reload",
                    tint = primary,
                    modifier = Modifier.size(16.dp)
                  )
                }
                Spacer(Modifier.width(7.dp))
                Text(
                  text = if (isReloading) "Updating..." else "Reload",
                  fontSize = 13.5.sp,
                  fontWeight = FontWeight.SemiBold,
                  color = primary
                )
              }
            }
          }

          val myInteraction = remember { MutableInteractionSource() }
          val myThumb = rememberStoryThumbnail(myStories.lastOrNull()?.filePath)
          LiquidSettingsCard(
            modifier = Modifier
              .fillMaxWidth()
              .padding(horizontal = 16.dp, vertical = 6.dp)
              .expressivePress(myInteraction, targetScale = 0.975f),
            cornerRadius = 26.dp,
            rimWidth = 8.5.dp,
            backgroundColor = cardBg
          ) {
            Row(
              modifier = Modifier
                .fillMaxWidth()
                .clickable(
                  interactionSource = myInteraction,
                  indication = LocalIndication.current
                ) {
                  RichHaptics.perform(HapticPattern.CLICK)
                  if (myStories.isNotEmpty()) {
                    viewingStories = myStories
                  } else {
                    openAddFromAnchor(rowIconAnchor.center)
                  }
                }
                .padding(16.dp),
              verticalAlignment = Alignment.CenterVertically
            ) {
              Box(
                modifier = Modifier
                  .size(58.dp)
                  .onGloballyPositioned { coords ->
                    rowIconAnchor.center = coords.boundsInWindow().center
                  }
                  .clip(CircleShape)
                  .then(
                    if (myStories.isNotEmpty()) {
                      Modifier.border(2.5.dp, activeRingBrush, CircleShape).padding(3.5.dp)
                    } else {
                      Modifier.border(1.5.dp, primary.copy(alpha = 0.35f), CircleShape)
                    }
                  )
                  .clip(CircleShape)
                  .background(if (myStories.isNotEmpty()) Color(0xFF1E1E24) else primary.copy(alpha = 0.14f)),
                contentAlignment = Alignment.Center
              ) {
                if (myThumb != null) {
                  Image(
                    bitmap = myThumb,
                    contentDescription = null,
                    contentScale = ContentScale.Crop,
                    modifier = Modifier.fillMaxSize()
                  )
                } else {
                  Icon(
                    painter = rememberVectorPainter(if (myStories.isNotEmpty()) Icons.Default.PlayArrow else Icons.Default.Add),
                    contentDescription = null,
                    tint = if (myStories.isNotEmpty()) Color.White else primary,
                    modifier = Modifier.size(24.dp)
                  )
                }
              }
              Spacer(Modifier.width(16.dp))
              Column(modifier = Modifier.weight(1f)) {
                Text(
                  text = "My Content",
                  fontSize = 17.sp,
                  fontWeight = FontWeight.Bold,
                  color = MaterialTheme.colors.onSurface
                )
                Spacer(Modifier.height(2.dp))
                Text(
                  text = if (myStories.isNotEmpty()) "${myStories.size} active • Tap to view" else "Tap to add photo or video",
                  fontSize = 13.sp,
                  color = MaterialTheme.colors.onSurface.copy(alpha = 0.65f)
                )
              }
              if (myStories.isNotEmpty()) {
                val plusInteraction = remember { MutableInteractionSource() }
                Box(
                  modifier = Modifier
                    .size(40.dp)
                    .onGloballyPositioned { coords ->
                      plusBtnAnchor.center = coords.boundsInWindow().center
                    }
                    .expressivePress(plusInteraction, targetScale = 0.88f)
                    .clip(CircleShape)
                    .background(primary.copy(alpha = if (isLight) 0.14f else 0.22f))
                    .border(0.75.dp, primary.copy(alpha = 0.30f), CircleShape)
                    .clickable(
                      interactionSource = plusInteraction,
                      indication = LocalIndication.current,
                      onClick = { openAddFromAnchor(plusBtnAnchor.center) }
                    ),
                  contentAlignment = Alignment.Center
                ) {
                  Icon(rememberVectorPainter(Icons.Default.Add), null, tint = primary, modifier = Modifier.size(20.dp))
                }
              }
            }
          }

          Spacer(Modifier.height(14.dp))

          Text(
            text = "RECENT UPDATES",
            fontSize = 12.sp,
            fontWeight = FontWeight.Bold,
            letterSpacing = 1.sp,
            color = primary,
            modifier = Modifier.padding(horizontal = 24.dp, vertical = 8.dp)
          )

          if (contactStories.isEmpty()) {
            LiquidSettingsCard(
              modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 6.dp),
              cornerRadius = 24.dp,
              rimWidth = 8.dp,
              backgroundColor = cardBg
            ) {
              Box(
                modifier = Modifier
                  .fillMaxWidth()
                  .padding(24.dp),
                contentAlignment = Alignment.Center
              ) {
                Text(
                  text = "No updates from contacts yet",
                  color = MaterialTheme.colors.secondary,
                  fontSize = 14.sp
                )
              }
            }
          } else {
            contactStories.forEach { userStories ->
              val authorId = userStories.first().authorContactId
              key(authorId) {
                val authorName = userStories.first().authorDisplayName ?: "Contact"
                val latestStory = userStories.last()
                val thumbBitmap = rememberStoryThumbnail(latestStory.filePath)
                val rowInteraction = remember { MutableInteractionSource() }

                LiquidSettingsCard(
                  modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 5.dp)
                    .expressivePress(rowInteraction, targetScale = 0.975f),
                  cornerRadius = 24.dp,
                  rimWidth = 8.dp,
                  backgroundColor = cardBg
                ) {
                  Row(
                    modifier = Modifier
                      .fillMaxWidth()
                      .clickable(
                        interactionSource = rowInteraction,
                        indication = LocalIndication.current
                      ) {
                        RichHaptics.perform(HapticPattern.CLICK)
                        viewingStories = userStories
                      }
                      .padding(horizontal = 16.dp, vertical = 12.dp),
                    verticalAlignment = Alignment.CenterVertically
                  ) {
                    Box(
                      modifier = Modifier
                        .size(56.dp)
                        .clip(CircleShape)
                        .border(2.5.dp, activeRingBrush, CircleShape)
                        .padding(3.5.dp)
                        .clip(CircleShape)
                        .background(Color(0xFF1E1E24)),
                      contentAlignment = Alignment.Center
                    ) {
                      if (thumbBitmap != null) {
                        Image(
                          bitmap = thumbBitmap,
                          contentDescription = null,
                          contentScale = ContentScale.Crop,
                          modifier = Modifier.fillMaxSize()
                        )
                      } else {
                        Icon(
                          painter = rememberVectorPainter(Icons.Default.Person),
                          contentDescription = null,
                          tint = Color.White.copy(alpha = 0.75f),
                          modifier = Modifier.size(28.dp)
                        )
                      }
                    }
                    Spacer(Modifier.width(14.dp))
                    Column(modifier = Modifier.weight(1f)) {
                      Text(
                        text = authorName,
                        fontSize = 16.5.sp,
                        fontWeight = FontWeight.SemiBold,
                        color = MaterialTheme.colors.onSurface,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                      )
                      Spacer(Modifier.height(2.dp))
                      Text(
                        text = "${userStories.size} active • expires in ${userStories.first().remainingTimeText(nowMillis)}",
                        fontSize = 13.sp,
                        color = MaterialTheme.colors.onSurface.copy(alpha = 0.65f)
                      )
                    }
                    Box(
                      modifier = Modifier
                        .clip(CircleShape)
                        .background(primary.copy(alpha = if (isLight) 0.12f else 0.20f))
                        .padding(horizontal = 10.dp, vertical = 5.dp)
                    ) {
                      Text(
                        text = userStories.first().remainingTimeText(nowMillis),
                        fontSize = 11.5.sp,
                        fontWeight = FontWeight.Bold,
                        fontFamily = FontFamily.Monospace,
                        color = primary
                      )
                    }
                  }
                }
              }
            }
          }

          Spacer(Modifier.navigationBarsPadding().height(90.dp))
        }
      }
    }

    if (showAddDialog) {
      CompositionLocalProvider(LocalChatBackdrop provides feedBackdropState) {
        AddTemporaryContentOverlay(
          anchorInWindow = addAnchorInWindow,
          onDismiss = { showAddDialog = false },
          onPublished = {
            showAddDialog = false
            nowMillis = System.currentTimeMillis()
          }
        )
      }
    }
  }

  viewingStories?.let { storiesToView ->
    TemporaryContentStoryViewer(
      items = storiesToView,
      initialIndex = 0,
      onDismiss = { viewingStories = null },
      onDeleteStory = { idToDelete ->
        val isMyStory = TemporaryContentManager.items.value.find { it.id == idToDelete }?.authorContactId == null
        TemporaryContentManager.removeContent(idToDelete)
        if (isMyStory) {
          scope.launch { StorySyncManager.broadcastStoryDeletion(chatModel, idToDelete) }
        }
      }
    )
  }
}

private suspend fun loadStoryThumbnailSafe(filePath: String): ImageBitmap? {
  return try {
    val thumbFile = File("${filePath}_thumb.jpg")
    val targetFile = if (thumbFile.exists() && thumbFile.length() > 0) thumbFile else File(filePath)
    if (!targetFile.exists() || targetFile.length() == 0L) return null

    if (targetFile.length() in 1..900_000L && !targetFile.name.endsWith(".mp4", ignoreCase = true)) {
      val bytes = targetFile.readBytes()
      val base64Str = java.util.Base64.getEncoder().encodeToString(bytes)
      base64ToBitmap(base64Str)?.let { return it }
    }

    if (targetFile.name.endsWith(".mp4", ignoreCase = true)) {
      getBitmapFromVideo(targetFile.toURI(), withAlertOnException = false).preview
    } else {
      getBitmapFromUri(targetFile.toURI(), withAlertOnException = false)
    }
  } catch (_: Exception) {
    null
  }
}
