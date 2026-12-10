package io.nekohasekai.sagernet.bg

import android.os.Build
import io.nekohasekai.sagernet.R
import io.nekohasekai.sagernet.SagerNet
import io.nekohasekai.sagernet.fmt.Udp2RawConfig
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runInterruptible
import java.io.Closeable
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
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
        runCatching { supervisor?.waitFor(2, TimeUnit.SECONDS) }
    }

    companion object {
        private fun quoteForShell(value: String): String =
            "'" + value.replace("'", "'\\''") + "'"

        suspend fun start(config: Udp2RawConfig, previousSourcePort: Int): Udp2RawSession = runInterruptible(Dispatchers.IO) {
            val port = config.validate()
            val app = SagerNet.application
            val binary = File(app.applicationInfo.nativeLibraryDir, "libudp2raw_exec.so")
            check(Build.VERSION.SDK_INT >= 29 && binary.canExecute()) {
                app.getString(R.string.udp2raw_device_unsupported)
            }
            val addresses = SagerNet.underlyingNetwork?.getAllByName(config.remoteHost)
                ?: InetAddress.getAllByName(config.remoteHost)
            val remote = addresses.filterIsInstance<Inet4Address>()
                .firstOrNull { !it.isLoopbackAddress && !it.isAnyLocalAddress && !it.isMulticastAddress }
                ?.hostAddress ?: error("FakeTCP requires a remote IPv4 address")
            val script = app.assets.open("udp2raw/session.sh").bufferedReader().use { it.readText() }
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
                val interfaceName = SagerNet.underlyingNetwork
                    ?.let(SagerNet.connectivity::getLinkProperties)?.interfaceName.orEmpty()
                val command = listOf(
                    "/system/bin/sh", "-c", script, "neko-udp2raw", binary.absolutePath,
                    remote, port.toString(), config.localPort.toString(),
                    android.os.Process.myPid().toString(), lease.absolutePath, interfaceName, sourcePort.toString(),
                ).joinToString(" ", transform = ::quoteForShell)
                val process = try {
                    ProcessBuilder("su", "-c", command).redirectErrorStream(true).start()
                } catch (e: IOException) {
                    throw IOException(app.getString(R.string.udp2raw_root_required), e)
                }
                session.supervisor = process
                process.outputStream.write((config.key + "\n").toByteArray(Charsets.UTF_8))
                process.outputStream.flush()
                val startup = FutureTask {
                    process.inputStream.bufferedReader().useLines { lines ->
                        lines.firstOrNull { it == "READY" || it.startsWith("ERROR ") }
                    }
                }
                Thread(startup, "udp2raw-start").apply { isDaemon = true }.start()
                when (startup.get(30, TimeUnit.SECONDS)) {
                    "READY" -> session
                    null, "ERROR ROOT" -> error(app.getString(R.string.udp2raw_root_required))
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
