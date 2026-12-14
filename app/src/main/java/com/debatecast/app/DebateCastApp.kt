package com.debatecast.app

import android.app.Application
import com.debatecast.app.data.EpisodeRepository
import com.debatecast.app.data.ModelDownloadManager
import com.debatecast.app.data.OnlineVoiceFinder
import com.debatecast.app.data.SourceResearchService
import com.debatecast.app.data.VoiceCatalogRepository
import com.debatecast.app.engine.LiteRtScriptEngine
import com.debatecast.app.engine.VoiceCloningEngine
import com.debatecast.app.service.EpisodePlayerManager
import com.debatecast.app.update.AppUpdateManager
import com.debatecast.app.util.AppLogger

class AppContainer(app: Application) {
    val modelManager = ModelDownloadManager(app)
    val voiceCatalogRepo = VoiceCatalogRepository(app)
    val onlineVoiceFinder = OnlineVoiceFinder()
    val sourceResearchService = SourceResearchService()
    val episodeRepo = EpisodeRepository(app)
    val scriptEngine = LiteRtScriptEngine(app)
    val voiceEngine = VoiceCloningEngine(app)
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
