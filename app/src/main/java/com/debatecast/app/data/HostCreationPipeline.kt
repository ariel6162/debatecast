package com.debatecast.app.data

import android.content.Context
import com.debatecast.app.engine.SherpaSpeakerEmbeddingProvider
import com.debatecast.app.engine.SpeakerEmbeddingProvider
import com.debatecast.app.model.EarCheckCandidate
import com.debatecast.app.model.EarCheckSession
import com.debatecast.app.model.HostCreationStep
import com.debatecast.app.model.HostKeyUtil
import com.debatecast.app.model.HostProfile
import com.debatecast.app.model.HostVerificationStatus
import com.debatecast.app.model.VerifiedReferenceClip
import com.debatecast.app.model.VoiceFigure
import com.debatecast.app.model.VoiceProvenance
import com.debatecast.app.model.WikidataCandidate
import com.debatecast.app.util.AppLogger
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.File
import java.util.Locale
import java.util.UUID

sealed class HostCreationOutcome {
    data class Verified(val profile: HostProfile) : HostCreationOutcome()
    data class NeedsEarCheck(val session: EarCheckSession) : HostCreationOutcome()
    data class Failed(val message: String) : HostCreationOutcome()
}

/**
 * Pure diagnostic formatter for concise, actionable host-creation failure messages.
 */
object HostCreationDiagnostics {

    fun formatNoAudioFailure(hostName: String, harvest: HarvestDiagnostics): String {
        val bytesLabel = formatBytes(harvest.totalBytesDownloaded)
        val details = buildString {
            append("Candidates tried: ${harvest.candidatesTried}")
            if (harvest.candidatesFound > 0) append("/${harvest.candidatesFound}")
            append(" (iTunes ${harvest.itunesShowResults} shows, ${harvest.itunesEpisodeResults} eps")
            if (harvest.fallbackCandidatesTried > 0) append(", ${harvest.fallbackCandidatesTried} fallbacks")
            append(")")
            append("; downloaded ${harvest.sourcesDownloaded} sources ($bytesLabel).")
        }
        return "Could not find downloadable English podcast or speech audio for \"$hostName\". $details"
    }

    fun formatNoSegmentsFailure(
        hostName: String,
        harvest: HarvestDiagnostics,
        decodedSeconds: Float,
        decodeFailures: Int,
        rejectedSegmentCounts: Map<String, Int>
    ): String {
        val bytesLabel = formatBytes(harvest.totalBytesDownloaded)
        val totalRejected = rejectedSegmentCounts.values.sum()
        val topReasons = rejectedSegmentCounts.entries
            .sortedByDescending { it.value }
            .take(3)
            .joinToString(", ") { "${it.key}=${it.value}" }
        val details = buildString {
            append("Tried ${harvest.candidatesTried} candidates")
            append("; downloaded ${harvest.sourcesDownloaded} sources (${harvest.slicesDownloaded} slices, $bytesLabel)")
            append("; decoded ${String.format(Locale.US, "%.1fs", decodedSeconds)}")
            if (decodeFailures > 0) append(" ($decodeFailures decode err)")
            append("; rejected $totalRejected segments")
            if (topReasons.isNotBlank()) append(" ($topReasons)")
            append(".")
        }
        return "No clean 5-15s speech segments found for \"$hostName\". $details"
    }

    internal fun formatBytes(bytes: Long): String = when {
        bytes >= 1_000_000L -> String.format(Locale.US, "%.1f MB", bytes / 1_000_000.0)
        bytes >= 1_000L -> "${bytes / 1024} KB"
        else -> "$bytes B"
    }
}

private data class PreparedCandidateClip(
    val clipId: String,
    val sourceId: String,
    val fullWavFile: File,
    val previewWavFile: File,
    val samples16k: FloatArray,
    val durationSec: Float,
    val snrDb: Float,
    val qualityScore: Float,
    val provenance: VoiceProvenance,
    val passedStrictGate: Boolean
)

/**
 * End-to-end Stage 1 orchestrator for creating and verifying a host profile:
 *   1. Wikidata identity resolution (+ disambiguation candidates)
 *   2. RSS-first sample harvest (>=3 independent sources when possible)
 *   3. MediaCodec decode -> VAD / energy / ZCR / SNR segmentation into clean 5-15s clips
 *   4. On-device 3D-Speaker CAM++ embedding extraction (downloaded on first use)
 *   5. Cross-source speaker intersection (>=2 independent sources, cosine >= 0.65)
 *   6. Automatic acceptance OR one-tap 5-second ear-check fallback (never silently clones)
 */
class HostCreationPipeline(
    private val context: Context,
    private val wikidataResolver: WikidataIdentityResolver,
    private val sampleHarvester: SampleHarvester,
    private val modelManager: ModelDownloadManager,
    private val hostRepository: HostRepository,
    private val voiceCatalogRepo: VoiceCatalogRepository
) {

    suspend fun searchWikidata(query: String): Result<List<WikidataCandidate>> =
        wikidataResolver.searchCandidates(query)

    suspend fun createOrVerifyHost(
        displayName: String,
        candidate: WikidataCandidate?,
        forceReverify: Boolean = false,
        onProgress: (step: HostCreationStep, detail: String, fraction: Float) -> Unit = { _, _, _ -> }
    ): HostCreationOutcome = withContext(Dispatchers.IO) {
        val cleanName = (candidate?.label?.ifBlank { displayName } ?: displayName).trim()
        val hostKey = HostKeyUtil.hostKeyFor(candidate?.qid, cleanName)
        val normName = HostKeyUtil.normalizeName(cleanName)
        val nowMs = System.currentTimeMillis()

        onProgress(HostCreationStep.HARVESTING, "Harvesting audio samples for $cleanName...", 0.08f)
        val harvest = sampleHarvester.harvestSamples(
            hostName = cleanName,
            wikidataQid = candidate?.qid,
            targetSourceCount = 3,
            allowCatalogShortCircuit = !forceReverify
        ) { status ->
            onProgress(HostCreationStep.HARVESTING, status, 0.28f)
        }

        kotlinx.coroutines.currentCoroutineContext().ensureActive()

        val effectiveDiagnostics = if (harvest.diagnostics.slicesDownloaded == 0 && harvest.samples.isNotEmpty()) {
            harvest.diagnostics.copy(
                sourcesDownloaded = harvest.samples.map { it.sourceId }.distinct().size,
                slicesDownloaded = harvest.samples.size,
                totalBytesDownloaded = harvest.samples.sumOf { it.localFile.length() }
            )
        } else {
            harvest.diagnostics
        }

        if (harvest.samples.isEmpty()) {
            val msg = HostCreationDiagnostics.formatNoAudioFailure(cleanName, effectiveDiagnostics)
            AppLogger.w("HostPipeline", msg)
            return@withContext HostCreationOutcome.Failed(msg)
        }

        // Fast path: verified bundled catalog voice (unless user explicitly requested Re-verify)
        val catalogSample = harvest.samples.firstOrNull { it.isPreVerifiedCatalog }
        if (!forceReverify && catalogSample != null) {
            onProgress(HostCreationStep.VERIFYING, "Importing verified catalog voice...", 0.72f)
            val decoded = AudioClipProcessor.readWav(catalogSample.localFile)
            val embeddingPair = tryExtractSingleEmbedding(decoded) { label, p ->
                onProgress(HostCreationStep.VERIFYING, label, 0.72f + p * 0.22f)
            }
            val clipDir = hostRepository.getHostClipsDir(hostKey)
            val permanentWav = File(clipDir, "clip_catalog.wav")
            catalogSample.localFile.copyTo(permanentWav, overwrite = true)

            val durSec = decoded.samples.size.toFloat() / decoded.sampleRate.coerceAtLeast(1)
            val snrDb = SpeechSegmenter.estimateSnrDb(decoded.samples, decoded.sampleRate)
            val prov = VoiceProvenance(
                sourceId = catalogSample.sourceId,
                sourceKind = catalogSample.sourceKind,
                sourceTitle = catalogSample.sourceTitle,
                sourceUrl = catalogSample.sourceUrl,
                clipStartSec = catalogSample.trimStartSec,
                clipEndSec = catalogSample.trimEndSec,
                byteStart = catalogSample.byteStart,
                byteEnd = catalogSample.byteEnd,
                snrDb = snrDb,
                harvestedAtMs = nowMs
            )
            val refClip = VerifiedReferenceClip(
                clipId = "clip_catalog",
                wavPath = permanentWav.absolutePath,
                durationSec = durSec,
                sampleTranscript = catalogSample.sampleTranscript,
                provenance = prov,
                clusterSimilarity = 1.0f
            )
            val existing = hostRepository.getHost(hostKey)
            val profile = HostProfile(
                id = hostKey,
                displayName = cleanName,
                normalizedName = normName,
                wikidataQid = candidate?.qid ?: existing?.wikidataQid,
                description = candidate?.description?.ifBlank { existing?.description.orEmpty() }
                    ?: existing?.description.orEmpty(),
                occupation = candidate?.occupation?.ifBlank { existing?.occupation.orEmpty() }
                    ?: existing?.occupation.orEmpty(),
                wikipediaTitle = candidate?.wikipediaTitle?.ifBlank { cleanName } ?: cleanName,
                wikiquoteTitle = candidate?.wikipediaTitle?.ifBlank { cleanName } ?: cleanName,
                accentColorHex = existing?.accentColorHex ?: HostKeyUtil.accentColorFor(hostKey),
                verificationStatus = HostVerificationStatus.VERIFIED_CATALOG,
                verificationNote = "Matched verified catalog reference clip (${"%.1f".format(durSec)}s, SNR ${"%.0f".format(snrDb)} dB).",
                verificationConfidence = 1.0f,
                referenceClips = listOf(refClip),
                speakerEmbedding = embeddingPair.first,
                embeddingModelId = embeddingPair.second,
                provenance = listOf(prov),
                rssFeedUrls = existing?.rssFeedUrls.orEmpty(),
                showNotesSnippets = existing?.showNotesSnippets.orEmpty(),
                createdAtMs = existing?.createdAtMs ?: nowMs,
                updatedAtMs = nowMs
            )
            hostRepository.saveHost(profile)
            syncVerifiedHostToCatalog(profile)
            return@withContext HostCreationOutcome.Verified(profile)
        }

        // Decode & segment all harvested raw audio slices into clean 5-15s candidate windows
        val tempDir = File(context.cacheDir, "ear_check/${sanitizeKey(hostKey)}").apply {
            if (exists()) deleteRecursively()
            mkdirs()
        }

        val preparedClips = mutableListOf<PreparedCandidateClip>()
        val allProvenance = mutableListOf<VoiceProvenance>()
        var totalDecodedSec = 0f
        var decodeFailures = 0
        val rejectedSegmentCounts = LinkedHashMap<String, Int>()

        fun addRejections(counts: Map<String, Int>) {
            for ((reason, count) in counts) {
                rejectedSegmentCounts[reason] = (rejectedSegmentCounts[reason] ?: 0) + count
            }
        }

        for ((idx, raw) in harvest.samples.withIndex()) {
            kotlinx.coroutines.currentCoroutineContext().ensureActive()
            val frac = 0.32f + 0.26f * ((idx + 1).toFloat() / harvest.samples.size.coerceAtLeast(1))
            onProgress(
                HostCreationStep.VERIFYING,
                "Analyzing audio ${idx + 1}/${harvest.samples.size}: ${raw.sourceTitle.take(30)}...",
                frac
            )
            val decoded = try {
                AudioClipProcessor.decodeAudioFile(
                    file = raw.localFile,
                    trimStartSec = raw.trimStartSec,
                    maxDurationSec = 38f
                )
            } catch (t: Throwable) {
                decodeFailures++
                AppLogger.w("HostPipeline", "Failed to decode ${raw.sourceTitle}: ${t.message}")
                continue
            }

            val decodedSec = decoded.samples.size.toFloat() / decoded.sampleRate.coerceAtLeast(1)
            totalDecodedSec += decodedSec
            if (decoded.samples.size < decoded.sampleRate * 5) {
                rejectedSegmentCounts["too_short_decoded"] = (rejectedSegmentCounts["too_short_decoded"] ?: 0) + 1
                AppLogger.i(
                    "HostPipeline",
                    "Skipped short decoded slice '${raw.sourceTitle}' (${String.format(Locale.US, "%.1fs", decodedSec)})"
                )
                continue
            }
            val clean24k = AudioClipProcessor.resampleLinear(
                decoded.samples,
                decoded.sampleRate,
                AudioClipProcessor.TARGET_VOICE_SAMPLE_RATE
            ).also { AudioClipProcessor.removeDcOffsetInPlace(it) }

            val pcm16k = AudioClipProcessor.resampleLinear(
                clean24k,
                AudioClipProcessor.TARGET_VOICE_SAMPLE_RATE,
                SherpaSpeakerEmbeddingProvider.MODEL_SAMPLE_RATE
            )

            val segOutcome = SpeechSegmenter.extractCleanSegmentsWithFallback(
                samples = pcm16k,
                sampleRate = SherpaSpeakerEmbeddingProvider.MODEL_SAMPLE_RATE,
                maxSegments = 3
            )
            val passedStrict = !segOutcome.usedRelaxedConfig
            val segments = if (segOutcome.usedRelaxedConfig) {
                segOutcome.segments.take(2)
            } else {
                segOutcome.segments
            }

            if (segOutcome.strictRejectionCounts.isNotEmpty()) {
                AppLogger.i(
                    "HostPipeline",
                    "Slice '${raw.sourceTitle.take(36)}' (${String.format(Locale.US, "%.1fs", decodedSec)}): " +
                        "strict rejections=${segOutcome.strictRejectionCounts}" +
                        if (segOutcome.relaxedRejectionCounts.isNotEmpty()) {
                            ", relaxed rejections=${segOutcome.relaxedRejectionCounts}"
                        } else {
                            ""
                        } +
                        ", accepted=${segments.size} (relaxed=${segOutcome.usedRelaxedConfig})"
                )
            }
            if (segments.isEmpty()) {
                addRejections(segOutcome.activeRejectionCounts)
            } else {
                addRejections(segOutcome.strictRejectionCounts)
            }

            for ((segIdx, seg) in segments.withIndex()) {
                val clipId = "cand_${idx}_${segIdx}_${UUID.randomUUID().toString().take(4)}"
                val start24k = (seg.startSec * AudioClipProcessor.TARGET_VOICE_SAMPLE_RATE)
                    .toInt().coerceIn(0, clean24k.size)
                val end24k = (seg.endSec * AudioClipProcessor.TARGET_VOICE_SAMPLE_RATE)
                    .toInt().coerceIn(start24k, clean24k.size)
                if (end24k - start24k < AudioClipProcessor.TARGET_VOICE_SAMPLE_RATE * 4) continue

                val slice24k = clean24k.copyOfRange(start24k, end24k)
                AudioClipProcessor.normalizeSpeechInPlace(slice24k, targetRms = 0.14f, maxPeak = 0.92f)
                AudioClipProcessor.applyFadeInOutInPlace(
                    slice24k,
                    (0.012f * AudioClipProcessor.TARGET_VOICE_SAMPLE_RATE).toInt()
                )

                val fullWav = File(tempDir, "${clipId}_full.wav")
                AudioClipProcessor.writeWav16BitMono(
                    fullWav,
                    slice24k,
                    AudioClipProcessor.TARGET_VOICE_SAMPLE_RATE
                )

                // Prepare crisp 5-second preview clip for ear-check playback
                val previewLen = minOf(slice24k.size, AudioClipProcessor.TARGET_VOICE_SAMPLE_RATE * 5)
                val previewSlice = slice24k.copyOfRange(0, previewLen)
                AudioClipProcessor.applyFadeInOutInPlace(
                    previewSlice,
                    (0.015f * AudioClipProcessor.TARGET_VOICE_SAMPLE_RATE).toInt()
                )
                val previewWav = File(tempDir, "${clipId}_5s.wav")
                AudioClipProcessor.writeWav16BitMono(
                    previewWav,
                    previewSlice,
                    AudioClipProcessor.TARGET_VOICE_SAMPLE_RATE
                )

                val start16k = seg.startSample.coerceIn(0, pcm16k.size)
                val end16k = seg.endSample.coerceIn(start16k, pcm16k.size)
                val seg16k = pcm16k.copyOfRange(start16k, end16k)

                val prov = VoiceProvenance(
                    sourceId = raw.sourceId,
                    sourceKind = raw.sourceKind,
                    sourceTitle = raw.sourceTitle,
                    sourceUrl = raw.sourceUrl,
                    feedUrl = raw.feedUrl,
                    clipStartSec = raw.trimStartSec + seg.startSec,
                    clipEndSec = raw.trimStartSec + seg.endSec,
                    byteStart = raw.byteStart,
                    byteEnd = raw.byteEnd,
                    snrDb = seg.snrDb,
                    harvestedAtMs = nowMs
                )
                allProvenance.add(prov)
                preparedClips.add(
                    PreparedCandidateClip(
                        clipId = clipId,
                        sourceId = raw.sourceId,
                        fullWavFile = fullWav,
                        previewWavFile = previewWav,
                        samples16k = seg16k,
                        durationSec = seg.durationSec,
                        snrDb = seg.snrDb,
                        qualityScore = seg.qualityScore,
                        provenance = prov,
                        passedStrictGate = passedStrict
                    )
                )
            }
        }

        if (preparedClips.isEmpty()) {
            val msg = HostCreationDiagnostics.formatNoSegmentsFailure(
                hostName = cleanName,
                harvest = effectiveDiagnostics,
                decodedSeconds = totalDecodedSec,
                decodeFailures = decodeFailures,
                rejectedSegmentCounts = rejectedSegmentCounts
            )
            AppLogger.w("HostPipeline", msg)
            return@withContext HostCreationOutcome.Failed(msg)
        }

        // Speaker embedding verification (3D-Speaker CAM++ downloaded on first use)
        onProgress(
            HostCreationStep.VERIFYING,
            "Preparing on-device speaker verification model (3D-Speaker CAM++)...",
            0.62f
        )
        val modelRes = modelManager.ensureSpeakerEmbeddingModelDownloaded { label, p ->
            onProgress(HostCreationStep.VERIFYING, label, 0.62f + p * 0.16f)
        }

        if (modelRes.isFailure) {
            val reason = "Speaker verification model unavailable (${modelRes.exceptionOrNull()?.message ?: "download failed"}). Listen to 5s clips and tap $cleanName's voice."
            AppLogger.w("HostPipeline", reason)
            val session = buildUnembeddedEarCheckSession(
                hostKey = hostKey,
                displayName = cleanName,
                candidate = candidate,
                clips = preparedClips,
                reason = reason,
                rssFeedUrls = harvest.rssFeedUrls,
                showNotes = harvest.showNotesSnippets,
                allProvenance = allProvenance
            )
            return@withContext HostCreationOutcome.NeedsEarCheck(session)
        }

        val modelFile = modelRes.getOrThrow()
        val strictClips = preparedClips.filter { it.passedStrictGate }
        val clipsForEmbedding = if (strictClips.isNotEmpty()) strictClips else preparedClips

        val embeddedSegments = mutableListOf<EmbeddedSegment>()
        var provider: SpeakerEmbeddingProvider? = null
        try {
            provider = SherpaSpeakerEmbeddingProvider(modelFile)
            for ((idx, clip) in clipsForEmbedding.withIndex()) {
                kotlinx.coroutines.currentCoroutineContext().ensureActive()
                val frac = 0.78f + 0.18f * ((idx + 1).toFloat() / clipsForEmbedding.size.coerceAtLeast(1))
                onProgress(
                    HostCreationStep.VERIFYING,
                    "Extracting speaker voiceprint ${idx + 1}/${clipsForEmbedding.size}...",
                    frac
                )
                val emb = provider.extractEmbedding(
                    clip.samples16k,
                    SherpaSpeakerEmbeddingProvider.MODEL_SAMPLE_RATE
                ) ?: continue
                embeddedSegments.add(
                    EmbeddedSegment(
                        segmentId = clip.clipId,
                        sourceId = clip.sourceId,
                        wavPath = clip.fullWavFile.absolutePath,
                        previewWavPath = clip.previewWavFile.absolutePath,
                        durationSec = clip.durationSec,
                        snrDb = clip.snrDb,
                        qualityScore = clip.qualityScore,
                        embedding = emb,
                        provenance = clip.provenance
                    )
                )
            }
        } catch (t: Throwable) {
            AppLogger.e("HostPipeline", "Speaker embedding runtime failed: ${t.message}", t)
            val session = buildUnembeddedEarCheckSession(
                hostKey = hostKey,
                displayName = cleanName,
                candidate = candidate,
                clips = preparedClips,
                reason = "On-device speaker embedding unavailable (${t.message ?: "runtime error"}). Please verify by ear.",
                rssFeedUrls = harvest.rssFeedUrls,
                showNotes = harvest.showNotesSnippets,
                allProvenance = allProvenance
            )
            return@withContext HostCreationOutcome.NeedsEarCheck(session)
        } finally {
            provider?.close()
        }

        if (embeddedSegments.isEmpty()) {
            val session = buildUnembeddedEarCheckSession(
                hostKey = hostKey,
                displayName = cleanName,
                candidate = candidate,
                clips = preparedClips,
                reason = "Could not extract voiceprints from candidate clips. Please verify by ear.",
                rssFeedUrls = harvest.rssFeedUrls,
                showNotes = harvest.showNotesSnippets,
                allProvenance = allProvenance
            )
            return@withContext HostCreationOutcome.NeedsEarCheck(session)
        }

        // Only auto-verify if segments passed strict VAD/SNR gate; otherwise force ear-check
        val decision = SpeakerIdentityVerifier.verifyCrossSource(
            segments = embeddedSegments,
            cosineThreshold = SpeakerIdentityVerifier.DEFAULT_COSINE_THRESHOLD,
            minIndependentSources = SpeakerIdentityVerifier.DEFAULT_MIN_INDEPENDENT_SOURCES
        )

        if (decision is VerificationDecision.Verified && strictClips.isNotEmpty()) {
            onProgress(HostCreationStep.VERIFYING, "Cross-source identity verified! Saving host...", 0.98f)
            val winning = decision.winningCluster
            val clipDir = hostRepository.getHostClipsDir(hostKey)
            clipDir.listFiles()?.forEach { it.delete() }

            // Save up to 3 best clips (preferring distinct sources for richer provenance)
            val pickedMembers = pickBestClusterMembers(winning.members, maxCount = 3)
            val refClips = pickedMembers.mapIndexed { idx, seg ->
                val dest = File(clipDir, "clip_${idx + 1}.wav")
                File(seg.wavPath).copyTo(dest, overwrite = true)
                VerifiedReferenceClip(
                    clipId = "clip_${idx + 1}",
                    wavPath = dest.absolutePath,
                    durationSec = seg.durationSec,
                    provenance = seg.provenance,
                    clusterSimilarity = SpeakerIdentityVerifier.cosineSimilarity(seg.embedding, winning.centroid)
                )
            }

            val existing = hostRepository.getHost(hostKey)
            val profile = HostProfile(
                id = hostKey,
                displayName = cleanName,
                normalizedName = normName,
                wikidataQid = candidate?.qid ?: existing?.wikidataQid,
                description = candidate?.description?.ifBlank { existing?.description.orEmpty() }
                    ?: existing?.description.orEmpty(),
                occupation = candidate?.occupation?.ifBlank { existing?.occupation.orEmpty() }
                    ?: existing?.occupation.orEmpty(),
                wikipediaTitle = candidate?.wikipediaTitle?.ifBlank { cleanName } ?: cleanName,
                wikiquoteTitle = candidate?.wikipediaTitle?.ifBlank { cleanName } ?: cleanName,
                accentColorHex = existing?.accentColorHex ?: HostKeyUtil.accentColorFor(hostKey),
                verificationStatus = HostVerificationStatus.VERIFIED_AUTO,
                verificationNote = decision.note,
                verificationConfidence = decision.confidence,
                referenceClips = refClips,
                speakerEmbedding = winning.centroid.toList(),
                embeddingModelId = ModelDownloadManager.SPEAKER_EMBEDDING_MODEL_ID,
                provenance = refClips.map { it.provenance },
                rssFeedUrls = (existing?.rssFeedUrls.orEmpty() + harvest.rssFeedUrls).distinct(),
                showNotesSnippets = (harvest.showNotesSnippets + existing?.showNotesSnippets.orEmpty()).distinct().take(10),
                createdAtMs = existing?.createdAtMs ?: nowMs,
                updatedAtMs = nowMs
            )
            hostRepository.saveHost(profile)
            syncVerifiedHostToCatalog(profile)
            tempDir.deleteRecursively()
            AppLogger.i("HostPipeline", "Auto-verified host '${profile.displayName}' (${profile.id}): ${decision.note}")
            return@withContext HostCreationOutcome.Verified(profile)
        }

        // Ambiguous or relaxed-only -> 5-second Ear-Check UI (never silently clone!)
        val clusters = when (decision) {
            is VerificationDecision.Ambiguous -> decision.clusters
            is VerificationDecision.Verified -> decision.allClusters
        }
        val reason = when (decision) {
            is VerificationDecision.Ambiguous -> decision.reason
            is VerificationDecision.Verified -> "Audio quality needed manual review. Tap ▶ to confirm $cleanName's voice."
        }
        val candidatesForUi = clusters.take(4).mapNotNull { cluster ->
            val rep = cluster.members.firstOrNull() ?: return@mapNotNull null
            EarCheckCandidate(
                candidateId = rep.segmentId,
                clusterId = cluster.clusterId,
                fullWavPath = rep.wavPath,
                previewWavPath = rep.previewWavPath,
                durationSec = rep.durationSec,
                snrDb = rep.snrDb,
                provenance = rep.provenance,
                embedding = cluster.centroid.toList(),
                clusterSize = cluster.members.size,
                distinctSourceCount = cluster.distinctSourceCount,
                clusterAvgCosine = if (cluster.distinctSourceCount >= 2) {
                    cluster.avgCrossSourceCosine
                } else {
                    cluster.avgIntraCosine
                }
            )
        }

        val session = EarCheckSession(
            hostKey = hostKey,
            displayName = cleanName,
            candidateEntity = candidate,
            reason = reason,
            candidates = candidatesForUi,
            embeddingModelId = ModelDownloadManager.SPEAKER_EMBEDDING_MODEL_ID,
            rssFeedUrls = harvest.rssFeedUrls,
            showNotesSnippets = harvest.showNotesSnippets,
            allProvenance = allProvenance
        )
        AppLogger.i("HostPipeline", "Ear-check required for '$cleanName': $reason (${candidatesForUi.size} candidates)")
        HostCreationOutcome.NeedsEarCheck(session)
    }

    /**
     * Finalizes a host after the user listens to 5-second ear-check clips and taps the right voice.
     */
    suspend fun confirmEarCheckSelection(
        session: EarCheckSession,
        chosen: EarCheckCandidate
    ): HostProfile = withContext(Dispatchers.IO) {
        val nowMs = System.currentTimeMillis()
        val clipDir = hostRepository.getHostClipsDir(session.hostKey)
        clipDir.listFiles()?.forEach { it.delete() }

        val permanentWav = File(clipDir, "clip_1.wav")
        val srcFile = File(chosen.fullWavPath)
        require(srcFile.exists()) { "Selected ear-check clip file no longer exists" }
        srcFile.copyTo(permanentWav, overwrite = true)

        val refClip = VerifiedReferenceClip(
            clipId = "clip_1",
            wavPath = permanentWav.absolutePath,
            durationSec = chosen.durationSec,
            provenance = chosen.provenance,
            clusterSimilarity = if (chosen.clusterAvgCosine > 0f) chosen.clusterAvgCosine else 1.0f
        )

        val existing = hostRepository.getHost(session.hostKey)
        val cand = session.candidateEntity
        val profile = HostProfile(
            id = session.hostKey,
            displayName = session.displayName,
            normalizedName = HostKeyUtil.normalizeName(session.displayName),
            wikidataQid = cand?.qid ?: existing?.wikidataQid,
            description = cand?.description?.ifBlank { existing?.description.orEmpty() }
                ?: existing?.description.orEmpty(),
            occupation = cand?.occupation?.ifBlank { existing?.occupation.orEmpty() }
                ?: existing?.occupation.orEmpty(),
            wikipediaTitle = cand?.wikipediaTitle?.ifBlank { session.displayName } ?: session.displayName,
            wikiquoteTitle = cand?.wikipediaTitle?.ifBlank { session.displayName } ?: session.displayName,
            accentColorHex = existing?.accentColorHex ?: HostKeyUtil.accentColorFor(session.hostKey),
            verificationStatus = HostVerificationStatus.VERIFIED_EAR_CHECK,
            verificationNote = "Confirmed by user ear-check from ${chosen.provenance.sourceTitle} (SNR ${"%.0f".format(chosen.snrDb)} dB).",
            verificationConfidence = if (chosen.clusterAvgCosine > 0f) chosen.clusterAvgCosine else 1.0f,
            referenceClips = listOf(refClip),
            speakerEmbedding = chosen.embedding,
            embeddingModelId = if (chosen.embedding.isNotEmpty()) session.embeddingModelId else "",
            provenance = listOf(chosen.provenance),
            rssFeedUrls = (existing?.rssFeedUrls.orEmpty() + session.rssFeedUrls).distinct(),
            showNotesSnippets = (session.showNotesSnippets + existing?.showNotesSnippets.orEmpty()).distinct().take(10),
            createdAtMs = existing?.createdAtMs ?: nowMs,
            updatedAtMs = nowMs
        )
        hostRepository.saveHost(profile)
        syncVerifiedHostToCatalog(profile)
        cleanupEarCheckCache(session.hostKey)
        AppLogger.i("HostPipeline", "Ear-check confirmed for '${profile.displayName}' (${profile.id})")
        profile
    }

    fun cleanupEarCheckCache(hostKey: String) {
        File(context.cacheDir, "ear_check/${sanitizeKey(hostKey)}").deleteRecursively()
    }

    /**
     * Syncs a verified HostProfile into VoiceCatalogRepository as a cached custom figure
     * (unless already represented by a curated bundled figure) so the existing Studio debate
     * flow can immediately select and voice the new host.
     */
    fun syncVerifiedHostToCatalog(profile: HostProfile) {
        val clipPath = profile.primaryClipPath ?: return
        val clipFile = File(clipPath)
        if (!clipFile.exists() || clipFile.length() < 44_000L) return

        // Do not overwrite curated bundled figures
        val existingBundled = voiceCatalogRepo.figures.value.firstOrNull { fig ->
            !fig.isCustom && HostKeyUtil.normalizeName(fig.displayName) == profile.normalizedName
        }
        if (existingBundled != null) return

        val figureId = "host_${HostKeyUtil.normalizeName(profile.id)}"
        val fig = VoiceFigure(
            id = figureId,
            displayName = profile.displayName,
            category = profile.occupation.split(",").firstOrNull()?.trim()?.takeIf { it.isNotBlank() }?.take(18)
                ?: "Host Library",
            bioHint = profile.description.ifBlank { profile.verificationNote }.take(90),
            verified = profile.referenceClips.firstOrNull()?.sampleTranscript?.isNotBlank() == true,
            audioUrl = profile.provenance.firstOrNull()?.sourceUrl ?: "file://$clipPath",
            trimStartSec = 0f,
            trimEndSec = profile.referenceClips.firstOrNull()?.durationSec ?: 10f,
            sampleTranscript = profile.referenceClips.firstOrNull()?.sampleTranscript.orEmpty(),
            wikipediaTitle = profile.wikipediaTitle.ifBlank { profile.displayName },
            wikiquoteTitle = profile.wikiquoteTitle.ifBlank { profile.displayName },
            accentColorHex = profile.accentColorHex,
            isCustom = true
        )
        voiceCatalogRepo.installLocalCachedVoice(fig, clipFile)
    }

    fun removeSyncedHostFromCatalog(hostId: String) {
        val figureId = "host_${HostKeyUtil.normalizeName(hostId)}"
        voiceCatalogRepo.removeCustomFigure(figureId)
    }

    private suspend fun tryExtractSingleEmbedding(
        decoded: DecodedAudio,
        onProgress: (String, Float) -> Unit
    ): Pair<List<Float>, String> {
        val res = modelManager.ensureSpeakerEmbeddingModelDownloaded(onProgress)
        val file = res.getOrNull() ?: return emptyList<Float>() to ""
        var provider: SpeakerEmbeddingProvider? = null
        return try {
            provider = SherpaSpeakerEmbeddingProvider(file)
            val emb = provider.extractEmbedding(decoded.samples, decoded.sampleRate)
            if (emb != null && emb.isNotEmpty()) {
                emb.toList() to provider.modelId
            } else {
                emptyList<Float>() to ""
            }
        } catch (_: Throwable) {
            emptyList<Float>() to ""
        } finally {
            provider?.close()
        }
    }

    private fun pickBestClusterMembers(
        members: List<EmbeddedSegment>,
        maxCount: Int
    ): List<EmbeddedSegment> {
        val picked = mutableListOf<EmbeddedSegment>()
        val usedSources = HashSet<String>()
        // First take the highest-ranked clip from each distinct source
        for (m in members) {
            if (picked.size >= maxCount) break
            if (usedSources.add(m.sourceId)) {
                picked.add(m)
            }
        }
        // Fill remaining slots with highest-ranked clips if needed
        for (m in members) {
            if (picked.size >= maxCount) break
            if (m !in picked) picked.add(m)
        }
        return picked
    }

    private fun buildUnembeddedEarCheckSession(
        hostKey: String,
        displayName: String,
        candidate: WikidataCandidate?,
        clips: List<PreparedCandidateClip>,
        reason: String,
        rssFeedUrls: List<String>,
        showNotes: List<String>,
        allProvenance: List<VoiceProvenance>
    ): EarCheckSession {
        // Pick up to 4 cleanest clips preferring distinct sources
        val sorted = clips.sortedByDescending { it.snrDb + it.qualityScore * 5f }
        val chosen = mutableListOf<PreparedCandidateClip>()
        val seenSources = HashSet<String>()
        for (c in sorted) {
            if (chosen.size >= 4) break
            if (seenSources.add(c.sourceId)) chosen.add(c)
        }
        for (c in sorted) {
            if (chosen.size >= 4) break
            if (c !in chosen) chosen.add(c)
        }

        val candidates = chosen.mapIndexed { idx, c ->
            EarCheckCandidate(
                candidateId = c.clipId,
                clusterId = idx,
                fullWavPath = c.fullWavFile.absolutePath,
                previewWavPath = c.previewWavFile.absolutePath,
                durationSec = c.durationSec,
                snrDb = c.snrDb,
                provenance = c.provenance,
                embedding = emptyList(),
                clusterSize = 1,
                distinctSourceCount = 1,
                clusterAvgCosine = 0f
            )
        }
        return EarCheckSession(
            hostKey = hostKey,
            displayName = displayName,
            candidateEntity = candidate,
            reason = reason,
            candidates = candidates,
            embeddingModelId = "",
            rssFeedUrls = rssFeedUrls,
            showNotesSnippets = showNotes,
            allProvenance = allProvenance
        )
    }

    private fun sanitizeKey(id: String): String =
        id.replace(Regex("[^A-Za-z0-9_-]"), "_").ifBlank { "host" }
}
