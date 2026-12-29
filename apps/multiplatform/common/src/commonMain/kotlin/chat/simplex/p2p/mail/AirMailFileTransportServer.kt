package chat.simplex.p2p.mail

import kotlinx.serialization.Serializable
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.net.HttpURLConnection
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.Socket
import java.net.URL
import java.net.URLEncoder
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.util.Base64
import java.util.Locale
import java.util.UUID
import javax.net.ssl.HttpsURLConnection
import javax.net.ssl.SNIHostName
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory

@Serializable
enum class AirMailFileTransportMode(val displayName: String) {
  IMAP_CHUNKS("IMAP Drafts (Default)"),
  CLOUD_STORAGE("Cloud Storage (WebDAV)")
}

@Serializable
enum class AirMailCloudStoragePreset(
  val displayName: String,
  val defaultWebdavUrl: String
) {
  YANDEX_DISK("Yandex Disk", "https://webdav.yandex.ru"),
  MAIL_RU_CLOUD("Mail.ru Cloud", "https://webdav.cloud.mail.ru"),
  NEXTCLOUD("Nextcloud / OwnCloud", ""),
  CUSTOM_WEBDAV("Custom Cloud Storage (WebDAV)", "")
}

@Serializable
data class AirMailFileTransportServerConfig(
  val mode: AirMailFileTransportMode = AirMailFileTransportMode.IMAP_CHUNKS,
  val preset: AirMailCloudStoragePreset = AirMailCloudStoragePreset.YANDEX_DISK,
  val webdavUrl: String = "",
  val username: String = "",
  val appPassword: String = "",
  val remoteDir: String = "/simplex_flex_files",
  val autoDeleteOnReceive: Boolean = true,
  val syncConfigWithPeer: Boolean = true
) {
  fun effectiveBaseUrl(): String =
    webdavUrl.trim().ifEmpty { preset.defaultWebdavUrl }.trimEnd('/')

  fun normalizedRemoteDir(): String {
    val segments = sanitizedRemoteDirSegments()
    return if (segments.isEmpty()) "" else "/" + segments.joinToString("/") { AirMailFileTransportServer.encodePathSegment(it) }
  }

  internal fun sanitizedRemoteDirSegments(): List<String> {
    val raw = remoteDir.trim().trim('/')
    if (raw.isEmpty()) return emptyList()
    return raw.split('/')
      .map { it.trim() }
      .filter { seg ->
        seg.isNotEmpty() &&
          seg != "." &&
          seg != ".." &&
          seg.none { ch -> ch == '\r' || ch == '\n' || ch.code < 0x20 || ch.code == 0x7F }
      }
  }

  fun isCloudStorageActive(): Boolean =
    mode == AirMailFileTransportMode.CLOUD_STORAGE &&
      AirMailFileTransportServer.isSafeHttpsUrl(effectiveBaseUrl()) &&
      username.isNotBlank() &&
      appPassword.isNotBlank()
}

/**
 * Transmitted strictly inside an E2EE FLEX Q1 wire frame over IMAP.
 * Contains zero file decryption keys — decryption keys exist ONLY inside the FXQ1 file container.
 */
@Serializable
data class AirMailCloudFilePointer(
  val remoteUrl: String,
  val remoteFileName: String,
  val encryptedSizeBytes: Long,
  val encryptedSha256: String,
  val authUsername: String,
  val authPassword: String,
  val autoDeleteOnReceive: Boolean = true
)

@Serializable
data class AirMailPendingCloudDownload(
  val id: String,
  val sessionId: String,
  val msgId: String,
  val fileDescriptor: AirMailFileDescriptor,
  val pointer: AirMailCloudFilePointer,
  val attempts: Int = 0,
  val createdAtMs: Long = System.currentTimeMillis()
)

object AirMailFileTransportServer {
  const val MAX_CLOUD_FILE_BYTES = 512L * 1024L * 1024L // 512 MiB streaming cap
  private const val CONNECT_TIMEOUT_MS = 15_000
  private const val READ_TIMEOUT_MS = 60_000
  private const val MAX_REDIRECTS = 4

  private val IPV4_LITERAL_REGEX = Regex("^(\\d{1,3})\\.(\\d{1,3})\\.(\\d{1,3})\\.(\\d{1,3})$")

  internal fun encodePathSegment(segment: String): String =
    URLEncoder.encode(segment, "UTF-8").replace("+", "%20")

  /**
   * Defense-in-depth HTTPS-only and anti-SSRF validator enforced on all Cloud Storage URLs & redirects.
   */
  fun isSafeHttpsUrl(rawUrl: String): Boolean {
    val trimmed = rawUrl.trim()
    if (!trimmed.startsWith("https://", ignoreCase = true)) return false
    if (trimmed.contains("..") || trimmed.any { it == '\r' || it == '\n' || it.code < 0x20 }) return false
    val parsed = runCatching { URL(trimmed) }.getOrNull() ?: return false
    if (!parsed.protocol.equals("https", ignoreCase = true)) return false
    if (!parsed.userInfo.isNullOrEmpty()) return false
    val host = parsed.host.trim().lowercase(Locale.US).trim('[', ']')
    if (host.isEmpty()) return false
    if (host == "localhost" || host.endsWith(".localhost") || host.endsWith(".local") || host.endsWith(".internal")) {
      return false
    }
    if (host.contains(':')) {
      if (host == "::1" || host == "::" || host.startsWith("fe80:") || host.startsWith("fc") || host.startsWith("fd")) {
        return false
      }
      return true
    }
    val m = IPV4_LITERAL_REGEX.matchEntire(host)
    if (m != null) {
      val a = m.groupValues[1].toIntOrNull() ?: return false
      val b = m.groupValues[2].toIntOrNull() ?: return false
      val c = m.groupValues[3].toIntOrNull() ?: return false
      val d = m.groupValues[4].toIntOrNull() ?: return false
      if (a !in 0..255 || b !in 0..255 || c !in 0..255 || d !in 0..255) return false
      if (a == 0 || a == 10 || a == 127) return false
      if (a == 169 && b == 254) return false
      if (a == 172 && b in 16..31) return false
      if (a == 192 && b == 168) return false
      if (a == 100 && b in 64..127) return false
    }
    return true
  }

  private fun isSocksReachable(host: String, port: Int): Boolean = runCatching {
    Socket().use { s ->
      s.connect(InetSocketAddress(host, port), 400)
      true
    }
  }.getOrDefault(false)

  private fun resolveProxy(account: AirMailAccountConfig?): Proxy {
    if (account != null && account.useSocksProxy && isSocksReachable(account.socksHost, account.socksPort)) {
      return Proxy(Proxy.Type.SOCKS, InetSocketAddress(account.socksHost, account.socksPort))
    }
    return Proxy.NO_PROXY
  }

  private fun basicAuthHeader(username: String, password: String): String {
    require(!username.contains('\r') && !username.contains('\n') && !password.contains('\r') && !password.contains('\n')) {
      "Invalid control characters in Cloud Storage credentials"
    }
    val raw = "$username:$password".toByteArray(StandardCharsets.UTF_8)
    return "Basic " + Base64.getEncoder().encodeToString(raw)
  }

  /**
   * Hard security barrier: refuses to upload or accept any file not wrapped in a FLEX Q1 (FXQ1)
   * 2-Tier PQE + Double Ratchet container.
   */
  private fun requireStrictFlexQ1Container(file: File) {
    require(AirMailFileCrypto.isFlexQ1Container(file)) {
      "Security block: refusing non-FLEX Q1 (2-Tier PQE + Double Ratchet) file on Cloud Storage"
    }
  }

  /**
   * Verifies Cloud Storage credentials and ensures the drop folder exists.
   */
  fun verifyServer(
    cfg: AirMailFileTransportServerConfig,
    proxyAccount: AirMailAccountConfig? = null
  ): Result<Unit> = runCatching {
    require(cfg.isCloudStorageActive()) {
      "Cloud Storage requires a public HTTPS URL, username, and app password"
    }
    val auth = basicAuthHeader(cfg.username, cfg.appPassword)
    val base = cfg.effectiveBaseUrl()
    val probeCode = sendWebDavMethod(
      urlStr = "$base/",
      method = "PROPFIND",
      authHeader = auth,
      extraHeaders = mapOf("Depth" to "0"),
      proxy = resolveProxy(proxyAccount)
    )
    require(probeCode in listOf(200, 204, 207, 301, 302)) {
      "Cloud Storage auth/probe failed (HTTP $probeCode)"
    }
    ensureDirectoryHierarchy(cfg, proxyAccount)
  }

  /**
   * Streams a FLEX Q1-encrypted file to Cloud Storage via HTTPS PUT under a neutral opaque filename.
   */
  fun uploadFlexQ1File(
    cfg: AirMailFileTransportServerConfig,
    encryptedFlexQ1File: File,
    proxyAccount: AirMailAccountConfig? = null
  ): AirMailCloudFilePointer {
    require(cfg.isCloudStorageActive()) { "Cloud Storage is not active for this chat" }
    requireStrictFlexQ1Container(encryptedFlexQ1File)
    require(encryptedFlexQ1File.length() <= MAX_CLOUD_FILE_BYTES) {
      "File exceeds Cloud Storage limit (${MAX_CLOUD_FILE_BYTES / (1024 * 1024)} MiB)"
    }

    ensureDirectoryHierarchy(cfg, proxyAccount)

    val remoteName = "dat_${UUID.randomUUID().toString().replace("-", "").take(20)}.bin"
    val remoteUrl = "${cfg.effectiveBaseUrl()}${cfg.normalizedRemoteDir()}/$remoteName"
    require(isSafeHttpsUrl(remoteUrl)) { "Refusing unsafe Cloud Storage upload URL" }

    val auth = basicAuthHeader(cfg.username, cfg.appPassword)
    val proxy = resolveProxy(proxyAccount)
    val sha256 = MessageDigest.getInstance("SHA-256")
    val totalLen = encryptedFlexQ1File.length()

    val conn = (URL(remoteUrl).openConnection(proxy) as HttpsURLConnection).apply {
      requestMethod = "PUT"
      doOutput = true
      instanceFollowRedirects = false
      connectTimeout = CONNECT_TIMEOUT_MS
      readTimeout = READ_TIMEOUT_MS
      setRequestProperty("Authorization", auth)
      setRequestProperty("Content-Type", "application/octet-stream")
      setRequestProperty("User-Agent", "WebDAV-Client/1.0")
      setFixedLengthStreamingMode(totalLen)
    }

    try {
      BufferedOutputStream(conn.outputStream, 64 * 1024).use { out ->
        BufferedInputStream(encryptedFlexQ1File.inputStream(), 64 * 1024).use { inp ->
          val buf = ByteArray(64 * 1024)
          while (true) {
            val n = inp.read(buf)
            if (n <= 0) break
            sha256.update(buf, 0, n)
            out.write(buf, 0, n)
          }
        }
        out.flush()
      }

      val code = conn.responseCode
      if (code !in 200..299) {
        val err = runCatching { conn.errorStream?.bufferedReader()?.readText()?.take(160) }.getOrNull().orEmpty()
        error("Cloud Storage PUT failed (HTTP $code): $err")
      }
    } finally {
      conn.disconnect()
    }

    val ctHash = sha256.digest().joinToString("") { "%02x".format(it) }
    return AirMailCloudFilePointer(
      remoteUrl = remoteUrl,
      remoteFileName = remoteName,
      encryptedSizeBytes = totalLen,
      encryptedSha256 = ctHash,
      authUsername = cfg.username,
      authPassword = cfg.appPassword,
      autoDeleteOnReceive = cfg.autoDeleteOnReceive
    )
  }

  /**
   * Streams the encrypted FXQ1 container from Cloud Storage over HTTPS only,
   * validating every redirect target, exact ciphertext size, SHA-256, and FXQ1 header.
   */
  fun downloadFlexQ1File(
    pointer: AirMailCloudFilePointer,
    destFile: File,
    proxyAccount: AirMailAccountConfig? = null
  ): Boolean {
    if (!isSafeHttpsUrl(pointer.remoteUrl)) return false
    destFile.parentFile?.mkdirs()
    val tmp = File(destFile.parentFile, "${destFile.name}.dl")
    val proxy = resolveProxy(proxyAccount)
    val initialHost = runCatching { URL(pointer.remoteUrl).host }.getOrNull().orEmpty()
    val auth = runCatching { basicAuthHeader(pointer.authUsername, pointer.authPassword) }.getOrNull() ?: return false

    var currentUrl = pointer.remoteUrl
    var redirects = 0

    try {
      while (redirects <= MAX_REDIRECTS) {
        if (!isSafeHttpsUrl(currentUrl)) return false
        val target = URL(currentUrl)
        if (!target.protocol.equals("https", ignoreCase = true)) return false

        val sameHost = target.host.equals(initialHost, ignoreCase = true)
        val conn = (target.openConnection(proxy) as HttpsURLConnection).apply {
          requestMethod = "GET"
          instanceFollowRedirects = false
          connectTimeout = CONNECT_TIMEOUT_MS
          readTimeout = READ_TIMEOUT_MS
          if (sameHost && pointer.authUsername.isNotBlank()) {
            setRequestProperty("Authorization", auth)
          }
          setRequestProperty("User-Agent", "WebDAV-Client/1.0")
        }

        try {
          val code = conn.responseCode
          if (code in listOf(301, 302, 303, 307, 308)) {
            val loc = conn.getHeaderField("Location") ?: return false
            val resolved = URL(target, loc).toString()
            if (!isSafeHttpsUrl(resolved)) return false
            currentUrl = resolved
            redirects++
            continue
          }
          if (code !in 200..299) return false

          val md = MessageDigest.getInstance("SHA-256")
          var totalRead = 0L
          BufferedInputStream(conn.inputStream, 64 * 1024).use { inp ->
            BufferedOutputStream(tmp.outputStream(), 64 * 1024).use { out ->
              val buf = ByteArray(64 * 1024)
              while (true) {
                val n = inp.read(buf)
                if (n <= 0) break
                totalRead += n
                if (totalRead > MAX_CLOUD_FILE_BYTES + 16L * 1024L * 1024L) {
                  error("Downloaded file exceeds safety cap")
                }
                md.update(buf, 0, n)
                out.write(buf, 0, n)
              }
              out.flush()
            }
          }

          if (pointer.encryptedSizeBytes > 0L && totalRead != pointer.encryptedSizeBytes) {
            runCatching { tmp.delete() }
            return false
          }
          val actualHash = md.digest().joinToString("") { "%02x".format(it) }
          if (!actualHash.equals(pointer.encryptedSha256, ignoreCase = true)) {
            runCatching { tmp.delete() }
            return false
          }
          requireStrictFlexQ1Container(tmp)

          if (destFile.exists()) destFile.delete()
          if (!tmp.renameTo(destFile)) {
            tmp.copyTo(destFile, overwrite = true)
            tmp.delete()
          }
          return true
        } finally {
          conn.disconnect()
        }
      }
      return false
    } catch (_: Throwable) {
      runCatching { tmp.delete() }
      return false
    }
  }

  /**
   * Immediately deletes the encrypted file from Cloud Storage over HTTPS after User 2 receives it.
   * Treats HTTP 200..299, 404, and 410 as successfully deleted.
   */
  fun deleteRemoteFile(
    remoteUrl: String,
    authUsername: String,
    authPassword: String,
    proxyAccount: AirMailAccountConfig? = null
  ): Boolean {
    if (remoteUrl.isBlank()) return true
    if (!isSafeHttpsUrl(remoteUrl)) return false
    val proxy = resolveProxy(proxyAccount)
    val auth = runCatching { basicAuthHeader(authUsername, authPassword) }.getOrNull() ?: return false
    return runCatching {
      val conn = (URL(remoteUrl).openConnection(proxy) as HttpsURLConnection).apply {
        requestMethod = "DELETE"
        instanceFollowRedirects = false
        connectTimeout = CONNECT_TIMEOUT_MS
        readTimeout = READ_TIMEOUT_MS
        if (authUsername.isNotBlank()) {
          setRequestProperty("Authorization", auth)
        }
        setRequestProperty("User-Agent", "WebDAV-Client/1.0")
      }
      try {
        val code = conn.responseCode
        code in 200..299 || code == 404 || code == 410
      } finally {
        conn.disconnect()
      }
    }.getOrDefault(false)
  }

  fun deleteRemoteFile(
    pointer: AirMailCloudFilePointer,
    proxyAccount: AirMailAccountConfig? = null
  ): Boolean = deleteRemoteFile(
    remoteUrl = pointer.remoteUrl,
    authUsername = pointer.authUsername,
    authPassword = pointer.authPassword,
    proxyAccount = proxyAccount
  )

  private fun ensureDirectoryHierarchy(
    cfg: AirMailFileTransportServerConfig,
    proxyAccount: AirMailAccountConfig?
  ) {
    val segments = cfg.sanitizedRemoteDirSegments()
    if (segments.isEmpty()) return
    val base = cfg.effectiveBaseUrl()
    val auth = basicAuthHeader(cfg.username, cfg.appPassword)
    val proxy = resolveProxy(proxyAccount)

    var accum = ""
    for (segment in segments) {
      accum += "/${encodePathSegment(segment)}"
      val code = sendWebDavMethod(
        urlStr = "$base$accum/",
        method = "MKCOL",
        authHeader = auth,
        extraHeaders = emptyMap(),
        proxy = proxy
      )
      if (code !in listOf(200, 201, 204, 301, 405)) {
        error("Cloud Storage MKCOL failed for $accum (HTTP $code)")
      }
    }
  }

  /**
   * Executes WebDAV control methods (MKCOL, PROPFIND) strictly over TLS with full hostname verification
   * so Android's HttpURLConnection never throws ProtocolException and MITM certificates are rejected.
   */
  private fun sendWebDavMethod(
    urlStr: String,
    method: String,
    authHeader: String,
    extraHeaders: Map<String, String>,
    proxy: Proxy
  ): Int {
    require(isSafeHttpsUrl(urlStr)) { "Refusing non-HTTPS or unsafe WebDAV URL" }
    val url = URL(urlStr)
    val port = if (url.port > 0) url.port else 443
    val path = url.file.ifEmpty { "/" }
    require(!path.any { it == '\r' || it == '\n' || it == ' ' || it.code < 0x20 }) {
      "Unsafe characters in WebDAV request path"
    }
    val hostHeader = if (port == 443) url.host else "${url.host}:$port"

    val rawSock = Socket(proxy)
    rawSock.connect(InetSocketAddress(url.host, port), CONNECT_TIMEOUT_MS)
    rawSock.soTimeout = READ_TIMEOUT_MS

    val factory = SSLSocketFactory.getDefault() as SSLSocketFactory
    val sslSock = (factory.createSocket(rawSock, url.host, port, true) as SSLSocket).apply {
      soTimeout = READ_TIMEOUT_MS
      runCatching {
        val params = sslParameters
        params.serverNames = listOf(SNIHostName(url.host))
        params.endpointIdentificationAlgorithm = "HTTPS"
        sslParameters = params
      }
      startHandshake()
      check(HttpsURLConnection.getDefaultHostnameVerifier().verify(url.host, session)) {
        "TLS hostname verification failed for ${url.host}"
      }
    }

    try {
      val req = buildString {
        append("$method $path HTTP/1.1\r\n")
        append("Host: $hostHeader\r\n")
        append("Authorization: $authHeader\r\n")
        append("User-Agent: WebDAV-Client/1.0\r\n")
        for ((k, v) in extraHeaders) {
          require(!k.contains('\r') && !k.contains('\n') && !v.contains('\r') && !v.contains('\n'))
          append("$k: $v\r\n")
        }
        append("Content-Length: 0\r\n")
        append("Connection: close\r\n\r\n")
      }
      val out = BufferedOutputStream(sslSock.getOutputStream())
      out.write(req.toByteArray(StandardCharsets.UTF_8))
      out.flush()

      val inp = BufferedInputStream(sslSock.getInputStream())
      val statusLine = readAsciiLine(inp) ?: return 0
      return statusLine.split(' ').getOrNull(1)?.toIntOrNull() ?: 0
    } finally {
      runCatching { sslSock.close() }
      runCatching { rawSock.close() }
    }
  }

  private fun readAsciiLine(inp: BufferedInputStream): String? {
    val baos = ByteArrayOutputStream(64)
    while (true) {
      val b = inp.read()
      if (b == -1) return if (baos.size() == 0) null else String(baos.toByteArray(), StandardCharsets.UTF_8)
      if (b == '\n'.code) break
      if (b != '\r'.code) baos.write(b)
    }
    return String(baos.toByteArray(), StandardCharsets.UTF_8)
  }
}
