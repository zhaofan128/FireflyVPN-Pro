package org.example.fireflyvpn.util

import io.nekohasekai.libbox.Libbox
import kotlinx.coroutines.CancellationException
import org.example.fireflyvpn.data.model.Node

internal data class RejectedNode(val node: Node, val reason: String)
internal data class CompatibleNodes(val nodes: List<Node>, val rejected: List<RejectedNode>)

internal object NodeCompatibility {
    private val configGenerator = SingBoxConfigGenerator()

    fun isOmitted(node: Node): Boolean = configGenerator.isOmittedTransport(node)

    /** 生成节点配置并交给核心校验；只用于单节点连接前的检查。 */
    fun check(node: Node, uploadMbps: Int? = null, downloadMbps: Int? = null): RejectedNode? = try {
        val config = configGenerator.generateTestConfig(node, 10808, uploadMbps, downloadMbps)
        Libbox.checkConfig(config)
        null
    } catch (error: CancellationException) {
        throw error
    } catch (error: Exception) {
        reject(node, error)
    }

    /**
     * 纯 Java 结构校验：只生成配置，不调用原生 checkConfig。
     * 批量测速时使用，避免个别节点的原生校验异常直接把整个进程带走。
     */
    fun checkStructure(node: Node, uploadMbps: Int? = null, downloadMbps: Int? = null): RejectedNode? = try {
        configGenerator.generateTestConfig(node, 10808, uploadMbps, downloadMbps)
        null
    } catch (error: CancellationException) {
        throw error
    } catch (error: Exception) {
        reject(node, error)
    }

    private fun reject(node: Node, error: Exception): RejectedNode {
        val reason = if (error is NodeConfigurationException) error.message.orEmpty()
        else "节点参数不受当前核心支持"
        RuntimeLog.warn("NodeCompatibility", "Skipped node id=${node.id}, type=${node.type}: $reason")
        return RejectedNode(node, reason)
    }

    fun filter(nodes: List<Node>, uploadMbps: Int? = null, downloadMbps: Int? = null): CompatibleNodes =
        filterWith(nodes, uploadMbps, downloadMbps, ::check)

    fun filterStructure(nodes: List<Node>, uploadMbps: Int? = null, downloadMbps: Int? = null): CompatibleNodes =
        filterWith(nodes, uploadMbps, downloadMbps, ::checkStructure)

    private fun filterWith(
        nodes: List<Node>,
        uploadMbps: Int?,
        downloadMbps: Int?,
        checker: (Node, Int?, Int?) -> RejectedNode?
    ): CompatibleNodes {
        val accepted = mutableListOf<Node>()
        val rejected = mutableListOf<RejectedNode>()
        nodes.forEach { node ->
            val failure = checker(node, uploadMbps, downloadMbps)
            if (failure == null) accepted += node else rejected += failure
        }
        return CompatibleNodes(accepted, rejected)
    }
}
