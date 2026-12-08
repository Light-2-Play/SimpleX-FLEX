package chat.simplex.common.platform

import java.io.File

enum class TemporaryVideoResolution(val shortSidePx: Int, val label: String) {
  HD_720(720, "HD"),
  FHD_1080(1080, "FHD"),
  QHD_1440(1440, "QHD")
}

enum class TemporaryVideoColorMode(val label: String) {
  SDR("SDR"),
  HDR("HDR")
}

data class TemporaryVideoExportOptions(
  val resolution: TemporaryVideoResolution = TemporaryVideoResolution.FHD_1080,
  val colorMode: TemporaryVideoColorMode = TemporaryVideoColorMode.HDR
)

data class VideoSourceSpecs(
  val width: Int,
  val height: Int,
  val isHdr: Boolean,
  val colorTransfer: Int = 0,
  val colorStandard: Int = 0,
  val bitrateBps: Int = 0,
  val mimeType: String = "",
  val rotation: Int = 0
) {
  val shortSidePx: Int get() = minOf(width, height)
  val isPortrait: Boolean get() = height > width
}

expect suspend fun inspectVideoSpecs(file: File): VideoSourceSpecs?

expect suspend fun prepareTemporaryVideoForUpload(
  inputFile: File,
  options: TemporaryVideoExportOptions,
  onProgress: (Int) -> Unit = {}
): File
