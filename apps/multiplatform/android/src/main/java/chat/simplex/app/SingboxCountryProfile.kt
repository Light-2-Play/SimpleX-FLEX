package chat.simplex.common.singbox

enum class SingboxCountry(
  val code: String,
  val displayName: String,
  val flag: String,
  val preferCdnMirrorsFirst: Boolean,
  val maxLatencyMs: Int
) {
  RU("RU", "Russia", "🇷🇺", preferCdnMirrorsFirst = false, maxLatencyMs = 450),
  IR("IR", "Iran", "🇮🇷", preferCdnMirrorsFirst = true, maxLatencyMs = 650),
  CN("CN", "China", "🇨🇳", preferCdnMirrorsFirst = true, maxLatencyMs = 600),
  TR("TR", "Turkey", "🇹🇷", preferCdnMirrorsFirst = false, maxLatencyMs = 500),
  BY("BY", "Belarus", "🇧🇾", preferCdnMirrorsFirst = false, maxLatencyMs = 450),
  TM("TM", "Turkmenistan", "🇹🇲", preferCdnMirrorsFirst = true, maxLatencyMs = 750),
  GLOBAL("ALL", "Global", "🌐", preferCdnMirrorsFirst = false, maxLatencyMs = 500);

  companion object {
    fun fromCode(code: String?): SingboxCountry =
      entries.firstOrNull { it.code.equals(code?.trim(), ignoreCase = true) } ?: RU
  }
}

data class GitHubSubSource(
  val owner: String,
  val repo: String,
  val branch: String,
  val path: String,
  val priorityBonus: Int = 0,
  val tag: String = ""
) {
  /**
   * Returns ordered mirror URLs for fetching the subscription.
   * In China and Iran, raw.githubusercontent.com is often DNS/SNI-blocked,
   * so CDN mirrors (jsDelivr / GitHack) are prioritized first.
   */
  fun mirrorUrls(preferCdnFirst: Boolean): List<String> {
    val raw = "https://raw.githubusercontent.com/$owner/$repo/$branch/$path"
    val jsd = "https://cdn.jsdelivr.net/gh/$owner/$repo@$branch/$path"
    val fastly = "https://fastly.jsdelivr.net/gh/$owner/$repo@$branch/$path"
    val githack = "https://raw.githack.com/$owner/$repo/$branch/$path"
    return if (preferCdnFirst) listOf(jsd, fastly, githack, raw) else listOf(raw, jsd, fastly, githack)
  }
}

object SingboxCountryProfiles {

  // --- RU: Whitelists (CIDR/SNI) + mobile VLESS Reality ---
  private val RU_SOURCES = listOf(
    GitHubSubSource("igareck", "vpn-configs-for-russia", "main", "Vless-Reality-White-Lists-Rus-Mobile.txt", priorityBonus = 45, tag = "RU-WL-Mob"),
    GitHubSubSource("igareck", "vpn-configs-for-russia", "main", "WHITE-CIDR-RU-all.txt", priorityBonus = 40, tag = "RU-CIDR"),
    GitHubSubSource("igareck", "vpn-configs-for-russia", "main", "WHITE-SNI-RU-all.txt", priorityBonus = 38, tag = "RU-SNI"),
    GitHubSubSource("zieng2", "wl", "main", "vless_universal.txt", priorityBonus = 35, tag = "RU-WL"),
    GitHubSubSource("igareck", "vpn-configs-for-russia", "main", "BLACK_VLESS_RUS_mobile.txt", priorityBonus = 25, tag = "RU-Mob"),
    GitHubSubSource("AvenCores", "goida-vpn-configs", "main", "four_file_vpn.txt", priorityBonus = 20, tag = "RU-Pool")
  )

  // --- IR: High-uptime Iranian aggregators (Reality + WS/gRPC TLS) ---
  private val IR_SOURCES = listOf(
    GitHubSubSource("barry-far", "V2ray-Configs", "main", "Splitted-By-Protocol/vless.txt", priorityBonus = 35, tag = "IR-VLESS"),
    GitHubSubSource("yebekhe", "TVC", "main", "subscriptions/xray/normal/mix", priorityBonus = 32, tag = "IR-TVC"),
    GitHubSubSource("hamedcode", "port-based-v2ray-configs", "main", "sub/vless.txt", priorityBonus = 30, tag = "IR-Port"),
    GitHubSubSource("mahdibland", "V2RayAggregator", "master", "sub/sub_merge", priorityBonus = 22, tag = "IR-Agg")
  )

  // --- CN: GFW-resilient nodes (Reality + WS/TLS, Asia-Pacific and US gateways) ---
  private val CN_SOURCES = listOf(
    GitHubSubSource("free-nodes", "v2rayfree", "main", "sub", priorityBonus = 38, tag = "CN-Free"),
    GitHubSubSource("Pawdroid", "Free-servers", "main", "sub", priorityBonus = 34, tag = "CN-Paw"),
    GitHubSubSource("peasoft", "NoMoreWalls", "master", "list.txt", priorityBonus = 30, tag = "CN-NMW"),
    GitHubSubSource("barry-far", "V2ray-Configs", "main", "Splitted-By-Protocol/vless.txt", priorityBonus = 20, tag = "CN-VLESS")
  )

  // --- TR / BY / TM / GLOBAL ---
  private val BY_SOURCES = RU_SOURCES.take(4) + IR_SOURCES.take(1)
  private val TR_SOURCES = listOf(
    GitHubSubSource("igareck", "vpn-configs-for-russia", "main", "BLACK_VLESS_RUS_mobile.txt", priorityBonus = 30, tag = "EU-VLESS"),
    GitHubSubSource("barry-far", "V2ray-Configs", "main", "Splitted-By-Protocol/vless.txt", priorityBonus = 30, tag = "TR-VLESS"),
    GitHubSubSource("yebekhe", "TVC", "main", "subscriptions/xray/normal/mix", priorityBonus = 25, tag = "TR-TVC")
  )
  private val TM_SOURCES = listOf(
    GitHubSubSource("igareck", "vpn-configs-for-russia", "main", "WHITE-SNI-RU-all.txt", priorityBonus = 38, tag = "TM-SNI"),
    GitHubSubSource("zieng2", "wl", "main", "vless_universal.txt", priorityBonus = 35, tag = "TM-WL"),
    GitHubSubSource("barry-far", "V2ray-Configs", "main", "Splitted-By-Protocol/vless.txt", priorityBonus = 30, tag = "TM-VLESS"),
    GitHubSubSource("hamedcode", "port-based-v2ray-configs", "main", "sub/vless.txt", priorityBonus = 28, tag = "TM-Port")
  )
  private val GLOBAL_SOURCES = listOf(
    GitHubSubSource("barry-far", "V2ray-Configs", "main", "Splitted-By-Protocol/vless.txt", priorityBonus = 30, tag = "GL-VLESS"),
    GitHubSubSource("igareck", "vpn-configs-for-russia", "main", "BLACK_VLESS_RUS_mobile.txt", priorityBonus = 30, tag = "GL-Reality"),
    GitHubSubSource("free-nodes", "v2rayfree", "main", "sub", priorityBonus = 25, tag = "GL-Asia"),
    GitHubSubSource("yebekhe", "TVC", "main", "subscriptions/xray/normal/mix", priorityBonus = 25, tag = "GL-TVC")
  )

  fun sourcesFor(country: SingboxCountry): List<GitHubSubSource> = when (country) {
    SingboxCountry.RU -> RU_SOURCES
    SingboxCountry.IR -> IR_SOURCES
    SingboxCountry.CN -> CN_SOURCES
    SingboxCountry.TR -> TR_SOURCES
    SingboxCountry.BY -> BY_SOURCES
    SingboxCountry.TM -> TM_SOURCES
    SingboxCountry.GLOBAL -> GLOBAL_SOURCES
  }

  private val RU_PREFERRED_SNI_HINTS = listOf(
    "yandex", "vk.com", "ozon", "wildberries", "sber", "tbank", "gosuslugi", "mail.ru",
    "max.ru", "avito", "kinopoisk", "rutube", "yahoo", "microsoft", "apple", "samsung", "cloudflare"
  )
  private val EU_REMARK_HINTS = listOf("DE", "NL", "FI", "SE", "EE", "LV", "LT", "PL", "FR", "GB", "CH", "AT", "🇩🇪", "🇳🇱", "🇫🇮", "🇸🇪")
  private val ASIA_REMARK_HINTS = listOf("JP", "SG", "HK", "TW", "KR", "US", "🇯🇵", "🇸🇬", "🇭🇰", "🇹🇼", "🇰🇷", "🇺🇸")
  private val IR_TLS_PORTS = setOf(443, 2053, 2083, 2087, 2096, 8443)

  /**
   * Scores a parsed VLESS key for the target country's censorship profile.
   * Returns Int.MIN_VALUE if the key is unusable and should be discarded before probing.
   */
  fun scoreKeyForCountry(key: ParsedVlessKey, country: SingboxCountry): Int {
    // Discard unencrypted VLESS configs — any DPI blocks them immediately
    if (key.security == "none" || key.security.isBlank()) return Int.MIN_VALUE
    if (key.security == "reality" && key.publicKey.length < 20) return Int.MIN_VALUE

    var score = key.sourceBonus

    // Baseline protocol score
    when (key.security) {
      "reality" -> score += 50
      "tls" -> score += 25
      else -> return Int.MIN_VALUE
    }

    if (key.port == 443) score += 18
    if (key.fingerprint in setOf("chrome", "firefox", "safari", "ios", "android", "randomized", "random")) {
      score += 10
    }
    if (key.allowInsecure) score -= 20

    val sniLow = key.sni.lowercase()
    val remarkUp = key.remark.uppercase()

    when (country) {
      SingboxCountry.RU, SingboxCountry.BY -> {
        if (key.security == "reality") score += 35
        if (key.flow.equals("xtls-rprx-vision", ignoreCase = true)) score += 20
        if (key.transport == "tcp" || key.transport == "grpc" || key.transport == "xhttp") score += 10
        if (RU_PREFERRED_SNI_HINTS.any { sniLow.contains(it) }) score += 18
        if (EU_REMARK_HINTS.any { remarkUp.contains(it) }) score += 12
        // Penalize domestic Russian exit nodes when bypassing RU censorship
        if (country == SingboxCountry.RU && (remarkUp.contains("🇷🇺") || remarkUp.contains("RUSSIA"))) {
          score -= 15
        }
      }

      SingboxCountry.IR -> {
        if (key.security == "reality") score += 30
        if (key.transport == "ws" && key.security == "tls") score += 26
        if (key.transport == "grpc" && key.security == "tls") score += 22
        if (key.port in IR_TLS_PORTS) score += 14
        if (key.fingerprint in setOf("chrome", "firefox", "randomized", "random")) score += 10
      }

      SingboxCountry.CN -> {
        if (key.security == "reality" && key.flow.equals("xtls-rprx-vision", ignoreCase = true)) score += 40
        else if (key.security == "reality") score += 25
        if (key.transport in setOf("ws", "grpc", "xhttp") && key.security == "tls" && key.port == 443) score += 20
        if (key.allowInsecure) score -= 35 // GFW actively flags self-signed / insecure TLS certificates
        if (ASIA_REMARK_HINTS.any { remarkUp.contains(it) }) score += 18
      }

      SingboxCountry.TM -> {
        if (key.security == "reality" && key.port == 443) score += 40
        if (key.transport in setOf("ws", "grpc") && key.port in IR_TLS_PORTS) score += 20
      }

      SingboxCountry.TR, SingboxCountry.GLOBAL -> {
        if (key.security == "reality") score += 25
        if (key.flow.equals("xtls-rprx-vision", ignoreCase = true)) score += 15
        if (EU_REMARK_HINTS.any { remarkUp.contains(it) }) score += 8
      }
    }

    return score
  }
}
