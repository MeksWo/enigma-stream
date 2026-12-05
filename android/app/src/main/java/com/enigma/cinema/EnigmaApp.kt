package com.enigma.cinema

import android.app.Application
import android.os.Build
import coil.Coil
import coil.ImageLoader
import coil.ImageLoaderFactory
import coil.disk.DiskCache
import coil.memory.MemoryCache
import com.enigma.cinema.core.ServiceLocator
import java.io.File
import java.io.PrintWriter
import java.io.StringWriter
import java.text.SimpleDateFormat
import java.util.ArrayDeque
import java.util.Date
import java.util.Locale

class EnigmaApp : Application(), ImageLoaderFactory {

    lateinit var services: ServiceLocator
        private set

    override fun onCreate() {
        super.onCreate()
        instance = this
        installCrashLogger()
        sweepOrphanTempFiles()
        services = ServiceLocator(this)
        services.warmUpAsync()
    }

    /** Sweep orphan temp media/torrent artifacts left behind after a kill or crash. */
    private fun sweepOrphanTempFiles() {
        runCatching {
            cacheDir.listFiles()?.forEach { f ->
                if (f.isFile && f.name.startsWith("acoustic_")) f.delete()
            }
        }
        runCatching {
            File(filesDir, "torrents").deleteRecursively()
        }
    }

    private fun installCrashLogger() {
        val previousHandler = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, throwable ->
            runCatching {
                val sw = StringWriter()
                PrintWriter(sw).use { pw ->
                    val ts = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(Date())
                    pw.println("ENIGMA Crash Report [$ts]")
                    pw.println("Device: ${Build.MANUFACTURER} ${Build.MODEL} (SDK ${Build.VERSION.SDK_INT})")
                    pw.println("Thread: ${thread.name}")
                    throwable.printStackTrace(pw)
                }
                crashLogFile().writeText(sw.toString())
            }
            previousHandler?.uncaughtException(thread, throwable)
        }
    }

    private fun crashLogFile(): File = File(filesDir, CRASH_LOG_FILE)

    fun readLastCrashLog(): String? = runCatching {
        val f = crashLogFile()
        if (f.exists() && f.length() > 0L) f.readText() else null
    }.getOrNull()

    fun clearLastCrashLog() {
        runCatching { crashLogFile().delete() }
        synchronized(runtimeLogs) { runtimeLogs.clear() }
    }

    fun readCombinedDiagnosticLog(): String? {
        val crash = readLastCrashLog()
        val live = synchronized(runtimeLogs) {
            if (runtimeLogs.isEmpty()) null else runtimeLogs.joinToString("\n")
        }
        return listOfNotNull(crash, live).joinToString("\n\n").takeIf { it.isNotBlank() }
    }

    fun clearCoilCaches() {
        runCatching {
            val loader = Coil.imageLoader(this)
            loader.memoryCache?.clear()
            loader.diskCache?.clear()
        }
    }

    override fun newImageLoader(): ImageLoader {
        return ImageLoader.Builder(this)
            .okHttpClient { services.http.okHttpClient }
            .memoryCache {
                MemoryCache.Builder(this)
                    .maxSizePercent(0.22)
                    .build()
            }
            .diskCache {
                DiskCache.Builder()
                    .directory(cacheDir.resolve("coil_posters"))
                    .maxSizeBytes(96L * 1024 * 1024)
                    .build()
            }
            .allowHardware(!isBrokenApi28Emu())
            .crossfade(true)
            .build()
    }

    companion object {
        private const val CRASH_LOG_FILE = "last_crash.txt"
        private val runtimeLogs = ArrayDeque<String>(80)
        lateinit var instance: EnigmaApp
            private set

        fun isBrokenApi28Emu(): Boolean =
            Build.VERSION.SDK_INT <= Build.VERSION_CODES.P &&
                Build.SUPPORTED_ABIS.any { it.startsWith("x86", ignoreCase = true) }

        fun logDiagnostic(tag: String, message: String) {
            val ts = SimpleDateFormat("HH:mm:ss", Locale.US).format(Date())
            val line = "[$ts] [$tag] $message"
            synchronized(runtimeLogs) {
                if (runtimeLogs.size >= 80) runtimeLogs.removeFirst()
                runtimeLogs.addLast(line)
            }
        }
    }
}
