package org.example.fireflyvpn.network

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.example.fireflyvpn.AppConfig
import org.example.fireflyvpn.util.NodeCompatibility
import java.io.IOException

/**
 * 内置备用节点目录。优先读取远程更新，失败时回退到 APK 内打包的已测节点，
 * 避免依赖原项目后端导致“节点全部超时”。
 *
 * 节点文件放在 GitHub 仓库的 nodes/ 目录，维护者可用 harvest 工具重新测速后覆盖更新，
 * 客户端每次刷新节点时自动拉取最新版本（带短时内存缓存，失败立即回退本地 asset）。
 */
object PublicNodeCatalog {
    const val SOURCE_AI = "public-ai"
    const val SOURCE_JP = "public-jp"
    const val SOURCE_ASIA = "public-asia"
    const val SOURCE_US = "public-us"
    const val SOURCE_ALL = "public-all"

    private const val REMOTE_TIMEOUT_MS = 8_000L // 串行镜像的总上限
    private const val MIRROR_TIMEOUT_MS = 2_500L
    private const val CACHE_TTL_MS = 5 * 60 * 1000L

    // 热更新内容上限（现网文件最大约 18 KiB / 60 行，留足余量）。
    // 未完成（标注）：节点文件无签名验签——仓库/镜像被攻破时 HTTPS 只能
    // 保证传输完整，无法证明内容来自维护者。需先建公钥基础设施（离线
    // 私钥签名 + 客户端内置公钥 + 轮换策略）才能落地，此处不假装已验签。
    private const val MAX_REMOTE_CHARS = 512 * 1024
    private const val MAX_NODES_PER_GROUP = 1_000
    private const val MAX_LINE_CHARS = 4_096
    private val NODE_LINE_SCHEMES = setOf(
        "vless", "vmess", "trojan", "hysteria2", "hy2", "anytls", "tuic",
        "naive", "naive+https", "wireguard", "ss", "socks", "socks5",
        "socks4", "socks4a", "http", "https"
    )

    private data class GroupSpec(val sourceId: String, val name: String, val assetName: String)

    private val groups = listOf(
        GroupSpec(SOURCE_AI, "节点1 · AI 专线", "ai.txt"),
        GroupSpec(SOURCE_JP, "节点2 · 日本专线", "jp.txt"),
        GroupSpec(SOURCE_ASIA, "节点3 · 亚洲优选", "asia.txt"),
        GroupSpec(SOURCE_US, "节点4 · 欧美线路", "us.txt"),
        GroupSpec(SOURCE_ALL, "节点5 · 全部备用", "all.txt")
    )

    private val remoteBases = listOf(
        "https://raw.githubusercontent.com/zhaofan128/FireflyVPN-Pro/main/nodes",
        "https://cdn.jsdelivr.net/gh/zhaofan128/FireflyVPN-Pro@main/nodes",
        "https://fastly.jsdelivr.net/gh/zhaofan128/FireflyVPN-Pro@main/nodes",
        "https://gcore.jsdelivr.net/gh/zhaofan128/FireflyVPN-Pro@main/nodes"
    )


    private val remoteCache = java.util.concurrent.ConcurrentHashMap<String, Pair<Long, String>>()

    fun isPublicSourceId(sourceId: String?): Boolean = groups.any { it.sourceId == sourceId }

    suspend fun load(
        context: Context,
        parser: SubscriptionParser,
        api: ApiService
    ): List<ParsedFireflySubscriptionGroup> =
        coroutineScope {
            groups.map { spec ->
                async(Dispatchers.IO) {
                    try {
                        loadGroup(context, parser, spec, api)
                    } catch (e: Exception) {
                        null
                    }
                }
            }.awaitAll().filterNotNull()
        }

    suspend fun loadGroup(
        context: Context,
        parser: SubscriptionParser,
        sourceId: String?,
        api: ApiService
    ): ParsedFireflySubscriptionGroup? {
        val spec = groups.firstOrNull { it.sourceId == sourceId } ?: return null
        return try {
            withContext(Dispatchers.IO) { loadGroup(context, parser, spec, api) }
        } catch (e: Exception) {
            null
        }
    }

    private suspend fun loadGroup(
        context: Context,
        parser: SubscriptionParser,
        spec: GroupSpec,
        api: ApiService
    ): ParsedFireflySubscriptionGroup? {
        val remoteNodes = runCatching { fetchRemote(spec.assetName, api) }
            .getOrNull()
            ?.let { runCatching { parseNodes(parser, it) }.getOrNull() }
            .orEmpty()
        // 远程文件可能被清空或格式损坏，此时必须回退到 APK 内置节点，
        // 否则该分组会直接消失，表现为“节点越来越少”。
        val nodes = remoteNodes.ifEmpty {
            runCatching { readAsset(context, spec.assetName) }
                .getOrNull()
                ?.let { runCatching { parseNodes(parser, it) }.getOrNull() }
                .orEmpty()
        }
        if (nodes.isEmpty()) return null
        return ParsedFireflySubscriptionGroup(sourceId = spec.sourceId, name = spec.name, nodes = nodes)
    }

    private fun parseNodes(parser: SubscriptionParser, content: String): List<org.example.fireflyvpn.data.model.Node> {
        require(content.length <= MAX_REMOTE_CHARS) { "公共节点文件过大" }
        val lines = content.lineSequence().map { it.trim() }.filter { it.isNotEmpty() }.toList()
        require(lines.isNotEmpty() && lines.size <= MAX_NODES_PER_GROUP) {
            "公共节点行数异常: ${lines.size}"
        }
        // 格式校验：每行必须是受支持 scheme 的节点链接，拒绝 HTML 错误页/
        // 注入文本等非节点内容整体入库（任一行不合规即整文件不可信）。
        require(lines.all { line ->
            line.length <= MAX_LINE_CHARS &&
                line.substringBefore("://", "").lowercase() in NODE_LINE_SCHEMES
        }) { "公共节点文件格式无效" }
        // 入库前用与连接路径相同的结构校验过滤坏节点（如 Reality+WS），不进列表防闪退
        val nodes = NodeCompatibility.filterStructure(
            parser.parseSubscription(content).distinctBy { it.getRawLinkPlain().trim() }
        ).nodes
        require(nodes.isNotEmpty() && nodes.size <= MAX_NODES_PER_GROUP) {
            "公共节点解析结果异常: ${nodes.size}"
        }
        return nodes
    }

    private suspend fun fetchRemote(assetName: String, api: ApiService): String? {
        val cached = remoteCache[assetName]
        if (cached != null && System.currentTimeMillis() - cached.first < CACHE_TTL_MS) return cached.second
        val content = withTimeoutOrNull(REMOTE_TIMEOUT_MS) {
            raceRemote(assetName, api)
        }
        if (!content.isNullOrBlank()) {
            remoteCache[assetName] = System.currentTimeMillis() to content
        }
        return content
    }

    /**
     * 串行请求镜像，命中即停（原为多镜像并发竞速）。
     *
     * 隐私取舍（标注）：本应用被排除在 Android VPN TUN 之外（见
     * BoxPlatformInterface.addDisallowedApplication），节点热更新无法经隧道
     * 发出，真实 IP 对镜像站可见；经代理优先需把更新流量改走核心内部 SOCKS，
     * 涉及连接状态耦合，暂未落地。先把并发竞速改为串行单请求，减少同一时刻
     * 向多个第三方镜像暴露真实 IP 的面；代价是首个镜像被墙时多等一个超时。
     */
    private suspend fun raceRemote(assetName: String, api: ApiService): String? {
        // assetName 只来自内部 groups 白名单；镜像基址强制 HTTPS。
        require(groups.any { it.assetName == assetName }) { "未知公共节点文件: $assetName" }
        for (base in remoteBases) {
            require(base.startsWith("https://")) { "公共节点镜像必须使用 HTTPS" }
            val content = withTimeoutOrNull(MIRROR_TIMEOUT_MS) {
                runCatching {
                    api.getSubscription("$base/$assetName", AppConfig.HTTP_USER_AGENT)
                }.getOrNull()?.takeIf {
                    it.length <= MAX_REMOTE_CHARS && it.contains("://")
                }
            }
            if (content != null) return content
        }
        return null
    }

    /** 清空远程节点缓存，供恢复刷新时强制拉取最新节点。 */
    fun invalidateCache() {
        remoteCache.clear()
    }

    private fun readAsset(context: Context, assetName: String): String =
        context.assets.open("public_nodes/$assetName")
            .bufferedReader(Charsets.UTF_8)
            .use { it.readText() }
            .also { check(it.length <= MAX_REMOTE_CHARS) { "内置节点文件过大: $assetName" } }
            .ifBlank { throw IOException("内置节点文件为空: $assetName") }
}
