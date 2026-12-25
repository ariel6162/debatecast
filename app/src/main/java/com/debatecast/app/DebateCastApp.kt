package com.debatecast.app

import android.app.Application
import com.debatecast.app.data.EpisodeRepository
import com.debatecast.app.data.HostCreationPipeline
import com.debatecast.app.data.HostEpisodePipeline
import com.debatecast.app.data.HostRepository
import com.debatecast.app.data.ModelDownloadManager
import com.debatecast.app.data.OnlineVoiceFinder
import com.debatecast.app.data.RssFirstSampleHarvester
import com.debatecast.app.data.SampleHarvester
import com.debatecast.app.data.SourceResearchService
import com.debatecast.app.data.VoiceCatalogRepository
import com.debatecast.app.data.WikidataIdentityResolver
import com.debatecast.app.engine.EpisodeAudioAssembler
import com.debatecast.app.engine.LiteRtScriptEngine
import com.debatecast.app.engine.VoiceCloningEngine
import com.debatecast.app.service.EpisodePlayerManager
import com.debatecast.app.update.AppUpdateManager
import com.debatecast.app.util.AppLogger

class AppContainer(app: Application) {
    val modelManager = ModelDownloadManager(app)
    val voiceCatalogRepo = VoiceCatalogRepository(app)
    val onlineVoiceFinder = OnlineVoiceFinder()
    val wikidataResolver = WikidataIdentityResolver()
    val hostRepo = HostRepository(app)
    val sampleHarvester: SampleHarvester = RssFirstSampleHarvester(
        context = app,
        voiceCatalogRepo = voiceCatalogRepo,
        onlineVoiceFinder = onlineVoiceFinder
    )
    val hostCreationPipeline = HostCreationPipeline(
        context = app,
        wikidataResolver = wikidataResolver,
        sampleHarvester = sampleHarvester,
        modelManager = modelManager,
        hostRepository = hostRepo,
        voiceCatalogRepo = voiceCatalogRepo
    )
    val sourceResearchService = SourceResearchService()
    val episodeRepo = EpisodeRepository(app)
    val scriptEngine = LiteRtScriptEngine(app)
    val hostEpisodePipeline = HostEpisodePipeline(hostRepo, sourceResearchService, scriptEngine)
    val voiceEngine = VoiceCloningEngine(app)
    val audioAssembler = EpisodeAudioAssembler()
    val playerManager = EpisodePlayerManager(app)
    val updateManager = AppUpdateManager(app, voiceCatalogRepo)
}

class DebateCastApp : Application() {
    lateinit var container: AppContainer
        private set

    override fun onCreate() {
        super.onCreate()
        AppLogger.init(this)
        container = AppContainer(this)
    }
}
