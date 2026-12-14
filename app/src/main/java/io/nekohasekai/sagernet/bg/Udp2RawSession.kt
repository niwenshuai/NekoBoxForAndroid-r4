package io.nekohasekai.sagernet.bg

import android.net.InetAddresses
import android.net.Network
import android.os.Build
import io.nekohasekai.sagernet.IPv6Mode
import io.nekohasekai.sagernet.R
import io.nekohasekai.sagernet.SagerNet
import io.nekohasekai.sagernet.database.DataStore
import io.nekohasekai.sagernet.fmt.Udp2RawConfig
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runInterruptible
import moe.matsuri.nb4a.net.LocalResolverImpl
import java.io.Closeable
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.net.IDN
import java.net.Inet4Address
import java.net.InetAddress
import java.net.ServerSocket
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit

internal class Udp2RawSession private constructor(
    private val lifetime: RandomAccessFile,
    val sourcePort: Int,
) : Closeable {
    private var supervisor: Process? = null

    fun isAlive(): Boolean = supervisor?.isAlive == true

    fun watch(onExit: () -> Unit) {
        val process = checkNotNull(supervisor)
        Thread({
            process.waitFor()
            onExit()
        }, "udp2raw-exit").apply { isDaemon = true }.start()
    }

    override fun close() {
        // The native event loop checks this lock and cleans up even if Android kills the app.
        runCatching { lifetime.close() }
        runCatching { supervisor?.outputStream?.close() }
        runCatching {
            supervisor?.let { if (!it.waitFor(2, TimeUnit.SECONDS)) it.destroy() }
        }
    }

    companion object {
        private fun quoteForShell(value: String): String =
            "'" + value.replace("'", "'\\''") + "'"

        private class UnreachableRemote : IOException()

        private fun resolve(binary: File, network: Network, host: String): List<InetAddress> {
            // Android can send DNS from the app UID into its own VPN even with a physical network selected.
            val command = listOf(binary.absolutePath, "--neko-resolve", network.networkHandle.toString(), IDN.toASCII(host))
                .joinToString(" ", transform = ::quoteForShell)
            val process = startRoot(command)
            val resolution = FutureTask {
                val addresses = process.inputStream.bufferedReader().useLines { lines ->
                    lines.filter(InetAddresses::isNumericAddress).map(InetAddresses::parseNumericAddress).toList()
                }
                process.waitFor() to addresses
            }
            Thread(resolution, "udp2raw-resolve").apply { isDaemon = true }.start()
            return try {
                val (status, addresses) = resolution.get(25, TimeUnit.SECONDS)
                check(status == 0) { SagerNet.application.getString(R.string.udp2raw_root_required) }
                addresses
            } finally {
                process.destroy()
            }
        }

        private fun startRoot(command: String): Process = try {
            ProcessBuilder("su", "-c", command).redirectErrorStream(true).start()
        } catch (e: IOException) {
            throw IOException(SagerNet.application.getString(R.string.udp2raw_root_required), e)
        }

        suspend fun start(config: Udp2RawConfig, previousSourcePort: Int): Udp2RawSession = runInterruptible(Dispatchers.IO) {
            val port = config.validate()
            val app = SagerNet.application
            val binary = File(app.applicationInfo.nativeLibraryDir, "libudp2raw_exec.so")
            check(Build.VERSION.SDK_INT >= 29 && binary.canExecute()) {
                app.getString(R.string.udp2raw_device_unsupported)
            }
            val network = LocalResolverImpl.underlyingNetwork()
            val host = config.remoteHost.removeSurrounding("[", "]")
            val addresses = if (InetAddresses.isNumericAddress(host)) {
                listOf(InetAddresses.parseNumericAddress(host))
            } else {
                resolve(binary, network ?: error(app.getString(R.string.udp2raw_failed)), host)
            }
            val preferIPv6 = DataStore.ipv6Mode >= IPv6Mode.PREFER
            val candidates = addresses
                .filterNot { it.isLoopbackAddress || it.isAnyLocalAddress || it.isMulticastAddress || it.isLinkLocalAddress }
                .distinctBy { it is Inet4Address }
                .sortedBy { (it is Inet4Address) == preferIPv6 }
            val interfaceName = network?.let(SagerNet.connectivity::getLinkProperties)?.interfaceName.orEmpty()
            val script = app.assets.open("udp2raw/session.sh").bufferedReader().use { it.readText() }
            for (address in candidates) {
                val remote = checkNotNull(address.hostAddress).substringBefore('%')
                try {
                    return@runInterruptible startRemote(config, previousSourcePort, port, binary, script, interfaceName, remote)
                } catch (_: UnreachableRemote) {
                    // The other family may have a route even when this one cannot reach the peer.
                }
            }
            error(app.getString(R.string.udp2raw_failed))
        }

        private fun startRemote(
            config: Udp2RawConfig,
            previousSourcePort: Int,
            port: Int,
            binary: File,
            script: String,
            interfaceName: String,
            remote: String,
        ): Udp2RawSession {
            val app = SagerNet.application
            // Keep the loopback listener stable while giving each raw TCP session a fresh tuple.
            var sourcePort: Int
            do {
                sourcePort = ServerSocket(0).use { it.localPort }
            } while (sourcePort == config.localPort || sourcePort == previousSourcePort)
            val lease = File.createTempFile("udp2raw-", ".lock", app.cacheDir)
            val lifetime = RandomAccessFile(lease, "rw")
            val session = Udp2RawSession(lifetime, sourcePort)
            try {
                lifetime.channel.lock()
                val command = listOf(
                    "/system/bin/sh", "-c", script, "neko-udp2raw", binary.absolutePath,
                    remote, port.toString(), config.localPort.toString(),
                    android.os.Process.myPid().toString(), lease.absolutePath, interfaceName, sourcePort.toString(),
                ).joinToString(" ", transform = ::quoteForShell)
                val process = startRoot(command)
                session.supervisor = process
                process.outputStream.write((config.key + "\n").toByteArray(Charsets.UTF_8))
                process.outputStream.flush()
                val startup = FutureTask {
                    process.inputStream.bufferedReader().useLines { lines ->
                        lines.firstOrNull { it == "READY" || it.startsWith("ERROR ") }
                    }
                }
                Thread(startup, "udp2raw-start").apply { isDaemon = true }.start()
                return when (startup.get(30, TimeUnit.SECONDS)) {
                    "READY" -> session
                    null, "ERROR ROOT" -> error(app.getString(R.string.udp2raw_root_required))
                    "ERROR NETWORK", "ERROR HANDSHAKE" -> throw UnreachableRemote()
                    else -> error(app.getString(R.string.udp2raw_failed))
                }
            } catch (e: Exception) {
                session.close()
                throw e
            } finally {
                lease.delete()
            }
        }
    }
}
