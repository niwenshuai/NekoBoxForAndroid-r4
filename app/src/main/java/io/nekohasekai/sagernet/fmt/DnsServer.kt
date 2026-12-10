package io.nekohasekai.sagernet.fmt

import io.nekohasekai.sagernet.bg.VpnService
import io.nekohasekai.sagernet.database.DataStore
import io.nekohasekai.sagernet.ktx.isIpAddress
import moe.matsuri.nb4a.SingBoxOptions.DNSOptions
import moe.matsuri.nb4a.SingBoxOptions.DNSRule_DefaultOptions
import moe.matsuri.nb4a.SingBoxOptions.RouteOptions
import moe.matsuri.nb4a.SingBoxOptions.DNSServerOptions
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

internal fun buildDnsServer(
    value: String, serverTag: String, resolver: String?, outbound: String?,
): DNSServerOptions = DNSServerOptions().apply {
    tag = serverTag
    if (value == "local" || value == "local://") {
        require(outbound == null) { "Remote DNS cannot use the Android system resolver" }
        _hack_config_map["type"] = "local"
        return@apply
    }

    val type = value.substringBefore("://", "udp").lowercase()
    require(type in setOf("udp", "tcp", "tls", "https", "quic", "h3")) {
        "Unsupported DNS transport: $type"
    }
    val address = value.substringAfter("://", value)
    val authority = if (address.isIpAddress() && !address.startsWith("[") && ':' in address) {
        "[$address]"
    } else address
    val url = ("https://" + authority).toHttpUrlOrNull() ?: error("Invalid DNS server: $serverTag")
    _hack_config_map["type"] = type
    _hack_config_map["server"] = url.host
    require(url.username.isEmpty() && url.password.isEmpty() && url.fragment == null) {
        "DNS server must not contain credentials or a fragment"
    }
    val port = authority.substringBefore('/').substringBefore('?')
        .substringAfterLast(':', "").toIntOrNull() ?: 0
    if (port > 0) _hack_config_map["server_port"] = port
    if (type == "https" || type == "h3") {
        if (url.encodedPath != "/" || url.encodedQuery != null) {
            _hack_config_map["path"] = url.encodedPath + (url.encodedQuery?.let { "?$it" } ?: "")
        }
    }
    if (resolver != null && !url.host.isIpAddress()) {
        _hack_config_map["domain_resolver"] = resolver
    }
    if (outbound != null) detour = outbound
}

/** Keep each DNS fallback within its original direct or proxied path. */
internal fun configureDns(
    dns: DNSOptions,
    route: RouteOptions,
    directServers: List<String>,
    remoteServers: List<String>,
    directStrategy: String,
    remoteStrategy: String,
    serverStrategy: String,
    userRules: List<Pair<String, DNSRule_DefaultOptions>>,
    forTest: Boolean,
    fakeIp: Boolean,
    directOutbounds: Set<String>,
) {
    val direct = directServers.distinct()
    val remote = remoteServers.distinct()
    require(direct.isNotEmpty()) { "No direct DNS server configured" }
    if (!forTest) {
        require(remote.isNotEmpty()) { "No remote DNS server configured" }
        require(remote.none { it == "local" || it == "local://" }) {
            "Remote DNS cannot use the Android system resolver"
        }
    }

    val servers = dns.servers
    val rules = dns.rules
    servers.add(buildDnsServer("local", "dns-local", null, null))

    fun addServers(urls: List<String>, tag: String, resolver: String, outbound: String?): List<String> =
        urls.mapIndexed { index, value ->
            val serverTag = if (index == 0) tag else "$tag-${index + 1}"
            servers.add(buildDnsServer(value, serverTag, resolver, outbound))
            serverTag
        }

    val directTags = addServers(direct, "dns-direct", "dns-local", null)
    route._hack_config_map["default_domain_resolver"] = mapOf(
        "server" to directTags.first(),
        "strategy" to serverStrategy,
    )
    dns.strategy = if (forTest) directStrategy else remoteStrategy
    dns.final_ = directTags.first()
    if (forTest) return

    val defaultOutbound = route.final_
    val remoteTags = addServers(
        remote, "dns-remote", directTags.first(), defaultOutbound.takeUnless { it in directOutbounds },
    )
    dns.final_ = remoteTags.last()
    val tagsByOutbound = mutableMapOf(defaultOutbound to remoteTags)

    fun addDnsRule(match: Map<String, Any>, vararg action: Pair<String, Any>) {
        rules.add(DNSRule_DefaultOptions().apply {
            _hack_config_map.putAll(match)
            _hack_config_map.putAll(action)
        })
    }

    fun applyFamily(match: Map<String, Any>, strategy: String) {
        val ignored = when (strategy) {
            "ipv4_only" -> "AAAA"
            "ipv6_only" -> "A"
            else -> return
        }
        addDnsRule(match + ("query_type" to listOf(ignored)), "action" to "predefined", "rcode" to "NOERROR")
    }

    fun routeQueries(match: Map<String, Any>, tags: List<String>, strategy: String) {
        applyFamily(match, strategy)
        for (tag in tags.dropLast(1)) {
            addDnsRule(match, "action" to "evaluate", "server" to tag)
            for (rcode in listOf("NOERROR", "NXDOMAIN")) {
                addDnsRule(match, "action" to "respond", "match_response" to true, "response_rcode" to rcode)
            }
        }
        addDnsRule(match, "server" to tags.last())
    }

    val all = mapOf("domain_regex" to listOf(".*"))
    if (DataStore.stripDnsClientSubnet) {
        addDnsRule(all, "action" to "route-options", "remove_client_subnet" to true)
    }
    DataStore.dnsTimeoutSeconds.toIntOrNull()?.takeIf { it in 1..120 }?.let {
        dns._hack_config_map["timeout"] = "${it}s"
    }
    if (DataStore.optimisticDnsCache) dns._hack_config_map["optimistic"] = true

    for ((outbound, match) in userRules) {
        val conditions = match.asMap()
        when {
            outbound == TAG_BLOCK ->
                addDnsRule(conditions, "action" to "predefined", "rcode" to "NOERROR")
            outbound == TAG_BYPASS || outbound in directOutbounds -> routeQueries(conditions, directTags, directStrategy)
            else -> {
                val tags = tagsByOutbound.getOrPut(outbound) {
                    addServers(remote, "dns-outbound-${tagsByOutbound.size}", directTags.first(), outbound)
                }
                routeQueries(conditions, tags, remoteStrategy)
            }
        }
    }

    if (fakeIp) {
        servers.add(DNSServerOptions().apply {
            tag = "dns-fake"
            _hack_config_map["type"] = "fakeip"
            _hack_config_map["inet4_range"] = "${VpnService.FAKEDNS_VLAN4_CLIENT}/15"
            _hack_config_map["inet6_range"] = "${VpnService.FAKEDNS_VLAN6_CLIENT}/18"
        })
        val tun = mapOf("inbound" to listOf("tun-in"))
        applyFamily(tun, remoteStrategy)
        addDnsRule(tun + ("query_type" to listOf("A", "AAAA")), "server" to "dns-fake", "disable_cache" to true)
    }
    routeQueries(all, remoteTags, remoteStrategy)
}
