package io.nekohasekai.sagernet.bg

import android.os.SystemClock
import io.nekohasekai.sagernet.fmt.Udp2RawConfig
import io.nekohasekai.sagernet.ktx.Logs
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.runBlocking
import libcore.UDP2RawDialer
import java.io.Closeable

internal class Udp2RawManager(configs: List<Udp2RawConfig>, private val resetOutbound: (String) -> Unit) :
    UDP2RawDialer, Closeable {
    private companion object {
        const val MIN_RESTART_INTERVAL_MS = 2_000L
    }

    private class Relay(val config: Udp2RawConfig) {
        var session: Udp2RawSession? = null
        var sourcePort = 0
        var startedAt = 0L
    }

    private val relays = configs.associate { it.localPort to Relay(it) }
    private val pendingStarts = SupervisorJob()
    @Volatile private var closed = false

    override fun managesUDP2Raw(port: Int): Boolean = port in relays

    override fun prepareUDP2Raw(port: Int) {
        val relay = relays[port] ?: return
        synchronized(relay) {
            check(!closed) { "udp2raw transport is closed" }
            val previous = relay.session
            // sing-quic serializes new handshakes. Recycle an old relay even if its process
            // is alive, since its TCP tuple can have stopped receiving replies.
            if (previous?.isAlive() == true &&
                SystemClock.elapsedRealtime() - relay.startedAt < MIN_RESTART_INTERVAL_MS
            ) return
            relay.session = null
            previous?.close()

            var prepared: Udp2RawSession? = null
            val session = try {
                runBlocking(pendingStarts + Dispatchers.IO) {
                    Udp2RawSession.start(relay.config, relay.sourcePort).also { prepared = it }
                }
            } catch (e: CancellationException) {
                // A completed handshake can race with cancellation before runBlocking returns.
                prepared?.close()
                throw e
            }
            relay.sourcePort = session.sourcePort
            if (closed) {
                session.close()
                error("udp2raw transport is closed")
            }
            relay.session = session
            relay.startedAt = SystemClock.elapsedRealtime()
            if (previous != null) Logs.i("Recreated the FakeTCP session for a new Hysteria 2 connection")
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
        pendingStarts.cancel()
        relays.values.forEach(::stop)
    }
}
