package com.debatecast.app.util

import android.app.ActivityManager
import android.content.Context
import android.os.Build
import com.debatecast.app.BuildConfig
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.MultipartBody
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.File
import java.io.PrintWriter
import java.io.StringWriter
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.TimeUnit

/**
 * Persistent on-device diagnostic logger designed so the user can copy or share
 * a 1-tap log link whenever any stage (source fetch, LiteRT-LM, JSON parser, Pocket TTS) fails.
 */
object AppLogger {

    private const val MAX_LINES = 600
    private val lock = Any()
    private val timeFmt = SimpleDateFormat("HH:mm:ss.SSS", Locale.US)
    private var logFile: File? = null
    private var deviceHeader: String = ""

    private val _lines = MutableStateFlow<List<String>>(emptyList())
    val lines: StateFlow<List<String>> = _lines.asStateFlow()

    fun init(context: Context) {
        synchronized(lock) {
            val dir = File(context.filesDir, "logs").apply { mkdirs() }
            val file = File(dir, "debatecast.log")
            logFile = file

            val am = context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
            val memInfo = ActivityManager.MemoryInfo()
            am?.getMemoryInfo(memInfo)
            val totalMb = memInfo.totalMem / (1024 * 1024)
            val availMb = memInfo.availMem / (1024 * 1024)

            deviceHeader = buildString {
                appendLine("=== DebateCast Diagnostics ===")
                appendLine("App: v${BuildConfig.VERSION_NAME} (code ${BuildConfig.VERSION_CODE})")
                appendLine("Device: ${Build.MANUFACTURER} ${Build.MODEL} (SDK ${Build.VERSION.SDK_INT}, ABI ${Build.SUPPORTED_ABIS.joinToString()})")
                appendLine("RAM: ${availMb} MB available / ${totalMb} MB total")
            }.trimEnd()

            if (file.exists()) {
                val existing = file.readLines().takeLast(MAX_LINES)
                _lines.value = existing
            }
        }
        i("App", "Logger initialized (${Build.MANUFACTURER} ${Build.MODEL}, Android API ${Build.VERSION.SDK_INT})")
    }

    fun i(tag: String, message: String) = append("I", tag, message, null)
    fun w(tag: String, message: String, t: Throwable? = null) = append("W", tag, message, t)
    fun e(tag: String, message: String, t: Throwable? = null) = append("E", tag, message, t)

    private fun append(level: String, tag: String, message: String, t: Throwable?) {
        val ts = synchronized(timeFmt) { timeFmt.format(Date()) }
        val entryLines = mutableListOf("$ts [$level/$tag] $message")
        if (t != null) {
            val sw = StringWriter()
            t.printStackTrace(PrintWriter(sw))
            val trace = sw.toString().lines().take(18)
            entryLines.addAll(trace.map { "    $it" })
        }

        synchronized(lock) {
            val updated = (_lines.value + entryLines).takeLast(MAX_LINES)
            _lines.value = updated
            try {
                logFile?.writeText(updated.joinToString("\n"))
            } catch (_: Exception) {
            }
        }
    }

    fun buildFullReport(): String = synchronized(lock) {
        buildString {
            if (deviceHeader.isNotBlank()) {
                appendLine(deviceHeader)
                appendLine("==============================")
            }
            append(_lines.value.joinToString("\n"))
        }
    }

    fun clear() {
        synchronized(lock) {
            _lines.value = emptyList()
            try {
                logFile?.writeText("")
            } catch (_: Exception) {
            }
        }
        i("App", "Logs cleared")
    }

    /**
     * Uploads the diagnostic log text to tmpfiles.org (expires in 60 min) so the user
     * gets a short link to share for immediate debugging.
     */
    suspend fun uploadLogReport(): Result<String> = withContext(Dispatchers.IO) {
        try {
            val reportText = buildFullReport()
            val client = OkHttpClient.Builder()
                .connectTimeout(15, TimeUnit.SECONDS)
                .readTimeout(20, TimeUnit.SECONDS)
                .build()
            val body = MultipartBody.Builder()
                .setType(MultipartBody.FORM)
                .addFormDataPart(
                    "file",
                    "debatecast-log.txt",
                    reportText.toRequestBody("text/plain; charset=utf-8".toMediaType())
                )
                .build()
            val req = Request.Builder()
                .url("https://tmpfiles.org/api/v1/upload")
                .header("User-Agent", "DebateCast-Android/${BuildConfig.VERSION_NAME}")
                .post(body)
                .build()
            client.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) {
                    throw IllegalStateException("Log upload failed with HTTP ${resp.code}")
                }
                val raw = resp.body?.string() ?: throw IllegalStateException("Empty upload response")
                val obj = Json { ignoreUnknownKeys = true }.parseToJsonElement(raw).jsonObject
                val url = obj["data"]?.jsonObject?.get("url")?.jsonPrimitive?.content
                    ?: throw IllegalStateException("Upload response missing URL")
                Result.success(url)
            }
        } catch (e: Exception) {
            Result.failure(e)
        }
    }
}
