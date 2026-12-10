package io.nekohasekai.sagernet.fmt

import io.nekohasekai.sagernet.*
import io.nekohasekai.sagernet.bg.VpnService
import io.nekohasekai.sagernet.database.DataStore
import io.nekohasekai.sagernet.database.ProxyEntity
import io.nekohasekai.sagernet.database.ProxyEntity.Companion.TYPE_CONFIG
import io.nekohasekai.sagernet.database.SagerDatabase
import io.nekohasekai.sagernet.fmt.ConfigBuildResult.IndexEntity
import io.nekohasekai.sagernet.fmt.hysteria.HysteriaBean
import io.nekohasekai.sagernet.fmt.hysteria.buildSingBoxOutboundHysteriaBean
import io.nekohasekai.sagernet.fmt.internal.ChainBean
import io.nekohasekai.sagernet.fmt.shadowsocks.ShadowsocksBean
import io.nekohasekai.sagernet.fmt.shadowsocks.buildSingBoxOutboundShadowsocksBean
import io.nekohasekai.sagernet.fmt.socks.SOCKSBean
import io.nekohasekai.sagernet.fmt.socks.buildSingBoxOutboundSocksBean
import io.nekohasekai.sagernet.fmt.ssh.SSHBean
import io.nekohasekai.sagernet.fmt.ssh.buildSingBoxOutboundSSHBean
import io.nekohasekai.sagernet.fmt.tuic.TuicBean
import io.nekohasekai.sagernet.fmt.tuic.buildSingBoxOutboundTuicBean
import io.nekohasekai.sagernet.fmt.v2ray.StandardV2RayBean
import io.nekohasekai.sagernet.fmt.v2ray.buildSingBoxOutboundStandardV2RayBean
import io.nekohasekai.sagernet.fmt.wireguard.WireGuardBean
import io.nekohasekai.sagernet.fmt.wireguard.buildSingBoxWireGuardEndpoint
import io.nekohasekai.sagernet.ktx.Logs
import io.nekohasekai.sagernet.ktx.mkPort
import io.nekohasekai.sagernet.utils.PackageCache
import moe.matsuri.nb4a.*
import moe.matsuri.nb4a.SingBoxOptions.*
import moe.matsuri.nb4a.plugin.Plugins
import moe.matsuri.nb4a.proxy.anytls.AnyTLSBean
import moe.matsuri.nb4a.proxy.anytls.buildSingBoxOutboundAnyTLSBean
import moe.matsuri.nb4a.proxy.config.ConfigBean
import moe.matsuri.nb4a.proxy.shadowtls.ShadowTLSBean
import moe.matsuri.nb4a.proxy.shadowtls.buildSingBoxOutboundShadowTLSBean
import moe.matsuri.nb4a.utils.JavaUtil.gson
import moe.matsuri.nb4a.utils.Util
import moe.matsuri.nb4a.utils.listByLineOrComma

const val TAG_MIXED = "mixed-in"

const val TAG_PROXY = "proxy"
const val TAG_DIRECT = "direct"
const val TAG_BYPASS = "bypass"
const val TAG_BLOCK = "block"

const val LOCALHOST = "127.0.0.1"

class ConfigBuildResult(
    var config: String,
    var externalIndex: List<IndexEntity>,
    var mainEntId: Long,
    var trafficMap: Map<String, List<ProxyEntity>>,
    var profileTagMap: Map<Long, String>,
    val selectorGroupId: Long,
    val udp2raw: List<Udp2RawConfig> = emptyList(),
) {
    data class IndexEntity(var chain: LinkedHashMap<Int, ProxyEntity>)
}

fun buildConfig(
    proxy: ProxyEntity, forTest: Boolean = false, forExport: Boolean = false
): ConfigBuildResult {

    if (proxy.type == TYPE_CONFIG) {
        val bean = proxy.requireBean() as ConfigBean
        if (bean.type == 0) {
            return ConfigBuildResult(
                bean.config,
                listOf(),
                proxy.id, //
                mapOf(TAG_PROXY to listOf(proxy)), //
                mapOf(proxy.id to TAG_PROXY), //
                -1L
            )
        }
    }

    val trafficMap = HashMap<String, List<ProxyEntity>>()
    val tagMap = HashMap<Long, String>()
    val globalOutbounds = HashMap<Long, String>()
    val selectorNames = hashSetOf(TAG_PROXY, TAG_BYPASS, TAG_DIRECT, TAG_BLOCK)
    val generatedTagPattern = Regex("(?:g|c)-[0-9]+(?:-[0-9]+)?")
    val group = SagerDatabase.groupDao.getById(proxy.groupId)

    fun ProxyEntity.resolveChainInternal(ancestors: Set<Long> = emptySet()): MutableList<ProxyEntity> {
        require(id !in ancestors) { "Circular proxy chain: ${displayName()}" }
        val bean = requireBean()
        if (bean is ChainBean) {
            val beans = SagerDatabase.proxyDao.getEntities(bean.proxies)
            val beansMap = beans.associateBy { it.id }
            val beanList = ArrayList<ProxyEntity>()
            for (proxyId in bean.proxies) {
                val item = requireNotNull(beansMap[proxyId]) { "Proxy chain contains a missing profile" }
                beanList.addAll(item.resolveChainInternal(ancestors + id))
            }
            return beanList.asReversed()
        }
        return mutableListOf(this)
    }

    fun selectorName(name_: String): String {
        var name = name_
        var count = 0
        while (name in selectorNames || name.matches(generatedTagPattern)) {
            count++
            name = "$name_-$count"
        }
        selectorNames.add(name)
        return name
    }

    fun ProxyEntity.resolveChain(): MutableList<ProxyEntity> {
        val thisGroup = SagerDatabase.groupDao.getById(groupId)
        fun attached(profileId: Long?): List<ProxyEntity> {
            if (profileId == null || profileId <= 0 || profileId == id) return emptyList()
            val entry = requireNotNull(SagerDatabase.proxyDao.getById(profileId)) {
                "Proxy group contains a missing chain profile"
            }
            return entry.resolveChainInternal(setOf(id))
        }
        return (attached(thisGroup?.landingProxy) + resolveChainInternal() + attached(thisGroup?.frontProxy)).toMutableList()

    }

    val extraRules = if (forTest) listOf() else SagerDatabase.rulesDao.enabledRules()
    val extraProxies =
        if (forTest) mapOf() else SagerDatabase.proxyDao.getEntities(extraRules.mapNotNull { rule ->
            rule.outbound.takeIf { it > 0 && it != proxy.id }
        }.toHashSet().toList()).associateBy { it.id }
    val buildSelector = !forTest && group?.isSelector == true && !forExport
    val userDNSRuleList = mutableListOf<Pair<String, DNSRule_DefaultOptions>>()
    val isVPN = DataStore.serviceMode == Key.MODE_VPN
    val clientInbounds = if (isVPN) listOf("tun-in", TAG_MIXED) else listOf(TAG_MIXED)
    val bind = if (!forTest && DataStore.allowAccess) "0.0.0.0" else LOCALHOST
    val remoteDns = DataStore.remoteDns.split("\n")
        .mapNotNull { dns -> dns.trim().takeIf { it.isNotBlank() && !it.startsWith("#") } }
    val directDNS = DataStore.directDns.split("\n")
        .mapNotNull { dns -> dns.trim().takeIf { it.isNotBlank() && !it.startsWith("#") } }
    val enableDnsRouting = DataStore.enableDnsRouting
    val useFakeDns = DataStore.enableFakeDns && !forTest && isVPN
    val needSniff = DataStore.trafficSniffing > 0
    val externalIndexMap = ArrayList<IndexEntity>()
    val udp2raw = ArrayList<Udp2RawConfig>()
    val ipv6Mode = if (forTest) IPv6Mode.ENABLE else DataStore.ipv6Mode

    fun genDomainStrategy(noAsIs: Boolean): String {
        return when {
            !noAsIs -> ""
            ipv6Mode == IPv6Mode.DISABLE -> "ipv4_only"
            ipv6Mode == IPv6Mode.PREFER -> "prefer_ipv6"
            ipv6Mode == IPv6Mode.ONLY -> "ipv6_only"
            else -> "prefer_ipv4"
        }
    }

    return MyOptions().apply {
        if (!forTest && (DataStore.enableClashAPI || useFakeDns || DataStore.persistDnsCache)) {
            experimental = ExperimentalOptions().apply {
                if (DataStore.enableClashAPI) clash_api = ClashAPIOptions().apply {
                    external_controller = "127.0.0.1:9090"
                    external_ui = "../files/yacd"
                }
            }
        }

        log = LogOptions().apply {
            level = when (DataStore.logLevel) {
                0 -> "panic"
                1 -> "warn"
                2 -> "info"
                3 -> "debug"
                4 -> "trace"
                else -> "info"
            }
        }

        dns = DNSOptions().apply {
            servers = mutableListOf()
            rules = mutableListOf()
        }

        fun autoDnsDomainStrategy(s: String): String? {
            if (s.isNotEmpty()) {
                return s
            }
            return when (ipv6Mode) {
                IPv6Mode.DISABLE -> "ipv4_only"
                IPv6Mode.ENABLE -> "prefer_ipv4"
                IPv6Mode.PREFER -> "prefer_ipv6"
                IPv6Mode.ONLY -> "ipv6_only"
                else -> null
            }
        }

        inbounds = mutableListOf()

        if (!forTest) {
            if (isVPN) inbounds.add(Inbound_TunOptions().apply {
                type = "tun"
                tag = "tun-in"
                stack = when (DataStore.tunImplementation) {
                    TunImplementation.GVISOR -> "gvisor"
                    TunImplementation.SYSTEM -> "system"
                    else -> "mixed"
                }
                mtu = DataStore.mtu
                _hack_config_map["address"] = buildList {
                    if (ipv6Mode != IPv6Mode.ONLY) add(VpnService.PRIVATE_VLAN4_CLIENT + "/30")
                    if (ipv6Mode != IPv6Mode.DISABLE) add(VpnService.PRIVATE_VLAN6_CLIENT + "/126")
                }
                _hack_config_map["dns_mode"] = "hijack"
                _hack_config_map["dns_address"] = buildList {
                    if (ipv6Mode != IPv6Mode.ONLY) add(VpnService.PRIVATE_VLAN4_ROUTER)
                    if (ipv6Mode != IPv6Mode.DISABLE) add(VpnService.PRIVATE_VLAN6_ROUTER)
                }
            })
            inbounds.add(Inbound_MixedOptions().apply {
                type = "mixed"
                tag = TAG_MIXED
                listen = bind
                listen_port = DataStore.mixedPort
            })
        }

        outbounds = mutableListOf()
        endpoints = mutableListOf()

        // init routing object
        route = RouteOptions().apply {
            auto_detect_interface = true
            rules = mutableListOf()
            rule_set = mutableListOf()
        }

        // returns outbound tag
        fun buildChain(
            chainId: Long, entity: ProxyEntity
        ): String {
            val profileList = entity.resolveChain()
            require(profileList.isNotEmpty()) { "Empty proxy chain: ${entity.displayName()}" }
            val chainTrafficSet = HashSet<ProxyEntity>().apply {
                plusAssign(profileList)
                add(entity)
            }

            var currentOutbound: SingBoxOption
            lateinit var pastOutbound: SingBoxOption
            lateinit var pastInboundTag: String
            var pastEntity: ProxyEntity? = null
            val externalChainMap = LinkedHashMap<Int, ProxyEntity>()
            externalIndexMap.add(IndexEntity(externalChainMap))

            // chainTagOut: v2ray outbound tag for this chain
            var chainTagOut = ""
            val chainTag = "c-$chainId"
            var muxApplied = false


            profileList.forEachIndexed { index, proxyEntity ->
                val bean = proxyEntity.requireBean()

                // tagOut: v2ray outbound tag for a profile
                // profile2 (in) (global)   tag g-(id)
                // profile1                 tag (chainTag)-(id)
                // profile0 (out)           tag (chainTag)-(id) / single: "proxy"
                var tagOut = "$chainTag-${proxyEntity.id}"

                // needGlobal: can only contain one?
                var needGlobal = false

                // first profile set as global
                if (index == profileList.lastIndex) {
                    needGlobal = true
                    tagOut = "g-" + proxyEntity.id
                }

                // last profile set as "proxy"
                if (chainId == 0L && index == 0) {
                    tagOut = TAG_PROXY
                }

                // selector human readable name
                if (buildSelector && index == 0) {
                    tagOut = selectorName(bean.displayName())
                }


                // chain rules
                if (index > 0) {
                    // chain route/proxy rules
                    val previous = checkNotNull(pastEntity)
                    if (previous.needExternal()) {
                        require(previous.requireBean().canMapping()) {
                            "External profile cannot be used in a proxy chain: ${previous.displayName()}"
                        }
                        route.rules.add(Rule_DefaultOptions().apply {
                            inbound = listOf(pastInboundTag)
                            outbound = tagOut
                        })
                    } else {
                        pastOutbound._hack_config_map["detour"] = tagOut
                    }
                } else {
                    // index == 0 means last profile in chain / not chain
                    chainTagOut = tagOut
                }

                // now tagOut is determined
                if (needGlobal) {
                    globalOutbounds[proxyEntity.id]?.let {
                        if (index == 0) chainTagOut = it // single, duplicate chain
                        return@forEachIndexed
                    }
                    globalOutbounds[proxyEntity.id] = tagOut
                }

                if (proxyEntity.needExternal()) { // externel outbound
                    val localPort = mkPort()
                    externalChainMap[localPort] = proxyEntity
                    currentOutbound = Outbound_SocksOptions().apply {
                        type = "socks"
                        server = LOCALHOST
                        server_port = localPort
                    }
                } else {
                    // internal outbound

                    currentOutbound = when (bean) {
                        is ConfigBean -> CustomSingBoxOption(bean.config)

                        is ShadowTLSBean -> // before StandardV2RayBean
                            buildSingBoxOutboundShadowTLSBean(bean)

                        is StandardV2RayBean -> // http/trojan/vmess/vless
                            buildSingBoxOutboundStandardV2RayBean(bean)

                        is HysteriaBean -> {
                            val relay = if (bean.protocolVersion == 2 && bean.udp2rawEnabled) {
                                require(!forExport) { "FakeTCP requires the udp2raw binary bundled with NekoBox" }
                                require(profileList.size == 1) { "FakeTCP cannot be used inside a proxy chain" }
                                Udp2RawConfig.from(bean, tagOut, udp2raw.map { it.localPort }.toSet()).also(udp2raw::add)
                            } else null
                            buildSingBoxOutboundHysteriaBean(bean, relay?.localPort)
                        }

                        is TuicBean ->
                            buildSingBoxOutboundTuicBean(bean)

                        is SOCKSBean ->
                            buildSingBoxOutboundSocksBean(bean)

                        is ShadowsocksBean ->
                            buildSingBoxOutboundShadowsocksBean(bean)

                        is WireGuardBean ->
                            buildSingBoxWireGuardEndpoint(bean)

                        is SSHBean ->
                            buildSingBoxOutboundSSHBean(bean)

                        is AnyTLSBean ->
                            buildSingBoxOutboundAnyTLSBean(bean)

                        else -> throw IllegalStateException("can't reach")
                    }

                    // internal mux
                    if (!muxApplied) {
                        val muxObj = proxyEntity.singMux()
                        if (muxObj != null && muxObj.enabled) {
                            muxApplied = true
                            currentOutbound._hack_config_map["multiplex"] = muxObj.asMap()
                        }
                    }
                }

                // internal & external
                currentOutbound.apply {
                    // udp over tcp
                    try {
                        val sUoT = bean.javaClass.getField("sUoT").get(bean)
                        if (sUoT is Boolean && sUoT) {
                            _hack_config_map["udp_over_tcp"] = true
                        }
                    } catch (_: Exception) {
                    }

                    _hack_config_map["tag"] = tagOut

                    _hack_custom_config = bean.customOutboundJson
                }

                // External proxy need a dokodemo-door inbound to forward the traffic
                // For external proxy software, their traffic must goes to v2ray-core to use protected fd.
                bean.finalAddress = bean.serverAddress
                bean.finalPort = bean.serverPort
                if (bean.canMapping() && proxyEntity.needExternal()) {
                    // With ss protect, don't use mapping
                    var needExternal = true
                    if (index == profileList.lastIndex) {
                        val pluginId = when (bean) {
                            is HysteriaBean -> if (bean.protocolVersion == 1) "hysteria-plugin" else "hysteria2-plugin"
                            else -> ""
                        }
                        if (Plugins.isUsingMatsuriExe(pluginId)) {
                            needExternal = false
                        } else if (Plugins.getPluginExternal(pluginId) != null) {
                            throw Exception("You are using an unsupported $pluginId, please download the correct plugin.")
                        }
                    }
                    if (needExternal) {
                        val mappingPort = mkPort()
                        bean.finalAddress = LOCALHOST
                        bean.finalPort = mappingPort

                        inbounds.add(Inbound_DirectOptions().apply {
                            type = "direct"
                            listen = LOCALHOST
                            listen_port = mappingPort
                            tag = "$chainTag-mapping-${proxyEntity.id}"

                            route.rules.add(Rule_DefaultOptions().apply {
                                inbound = listOf(tag)
                                action = "route-options"
                                _hack_config_map["override_address"] = bean.serverAddress
                                _hack_config_map["override_port"] = bean.serverPort
                            })
                            pastInboundTag = tag

                            // no chain rule and not outbound, so need to set to direct
                            if (index == profileList.lastIndex) {
                                route.rules.add(Rule_DefaultOptions().apply {
                                    inbound = listOf(tag)
                                    outbound = TAG_DIRECT
                                })
                            }
                        })
                    }
                }

                if (bean is WireGuardBean) {
                    endpoints.add(currentOutbound)
                } else {
                    outbounds.add(currentOutbound)
                }
                pastOutbound = currentOutbound
                pastEntity = proxyEntity
            }

            trafficMap[chainTagOut] = chainTrafficSet.toList()
            return chainTagOut
        }

        // build outbounds
        if (buildSelector) {
            val list = group.id.let { SagerDatabase.proxyDao.getByGroup(it) }
            list.forEach {
                tagMap[it.id] = buildChain(it.id, it)
            }
            outbounds.add(0, Outbound_SelectorOptions().apply {
                type = "selector"
                tag = TAG_PROXY
                default_ = tagMap[proxy.id]
                outbounds = tagMap.values.toList()
            })
            route.final_ = TAG_PROXY
        } else {
            route.final_ = buildChain(0, proxy)
        }
        // build outbounds from route item
        extraProxies.forEach { (key, p) ->
            if (key !in tagMap) tagMap[key] = buildChain(key, p)
        }

        // Resolve names when the first IP constraint needs real addresses, including FakeIP flows.
        var resolvesDestination = DataStore.resolveDestination
        for (rule in extraRules) {
            if (rule.packages.isNotEmpty() && !isVPN) continue
            if (rule.packages.isNotEmpty()) PackageCache.awaitLoadSync()
            val uidList = rule.packages.mapNotNull { PackageCache[it]?.takeIf { uid -> uid >= 1000 } }.distinct()
            if (rule.packages.isNotEmpty() && uidList.isEmpty()) continue
            val target = when (val outId = rule.outbound) {
                0L -> route.final_
                -1L -> TAG_BYPASS
                -2L -> TAG_BLOCK
                proxy.id -> if (buildSelector) tagMap[proxy.id] else route.final_
                else -> tagMap[outId]
            }
            if (target.isNullOrBlank()) {
                Logs.w("Missing outbound for route rule ${rule.displayName()}")
                continue
            }
            val ruleSets = mutableListOf<RuleSet>()

            val ruleObj = Rule_DefaultOptions().apply {
                if (uidList.isNotEmpty()) {
                    user_id = uidList
                }
                if (rule.domains.isNotBlank()) {
                    makeSingBoxRule(rule.domains.listByLineOrComma(), false)
                }
                if (rule.ip.isNotBlank()) {
                    makeSingBoxRule(rule.ip.listByLineOrComma(), true)
                }

                if (rule_set != null) generateRuleSet(rule_set, ruleSets)

                if (rule.port.isNotBlank()) {
                    port = mutableListOf<Int>()
                    port_range = mutableListOf<String>()
                    rule.port.listByLineOrComma().map {
                        if (it.contains(":")) {
                            port_range.add(it)
                        } else {
                            it.toIntOrNull()?.apply { port.add(this) }
                        }
                    }
                }
                if (rule.sourcePort.isNotBlank()) {
                    source_port = mutableListOf<Int>()
                    source_port_range = mutableListOf<String>()
                    rule.sourcePort.listByLineOrComma().map {
                        if (it.contains(":")) {
                            source_port_range.add(it)
                        } else {
                            it.toIntOrNull()?.apply { source_port.add(this) }
                        }
                    }
                }
                if (rule.network.isNotBlank()) {
                    network = rule.network.listByLineOrComma()
                }
                if (rule.source.isNotBlank()) {
                    source_ip_cidr = rule.source.listByLineOrComma()
                }
                if (rule.protocol.isNotBlank()) {
                    protocol = rule.protocol.listByLineOrComma()
                }

                if (target == TAG_BLOCK) action = "reject" else outbound = target
                _hack_custom_config = rule.config
            }

            if (ruleObj.checkEmpty()) continue
            if (!resolvesDestination && rule.ip.isNotBlank()) {
                route.rules.add(Rule_DefaultOptions().apply {
                    inbound = clientInbounds
                    action = "resolve"
                })
                resolvesDestination = true
            }
            route.rules.add(ruleObj)
            route.rule_set.addAll(ruleSets)

            // Destination IP/port and protocol apply to the connection, not to its DNS lookup.
            if (rule.ip.isNotBlank() || rule.port.isNotBlank() || rule.sourcePort.isNotBlank() ||
                rule.source.isNotBlank() || rule.network.isNotBlank() || rule.protocol.isNotBlank() ||
                rule.config.isNotBlank() || ruleObj.rule_set.orEmpty().any { it.startsWith("rule-set:") }
            ) continue
            val dnsMatch = DNSRule_DefaultOptions().apply {
                if (uidList.isNotEmpty()) user_id = uidList
                if (rule.domains.isNotBlank()) makeSingBoxRule(rule.domains.listByLineOrComma())
            }
            if (!dnsMatch.checkEmpty()) {
                userDNSRuleList.add(target to dnsMatch)
            }
        }

        // 对 rule_set tag 去重
        if (route.rule_set != null) {
            route.rule_set = route.rule_set.distinctBy { it.tag }
        }

        val directStrategy = autoDnsDomainStrategy(SingBoxOptionsUtil.domainStrategy("dns-direct"))!!
        val remoteStrategy = autoDnsDomainStrategy(SingBoxOptionsUtil.domainStrategy("dns-remote"))!!
        val serverStrategy = SingBoxOptionsUtil.domainStrategy("server").ifEmpty {
            if (ipv6Mode == IPv6Mode.PREFER || ipv6Mode == IPv6Mode.ONLY) "prefer_ipv6" else "prefer_ipv4"
        }
        for (freedom in arrayOf(TAG_DIRECT, TAG_BYPASS)) outbounds.add(Outbound().apply {
            tag = freedom
            type = "direct"
            _hack_config_map["domain_resolver"] = mapOf("server" to "dns-direct", "strategy" to directStrategy)
        })
        configureDns(
            dns, route, directDNS, remoteDns, directStrategy, remoteStrategy, serverStrategy,
            if (enableDnsRouting) userDNSRuleList else emptyList(), forTest, useFakeDns,
            outbounds.filter { it.asMap()["type"] == "direct" }.mapNotNull { it.asMap()["tag"] as? String }.toSet(),
        )

        if (!forTest) {
            val preRouting = mutableListOf<Rule_DefaultOptions>()
            preRouting.add(Rule_DefaultOptions().apply {
                inbound = clientInbounds
                port = listOf(53)
                action = "hijack-dns"
            })
            if (needSniff) {
                preRouting.add(Rule_DefaultOptions().apply {
                    inbound = clientInbounds
                    action = "sniff"
                    if (DataStore.trafficSniffing == 2) _hack_config_map["override_destination"] = true
                })
                preRouting.add(Rule_DefaultOptions().apply {
                    inbound = clientInbounds
                    protocol = listOf("dns")
                    action = "hijack-dns"
                })
            }
            if (DataStore.resolveDestination) {
                preRouting.add(Rule_DefaultOptions().apply {
                    inbound = clientInbounds
                    action = "resolve"
                })
            }
            route.rules.addAll(0, preRouting)
            if (DataStore.bypassLanInCore) {
                route.rules.add(Rule_DefaultOptions().apply {
                    outbound = TAG_BYPASS
                    ip_is_private = true
                })
            } else {
                route.rules.add(Rule_DefaultOptions().apply {
                    ip_cidr = listOf("224.0.0.0/4", "ff00::/8")
                    action = "reject"
                })
            }
        }

        if (!forTest && (useFakeDns || DataStore.persistDnsCache)) {
            val cacheNamespace = java.security.MessageDigest.getInstance("SHA-256")
                .digest(gson.toJson(listOf(proxy.id, ipv6Mode, dns.asMap())).toByteArray(Charsets.UTF_8))
                .joinToString("") { "%02x".format(it.toInt() and 0xff) }
            experimental._hack_config_map["cache_file"] = mapOf(
                "enabled" to true,
                "cache_id" to cacheNamespace,
                "store_fakeip" to useFakeDns,
                "store_dns" to DataStore.persistDnsCache,
            )
        }
        if (!forTest) _hack_custom_config = DataStore.globalCustomConfig
    }.let {
        val configMap = it.asMap()
        Util.mergeJSON(configMap, proxy.requireBean().customConfigJson)
        ConfigBuildResult(
            gson.toJson(configMap),
            externalIndexMap,
            proxy.id,
            trafficMap,
            tagMap,
            if (buildSelector) group.id else -1L,
            udp2raw,
        )
    }

}
