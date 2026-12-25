package com.debatecast.app.ui

import android.app.Application
import android.content.Intent
import androidx.core.content.FileProvider
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.debatecast.app.DebateCastApp
import com.debatecast.app.data.AudioClipProcessor
import com.debatecast.app.data.EpisodeRepository
import com.debatecast.app.data.HostCreationOutcome
import com.debatecast.app.engine.AssemblyConfig
import com.debatecast.app.engine.EpisodeAudioAssembler
import com.debatecast.app.engine.ScriptChecker
import com.debatecast.app.engine.SpeakerVoiceProfile
import com.debatecast.app.model.DialogueTurn
import com.debatecast.app.model.EarCheckCandidate
import com.debatecast.app.model.Episode
import com.debatecast.app.model.EpisodeChaptersSidecar
import com.debatecast.app.model.EpisodeLength
import com.debatecast.app.model.EpisodeStatus
import com.debatecast.app.model.GenerationProgress
import com.debatecast.app.model.GroundingStatus
import com.debatecast.app.model.HostCreationStep
import com.debatecast.app.model.HostCreationUiState
import com.debatecast.app.model.HostKeyUtil
import com.debatecast.app.model.HostProfile
import com.debatecast.app.model.LlmModelTier
import com.debatecast.app.model.StorageStats
import com.debatecast.app.model.TurnType
import com.debatecast.app.model.VoiceFigure
import com.debatecast.app.model.WikidataCandidate
import com.debatecast.app.service.EpisodeGenerationService
import com.debatecast.app.util.AppLogger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import java.io.File
import java.util.UUID

class DebateViewModel(application: Application) : AndroidViewModel(application) {

    private val app = application as DebateCastApp
    private val container = app.container

    val modelStatus = container.modelManager.status
    val figures = container.voiceCatalogRepo.figures
    val hosts = container.hostRepo.hosts
    val catalogVersion = container.voiceCatalogRepo.catalogVersion
    val episodes = container.episodeRepo.episodes
    val playbackState = container.playerManager.state
    val updateInfo = container.updateManager.updateInfo
    val isCheckingUpdates = container.updateManager.isChecking
    val apkDownloadProgress = container.updateManager.apkDownloadProgress
    val logLines = AppLogger.lines

    private val _selectedSpeakerIds = MutableStateFlow(listOf("barack_obama", "benjamin_netanyahu"))
    val selectedSpeakerIds: StateFlow<List<String>> = _selectedSpeakerIds.asStateFlow()

    private val _hostMode = MutableStateFlow(true)
    val hostMode = _hostMode.asStateFlow()
    fun setHostMode(enabled: Boolean) { _hostMode.value = enabled }

    private val _episodeHostIds = MutableStateFlow<List<String>>(emptyList())
    val episodeHostIds = _episodeHostIds.asStateFlow()

    fun toggleEpisodeHost(id: String) {
        val current = _episodeHostIds.value
        if (id in current) _episodeHostIds.value = current - id
        else if (current.size < 2) _episodeHostIds.value = current + id
    }

    private val _topic = MutableStateFlow("")
    val topic: StateFlow<String> = _topic.asStateFlow()

    private val _episodeLength = MutableStateFlow(EpisodeLength.MEDIUM)
    val episodeLength: StateFlow<EpisodeLength> = _episodeLength.asStateFlow()

    private val _includeHost = MutableStateFlow(true)
    val includeHost: StateFlow<Boolean> = _includeHost.asStateFlow()

    private val _generationProgress = MutableStateFlow(GenerationProgress())
    val generationProgress: StateFlow<GenerationProgress> = _generationProgress.asStateFlow()

    private val _activeReviewEpisodeId = MutableStateFlow<String?>(null)
    val activeReviewEpisodeId: StateFlow<String?> = _activeReviewEpisodeId.asStateFlow()

    private val _activePlayerEpisodeId = MutableStateFlow<String?>(null)
    val activePlayerEpisodeId: StateFlow<String?> = _activePlayerEpisodeId.asStateFlow()

    private val _voiceSearchState = MutableStateFlow<String?>(null)
    val voiceSearchState: StateFlow<String?> = _voiceSearchState.asStateFlow()

    private val _hostCreationState = MutableStateFlow(HostCreationUiState())
    val hostCreationState: StateFlow<HostCreationUiState> = _hostCreationState.asStateFlow()

    private val _snackbarMessage = MutableStateFlow<String?>(null)
    val snackbarMessage: StateFlow<String?> = _snackbarMessage.asStateFlow()

    private val _uploadedLogUrl = MutableStateFlow<String?>(null)
    val uploadedLogUrl: StateFlow<String?> = _uploadedLogUrl.asStateFlow()

    private val _isUploadingLogs = MutableStateFlow(false)
    val isUploadingLogs: StateFlow<Boolean> = _isUploadingLogs.asStateFlow()

    private val _storageStats = MutableStateFlow(computeStorageStats())
    val storageStats: StateFlow<StorageStats> = _storageStats.asStateFlow()

    private var activeGenerationJob: Job? = null
    private var activeHostJob: Job? = null

    fun refreshStorageStats() {
        _storageStats.value = computeStorageStats()
    }

    private fun computeStorageStats(): StorageStats {
        val (llmBytes, voiceBytes) = container.modelManager.computeModelStorageBytes()
        return StorageStats(
            llmBytes = llmBytes,
            voiceEngineBytes = voiceBytes,
            episodesBytes = container.episodeRepo.totalStorageBytes(),
            freeDeviceBytes = container.modelManager.getFreeStorageBytes()
        )
    }

    fun consumeSnackbar() {
        _snackbarMessage.value = null
    }

    fun showMessage(msg: String) {
        _snackbarMessage.value = msg
    }

    fun dismissGenerationError() {
        _generationProgress.value = _generationProgress.value.copy(error = null)
    }

    fun cancelActiveGeneration() {
        val job = activeGenerationJob
        if (job != null && job.isActive) {
            AppLogger.w("Generation", "User canceled active generation/voicing task")
            _generationProgress.value = _generationProgress.value.copy(detail = "Canceling…", canCancel = false)
            job.cancel()
            _snackbarMessage.value = "Canceled."
        }
    }

    fun buildFullLogReport(): String = AppLogger.buildFullReport()

    fun clearLogs() {
        AppLogger.clear()
        _uploadedLogUrl.value = null
    }

    fun uploadDiagnosticLogs(onUrlReady: (String) -> Unit = {}) {
        if (_isUploadingLogs.value) return
        viewModelScope.launch {
            _isUploadingLogs.value = true
            val res = AppLogger.uploadLogReport()
            _isUploadingLogs.value = false
            res.onSuccess { url ->
                _uploadedLogUrl.value = url
                _snackbarMessage.value = "Log link ready & copied!"
                onUrlReady(url)
            }.onFailure { err ->
                _snackbarMessage.value = "Log upload failed: ${err.message}"
            }
        }
    }

    fun toggleSpeaker(figureId: String) {
        val current = _selectedSpeakerIds.value
        _selectedSpeakerIds.value = when {
            figureId in current -> current - figureId
            current.size < 4 -> current + figureId
            else -> {
                _snackbarMessage.value = "You can pick up to 4 speakers per debate."
                current
            }
        }
    }

    fun setTopic(value: String) {
        _topic.value = value
    }

    fun setEpisodeLength(length: EpisodeLength) {
        _episodeLength.value = length
    }

    fun setIncludeHost(enabled: Boolean) {
        _includeHost.value = enabled
    }

    fun openScriptReview(episodeId: String?) {
        _activeReviewEpisodeId.value = episodeId
    }

    fun openPlayer(episodeId: String?) {
        _activePlayerEpisodeId.value = episodeId
    }

    fun downloadLocalModels() {
        if (modelStatus.value.isDownloading) return
        viewModelScope.launch {
            try {
                EpisodeGenerationService.start(app, "DebateCast AI Setup", "Downloading local AI models...")
            } catch (_: Throwable) {
            }
            val result = container.modelManager.ensureAllModelsDownloaded { label, frac ->
                EpisodeGenerationService.update(app, "DebateCast AI Setup", label, (frac * 100).toInt())
            }
            EpisodeGenerationService.stop(app)
            refreshStorageStats()
            result.onSuccess {
                _snackbarMessage.value = "On-device AI models ready!"
            }.onFailure { err ->
                _snackbarMessage.value = "Model download failed: ${err.message}"
            }
        }
    }

    fun selectLlmTier(tier: LlmModelTier) {
        container.modelManager.selectTier(tier)
        refreshStorageStats()
    }

    fun deleteAllModels() {
        container.modelManager.deleteAllModels()
        refreshStorageStats()
        _snackbarMessage.value = "Local AI models cleared."
    }

    fun searchAndAddOnlineVoice(name: String) {
        if (name.isBlank()) return
        viewModelScope.launch {
            _voiceSearchState.value = "Searching online for \"$name\"..."
            val found = container.onlineVoiceFinder.findVoiceForName(name) { status ->
                _voiceSearchState.value = status
            }
            found.onSuccess { fig ->
                _voiceSearchState.value = "Downloading & verifying clean speech clip..."
                val cached = container.voiceCatalogRepo.ensureVoiceReference(fig) { status ->
                    _voiceSearchState.value = status
                }
                cached.onSuccess {
                    container.voiceCatalogRepo.addOrUpdateCustomFigure(fig)
                    if (fig.id !in _selectedSpeakerIds.value && _selectedSpeakerIds.value.size < 4) {
                        _selectedSpeakerIds.value = _selectedSpeakerIds.value + fig.id
                    }
                    _voiceSearchState.value = null
                    _snackbarMessage.value = "Added voice for ${fig.displayName}!"
                }.onFailure { err ->
                    _voiceSearchState.value = null
                    _snackbarMessage.value = "Found recording but failed to decode audio: ${err.message}"
                }
            }.onFailure { err ->
                _voiceSearchState.value = null
                _snackbarMessage.value = err.message ?: "No clean voice found for $name"
            }
        }
    }

    fun previewVoiceSample(figure: VoiceFigure) {
        viewModelScope.launch {
            _snackbarMessage.value = "Loading real clip for ${figure.displayName}..."
            val res = container.voiceCatalogRepo.ensureVoiceReference(figure)
            res.onSuccess { wavFile ->
                container.playerManager.playVoiceSample(wavFile, figure.displayName)
            }.onFailure { err ->
                _snackbarMessage.value = "Could not load sample: ${err.message}"
            }
        }
    }

    fun refreshVoiceSample(figure: VoiceFigure) {
        container.voiceCatalogRepo.clearCachedVoice(figure.id)
        previewVoiceSample(figure)
    }

    fun isVoiceCached(figureId: String): Boolean = container.voiceCatalogRepo.isVoiceCached(figureId)

    fun removeCustomFigure(figureId: String) {
        _selectedSpeakerIds.value = _selectedSpeakerIds.value - figureId
        container.voiceCatalogRepo.removeCustomFigure(figureId)
    }

    // ---- Stage 1: Host Creation, RSS-First Sample Harvest, Speaker Identity Verification & Host Library ----

    fun startCreateHostSearch(nameQuery: String) {
        val clean = nameQuery.trim()
        if (clean.length < 2) {
            _snackbarMessage.value = "Enter a host name (at least 2 characters)."
            return
        }
        activeHostJob?.cancel()
        activeHostJob = viewModelScope.launch {
            _hostCreationState.value = HostCreationUiState(
                step = HostCreationStep.SEARCHING_WIKIDATA,
                query = clean,
                statusDetail = "Resolving \"$clean\" on Wikidata...",
                progressFraction = 0.08f
            )
            val searchRes = container.hostCreationPipeline.searchWikidata(clean)
            searchRes.onSuccess { candidates ->
                if (candidates.isEmpty()) {
                    // No Wikidata hit — proceed directly using normalized name
                    runHostHarvestAndVerify(displayName = clean, candidate = null, forceReverify = false)
                } else {
                    _hostCreationState.value = HostCreationUiState(
                        step = HostCreationStep.DISAMBIGUATING,
                        query = clean,
                        statusDetail = "Select the matching person (or continue by name).",
                        wikidataCandidates = candidates
                    )
                }
            }.onFailure { err ->
                AppLogger.w("Hosts", "Wikidata search failed (${err.message}); falling back to name lookup")
                runHostHarvestAndVerify(displayName = clean, candidate = null, forceReverify = false)
            }
        }
    }

    fun selectWikidataCandidate(candidate: WikidataCandidate?, fallbackName: String) {
        val cleanName = (candidate?.label?.ifBlank { fallbackName } ?: fallbackName).trim()
        if (cleanName.length < 2) return
        val existing = container.hostRepo.findByQidOrName(candidate?.qid, cleanName)
        if (existing != null && existing.isVerified) {
            _hostCreationState.value = HostCreationUiState()
            _snackbarMessage.value = "${existing.displayName} is already verified in your Host Library."
            return
        }
        activeHostJob?.cancel()
        activeHostJob = viewModelScope.launch {
            runHostHarvestAndVerify(displayName = cleanName, candidate = candidate, forceReverify = false)
        }
    }

    fun reverifyHost(host: HostProfile) {
        val cand = host.wikidataQid?.let { qid ->
            WikidataCandidate(
                qid = qid,
                label = host.displayName,
                description = host.description,
                occupation = host.occupation,
                wikipediaTitle = host.wikipediaTitle
            )
        }
        activeHostJob?.cancel()
        activeHostJob = viewModelScope.launch {
            runHostHarvestAndVerify(displayName = host.displayName, candidate = cand, forceReverify = true)
        }
    }

    private suspend fun runHostHarvestAndVerify(
        displayName: String,
        candidate: WikidataCandidate?,
        forceReverify: Boolean
    ) {
        try {
            _hostCreationState.value = HostCreationUiState(
                step = HostCreationStep.HARVESTING,
                query = displayName,
                statusDetail = "Starting RSS-first audio harvest for $displayName...",
                progressFraction = 0.05f
            )
            val outcome = container.hostCreationPipeline.createOrVerifyHost(
                displayName = displayName,
                candidate = candidate,
                forceReverify = forceReverify
            ) { step, detail, frac ->
                _hostCreationState.value = _hostCreationState.value.copy(
                    step = step,
                    statusDetail = detail,
                    progressFraction = frac
                )
            }
            when (outcome) {
                is HostCreationOutcome.Verified -> {
                    _hostCreationState.value = HostCreationUiState()
                    refreshStorageStats()
                    _snackbarMessage.value = "Host verified: ${outcome.profile.displayName}!"
                }
                is HostCreationOutcome.NeedsEarCheck -> {
                    _hostCreationState.value = HostCreationUiState(
                        step = HostCreationStep.EAR_CHECK_REQUIRED,
                        query = displayName,
                        statusDetail = outcome.session.reason,
                        earCheckSession = outcome.session
                    )
                }
                is HostCreationOutcome.Failed -> {
                    _hostCreationState.value = HostCreationUiState(
                        step = HostCreationStep.ERROR,
                        query = displayName,
                        errorMessage = outcome.message
                    )
                }
            }
        } catch (_: CancellationException) {
            _hostCreationState.value = HostCreationUiState()
        } catch (t: Throwable) {
            val msg = t.message?.takeIf { it.isNotBlank() } ?: t.javaClass.simpleName
            AppLogger.e("Hosts", "Host creation failed: $msg", t)
            _hostCreationState.value = HostCreationUiState(
                step = HostCreationStep.ERROR,
                query = displayName,
                errorMessage = msg
            )
        }
    }

    fun previewEarCheckCandidate(candidate: EarCheckCandidate) {
        val file = File(candidate.previewWavPath).takeIf { it.exists() }
            ?: File(candidate.fullWavPath).takeIf { it.exists() }
        if (file == null) {
            _snackbarMessage.value = "Preview audio clip is unavailable."
            return
        }
        container.playerManager.playVoiceSample(
            file = file,
            label = "5s Ear-Check: ${candidate.provenance.sourceTitle.take(36)}"
        )
    }

    fun confirmEarCheckCandidate(candidate: EarCheckCandidate) {
        val session = _hostCreationState.value.earCheckSession ?: return
        container.playerManager.stop()
        viewModelScope.launch {
            try {
                val saved = container.hostCreationPipeline.confirmEarCheckSelection(session, candidate)
                _hostCreationState.value = HostCreationUiState()
                refreshStorageStats()
                _snackbarMessage.value = "Ear-check confirmed: ${saved.displayName} saved to Host Library!"
            } catch (t: Throwable) {
                _snackbarMessage.value = "Failed to save host: ${t.message}"
            }
        }
    }

    fun cancelHostCreation() {
        activeHostJob?.cancel()
        activeHostJob = null
        _hostCreationState.value.earCheckSession?.let {
            container.hostCreationPipeline.cleanupEarCheckCache(it.hostKey)
        }
        container.playerManager.stop()
        _hostCreationState.value = HostCreationUiState()
    }

    fun previewHostClip(host: HostProfile) {
        val path = host.primaryClipPath
        if (path.isNullOrBlank()) {
            _snackbarMessage.value = "No reference audio clip saved for ${host.displayName}."
            return
        }
        val file = File(path)
        if (!file.exists()) {
            _snackbarMessage.value = "Reference clip file missing; tap Re-verify."
            return
        }
        container.playerManager.playVoiceSample(file, host.displayName)
    }

    fun deleteHost(hostId: String) {
        val syncedFigureId = "host_${HostKeyUtil.normalizeName(hostId)}"
        _selectedSpeakerIds.value = _selectedSpeakerIds.value - syncedFigureId
        container.hostCreationPipeline.removeSyncedHostFromCatalog(hostId)
        _episodeHostIds.value = _episodeHostIds.value - hostId
        container.hostRepo.deleteHost(hostId)
        refreshStorageStats()
        _snackbarMessage.value = "Host removed from library."
    }

    /**
     * Step 1: Research real sources + run local LiteRT-LM Gemma 4 to produce grounded English script.
     * Opens the Script Review screen immediately when finished so the user can read & edit before voicing.
     */
    fun generateScript() {
        val selected = _selectedSpeakerIds.value.mapNotNull { container.voiceCatalogRepo.getFigureById(it) }
        val cleanTopic = _topic.value.trim()
        if (selected.size < 2) {
            _snackbarMessage.value = "Select at least 2 speakers to start a debate."
            return
        }
        if (cleanTopic.length < 3) {
            _snackbarMessage.value = "Enter a debate topic first."
            return
        }
        if (!container.modelManager.isLlmReady()) {
            _snackbarMessage.value = "Download the local AI models first (1-tap setup above)."
            return
        }

        launchScriptGeneration(
            selected = selected,
            cleanTopic = cleanTopic,
            length = _episodeLength.value,
            includeHost = _includeHost.value,
            replaceEpisodeId = null
        )
    }

    fun draftHostEpisode(previous: Episode? = null, turnId: String? = null) {
        val ids = previous?.speakerIds ?: _episodeHostIds.value
        val topic = previous?.topic ?: _topic.value.trim()
        launchDraft("Writing Host Episode") {
            require(container.modelManager.isLlmReady()) { "Download Gemma in Studio first." }
            val draft = container.hostEpisodePipeline.draft(
                container.modelManager.getLlmModelFile(), ids, topic, previous, turnId
            ) { detail, fraction ->
                _generationProgress.value = _generationProgress.value.copy(
                    stage = "Writing Host Episode", detail = detail, fraction = fraction
                )
                EpisodeGenerationService.update(app, "Writing Host Episode", detail, (fraction * 100).toInt())
            }
            check(previous == null || previous == container.episodeRepo.getEpisode(previous.id)) {
                "Script changed during generation. Please try again."
            }
            draft
        }
    }

    fun regenerateScript(episode: Episode) {
        if (episode.hostScript != null) return draftHostEpisode(episode)
        val selected = episode.speakerIds.mapNotNull { container.voiceCatalogRepo.getFigureById(it) }
        if (selected.size < 2) {
            _snackbarMessage.value = "Speakers for this episode are no longer in the catalog."
            return
        }
        if (!container.modelManager.isLlmReady()) {
            _snackbarMessage.value = "Download Gemma 4 first."
            return
        }
        val length = when {
            episode.turns.size <= 10 -> EpisodeLength.SHORT
            episode.turns.size >= 18 -> EpisodeLength.DEEP
            else -> EpisodeLength.MEDIUM
        }
        launchScriptGeneration(
            selected = selected,
            cleanTopic = episode.topic,
            length = length,
            includeHost = episode.includeHost,
            replaceEpisodeId = episode.id
        )
    }

    private fun launchScriptGeneration(
        selected: List<VoiceFigure>,
        cleanTopic: String,
        length: EpisodeLength,
        includeHost: Boolean,
        replaceEpisodeId: String?
    ) {
        launchDraft("Writing Debate Script") {
            AppLogger.i("Studio", "Drafting script: speakers=${selected.map { it.displayName }}, topic='$cleanTopic', len=$length")
            val research = container.sourceResearchService.researchDebate(
                speakers = selected,
                topic = cleanTopic
            ) { status ->
                _generationProgress.value = _generationProgress.value.copy(
                    stage = "Researching Real Sources",
                    detail = status,
                    fraction = 0.22f
                )
                EpisodeGenerationService.update(app, "Writing Debate Script", status, 22)
            }

            AppLogger.i("Studio", "Research complete: ${research.sources.size} sources, warnings=${research.warnings.size}")
            if (research.sources.isEmpty()) {
                throw IllegalStateException("No real online sources were retrieved. Check your internet connection.")
            }

            _generationProgress.value = _generationProgress.value.copy(
                stage = "Drafting Grounded Script On-Device",
                detail = "Running ${container.modelManager.selectedTier().displayName} locally...",
                fraction = 0.35f
            )
            EpisodeGenerationService.update(app, "Writing Debate Script", "Drafting English script on-device...", 35)

            val scriptResult = container.scriptEngine.generateDebateScript(
                modelFile = container.modelManager.getLlmModelFile(),
                speakers = selected,
                topic = cleanTopic,
                sources = research.sources,
                length = length,
                includeHost = includeHost
            ) { streamed, frac ->
                val overall = 0.35f + frac * 0.62f
                _generationProgress.value = _generationProgress.value.copy(
                    stage = "Drafting Grounded Script On-Device",
                    detail = "Grounding dialogue strictly in ${research.sources.size} real sources...",
                    fraction = overall,
                    streamedPreview = streamed.takeLast(240)
                )
                EpisodeGenerationService.update(
                    app,
                    "Writing Debate Script",
                    "Drafting script (${(overall * 100).toInt()}%)...",
                    (overall * 100).toInt()
                )
            }

            val episodeId = replaceEpisodeId
                ?: "ep_${System.currentTimeMillis()}_${UUID.randomUUID().toString().take(6)}"
            Episode(
                id = episodeId,
                title = scriptResult.title,
                topic = cleanTopic,
                createdAtMs = System.currentTimeMillis(),
                speakerIds = selected.map { it.id },
                speakerNames = selected.map { it.displayName },
                includeHost = includeHost,
                sources = research.sources,
                turns = scriptResult.turns,
                status = EpisodeStatus.SCRIPT_READY,
                researchWarnings = research.warnings
            )
        }
    }

    private fun launchDraft(title: String, generate: suspend () -> Episode) {
        if (_generationProgress.value.active) return
        val startMs = System.currentTimeMillis()
        activeGenerationJob = viewModelScope.launch {
            try {
                EpisodeGenerationService.start(app, title, "Researching real sources...")
            } catch (_: Throwable) {
            }
            _generationProgress.value = GenerationProgress(
                active = true,
                stage = "Researching Real Sources",
                detail = "Collecting verified Wikipedia & Wikiquote excerpts...",
                fraction = 0.08f,
                startedAtMs = startMs,
                canCancel = true
            )

            try {
                val episode = generate()
                saveDraft(episode)
                refreshStorageStats()
                _generationProgress.value = GenerationProgress()
                _activeReviewEpisodeId.value = episode.id
            } catch (_: CancellationException) {
                _generationProgress.value = GenerationProgress()
            } catch (t: Throwable) {
                val errDetail = if (t is kotlinx.serialization.SerializationException) {
                    "Gemma returned incomplete or invalid JSON. Please try again."
                } else t.message?.takeIf { it.isNotBlank() } ?: "${t.javaClass.simpleName} (see diagnostic logs)"
                AppLogger.e("Studio", "Script generation failed: $errDetail", t)
                _generationProgress.value = GenerationProgress(
                    active = false,
                    error = errDetail
                )
                _snackbarMessage.value = "Script error: $errDetail"
            } finally {
                activeGenerationJob = null
                EpisodeGenerationService.stop(app)
            }
        }
    }

    fun updateEpisodeTitle(episodeId: String, newTitle: String) {
        val clean = newTitle.trim()
        if (clean.isEmpty()) return
        val ep = container.episodeRepo.getEpisode(episodeId) ?: return
        container.episodeRepo.saveEpisode(ep.copy(title = clean))
    }

    private fun saveDraft(episode: Episode) {
        container.episodeRepo.saveEpisode(episode)
        if (episode.hostScript != null) {
            if (playbackState.value.episodeId == episode.id) stopPlayback()
            if (_activePlayerEpisodeId.value == episode.id) openPlayer(null)
        }
    }

    private fun saveTurns(episode: Episode, turns: List<DialogueTurn>) {
        if (_generationProgress.value.active) return
        saveDraft(
            if (episode.hostScript != null) ScriptChecker.draft(episode, turns)
            else episode.copy(turns = turns)
        )
    }

    fun saveHostTurn(
        episodeId: String, turnId: String?, type: TurnType, speakerId: String,
        text: String, sourceIds: List<String>
    ) {
        val episode = container.episodeRepo.getEpisode(episodeId) ?: return
        if (episode.hostScript == null || text.isBlank()) return
        val silent = type == TurnType.DIRECTION
        val speaker = episode.speakerIds.zip(episode.speakerNames).toMap()[speakerId]
        val turn = DialogueTurn(
            id = turnId ?: UUID.randomUUID().toString(), type = type,
            speakerId = if (silent) "" else speakerId,
            speakerName = if (silent) "Direction" else speaker ?: return,
            text = text.trim(), sourceIds = if (silent) emptyList() else sourceIds
        )
        val updated = if (turnId == null) episode.turns + turn
            else episode.turns.map { if (it.id == turnId) turn else it }
        saveTurns(episode, updated)
    }

    fun updateTurnText(episodeId: String, turnId: String, newText: String) {
        val ep = container.episodeRepo.getEpisode(episodeId) ?: return
        saveTurns(ep, ep.turns.map { t ->
            if (t.id == turnId) t.copy(text = newText.trim()) else t
        })
    }

    fun moveTurn(episodeId: String, turnId: String, delta: Int) {
        val ep = container.episodeRepo.getEpisode(episodeId) ?: return
        val list = ep.turns.toMutableList()
        val idx = list.indexOfFirst { it.id == turnId }
        val target = idx + delta
        if (idx < 0 || target !in list.indices) return
        val item = list.removeAt(idx)
        list.add(target, item)
        saveTurns(ep, list)
    }

    fun deleteTurn(episodeId: String, turnId: String) {
        val ep = container.episodeRepo.getEpisode(episodeId) ?: return
        val remaining = ep.turns.filterNot { it.id == turnId }
        if (remaining.isEmpty()) return
        saveTurns(ep, remaining)
    }

    fun addTurn(episodeId: String, speakerId: String, speakerName: String, text: String) {
        val ep = container.episodeRepo.getEpisode(episodeId) ?: return
        if (text.isBlank()) return
        val newTurn = DialogueTurn(
            id = UUID.randomUUID().toString(),
            speakerId = speakerId,
            speakerName = speakerName,
            text = text.trim(),
            sourceIds = emptyList(),
            groundingStatus = if (speakerId == "host") GroundingStatus.HOST_TRANSITION else GroundingStatus.PARTIAL,
            groundingNote = "Edited manually by you"
        )
        saveTurns(ep, ep.turns + newTurn)
    }

    /**
     * Step 2: After the user reads/approves the script, download any missing verified voice clips
     * (~300 KB each) and synthesize the full English podcast locally using ZipVoice Distill INT8.
     */
    fun approveAndVoice(reviewed: Episode) {
        if (_generationProgress.value.active) return
        val episodeId = reviewed.id
        AppLogger.i("Voicing", "Approve & Voice tapped for episodeId=$episodeId")
        val ep = container.episodeRepo.getEpisode(episodeId)
        if (ep == null) {
            val msg = "Episode $episodeId not found in storage"
            AppLogger.e("Voicing", msg)
            _generationProgress.value = GenerationProgress(active = false, error = msg)
            return
        }

        if (_activeReviewEpisodeId.value != episodeId || reviewed != ep ||
            (ep.hostScript != null && !ScriptChecker.check(ep).canApprove)
        ) {
            _generationProgress.value = GenerationProgress(error = "Review the current script and resolve all issues first.")
            return
        }
        if (playbackState.value.episodeId == episodeId) stopPlayback()
        val spoken = ep.spokenTurns
        val previousStatus = ep.status
        val startMs = System.currentTimeMillis()
        activeGenerationJob = viewModelScope.launch {
            try {
                EpisodeGenerationService.start(app, "Voicing Podcast Episode", "Preparing speaker voices...")
            } catch (t: Throwable) {
                AppLogger.w("Voicing", "Foreground service start skipped: ${t.message}", t)
            }
            _generationProgress.value = GenerationProgress(
                active = true,
                stage = "Preparing AI-generated Voices",
                detail = "Loading verified voice samples...",
                fraction = 0.05f,
                startedAtMs = startMs,
                canCancel = true
            )

            try {
                container.episodeRepo.saveEpisode(ep.copy(status = EpisodeStatus.VOICING))
                if (!container.modelManager.isTtsReady()) {
                    AppLogger.i("Voicing", "ZipVoice not downloaded yet — auto-downloading (162 MB) before voicing")
                    container.modelManager.ensureAllModelsDownloaded { label, p ->
                        val frac = 0.02f + p * 0.16f
                        _generationProgress.value = _generationProgress.value.copy(
                            stage = "Downloading Upgraded Voice Engine",
                            detail = label,
                            fraction = frac
                        )
                        EpisodeGenerationService.update(
                            app,
                            "Downloading Voice Engine",
                            label,
                            (frac * 100).toInt()
                        )
                    }.getOrThrow()
                }
                val profiles = mutableMapOf<String, SpeakerVoiceProfile>()
                val voiceFingerprints = mutableMapOf<String, String>()

                val bundledAnnouncer = container.voiceEngine.loadBundledHostProfile()
                if (bundledAnnouncer != null) {
                    profiles[EpisodeAudioAssembler.ANNOUNCER_SPEAKER_ID] = bundledAnnouncer
                    voiceFingerprints[EpisodeAudioAssembler.ANNOUNCER_SPEAKER_ID] =
                        "announcer_${bundledAnnouncer.audio.samples.size}"
                    if (ep.includeHost) {
                        profiles["host"] = bundledAnnouncer
                        voiceFingerprints["host"] = "host_${bundledAnnouncer.audio.samples.size}"
                    }
                    AppLogger.i(
                        "Voicing",
                        "Loaded bundled Announcer/Host profile: ${bundledAnnouncer.audio.samples.size} samples @ ${bundledAnnouncer.audio.sampleRate} Hz"
                    )
                }

                val uniqueSpeakerIds = spoken.map { it.speakerId }.filter { it != "host" }.distinct()
                AppLogger.i("Voicing", "Preparing ${uniqueSpeakerIds.size} speaker voice profiles: $uniqueSpeakerIds")
                var needsPocketFallback = false
                for ((i, spkId) in uniqueSpeakerIds.withIndex()) {
                    if (ep.hostScript != null) {
                        val host = container.hostRepo.getHost(spkId)
                        val clip = host?.takeIf { it.isVerified }?.referenceClips?.firstOrNull()
                        check(clip != null && File(clip.wavPath).isFile) {
                            "Missing verified reference for $spkId. Re-verify in Hosts."
                        }
                        val refText = clip.sampleTranscript.trim()
                        if (refText.isBlank()) needsPocketFallback = true
                        val wavFile = File(clip.wavPath)
                        profiles[spkId] = SpeakerVoiceProfile(AudioClipProcessor.readWav(wavFile), refText)
                        voiceFingerprints[spkId] = "${clip.clipId}_${wavFile.length()}_${wavFile.lastModified()}"
                        continue
                    }
                    val figure = container.voiceCatalogRepo.getFigureById(spkId)
                        ?: throw IllegalStateException("Speaker profile missing for $spkId")
                    val frac = 0.05f + 0.20f * ((i + 1).toFloat() / uniqueSpeakerIds.size.coerceAtLeast(1))
                    _generationProgress.value = _generationProgress.value.copy(
                        stage = "Preparing AI-generated Voices",
                        detail = "Fetching clean voice clip for ${figure.displayName}...",
                        fraction = frac
                    )
                    EpisodeGenerationService.update(
                        app,
                        "Voicing Podcast Episode",
                        "Preparing voice: ${figure.displayName}",
                        (frac * 100).toInt()
                    )
                    AppLogger.i(
                        "Voicing",
                        "Ensuring voice reference for ${figure.displayName} (${figure.audioUrl}, range=${figure.byteStart}..${figure.byteEnd}, trim=${figure.trimStartSec}..${figure.trimEndSec}s)"
                    )
                    val wavRes = container.voiceCatalogRepo.ensureVoiceReference(figure)
                    val wavFile = wavRes.getOrThrow()
                    val decoded = container.voiceCatalogRepo.loadVoiceSamples(spkId)
                    val refText = if (figure.verified) figure.sampleTranscript.trim() else ""
                    if (refText.isBlank()) needsPocketFallback = true
                    AppLogger.i(
                        "Voicing",
                        "Voice profile ready for ${figure.displayName}: ${wavFile.length()} bytes, ${decoded.samples.size} samples @ ${decoded.sampleRate} Hz, zipVoiceTranscript=${refText.isNotBlank()}"
                    )
                    profiles[spkId] = SpeakerVoiceProfile(
                        audio = decoded,
                        referenceText = refText
                    )
                    voiceFingerprints[spkId] = "${figure.id}_${wavFile.length()}_${wavFile.lastModified()}"
                }

                if (needsPocketFallback && !container.modelManager.isPocketTtsReady()) {
                    AppLogger.i("Voicing", "Custom speaker without transcript detected — downloading Pocket TTS fallback")
                    container.modelManager.ensurePocketFallbackDownloaded { label, p ->
                        _generationProgress.value = _generationProgress.value.copy(
                            stage = "Preparing Custom Voice Engine",
                            detail = label,
                            fraction = 0.22f + p * 0.05f
                        )
                    }.getOrThrow()
                }

                val outFile = container.episodeRepo.getAudioOutputFile(ep.id)
                val chaptersFile = container.episodeRepo.getChaptersOutputFile(ep.id)
                val turnCacheDir = container.episodeRepo.getTurnCacheDir(ep.id)
                val assemblyConfig = AssemblyConfig(
                    syntheticLabel = ep.effectiveSyntheticLabel,
                    voiceFingerprints = voiceFingerprints
                )
                AppLogger.i(
                    "Voicing",
                    "Starting Stage 3 assembly & mastering for ${spoken.size} turns -> ${outFile.absolutePath}"
                )
                val assembled = container.voiceEngine.synthesizeAndMasterEpisode(
                    episode = ep,
                    zipVoiceDir = container.modelManager.getZipVoiceDir(),
                    pocketModelDir = container.modelManager.getPocketTtsDir().takeIf { container.modelManager.isPocketTtsReady() },
                    speakerProfiles = profiles,
                    outputM4aFile = outFile,
                    chaptersOutputFile = chaptersFile,
                    turnCacheDir = turnCacheDir,
                    assembler = container.audioAssembler,
                    config = assemblyConfig
                ) { completedSpoken, totalSpoken, detail ->
                    val frac = 0.25f + 0.72f * (completedSpoken.toFloat() / totalSpoken.coerceAtLeast(1))
                    AppLogger.i("Voicing", detail)
                    _generationProgress.value = _generationProgress.value.copy(
                        stage = "Cloning & Mastering Episode",
                        detail = detail,
                        fraction = frac
                    )
                    EpisodeGenerationService.update(
                        app,
                        "Voicing Podcast Episode",
                        detail,
                        (frac * 100).toInt()
                    )
                }

                val finalEpisode = ep.copy(
                    turns = assembled.timedTurns,
                    audioPath = assembled.audioFile.absolutePath,
                    chaptersPath = assembled.chaptersFile?.absolutePath,
                    loudnessLufs = kotlin.math.round(assembled.loudnessLufs * 10.0) / 10.0,
                    syntheticLabel = ep.effectiveSyntheticLabel,
                    durationMs = assembled.durationMs,
                    status = EpisodeStatus.VOICED
                )
                container.episodeRepo.saveEpisode(finalEpisode)
                refreshStorageStats()
                _generationProgress.value = GenerationProgress()
                _activeReviewEpisodeId.value = null
                _activePlayerEpisodeId.value = finalEpisode.id
                container.playerManager.playEpisode(finalEpisode, startAtMs = 0L)
                AppLogger.i(
                    "Voicing",
                    "Episode mastered cleanly: ${finalEpisode.audioPath} (${finalEpisode.durationMs} ms, " +
                        "${"%.1f".format(assembled.loudnessLufs)} LUFS, cacheHits=${assembled.cacheHits}, cacheMisses=${assembled.cacheMisses})"
                )
            } catch (_: CancellationException) {
                container.episodeRepo.saveEpisode(ep.copy(status = previousStatus))
                _generationProgress.value = GenerationProgress()
            } catch (t: Throwable) {
                val errDetail = t.message?.takeIf { it.isNotBlank() }
                    ?: "${t.javaClass.simpleName} (see diagnostic logs)"
                AppLogger.e("Voicing", "Voicing failed: $errDetail", t)
                container.episodeRepo.saveEpisode(ep.copy(status = previousStatus))
                _generationProgress.value = GenerationProgress(
                    active = false,
                    error = errDetail
                )
                _snackbarMessage.value = "Voicing error: $errDetail"
            } finally {
                activeGenerationJob = null
                EpisodeGenerationService.stop(app)
            }
        }
    }

    fun loadEpisodeChapters(episode: Episode): EpisodeChaptersSidecar? =
        container.episodeRepo.loadChapters(episode)

    fun buildShareAudioIntent(episode: Episode): Intent? {
        val path = episode.audioPath ?: return null
        val file = File(path)
        if (!file.exists()) {
            _snackbarMessage.value = "Episode audio file not found."
            return null
        }
        val uri = FileProvider.getUriForFile(app, "${app.packageName}.fileprovider", file)
        val mime = if (file.extension.equals("wav", ignoreCase = true)) "audio/wav" else "audio/mp4"
        val separator = if (episode.hostScript != null) " & " else " vs. "
        val description = "${episode.effectiveSyntheticLabel} • ${episode.speakerNames.joinToString(separator)}"
        val send = Intent(Intent.ACTION_SEND).apply {
            type = mime
            putExtra(Intent.EXTRA_STREAM, uri)
            putExtra(Intent.EXTRA_SUBJECT, episode.title)
            putExtra(Intent.EXTRA_TEXT, "DebateCast: ${episode.title} — Topic: ${episode.topic} ($description)")
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        return Intent.createChooser(send, "Share Podcast Audio").addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    }

    fun formatTranscriptForShare(episode: Episode): String =
        EpisodeRepository.formatTranscriptForShare(episode)

    fun playEpisode(episode: Episode, startAtMs: Long? = null) {
        container.playerManager.playEpisode(episode, startAtMs)
    }

    fun togglePlayPause() = container.playerManager.togglePlayPause()
    fun seekTo(ms: Long) = container.playerManager.seekTo(ms)
    fun skipBy(deltaMs: Long) = container.playerManager.skipBy(deltaMs)
    fun setPlaybackSpeed(speed: Float) = container.playerManager.setSpeed(speed)
    fun stopPlayback() = container.playerManager.stop()

    fun deleteEpisode(episodeId: String) {
        if (playbackState.value.episodeId == episodeId) {
            container.playerManager.stop()
        }
        if (_activePlayerEpisodeId.value == episodeId) _activePlayerEpisodeId.value = null
        if (_activeReviewEpisodeId.value == episodeId) _activeReviewEpisodeId.value = null
        container.episodeRepo.deleteEpisode(episodeId)
        refreshStorageStats()
        _snackbarMessage.value = "Episode deleted."
    }

    fun checkForUpdates() {
        viewModelScope.launch {
            val info = container.updateManager.checkForUpdates()
            _snackbarMessage.value = when {
                info.error != null -> "Update check: ${info.error}"
                info.hasAppUpdate -> "Update v${info.latestVersion} available! Tap Install Update."
                info.catalogUpdated -> "Voice catalog updated to v${info.catalogVersion}!"
                else -> "DebateCast v${info.currentVersion} is up to date."
            }
        }
    }

    fun installAvailableUpdate() {
        val url = updateInfo.value?.apkDownloadUrl ?: return
        viewModelScope.launch {
            val res = container.updateManager.downloadAndInstallApk(url)
            res.onFailure { err ->
                _snackbarMessage.value = "Update download failed: ${err.message}"
            }
        }
    }

    fun getGitHubRepoSlug(): String = container.updateManager.getGitHubRepoSlug()
    fun setGitHubRepoSlug(slug: String) {
        container.updateManager.setGitHubRepoSlug(slug)
        _snackbarMessage.value = "Update source saved: $slug"
    }

    fun getUpdateManifestUrl(): String = container.updateManager.getUpdateManifestUrl()
    fun setUpdateManifestUrl(url: String) {
        container.updateManager.setUpdateManifestUrl(url)
        _snackbarMessage.value = "Update manifest URL saved."
    }
}
