package io.nekohasekai.sagernet.fmt.hysteria

import io.nekohasekai.sagernet.database.DataStore
import io.nekohasekai.sagernet.fmt.LOCALHOST
import io.nekohasekai.sagernet.ktx.*
import moe.matsuri.nb4a.SingBoxOptions
import moe.matsuri.nb4a.utils.listByLineOrComma
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import org.json.JSONObject
import java.io.File
import android.util.Base64


// hysteria://host:port?auth=123456&peer=sni.domain&insecure=1|0&upmbps=100&downmbps=100&alpn=hysteria&obfs=xplus&obfsParam=123456#remarks
fun parseHysteria1(url: String): HysteriaBean {
    val link = url.replace("hysteria://", "https://").toHttpUrlOrNull() ?: error(
        "invalid hysteria link $url"
    )
    return HysteriaBean().apply {
        protocolVersion = 1
        serverAddress = link.host
        serverPorts = link.port.toString()
        name = link.fragment

        link.queryParameter("mport")?.also {
            serverPorts = it
        }
        link.queryParameter("peer")?.also {
            sni = it
        }
        link.queryParameter("auth")?.takeIf { it.isNotBlank() }?.also {
            authPayloadType = HysteriaBean.TYPE_STRING
            authPayload = it
        }
        link.queryParameter("insecure")?.also {
            allowInsecure = it == "1" || it == "true"
        }
        link.queryParameter("upmbps")?.also {
            uploadMbps = it.toIntOrNull() ?: uploadMbps
        }
        link.queryParameter("downmbps")?.also {
            downloadMbps = it.toIntOrNull() ?: downloadMbps
        }
        link.queryParameter("alpn")?.also {
            alpn = it
        }
        link.queryParameter("obfsParam")?.also {
            obfuscation = it
        }
        link.queryParameter("protocol")?.also {
            when (it) {
                "faketcp" -> {
                    protocol = HysteriaBean.PROTOCOL_FAKETCP
                }

                "wechat-video" -> {
                    protocol = HysteriaBean.PROTOCOL_WECHAT_VIDEO
                }
            }
        }
    }
}

// hysteria2://[auth@]hostname[:port]/?[key=value]&[key=value]...
fun parseHysteria2(url: String): HysteriaBean {
    val body = url.substringAfter("://")
    val authority = body.takeWhile { it !in "/?#" }
    val hostPort = authority.substringAfterLast('@')
    val portSpec = hostPort.substringAfterLast(':', "")
    val portsInAuthority = portSpec.takeIf { (',' in it || '-' in it) && !hostPort.endsWith(']') }
    val httpsUrl = if (portsInAuthority == null) {
        "https://$body"
    } else {
        "https://" + authority.removeSuffix(portSpec) + getFirstPort(portSpec) + body.drop(authority.length)
    }
    val link = httpsUrl.toHttpUrlOrNull() ?: error("Invalid Hysteria 2 link")
    return HysteriaBean().apply {
        protocolVersion = 2
        serverAddress = link.host
        serverPorts = portsInAuthority ?: link.port.toString()
        authPayload = if (link.password.isNotBlank()) {
            link.username + ":" + link.password
        } else {
            link.username
        }
        name = link.fragment

        link.queryParameter("mport")?.also {
            serverPorts = it
        }
        link.queryParameter("sni")?.also {
            sni = it
        }
        link.queryParameter("insecure")?.also {
            allowInsecure = it == "1" || it == "true"
        }
        link.queryParameter("upmbps")?.toIntOrNull()?.takeIf { it > 0 }?.let {
            uploadMbps = it
        }
        link.queryParameter("downmbps")?.toIntOrNull()?.takeIf { it > 0 }?.let {
            downloadMbps = it
        }
        link.queryParameter("obfs-password")?.also {
            obfuscation = it
        }
        link.queryParameter("obfs")?.takeIf { it.isNotBlank() }?.also {
            obfuscationType = it
        }
        link.queryParameter("pinSHA256")?.also {
            pinSHA256 = it
        }
        if (link.queryParameter("transport") == "udp2raw-faketcp") {
            udp2rawEnabled = true
            udp2rawKey = link.queryParameter("udp2raw-key").orEmpty()
        }
    }
}

fun HysteriaBean.toUri(): String {
    var un = ""
    var pw = ""
    if (protocolVersion == 2) {
        if (authPayload.contains(":")) {
            un = authPayload.substringBefore(":")
            pw = authPayload.substringAfter(":")
        } else {
            un = authPayload
        }
    }
    //
    val builder = linkBuilder()
        .host(serverAddress)
        .port(getFirstPort(serverPorts))
        .username(un)
        .password(pw)
    if (protocolVersion == 2 && udp2rawEnabled) {
        builder.addQueryParameter("transport", "udp2raw-faketcp")
        builder.addQueryParameter("udp2raw-key", udp2rawKey)
    }
    if (isMultiPort(displayAddress())) {
        builder.addQueryParameter("mport", serverPorts)
    }
    if (name.isNotBlank()) {
        builder.encodedFragment(name.urlSafe())
    }
    if (allowInsecure) {
        builder.addQueryParameter("insecure", "1")
    }
    if (protocolVersion == 1) {
        if (sni.isNotBlank()) {
            builder.addQueryParameter("peer", sni)
        }
        if (authPayload.isNotBlank()) {
            builder.addQueryParameter("auth", authPayload)
        }
        builder.addQueryParameter("upmbps", "$uploadMbps")
        builder.addQueryParameter("downmbps", "$downloadMbps")
        if (alpn.isNotBlank()) {
            builder.addQueryParameter("alpn", alpn)
        }
        if (obfuscation.isNotBlank()) {
            builder.addQueryParameter("obfs", "xplus")
            builder.addQueryParameter("obfsParam", obfuscation)
        }
        when (protocol) {
            HysteriaBean.PROTOCOL_FAKETCP -> {
                builder.addQueryParameter("protocol", "faketcp")
            }

            HysteriaBean.PROTOCOL_WECHAT_VIDEO -> {
                builder.addQueryParameter("protocol", "wechat-video")
            }
        }
    } else {
        if (sni.isNotBlank()) {
            builder.addQueryParameter("sni", sni)
        }
        if (obfuscation.isNotBlank()) {
            builder.addQueryParameter("obfs", obfuscationType)
            builder.addQueryParameter("obfs-password", obfuscation)
        }
        if (pinSHA256.isNotBlank()) {
            builder.addQueryParameter("pinSHA256", pinSHA256)
        }
        if (uploadMbps > 0) builder.addQueryParameter("upmbps", uploadMbps.toString())
        if (downloadMbps > 0) builder.addQueryParameter("downmbps", downloadMbps.toString())
    }
    return builder.toLink(if (protocolVersion == 2) "hy2" else "hysteria")
}

fun JSONObject.parseHysteria1Json(): HysteriaBean {
    // TODO parse HY2 JSON+YAML
    return HysteriaBean().apply {
        protocolVersion = 1
        serverAddress = optString("server").substringBeforeLast(":")
        serverPorts = optString("server").substringAfterLast(":")
        uploadMbps = getIntNya("up_mbps")
        downloadMbps = getIntNya("down_mbps")
        obfuscation = getStr("obfs")
        getStr("auth")?.also {
            authPayloadType = HysteriaBean.TYPE_BASE64
            authPayload = it
        }
        getStr("auth_str")?.also {
            authPayloadType = HysteriaBean.TYPE_STRING
            authPayload = it
        }
        getStr("protocol")?.also {
            when (it) {
                "faketcp" -> {
                    protocol = HysteriaBean.PROTOCOL_FAKETCP
                }

                "wechat-video" -> {
                    protocol = HysteriaBean.PROTOCOL_WECHAT_VIDEO
                }
            }
        }
        sni = getStr("server_name")
        alpn = getStr("alpn")
        allowInsecure = getBool("insecure")

        streamReceiveWindow = getIntNya("recv_window_conn")
        connectionReceiveWindow = getIntNya("recv_window")
        disableMtuDiscovery = getBool("disable_mtu_discovery")
    }
}

fun HysteriaBean.buildHysteria1Config(port: Int, cacheFile: (() -> File)?): String {
    if (protocolVersion != 1) {
        throw Exception("error version: $protocolVersion")
    }
    return JSONObject().apply {
        put("server", displayAddress())
        when (protocol) {
            HysteriaBean.PROTOCOL_FAKETCP -> {
                put("protocol", "faketcp")
            }

            HysteriaBean.PROTOCOL_WECHAT_VIDEO -> {
                put("protocol", "wechat-video")
            }
        }
        put("up_mbps", uploadMbps)
        put("down_mbps", downloadMbps)
        put(
            "socks5", JSONObject(
                mapOf(
                    "listen" to "$LOCALHOST:$port",
                )
            )
        )
        put("retry", 5)
        put("fast_open", true)
        put("lazy_start", true)
        put("obfs", obfuscation)
        when (authPayloadType) {
            HysteriaBean.TYPE_BASE64 -> put("auth", authPayload)
            HysteriaBean.TYPE_STRING -> put("auth_str", authPayload)
        }
        if (sni.isBlank() && finalAddress == LOCALHOST && !serverAddress.isIpAddress()) {
            sni = serverAddress
        }
        if (sni.isNotBlank()) {
            put("server_name", sni)
        }
        if (alpn.isNotBlank()) put("alpn", alpn)
        if (caText.isNotBlank() && cacheFile != null) {
            val caFile = cacheFile()
            caFile.writeText(caText)
            put("ca", caFile.absolutePath)
        }

        if (allowInsecure) put("insecure", true)
        if (streamReceiveWindow > 0) put("recv_window_conn", streamReceiveWindow)
        if (connectionReceiveWindow > 0) put("recv_window", connectionReceiveWindow)
        if (disableMtuDiscovery) put("disable_mtu_discovery", true)

        put("hop_interval", hopInterval)
    }.toStringPretty()
}

fun isMultiPort(hyAddr: String): Boolean {
    if (!hyAddr.contains(":")) return false
    val p = hyAddr.substringAfterLast(":")
    if (p.contains("-") || p.contains(",")) return true
    return false
}

fun getFirstPort(portStr: String): Int {
    return portStr.substringBefore(',').substringBefore(':').substringBefore('-')
        .trim().toIntOrNull()?.takeIf { it in 1..65535 } ?: 443
}

fun HysteriaBean.canUseSingBox(): Boolean {
    if (protocol != HysteriaBean.PROTOCOL_UDP) return false
    return true
}

fun buildSingBoxOutboundHysteriaBean(
    bean: HysteriaBean, udp2rawLocalPort: Int? = null,
): SingBoxOptions.SingBoxOption {
    return when (bean.protocolVersion) {
        1 -> SingBoxOptions.Outbound_HysteriaOptions().apply {
            type = "hysteria"
            server = bean.serverAddress
            val port = bean.serverPorts.toIntOrNull()
            if (port != null) {
                server_port = port
            } else {
                server_ports = hopPortsToSingboxList(bean.serverPorts)
            }
            hop_interval = "${bean.hopInterval}s"
            up_mbps = bean.uploadMbps
            down_mbps = bean.downloadMbps
            obfs = bean.obfuscation
            if (bean.disableMtuDiscovery) _hack_config_map["disable_path_mtu_discovery"] = true
            when (bean.authPayloadType) {
                HysteriaBean.TYPE_BASE64 -> auth = bean.authPayload
                HysteriaBean.TYPE_STRING -> auth_str = bean.authPayload
            }
            if (bean.streamReceiveWindow > 0) {
                recv_window_conn = bean.streamReceiveWindow.toLong()
            }
            if (bean.connectionReceiveWindow > 0) {
                recv_window = bean.connectionReceiveWindow.toLong()
            }
            tls = SingBoxOptions.OutboundTLSOptions().apply {
                if (bean.sni.isNotBlank()) {
                    server_name = bean.sni
                }
                if (bean.alpn.isNotBlank()) {
                    alpn = bean.alpn.listByLineOrComma()
                }
                if (bean.caText.isNotBlank()) {
                    certificate = bean.caText
                }
                insecure = bean.allowInsecure || DataStore.globalAllowInsecure
                enabled = true
            }
        }

        2 -> SingBoxOptions.Outbound_Hysteria2Options().apply {
            type = "hysteria2"
            server = if (udp2rawLocalPort == null) bean.serverAddress else LOCALHOST
            val port = udp2rawLocalPort ?: bean.serverPorts.toIntOrNull()
            if (port != null) {
                require(port in 1..65535) { "Invalid Hysteria 2 port" }
                server_port = port
            } else {
                server_ports = hopPortsToSingboxList(bean.serverPorts)
                require(bean.hopInterval > 0) { "Hysteria 2 hop interval must be positive" }
                hop_interval = "${bean.hopInterval}s"
                if (bean.hopIntervalMax > 0) {
                    require(bean.hopIntervalMax >= bean.hopInterval) { "Maximum hop interval is less than the minimum" }
                    _hack_config_map["hop_interval_max"] = "${bean.hopIntervalMax}s"
                }
            }
            if (bean.bbrProfile != "standard") _hack_config_map["bbr_profile"] = bean.bbrProfile
            if (bean.disableChromeParrot) _hack_config_map["disable_chrome_parrot"] = true
            up_mbps = bean.uploadMbps
            down_mbps = bean.downloadMbps
            if (bean.obfuscation.isNotBlank()) {
                obfs = SingBoxOptions.Hysteria2Obfs().apply {
                    type = bean.obfuscationType
                    password = bean.obfuscation
                }
            }
            if (bean.disableMtuDiscovery || udp2rawLocalPort != null) {
                _hack_config_map["disable_path_mtu_discovery"] = true
            }
            password = bean.authPayload
            tls = SingBoxOptions.OutboundTLSOptions().apply {
                if (bean.sni.isNotBlank()) {
                    server_name = bean.sni
                }
                if (udp2rawLocalPort != null && bean.sni.isBlank()) server_name = bean.serverAddress
                alpn = listOf("h3")
                if (bean.pinSHA256.isNotBlank()) {
                    val fingerprint = bean.pinSHA256.trim().replace(":", "")
                    require(fingerprint.matches(Regex("[a-fA-F0-9]{64}"))) {
                        "Invalid Hysteria 2 SHA-256 certificate fingerprint"
                    }
                    val pin = ByteArray(32) { index ->
                        fingerprint.substring(index * 2, index * 2 + 2).toInt(16).toByte()
                    }
                    _hack_config_map["certificate_sha256"] = listOf(
                        Base64.encodeToString(pin, Base64.NO_WRAP)
                    )
                }
                if (bean.caText.isNotBlank()) {
                    certificate = bean.caText
                }
                insecure = bean.allowInsecure || DataStore.globalAllowInsecure
                enabled = true
            }
        }

        else -> error("error_version $bean.protocolVersion")
    }
}

fun hopPortsToSingboxList(s: String): List<String> {
    return s.split(',').map { item ->
        val range = item.trim().replace('-', ':')
        val single = range.toIntOrNull()
        if (single != null) {
            require(single in 1..65535) { "Invalid Hysteria port: $single" }
            "$single:$single"
        } else {
            val parts = range.split(':', limit = 2)
            val first = parts.first().let { if (it.isEmpty()) 1 else it.toIntOrNull() }
            val last = parts.getOrNull(1)?.let { if (it.isEmpty()) 65535 else it.toIntOrNull() }
            require(first != null && last != null && first in 1..65535 && last in first..65535) {
                "Invalid Hysteria port range: $item"
            }
            "$first:$last"
        }
    }
}
