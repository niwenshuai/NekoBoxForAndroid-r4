package io.nekohasekai.sagernet.fmt

import io.nekohasekai.sagernet.fmt.hysteria.HysteriaBean
import java.net.DatagramSocket
import java.net.InetSocketAddress

class Udp2RawConfig private constructor(
    val remoteHost: String,
    private val remotePortText: String,
    val localPort: Int,
    val outboundTag: String,
    val key: String,
) {
    fun validate(): Int {
        require(key.matches(Regex("[A-Za-z0-9_.+@=-]{1,128}"))) {
            "Missing or invalid udp2raw transport key"
        }
        return requireNotNull(remotePortText.toIntOrNull()?.takeIf { it in 1..65535 }) {
            "FakeTCP requires a single TCP port"
        }
    }

    companion object {
        fun from(bean: HysteriaBean, outboundTag: String, reservedPorts: Set<Int>): Udp2RawConfig {
            var localPort: Int
            do {
                localPort = DatagramSocket(InetSocketAddress(LOCALHOST, 0)).use { it.localPort }
            } while (localPort in reservedPorts)
            return Udp2RawConfig(bean.serverAddress, bean.serverPorts, localPort, outboundTag, bean.udp2rawKey)
        }
    }
}
