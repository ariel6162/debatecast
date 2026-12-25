package com.debatecast.app.data

import android.content.Context
import com.debatecast.app.model.HostKeyUtil
import com.debatecast.app.model.HostProfile
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.File

/**
 * Persistent storage for DebateCast 2.0 HostProfiles, matching EpisodeRepository's
 * atomic JSON-file persistence pattern.
 *
 * Hosts are keyed by Wikidata QID when resolvable (e.g. `Q76`), else normalized name
 * (`name_joe_rogan`), with verified reference WAV clips stored under `hosts/<key>/`.
 */
class HostRepository(private val hostsDir: File) {

    constructor(context: Context) : this(File(context.filesDir, "hosts"))

    private val json = Json {
        ignoreUnknownKeys = true
        prettyPrint = true
        encodeDefaults = true
    }

    private val _hosts = MutableStateFlow<List<HostProfile>>(emptyList())
    val hosts: StateFlow<List<HostProfile>> = _hosts.asStateFlow()

    init {
        hostsDir.mkdirs()
        refresh()
    }

    fun refresh() {
        hostsDir.mkdirs()
        val loaded = hostsDir.listFiles { f -> f.isFile && f.extension == "json" }
            ?.mapNotNull { file ->
                try {
                    json.decodeFromString<HostProfile>(file.readText())
                } catch (_: Exception) {
                    null
                }
            }
            ?.sortedByDescending { it.updatedAtMs.coerceAtLeast(it.createdAtMs) }
            ?: emptyList()
        _hosts.value = loaded
    }

    // A long-running Gemma call must never resurrect a deleted host or
    // overwrite a newer ear-check or re-verification.
    @Synchronized
    fun cacheStyle(original: HostProfile, profiled: HostProfile) {
        check(getHost(original.id) == original) { "Host changed during profiling. Draft again." }
        saveHost(original.copy(
            styleProfile = profiled.styleProfile,
            duoFormatProfile = profiled.duoFormatProfile
        ))
    }

    @Synchronized
    fun saveHost(profile: HostProfile) {
        hostsDir.mkdirs()
        val file = File(hostsDir, "${sanitizeFileKey(profile.id)}.json")
        writeAtomic(file, json.encodeToString(profile))
        refresh()
    }

    fun getHost(hostId: String): HostProfile? =
        _hosts.value.firstOrNull { it.id == hostId }

    fun findByQidOrName(wikidataQid: String?, displayName: String): HostProfile? {
        val cleanQid = wikidataQid?.trim()?.uppercase()
        if (!cleanQid.isNullOrBlank()) {
            _hosts.value.firstOrNull { it.wikidataQid?.equals(cleanQid, ignoreCase = true) == true || it.id == cleanQid }
                ?.let { return it }
        }
        val norm = HostKeyUtil.normalizeName(displayName)
        return _hosts.value.firstOrNull { it.normalizedName == norm || it.id == "name_$norm" }
    }

    fun getHostClipsDir(hostId: String): File =
        File(hostsDir, sanitizeFileKey(hostId)).apply { mkdirs() }

    @Synchronized
    fun deleteHost(hostId: String) {
        val safe = sanitizeFileKey(hostId)
        File(hostsDir, "$safe.json").delete()
        File(hostsDir, "$safe.json.tmp").delete()
        File(hostsDir, safe).deleteRecursively()
        refresh()
    }

    fun totalStorageBytes(): Long = folderSize(hostsDir)

    private fun folderSize(file: File): Long {
        if (!file.exists()) return 0L
        if (file.isFile) return file.length()
        return file.listFiles()?.sumOf { folderSize(it) } ?: 0L
    }

    private fun sanitizeFileKey(id: String): String =
        id.replace(Regex("[^A-Za-z0-9_-]"), "_").ifBlank { "host" }

    private fun writeAtomic(target: File, content: String) {
        target.parentFile?.mkdirs()
        val tmp = File(target.parentFile, "${target.name}.tmp")
        tmp.writeText(content)
        if (!tmp.renameTo(target)) {
            target.writeText(content)
            tmp.delete()
        }
    }
}
