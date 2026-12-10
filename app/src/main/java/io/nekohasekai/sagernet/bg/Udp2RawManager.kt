package io.nekohasekai.sagernet.bg

import io.nekohasekai.sagernet.fmt.Udp2RawConfig
import io.nekohasekai.sagernet.ktx.Logs
import kotlinx.coroutines.runBlocking
import libcore.UDP2RawDialer
import java.io.Closeable

internal class Udp2RawManager(configs: List<Udp2RawConfig>, private val resetOutbound: (String) -> Unit) :
    UDP2RawDialer, Closeable {
    private class Relay(val config: Udp2RawConfig) {
        var session: Udp2RawSession? = null
        var sourcePort = 0
    }

    private val relays = configs.associate { it.localPort to Relay(it) }
    @Volatile private var closed = false

    override fun prepareUDP2Raw(port: Int) {
        val relay = relays[port] ?: return
        synchronized(relay) {
            check(!closed) { "udp2raw transport is closed" }
            if (relay.session?.isAlive() == true) return
            relay.session?.close()
            relay.session = null

            val session = runBlocking { Udp2RawSession.start(relay.config, relay.sourcePort) }
            relay.sourcePort = session.sourcePort
            if (closed) {
                session.close()
                error("udp2raw transport is closed")
            }
            relay.session = session
            session.watch {
                val unexpected = synchronized(relay) {
                    if (relay.session !== session) false else {
                        relay.session = null
                        session.close()
                        !closed
                    }
                }
                if (unexpected) {
                    Logs.w("udp2raw exited; the affected outbound will reconnect on its next request")
                    runCatching { resetOutbound(relay.config.outboundTag) }.onFailure(Logs::w)
                }
            }
        }
    }

    private fun stop(relay: Relay): Boolean = synchronized(relay) {
        val session = relay.session ?: return@synchronized false
        relay.session = null
        session.close()
        true
    }

    fun rebind() {
        if (closed) return
        for (relay in relays.values) {
            if (stop(relay) && !closed) resetOutbound(relay.config.outboundTag)
        }
    }

    override fun close() {
        closed = true
        relays.values.forEach(::stop)
    }
}
