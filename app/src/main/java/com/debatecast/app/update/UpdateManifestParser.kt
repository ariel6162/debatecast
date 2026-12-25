package com.debatecast.app.update

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject

data class UpdateManifest(
    val versionName: String,
    val versionCode: Int? = null,
    val apkUrl: String? = null,
    val releaseNotes: String = "",
    val voiceCatalogUrl: String? = null,
    val sha256: String? = null,
    val publishedAt: String = ""
)

data class UpdateEvaluation(
    val hasAppUpdate: Boolean,
    val latestVersion: String,
    val latestVersionCode: Int?,
    val apkDownloadUrl: String?,
    val releaseNotes: String
)

/**
 * Pure-Kotlin parser and version comparator for `debatecast-downloads/update-manifest.json`.
 * Supports standard manifest field names (`versionName`/`version`/`latestVersion`,
 * `versionCode`/`code`, `apkUrl`/`downloadUrl`, `releaseNotes`/`notes`/`changelog`)
 * as well as optional nested `android` or `latest` objects.
 */
object UpdateManifestParser {

    const val DEFAULT_MANIFEST_URL =
        "https://raw.githubusercontent.com/ariel6162/debatecast-downloads/main/update-manifest.json"

    private val json = Json { ignoreUnknownKeys = true }

    fun parseManifestJson(rawJson: String): UpdateManifest? {
        if (rawJson.isBlank()) return null
        val root = try {
            json.parseToJsonElement(rawJson).jsonObject
        } catch (_: Exception) {
            return null
        }
        val target = (root["android"] as? JsonObject)
            ?: (root["latest"] as? JsonObject)
            ?: root

        val versionName = firstString(target, "versionName", "version_name", "latestVersion", "latest_version", "version", "tag_name")
            ?: firstString(root, "versionName", "version_name", "latestVersion", "version")
            ?: return null
        val cleanVersion = versionName.trim().removePrefix("v").removePrefix("V")
        if (cleanVersion.isBlank()) return null

        val versionCode = firstInt(target, "versionCode", "version_code", "latestVersionCode", "code", "build")
            ?: firstInt(root, "versionCode", "version_code", "code")
        val apkUrl = firstString(target, "apkUrl", "apk_url", "apkDownloadUrl", "downloadUrl", "download_url", "url")
            ?: firstString(root, "apkUrl", "apk_url", "downloadUrl")
        val notes = firstString(target, "releaseNotes", "release_notes", "notes", "changelog", "body")
            ?: firstString(root, "releaseNotes", "notes", "changelog")
            ?: ""
        val catalogUrl = firstString(target, "voiceCatalogUrl", "voice_catalog_url", "catalogUrl", "catalog_url")
            ?: firstString(root, "voiceCatalogUrl", "catalogUrl")
        val sha256 = firstString(target, "sha256", "apkSha256", "checksum")
        val publishedAt = firstString(target, "publishedAt", "published_at", "updatedAt", "releasedAt") ?: ""

        return UpdateManifest(
            versionName = cleanVersion,
            versionCode = versionCode,
            apkUrl = apkUrl?.trim()?.takeIf { it.isNotBlank() },
            releaseNotes = notes.trim(),
            voiceCatalogUrl = catalogUrl?.trim()?.takeIf { it.isNotBlank() },
            sha256 = sha256?.trim()?.takeIf { it.isNotBlank() },
            publishedAt = publishedAt.trim()
        )
    }

    fun evaluateUpdate(
        manifest: UpdateManifest,
        currentVersionName: String,
        currentVersionCode: Int
    ): UpdateEvaluation {
        val codeNewer = manifest.versionCode != null && manifest.versionCode > currentVersionCode
        val codeOlder = manifest.versionCode != null && manifest.versionCode < currentVersionCode
        val nameNewer = isNewerVersion(latest = manifest.versionName, current = currentVersionName)
        val isNewer = when {
            codeNewer -> true
            codeOlder -> false
            else -> nameNewer
        }
        val validApkUrl = manifest.apkUrl?.takeIf {
            it.startsWith("https://", ignoreCase = true)
        }
        return UpdateEvaluation(
            hasAppUpdate = isNewer && validApkUrl != null,
            latestVersion = manifest.versionName,
            latestVersionCode = manifest.versionCode,
            apkDownloadUrl = validApkUrl,
            releaseNotes = manifest.releaseNotes
        )
    }

    fun isNewerVersion(latest: String, current: String): Boolean {
        val lParts = parseNumericParts(latest)
        val cParts = parseNumericParts(current)
        val maxLen = maxOf(lParts.size, cParts.size)
        for (i in 0 until maxLen) {
            val l = lParts.getOrElse(i) { 0 }
            val c = cParts.getOrElse(i) { 0 }
            if (l != c) return l > c
        }
        return false
    }

    private fun parseNumericParts(version: String): List<Int> =
        version.trim()
            .removePrefix("v")
            .removePrefix("V")
            .substringBefore('-')
            .substringBefore('+')
            .split(".")
            .map { it.trim().toIntOrNull() ?: 0 }

    private fun firstString(obj: JsonObject, vararg keys: String): String? {
        for (k in keys) {
            val prim = obj[k] as? JsonPrimitive ?: continue
            val value = prim.contentOrNull?.trim()
            if (!value.isNullOrBlank()) return value
        }
        return null
    }

    private fun firstInt(obj: JsonObject, vararg keys: String): Int? {
        for (k in keys) {
            val prim = obj[k] as? JsonPrimitive ?: continue
            prim.intOrNull?.let { return it }
            prim.contentOrNull?.trim()?.toIntOrNull()?.let { return it }
        }
        return null
    }
}
