package io.nekohasekai.sagernet.fmt.wireguard

import moe.matsuri.nb4a.SingBoxOptions
import moe.matsuri.nb4a.utils.Util
import moe.matsuri.nb4a.utils.listByLineOrComma

fun genReserved(anyStr: String): String {
    try {
        val list = anyStr.listByLineOrComma()
        val ba = ByteArray(3)
        if (list.size == 3) {
            list.forEachIndexed { index, s ->
                val i = s
                    .replace("[", "")
                    .replace("]", "")
                    .replace(" ", "")
                    .toIntOrNull() ?: return anyStr
                ba[index] = i.toByte()
            }
            return Util.b64EncodeOneLine(ba)
        } else {
            return anyStr
        }
    } catch (e: Exception) {
        return anyStr
    }
}

fun buildSingBoxWireGuardEndpoint(bean: WireGuardBean): SingBoxOptions.CustomSingBoxOption {
    val peer = mutableMapOf<String, Any>(
        "address" to bean.serverAddress,
        "port" to bean.serverPort,
        "public_key" to bean.peerPublicKey,
        "allowed_ips" to listOf("0.0.0.0/0", "::/0"),
    )
    if (bean.peerPreSharedKey.isNotBlank()) peer["pre_shared_key"] = bean.peerPreSharedKey
    if (bean.reserved.isNotBlank()) {
        val reserved = android.util.Base64.decode(genReserved(bean.reserved), android.util.Base64.DEFAULT)
        require(reserved.size == 3) { "WireGuard reserved must contain three bytes" }
        peer["reserved"] = reserved.map { it.toInt() and 0xff }
    }
    return SingBoxOptions.CustomSingBoxOption("{}").apply {
        _hack_config_map["type"] = "wireguard"
        _hack_config_map["address"] = bean.localAddress.listByLineOrComma()
        _hack_config_map["private_key"] = bean.privateKey
        _hack_config_map["mtu"] = bean.mtu
        _hack_config_map["peers"] = listOf(peer)
    }
}
