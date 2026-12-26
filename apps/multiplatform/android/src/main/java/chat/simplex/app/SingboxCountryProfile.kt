package chat.simplex.common.singbox

import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import java.net.HttpURLConnection
import java.net.InetSocketAddress
import java.net.Socket
import java.net.URI
import java.net.URL
import java.net.URLDecoder
import java.util.Base64
import java.util.concurrent.atomic.AtomicInteger

data class ParsedVlessKey(
  val rawUri: String,
  val uuid: String,
  val host: String,
  val port: Int,
  val security: String,       // "reality", "tls", "none"
  val transport: String,      // "tcp", "ws", "grpc", "httpupgrade", "xhttp"
  val sni: String,
  val publicKey: String,      // pbk (Reality)
  val shortId: String,        // sid (Reality)
  val fingerprint: String,    // fp (uTLS)
  val flow: String,           // xtls-rprx-vision
  val wsPath: String,
  val wsHost: String,
  val grpcServiceName: String,
  val allowInsecure: Boolean,
  val remark: String,
  val sourceTag: String,
  val sourceBonus: Int,
  val countryScore: Int = 0,
  val latencyMs: Int = -1
) {
  val dedupKey: String get() = "${host.lowercase()}:$port:${uuid.lowercase()}:$publicKey"
}

data class SingboxParseResult(
  val country: SingboxCountry,
  val totalScraped: Int,
  val totalAlive: Int,
  val keys: List<ParsedVlessKey>,
  val sourcesOk: Int,
  val sourcesTotal: Int
)

object SingboxRegionalVlessParser {

  /**
   * Fetches, filters, and latency-probes the best VLESS keys for the selected country.
   * @param maxCandidatesToProbe number of top DPI-scored keys to TCP-probe (default 120)
   * @param maxReturn maximum number of live keys to return to the UI / Sing-box
   */
  suspend fun fetchBestKeysForCountry(
    country: SingboxCountry,
    maxCandidatesToProbe: Int = 120,
    maxReturn: Int = 25,
    onProgress: (String) -> Unit = {}
  ): SingboxParseResult = withContext(Dispatchers.IO) {
    val sources = SingboxCountryProfiles.sourcesFor(country)
    onProgress("${country.flag} ${country.code}: loading ${sources.size} sources...")

    val sourcesOk = AtomicInteger(0)

    // 1. Download all country sources concurrently with automatic mirror fallback
    val rawPerSource = sources.map { src ->
      async {
        val text = downloadWithMirrors(src, country.preferCdnMirrorsFirst)
        if (!text.isNullOrBlank()) {
          sourcesOk.incrementAndGet()
          extractVlessKeys(text, src.tag, src.priorityBonus)
        } else {
          emptyList()
        }
      }
    }.awaitAll().flatten()

    // 2. Deduplicate and score keys against the target country's DPI profile
    val uniqueScored = LinkedHashMap<String, ParsedVlessKey>(rawPerSource.size)
    for (k in rawPerSource) {
      val score = SingboxCountryProfiles.scoreKeyForCountry(k, country)
      if (score == Int.MIN_VALUE) continue
      val scored = k.copy(countryScore = score)
      val prev = uniqueScored[scored.dedupKey]
      if (prev == null || scored.countryScore > prev.countryScore) {
        uniqueScored[scored.dedupKey] = scored
      }
    }

    val candidates = uniqueScored.values
      .sortedByDescending { it.countryScore }
      .take(maxCandidatesToProbe)

    if (candidates.isEmpty()) {
      return@withContext SingboxParseResult(
        country = country,
        totalScraped = rawPerSource.size,
        totalAlive = 0,
        keys = emptyList(),
        sourcesOk = sourcesOk.get(),
        sourcesTotal = sources.size
      )
    }

    onProgress("${country.flag} ${country.code}: probing ${candidates.size} keys (TCP RTT)...")

    // 3. Parallel TCP probing (capped at 28 concurrent sockets to keep mobile sockets responsive)
    val sem = Semaphore(28)
    val timeoutMs = country.maxLatencyMs.coerceAtLeast(350)
    val probed = candidates.map { key ->
      async {
        sem.withPermit {
          val rtt = measureTcpLatency(key.host, key.port, timeoutMs)
          if (rtt in 1..country.maxLatencyMs) key.copy(latencyMs = rtt) else null
        }
      }
    }.awaitAll().filterNotNull()

    // 4. Final ranking balancing DPI resilience score and measured latency
    val best = probed
      .sortedByDescending { key ->
        key.countryScore * 3 - key.latencyMs / 3
      }
      .take(maxReturn)

    onProgress("${country.flag} ${country.code}: found ${best.size} working VLESS keys")

    SingboxParseResult(
      country = country,
      totalScraped = rawPerSource.size,
      totalAlive = probed.size,
      keys = best,
      sourcesOk = sourcesOk.get(),
      sourcesTotal = sources.size
    )
  }

  private fun downloadWithMirrors(source: GitHubSubSource, preferCdnFirst: Boolean): String? {
    for (urlStr in source.mirrorUrls(preferCdnFirst)) {
      val body = runCatching {
        val conn = (URL(urlStr).openConnection() as HttpURLConnection).apply {
          requestMethod = "GET"
          connectTimeout = 5_000
          readTimeout = 7_000
          instanceFollowRedirects = true
          setRequestProperty("User-Agent", "SimpleX-FLEX/3.0 SingboxParser")
        }
        try {
          if (conn.responseCode in 200..299) {
            conn.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
          } else null
        } finally {
          conn.disconnect()
        }
      }.getOrNull()

      if (!body.isNullOrBlank()) return body
    }
    return null
  }

  private fun extractVlessKeys(rawBody: String, sourceTag: String, sourceBonus: Int): List<ParsedVlessKey> {
    val decodedText = maybeDecodeBase64Subscription(rawBody)
    val lines = decodedText.lineSequence()
      .map { it.trim() }
      .filter { it.startsWith("vless://", ignoreCase = true) }

    val out = ArrayList<ParsedVlessKey>()
    for (line in lines) {
      parseSingleVlessUri(line, sourceTag, sourceBonus)?.let { out.add(it) }
    }
    return out
  }

  private fun maybeDecodeBase64Subscription(body: String): String {
    val trimmed = body.trim()
    if (trimmed.contains("vless://", ignoreCase = true)) return trimmed
    val compact = trimmed.replace("\n", "").replace("\r", "").replace(" ", "")
    if (compact.length < 24) return trimmed
    return runCatching {
      val padded = compact + "=".repeat((4 - compact.length % 4) % 4)
      val bytes = if (padded.contains('-') || padded.contains('_')) {
        Base64.getUrlDecoder().decode(padded)
      } else {
        Base64.getDecoder().decode(padded)
      }
      val text = String(bytes, Charsets.UTF_8)
      if (text.contains("://")) text else trimmed
    }.getOrDefault(trimmed)
  }

  fun parseSingleVlessUri(uriStr: String, sourceTag: String = "", sourceBonus: Int = 0): ParsedVlessKey? =
    runCatching {
      val uri = URI(uriStr.trim())
      if (!uri.scheme.equals("vless", ignoreCase = true)) return null
      val uuid = uri.userInfo?.trim()?.takeIf { it.length >= 8 } ?: return null
      val host = uri.host?.trim()?.trim('[', ']')?.takeIf { it.isNotEmpty() } ?: return null
      val port = if (uri.port in 1..65535) uri.port else 443

      val params = parseQueryParams(uri.rawQuery.orEmpty())
      val security = params["security"]?.lowercase().orEmpty().ifBlank { "none" }
      val transport = params["type"]?.lowercase().orEmpty().ifBlank { "tcp" }
      val sni = params["sni"].orEmpty().ifBlank { params["host"].orEmpty() }
      val pbk = params["pbk"].orEmpty()
      val sid = params["sid"].orEmpty()
      val fp = params["fp"]?.lowercase().orEmpty().ifBlank { "chrome" }
      val flow = params["flow"].orEmpty()
      val wsPath = params["path"].orEmpty().ifBlank { "/" }
      val wsHost = params["host"].orEmpty()
      val serviceName = params["serviceName"].orEmpty()
      val allowInsecure = params["allowInsecure"] == "1" || params["insecure"] == "1"
      val remark = uri.rawFragment?.let { safeUrlDecode(it) }.orEmpty()

      ParsedVlessKey(
        rawUri = uriStr.trim(),
        uuid = uuid,
        host = host,
        port = port,
        security = security,
        transport = transport,
        sni = sni,
        publicKey = pbk,
        shortId = sid,
        fingerprint = fp,
        flow = flow,
        wsPath = wsPath,
        wsHost = wsHost,
        grpcServiceName = serviceName,
        allowInsecure = allowInsecure,
        remark = remark,
        sourceTag = sourceTag,
        sourceBonus = sourceBonus
      )
    }.getOrNull()

  private fun parseQueryParams(rawQuery: String): Map<String, String> {
    if (rawQuery.isBlank()) return emptyMap()
    val map = HashMap<String, String>()
    for (pair in rawQuery.split('&')) {
      val idx = pair.indexOf('=')
      if (idx <= 0) continue
      val k = safeUrlDecode(pair.substring(0, idx))
      val v = safeUrlDecode(pair.substring(idx + 1))
      map[k] = v
    }
    return map
  }

  private fun safeUrlDecode(s: String): String =
    runCatching { URLDecoder.decode(s, "UTF-8") }.getOrDefault(s)

  private fun measureTcpLatency(host: String, port: Int, timeoutMs: Int): Int {
    val start = System.currentTimeMillis()
    return runCatching {
      Socket().use { sock ->
        sock.connect(InetSocketAddress(host, port), timeoutMs)
        (System.currentTimeMillis() - start).toInt().coerceAtLeast(1)
      }
    }.getOrDefault(-1)
  }
}
