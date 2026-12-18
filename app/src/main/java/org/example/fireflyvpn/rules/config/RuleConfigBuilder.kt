package org.example.fireflyvpn.rules.config

import com.google.gson.JsonArray
import com.google.gson.JsonObject
import org.example.fireflyvpn.data.model.ProxyMode
import org.example.fireflyvpn.rules.data.RuleRegistry
import org.example.fireflyvpn.rules.model.RuleRoutingOptions
import org.example.fireflyvpn.util.RuleManager

object RuleConfigBuilder {
    /**
     * [usableRuleIds] 为磁盘上实际可用的文件规则 ID（RuleManager.usableRuleIds）：
     * 已启用但文件损坏/缺失被跳过的规则集不得出现在声明或引用里，否则核心
     * 加载本地规则集失败会阻断整个 VPN 启动。null 表示不按可用性过滤
     * （单元测试/离线导出等无 Context 场景的旧行为）。
     */
    fun blockingRules(
        options: RuleRoutingOptions,
        usableRuleIds: Set<String>? = null
    ): JsonArray = JsonArray().apply {
        if (options.antiAdEnabled && isUsable(RuleRegistry.ANTI_AD_ID, usableRuleIds)) {
            add(rejectRuleSet(RuleRegistry.ANTI_AD_ID))
        }
        if (options.adRulesEnabled && isUsable(RuleRegistry.AD_RULES_ID, usableRuleIds)) {
            add(rejectRuleSet(RuleRegistry.AD_RULES_ID))
        }
        if (options.blockQuicEnabled) {
            add(JsonObject().apply {
                addProperty("network", "udp")
                addProperty("port", 443)
                addProperty("action", "reject")
            })
        }
    }

    fun declarations(
        proxyMode: ProxyMode,
        options: RuleRoutingOptions,
        usableRuleIds: Set<String>? = null
    ): JsonArray =
        JsonArray().apply {
            activeRuleSetIds(proxyMode, options, usableRuleIds).forEach { ruleId ->
                val managedRule = requireNotNull(RuleRegistry.find(ruleId))
                val fileName = requireNotNull(managedRule.fileName)
                add(JsonObject().apply {
                    addProperty("tag", managedRule.id)
                    addProperty("type", "local")
                    addProperty("format", "binary")
                    addProperty("path", RuleManager.configPath(fileName))
                })
            }
        }

    fun activeRuleSetIds(
        proxyMode: ProxyMode,
        options: RuleRoutingOptions,
        usableRuleIds: Set<String>? = null
    ): List<String> =
        buildList {
            if (proxyMode == ProxyMode.SMART) {
                add(RuleRegistry.GEOSITE_CN_ID)
                add(RuleRegistry.GEOIP_CN_ID)
            }
            if (options.antiAdEnabled) add(RuleRegistry.ANTI_AD_ID)
            if (options.adRulesEnabled) add(RuleRegistry.AD_RULES_ID)
        }.distinct().filter { isUsable(it, usableRuleIds) }

    private fun isUsable(ruleId: String, usableRuleIds: Set<String>?): Boolean =
        usableRuleIds == null || ruleId in usableRuleIds

    private fun rejectRuleSet(ruleId: String): JsonObject = JsonObject().apply {
        add("rule_set", JsonArray().apply { add(ruleId) })
        addProperty("action", "reject")
    }
}
