package chat.simplex.common.platform

import android.app.Application
import android.net.Uri
import androidx.activity.compose.LocalActivityResultRegistryOwner
import androidx.activity.compose.ManagedActivityResultLauncher
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.ActivityResultLauncher
import androidx.activity.result.ActivityResultRegistry
import androidx.activity.result.contract.ActivityResultContract
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.Composable
import androidx.compose.runtime.State
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import chat.simplex.common.helpers.toURI
import chat.simplex.common.helpers.toUri
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.*
import java.net.URI
import java.util.UUID

actual val dataDir: File = androidAppContext.dataDir
actual val tmpDir: File = androidAppContext.getDir("temp", Application.MODE_PRIVATE)
actual val filesDir: File = File(dataDir.absolutePath + File.separator + "files")
actual val appFilesDir: File = File(filesDir.absolutePath + File.separator + "app_files")
actual val wallpapersDir: File = File(filesDir.absolutePath + File.separator + "assets" + File.separator + "wallpapers").also { it.mkdirs() }
actual val coreTmpDir: File = File(filesDir.absolutePath + File.separator + "temp_files")
actual val dbAbsolutePrefixPath: String = dataDir.absolutePath + File.separator + "files"
actual val preferencesDir = File(dataDir.absolutePath + File.separator + "shared_prefs")
actual val preferencesTmpDir = File(tmpDir, "prefs_tmp")
  .also { it.deleteRecursively() }

actual val chatDatabaseFileName: String = "files_chat.db"
actual val agentDatabaseFileName: String = "files_agent.db"

actual val databaseExportDir: File = androidAppContext.cacheDir

actual val remoteHostsDir: File = File(tmpDir.absolutePath + File.separator + "remote_hosts")

actual fun desktopOpenDatabaseDir() {}

actual fun desktopOpenDir(dir: File) {}

@Composable
actual fun rememberFileChooserLauncher(
  getContent: Boolean,
  rememberedValue: Any?,
  onResult: (URI?) -> Unit
): FileChooserLauncher {
  val currentOnResult = rememberUpdatedState(onResult)
  val registry = LocalActivityResultRegistryOwner.current?.activityResultRegistry
  val contract: ActivityResultContract<String, Uri?> = remember(getContent) {
    if (getContent) {
      ActivityResultContracts.GetContent()
    } else {
      ActivityResultContracts.CreateDocument("*/*")
    }
  }
  val launcher = rememberLauncherForActivityResult(
    contract = contract,
    onResult = { currentOnResult.value(it?.toURI()) }
  )
  return remember(launcher, registry, contract) {
    FileChooserLauncher(launcher, registry, contract, currentOnResult)
  }
}

@Composable
actual fun rememberFileChooserMultipleLauncher(
  onResult: (List<URI>) -> Unit
): FileChooserMultipleLauncher {
  val currentOnResult = rememberUpdatedState(onResult)
  val registry = LocalActivityResultRegistryOwner.current?.activityResultRegistry
  val contract: ActivityResultContract<String, List<Uri>> = remember {
    ActivityResultContracts.GetMultipleContents()
  }
  val launcher = rememberLauncherForActivityResult(
    contract = contract,
    onResult = { uris -> currentOnResult.value(uris.map { it.toURI() }) }
  )
  return remember(launcher, registry, contract) {
    FileChooserMultipleLauncher(launcher, registry, contract, currentOnResult)
  }
}

actual class FileChooserLauncher actual constructor() {
  private var launcher: ManagedActivityResultLauncher<String, Uri?>? = null
  private var registry: ActivityResultRegistry? = null
  private var contract: ActivityResultContract<String, Uri?>? = null
  private var onResultState: State<(URI?) -> Unit>? = null

  constructor(
    launcher: ManagedActivityResultLauncher<String, Uri?>,
    registry: ActivityResultRegistry? = null,
    contract: ActivityResultContract<String, Uri?>? = null,
    onResultState: State<(URI?) -> Unit>? = null
  ) : this() {
    this.launcher = launcher
    this.registry = registry
    this.contract = contract
    this.onResultState = onResultState
  }

  actual suspend fun launch(input: String) {
    withContext(Dispatchers.Main) {
      val currentLauncher = launcher
      if (currentLauncher != null) {
        try {
          currentLauncher.launch(input)
          return@withContext
        } catch (_: IllegalStateException) {
          // Fallback if the composable left composition before async export finished
        }
      }
      val reg = registry ?: error("ActivityResultRegistry is unavailable")
      val ct = contract ?: error("ActivityResultContract is unavailable")
      val cb = onResultState ?: error("Result callback is unavailable")
      var oneShot: ActivityResultLauncher<String>? = null
      val registered = reg.register(
        "simplex_file_chooser_${UUID.randomUUID()}",
        ct
      ) { uri ->
        runCatching { oneShot?.unregister() }
        cb.value(uri?.toURI())
      }
      oneShot = registered
      registered.launch(input)
    }
  }
}

actual class FileChooserMultipleLauncher actual constructor() {
  private var launcher: ManagedActivityResultLauncher<String, List<Uri>>? = null
  private var registry: ActivityResultRegistry? = null
  private var contract: ActivityResultContract<String, List<Uri>>? = null
  private var onResultState: State<(List<URI>) -> Unit>? = null

  constructor(
    launcher: ManagedActivityResultLauncher<String, List<Uri>>,
    registry: ActivityResultRegistry? = null,
    contract: ActivityResultContract<String, List<Uri>>? = null,
    onResultState: State<(List<URI>) -> Unit>? = null
  ) : this() {
    this.launcher = launcher
    this.registry = registry
    this.contract = contract
    this.onResultState = onResultState
  }

  actual suspend fun launch(input: String) {
    withContext(Dispatchers.Main) {
      val currentLauncher = launcher
      if (currentLauncher != null) {
        try {
          currentLauncher.launch(input)
          return@withContext
        } catch (_: IllegalStateException) {
          // Fallback if the composable left composition before launch
        }
      }
      val reg = registry ?: error("ActivityResultRegistry is unavailable")
      val ct = contract ?: error("ActivityResultContract is unavailable")
      val cb = onResultState ?: error("Result callback is unavailable")
      var oneShot: ActivityResultLauncher<String>? = null
      val registered = reg.register(
        "simplex_file_chooser_multi_${UUID.randomUUID()}",
        ct
      ) { uris ->
        runCatching { oneShot?.unregister() }
        cb.value(uris.map { it.toURI() })
      }
      oneShot = registered
      registered.launch(input)
    }
  }
}

actual fun URI.inputStream(): InputStream? = androidAppContext.contentResolver.openInputStream(toUri())
actual fun URI.outputStream(): OutputStream =
  androidAppContext.contentResolver.openOutputStream(toUri(), "w")
    ?: androidAppContext.contentResolver.openOutputStream(toUri())!!
