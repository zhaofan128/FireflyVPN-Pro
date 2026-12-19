package org.example.fireflyvpn

import org.json.JSONArray

/**
 * 网络工具数据类
 */
data class NetworkTool(
    val name: String,
    val url: String,
    val icon: String
)

/**
 * 测速大小选项
 */
data class SpeedTestSize(
    val label: String,
    val bytes: Long
)

data class UnlockPrioritySite(
    val id: String,
    val label: String,
    val keywords: List<String>
)

/**
 * 应用配置常量
 */
object AppConfig {
    const val STARTUP_SPLASH_DURATION_SECONDS = 0 // 启动图倒计时时长，设为0则不启用

    // API 地址由构建环境提供，默认使用保留的示例域名。
    const val API_BASE_URL = BuildConfig.API_BASE_URL
    // 构建未注入 FIREFLY_API_BASE_URL 时是保留示例域名，远程公告/更新
    // 检查必然失败，必须静默跳过，不能每次启动弹“远程配置请求失败”。
    val HAS_REMOTE_BACKEND = !API_BASE_URL.contains("example.invalid", ignoreCase = true)
    const val BOOTSTRAP_URL = "$API_BASE_URL/api/v2/bootstrap"
    const val SUBSCRIPTION_URL = "$API_BASE_URL/api/v2/subscriptions"
    const val USAGE_REPORT_URL = "$API_BASE_URL/api/v2/usage/report"

    // API timeout (milliseconds) for retry-controlled requests
    const val NODE_REQUEST_TIMEOUT_MS = 25000L // 节点请求超时（毫秒）
    
    // Latency Test
    // 免费节点在晚高峰经常抖动，3 秒容易把本来可用的节点误判为超时。
    const val TCPING_TEST_TIMEOUT = 4000L // TCPing 超时（毫秒）
    
    const val URL_TEST_URL = "http://www.gstatic.com/generate_204" // URL Test测试URL
    // 健康探测经隧道出口轮换发出。第三个为国内可达 204 端点（华为
    // connectivitycheck）：出口地区封锁/限速 gstatic、cloudflare 时
    // 仍有可达探测，避免误判节点故障触发反复切换。取舍：国内端点从
    // 境外出口偶发慢/不可达时只占 1/3 轮换，单次失败不触发恢复
    // （连续失败阈值 3、成功清零），不会单独造成误切换。
    val VPN_HEALTH_CHECK_URLS = listOf(
        URL_TEST_URL,
        "https://cp.cloudflare.com/generate_204",
        "https://connectivitycheck.platform.hicloud.com/generate_204"
    )
    const val URL_TEST_TIMEOUT = 5000L // URL Test 超时（毫秒）
    const val URL_TEST_RETRY_COUNT = 2 // URL Test 自动重试次数，仅对503/504或异常生效
    
    
    // Concurrency
    const val TCPING_CONCURRENCY = 16 // TCPing并发数
    const val URL_TEST_CONCURRENCY = 10 // URL Test并发数
    const val AUTO_TEST_UNLOCK_CONCURRENCY = 3 // 主流站解锁测试并发数
    
    // VPN
    const val VPN_MTU = 9000
    const val LAN_PROXY_DEFAULT_PORT = 10809
    const val LAN_PROXY_MIN_PORT = 1024
    const val LAN_PROXY_MAX_PORT = 65535
    const val VPN_DNS_PRIMARY = "8.8.8.8"
    const val VPN_DNS_SECONDARY = "8.8.4.4"
    const val VPN_DNS_CHINA = "223.5.5.5" // 国内 DNS（智能分流模式使用）
    // 节点服务器域名专用解析：AliDNS DoH(443) 按 IP 直连，避免运营商封
    // DoT 的 853 端口时域名节点全超时；证书 SAN 为 dns.alidns.com，
    // 配置中须显式 tls.server_name。仅用于节点域名，不解析普通域名。
    // sing-box 新版 typed DNS 格式拆分字段（旧 address URL + tls 混写会被
    // 新核心拒绝/忽略，表现为连接后立即断开，禁止再拼 legacy address）。
    const val NODE_DOMAIN_DNS_SERVER = "223.5.5.5"
    const val NODE_DOMAIN_DNS_PORT = 443
    const val NODE_DOMAIN_DNS_PATH = "/dns-query"
    const val NODE_DOMAIN_DNS_TLS_SERVER_NAME = "dns.alidns.com"
    const val VPN_HEALTH_CHECK_INTERVAL_MS = 8_000L
    const val VPN_HEALTH_CHECK_INITIAL_DELAY_MS = 6_000L
    const val VPN_HEALTH_CHECK_RETRY_DELAY_MS = 2_000L
    const val VPN_HEALTH_CHECK_FAILURE_THRESHOLD = 3
    const val VPN_HEALTH_CHECK_TIMEOUT_MS = 5_000L
    const val VPN_RECOVERY_COOLDOWN_MS = 60_000L
    const val VPN_FAILED_NODE_COOLDOWN_MS = 180_000L
    const val VPN_AUTO_SWITCH_MIN_INTERVAL_MS = 15_000L
    const val VPN_AUTO_SWITCH_WINDOW_MS = 300_000L
    const val VPN_AUTO_SWITCH_MAX_PER_WINDOW = 3
    const val VPN_CONNECTIVITY_RECOVERY_DEFAULT_ENABLED = true
    const val HYSTERIA2_DEFAULT_BANDWIDTH_MBPS = 50
    const val HYSTERIA2_MIN_BANDWIDTH_MBPS = 20
    const val HYSTERIA2_MAX_BANDWIDTH_MBPS = 10_000
    const val HYSTERIA2_ADAPTIVE_TEST_BYTES = 25_000_000L
    const val HYSTERIA2_ADAPTIVE_SAFETY_RATIO = 0.8f
    val HTTP_USER_AGENT: String
        get() = "FireflyVPN/${org.example.fireflyvpn.BuildConfig.VERSION_NAME}"


    // Notification
    const val NOTIFICATION_CHANNEL_ID = "vpn_service"
    const val NOTIFICATION_ID = 1

    // 节点IP信息
    const val NODE_IP_INFO_URL = "https://my.ippure.com/v1/info"
    const val NODE_IP_INFO_TIMEOUT_MS = 12000L // 单次节点IP信息查询超时（毫秒）
    const val NODE_IP_INFO_RETRY_COUNT = 1 // 节点IP信息自动重试次数，仅对超时、网络异常或服务端临时错误生效

    // Network Toolbox - 网络工具箱
    const val NETWORK_TOOLS_JSON = """
[
  {"name": "出口检测", "url": "https://ippure.com/IP-Outbound-Detect.html", "icon": "outbound"},
  {"name": "IP信息查询", "url": "https://ippure.com", "icon": "ip"},
  {"name": "WebRTC泄漏", "url": "https://ippure.com/Browser-WebRTC-Leak-Detect.html", "icon": "webrtc"},
  {"name": "DNS泄漏", "url": "https://ippure.com/DNS-Leak-Detect.html", "icon": "dns"},
  {"name": "IP检测", "url": "https://ipcheck.ing/#/", "icon": "check"},
  {"name": "高精度IP查询", "url": "https://ping0.cc/", "icon": "precision"},
  {"name": "IP定位", "url": "https://iplark.com/", "icon": "location"},
  {"name": "伪装度查询", "url": "https://whoer.net/zh", "icon": "disguise"},
  {"name": "BGP查询", "url": "https://bgp.tools/", "icon": "bgp"},
  {"name": "速度测试", "url": "https://www.speedtest.net/", "icon": "speed"}
]
"""

    // Speed Test - Cloudflare 网速测试
    const val SPEED_TEST_DOWNLOAD_URL = "https://speed.cloudflare.com/__down"
    const val SPEED_TEST_UPLOAD_URL = "https://speed.cloudflare.com/__up"
    const val AUTO_TEST_BANDWIDTH_DOWNLOAD_TIMEOUT_MS = 25000L // 单次下载带宽测试超时（毫秒），设为0则无限制
    const val AUTO_TEST_BANDWIDTH_UPLOAD_TIMEOUT_MS = 30000L // 单次上传带宽测试超时（毫秒），设为0则无限制
    const val SPEED_TEST_JSON = """
[
  {"label": "1MB", "bytes": 1000000},
  {"label": "10MB", "bytes": 10000000},
  {"label": "25MB", "bytes": 25000000},
  {"label": "50MB", "bytes": 50000000}
]
"""

    /**
     * 解析网络工具箱 JSON 数据
     */
    fun getNetworkTools(): List<NetworkTool> {
        val tools = mutableListOf<NetworkTool>()
        try {
            val jsonArray = JSONArray(NETWORK_TOOLS_JSON)
            for (i in 0 until jsonArray.length()) {
                val obj = jsonArray.getJSONObject(i)
                tools.add(
                    NetworkTool(
                        name = obj.getString("name"),
                        url = obj.getString("url"),
                        icon = obj.getString("icon")
                    )
                )
            }
        } catch (e: Exception) {
            e.printStackTrace()
        }
        return tools
    }

    /**
     * 解析测速大小 JSON 数据
     */
    fun getSpeedTestSizes(): List<SpeedTestSize> {
        val sizes = mutableListOf<SpeedTestSize>()
        try {
            val jsonArray = JSONArray(SPEED_TEST_JSON)
            for (i in 0 until jsonArray.length()) {
                val obj = jsonArray.getJSONObject(i)
                sizes.add(
                    SpeedTestSize(
                        label = obj.getString("label"),
                        bytes = obj.getLong("bytes")
                    )
                )
            }
        } catch (e: Exception) {
            e.printStackTrace()
        }
        return sizes
    }

    // 主流站解锁测试涉及的网站名
    val UNLOCK_PRIORITY_PRESET_SITES: List<UnlockPrioritySite> = listOf(
        UnlockPrioritySite("apple", "Apple", listOf("Apple")),
        UnlockPrioritySite("bing_search", "BingSearch", listOf("BingSearch")),
        UnlockPrioritySite("claude", "Claude", listOf("Claude")),
        UnlockPrioritySite("dazn", "Dazn", listOf("Dazn", "DAZN")),
        UnlockPrioritySite("disney_plus", "Disney+", listOf("Disney+")),
        UnlockPrioritySite("gemini", "Gemini", listOf("Gemini")),
        UnlockPrioritySite("google_search", "GoogleSearch", listOf("GoogleSearch")),
        UnlockPrioritySite("google_play_store", "Google Play Store", listOf("Google Play Store")),
        UnlockPrioritySite("iqiyi", "IQiYi", listOf("IQiYi")),
        UnlockPrioritySite("instagram_audio", "Instagram Licensed Audio", listOf("Instagram Licensed Audio")),
        UnlockPrioritySite("kocowa", "KOCOWA", listOf("KOCOWA")),
        UnlockPrioritySite("meta_ai", "MetaAI", listOf("MetaAI")),
        UnlockPrioritySite("netflix", "Netflix", listOf("Netflix", "Netflix CDN")),
        UnlockPrioritySite("onetrust", "OneTrust", listOf("OneTrust")),
        UnlockPrioritySite("chatgpt", "ChatGPT", listOf("ChatGPT", "OpenAI")),
        UnlockPrioritySite("paramount_plus", "Paramount+", listOf("Paramount+")),
        UnlockPrioritySite("prime_video", "Amazon Prime Video", listOf("Amazon Prime Video", "Prime")),
        UnlockPrioritySite("reddit", "Reddit", listOf("Reddit")),
        UnlockPrioritySite("sony_liv", "SonyLiv", listOf("SonyLiv")),
        UnlockPrioritySite("sora", "Sora", listOf("Sora")),
        UnlockPrioritySite("spotify", "Spotify Registration", listOf("Spotify Registration", "Spotify")),
        UnlockPrioritySite("steam_store", "Steam Store", listOf("Steam Store", "Steam")),
        UnlockPrioritySite("tvbanywhere", "TVBAnywhere+", listOf("TVBAnywhere+", "TVB")),
        UnlockPrioritySite("tiktok", "TikTok", listOf("TikTok")),
        UnlockPrioritySite("viu", "Viu.com", listOf("Viu.com")),
        UnlockPrioritySite("wikipedia_edit", "Wikipedia Editability", listOf("Wikipedia Editability")),
        UnlockPrioritySite("youtube", "YouTube Region", listOf("YouTube Region", "YouTube CDN", "YouTube"))
    )
}
