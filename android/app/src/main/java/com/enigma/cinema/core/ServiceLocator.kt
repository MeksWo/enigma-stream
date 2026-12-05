package com.enigma.cinema.core

import android.content.Context
import com.enigma.cinema.EnigmaApp
import com.enigma.cinema.core.network.AppUpdateChecker
import com.enigma.cinema.core.network.EnigmaHttpClient
import com.enigma.cinema.core.prefs.EnigmaPreferences
import com.enigma.cinema.data.CatalogRepository
import com.enigma.cinema.engine.Extractors
import com.enigma.cinema.engine.LocalMediaProxyServer
import com.enigma.cinema.engine.NuvioQuickJsRunner
import com.enigma.cinema.engine.StreamAggregator
import com.enigma.cinema.engine.TorrentEngine
import com.enigma.cinema.subtitle.AcousticSyncEngine
import com.enigma.cinema.subtitle.SubtitleRepository
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

class ServiceLocator(context: Context) {
    val appContext: Context = context.applicationContext
    val prefs = EnigmaPreferences(appContext)
    val http = EnigmaHttpClient(appContext.cacheDir)
    val updateChecker = AppUpdateChecker(http)
    val catalog = CatalogRepository(http)
    val extractors = Extractors(http)
    val nuvio = NuvioQuickJsRunner(appContext, http)
    val torrentEngine = TorrentEngine(appContext, http)
    val proxyServer = LocalMediaProxyServer(http, torrentEngine)
    val streamAggregator = StreamAggregator(http, extractors, nuvio, proxyServer)
    val subtitleRepo = SubtitleRepository(http)
    val acousticSync = AcousticSyncEngine(http, appContext.cacheDir)
    private val warmupScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    fun warmUpAsync() {
        warmupScope.launch {
            http.warmUpHosts(
                listOf(
                    "raw.githubusercontent.com",
                    "api.themoviedb.org",
                    "graphql.anilist.co",
                    "arm.haglund.dev",
                    "megaplay.buzz",
                    "enc-dec.app",
                    "kisskh.ovh",
                    "otakudesu.blog",
                    "torrentio.strem.fun",
                    "itorrents.org",
                    "subs5.strem.io",
                    "opensubtitles-v3.strem.io"
                )
            )
            nuvio.warmUp()
        }
    }

    fun clearAllRuntimeCaches() {
        catalog.clearCache()
        extractors.clearCaches()
        nuvio.clearCache()
        streamAggregator.clearCache()
        subtitleRepo.clearCache()
        acousticSync.clearCache()
        proxyServer.clearCache()
        http.clearDnsCache()
        prefs.clearAppCache()
        runCatching { EnigmaApp.instance.clearCoilCaches() }
        warmupScope.launch {
            runCatching { torrentEngine.stopAll() }
        }
    }
}
