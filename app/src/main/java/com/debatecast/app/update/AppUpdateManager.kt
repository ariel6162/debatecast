package com.debatecast.app.update

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.Settings
import androidx.core.content.FileProvider
import com.debatecast.app.BuildConfig
import com.debatecast.app.data.VoiceCatalogRepository
import com.debatecast.app.model.UpdateInfo
import com.debatecast.app.model.VoiceCatalog
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.io.FileOutputStream
import java.util.concurrent.TimeUnit

/**
 * In-app Update manager:
 * 1. Primary check: fetches `update-manifest.json` from `ariel6162/debatecast-downloads`
 *    (https://raw.githubusercontent.com/ariel6162/debatecast-downloads/main/update-manifest.json),
 *    compares versionCode & versionName, and downloads/installs newer APKs via Android FileProvider.
 * 2. Fallback check: if update-manifest.json returns 404, checks GitHub Releases on the configured repo.
 * 3. Also checks live `voice_catalog.json` so new verified voices arrive without a full APK reinstall.
 */
class AppUpdateManager(
    private val context: Context,
    private val voiceCatalogRepository: VoiceCatalogRepository,
    private val httpClient: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(60, TimeUnit.SECONDS)
        .followRedirects(true)
        .build()
) {
    companion object {
        private const val PREFS_NAME = "debatecast_update_prefs"
        private const val KEY_OWNER = "github_owner"
        private const val KEY_REPO = "github_repo"
        private const val KEY_MANIFEST_URL = "update_manifest_url"
    }

    private val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    private val json = Json { ignoreUnknownKeys = true }

    private val _updateInfo = MutableStateFlow<UpdateInfo?>(null)
    val updateInfo: StateFlow<UpdateInfo?> = _updateInfo.asStateFlow()

    private val _isChecking = MutableStateFlow(false)
    val isChecking: StateFlow<Boolean> = _isChecking.asStateFlow()

    private val _apkDownloadProgress = MutableStateFlow<Float?>(null)
    val apkDownloadProgress: StateFlow<Float?> = _apkDownloadProgress.asStateFlow()

    fun getGitHubRepoSlug(): String {
        val owner = prefs.getString(KEY_OWNER, BuildConfig.GITHUB_OWNER) ?: BuildConfig.GITHUB_OWNER
        val repo = prefs.getString(KEY_REPO, BuildConfig.GITHUB_REPO) ?: BuildConfig.GITHUB_REPO
        return "$owner/$repo"
    }

    fun setGitHubRepoSlug(slug: String) {
        val parts = slug.trim().split("/")
        if (parts.size == 2 && parts[0].isNotBlank() && parts[1].isNotBlank()) {
            prefs.edit()
                .putString(KEY_OWNER, parts[0].trim())
                .putString(KEY_REPO, parts[1].trim())
                .apply()
        }
    }

    fun getUpdateManifestUrl(): String {
        val saved = prefs.getString(KEY_MANIFEST_URL, null)?.trim()
        return if (!saved.isNullOrBlank() && saved.startsWith("https://")) {
            saved
        } else {
            BuildConfig.UPDATE_MANIFEST_URL.ifBlank { UpdateManifestParser.DEFAULT_MANIFEST_URL }
        }
    }

    fun setUpdateManifestUrl(url: String) {
        val clean = url.trim()
        if (clean.startsWith("https://")) {
            prefs.edit().putString(KEY_MANIFEST_URL, clean).apply()
        }
    }

    suspend fun checkForUpdates(): UpdateInfo = withContext(Dispatchers.IO) {
        _isChecking.value = true
        try {
            val slug = getGitHubRepoSlug()
            val manifestUrl = getUpdateManifestUrl()
            val currentVer = BuildConfig.VERSION_NAME
            val currentCode = BuildConfig.VERSION_CODE

            // 1. Primary check: update-manifest.json at debatecast-downloads
            var manifestVoiceCatalogUrl: String? = null
            var manifestResult: UpdateInfo? = null
            var manifestNotFound = false

            val manifestReq = Request.Builder()
                .url(manifestUrl)
                .header("Accept", "application/json")
                .header("User-Agent", "DebateCast-Android/$currentVer")
                .build()

            httpClient.newCall(manifestReq).execute().use { resp ->
                when {
                    resp.code == 404 -> {
                        manifestNotFound = true
                    }
                    !resp.isSuccessful -> {
                        manifestResult = UpdateInfo(
                            currentVersion = currentVer,
                            currentVersionCode = currentCode,
                            latestVersion = currentVer,
                            latestVersionCode = currentCode,
                            hasAppUpdate = false,
                            manifestUrl = manifestUrl,
                            catalogVersion = voiceCatalogRepository.catalogVersion.value,
                            checkedAtMs = System.currentTimeMillis(),
                            error = "Update manifest returned HTTP ${resp.code}"
                        )
                    }
                    else -> {
                        val body = resp.body?.string().orEmpty()
                        val parsed = UpdateManifestParser.parseManifestJson(body)
                        if (parsed == null) {
                            manifestResult = UpdateInfo(
                                currentVersion = currentVer,
                                currentVersionCode = currentCode,
                                latestVersion = currentVer,
                                latestVersionCode = currentCode,
                                hasAppUpdate = false,
                                manifestUrl = manifestUrl,
                                catalogVersion = voiceCatalogRepository.catalogVersion.value,
                                checkedAtMs = System.currentTimeMillis(),
                                error = "Invalid JSON in update-manifest.json"
                            )
                        } else {
                            manifestVoiceCatalogUrl = parsed.voiceCatalogUrl
                            val eval = UpdateManifestParser.evaluateUpdate(
                                manifest = parsed,
                                currentVersionName = currentVer,
                                currentVersionCode = currentCode
                            )
                            manifestResult = UpdateInfo(
                                currentVersion = currentVer,
                                currentVersionCode = currentCode,
                                latestVersion = eval.latestVersion,
                                latestVersionCode = eval.latestVersionCode,
                                hasAppUpdate = eval.hasAppUpdate,
                                apkDownloadUrl = eval.apkDownloadUrl,
                                releaseNotes = eval.releaseNotes,
                                manifestUrl = manifestUrl,
                                catalogVersion = voiceCatalogRepository.catalogVersion.value,
                                checkedAtMs = System.currentTimeMillis()
                            )
                        }
                    }
                }
            }

            // 2. Check live verified voice catalog update
            var catalogUpdated = false
            var catalogVersion = voiceCatalogRepository.catalogVersion.value
            val catUrl = manifestVoiceCatalogUrl
                ?: "https://raw.githubusercontent.com/$slug/main/voice_catalog.json"
            try {
                val catReq = Request.Builder()
                    .url(catUrl)
                    .header("User-Agent", "DebateCast-Android/$currentVer")
                    .build()
                httpClient.newCall(catReq).execute().use { resp ->
                    if (resp.isSuccessful) {
                        val raw = resp.body?.string()
                        if (!raw.isNullOrBlank()) {
                            val remoteCatalog = json.decodeFromString<VoiceCatalog>(raw)
                            if (remoteCatalog.version > catalogVersion && remoteCatalog.figures.isNotEmpty()) {
                                voiceCatalogRepository.saveRemoteCatalog(remoteCatalog)
                                catalogUpdated = true
                                catalogVersion = remoteCatalog.version
                            }
                        }
                    }
                }
            } catch (_: Exception) {
                // Non-fatal if catalog file is unavailable
            }

            val resolvedInfo = if (manifestResult != null) {
                manifestResult!!.copy(
                    catalogUpdated = catalogUpdated,
                    catalogVersion = catalogVersion
                )
            } else if (manifestNotFound) {
                // 3. Fallback to GitHub Releases if update-manifest.json is not yet published
                checkGitHubReleasesFallback(
                    slug = slug,
                    manifestUrl = manifestUrl,
                    currentVer = currentVer,
                    currentCode = currentCode,
                    catalogUpdated = catalogUpdated,
                    catalogVersion = catalogVersion
                )
            } else {
                UpdateInfo(
                    currentVersion = currentVer,
                    currentVersionCode = currentCode,
                    latestVersion = currentVer,
                    latestVersionCode = currentCode,
                    hasAppUpdate = false,
                    manifestUrl = manifestUrl,
                    catalogUpdated = catalogUpdated,
                    catalogVersion = catalogVersion,
                    checkedAtMs = System.currentTimeMillis()
                )
            }

            _updateInfo.value = resolvedInfo
            resolvedInfo
        } catch (e: Exception) {
            val err = UpdateInfo(
                currentVersion = BuildConfig.VERSION_NAME,
                currentVersionCode = BuildConfig.VERSION_CODE,
                latestVersion = BuildConfig.VERSION_NAME,
                latestVersionCode = BuildConfig.VERSION_CODE,
                hasAppUpdate = false,
                manifestUrl = getUpdateManifestUrl(),
                catalogVersion = voiceCatalogRepository.catalogVersion.value,
                checkedAtMs = System.currentTimeMillis(),
                error = e.message ?: "Could not reach update manifest"
            )
            _updateInfo.value = err
            err
        } finally {
            _isChecking.value = false
        }
    }

    private fun checkGitHubReleasesFallback(
        slug: String,
        manifestUrl: String,
        currentVer: String,
        currentCode: Int,
        catalogUpdated: Boolean,
        catalogVersion: Int
    ): UpdateInfo {
        val releaseUrl = "https://api.github.com/repos/$slug/releases/latest"
        val req = Request.Builder()
            .url(releaseUrl)
            .header("Accept", "application/vnd.github+json")
            .header("User-Agent", "DebateCast-Android/$currentVer")
            .build()

        return httpClient.newCall(req).execute().use { resp ->
            if (resp.code == 404) {
                UpdateInfo(
                    currentVersion = currentVer,
                    currentVersionCode = currentCode,
                    latestVersion = currentVer,
                    latestVersionCode = currentCode,
                    hasAppUpdate = false,
                    manifestUrl = manifestUrl,
                    catalogUpdated = catalogUpdated,
                    catalogVersion = catalogVersion,
                    checkedAtMs = System.currentTimeMillis(),
                    releaseNotes = "Up to date (no newer release published yet)."
                )
            } else if (!resp.isSuccessful) {
                UpdateInfo(
                    currentVersion = currentVer,
                    currentVersionCode = currentCode,
                    latestVersion = currentVer,
                    latestVersionCode = currentCode,
                    hasAppUpdate = false,
                    manifestUrl = manifestUrl,
                    catalogUpdated = catalogUpdated,
                    catalogVersion = catalogVersion,
                    checkedAtMs = System.currentTimeMillis(),
                    error = "Update server returned HTTP ${resp.code}"
                )
            } else {
                val body = resp.body?.string() ?: ""
                val obj = json.parseToJsonElement(body).jsonObject
                val tag = (obj["tag_name"]?.jsonPrimitive?.content ?: currentVer).removePrefix("v")
                val notes = obj["body"]?.jsonPrimitive?.content ?: ""
                val assets = obj["assets"]?.jsonArray ?: emptyList()
                val apkUrl = assets.firstNotNullOfOrNull { el ->
                    val a = el.jsonObject
                    val name = a["name"]?.jsonPrimitive?.content ?: ""
                    if (name.endsWith(".apk", ignoreCase = true)) {
                        a["browser_download_url"]?.jsonPrimitive?.content
                    } else {
                        null
                    }
                }
                val hasNewer = isNewerVersion(latest = tag, current = currentVer) && apkUrl != null
                UpdateInfo(
                    currentVersion = currentVer,
                    currentVersionCode = currentCode,
                    latestVersion = tag,
                    hasAppUpdate = hasNewer,
                    apkDownloadUrl = apkUrl,
                    releaseNotes = notes,
                    manifestUrl = manifestUrl,
                    catalogUpdated = catalogUpdated,
                    catalogVersion = catalogVersion,
                    checkedAtMs = System.currentTimeMillis()
                )
            }
        }
    }

    suspend fun downloadAndInstallApk(apkUrl: String): Result<Unit> = withContext(Dispatchers.IO) {
        try {
            _apkDownloadProgress.value = 0.02f
            val downloadDir = context.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS)
                ?: context.cacheDir
            val apkFile = File(downloadDir, "debatecast-update.apk")

            val req = Request.Builder()
                .url(apkUrl)
                .header("User-Agent", "DebateCast-Android/${BuildConfig.VERSION_NAME}")
                .build()

            httpClient.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) {
                    throw IllegalStateException("APK download failed (HTTP ${resp.code})")
                }
                val body = resp.body ?: throw IllegalStateException("Empty APK response")
                val total = body.contentLength().coerceAtLeast(1L)
                FileOutputStream(apkFile).use { fos ->
                    val buf = ByteArray(32768)
                    var written = 0L
                    body.byteStream().use { input ->
                        while (true) {
                            val read = input.read(buf)
                            if (read == -1) break
                            fos.write(buf, 0, read)
                            written += read
                            _apkDownloadProgress.value = (written.toFloat() / total).coerceIn(0f, 1f)
                        }
                    }
                }
            }

            _apkDownloadProgress.value = null
            launchApkInstaller(apkFile)
            Result.success(Unit)
        } catch (e: Exception) {
            _apkDownloadProgress.value = null
            Result.failure(e)
        }
    }

    private fun launchApkInstaller(apkFile: File) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O &&
            !context.packageManager.canRequestPackageInstalls()
        ) {
            val settingsIntent = Intent(
                Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                Uri.parse("package:${context.packageName}")
            ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            context.startActivity(settingsIntent)
            return
        }

        val uri = FileProvider.getUriForFile(
            context,
            "${context.packageName}.fileprovider",
            apkFile
        )
        val installIntent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, "application/vnd.android.package-archive")
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        context.startActivity(installIntent)
    }

    internal fun isNewerVersion(latest: String, current: String): Boolean =
        UpdateManifestParser.isNewerVersion(latest = latest, current = current)
}
