package chat.simplex.common.platform

import java.io.File

actual suspend fun inspectVideoSpecs(file: File): VideoSourceSpecs? = null

actual suspend fun prepareTemporaryVideoForUpload(
  inputFile: File,
  options: TemporaryVideoExportOptions,
  onProgress: (Int) -> Unit
): File {
  onProgress(100)
  return inputFile
}
