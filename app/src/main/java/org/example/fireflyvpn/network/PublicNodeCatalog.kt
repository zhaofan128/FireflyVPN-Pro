package org.example.fireflyvpn.network

import android.content.Context
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.selects.select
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

    private const val REMOTE_TIMEOUT_MS = 4_500L
    private const val CACHE_TTL_MS = 5 * 60 * 1000L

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
            ?.let { parseNodes(parser, it) }
            .orEmpty()
        // 远程文件可能被清空或格式损坏，此时必须回退到 APK 内置节点，
        // 否则该分组会直接消失，表现为“节点越来越少”。
        val nodes = remoteNodes.ifEmpty {
            runCatching { readAsset(context, spec.assetName) }
                .getOrNull()
                ?.let { parseNodes(parser, it) }
                .orEmpty()
        }
        if (nodes.isEmpty()) return null
        return ParsedFireflySubscriptionGroup(sourceId = spec.sourceId, name = spec.name, nodes = nodes)
    }

    private fun parseNodes(parser: SubscriptionParser, content: String) =
        // 入库前用与连接路径相同的结构校验过滤坏节点（如 Reality+WS），不进列表防闪退
        NodeCompatibility.filterStructure(
            parser.parseSubscription(content).distinctBy { it.getRawLinkPlain().trim() }
        ).nodes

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
     * 并发请求多个镜像，谁先返回可用内容就用谁，避免被墙镜像拖慢整体刷新。
     */
    private suspend fun raceRemote(assetName: String, api: ApiService): String? = coroutineScope {
        val pending = remoteBases.map { base ->
            async {
                runCatching {
                    api.getSubscription("$base/$assetName", AppConfig.HTTP_USER_AGENT)
                }.getOrNull()?.takeIf { it.contains("://") }
            }
        }.toMutableList()
        var winner: String? = null
        while (winner == null && pending.isNotEmpty()) {
            val (deferred, content) = select<Pair<Deferred<String?>, String?>> {
                pending.forEach { candidate -> candidate.onAwait { candidate to it } }
            }
            pending.remove(deferred)
            winner = content
        }
        pending.forEach { it.cancel() }
        winner
    }

    /** 清空远程节点缓存，供恢复刷新时强制拉取最新节点。 */
    fun invalidateCache() {
        remoteCache.clear()
    }

    private fun readAsset(context: Context, assetName: String): String =
        context.assets.open("public_nodes/$assetName")
            .bufferedReader(Charsets.UTF_8)
            .use { it.readText() }
            .ifBlank { throw IOException("内置节点文件为空: $assetName") }
}
