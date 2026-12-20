package org.example.fireflyvpn.util

import com.google.gson.Gson
import com.google.gson.GsonBuilder
import com.google.gson.JsonArray
import com.google.gson.JsonElement
import com.google.gson.JsonObject
import org.example.fireflyvpn.AppConfig
import org.example.fireflyvpn.data.model.Node
import org.example.fireflyvpn.data.model.NodeType
import org.example.fireflyvpn.data.model.ProxyMode
import org.example.fireflyvpn.data.model.IPv6RoutingMode
import org.example.fireflyvpn.data.model.TunStackMode
import org.example.fireflyvpn.VpnApplication
import org.example.fireflyvpn.rules.config.RuleConfigBuilder
import org.example.fireflyvpn.rules.data.RuleRegistry
import org.example.fireflyvpn.rules.model.RuleRoutingOptions
import android.net.Uri
import android.util.Base64

data class LanProxyConfig(
    val enabled: Boolean = false,
    val port: Int = AppConfig.LAN_PROXY_DEFAULT_PORT,
    val socksPort: Int = AppConfig.LAN_PROXY_DEFAULT_PORT + 1,
    // 局域网代理监听 0.0.0.0，鉴权强制开启、无弱口令默认值：
    // 密码由 SettingsRepository 生成强随机值并加密存储，开启时
    // createLanProxyInbound 会拒绝空/弱密码（fail-closed）。
    val authEnabled: Boolean = true,
    val username: String = "firefly",
    val password: String = ""
) {
    companion object {
        const val MIN_PASSWORD_LENGTH = 12
        fun isStrongPassword(password: String): Boolean =
            password.length >= MIN_PASSWORD_LENGTH && password != "firefly"
    }
}

/**
 * Clash API secret：进程内随机生成（32 字节），同一进程所有核心配置
 * 共用，调用方（LatencyTester/UrlTestManager/健康检查）从这里取
 * Authorization 头。只绑 127.0.0.1 不够——同机其他应用也能连回环，
 * 无 secret 时任何应用都能操纵代理选择/测速。进程重启即轮换。
 */
object ClashApiSecret {
    val value: String by lazy {
        val bytes = ByteArray(32)
        java.security.SecureRandom().nextBytes(bytes)
        bytes.joinToString("") { "%02x".format(it) }
    }

    fun authorizationHeader(): String = "Bearer $value"
}

/**
 * sing-box 配置生成器
 */
class SingBoxConfigGenerator {
    
    private val gson: Gson = GsonBuilder().setPrettyPrinting().create()
    
    /**
     * 生成完整的sing-box配置
     * @param nodes 所有可用节点列表
     * @param selectedNodeId 当前选择的节点ID（如果为null则默认选择auto）
     * @param bypassLan 是否绕过局域网
     * @param ipv6Mode IPv6 路由模式
     */
    fun generateConfig(
        nodes: List<Node>,
        selectedNodeId: String?,
        proxyMode: ProxyMode,
        bypassLan: Boolean = true,
        ipv6Mode: IPv6RoutingMode = IPv6RoutingMode.DISABLED,
        mtu: Int = AppConfig.VPN_MTU,
        lanProxy: LanProxyConfig = LanProxyConfig(),
        internalSocksPort: Int? = null,
        hysteria2UploadMbps: Int = AppConfig.HYSTERIA2_DEFAULT_BANDWIDTH_MBPS,
        hysteria2DownloadMbps: Int = AppConfig.HYSTERIA2_DEFAULT_BANDWIDTH_MBPS,
        tunStackMode: TunStackMode = TunStackMode.GVISOR,
        ruleOptions: RuleRoutingOptions = RuleRoutingOptions(),
        includeExperimental: Boolean = true,
        // 磁盘上实际可用的文件规则 ID（RuleManager.usableRuleIds /
        // ensureRuleSets 的返回值）。null 时生成器自行查询；已启用但损坏
        // 被跳过的规则集一律不声明、不引用，避免核心启动失败。
        usableRuleIds: Set<String>? = null
    ): String {
        // 如果没有节点，生成一个空配置防止崩溃
        if (nodes.isEmpty()) {
            return generateEmptyConfig(tunStackMode)
        }

        val config = JsonObject().apply {
            // 从节点中提取唯一域名（忽略 IP 地址），以防止路由环路/DNS 死锁
            // 提取唯一域名和 IP 地址
            val uniqueServers = nodes.map { node -> validatedNode(node).server }.distinct()
            val nodeIPs = uniqueServers.mapNotNull(NodeConfigurationPolicy::ipCidr)
            val nodeDomains = uniqueServers.filter { NodeConfigurationPolicy.ipCidr(it) == null }
                
            add("log", createLogConfig())
            add("dns", createDnsConfig(proxyMode, nodeDomains, ipv6Mode))
            add("inbounds", createInbounds(ipv6Mode, mtu, lanProxy, internalSocksPort, tunStackMode))
            add(
                "outbounds",
                createOutbounds(nodes, selectedNodeId, hysteria2UploadMbps, hysteria2DownloadMbps)
            )
            add(
                "route",
                createRoute(
                    proxyMode, nodeDomains, nodeIPs, bypassLan, ruleOptions, ipv6Mode,
                    resolveUsableRuleIds(usableRuleIds)
                )
            )
            if (includeExperimental) add("experimental", createExperimental())
        }
        return gson.toJson(config)
    }
    
    private fun generateEmptyConfig(tunStackMode: TunStackMode = TunStackMode.GVISOR): String {
        val config = JsonObject().apply {
            add("log", createLogConfig())
            add(
                "inbounds",
                createInbounds(
                    IPv6RoutingMode.DISABLED,
                    AppConfig.VPN_MTU,
                    LanProxyConfig(),
                    null,
                    tunStackMode
                )
            )
            // Kill switch（配置层）：无节点时绝不直连兜底，TUN 捕获的流量一律阻断，
            // 避免“已连接但实际直连”的静默泄漏。Android 层限制：VPN 被系统回收/
            // 用户关闭时 App 无法阻止流量改走物理网络，真 kill switch 需用户在系统
            // 设置开启“始终开启 VPN + 无 VPN 时阻止连接”，App 内无法强制。
            add("outbounds", JsonArray().apply {
                add(JsonObject().apply {
                    addProperty("type", "block")
                    addProperty("tag", "block")
                })
            })
            add("route", JsonObject().apply {
                addProperty("final", "block")
            })
        }
        return gson.toJson(config)
    }
    
    /**
     * 生成用于延迟测试的配置
     * 仍然支持单节点测试（用于Socket测试无法连接时的回退）
     */
    @JvmOverloads
    fun generateTestConfig(
        node: Node,
        localPort: Int = 10808,
        hysteria2UploadMbps: Int? = null,
        hysteria2DownloadMbps: Int? = null
    ): String {
        val validNode = validatedNode(node)
        val ipRegex = Regex("^((25[0-5]|2[0-4][0-9]|[01]?[0-9][0-9]?)\\.){3}(25[0-5]|2[0-4][0-9]|[01]?[0-9][0-9]?)$")
        val isDomainServer = !validNode.server.matches(ipRegex) && !validNode.server.contains(":")
        val config = JsonObject().apply {
            add("log", JsonObject().apply {
                addProperty("level", "error")
            })
            add("dns", JsonObject().apply {
                add("servers", JsonArray().apply {
                    add(createTlsDnsServer("dns-direct"))
                    add(createNodeDomainDnsServer("dns-local"))
                })
                add("rules", JsonArray().apply {
                    if (isDomainServer) {
                        add(JsonObject().apply {
                            add("domain", JsonArray().apply { add(validNode.server) })
                            addProperty("server", "dns-local")
                        })
                    }
                    add(JsonObject().apply {
                        addProperty("server", "dns-direct")
                    })
                })
            })
            add("inbounds", JsonArray().apply {
                add(JsonObject().apply {
                    addProperty("type", "socks")
                    addProperty("tag", "socks-in")
                    addProperty("listen", "127.0.0.1")
                    addProperty("listen_port", localPort)
                })
            })
            add("outbounds", JsonArray().apply {
                add(createNodeOutbound(validNode, "proxy", hysteria2UploadMbps, hysteria2DownloadMbps))
                add(JsonObject().apply {
                    addProperty("type", "direct")
                    addProperty("tag", "direct")
                })
                add(JsonObject().apply {
                    addProperty("type", "dns")
                    addProperty("tag", "dns-out")
                })
            })
            add("route", JsonObject().apply {
                add("rules", JsonArray().apply {
                    add(JsonObject().apply {
                        addProperty("protocol", "dns")
                        addProperty("outbound", "dns-out")
                    })
                    if (isDomainServer) {
                        add(JsonObject().apply {
                            add("domain", JsonArray().apply { add(validNode.server) })
                            addProperty("outbound", "direct")
                        })
                    }
                })
                addProperty("final", "proxy")
            })
        }
        return gson.toJson(config)
    }
    
    /**
     * 生成用于 URL Test 的轻量配置
     * 包含所有节点 + ClashAPI (无 TUN，不需要 VPN 权限)
     */
    fun generateUrlTestConfig(nodes: List<Node>, clashApiPort: Int = 19090, defaultInterface: String? = null, logFile: String? = null): String {
        val config = JsonObject().apply {
            add("log", JsonObject().apply {
                addProperty("level", "debug")
                if (logFile != null) {
                    addProperty("output", logFile)
                }
            })
            
            // DNS - 必须走 direct 避免通过代理解析代理服务器域名。
            // 标注：本应用被排除在 TUN 外，测速/热更新等自身流量直连、真实 IP
            // 对目标服务可见，无法经隧道（见 PublicNodeCatalog 串行镜像说明）；
            // 此处至少用加密 DNS 保护查询内容。节点服务器域名走 DoH(443)
            // 的 dns-local（运营商封 853 时 DoT 全超时，见
            // createNodeDomainDnsServer）；测速目标等其余域名仍走
            // dns-direct，避免国内解析器返回污染/就近 IP 扭曲测速结果。
            add("dns", JsonObject().apply {
                add("servers", JsonArray().apply {
                    add(createTlsDnsServer("dns-direct"))
                    add(createNodeDomainDnsServer("dns-local"))
                })
                val nodeDomains = nodes
                    .mapNotNull { node -> runCatching { validatedNode(node).server }.getOrNull() }
                    .filter { NodeConfigurationPolicy.ipCidr(it) == null }
                    .distinct()
                if (nodeDomains.isNotEmpty()) {
                    add("rules", JsonArray().apply {
                        add(JsonObject().apply {
                            add("domain", JsonArray().apply { nodeDomains.forEach { add(it) } })
                            addProperty("server", "dns-local")
                        })
                    })
                }
                addProperty("final", "dns-direct")
            })
            
            // Inbound - 仅 HTTP mixed，无 TUN
            add("inbounds", JsonArray().apply {
                add(JsonObject().apply {
                    addProperty("type", "mixed")
                    addProperty("tag", "mixed-in")
                    addProperty("listen", "127.0.0.1")
                    addProperty("listen_port", 17890)
                })
            })
            
            // Outbounds - 所有节点 + urltest 组
            add("outbounds", JsonArray().apply {
                add(JsonObject().apply {
                    addProperty("type", "urltest")
                    addProperty("tag", "auto")
                    val outboundTags = JsonArray()
                    nodes.forEach { outboundTags.add(it.id) }
                    add("outbounds", outboundTags)
                    addProperty("url", AppConfig.URL_TEST_URL)
                    addProperty("interval", "3m")
                    addProperty("tolerance", 50)
                })
                
                nodes.forEach { node ->
                    add(createNodeOutbound(node, node.id))
                }
                
                add(JsonObject().apply {
                    addProperty("type", "direct")
                    addProperty("tag", "direct")
                })
            })
            
            // 路由 - 不设置 auto_detect_interface 和 default_interface
            // Go 的 net.InterfaceByName 在 Android 上无法工作
            // 无 VPN 时系统默认路由会自动走物理网络接口
            add("route", JsonObject().apply {
                addProperty("final", "auto")
            })
            
            // 实验性 - ClashAPI
            add("experimental", JsonObject().apply {
                add("clash_api", JsonObject().apply {
                    addProperty("external_controller", "127.0.0.1:$clashApiPort")
                    addProperty("secret", ClashApiSecret.value)
                })
            })
        }
        return gson.toJson(config)
    }
    
    private fun createLogConfig(): JsonObject {
        return JsonObject().apply {
            addProperty("level", "info")
            addProperty("timestamp", true)
        }
    }
    
    /**
     * 节点服务器域名专用 DNS 服务器（直连、加密）。
     *
     * 隧道建立前节点域名只能直连解析：用 AliDNS DoH(443) 而非 DoT(853)——
     * 移动运营商封 853 时 DoT 全超时、域名节点整组不可用，443 与普通
     * HTTPS 同端口不易被整段封锁。按 IP 连接 + tls.server_name 校验
     * 证书（SAN=dns.alidns.com），不需先解析解析器自身域名。
     * 取舍：sing-box 旧版 DNS 规则首匹配、无服务器失败回退链，无法
     * “DoT 失败再 DoH”，故直接以 DoH 为唯一节点域名解析；SNI
     * (dns.alidns.com) 与解析器可见查询这一最小暴露与原 DoT 相同。
     * 绝不回退底层网络明文 DNS——那会把节点域名明文暴露给运营商；
     * DoH 也被封时应换 IP 节点。普通域名不走此服务器（见各配置
     * final/规则），无普通域名泄漏面扩大。
     */
    private fun createNodeDomainDnsServer(tag: String): JsonObject = JsonObject().apply {
        // 新版 typed 格式：type/server/server_port/path/tls 分开下发。
        // 旧写法 address="https://223.5.5.5/dns-query" 再混 tls 块，
        // 新核心不认，节点域名解析失败表现为连接 1 秒断开。
        addProperty("type", "https")
        addProperty("tag", tag)
        addProperty("server", AppConfig.NODE_DOMAIN_DNS_SERVER)
        addProperty("server_port", AppConfig.NODE_DOMAIN_DNS_PORT)
        addProperty("path", AppConfig.NODE_DOMAIN_DNS_PATH)
        add("tls", JsonObject().apply {
            addProperty("server_name", AppConfig.NODE_DOMAIN_DNS_TLS_SERVER_NAME)
        })
        // 不写 detour：默认即直连。写 detour="direct" 指向空 direct
        // outbound 会被 sing-box 1.13 拒绝（detour to an empty direct
        // outbound makes no sense），核心启动即失败、连接秒断。
    }

    /**
     * DoT 服务器（新版 typed 格式），禁止再用 legacy address="tls://..."。
     * detour=null 表示默认直连：不要写 detour="direct"，空 direct
     * outbound 会被核心拒绝启动（见 createNodeDomainDnsServer）。
     */
    private fun createTlsDnsServer(tag: String, detour: String? = null): JsonObject = JsonObject().apply {
        addProperty("type", "tls")
        addProperty("tag", tag)
        addProperty("server", AppConfig.VPN_DNS_PRIMARY)
        if (detour != null) addProperty("detour", detour)
    }

    /**
     * DoH 服务器（typed 格式，443 端口）。
     * final DNS 改用 DoH 而非 DoT(853)：大量免费/公共节点只放行
     * 80/443 出口，853 被封时隧道能连但所有域名解析超时，表现为
     * “连上、VPN 图标在、上不了外网”（v3.3.0 真机实测）。
     * DoH 同样经 proxy 隧道发出，防泄漏效果不变。
     */
    private fun createHttpsDnsServer(tag: String, detour: String? = null): JsonObject = JsonObject().apply {
        addProperty("type", "https")
        addProperty("tag", tag)
        addProperty("server", AppConfig.VPN_DNS_PRIMARY)
        addProperty("server_port", 443)
        addProperty("path", "/dns-query")
        add("tls", JsonObject().apply {
            addProperty("server_name", "dns.google")
        })
        if (detour != null) addProperty("detour", detour)
    }

    private fun createDnsConfig(proxyMode: ProxyMode, nodeDomains: List<String>, ipv6Mode: IPv6RoutingMode): JsonObject {
        val servers = JsonArray().apply {
            // P0-2 防 DNS 泄漏：final DNS 的 DoT 必须经 proxy 隧道发出，
            // 本地网络/运营商看不到查询域名，解析器看到的是节点出口 IP。
            // 取舍：节点不通时普通域名解析随之失败（fail-closed，不回退直连
            // 泄漏）；节点服务器域名有下方 local 规则单独解析，不依赖隧道，
            // 故不会形成“解析不了节点→连不上隧道”的死锁。节点失效的发现与
            // 切换由健康检查/恢复路径的底层探测负责，配置层优先防泄漏。
            add(createHttpsDnsServer("google", "proxy"))
            // 仅供节点服务器域名解析（见下方规则），普通域名仍走上方
            // 经隧道的 google，不回退本地/明文解析。
            add(createNodeDomainDnsServer("local"))
        }
        
        val rules = JsonArray()
        
        // 1. 通过本地 DNS 解析代理服务器域名（对于基于域名的代理至关重要！）
        if (nodeDomains.isNotEmpty()) {
            rules.add(JsonObject().apply {
                add("domain", JsonArray().apply { nodeDomains.forEach { add(it) } })
                addProperty("server", "local")
            })
        }
        
        // 注意：智能分流的 CN 域名也不再走 local DNS——否则查询域名对本地
        // 解析器全量可见（直连流量本身可见目的地，但不应再额外泄漏全部
        // CN 查询记录）。CN 域名经隧道 DoT 解析，代价是可能拿到非本地
        // CDN 节点；隐私优先，智能分流的直连解释文案已向用户说明。
        
        // 基于 IPv6 模式的 DNS 策略
        val dnsStrategy = when (ipv6Mode) {
            IPv6RoutingMode.ONLY -> "ipv6_only"
            IPv6RoutingMode.PREFER -> "prefer_ipv6"
            IPv6RoutingMode.ENABLED -> "prefer_ipv4"
            // 禁用时用 ipv4_only 而非 prefer_ipv4：不返回 AAAA，避免应用拿到
            // IPv6 地址后绕过隧道直连（prefer 仍会返回 AAAA）。
            IPv6RoutingMode.DISABLED -> "ipv4_only"
        }
        
        return JsonObject().apply {
            add("servers", servers)
            add("rules", rules)
            addProperty("final", "google")
            addProperty("strategy", dnsStrategy)
            // 不同 DNS 服务器的缓存隔离，避免 local 解析结果被 final 复用
            addProperty("independent_cache", true)
        }
    }
    
    private fun createInbounds(
        ipv6Mode: IPv6RoutingMode,
        mtu: Int,
        lanProxy: LanProxyConfig,
        internalSocksPort: Int?,
        tunStackMode: TunStackMode
    ): JsonArray {
        return JsonArray().apply {
            add(JsonObject().apply {
                addProperty("type", "tun")
                addProperty("tag", "tun-in")
                addProperty("interface_name", "tun0")
                // IPv4 地址 (总是添加，否则 DNS 劫持会报错 "need one more IPv4 address")
                addProperty("inet4_address", "172.19.0.1/30")
                
                // IPv6 地址：所有模式都下发，与 Builder 的 ::/0 捕获一致。
                // DISABLED 语义是“捕获后 reject 黑洞防泄漏”（见 route 的
                // ip_version=6 reject + DNS ipv4_only），不是不建 v6 接口；
                // 此前 DISABLED 不下发地址/路由、Builder 却补占位地址加
                // ::/0，两边不一致可致 TUN 建立失败/连接后立即断开。
                // 使用 GUA 地址而非 ULA，防止 Android 认为无 IPv6 互联网连接
                // 必须使用 /126 或更小掩码，因为 system stack 需要至少一个额外的 IPv6 地址用于网关/路由
                addProperty("inet6_address", "2001:db8::1/126")
                addProperty("mtu", mtu)
                addProperty("auto_route", true)
                addProperty("strict_route", true)
                
                // 显式配置路由地址 (sing-box 1.12.x 使用 route_address)
                add("route_address", JsonArray().apply {
                    // IPv4 全局路由 (仅IPv6模式下不添加)
                    if (ipv6Mode != IPv6RoutingMode.ONLY) {
                        add("0.0.0.0/0")
                    }
                    // IPv6 全局路由：所有模式都加（含 DISABLED 的捕获黑洞，
                    // 与 Builder addRoute("::", 0) 严格一致）。
                    add("::/0")
                })
                
                addProperty("stack", tunStackMode.configValue)
                addProperty("sniff", true)
                addProperty("sniff_override_destination", false)
            })

            if (lanProxy.enabled) {
                add(createLanProxyInbound("http", "lan-http-in", lanProxy.port, lanProxy))
                add(createLanProxyInbound("socks", "lan-socks-in", lanProxy.socksPort, lanProxy))
            }

            // 本应用被排除在 Android VPN TUN 之外。提供一个仅监听回环地址的
            // SOCKS 入站，让“当前已连接节点”的测速流量进入同一个 sing-box
            // 实例，从而由核心 TrafficManager 准确统计，且不会暴露到局域网。
            internalSocksPort?.let { port ->
                add(JsonObject().apply {
                    addProperty("type", "socks")
                    addProperty("tag", "internal-socks-in")
                    addProperty("listen", "127.0.0.1")
                    addProperty("listen_port", port)
                })
            }
        }
    }

    private fun createLanProxyInbound(
        type: String,
        tag: String,
        port: Int,
        lanProxy: LanProxyConfig
    ): JsonObject {
        return JsonObject().apply {
            addProperty("type", type)
            addProperty("tag", tag)
            addProperty("listen", "0.0.0.0")
            addProperty(
                "listen_port",
                port.coerceIn(AppConfig.LAN_PROXY_MIN_PORT, AppConfig.LAN_PROXY_MAX_PORT)
            )
            if (type == "http") {
                addProperty("set_system_proxy", false)
            }
            // 鉴权强制：忽略 authEnabled=false 的旧设置，0.0.0.0 入站
            // 绝不无鉴权暴露；密码为空/弱口令时 fail-closed 拒绝生成。
            require(LanProxyConfig.isStrongPassword(lanProxy.password)) {
                "局域网代理密码过弱，请在局域网代理设置中设置至少 " +
                    "${LanProxyConfig.MIN_PASSWORD_LENGTH} 位密码"
            }
            add("users", JsonArray().apply {
                add(JsonObject().apply {
                    addProperty("username", lanProxy.username.ifBlank { "firefly" })
                    addProperty("password", lanProxy.password)
                })
            })
        }
    }

    private fun createOutbounds(
        nodes: List<Node>,
        selectedNodeId: String?,
        hysteria2UploadMbps: Int,
        hysteria2DownloadMbps: Int
    ): JsonArray {
        val outbounds = JsonArray()
        
        // 1. Selector Group (手动选择组)
        val selectorGroup = JsonObject().apply {
            addProperty("type", "selector")
            addProperty("tag", "proxy")
            val outboundTags = JsonArray()
            outboundTags.add("auto") // 添加自动选择组
            nodes.forEach { outboundTags.add(it.id) } // 添加所有节点ID
            add("outbounds", outboundTags)
            
            // 如果只有当前选中的节点ID，且该节点存在，则默认选中它
            // 否则默认选中 auto
            if (selectedNodeId != null && nodes.any { it.id == selectedNodeId }) {
                addProperty("default", selectedNodeId)
            } else {
                addProperty("default", "auto")
            }
        }
        outbounds.add(selectorGroup)
        
        // 2. URLTest Group (自动选择组)
        val urlTestGroup = JsonObject().apply {
            addProperty("type", "urltest")
            addProperty("tag", "auto")
            val outboundTags = JsonArray()
            nodes.forEach { outboundTags.add(it.id) }
            add("outbounds", outboundTags)
            addProperty("url", AppConfig.URL_TEST_URL)
            addProperty("interval", "3m")
            addProperty("tolerance", 50)
            addProperty("interrupt_exist_connections", true)
        }
        outbounds.add(urlTestGroup)
        
        // 3. Individual Node Outbounds (具体节点)
        nodes.forEach { node ->
            outbounds.add(
                createNodeOutbound(node, node.id, hysteria2UploadMbps, hysteria2DownloadMbps)
            )
        }
        
        // 4. Other Outbounds (Direct, Block, DNS)
        outbounds.add(JsonObject().apply {
            addProperty("type", "direct")
            addProperty("tag", "direct")
        })
        
        outbounds.add(JsonObject().apply {
            addProperty("type", "block")
            addProperty("tag", "block")
        })
        
        outbounds.add(JsonObject().apply {
            addProperty("type", "dns")
            addProperty("tag", "dns-out")
        })
        
        return outbounds
    }
    
    /** Structural checks are also used while parsing subscriptions, before any core instance exists. */
    fun validateNode(node: Node) {
        createNodeOutbound(node, "validation")
    }

    fun isOmittedTransport(node: Node): Boolean = runCatching {
        val link = node.getRawLinkPlain()
        val transports = when (node.type) {
            NodeType.VLESS, NodeType.TROJAN -> {
                val uri = Uri.parse(link)
                listOf("type", "network", "transport").map { uri.getQueryParameter(it) }
            }
            NodeType.VMESS -> {
                val config = gson.fromJson(
                    decodeBase64Compat(link.removePrefix("vmess://").substringBefore("#")),
                    JsonObject::class.java
                )
                listOf("net", "network", "transport").map { parseJsonString(config.get(it)) }
            }
            else -> emptyList()
        }
        transports.any { normalizeTransportType(it) == "unsupported" }
    }.getOrDefault(false)

    private fun validatedNode(node: Node): Node = try {
        NodeConfigurationPolicy.requireValidPort(node.port)
        node.copy(server = NodeConfigurationPolicy.normalizeHost(node.server))
    } catch (error: IllegalArgumentException) {
        throw NodeConfigurationException(node.id, error.message ?: "节点地址或端口错误")
    }

    private fun createNodeOutbound(
        node: Node,
        tag: String,
        hysteria2UploadMbps: Int? = null,
        hysteria2DownloadMbps: Int? = null
    ): JsonObject {
        if (isOmittedTransport(node)) throw NodeConfigurationException(node.id, "当前核心不支持 XHTTP/SplitHTTP 节点")
        val validNode = validatedNode(node)
        val outbound = try {
            when (validNode.type) {
                NodeType.VLESS -> createVlessOutbound(validNode)
                NodeType.VMESS -> createVmessOutbound(validNode)
                NodeType.TROJAN -> createTrojanOutbound(validNode)
                NodeType.HYSTERIA2 -> createHysteria2Outbound(
                    validNode,
                    hysteria2UploadMbps,
                    hysteria2DownloadMbps
                )
                NodeType.ANYTLS -> createAnyTlsOutbound(validNode)
                NodeType.TUIC -> createTuicOutbound(validNode)
                NodeType.NAIVE -> createNaiveOutbound(validNode)
                NodeType.WIREGUARD -> createWireGuardOutbound(validNode)
                NodeType.SHADOWSOCKS -> createShadowsocksOutbound(validNode)
                NodeType.SOCKS -> createSocksOutbound(validNode)
                NodeType.HTTP -> createHttpOutbound(validNode)
                else -> throw IllegalArgumentException("当前核心不支持此节点协议")
            }
        } catch (error: Exception) {
            if (error is NodeConfigurationException) throw error
            throw NodeConfigurationException(node.id,
                if (error is IllegalArgumentException) error.message ?: "节点参数格式错误" else "节点参数格式错误")
        }
        // 覆盖 tag
        outbound.addProperty("tag", tag)
        return outbound
    }
    
    private val utlsFingerprintWhitelist = setOf(
        "chrome", "firefox", "safari", "ios", "android", "edge", "360", "qq", "random"
    )

    private fun sanitizedFingerprint(value: String?): String? =
        value?.trim()?.lowercase()?.takeIf { it in utlsFingerprintWhitelist }

    private fun sanitizedPacketEncoding(value: String?): String? =
        value?.trim()?.lowercase()?.takeIf { it == "xudp" }

    private fun createVlessOutbound(node: Node): JsonObject {
        val rawLink = node.getRawLinkPlain()
        val uri = Uri.parse(rawLink)
        
        return JsonObject().apply {
            addProperty("type", "vless")
            addProperty("server", node.server)
            addProperty("server_port", node.port)
            addProperty("uuid", uri.userInfo ?: "")
            uri.getQueryParameter("flow")?.trim()?.takeIf { it.isNotEmpty() }?.let { addProperty("flow", it) }
            sanitizedPacketEncoding(queryParamFirst(uri, "packetEncoding", "packet_encoding"))?.let { addProperty("packet_encoding", it) }
            
            val security = uri.getQueryParameter("security")
            if (security == "tls" || security == "reality") {
                add("tls", JsonObject().apply {
                    addProperty("enabled", true)
                    val sni = uri.getQueryParameter("sni") ?: uri.getQueryParameter("host")
                    addProperty("server_name", sni ?: node.server)
                    val alpnValues = parseCsvParams(queryParamFirst(uri, "alpn"))
                    if (alpnValues.isNotEmpty()) {
                        add("alpn", JsonArray().apply { alpnValues.forEach { add(it) } })
                    }
                    if (security == "reality") {
                        add("reality", JsonObject().apply {
                            addProperty("enabled", true)
                            addProperty("public_key", uri.getQueryParameter("pbk") ?: "")
                            addProperty("short_id", uri.getQueryParameter("sid") ?: "")
                        })
                    }
                    val fingerprint = queryParamFirst(uri, "fp", "fingerprint", "client-fingerprint")
                    if (sanitizedFingerprint(fingerprint) != null) {
                        add("utls", JsonObject().apply {
                            addProperty("enabled", true)
                            addProperty("fingerprint", sanitizedFingerprint(fingerprint))
                        })
                    }
                    addProperty("insecure", queryParamEnabled(uri, "allowInsecure", "allow_insecure", "insecure", "skip-cert-verify"))
                })
            }
            
            val transport = resolveUriTransportType(uri)
            NodeConfigurationPolicy.requireSupportedTransport(transport)
            // Reality 只支持 TCP(RAW) 传输，reality+ws/grpc 等组合会让核心 abort，必须拒绝
            if (security == "reality" && transport !in setOf("", "tcp", "raw", "none")) {
                throw IllegalArgumentException("Reality 节点不支持 $transport 传输")
            }
            if (isSupportedTransport(transport)) {
                add("transport", createTransport(transport, uri))
            }
        }
    }

    private fun createVmessOutbound(node: Node): JsonObject {
        val rawLink = node.getRawLinkPlain()
        val base64Content = rawLink.removePrefix("vmess://").substringBefore("#")
        val jsonStr = decodeBase64Compat(base64Content)
        val vmessConfig = gson.fromJson(jsonStr, JsonObject::class.java)
        
        return JsonObject().apply {
            addProperty("type", "vmess")
            addProperty("server", node.server)
            addProperty("server_port", node.port)
            addProperty("uuid", vmessConfig.get("id")?.asString ?: "")
            addProperty("alter_id", parseJsonInt(vmessConfig.get("aid")) ?: 0)
            addProperty("security", parseJsonString(vmessConfig.get("scy")) ?: parseJsonString(vmessConfig.get("security")) ?: "auto")
            parseJsonBoolean(vmessConfig.get("global_padding"))?.let { addProperty("global_padding", it) }
            parseJsonBoolean(vmessConfig.get("authenticated_length"))?.let { addProperty("authenticated_length", it) }
            sanitizedPacketEncoding(parseJsonString(vmessConfig.get("packetEncoding")) ?: parseJsonString(vmessConfig.get("packet_encoding")))
                ?.let { addProperty("packet_encoding", it) }
            
            val tls = parseJsonString(vmessConfig.get("tls"))
            if (tls == "tls") {
                add("tls", JsonObject().apply {
                    addProperty("enabled", true)
                    addProperty(
                        "server_name",
                        parseJsonString(vmessConfig.get("sni"))
                            ?: parseJsonStringList(vmessConfig.get("host")).firstOrNull()
                            ?: node.server
                    )
                    val alpnValues = parseJsonStringList(vmessConfig.get("alpn"))
                    if (alpnValues.isNotEmpty()) {
                        add("alpn", JsonArray().apply { alpnValues.forEach { add(it) } })
                    }
                    val insecureField = vmessConfig.get("allowInsecure") ?: vmessConfig.get("allow_insecure")
                    val isInsecure = when {
                        insecureField == null -> false
                        insecureField.isJsonPrimitive && insecureField.asJsonPrimitive.isBoolean -> insecureField.asBoolean
                        insecureField.isJsonPrimitive -> insecureField.asString.let { it == "1" || it.equals("true", ignoreCase = true) }
                        else -> false
                    }
                    addProperty("insecure", isInsecure)
                    val fingerprint = parseJsonString(vmessConfig.get("fp"))
                        ?: parseJsonString(vmessConfig.get("fingerprint"))
                        ?: parseJsonString(vmessConfig.get("client-fingerprint"))
                    if (sanitizedFingerprint(fingerprint) != null) {
                        add("utls", JsonObject().apply {
                            addProperty("enabled", true)
                            addProperty("fingerprint", sanitizedFingerprint(fingerprint))
                        })
                    }
                })
            }
            
            val network = resolveVmessTransportType(vmessConfig)
            NodeConfigurationPolicy.requireSupportedTransport(network)
            if (isSupportedTransport(network)) {
                add("transport", createVmessTransport(network, vmessConfig))
            }
        }
    }
    
    
    private fun createTrojanOutbound(node: Node): JsonObject {
        val rawLink = node.getRawLinkPlain()
        val uri = Uri.parse(rawLink)
        
        return JsonObject().apply {
            addProperty("type", "trojan")
            addProperty("server", node.server)
            addProperty("server_port", node.port)
            addProperty("password", uri.userInfo ?: "")
            
            add("tls", JsonObject().apply {
                addProperty("enabled", true)
                val sni = uri.getQueryParameter("sni") ?: uri.getQueryParameter("host")
                addProperty("server_name", sni ?: node.server)
                val alpnValues = parseCsvParams(queryParamFirst(uri, "alpn"))
                if (alpnValues.isNotEmpty()) {
                    add("alpn", JsonArray().apply { alpnValues.forEach { add(it) } })
                }
                val fingerprint = queryParamFirst(uri, "fp", "fingerprint", "client-fingerprint")
                if (sanitizedFingerprint(fingerprint) != null) {
                    add("utls", JsonObject().apply {
                        addProperty("enabled", true)
                        addProperty("fingerprint", sanitizedFingerprint(fingerprint))
                    })
                }
                addProperty("insecure", queryParamEnabled(uri, "allowInsecure", "allow_insecure", "insecure", "skip-cert-verify"))
            })
            
            val transport = resolveUriTransportType(uri)
            NodeConfigurationPolicy.requireSupportedTransport(transport)
            if (isSupportedTransport(transport)) {
                add("transport", createTransport(transport, uri))
            }
        }
    }
    
    private fun createHysteria2Outbound(
        node: Node,
        configuredUploadMbps: Int? = null,
        configuredDownloadMbps: Int? = null
    ): JsonObject {
        val rawLink = node.getRawLinkPlain()
        val normalizedLink = rawLink.replace("hy2://", "hysteria2://")
        val uri = Uri.parse(normalizedLink)
        val alpnValues = parseCsvParams(queryParamFirst(uri, "alpn"))
        val serverPorts = parseHysteria2ServerPorts(normalizedLink)
        
        return JsonObject().apply {
            addProperty("type", "hysteria2")
            addProperty("server", node.server)
            if (serverPorts.size > 1 || serverPorts.any { it.contains(":") }) {
                add("server_ports", JsonArray().apply { serverPorts.forEach { add(it) } })
            } else {
                addProperty("server_port", serverPorts.firstOrNull()?.toIntOrNull() ?: node.port)
            }
            addProperty("password", uri.userInfo ?: "")
            queryParamFirst(uri, "hopInterval", "hop_interval")?.let { addProperty("hop_interval", it) }
            val uploadMbps = configuredUploadMbps
                ?: queryParamFirst(uri, "upmbps", "up_mbps", "upMbps")?.toIntOrNull()
            val downloadMbps = configuredDownloadMbps
                ?: queryParamFirst(uri, "downmbps", "down_mbps", "downMbps")?.toIntOrNull()
            uploadMbps?.coerceIn(
                AppConfig.HYSTERIA2_MIN_BANDWIDTH_MBPS,
                AppConfig.HYSTERIA2_MAX_BANDWIDTH_MBPS
            )
                ?.let { addProperty("up_mbps", it) }
            downloadMbps?.coerceIn(
                AppConfig.HYSTERIA2_MIN_BANDWIDTH_MBPS,
                AppConfig.HYSTERIA2_MAX_BANDWIDTH_MBPS
            )
                ?.let { addProperty("down_mbps", it) }
            queryParamFirst(uri, "network")?.let { addProperty("network", it) }
            
            add("tls", JsonObject().apply {
                addProperty("enabled", true)
                addProperty("server_name", queryParamFirst(uri, "sni", "host") ?: node.server)
                addProperty("insecure", queryParamEnabled(uri, "allowInsecure", "allow_insecure", "insecure", "skip-cert-verify"))
                if (alpnValues.isNotEmpty()) {
                    add("alpn", JsonArray().apply { alpnValues.forEach { add(it) } })
                }
                val fingerprint = queryParamFirst(uri, "fp", "fingerprint", "client-fingerprint")
                if (sanitizedFingerprint(fingerprint) != null) {
                    add("utls", JsonObject().apply {
                        addProperty("enabled", true)
                        addProperty("fingerprint", sanitizedFingerprint(fingerprint))
                    })
                }
            })
            
            val obfsType = queryParamFirst(uri, "obfs")
            val obfsPassword = queryParamFirst(uri, "obfs-password", "obfs_password", "obfsPassword")
            
            if (!obfsType.isNullOrEmpty()) {
                add("obfs", JsonObject().apply {
                    addProperty("type", obfsType)
                    addProperty("password", obfsPassword ?: "")
                })
            }
        }
    }

    private fun createAnyTlsOutbound(node: Node): JsonObject {
        val rawLink = node.getRawLinkPlain()
        val uri = Uri.parse(rawLink)
        val password = uri.userInfo ?: queryParamFirst(uri, "password", "pass", "token") ?: ""
        val sni = queryParamFirst(uri, "sni", "host") ?: node.server
        val insecure = queryParamEnabled(uri, "allowInsecure", "allow_insecure", "insecure", "skip-cert-verify")
        val alpnValues = parseCsvParams(queryParamFirst(uri, "alpn"))
        val fingerprint = queryParamFirst(uri, "fp", "fingerprint", "client-fingerprint")
        val idleSessionCheckInterval = queryParamFirst(uri, "idle_session_check_interval")
        val idleSessionTimeout = queryParamFirst(uri, "idle_session_timeout")
        val minIdleSession = queryParamFirst(uri, "min_idle_session")?.toIntOrNull()
        val maxIdleSession = queryParamFirst(uri, "max_idle_session")?.toIntOrNull()

        return JsonObject().apply {
            addProperty("type", "anytls")
            addProperty("server", node.server)
            addProperty("server_port", node.port)
            addProperty("password", password)
            idleSessionCheckInterval?.let { addProperty("idle_session_check_interval", it) }
            idleSessionTimeout?.let { addProperty("idle_session_timeout", it) }
            minIdleSession?.let { addProperty("min_idle_session", it) }
            maxIdleSession?.let { addProperty("max_idle_session", it) }
            add("tls", JsonObject().apply {
                addProperty("enabled", true)
                addProperty("server_name", sni)
                addProperty("insecure", insecure)
                if (alpnValues.isNotEmpty()) {
                    add("alpn", JsonArray().apply { alpnValues.forEach { add(it) } })
                }
                if (sanitizedFingerprint(fingerprint) != null) {
                    add("utls", JsonObject().apply {
                        addProperty("enabled", true)
                        addProperty("fingerprint", sanitizedFingerprint(fingerprint))
                    })
                }
            })
        }
    }

    private fun createTuicOutbound(node: Node): JsonObject {
        val rawLink = node.getRawLinkPlain()
        val uri = Uri.parse(rawLink)
        val userInfo = uri.userInfo ?: ""
        val userInfoParts = userInfo.split(":", limit = 2)
        val uuid = uri.getQueryParameter("uuid") ?: uri.getQueryParameter("id") ?: userInfoParts.getOrNull(0) ?: ""
        val password = uri.getQueryParameter("password")
            ?: uri.getQueryParameter("token")
            ?: userInfoParts.getOrNull(1)
            ?: ""
        val alpnValues = parseCsvParams(queryParamFirst(uri, "alpn"))
        val fingerprint = queryParamFirst(uri, "fp", "fingerprint", "client-fingerprint")

        return JsonObject().apply {
            addProperty("type", "tuic")
            addProperty("server", node.server)
            addProperty("server_port", node.port)
            addProperty("uuid", uuid)
            if (password.isNotEmpty()) {
                addProperty("password", password)
            }
            add("tls", JsonObject().apply {
                addProperty("enabled", true)
                addProperty("server_name", uri.getQueryParameter("sni") ?: uri.getQueryParameter("host") ?: node.server)
                addProperty("insecure", queryParamEnabled(uri, "allowInsecure", "allow_insecure", "insecure", "skip-cert-verify"))
                if (alpnValues.isNotEmpty()) {
                    add("alpn", JsonArray().apply { alpnValues.forEach { add(it) } })
                }
                if (sanitizedFingerprint(fingerprint) != null) {
                    add("utls", JsonObject().apply {
                        addProperty("enabled", true)
                        addProperty("fingerprint", sanitizedFingerprint(fingerprint))
                    })
                }
            })

            queryParamFirst(uri, "congestion_control", "cc")?.let { addProperty("congestion_control", it) }
            uri.getQueryParameter("udp_relay_mode")?.let { addProperty("udp_relay_mode", it) }
            uri.getQueryParameter("network")?.let { addProperty("network", it) }
            uri.getQueryParameter("heartbeat")?.let { addProperty("heartbeat", it) }

            if (queryParamEnabled(uri, "zero_rtt_handshake", "0rtt", "reduce_rtt", "reduce-rtt")) {
                addProperty("zero_rtt_handshake", true)
            }
            if (queryParamEnabled(uri, "udp_over_stream")) {
                addProperty("udp_over_stream", true)
            }
        }
    }

    private fun createNaiveOutbound(node: Node): JsonObject {
        val rawLink = node.getRawLinkPlain()
        val uri = Uri.parse(rawLink)
        val userInfo = uri.userInfo ?: ""
        val userInfoParts = userInfo.split(":", limit = 2)
        val username = uri.getQueryParameter("username") ?: userInfoParts.getOrNull(0) ?: ""
        val password = uri.getQueryParameter("password") ?: userInfoParts.getOrNull(1) ?: ""

        return JsonObject().apply {
            addProperty("type", "naive")
            addProperty("server", node.server)
            addProperty("server_port", node.port)
            addProperty("username", username)
            addProperty("password", password)
            queryParamFirst(uri, "insecure_concurrency", "insecure-concurrency")?.toIntOrNull()?.let {
                addProperty("insecure_concurrency", it)
            }
            queryParamFirst(uri, "quic_congestion_control", "quic-congestion-control", "qcc")?.let {
                addProperty("quic_congestion_control", it)
            }
            if (queryParamEnabled(uri, "quic")) {
                addProperty("quic", true)
            }
            if (queryParamEnabled(uri, "udp_over_tcp", "udp-over-tcp", "uot")) {
                addProperty("udp_over_tcp", true)
            }
            add("tls", JsonObject().apply {
                addProperty("enabled", true)
                addProperty("server_name", uri.getQueryParameter("sni") ?: uri.getQueryParameter("host") ?: node.server)
                addProperty("insecure", queryParamEnabled(uri, "allowInsecure", "allow_insecure", "insecure", "skip-cert-verify"))
            })
        }
    }

    private fun createWireGuardOutbound(node: Node): JsonObject {
        val rawLink = node.getRawLinkPlain()
        val uri = Uri.parse(rawLink)
        val privateKey = NodeConfigurationPolicy.normalizeWireGuardKey(
            uri.userInfo ?: queryParamFirst(uri, "private_key", "privateKey") ?: "", "私钥")
        val peerPublicKey = NodeConfigurationPolicy.normalizeWireGuardKey(
            queryParamFirst(uri, "publickey", "peer_public_key", "peerPublicKey") ?: "", "公钥")
        val preSharedKey = queryParamFirst(uri, "presharedkey", "pre_shared_key", "preSharedKey")
            ?.let { NodeConfigurationPolicy.normalizeWireGuardKey(it, "预共享密钥") }
        val localAddresses = (queryParamFirst(uri, "address", "local_address", "localAddress") ?: "")
            .split(",")
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .ifEmpty { listOf("10.0.0.2/32") }

        return JsonObject().apply {
            addProperty("type", "wireguard")
            addProperty("server", node.server)
            addProperty("server_port", node.port)
            addProperty("private_key", privateKey)
            addProperty("peer_public_key", peerPublicKey)
            add("local_address", JsonArray().apply { localAddresses.forEach { add(it) } })

            if (!preSharedKey.isNullOrEmpty()) {
                addProperty("pre_shared_key", preSharedKey)
            }

            uri.getQueryParameter("mtu")?.toIntOrNull()?.let { addProperty("mtu", it) }
            queryParamFirst(uri, "workers")?.toIntOrNull()?.let { addProperty("workers", it) }
            queryParamFirst(uri, "network")?.let { addProperty("network", it) }

            val rawReserved = uri.getQueryParameter("reserved")
            val reserved = parseWireGuardReserved(rawReserved)
            require(rawReserved.isNullOrBlank() || (reserved != null && reserved.size == 3 && reserved.all { it in 0..255 })) {
                "WireGuard reserved 必须包含三个字节"
            }
            reserved?.let { values ->
                add("reserved", JsonArray().apply { values.forEach { add(it) } })
            }
        }
    }
    
    private fun createShadowsocksOutbound(node: Node): JsonObject {
        val rawLink = node.getRawLinkPlain()
        val uri = Uri.parse(rawLink)
        val linkContent = rawLink.removePrefix("ss://").substringBefore("#")
        val methodPassword = parseShadowsocksMethodPassword(linkContent)
        
        val parts = methodPassword.split(":", limit = 2)
        val method = parts.getOrNull(0) ?: "aes-256-gcm"
        val password = parts.getOrNull(1) ?: ""
        val pluginSpec = uri.getQueryParameter("plugin").orEmpty().trim()
        
        return JsonObject().apply {
            addProperty("type", "shadowsocks")
            addProperty("server", node.server)
            addProperty("server_port", node.port)
            addProperty("method", method)
            addProperty("password", password)
            queryParamFirst(uri, "network")?.let { addProperty("network", it) }
            if (queryParamEnabled(uri, "udp_over_tcp", "udp-over-tcp", "uot")) {
                addProperty("udp_over_tcp", true)
            }
            if (pluginSpec.isNotEmpty()) {
                val pluginName = pluginSpec.substringBefore(";").trim()
                val pluginOptions = pluginSpec.substringAfter(";", "").replace("\\=", "=").trim()
                if (pluginName.isNotEmpty()) {
                    addProperty("plugin", pluginName)
                }
                if (pluginOptions.isNotEmpty()) {
                    addProperty("plugin_opts", pluginOptions)
                }
            }
        }
    }

    private fun createSocksOutbound(node: Node): JsonObject {
        val rawLink = node.getRawLinkPlain()
        val uri = Uri.parse(rawLink)
        val userInfo = uri.userInfo ?: ""
        val parts = userInfo.split(":", limit = 2) // 密码可含冒号，不能截断
        val username = parts.getOrNull(0) ?: ""
        val password = parts.getOrNull(1) ?: ""
        
        // 检测 SOCKS 版本 (socks4:// -> 4, socks5:// 或 socks:// -> 5)
        val version = when {
            rawLink.startsWith("socks4a://") -> "4a"
            rawLink.startsWith("socks4://") -> "4"
            else -> "5"
        }

        return JsonObject().apply {
            addProperty("type", "socks")
            addProperty("server", node.server)
            addProperty("server_port", node.port)
            addProperty("version", version)
            if (username.isNotEmpty() || password.isNotEmpty()) {
                addProperty("username", username)
                addProperty("password", password)
            }
            if (queryParamEnabled(uri, "udp_over_tcp", "udp-over-tcp", "uot")) {
                addProperty("udp_over_tcp", true)
            }
        }
    }
    
    private fun createHttpOutbound(node: Node): JsonObject {
        val rawLink = node.getRawLinkPlain()
        val uri = Uri.parse(rawLink)
        val userInfo = uri.userInfo ?: ""
        val parts = userInfo.split(":", limit = 2) // 密码可含冒号，不能截断
        val username = parts.getOrNull(0) ?: ""
        val password = parts.getOrNull(1) ?: ""
        val useTls = rawLink.startsWith("https://")

        return JsonObject().apply {
            addProperty("type", "http")
            addProperty("server", node.server)
            addProperty("server_port", node.port)
            if (username.isNotEmpty() || password.isNotEmpty()) {
                addProperty("username", username)
                addProperty("password", password)
            }
            queryParamFirst(uri, "path")?.let { addProperty("path", it) }
            queryParamFirst(uri, "host")?.let { host ->
                add("headers", JsonObject().apply { addProperty("Host", host) })
            }
            if (useTls) {
                add("tls", JsonObject().apply {
                    addProperty("enabled", true)
                    addProperty("server_name", queryParamFirst(uri, "sni", "host") ?: node.server)
                    addProperty("insecure", queryParamEnabled(uri, "allowInsecure", "allow_insecure", "insecure", "skip-cert-verify"))
                })
            }
        }
    }

    private fun queryParamEnabled(uri: Uri, vararg names: String): Boolean {
        return names.any { name ->
            when (uri.getQueryParameter(name)?.trim()?.lowercase()) {
                "1", "true", "yes", "on" -> true
                else -> false
            }
        }
    }

    private fun queryParamFirst(uri: Uri, vararg names: String): String? {
        return names.asSequence()
            .mapNotNull { name -> uri.getQueryParameter(name)?.trim() }
            .firstOrNull { it.isNotEmpty() }
    }

    private fun parseCsvParams(raw: String?): List<String> {
        if (raw.isNullOrBlank()) return emptyList()
        return raw.split(",")
            .map { it.trim() }
            .filter { it.isNotEmpty() }
    }

    private fun parseJsonString(element: com.google.gson.JsonElement?): String? {
        if (element == null || element.isJsonNull) return null
        return runCatching {
            if (element.isJsonPrimitive) {
                element.asString.trim().takeIf { it.isNotEmpty() }
            } else {
                null
            }
        }.getOrNull()
    }

    private fun parseJsonStringList(element: com.google.gson.JsonElement?): List<String> {
        if (element == null || element.isJsonNull) return emptyList()
        return runCatching {
            when {
                element.isJsonArray -> {
                    buildList {
                        element.asJsonArray.forEach { item ->
                            parseJsonString(item)?.let(::add)
                        }
                    }
                }
                element.isJsonPrimitive -> parseCsvParams(element.asString)
                else -> emptyList()
            }
        }.getOrDefault(emptyList())
    }

    private fun parseJsonBoolean(element: JsonElement?): Boolean? {
        if (element == null || element.isJsonNull) return null
        return runCatching {
            when {
                element.isJsonPrimitive && element.asJsonPrimitive.isBoolean -> element.asBoolean
                element.isJsonPrimitive -> when (element.asString.trim().lowercase()) {
                    "1", "true", "yes", "on" -> true
                    "0", "false", "no", "off" -> false
                    else -> null
                }
                else -> null
            }
        }.getOrNull()
    }

    private fun parseJsonInt(element: JsonElement?): Int? {
        if (element == null || element.isJsonNull) return null
        return runCatching {
            when {
                element.isJsonPrimitive && element.asJsonPrimitive.isNumber -> element.asInt
                element.isJsonPrimitive -> element.asString.trim().toIntOrNull()
                else -> null
            }
        }.getOrNull()
    }

    private fun parseWireGuardReserved(rawValue: String?): List<Int>? {
        if (rawValue.isNullOrBlank()) {
            return null
        }
        val values = rawValue.split(",")
        if (values.size != 3) return null
        return values.map { it.trim().toIntOrNull() ?: return null }
    }

    private fun parseHysteria2ServerPorts(link: String): List<String> {
        val authority = link.substringAfter("@", "").substringBefore("?").substringBefore("#").trim()
        if (authority.isEmpty()) return emptyList()

        val portSpec = if (authority.startsWith("[")) {
            authority.substringAfter("]", "").removePrefix(":")
        } else {
            authority.substringAfterLast(":", "")
        }.trim()

        if (portSpec.isEmpty()) return emptyList()

        return portSpec.split(",")
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .map { token ->
                if ('-' in token) {
                    token.replace("-", ":")
                } else {
                    token
                }
            }
    }

    private fun decodeBase64Compat(rawValue: String): String {
        val normalized = rawValue.trim()
            .replace('-', '+')
            .replace('_', '/')
        val padding = (4 - normalized.length % 4) % 4
        val padded = normalized + "=".repeat(padding)
        return String(Base64.decode(padded, Base64.DEFAULT), Charsets.UTF_8)
    }

    /**
     * 解析 SS 链接的 method:password，兼容三种格式：
     * 1. SIP002：ss://base64(method:password)@host:port
     * 2. 明文：ss://method:password@host:port（method/password 可能百分号编码，
     *    密码本身可含冒号）
     * 3. 旧式：ss://base64(method:password@host:port)（整串编码、无 @ 分隔，
     *    此前解码后会把 @host:port 一并当成密码）
     */
    private fun parseShadowsocksMethodPassword(linkContent: String): String {
        // 去掉 query（plugin 等参数里可能含 @，不能干扰凭据切分）
        val content = linkContent.substringBefore("?")
        if (content.contains("@")) {
            // host:port 在最后一个 @ 之后；密码含未编码 @ 时也能正确切分
            val credentials = content.substringBeforeLast("@")
            return when {
                credentials.contains(":") -> {
                    // 明文格式：分别解码，避免密码里的 %3A/%40 被误当分隔符，
                    // 密码中的冒号由调用方 split(limit = 2) 保留
                    val method = Uri.decode(credentials.substringBefore(":"))
                    val password = Uri.decode(credentials.substringAfter(":"))
                    "$method:$password"
                }
                credentials.isNotBlank() ->
                    runCatching { decodeBase64Compat(credentials) }
                        .getOrDefault("aes-256-gcm:password")
                else -> "aes-256-gcm:password"
            }
        }
        // 旧式整串 Base64：解码结果为 method:password@host:port，剥掉主机部分
        if (content.isBlank()) return "aes-256-gcm:password"
        val decoded = runCatching { decodeBase64Compat(content) }.getOrNull()
            ?: return "aes-256-gcm:password"
        return if (decoded.contains("@")) decoded.substringBeforeLast("@") else decoded
    }

    /**
     * 统一传输层别名，避免将订阅中的新字段原样下发给当前 libbox。
     * 不支持的传输层必须被拒绝，不能静默降级为 TCP。
     */
    private fun normalizeTransportType(type: String?): String {
        return NodeConfigurationPolicy.normalizeTransport(type)
    }

    private fun resolveUriTransportType(uri: Uri): String {
        val transport = normalizeTransportType(queryParamFirst(uri, "type", "network", "transport"))
        if (transport == "tcp" || transport == "none") {
            val headerType = queryParamFirst(uri, "headerType", "header_type")
            if (headerType.equals("http", ignoreCase = true)) {
                return "http"
            }
        }
        return transport
    }

    private fun resolveVmessTransportType(config: JsonObject): String {
        val network = normalizeTransportType(parseJsonString(config.get("net")) ?: parseJsonString(config.get("network"))
            ?: parseJsonString(config.get("transport")))
        if (network == "tcp" || network == "none") {
            val headerType = parseJsonString(config.get("headerType")) ?: parseJsonString(config.get("type"))
            if (headerType.equals("http", ignoreCase = true)) {
                return "http"
            }
        }
        return network
    }

    private fun isSupportedTransport(type: String): Boolean {
        return type == "ws" || type == "grpc" || type == "http" || type == "httpupgrade" || type == "quic"
    }
    
    private fun createTransport(type: String, uri: Uri): JsonObject {
        val hostValues = parseCsvParams(queryParamFirst(uri, "host"))
        return JsonObject().apply {
            addProperty("type", type)
            when (type) {
                "ws" -> {
                    addProperty("path", uri.getQueryParameter("path") ?: "/")
                    hostValues.firstOrNull()?.let {
                        add("headers", JsonObject().apply { addProperty("Host", it) })
                    }
                    queryParamFirst(uri, "ed", "maxEarlyData", "max_early_data")?.toIntOrNull()?.takeIf { it > 0 }?.let {
                        addProperty("max_early_data", it)
                    }
                    queryParamFirst(uri, "eh", "earlyDataHeaderName", "early_data_header_name")?.let {
                        addProperty("early_data_header_name", it)
                    }
                }
                "grpc" -> {
                    addProperty("service_name", queryParamFirst(uri, "serviceName", "service_name", "path") ?: "")
                    queryParamFirst(uri, "idleTimeout", "idle_timeout")?.let { addProperty("idle_timeout", it) }
                    queryParamFirst(uri, "pingTimeout", "ping_timeout")?.let { addProperty("ping_timeout", it) }
                    if (queryParamEnabled(uri, "permitWithoutStream", "permit_without_stream")) {
                        addProperty("permit_without_stream", true)
                    }
                }
                "http" -> {
                    addProperty("path", uri.getQueryParameter("path") ?: "/")
                    if (hostValues.isNotEmpty()) {
                        add("host", JsonArray().apply { hostValues.forEach { add(it) } })
                    }
                    queryParamFirst(uri, "method")?.let { addProperty("method", it) }
                    queryParamFirst(uri, "idleTimeout", "idle_timeout")?.let { addProperty("idle_timeout", it) }
                    queryParamFirst(uri, "pingTimeout", "ping_timeout")?.let { addProperty("ping_timeout", it) }
                }
                "httpupgrade" -> {
                    addProperty("path", uri.getQueryParameter("path") ?: "/")
                    hostValues.firstOrNull()?.let { addProperty("host", it) }
                }
            }
        }
    }
    
    private fun createVmessTransport(network: String, config: JsonObject): JsonObject {
        val hostValues = parseJsonStringList(config.get("host"))
        return JsonObject().apply {
            addProperty("type", network)
            when (network) {
                "ws" -> {
                    addProperty("path", config.get("path")?.asString ?: "/")
                    hostValues.firstOrNull()?.let {
                        add("headers", JsonObject().apply { addProperty("Host", it) })
                    }
                    (parseJsonInt(config.get("ed"))
                        ?: parseJsonInt(config.get("maxEarlyData"))
                        ?: parseJsonInt(config.get("max_early_data")))
                        ?.takeIf { it > 0 }
                        ?.let { addProperty("max_early_data", it) }
                    (parseJsonString(config.get("eh"))
                        ?: parseJsonString(config.get("earlyDataHeaderName"))
                        ?: parseJsonString(config.get("early_data_header_name")))
                        ?.let { addProperty("early_data_header_name", it) }
                }
                "grpc" -> {
                    addProperty("service_name", parseJsonString(config.get("serviceName")) ?: config.get("path")?.asString ?: "")
                    parseJsonString(config.get("idleTimeout"))?.let { addProperty("idle_timeout", it) }
                    parseJsonString(config.get("pingTimeout"))?.let { addProperty("ping_timeout", it) }
                    parseJsonBoolean(config.get("permitWithoutStream"))?.let { addProperty("permit_without_stream", it) }
                }
                "http" -> {
                    addProperty("path", config.get("path")?.asString ?: "/")
                    if (hostValues.isNotEmpty()) {
                        add("host", JsonArray().apply { hostValues.forEach { add(it) } })
                    }
                    parseJsonString(config.get("method"))?.let { addProperty("method", it) }
                    parseJsonString(config.get("idleTimeout"))?.let { addProperty("idle_timeout", it) }
                    parseJsonString(config.get("pingTimeout"))?.let { addProperty("ping_timeout", it) }
                }
                "httpupgrade" -> {
                    addProperty("path", config.get("path")?.asString ?: "/")
                    hostValues.firstOrNull()?.let { addProperty("host", it) }
                }
            }
        }
    }
    
    /**
     * 解析可用规则集：调用方显式传入优先；未传则查磁盘实际可用集
     * （RuleManager.usableRuleIds）。无 Application 的场景（JVM 单元测试）
     * 返回 null 表示不按可用性过滤，保持旧行为；Application 已就绪但
     * 查询异常时返回空集——宁可降级为无规则集分流，也不能把损坏规则集
     * 写进配置让核心启动失败。
     */
    private fun resolveUsableRuleIds(explicit: Set<String>?): Set<String>? {
        if (explicit != null) return explicit
        val application = runCatching { VpnApplication.instance }.getOrNull() ?: return null
        return runCatching { RuleManager.usableRuleIds(application) }
            .getOrDefault(emptySet())
    }

    private fun createRoute(
        proxyMode: ProxyMode,
        nodeDomains: List<String>,
        nodeIPs: List<String>,
        bypassLan: Boolean = true,
        ruleOptions: RuleRoutingOptions = RuleRoutingOptions(),
        ipv6Mode: IPv6RoutingMode = IPv6RoutingMode.DISABLED,
        usableRuleIds: Set<String>? = null
    ): JsonObject {
        val rules = JsonArray()
        
        // 1. 劫持 DNS 流量
        rules.add(JsonObject().apply {
            addProperty("protocol", "dns")
            addProperty("outbound", "dns-out")
        })
        
        // 2. 环回/私有 IP 地址 -> 直接连接 (仅当 bypassLan 开启时)
        if (bypassLan) {
            rules.add(JsonObject().apply {
                addProperty("ip_is_private", true)
                addProperty("outbound", "direct")
            })
        }

        // 3. 代理服务器域名 -> 直接连接（避免循环）
        if (nodeDomains.isNotEmpty()) {
            rules.add(JsonObject().apply {
                add("domain", JsonArray().apply { nodeDomains.forEach { add(it) } })
                addProperty("outbound", "direct")
            })
        }

        // IPv6 禁用时核心层阻断 v6：Builder 仍捕获 ::/0（见 BoxPlatformInterface），
        // 若不捕获，IPv6 会绕过 TUN 直连泄漏；捕获后在此 reject 实现彻底禁用。
        if (ipv6Mode == IPv6RoutingMode.DISABLED) {
            rules.add(JsonObject().apply {
                addProperty("ip_version", 6)
                addProperty("action", "reject")
            })
        }

        // 广告/QUIC 规则优先于普通分流，但保留 DNS、局域网和代理服务器防环路规则在前。
        // QUIC(UDP/443) 拦截默认开启（blockQuicEnabled 默认 true，可在规则页关闭）：
        // 强制浏览器回退 TCP，避免 QUIC 绕过域名分流与嗅探。
        RuleConfigBuilder.blockingRules(ruleOptions, usableRuleIds).forEach(rules::add)

        if (proxyMode == ProxyMode.SMART) {
            // 4/5. 中国域名/IP -> 直接访问。规则集损坏被跳过时连引用一并
            // 省略（对应流量改走 final=proxy，降级但不阻断启动），且与
            // 下方 declarations 的过滤保持一致，不留无声明引用。
            listOf(RuleRegistry.GEOSITE_CN_ID, RuleRegistry.GEOIP_CN_ID)
                .filter { usableRuleIds == null || it in usableRuleIds }
                .forEach { ruleId ->
                    rules.add(JsonObject().apply {
                        add("rule_set", JsonArray().apply { add(ruleId) })
                        addProperty("outbound", "direct")
                    })
                }
        }
        
        // 6. 代理服务器 IP -> 直接连接 (在所有模式下都需要，避免路由死循环)
        if (nodeIPs.isNotEmpty()) {
            rules.add(JsonObject().apply {
                add("ip_cidr", JsonArray().apply {
                    nodeIPs.forEach { add(it) }
                })
                addProperty("outbound", "direct")
            })
        }
        
        return JsonObject().apply {
            add("rules", rules)
            
            val declarations = RuleConfigBuilder.declarations(proxyMode, ruleOptions, usableRuleIds)
            if (declarations.size() > 0) {
                add("rule_set", declarations)
            }
            
            // Kill switch（配置层）：final 永远 proxy，无 direct 兜底；节点失效时
            // 流量失败而非直连泄漏（strict_route 已在 TUN 入站开启）。限制：
            // 分应用白名单外的应用、本应用自身（被排除在 TUN 外）不受此约束；
            // VPN 进程被杀后需系统“无 VPN 时阻止连接”兜底，App 无法强制。
            addProperty("final", "proxy")
            addProperty("auto_detect_interface", true)
        }
    }

    

    
    private fun createExperimental(): JsonObject {
        return JsonObject().apply {
            add("cache_file", JsonObject().apply { addProperty("enabled", true) })
            add("clash_api", JsonObject().apply {
                addProperty("external_controller", "127.0.0.1:9090")
                addProperty("secret", ClashApiSecret.value)
            })
        }
    }


}
