package moe.matsuri.nb4a.utils

import android.content.Context
import android.content.Intent
import androidx.core.content.FileProvider
import io.nekohasekai.sagernet.BuildConfig
import io.nekohasekai.sagernet.R
import io.nekohasekai.sagernet.ktx.app
import io.nekohasekai.sagernet.ktx.onIoDispatcher
import io.nekohasekai.sagernet.ktx.onMainDispatcher
import io.nekohasekai.sagernet.utils.CrashHandler
import libcore.Libcore
import java.io.BufferedWriter
import java.io.File
import java.io.IOException
import java.io.StringWriter

object SendLog {
    private const val MAX_PREVIEW_BYTES = 128 * 1024
    private const val MAX_LOGCAT_LINES = 1000

    suspend fun sendLog(context: Context, title: String) {
        val logFile = onIoDispatcher { prepareLogFile(title) }
        onMainDispatcher {
            val share = Intent(Intent.ACTION_SEND)
                .setType("text/x-log")
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                .putExtra(
                    Intent.EXTRA_STREAM,
                    FileProvider.getUriForFile(context, BuildConfig.APPLICATION_ID + ".cache", logFile),
                )
            context.startActivity(Intent.createChooser(share, context.getString(R.string.abc_shareactionprovider_share_with)))
        }
    }

    private fun prepareLogFile(title: String): File {
        val name = title.take(48).replace(Regex("[^\\p{L}\\p{N} ._-]"), "_")
        val directory = File(app.cacheDir, "log").also { it.mkdirs() }
        val logFile = File.createTempFile("NB4A-$name-", ".log", directory)
        try {
            logFile.bufferedWriter().use { writer ->
                writer.write(CrashHandler.buildReportHeader())
                writer.newLine()
                writer.write("Logcat")
                writer.newLine()
                writeLogcat(writer)
                writer.newLine()
                writer.write("NekoBox")
                writer.newLine()
                writeAppLog(writer, 0)
            }
        } catch (error: Exception) {
            logFile.delete()
            throw IOException("Could not prepare the log report", error)
        }
        return logFile
    }

    private fun writeLogcat(writer: BufferedWriter) {
        val process = try {
            ProcessBuilder("logcat", "-d", "-t", MAX_LOGCAT_LINES.toString()).redirectErrorStream(true).start()
        } catch (error: IOException) {
            writer.write(LogRedactor.sanitize("Logcat unavailable: ${error.message}"))
            writer.newLine()
            return
        }
        try {
            process.inputStream.bufferedReader().useLines { lines ->
                lines.forEach {
                    writer.write(LogRedactor.sanitize(it))
                    writer.newLine()
                }
            }
        } finally {
            process.destroy()
        }
    }

    private fun writeAppLog(writer: BufferedWriter, maxBytes: Int) {
        val snapshot = File.createTempFile("neko-log-", ".snapshot", app.cacheDir)
        try {
            Libcore.nekoLogSnapshot(snapshot.absolutePath, maxBytes)
            snapshot.bufferedReader().useLines { lines ->
                lines.forEach {
                    writer.write(LogRedactor.sanitize(it))
                    writer.newLine()
                }
            }
        } finally {
            snapshot.delete()
        }
    }

    fun getNekoLog(max: Int): ByteArray {
        return try {
            val text = StringWriter()
            text.buffered().use { writeAppLog(it, max.coerceIn(1, MAX_PREVIEW_BYTES)) }
            text.toString().toByteArray(Charsets.UTF_8)
        } catch (error: Exception) {
            LogRedactor.sanitize(error.message.orEmpty()).toByteArray(Charsets.UTF_8)
        }
    }
}
