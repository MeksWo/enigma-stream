package com.enigma.cinema.player

import android.content.ContentResolver
import android.content.Context
import android.net.Uri
import android.os.Handler
import android.os.Looper
import androidx.annotation.OptIn
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MediaItem as Media3Item
import androidx.media3.common.MimeTypes
import androidx.media3.common.PlaybackException
import androidx.media3.common.PlaybackParameters
import androidx.media3.common.Player
import androidx.media3.common.TrackSelectionOverride
import androidx.media3.common.Tracks
import androidx.media3.common.VideoSize
import androidx.media3.common.audio.AudioProcessor
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.HttpDataSource
import androidx.media3.datasource.okhttp.OkHttpDataSource
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.audio.AudioSink
import androidx.media3.exoplayer.audio.DefaultAudioSink
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.exoplayer.trackselection.AdaptiveTrackSelection
import androidx.media3.exoplayer.trackselection.DefaultTrackSelector
import androidx.media3.exoplayer.upstream.DefaultBandwidthMeter
import androidx.media3.exoplayer.upstream.DefaultLoadErrorHandlingPolicy
import androidx.media3.exoplayer.upstream.LoadErrorHandlingPolicy
import com.enigma.cinema.core.ServiceLocator
import com.enigma.cinema.core.prefs.EnigmaPreferences
import com.enigma.cinema.engine.MediaInspector
import com.enigma.cinema.core.model.AcousticSyncState
import com.enigma.cinema.core.model.EpisodeItem
import com.enigma.cinema.core.model.MediaDetails
import com.enigma.cinema.core.model.MediaItem
import com.enigma.cinema.core.model.StreamCandidate
import com.enigma.cinema.core.model.SubtitleCue
import com.enigma.cinema.core.model.SubtitlePiecewiseSegment
import com.enigma.cinema.core.model.SubtitleTrack
import com.enigma.cinema.subtitle.AcousticSyncEngine
import com.enigma.cinema.subtitle.SubtitleParser
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.math.abs
import kotlin.math.round

data class VideoQualityTrackOption(
    val id: String,
    val label: String,
    val width: Int,
    val height: Int,
    val bitrate: Int,
    val groupIndex: Int,
    val trackIndex: Int,
    val isSelected: Boolean
)

data class AudioTrackOption(
    val id: String,
    val label: String,
    val language: String,
    val channels: Int,
    val groupIndex: Int,
    val trackIndex: Int,
    val isSelected: Boolean
)

data class PlayerUiState(
    val isOpen: Boolean = false,
    val isLoadingServers: Boolean = false,
    val isBuffering: Boolean = false,
    val isPlaying: Boolean = false,
    val title: String = "",
    val episodeLabel: String = "",
    val mediaItem: MediaItem? = null,
    val mediaDetails: MediaDetails? = null,
    val season: Int = 1,
    val episode: Int = 1,
    val episodes: List<EpisodeItem> = emptyList(),
    val streams: List<StreamCandidate> = emptyList(),
    val activeStreamIndex: Int = 0,
    val currentPositionMs: Long = 0L,
    val durationMs: Long = 0L,
    val bufferedPositionMs: Long = 0L,
    val videoWidth: Int = 0,
    val videoHeight: Int = 0,
    val videoPixelRatio: Float = 1.0f,
    val playbackSpeed: Float = 1.0f,
    val zoomToFill: Boolean = false,
    val resizeMode: Int = 0, // 0=Fit, 1=Zoom/Crop, 2=Fill
    val statsHudText: String = "",
    val qualityTracks: List<VideoQualityTrackOption> = emptyList(),
    val selectedAutoQuality: Boolean = true,
    val audioTracks: List<AudioTrackOption> = emptyList(),
    val subtitleTracks: List<SubtitleTrack> = emptyList(),
    val activeSubtitleTrack: SubtitleTrack? = null,
    val altSubtitleCandidate: SubtitleTrack? = null,
    val subtitleEnabled: Boolean = true,
    val activeSubtitleText: String = "",
    val subtitleLoading: Boolean = false,
    val subtitleSyncOffsetSec: Double = 0.0,
    val subtitleSyncRate: Double = 1.0,
    val acousticState: AcousticSyncState = AcousticSyncState(),
    val showSkipIntro: Boolean = false,
    val showSkipOutro: Boolean = false,
    val nextEpCountdownSec: Int? = null,
    val nextEpisodeAvailable: EpisodeItem? = null,
    val errorBanner: String? = null,
    val toastMessage: String? = null,
    val playerRevision: Int = 0
)

@OptIn(UnstableApi::class)
class EnigmaPlayerController(
    private val context: Context,
    private val services: ServiceLocator
) {
    private val scopeExceptionHandler = CoroutineExceptionHandler { _, err ->
        val msg = err.localizedMessage ?: err::class.java.simpleName
        _state.update {
            if (it.isOpen) {
                it.copy(
                    isLoadingServers = false,
                    isBuffering = false,
                    errorBanner = "Pemutaran bermasalah ($msg). Coba pilih server lain."
                )
            } else it
        }
    }
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate + scopeExceptionHandler)
    private val ioCleanupScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    val audioProcessor = EnigmaAudioProcessor()

    private val _state = MutableStateFlow(PlayerUiState())
    val state: StateFlow<PlayerUiState> = _state.asStateFlow()

    var player: ExoPlayer? = null
        private set

    private var openJob: Job? = null
    private var subJob: Job? = null
    private var tickerJob: Job? = null
    private var tier2LoopJob: Job? = null
    private var nextCountdownJob: Job? = null
    private var toastJob: Job? = null
    private var bufferingWatchdogJob: Job? = null
    private var manualSyncJob: Job? = null
    private var manualSubSearchJob: Job? = null
    private var p2pCleanupJob: Job? = null
    private var p2pSwitchSeq: Long = 0L
    private var activeServerEverReady: Boolean = false

    private var rawSubtitleCues: List<SubtitleCue> = emptyList()
    private var bakedSubtitleCues: List<SubtitleCue> = emptyList()
    private var activePiecewiseSegments: List<SubtitlePiecewiseSegment>? = null
    private var bakedScale: Double = 1.0
    private var bakedOffset: Double = 0.0
    private var providerSubPool: List<SubtitleTrack> = emptyList()
    private var origMediaLang: String = "en"
    private var resolvedImdbId: String? = null
    private var resolvedSubSeason: Int = 1
    private var episodeIntroStartSec: Double? = null
    private var episodeIntroEndSec: Double? = null
    private var episodeOutroStartSec: Double? = null
    private var episodeOutroEndSec: Double? = null

    private var pendingResumeSec: Long = 0L
    private var resumeApplied: Boolean = false
    private var introAutoSkipped: Boolean = false
    private var outroAutoSkipped: Boolean = false
    private var nextUpDismissed: Boolean = false
    private var userManualSubSync: Boolean = false
    private var lastTier2DriftCheckMs: Long = 0L
    private var lastHistorySaveMs: Long = 0L
    private var subRequestSeq: Int = 0
    private var movieCompletedRemoved: Boolean = false
    private var autoSubRetryCount: Int = 0
    private var failedServerIndices = mutableSetOf<Int>()
    private var currentBufferMode: String = services.prefs.prefs.value.bufferMode
    private var lastQualityPref: String = services.prefs.prefs.value.qualityPref
    private var forcePlatformDecoderOnly: Boolean = false
    private var manualAutoQualitySelected: Boolean = services.prefs.prefs.value.qualityPref == "auto"
    private var manualQualityOverride: Boolean = false
    private var manualSelectedTrackId: String? = null

    private var onPlaybackEpisodeChanged: ((MediaItem, Int, Int) -> Unit)? = null

    init {
        buildExoPlayer()
        scope.launch {
            services.prefs.prefs.collect { p ->
                audioProcessor.configureDsp(p.audioProfile, p.audioNorm, p.audioBoost)
                if (p.bufferMode != currentBufferMode) {
                    currentBufferMode = p.bufferMode
                    val st = _state.value
                    val curPosMs = player?.currentPosition ?: 0L
                    buildExoPlayer()
                    if (st.isOpen && st.streams.isNotEmpty()) {
                        if (curPosMs >= 3_000L) {
                            pendingResumeSec = curPosMs / 1000L
                            resumeApplied = false
                        }
                        playServerAt(st.activeStreamIndex)
                    }
                } else if (p.qualityPref != lastQualityPref) {
                    manualAutoQualitySelected = p.qualityPref == "auto"
                    manualQualityOverride = false
                    manualSelectedTrackId = null
                    lastQualityPref = p.qualityPref
                    applyQualityConstraints(p.qualityPref)
                }
            }
        }
    }

    fun setEpisodeChangedListener(listener: (MediaItem, Int, Int) -> Unit) {
        onPlaybackEpisodeChanged = listener
    }

    private fun buildExoPlayer() {
        runCatching { player?.release() }
        player = null
        val prefs = services.prefs.prefs.value
        val (minBuf, maxBuf, startBuf, rebuf) = when (prefs.bufferMode) {
            "lite", "fast" -> listOf(12_000, 25_000, 1_500, 3_000)
            "normal" -> listOf(20_000, 45_000, 2_500, 5_000)
            else -> listOf(28_000, 60_000, 2_500, 5_000)
        }
        val loadControl = DefaultLoadControl.Builder()
            .setBufferDurationsMs(minBuf, maxBuf, startBuf, rebuf)
            .build()

        fun createExo(extMode: Int): ExoPlayer {
            val renderersFactory = object : DefaultRenderersFactory(context) {
                override fun buildAudioSink(
                    context: Context,
                    enableFloatOutput: Boolean,
                    enableAudioTrackPlaybackParams: Boolean
                ): AudioSink {
                    return DefaultAudioSink.Builder(context)
                        .setEnableFloatOutput(enableFloatOutput)
                        .setEnableAudioTrackPlaybackParams(enableAudioTrackPlaybackParams)
                        .setAudioProcessors(arrayOf<AudioProcessor>(audioProcessor))
                        .build()
                }
            }.setExtensionRendererMode(extMode)

            val okFactory = OkHttpDataSource.Factory(services.http.playerOkHttpClient)
            val loadErrorPolicy = object : DefaultLoadErrorHandlingPolicy() {
                override fun getRetryDelayMsFor(loadErrorInfo: LoadErrorHandlingPolicy.LoadErrorInfo): Long {
                    val uri = loadErrorInfo.loadEventInfo.uri.toString()
                    if (uri.contains("/torrent?")) {
                        val err = loadErrorInfo.exception
                        if (err is HttpDataSource.InvalidResponseCodeException) {
                            if (err.responseCode in setOf(404, 416)) return C.TIME_UNSET
                            if (err.responseCode in setOf(503, 504)) {
                                // Retry while swarm has peers or is actively pulling initial header/moov pieces.
                                val swarmAlive = services.torrentEngine.hasActiveDownload() ||
                                    services.torrentEngine.hasActiveSwarm()
                                return if (swarmAlive && loadErrorInfo.errorCount <= 5) {
                                    1500L * loadErrorInfo.errorCount.coerceAtLeast(1)
                                } else {
                                    C.TIME_UNSET
                                }
                            }
                        }
                        val swarmAlive = services.torrentEngine.hasActiveDownload() ||
                            services.torrentEngine.hasActiveSwarm()
                        if (loadErrorInfo.errorCount >= (if (swarmAlive) 4 else 2)) return C.TIME_UNSET
                    }
                    return super.getRetryDelayMsFor(loadErrorInfo)
                }
            }
            val mediaSourceFactory = DefaultMediaSourceFactory(context)
                .setDataSourceFactory(okFactory)
                .setLoadErrorHandlingPolicy(loadErrorPolicy)
            val trackSelector = DefaultTrackSelector(context, AdaptiveTrackSelection.Factory())
            val bandwidthMeter = DefaultBandwidthMeter.Builder(context)
                .setInitialBitrateEstimate(20_000_000L)
                .build()

            return ExoPlayer.Builder(context, renderersFactory)
                .setTrackSelector(trackSelector)
                .setBandwidthMeter(bandwidthMeter)
                .setMediaSourceFactory(mediaSourceFactory)
                .setLoadControl(loadControl)
                .setHandleAudioBecomingNoisy(true)
                .setWakeMode(C.WAKE_MODE_NETWORK)
                .build()
        }

        // Prefer platform hardware MediaCodec first (EXTENSION_RENDERER_MODE_ON), using FFmpeg only as fallback, and fall back to OFF if native FFmpeg fails on device.
        val initialExtMode = if (forcePlatformDecoderOnly) {
            DefaultRenderersFactory.EXTENSION_RENDERER_MODE_OFF
        } else {
            DefaultRenderersFactory.EXTENSION_RENDERER_MODE_ON
        }
        val exo = runCatching {
            createExo(initialExtMode)
        }.recoverCatching {
            forcePlatformDecoderOnly = true
            createExo(DefaultRenderersFactory.EXTENSION_RENDERER_MODE_OFF)
        }.getOrNull() ?: return

        runCatching {
            exo.setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(C.USAGE_MEDIA)
                    .setContentType(C.AUDIO_CONTENT_TYPE_MOVIE)
                    .build(),
                true
            )
        }

        audioProcessor.configureDsp(prefs.audioProfile, prefs.audioNorm, prefs.audioBoost)
        player = exo
        _state.update { it.copy(playerRevision = it.playerRevision + 1) }
        applyQualityConstraints(prefs.qualityPref)

        exo.addListener(object : Player.Listener {
            override fun onPlaybackStateChanged(playbackState: Int) {
                val isBuf = playbackState == Player.STATE_BUFFERING
                _state.update { it.copy(isBuffering = isBuf) }
                if (playbackState == Player.STATE_READY) {
                    activeServerEverReady = true
                    bufferingWatchdogJob?.cancel()
                    if (!resumeApplied && pendingResumeSec >= 3L && exo.duration > 10_000L) {
                        val safeMs = pendingResumeSec * 1000L
                        if (safeMs >= 3_000L && safeMs < exo.duration - 5_000L) {
                            exo.seekTo(safeMs)
                            updateSubtitleTextForSec(safeMs / 1000.0)
                            showToast("Melanjutkan dari ${formatTimeMs(safeMs)}")
                        }
                        resumeApplied = true
                    }
                    runCatching { syncTrackLists() }
                    val stNow = _state.value
                    val activeCand = stNow.streams.getOrNull(stNow.activeStreamIndex)
                    if (stNow.isOpen && !stNow.isLoadingServers && activeCand != null && !isHardsubStream(activeCand) &&
                        stNow.subtitleEnabled && services.prefs.prefs.value.subPriority != "off" &&
                        rawSubtitleCues.isEmpty() && subJob?.isActive != true && autoSubRetryCount < 1
                    ) {
                        autoSubRetryCount++
                        loadSubtitlesAndAutoSync(isRetry = true)
                    }
                }
                if (playbackState == Player.STATE_ENDED) {
                    val st = _state.value
                    val durMs = exo.duration
                    val posMs = exo.currentPosition
                    st.mediaItem?.let { item ->
                        checkAndHandleMovieCompletion(item, (posMs / 1000L).coerceAtLeast(0L), (durMs / 1000L).coerceAtLeast(0L), forceEnded = true)
                        services.prefs.clearResumePosition(item.id, item.type, st.season, st.episode)
                    }
                    if (activeServerEverReady && durMs > 90_000L && posMs > 25_000L && services.prefs.prefs.value.autoNextEp && !nextUpDismissed) {
                        maybeTriggerNextEpisodeCountdown(immediate = false)
                    }
                }
            }

            override fun onIsPlayingChanged(isPlaying: Boolean) {
                _state.update { it.copy(isPlaying = isPlaying) }
            }

            override fun onVideoSizeChanged(videoSize: VideoSize) {
                val safePar = if (videoSize.pixelWidthHeightRatio > 0f && videoSize.pixelWidthHeightRatio.isFinite()) {
                    videoSize.pixelWidthHeightRatio
                } else 1.0f
                _state.update {
                    it.copy(
                        videoWidth = videoSize.width,
                        videoHeight = videoSize.height,
                        videoPixelRatio = safePar
                    )
                }
                runCatching { syncTrackLists() }
            }

            override fun onTracksChanged(tracks: Tracks) {
                runCatching { syncTrackLists() }
            }

            override fun onPlayerError(error: PlaybackException) {
                val isDecoderErr = error.errorCode == PlaybackException.ERROR_CODE_DECODER_INIT_FAILED ||
                    error.errorCode == PlaybackException.ERROR_CODE_DECODING_FAILED ||
                    error.errorCode == PlaybackException.ERROR_CODE_AUDIO_TRACK_INIT_FAILED
                if (isDecoderErr && !forcePlatformDecoderOnly) {
                    forcePlatformDecoderOnly = true
                    val curIdx = _state.value.activeStreamIndex
                    scope.launch {
                        if (_state.value.isOpen) {
                            buildExoPlayer()
                            playServerAt(curIdx)
                        }
                    }
                    return
                }
                attemptServerFailover(error.localizedMessage ?: "Gagal memutar stream")
            }
        })
    }

    private fun findBestSupportedVideoTrack(pref: String): Pair<Int, Int>? {
        val exo = player ?: return null
        val maxTier = when (pref) {
            "720p" -> 720
            "1080p" -> 1080
            "max" -> Int.MAX_VALUE
            else -> return null
        }
        var bestUnder: Triple<Int, Int, Int>? = null // group, track, tier*1_000_000 + bw_scaled
        for ((gi, g) in exo.currentTracks.groups.withIndex()) {
            if (g.type != C.TRACK_TYPE_VIDEO) continue
            for (ti in 0 until g.length) {
                if (!g.isTrackSupported(ti)) continue
                val f = g.getTrackFormat(ti)
                if (f.width <= 0 && f.height <= 0) continue
                val tierH = MediaInspector.classifyVideoTierHeight(f.width, f.height)
                if (tierH <= maxTier) {
                    val rank = tierH * 100_000 + (f.bitrate.coerceAtLeast(0) / 1000)
                    if (bestUnder == null || rank > bestUnder.third) {
                        bestUnder = Triple(gi, ti, rank)
                    }
                }
            }
        }
        return bestUnder?.let { it.first to it.second }
    }

    private fun applyQualityConstraints(pref: String) {
        val exo = player ?: return
        val params = exo.trackSelectionParameters.buildUpon()
        if (manualQualityOverride) {
            if (manualAutoQualitySelected) {
                params.clearOverridesOfType(C.TRACK_TYPE_VIDEO)
                    .clearVideoSizeConstraints()
                    .setForceHighestSupportedBitrate(false)
                _state.update { it.copy(selectedAutoQuality = true) }
                exo.trackSelectionParameters = params.build()
                return
            }
            val selId = manualSelectedTrackId
            if (selId != null) {
                val parts = selId.split('_')
                val gi = parts.getOrNull(0)?.toIntOrNull()
                val ti = parts.getOrNull(1)?.toIntOrNull()
                val vg = if (gi != null) exo.currentTracks.groups.getOrNull(gi) else null
                if (vg != null && vg.type == C.TRACK_TYPE_VIDEO && ti != null && ti in 0 until vg.length && vg.isTrackSupported(ti)) {
                    params.clearOverridesOfType(C.TRACK_TYPE_VIDEO)
                        .clearVideoSizeConstraints()
                        .setForceHighestSupportedBitrate(false)
                        .addOverride(TrackSelectionOverride(vg.mediaTrackGroup, ti))
                    exo.trackSelectionParameters = params.build()
                }
                _state.update { it.copy(selectedAutoQuality = false) }
                return
            }
        }
        if (manualAutoQualitySelected && pref == "auto") {
            params.clearOverridesOfType(C.TRACK_TYPE_VIDEO)
                .clearVideoSizeConstraints()
                .setForceHighestSupportedBitrate(false)
            _state.update { it.copy(selectedAutoQuality = true) }
        } else {
            // Keep AdaptiveTrackSelection active for preset modes (use size bounds instead of pinning a single track override)
            when (pref) {
                "720p" -> params.clearOverridesOfType(C.TRACK_TYPE_VIDEO)
                    .setMaxVideoSize(1288, 760)
                    .setForceHighestSupportedBitrate(true)
                "1080p" -> params.clearOverridesOfType(C.TRACK_TYPE_VIDEO)
                    .setMaxVideoSize(1928, 1120)
                    .setForceHighestSupportedBitrate(true)
                "max" -> params.clearOverridesOfType(C.TRACK_TYPE_VIDEO)
                    .clearVideoSizeConstraints()
                    .setMaxVideoBitrate(Int.MAX_VALUE)
                    .setForceHighestSupportedBitrate(true)
                else -> params.clearOverridesOfType(C.TRACK_TYPE_VIDEO)
                    .clearVideoSizeConstraints()
                    .setForceHighestSupportedBitrate(false)
            }
            _state.update { it.copy(selectedAutoQuality = pref == "auto") }
        }
        exo.trackSelectionParameters = params.build()
    }

    fun openMedia(
        item: MediaItem,
        season: Int = 1,
        episode: Int = 1,
        details: MediaDetails? = null
    ) {
        openJob?.cancel()
        subJob?.cancel()
        tickerJob?.cancel()
        nextCountdownJob?.cancel()
        tier2LoopJob?.cancel()
        bufferingWatchdogJob?.cancel()
        activeServerEverReady = false
        player?.let { p ->
            runCatching {
                p.stop()
                p.clearMediaItems()
                p.seekTo(0L)
            }
        }

        val isSeries = item.type != "movie"
        val cleanSeason = if (isSeries) season.coerceAtLeast(1) else 1
        val cleanEp = if (isSeries) episode.coerceAtLeast(1) else 1
        val episodesList = details?.episodes ?: emptyList()
        val nextEp = if (isSeries && episodesList.isNotEmpty()) {
            episodesList.firstOrNull { it.episodeNumber == cleanEp + 1 && it.released }
        } else null

        val syncKey = buildSyncKey(item, cleanSeason, cleanEp)
        val (savedOff, savedRate) = services.prefs.getSubSyncOffset(syncKey)
        pendingResumeSec = services.prefs.getResumePosition(item.id, item.type, cleanSeason, cleanEp)
        resumeApplied = false
        introAutoSkipped = false
        outroAutoSkipped = false
        nextUpDismissed = false
        userManualSubSync = abs(savedOff) >= 0.05 || abs(savedRate - 1.0) >= 0.001
        lastTier2DriftCheckMs = 0L
        movieCompletedRemoved = false
        autoSubRetryCount = 0
        resolvedSubSeason = cleanSeason
        episodeIntroStartSec = null
        episodeIntroEndSec = null
        episodeOutroStartSec = null
        episodeOutroEndSec = null
        failedServerIndices.clear()
        if (forcePlatformDecoderOnly) {
            forcePlatformDecoderOnly = false
            buildExoPlayer()
        }
        manualAutoQualitySelected = services.prefs.prefs.value.qualityPref == "auto"
        manualQualityOverride = false
        manualSelectedTrackId = null
        rawSubtitleCues = emptyList()
        bakedSubtitleCues = emptyList()
        activePiecewiseSegments = null
        bakedScale = 1.0
        bakedOffset = 0.0
        audioProcessor.clearLiveRing()

        services.prefs.saveToHistory(item, cleanSeason, cleanEp, watchedSeconds = pendingResumeSec.coerceAtLeast(2L))
        onPlaybackEpisodeChanged?.invoke(item, cleanSeason, cleanEp)

        val epMeta = episodesList.firstOrNull { it.episodeNumber == cleanEp }
        val epLabel = if (isSeries) {
            val epTitle = epMeta?.name?.takeIf { it.isNotBlank() }?.let { " • $it" } ?: ""
            "S$cleanSeason E$cleanEp$epTitle"
        } else {
            item.year
        }

        _state.update {
            PlayerUiState(
                isOpen = true,
                isLoadingServers = true,
                isBuffering = true,
                title = item.title,
                episodeLabel = epLabel,
                mediaItem = item,
                mediaDetails = details,
                season = cleanSeason,
                episode = cleanEp,
                episodes = episodesList,
                nextEpisodeAvailable = nextEp,
                subtitleSyncOffsetSec = savedOff,
                subtitleSyncRate = savedRate,
                subtitleEnabled = services.prefs.prefs.value.subPriority != "off"
            )
        }

        startTickers()

        val effectiveDetails = details ?: MediaDetails(
            id = item.id,
            title = item.title,
            format = if (item.type == "anime" && item.tmdbId != item.id) "TV" else "",
            type = item.type,
            poster = item.poster,
            backdrop = item.backdrop,
            year = item.year,
            rating = item.rating,
            tmdbId = item.tmdbId?.takeIf { it.isNotBlank() },
            imdbId = item.imdbId?.takeIf { it.isNotBlank() },
            idMal = item.idMal,
            origLang = item.origLang
        )

        openJob = scope.launch {
            try {
                val payload = services.streamAggregator.getVerifiedStreams(
                    id = item.id,
                    type = item.type,
                    season = cleanSeason,
                    episode = cleanEp,
                    details = effectiveDetails,
                    allowHighRes = services.prefs.prefs.value.qualityPref == "max"
                )
                if (!_state.value.isOpen) return@launch
                providerSubPool = payload.subtitles
                origMediaLang = payload.origLang
                resolvedImdbId = payload.imdbId ?: item.imdbId
                resolvedSubSeason = if (cleanSeason <= 1 && payload.resolvedSeason > 1) payload.resolvedSeason else cleanSeason
                val firstIntro = payload.streams.firstOrNull { it.introStartSec != null && it.introEndSec != null }
                episodeIntroStartSec = firstIntro?.introStartSec
                episodeIntroEndSec = firstIntro?.introEndSec
                val firstOutro = payload.streams.firstOrNull { it.outroStartSec != null && it.outroEndSec != null }
                episodeOutroStartSec = firstOutro?.outroStartSec
                episodeOutroEndSec = firstOutro?.outroEndSec

                if (payload.streams.isEmpty()) {
                    _state.update {
                        it.copy(
                            isLoadingServers = false,
                            isBuffering = false,
                            errorBanner = "Semua server sedang sibuk atau link belum tersedia untuk judul ini."
                        )
                    }
                    return@launch
                }

                _state.update {
                    it.copy(
                        isLoadingServers = false,
                        streams = payload.streams,
                        activeStreamIndex = 0,
                        errorBanner = null
                    )
                }
                playServerAt(0)
                loadSubtitlesAndAutoSync()
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                if (!_state.value.isOpen) return@launch
                _state.update {
                    it.copy(
                        isLoadingServers = false,
                        isBuffering = false,
                        errorBanner = "Gagal memuat server (${t.localizedMessage ?: t::class.java.simpleName})."
                    )
                }
            }
        }
    }

    fun selectServer(index: Int) {
        val list = _state.value.streams
        if (index !in list.indices) return
        val exo = player
        if (exo != null) {
            val posSec = exo.currentPosition / 1000L
            if (posSec >= 3L) {
                pendingResumeSec = posSec
                resumeApplied = false
            } else if (!resumeApplied && pendingResumeSec >= 3L) {
                resumeApplied = false
            }
        }
        val prevIdx = _state.value.activeStreamIndex
        if (!activeServerEverReady && prevIdx != index) {
            failedServerIndices.add(prevIdx)
        }
        val prevCand = list.getOrNull(prevIdx)
        val nextCand = list[index]
        if (nextCand.isP2P) {
            p2pSwitchSeq++
            p2pCleanupJob?.cancel()
        } else if (prevCand?.isP2P == true && !nextCand.isP2P) {
            val stopGen = ++p2pSwitchSeq
            p2pCleanupJob?.cancel()
            p2pCleanupJob = ioCleanupScope.launch {
                if (stopGen == p2pSwitchSeq) {
                    runCatching { services.torrentEngine.stopAll() }
                }
            }
        }
        val toHardsub = isHardsubStream(nextCand)
        val fromHardsub = isHardsubStream(prevCand) && !toHardsub

        nextCountdownJob?.cancel()
        audioProcessor.clearLiveRing()
        val serverSubSeq = if (!toHardsub && (fromHardsub || rawSubtitleCues.isNotEmpty())) ++subRequestSeq else subRequestSeq
        _state.update {
            it.copy(
                activeStreamIndex = index,
                errorBanner = null,
                nextEpCountdownSec = null
            )
        }
        playServerAt(index)
        // Re-verify acoustic lock on new server when subtitle is active, or reload if empty
        scope.launch {
            runCatching {
                if (toHardsub) return@runCatching
                if (fromHardsub && services.prefs.prefs.value.subPriority != "off") {
                    _state.update { it.copy(subtitleEnabled = true) }
                }
                if (rawSubtitleCues.isEmpty() && services.prefs.prefs.value.subPriority != "off") {
                    if (subJob?.isActive != true) {
                        loadSubtitlesAndAutoSync()
                    }
                } else if (rawSubtitleCues.isNotEmpty()) {
                    if (fromHardsub && services.prefs.prefs.value.subPriority != "off") {
                        updateSubtitleTextForSec((player?.currentPosition ?: 0L) / 1000.0)
                    }
                    val activeTrack = _state.value.activeSubtitleTrack
                    val sameProv = nextCand.provider.isNotBlank() &&
                        activeTrack?.provider?.equals(nextCand.provider, ignoreCase = true) == true
                    if (sameProv) {
                        _state.update { it.copy(acousticState = AcousticSyncState("verified", "Sinkron Bawaan Server")) }
                    } else {
                        runBackgroundAcousticCheck(nextCand, rawSubtitleCues, serverSubSeq, applyBakeImmediately = true)
                    }
                }
            }
        }
    }

    private fun playServerAt(index: Int) {
        val cand = _state.value.streams.getOrNull(index) ?: return
        manualQualityOverride = false
        manualSelectedTrackId = null
        manualAutoQualitySelected = services.prefs.prefs.value.qualityPref == "auto"
        bufferingWatchdogJob?.cancel()
        activeServerEverReady = false
        val exo = player ?: buildExoPlayerAndReturn() ?: run {
            _state.update {
                it.copy(
                    isBuffering = false,
                    errorBanner = "Video decoder tidak tersedia di perangkat ini."
                )
            }
            return
        }

        val hardsub = isHardsubStream(cand)
        if (hardsub) {
            showToast("Hardsub Indonesia aktif (${cand.provider})")
            _state.update {
                it.copy(
                    isBuffering = true,
                    errorBanner = null,
                    subtitleEnabled = false,
                    activeSubtitleText = ""
                )
            }
        } else {
            showToast("Memutar via ${cand.provider} (${cand.quality})")
            _state.update { it.copy(isBuffering = true, errorBanner = null) }
        }

        try {
            val media3Builder = Media3Item.Builder().setUri(cand.url)
            when (cand.kind.lowercase()) {
                "hls" -> media3Builder.setMimeType(MimeTypes.APPLICATION_M3U8)
                "dash" -> media3Builder.setMimeType(MimeTypes.APPLICATION_MPD)
            }
            exo.setMediaItem(media3Builder.build())
            exo.setPlaybackParameters(PlaybackParameters(_state.value.playbackSpeed))
            exo.prepare()
            exo.playWhenReady = true
            applyQualityConstraints(services.prefs.prefs.value.qualityPref)

            audioProcessor.liveRingEnabled = true
            startTier2LiveRingLoop()
            startInitialBufferingWatchdog(index, isP2p = cand.isP2P)
        } catch (t: Throwable) {
            attemptServerFailover(t.localizedMessage ?: "Gagal membuka media")
        }
    }

    private fun buildExoPlayerAndReturn(): ExoPlayer? {
        buildExoPlayer()
        return player
    }

    private fun startInitialBufferingWatchdog(expectedIndex: Int, isP2p: Boolean = false) {
        bufferingWatchdogJob?.cancel()
        bufferingWatchdogJob = scope.launch {
            delay(if (isP2p) 24_000L else 15_000L)
            if (isP2p) {
                var extRounds = 0
                while (extRounds < 4 &&
                    _state.value.isOpen &&
                    _state.value.activeStreamIndex == expectedIndex &&
                    !activeServerEverReady &&
                    (services.torrentEngine.hasActiveDownload() || services.torrentEngine.hasActiveSwarm())
                ) {
                    extRounds++
                    delay(20_000L)
                }
            }
            val st = _state.value
            val p = player ?: return@launch
            val stillStalled = st.isOpen &&
                st.activeStreamIndex == expectedIndex &&
                !activeServerEverReady &&
                st.errorBanner == null &&
                p.playbackState == Player.STATE_BUFFERING
            if (stillStalled) {
                attemptServerFailover("Server timeout — mencoba server lain")
            }
        }
    }

    private fun attemptServerFailover(reason: String) {
        bufferingWatchdogJob?.cancel()
        val cur = _state.value.activeStreamIndex
        failedServerIndices.add(cur)
        val streams = _state.value.streams
        val nextIdx = streams.indices.firstOrNull { it !in failedServerIndices }
        if (nextIdx != null) {
            val curName = streams.getOrNull(cur)?.provider ?: "Server"
            val nextName = streams.getOrNull(nextIdx)?.provider ?: "Cadangan"
            showToast("Server $curName bermasalah — beralih ke $nextName...")
            // Post failover onto Main queue instead of mutating ExoPlayer synchronously inside onPlayerError.
            scope.launch {
                if (_state.value.isOpen) {
                    selectServer(nextIdx)
                }
            }
        } else {
            _state.update {
                it.copy(
                    isBuffering = false,
                    errorBanner = "Pemutaran gagal ($reason). Pilih server lain atau muat ulang."
                )
            }
        }
    }

    fun retryActiveServer() {
        val cur = _state.value.activeStreamIndex
        failedServerIndices.remove(cur)
        playServerAt(cur)
    }

    fun switchEpisode(episodeNumber: Int) {
        val item = _state.value.mediaItem ?: return
        saveCurrentProgress(force = true)
        openMedia(
            item = item,
            season = _state.value.season,
            episode = episodeNumber,
            details = _state.value.mediaDetails
        )
    }

    fun attachMediaDetails(details: MediaDetails) {
        val st = _state.value
        if (!st.isOpen || st.mediaItem?.id != details.id || st.mediaItem.type != details.type) return
        val isSeries = st.mediaItem.type != "movie"
        val nextEp = if (isSeries) {
            details.episodes.firstOrNull { it.episodeNumber == st.episode + 1 && it.released }
        } else null
        val epMeta = details.episodes.firstOrNull { it.episodeNumber == st.episode }
        val epTitle = epMeta?.name?.takeIf { it.isNotBlank() }?.let { " • $it" } ?: ""
        val label = if (isSeries) "S${st.season} E${st.episode}$epTitle" else st.episodeLabel
        _state.update {
            it.copy(
                mediaDetails = details,
                episodes = details.episodes,
                nextEpisodeAvailable = nextEp,
                episodeLabel = label
            )
        }
    }

    fun togglePlayPause() {
        val exo = player ?: return
        if (exo.isPlaying) exo.pause() else exo.play()
    }

    fun pausePlayback() {
        player?.pause()
    }

    fun seekByMs(deltaMs: Long) {
        val exo = player ?: return
        val dur = exo.duration.coerceAtLeast(0L)
        val target = (exo.currentPosition + deltaMs).coerceIn(0L, if (dur > 0) dur else Long.MAX_VALUE)
        exo.seekTo(target)
        audioProcessor.clearLiveRing()
        updateSubtitleTextForSec(target / 1000.0)
    }

    fun seekToMs(posMs: Long) {
        val exo = player ?: return
        val dur = exo.duration.coerceAtLeast(0L)
        val target = posMs.coerceIn(0L, if (dur > 0) dur else posMs)
        exo.seekTo(target)
        audioProcessor.clearLiveRing()
        updateSubtitleTextForSec(target / 1000.0)
    }

    fun skipIntroNow() {
        val exo = player ?: return
        val exactEndMs = episodeIntroEndSec?.let { (it * 1000.0).toLong() }
        val target = exactEndMs ?: maxOf(85_000L, exo.currentPosition + 80_000L)
        exo.seekTo(target)
        audioProcessor.clearLiveRing()
        introAutoSkipped = true
        _state.update { it.copy(showSkipIntro = false) }
        showToast("Intro dilewati")
    }

    fun skipOutroNow() {
        val exo = player ?: return
        val next = _state.value.nextEpisodeAvailable
        val outroEnd = episodeOutroEndSec
        val durMs = exo.duration.coerceAtLeast(0L)
        if (next != null && (outroEnd == null || (durMs > 0 && outroEnd * 1000.0 >= durMs - 10_000.0))) {
            playNextEpisodeNow()
            return
        }
        val target = outroEnd?.let { (it * 1000.0).toLong() } ?: durMs.coerceAtLeast(exo.currentPosition + 60_000L)
        exo.seekTo(target)
        audioProcessor.clearLiveRing()
        outroAutoSkipped = true
        _state.update { it.copy(showSkipOutro = false) }
        showToast("Outro dilewati")
    }

    fun cancelNextEpisodeCountdown() {
        nextUpDismissed = true
        nextCountdownJob?.cancel()
        _state.update { it.copy(nextEpCountdownSec = null) }
    }

    fun playNextEpisodeNow() {
        val next = _state.value.nextEpisodeAvailable ?: return
        nextCountdownJob?.cancel()
        _state.update { it.copy(nextEpCountdownSec = null) }
        switchEpisode(next.episodeNumber)
    }

    fun toggleZoomToFill() {
        _state.update {
            val nextMode = (it.resizeMode + 1) % 3
            it.copy(resizeMode = nextMode, zoomToFill = nextMode != 0)
        }
        val label = when (_state.value.resizeMode) {
            1 -> "Zoom (Penuh Proporsional)"
            2 -> "Isi Layar (Stretch)"
            else -> "Fit (Asli)"
        }
        showToast("Rasio Layar: $label")
    }

    fun setPlaybackSpeed(speed: Float) {
        val clean = speed.coerceIn(0.5f, 2.0f)
        player?.setPlaybackParameters(PlaybackParameters(clean))
        _state.update { it.copy(playbackSpeed = clean) }
        showToast("Kecepatan ${clean}x")
    }

    fun selectVideoQuality(option: VideoQualityTrackOption?) {
        val exo = player ?: return
        val builder = exo.trackSelectionParameters.buildUpon().clearOverridesOfType(C.TRACK_TYPE_VIDEO)
        if (option == null) {
            manualAutoQualitySelected = true
            manualQualityOverride = true
            manualSelectedTrackId = null
            builder.clearVideoSizeConstraints().setForceHighestSupportedBitrate(false)
            _state.update { st ->
                st.copy(
                    selectedAutoQuality = true,
                    qualityTracks = st.qualityTracks.map { it.copy(isSelected = false) }
                )
            }
            showToast("Kualitas Video: Auto Adaptif")
        } else {
            val groups = exo.currentTracks.groups
            val vg = groups.getOrNull(option.groupIndex)
            if (vg != null) {
                manualAutoQualitySelected = false
                manualQualityOverride = true
                manualSelectedTrackId = option.id
                builder.clearVideoSizeConstraints()
                    .setForceHighestSupportedBitrate(false)
                    .addOverride(TrackSelectionOverride(vg.mediaTrackGroup, option.trackIndex))
                _state.update { st ->
                    st.copy(
                        selectedAutoQuality = false,
                        qualityTracks = st.qualityTracks.map { it.copy(isSelected = it.id == option.id) }
                    )
                }
                showToast("Kualitas Video: ${option.label}")
            }
        }
        exo.trackSelectionParameters = builder.build()
        syncTrackLists()
    }

    fun selectAudioTrack(option: AudioTrackOption) {
        val exo = player ?: return
        val groups = exo.currentTracks.groups
        val ag = groups.getOrNull(option.groupIndex) ?: return
        exo.trackSelectionParameters = exo.trackSelectionParameters.buildUpon()
            .clearOverridesOfType(C.TRACK_TYPE_AUDIO)
            .addOverride(TrackSelectionOverride(ag.mediaTrackGroup, option.trackIndex))
            .build()
        audioProcessor.clearLiveRing()
        showToast("Audio: ${option.label}")
        syncTrackLists()
    }

    private fun syncTrackLists() {
        val exo = player ?: return
        val groups = exo.currentTracks.groups
        val vList = mutableListOf<VideoQualityTrackOption>()
        val aList = mutableListOf<AudioTrackOption>()

        for (gi in groups.indices) {
            val g = groups[gi]
            when (g.type) {
                C.TRACK_TYPE_VIDEO -> {
                    for (ti in 0 until g.length) {
                        if (!g.isTrackSupported(ti)) continue
                        val f = g.getTrackFormat(ti)
                        val w = f.width
                        val h = f.height
                        if (h <= 0 && w <= 0) continue
                        val tierH = MediaInspector.classifyVideoTierHeight(w, h)
                        val brMbps = if (f.bitrate > 0) String.format("%.1f Mbps", f.bitrate / 1_000_000f) else ""
                        val label = buildString {
                            append("${tierH}p")
                            if (brMbps.isNotEmpty()) append(" • $brMbps")
                        }
                        val trackId = "${gi}_$ti"
                        val manualSelId = manualSelectedTrackId
                        val manualPinned = manualQualityOverride && !manualAutoQualitySelected && manualSelId != null
                        val selectedFlag = if (manualPinned) trackId == manualSelId else g.isTrackSelected(ti)
                        vList.add(
                            VideoQualityTrackOption(
                                id = trackId,
                                label = label,
                                width = w,
                                height = tierH,
                                bitrate = f.bitrate,
                                groupIndex = gi,
                                trackIndex = ti,
                                isSelected = selectedFlag
                            )
                        )
                    }
                }
                C.TRACK_TYPE_AUDIO -> {
                    for (ti in 0 until g.length) {
                        if (!g.isTrackSupported(ti)) continue
                        val f = g.getTrackFormat(ti)
                        val label = buildAudioTrackLabel(f, aList.size + 1)
                        aList.add(
                            AudioTrackOption(
                                id = "${gi}_$ti",
                                label = label,
                                language = f.language ?: "und",
                                channels = f.channelCount.coerceAtLeast(2),
                                groupIndex = gi,
                                trackIndex = ti,
                                isSelected = g.isTrackSelected(ti)
                            )
                        )
                    }
                }
            }
        }
        val sortedTracks = vList.sortedWith(
            compareByDescending<VideoQualityTrackOption> { it.height }
                .thenByDescending { it.isSelected }
                .thenByDescending { it.bitrate }
        )
        val keepSelectedAuto = if (manualQualityOverride) manualAutoQualitySelected else services.prefs.prefs.value.qualityPref == "auto"
        _state.update {
            it.copy(
                selectedAutoQuality = keepSelectedAuto,
                qualityTracks = sortedTracks.distinctBy { opt -> "${opt.height}_${opt.bitrate / 200_000}" },
                audioTracks = aList
            )
        }
    }

    private fun buildAudioTrackLabel(f: Format, idx: Int): String {
        val lang = when (f.language?.lowercase()?.take(2)) {
            "ja", "jp" -> "Jepang"
            "ko" -> "Korea"
            "en" -> "Inggris"
            "zh" -> "Mandarin"
            "id", "in" -> "Indonesia"
            "th" -> "Thailand"
            "es" -> "Spanyol"
            "fr" -> "Prancis"
            "de" -> "Jerman"
            else -> f.language?.uppercase() ?: "Audio #$idx"
        }
        val ch = when (f.channelCount) {
            6 -> "5.1"
            8 -> "7.1"
            2 -> "Stereo"
            1 -> "Mono"
            else -> if (f.channelCount > 0) "${f.channelCount}ch" else ""
        }
        val extra = f.label?.takeIf { it.isNotBlank() && !it.equals(lang, true) } ?: ""
        return listOf(lang, extra, ch).filter { it.isNotBlank() }.joinToString(" • ")
    }

    // --- Subtitle & Dual-Tier Acoustic Sync Pipeline ---

    private fun loadSubtitlesAndAutoSync(isRetry: Boolean = false) {
        subJob?.cancel()
        val mySeq = ++subRequestSeq
        val item = _state.value.mediaItem ?: return
        val season = resolvedSubSeason
        val ep = _state.value.episode
        val fmt = _state.value.mediaDetails?.format
        val isAnimeMovie = item.type == "anime" &&
            (fmt.equals("MOVIE", true) || (item.episodesCount == 1 && fmt.isNullOrBlank()))

        subJob = scope.launch {
            var shouldRetryEmpty = false
            try {
                _state.update { it.copy(subtitleLoading = true) }
                val merged = services.subtitleRepo.searchSubtitles(
                    type = item.type,
                    imdbId = resolvedImdbId ?: item.imdbId,
                    season = season,
                    episode = ep,
                    providerSubs = providerSubPool,
                    isAnimeMovie = isAnimeMovie,
                    title = item.title,
                    altTitle = _state.value.mediaDetails?.originalTitle,
                    year = item.year
                )
                if (mySeq != subRequestSeq || !_state.value.isOpen) return@launch
                _state.update { it.copy(subtitleTracks = merged) }

                val priority = services.prefs.prefs.value.subPriority
                if (priority == "off") {
                    _state.update {
                        it.copy(
                            subtitleEnabled = false,
                            subtitleLoading = false,
                            acousticState = AcousticSyncState("idle", "Subtitle dimatikan")
                        )
                    }
                    return@launch
                }

                val activeCand = _state.value.streams.getOrNull(_state.value.activeStreamIndex)
                if (isHardsubStream(activeCand)) {
                    _state.update {
                        it.copy(
                            subtitleEnabled = false,
                            subtitleLoading = false,
                            activeSubtitleText = "",
                            acousticState = AcousticSyncState("idle", "Hardsub Indonesia aktif")
                        )
                    }
                    return@launch
                }

                runAutoLoadSubtitleSequence(merged, priority, mySeq)
                if (rawSubtitleCues.isEmpty() && !isRetry && autoSubRetryCount < 1 &&
                    mySeq == subRequestSeq && _state.value.isOpen
                ) {
                    shouldRetryEmpty = true
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (_: Throwable) {
                if (mySeq == subRequestSeq && _state.value.isOpen) {
                    _state.update { it.copy(subtitleLoading = false) }
                    val activeCand = _state.value.streams.getOrNull(_state.value.activeStreamIndex)
                    if (rawSubtitleCues.isEmpty() && !isRetry && autoSubRetryCount < 1 &&
                        services.prefs.prefs.value.subPriority != "off" && !isHardsubStream(activeCand)
                    ) {
                        shouldRetryEmpty = true
                    }
                }
            }
            if (shouldRetryEmpty && mySeq == subRequestSeq && _state.value.isOpen) {
                delay(1800L)
                if (mySeq == subRequestSeq && _state.value.isOpen && rawSubtitleCues.isEmpty() &&
                    services.prefs.prefs.value.subPriority != "off" && autoSubRetryCount < 1
                ) {
                    autoSubRetryCount++
                    loadSubtitlesAndAutoSync(isRetry = true)
                }
            }
        }
    }

    private suspend fun runAutoLoadSubtitleSequence(
        allSubs: List<SubtitleTrack>,
        subPriority: String,
        mySeq: Int
    ) {
        val curSrv = _state.value.streams.getOrNull(_state.value.activeStreamIndex)
        val curProv = curSrv?.provider?.lowercase().orEmpty()
        fun matchesCurProv(s: SubtitleTrack): Boolean =
            curProv.isNotBlank() && s.provider.lowercase() == curProv

        val provIndoSame = allSubs.firstOrNull { matchesCurProv(it) && it.isIndo && it.sourceType == "id" }
        val provEnSame = allSubs.firstOrNull { matchesCurProv(it) && !it.isIndo }
            ?: allSubs.firstOrNull { it.provider.lowercase() in setOf("vidlink", "kisskh", "megaplay", "castle", "purstream", "reanime") && !it.isIndo }

        // 1. Native Indonesian from active provider
        if (subPriority != "opensub" && provIndoSame != null) {
            val cues = try {
                services.subtitleRepo.loadAndParseSubtitle(provIndoSame)
            } catch (ce: CancellationException) {
                throw ce
            } catch (_: Throwable) {
                emptyList()
            }
            if (mySeq != subRequestSeq || !_state.value.isOpen) return
            if (cues.size >= 8 && SubtitleParser.isValidIndonesianSubtitle(cues)) {
                mountCues(
                    track = provIndoSame.copy(cueCount = cues.size),
                    raw = cues,
                    scale = 1.0,
                    offset = 0.0,
                    piecewise = null,
                    autoDisableIfHardsub = true
                )
                _state.update {
                    it.copy(
                        subtitleLoading = false,
                        altSubtitleCandidate = allSubs.firstOrNull { alt -> alt.url != provIndoSame.url && alt.isIndo },
                        acousticState = AcousticSyncState("verified", "Sinkron Bawaan Server")
                    )
                }
                return
            }
        }

        // 2. Provider priority OR Anime without native ID: translate frame-synced provider English
        val isAnime = _state.value.mediaItem?.type == "anime"
        if ((subPriority == "provider" || (subPriority == "smart" && isAnime)) && provEnSame != null) {
            val translated = try {
                services.subtitleRepo.translateSubtitleToIndo(provEnSame)
            } catch (ce: CancellationException) {
                throw ce
            } catch (_: Throwable) {
                emptyList()
            }
            if (mySeq != subRequestSeq || !_state.value.isOpen) return
            if (translated.size >= 8) {
                mountCues(
                    track = provEnSame.copy(
                        isIndo = true,
                        sourceLabel = "${provEnSame.provider} (Indo Auto)",
                        cueCount = translated.size
                    ),
                    raw = translated,
                    scale = 1.0,
                    offset = 0.0,
                    piecewise = null,
                    autoDisableIfHardsub = true
                )
                val alt = allSubs.firstOrNull { it.isIndo && it.url != provEnSame.url } ?: provEnSame
                val isSameProviderTrack = matchesCurProv(provEnSame)
                _state.update {
                    it.copy(
                        subtitleLoading = false,
                        altSubtitleCandidate = alt,
                        acousticState = if (isSameProviderTrack) {
                            AcousticSyncState("verified", "Sinkron Bawaan Server")
                        } else {
                            it.acousticState
                        }
                    )
                }
                if (curSrv != null && !isSameProviderTrack) {
                    runBackgroundAcousticCheck(curSrv, translated, mySeq, applyBakeImmediately = true)
                }
                return
            }
        }

        // 3. Prefetch top Indonesian candidates, validate against Malay/invalid text, mount #1 immediately & defer background acoustic check
        val indoPool = allSubs.filter { it.isIndo }.take(5)
        val prefetched: Map<String, List<SubtitleCue>> = coroutineScope {
            indoPool.map { tr ->
                async(Dispatchers.IO) {
                    val cues = withTimeoutOrNull(4500L) {
                        services.subtitleRepo.loadAndParseSubtitle(tr)
                    } ?: emptyList()
                    tr.url to cues
                }
            }.awaitAll().filter { it.second.size >= 8 }.toMap()
        }
        if (mySeq != subRequestSeq || !_state.value.isOpen) return
        val verifiedIndoPool = indoPool.filter { tr ->
            val cues = prefetched[tr.url] ?: return@filter false
            SubtitleParser.isValidIndonesianSubtitle(cues)
        }

        // 4. Mount first genuine Indonesian subtitle immediately; refine timing via background acoustic check after 3.5s
        val bestTrack = verifiedIndoPool.firstOrNull()
        if (bestTrack != null) {
            val cues = prefetched[bestTrack.url].orEmpty()
            mountCues(bestTrack.copy(cueCount = cues.size), cues, autoDisableIfHardsub = true)
            val alt = allSubs.firstOrNull { it.url != bestTrack.url && it.isIndo } ?: provEnSame
            _state.update {
                it.copy(
                    subtitleLoading = false,
                    altSubtitleCandidate = alt,
                    acousticState = AcousticSyncState("listening", "Menunggu stabilisasi video...")
                )
            }
            if (curSrv != null && cues.size >= 20) {
                delay(3500L)
                if (mySeq == subRequestSeq && _state.value.isOpen && !userManualSubSync && _state.value.subtitleEnabled) {
                    runBackgroundAcousticCheck(curSrv, cues, mySeq, applyBakeImmediately = true)
                }
            }
            return
        }

        // Translate provider or first OpenSub EN track
        val transCandidate = provEnSame ?: allSubs.firstOrNull { it.needsTranslation }
        if (transCandidate != null) {
            val translated = try {
                services.subtitleRepo.translateSubtitleToIndo(transCandidate)
            } catch (ce: CancellationException) {
                throw ce
            } catch (_: Throwable) {
                emptyList()
            }
            if (mySeq != subRequestSeq || !_state.value.isOpen) return
            if (translated.size >= 8) {
                mountCues(
                    track = transCandidate.copy(
                        isIndo = true,
                        sourceLabel = "${transCandidate.sourceLabel} (Terjemahan)",
                        cueCount = translated.size
                    ),
                    raw = translated,
                    autoDisableIfHardsub = true
                )
                _state.update {
                    it.copy(
                        subtitleLoading = false,
                        altSubtitleCandidate = allSubs.firstOrNull { alt -> alt.isIndo },
                        acousticState = AcousticSyncState("listening", "Mendengarkan dialog untuk auto-sync...")
                    )
                }
                return
            }
        }

        // Raw EN fallback
        if (provEnSame != null) {
            val cues = try {
                services.subtitleRepo.loadAndParseSubtitle(provEnSame)
            } catch (ce: CancellationException) {
                throw ce
            } catch (_: Throwable) {
                emptyList()
            }
            if (mySeq == subRequestSeq && cues.isNotEmpty()) {
                mountCues(provEnSame.copy(cueCount = cues.size), cues, autoDisableIfHardsub = true)
            }
        }
        _state.update { it.copy(subtitleLoading = false) }
    }

    private suspend fun runBackgroundAcousticCheck(
        srv: StreamCandidate,
        cues: List<SubtitleCue>,
        mySeq: Int,
        applyBakeImmediately: Boolean
    ) {
        if (srv.isP2P || srv.kind != "hls" || cues.size < 20) {
            _state.update {
                it.copy(acousticState = AcousticSyncState("listening", "Mendengarkan dialog untuk live sync..."))
            }
            return
        }
        _state.update { it.copy(acousticState = AcousticSyncState("analyzing", "Memverifikasi sync audio...")) }
        val syncUrl = if (srv.url.startsWith("http://127.0.0.1")) srv.url else srv.rawUrl
        val syncHdrs = if (srv.url.startsWith("http://127.0.0.1")) emptyMap() else srv.headers
        val res = withTimeoutOrNull(14_000L) {
            services.acousticSync.runTier1HlsSync(syncUrl, syncHdrs, cues, cacheKey = srv.rawUrl)
        }
        if (mySeq != subRequestSeq || !_state.value.isOpen) return
        if (res != null && res.locked) {
            val isZero = !res.isPiecewise && abs(res.bestOffset) < 0.20 && abs(res.bestScale - 1.0) < 0.0006
            val zeroBase = maxOf(0.0, res.zeroR)
            val rGain = res.bestR - zeroBase
            val isLargeShift = abs(res.bestOffset) > 15.0
            val autoShiftSafe = if (res.isPiecewise) {
                res.bestR >= 0.30 && res.margin >= 0.055 && rGain >= 0.07
            } else {
                val reqR = if (isLargeShift) 0.34 else 0.25
                val reqMargin = if (isLargeShift) 0.075 else 0.045
                val reqGain = if (isLargeShift) 0.12 else 0.055
                res.bestR >= reqR && res.margin >= reqMargin && rGain >= reqGain
            }
            val lbl = AcousticSyncEngine.formatLabel(res.bestOffset, res.bestScale, res.bestR, res.isPiecewise)
            if (applyBakeImmediately && !isZero) {
                if (autoShiftSafe) {
                    val (bs, bo) = AcousticSyncEngine.acousticToBakeTransform(res.bestScale, res.bestOffset)
                    clearManualSyncOnBake()
                    bakedScale = bs
                    bakedOffset = bo
                    activePiecewiseSegments = res.piecewiseSegments
                    rebuildBakedCues()
                    updateSubtitleTextForSec((player?.currentPosition ?: 0L) / 1000.0)
                } else {
                    _state.update {
                        it.copy(
                            acousticState = AcousticSyncState(
                                status = "verified",
                                text = "Tetap 0.0s (r=${String.format("%.2f", res.bestR)})",
                                r = res.bestR,
                                margin = res.margin,
                                offset = 0.0,
                                scale = 1.0
                            )
                        )
                    }
                    return
                }
            }
            _state.update {
                it.copy(
                    acousticState = AcousticSyncState(
                        status = if (isZero) "verified" else "locked",
                        text = lbl,
                        r = res.bestR,
                        margin = res.margin,
                        offset = res.bestOffset,
                        scale = res.bestScale
                    )
                )
            }
        } else {
            _state.update {
                it.copy(acousticState = AcousticSyncState("listening", "Mendengarkan dialog live..."))
            }
        }
    }

    private fun clearManualSyncOnBake() {
        val st = _state.value
        val item = st.mediaItem ?: return
        _state.update { it.copy(subtitleSyncOffsetSec = 0.0, subtitleSyncRate = 1.0) }
        services.prefs.removeSubSyncOffset(buildSyncKey(item, st.season, st.episode))
    }

    private fun startTier2LiveRingLoop() {
        tier2LoopJob?.cancel()
        tier2LoopJob = scope.launch {
            while (_state.value.isOpen) {
                delay(4000L)
                runCatching {
                    val st = _state.value
                    if (!st.subtitleEnabled || userManualSubSync || rawSubtitleCues.size < 20) return@runCatching
                    if (st.acousticState.status == "verified" && st.acousticState.text == "Sinkron Bawaan Server") {
                        return@runCatching
                    }
                    val ring = audioProcessor.snapshotLiveRing()
                    if (ring.size < 160) return@runCatching

                    if (st.acousticState.status in setOf("locked", "verified")) {
                        val posSec = (player?.currentPosition ?: 0L) / 1000.0
                        val nowMs = System.currentTimeMillis()
                        if (posSec < 90.0 || nowMs - lastTier2DriftCheckMs < 12_000L || bakedSubtitleCues.size < 20) {
                            return@runCatching
                        }
                        lastTier2DriftCheckMs = nowMs
                        val drift = withContext(Dispatchers.Default) {
                            services.acousticSync.solveLiveRingAlignment(bakedSubtitleCues, ring, st.subtitleSyncOffsetSec)
                        }
                        if (drift.locked && abs(drift.bestOffset) in 0.45..10.0 && drift.bestR >= 0.34) {
                            val nextOff = round((st.subtitleSyncOffsetSec + drift.bestOffset) * 10.0) / 10.0
                            val lbl = AcousticSyncEngine.formatLabel(nextOff, st.subtitleSyncRate, drift.bestR)
                            _state.update {
                                it.copy(
                                    subtitleSyncOffsetSec = nextOff,
                                    acousticState = AcousticSyncState("locked", lbl, drift.bestR, drift.margin, nextOff, st.subtitleSyncRate)
                                )
                            }
                            updateSubtitleTextForSec((player?.currentPosition ?: 0L) / 1000.0)
                        }
                        return@runCatching
                    }

                    val res = withContext(Dispatchers.Default) {
                        services.acousticSync.solveLiveRingAlignment(rawSubtitleCues, ring, 0.0)
                    }
                    if (res.locked) {
                        val isZero = abs(res.bestOffset) < 0.20
                        val lbl = AcousticSyncEngine.formatLabel(res.bestOffset, res.bestScale, res.bestR)
                        if (!isZero) {
                            val (bs, bo) = AcousticSyncEngine.acousticToBakeTransform(res.bestScale, res.bestOffset)
                            clearManualSyncOnBake()
                            bakedScale = bs
                            bakedOffset = bo
                            rebuildBakedCues()
                            updateSubtitleTextForSec((player?.currentPosition ?: 0L) / 1000.0)
                        }
                        _state.update {
                            it.copy(
                                acousticState = AcousticSyncState(
                                    status = if (isZero) "verified" else "locked",
                                    text = lbl,
                                    r = res.bestR,
                                    margin = res.margin,
                                    offset = res.bestOffset,
                                    scale = res.bestScale
                                )
                            )
                        }
                        showToast("Acoustic Auto-Sync: $lbl")
                    }
                }
            }
        }
    }

    fun runManualAcousticSync() {
        val raw = rawSubtitleCues
        if (raw.size < 20) {
            showToast("Muat subtitle terlebih dahulu minimal 20 dialog")
            return
        }
        val prevManual = userManualSubSync
        val prevScale = bakedScale
        val prevOffset = bakedOffset
        val prevPiecewise = activePiecewiseSegments
        val prevSyncOff = _state.value.subtitleSyncOffsetSec
        val prevSyncRate = _state.value.subtitleSyncRate

        userManualSubSync = false
        bakedScale = 1.0
        bakedOffset = 0.0
        activePiecewiseSegments = null
        rebuildBakedCues()
        clearManualSyncOnBake()
        val srv = _state.value.streams.getOrNull(_state.value.activeStreamIndex)
        val anchorSec = (player?.currentPosition ?: 0L) / 1000.0
        manualSyncJob?.cancel()
        manualSyncJob = scope.launch {
            _state.update {
                it.copy(acousticState = AcousticSyncState("analyzing", "Menganalisis kesesuaian suara & teks..."))
            }
            // Prefer Tier-2 live ring if already rich, else Tier-1 HLS scan around current playback time
            val ring = audioProcessor.snapshotLiveRing()
            if (ring.size >= 160) {
                val r2 = withContext(Dispatchers.Default) {
                    services.acousticSync.solveLiveRingAlignment(raw, ring, 0.0)
                }
                if (r2.locked) {
                    val (bs, bo) = AcousticSyncEngine.acousticToBakeTransform(r2.bestScale, r2.bestOffset)
                    bakedScale = bs
                    bakedOffset = bo
                    rebuildBakedCues()
                    updateSubtitleTextForSec((player?.currentPosition ?: 0L) / 1000.0)
                    val lbl = AcousticSyncEngine.formatLabel(r2.bestOffset, r2.bestScale, r2.bestR)
                    _state.update {
                        it.copy(
                            acousticState = AcousticSyncState("locked", lbl, r2.bestR, r2.margin, r2.bestOffset, r2.bestScale)
                        )
                    }
                    showToast(lbl)
                    return@launch
                }
            }
            if (srv != null && !srv.isP2P && srv.kind == "hls") {
                val syncUrl = if (srv.url.startsWith("http://127.0.0.1")) srv.url else srv.rawUrl
                val syncHdrs = if (srv.url.startsWith("http://127.0.0.1")) emptyMap() else srv.headers
                val r1 = withTimeoutOrNull(16_000L) {
                    services.acousticSync.runTier1HlsSync(
                        masterUrl = syncUrl,
                        headers = syncHdrs,
                        cues = raw,
                        cacheKey = srv.rawUrl,
                        forceFresh = true,
                        anchorTimeSec = anchorSec
                    )
                }
                if (r1 != null && r1.locked) {
                    val (bs, bo) = AcousticSyncEngine.acousticToBakeTransform(r1.bestScale, r1.bestOffset)
                    bakedScale = bs
                    bakedOffset = bo
                    activePiecewiseSegments = r1.piecewiseSegments
                    rebuildBakedCues()
                    updateSubtitleTextForSec((player?.currentPosition ?: 0L) / 1000.0)
                    val lbl = AcousticSyncEngine.formatLabel(r1.bestOffset, r1.bestScale, r1.bestR, r1.isPiecewise)
                    _state.update {
                        it.copy(
                            acousticState = AcousticSyncState("locked", lbl, r1.bestR, r1.margin, r1.bestOffset, r1.bestScale)
                        )
                    }
                    showToast(lbl)
                    return@launch
                }
            }
            // Restore prior alignment/manual sync if automatic match didn't lock
            bakedScale = prevScale
            bakedOffset = prevOffset
            activePiecewiseSegments = prevPiecewise
            rebuildBakedCues()
            if (prevManual || abs(prevSyncOff) >= 0.05 || abs(prevSyncRate - 1.0) >= 0.001) {
                userManualSubSync = prevManual
                _state.update {
                    it.copy(
                        subtitleSyncOffsetSec = prevSyncOff,
                        subtitleSyncRate = prevSyncRate,
                        acousticState = AcousticSyncState("listening", "Putar video 15-20 detik lalu coba Sync Audio lagi")
                    )
                }
                persistSubSync()
                updateSubtitleTextForSec((player?.currentPosition ?: 0L) / 1000.0)
            } else {
                _state.update {
                    it.copy(acousticState = AcousticSyncState("listening", "Putar video 15-20 detik lalu coba Sync Audio lagi"))
                }
            }
            showToast("Terus putar 15 detik dialog agar mesin menangkap pola suara")
        }
    }

    fun selectSubtitleTrack(track: SubtitleTrack, translateToIndo: Boolean = false) {
        val seq = ++subRequestSeq
        userManualSubSync = false
        scope.launch {
            try {
                _state.update { it.copy(subtitleLoading = true) }
                val cues = if (translateToIndo) {
                    services.subtitleRepo.translateSubtitleToIndo(track)
                } else {
                    services.subtitleRepo.loadAndParseSubtitle(track)
                }
                if (seq != subRequestSeq || !_state.value.isOpen) return@launch
                if (cues.isEmpty()) {
                    _state.update { it.copy(subtitleLoading = false) }
                    showToast("Gagal memuat subtitle")
                    return@launch
                }
                clearManualSyncOnBake()
                val finalTrack = track.copy(
                    isIndo = track.isIndo || translateToIndo,
                    sourceLabel = if (translateToIndo) "${track.sourceLabel} (Terjemahan)" else track.sourceLabel,
                    cueCount = cues.size
                )
                mountCues(finalTrack, cues)
                _state.update { it.copy(subtitleLoading = false) }
                showToast("Subtitle aktif: ${finalTrack.sourceLabel}")
                val curSrv = _state.value.streams.getOrNull(_state.value.activeStreamIndex)
                if (curSrv != null) {
                    val isSameProv = curSrv.provider.isNotBlank() && finalTrack.provider.equals(curSrv.provider, ignoreCase = true)
                    if (isSameProv) {
                        _state.update { it.copy(acousticState = AcousticSyncState("verified", "Sinkron Bawaan Server")) }
                    } else {
                        runBackgroundAcousticCheck(curSrv, cues, seq, applyBakeImmediately = true)
                    }
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (_: Throwable) {
                if (seq == subRequestSeq && _state.value.isOpen) {
                    _state.update { it.copy(subtitleLoading = false) }
                    showToast("Gagal memuat subtitle")
                }
            }
        }
    }

    fun switchToAltSubtitle() {
        val alt = _state.value.altSubtitleCandidate ?: return
        val current = _state.value.activeSubtitleTrack
        _state.update { it.copy(altSubtitleCandidate = current) }
        selectSubtitleTrack(alt, translateToIndo = alt.needsTranslation && !alt.isIndo)
    }

    fun disableSubtitle() {
        subRequestSeq++
        _state.update {
            it.copy(
                subtitleEnabled = false,
                activeSubtitleText = "",
                acousticState = AcousticSyncState("idle", "Subtitle dimatikan")
            )
        }
        showToast("Subtitle dimatikan")
    }

    fun toggleSubtitleEnabled() {
        val next = !_state.value.subtitleEnabled
        _state.update {
            it.copy(
                subtitleEnabled = next,
                activeSubtitleText = if (!next) "" else it.activeSubtitleText,
                acousticState = if (!next) AcousticSyncState("idle", "Subtitle dimatikan") else it.acousticState
            )
        }
        if (next) {
            updateSubtitleTextForSec((player?.currentPosition ?: 0L) / 1000.0)
        }
        showToast(if (next) "Subtitle diaktifkan" else "Subtitle dimatikan")
    }

    fun searchSubtitlesManual(query: String) {
        val cleanQ = query.trim()
        if (cleanQ.length < 2) return
        val stNow = _state.value
        val isSeries = stNow.mediaItem?.type != "movie"
        manualSubSearchJob?.cancel()
        manualSubSearchJob = scope.launch {
            _state.update { it.copy(subtitleLoading = true) }
            try {
                val found = services.subtitleRepo.searchSubtitlesByQuery(
                    query = cleanQ,
                    season = stNow.season,
                    episode = stNow.episode,
                    isSeries = isSeries
                )
                if (!_state.value.isOpen) return@launch
                if (found.isEmpty()) {
                    _state.update { it.copy(subtitleLoading = false) }
                    showToast("Subtitle tidak ditemukan untuk \"$cleanQ\"")
                    return@launch
                }
                _state.update { st ->
                    val merged = (found + st.subtitleTracks).distinctBy { it.url }
                    st.copy(subtitleLoading = false, subtitleTracks = merged)
                }
                showToast("Ditemukan ${found.size} subtitle untuk \"$cleanQ\"")
            } catch (ce: CancellationException) {
                throw ce
            } catch (_: Throwable) {
                if (_state.value.isOpen) _state.update { it.copy(subtitleLoading = false) }
            }
        }
    }

    fun importLocalSubtitle(contentResolver: ContentResolver, uri: Uri, displayName: String) {
        val seq = ++subRequestSeq
        scope.launch {
            try {
                _state.update { it.copy(subtitleLoading = true) }
                val cues = services.subtitleRepo.loadLocalSubtitle(contentResolver, uri)
                if (seq != subRequestSeq || !_state.value.isOpen) return@launch
                if (cues.isEmpty()) {
                    _state.update { it.copy(subtitleLoading = false) }
                    showToast("File subtitle kosong atau format tidak didukung")
                    return@launch
                }
                val track = SubtitleTrack(
                    url = uri.toString(),
                    name = displayName,
                    label = "File Lokal • $displayName",
                    lang = "id",
                    provider = "Lokal",
                    sourceLabel = "File Lokal",
                    sourceType = "local",
                    isIndo = true,
                    cueCount = cues.size
                )
                mountCues(track, cues)
                _state.update { it.copy(subtitleLoading = false) }
                showToast("Subtitle lokal terpasang (${cues.size} baris)")
            } catch (ce: CancellationException) {
                throw ce
            } catch (_: Throwable) {
                if (seq == subRequestSeq && _state.value.isOpen) {
                    _state.update { it.copy(subtitleLoading = false) }
                    showToast("Gagal membaca file subtitle lokal")
                }
            }
        }
    }

    fun adjustSubtitleSyncOffset(deltaSec: Double) {
        userManualSubSync = true
        val next = round((_state.value.subtitleSyncOffsetSec + deltaSec) * 10.0) / 10.0
        _state.update { it.copy(subtitleSyncOffsetSec = next) }
        persistSubSync()
        updateSubtitleTextForSec((player?.currentPosition ?: 0L) / 1000.0)
        val sign = if (next >= 0) "+" else ""
        showToast("Sinkronisasi subtitle: ${sign}${String.format("%.1f", next)}s")
    }

    fun setSubtitleSyncRate(rate: Double) {
        userManualSubSync = true
        val clean = if (rate in 0.85..1.15) rate else 1.0
        _state.update { it.copy(subtitleSyncRate = clean) }
        persistSubSync()
        updateSubtitleTextForSec((player?.currentPosition ?: 0L) / 1000.0)
        showToast(if (abs(clean - 1.0) < 0.005) "FPS Normal 1.0x" else "Drift FPS ${String.format("%.4f", clean)}x")
    }

    fun resetSubtitleSync() {
        userManualSubSync = true
        bakedScale = 1.0
        bakedOffset = 0.0
        activePiecewiseSegments = null
        rebuildBakedCues()
        _state.update {
            it.copy(
                subtitleSyncOffsetSec = 0.0,
                subtitleSyncRate = 1.0
            )
        }
        persistSubSync()
        updateSubtitleTextForSec((player?.currentPosition ?: 0L) / 1000.0)
        showToast("Sinkronisasi subtitle direset ke 0.0s")
    }

    private fun mountCues(
        track: SubtitleTrack,
        raw: List<SubtitleCue>,
        scale: Double = 1.0,
        offset: Double = 0.0,
        piecewise: List<SubtitlePiecewiseSegment>? = null,
        autoDisableIfHardsub: Boolean = false
    ) {
        rawSubtitleCues = raw
        bakedScale = scale
        bakedOffset = offset
        activePiecewiseSegments = piecewise
        rebuildBakedCues()
        val suppressedByHardsub = autoDisableIfHardsub &&
            isHardsubStream(_state.value.streams.getOrNull(_state.value.activeStreamIndex))
        _state.update {
            it.copy(
                activeSubtitleTrack = track,
                subtitleEnabled = !suppressedByHardsub,
                activeSubtitleText = if (suppressedByHardsub) "" else it.activeSubtitleText
            )
        }
        if (!suppressedByHardsub) {
            updateSubtitleTextForSec((player?.currentPosition ?: 0L) / 1000.0)
        }
    }

    private fun rebuildBakedCues() {
        bakedSubtitleCues = SubtitleParser.bakeCueAlignment(
            rawCues = rawSubtitleCues,
            bakeScale = bakedScale,
            bakeOffset = bakedOffset,
            piecewise = activePiecewiseSegments
        )
    }

    private fun persistSubSync() {
        val st = _state.value
        val item = st.mediaItem ?: return
        services.prefs.saveSubSyncOffset(
            buildSyncKey(item, st.season, st.episode),
            st.subtitleSyncOffsetSec,
            st.subtitleSyncRate
        )
    }

    private fun buildSyncKey(item: MediaItem, s: Int, e: Int): String =
        "${item.type}_${item.id}_s${s}_e${e}"

    private fun startTickers() {
        tickerJob?.cancel()
        tickerJob = scope.launch {
            while (_state.value.isOpen) {
                val exo = player
                if (exo != null) {
                    val posMs = exo.currentPosition.coerceAtLeast(0L)
                    val durMs = exo.duration.coerceAtLeast(0L)
                    val bufMs = exo.bufferedPosition.coerceAtLeast(0L)
                    val posSec = posMs / 1000.0
                    audioProcessor.updatePlaybackPositionSec(posSec)
                    updateSubtitleTextForSec(posSec)

                    val st = _state.value
                    val prefs = services.prefs.prefs.value
                    val isSeries = st.mediaItem?.type != "movie"

                    // Skip Intro: exact Megaplay timestamps when present, anime heuristic fallback otherwise
                    val curSrv = st.streams.getOrNull(st.activeStreamIndex)
                    val introStart = curSrv?.introStartSec ?: episodeIntroStartSec
                    val introEnd = curSrv?.introEndSec ?: episodeIntroEndSec
                    val showSkip = if (introStart != null && introEnd != null) {
                        posSec >= introStart && posSec < introEnd - 1.0 && !introAutoSkipped
                    } else {
                        st.mediaItem?.type == "anime" && posSec in 5.0..108.0 && !introAutoSkipped
                    }
                    val outroStart = curSrv?.outroStartSec ?: episodeOutroStartSec
                    val outroEnd = curSrv?.outroEndSec ?: episodeOutroEndSec
                    val showOutro = outroStart != null && outroEnd != null &&
                        posSec >= outroStart && posSec < outroEnd - 1.0 && !outroAutoSkipped

                    if (prefs.autoSkipIntro && isSeries && !introAutoSkipped && exo.isPlaying) {
                        if (introStart != null && introEnd != null && posSec >= introStart && posSec < introEnd - 1.0) {
                            introAutoSkipped = true
                            audioProcessor.clearLiveRing()
                            exo.seekTo((introEnd * 1000.0).toLong())
                            showToast("Auto-Skip Intro (${introEnd.toInt()}d)")
                        } else if (introStart == null && st.mediaItem?.type == "anime" && posSec in 8.0..85.0) {
                            introAutoSkipped = true
                            audioProcessor.clearLiveRing()
                            exo.seekTo(90_000L)
                            showToast("Auto-Skip Intro (+85s)")
                        }
                    }

                    // Next Ep trigger near end - strictly guarded against loading state and requires actual playback of at least 30s
                    if (prefs.autoNextEp && !nextUpDismissed && isSeries && st.nextEpisodeAvailable != null &&
                        !st.isLoadingServers && !st.isBuffering && exo.isPlaying && posMs > 30_000L &&
                        durMs > 120_000L && durMs - posMs in 1..12_000L && st.nextEpCountdownSec == null) {
                        maybeTriggerNextEpisodeCountdown(immediate = false)
                    }

                    // Stats HUD string
                    val statsHud = if (prefs.statsHud) {
                        val res = if (st.videoWidth > 0 && st.videoHeight > 0) "${st.videoWidth}×${st.videoHeight}" else "Buffer"
                        val bufAhead = ((bufMs - posMs).coerceAtLeast(0L) / 1000L)
                        val dsp = prefs.audioProfile.uppercase()
                        val p2pInfo = if (curSrv?.isP2P == true) " • ${services.torrentEngine.getStatusTelemetry()}" else ""
                        "$res • $dsp • Buf ${bufAhead}s$p2pInfo"
                    } else ""

                    _state.update {
                        it.copy(
                            currentPositionMs = posMs,
                            durationMs = durMs,
                            bufferedPositionMs = bufMs,
                            showSkipIntro = showSkip,
                            showSkipOutro = showOutro,
                            statsHudText = statsHud
                        )
                    }

                    if (!isSeries && durMs > 60_000L && (posMs.toDouble() / durMs.toDouble()) >= 0.99 && !movieCompletedRemoved) {
                        checkAndHandleMovieCompletion(st.mediaItem, posMs / 1000L, durMs / 1000L)
                    }

                    if (System.currentTimeMillis() - lastHistorySaveMs >= 6000L) {
                        saveCurrentProgress(force = false)
                    }
                }
                delay(50L)
            }
        }
    }

    private fun updateSubtitleTextForSec(posSec: Double) {
        val st = _state.value
        if (!st.subtitleEnabled || bakedSubtitleCues.isEmpty()) {
            if (st.activeSubtitleText.isNotEmpty()) {
                _state.update { it.copy(activeSubtitleText = "") }
            }
            return
        }
        val hit = selectActiveSubtitleCueText(
            cues = bakedSubtitleCues,
            posSec = posSec,
            syncRate = st.subtitleSyncRate,
            syncOffsetSec = st.subtitleSyncOffsetSec
        )
        if (hit != st.activeSubtitleText) {
            _state.update { it.copy(activeSubtitleText = hit) }
        }
    }

    private fun maybeTriggerNextEpisodeCountdown(immediate: Boolean) {
        val nextEp = _state.value.nextEpisodeAvailable ?: return
        if (!services.prefs.prefs.value.autoNextEp && !immediate) return
        if (nextCountdownJob?.isActive == true) return
        nextCountdownJob = scope.launch {
            for (sec in 5 downTo 1) {
                _state.update { it.copy(nextEpCountdownSec = sec) }
                delay(1000L)
                if (!_state.value.isOpen) return@launch
            }
            _state.update { it.copy(nextEpCountdownSec = null) }
            switchEpisode(nextEp.episodeNumber)
        }
    }

    private fun checkAndHandleMovieCompletion(item: MediaItem?, posSec: Long, durSec: Long, forceEnded: Boolean = false): Boolean {
        if (item == null || item.type != "movie") return false
        val completed = EnigmaPreferences.isMovieCompletedForHistory("movie", posSec, durSec) ||
            (forceEnded && durSec > 60L && posSec > 25L)
        if (completed) {
            movieCompletedRemoved = true
            services.prefs.clearResumePosition(item.id, item.type, 1, 1)
            services.prefs.removeHistoryItem(item.id, item.type)
            return true
        }
        if (movieCompletedRemoved && durSec > 60L && (posSec.toDouble() / durSec.toDouble()) < 0.95) {
            movieCompletedRemoved = false
        }
        return movieCompletedRemoved
    }

    private fun saveCurrentProgress(force: Boolean) {
        val st = _state.value
        if (st.isLoadingServers) return
        val item = st.mediaItem ?: return
        val exo = player ?: return
        val sec = (exo.currentPosition / 1000L).coerceAtLeast(0L)
        val durSec = (exo.duration / 1000L).coerceAtLeast(0L)
        val completed = checkAndHandleMovieCompletion(item, sec, durSec)
        if (completed || (movieCompletedRemoved && item.type == "movie" && durSec <= 60L)) {
            if (item.type == "movie") services.prefs.removeHistoryItem(item.id, item.type)
            return
        }
        if (durSec > 30L && sec >= durSec - 15L) {
            services.prefs.clearResumePosition(item.id, item.type, st.season, st.episode)
            return
        }
        if (!force && sec < 5L) return
        lastHistorySaveMs = System.currentTimeMillis()
        services.prefs.saveResumePosition(item.id, item.type, st.season, st.episode, sec)
        val enrichedItem = resolvedImdbId?.takeIf { it.isNotBlank() && item.imdbId.isNullOrBlank() }
            ?.let { item.copy(imdbId = it) }
            ?: item
        services.prefs.saveToHistory(enrichedItem, st.season, st.episode, sec.coerceAtLeast(2L), durSec)
    }

    fun showToast(msg: String) {
        toastJob?.cancel()
        _state.update { it.copy(toastMessage = msg) }
        toastJob = scope.launch {
            delay(2800L)
            _state.update { it.copy(toastMessage = null) }
        }
    }

    fun closePlayer() {
        saveCurrentProgress(force = true)
        movieCompletedRemoved = false
        autoSubRetryCount = 0
        subRequestSeq++
        p2pSwitchSeq++
        openJob?.cancel()
        subJob?.cancel()
        manualSyncJob?.cancel()
        manualSubSearchJob?.cancel()
        p2pCleanupJob?.cancel()
        tickerJob?.cancel()
        tier2LoopJob?.cancel()
        nextCountdownJob?.cancel()
        bufferingWatchdogJob?.cancel()
        player?.stop()
        player?.clearMediaItems()
        audioProcessor.liveRingEnabled = false
        audioProcessor.clearLiveRing()
        _state.update { PlayerUiState(isOpen = false) }
        ioCleanupScope.launch {
            runCatching { services.torrentEngine.stopAll() }
        }
    }

    fun release() {
        saveCurrentProgress(force = true)
        subRequestSeq++
        p2pSwitchSeq++
        openJob?.cancel()
        subJob?.cancel()
        manualSyncJob?.cancel()
        manualSubSearchJob?.cancel()
        p2pCleanupJob?.cancel()
        tickerJob?.cancel()
        tier2LoopJob?.cancel()
        nextCountdownJob?.cancel()
        bufferingWatchdogJob?.cancel()
        player?.stop()
        player?.clearMediaItems()
        player?.release()
        player = null
        audioProcessor.liveRingEnabled = false
        audioProcessor.clearLiveRing()
        _state.update { PlayerUiState(isOpen = false) }
        scope.cancel()
        ioCleanupScope.launch {
            try {
                services.torrentEngine.stopAll()
            } finally {
                ioCleanupScope.cancel()
            }
        }
    }

    private fun formatTimeMs(ms: Long): String {
        val total = ms / 1000L
        val h = total / 3600L
        val m = (total % 3600L) / 60L
        val s = total % 60L
        return if (h > 0) String.format("%d:%02d:%02d", h, m, s) else String.format("%d:%02d", m, s)
    }

    companion object {
        fun isHardsubStream(cand: StreamCandidate?): Boolean {
            if (cand == null) return false
            return cand.name.contains("Sub Indo", ignoreCase = true) ||
                cand.name.contains("Hardsub", ignoreCase = true)
        }

        internal fun selectActiveSubtitleCueText(
            cues: List<SubtitleCue>,
            posSec: Double,
            syncRate: Double,
            syncOffsetSec: Double
        ): String {
            if (cues.isEmpty()) return ""
            val rate = if (syncRate in 0.85..1.15) syncRate else 1.0
            val t = (posSec * rate) + syncOffsetSec
            var lo = 0
            var hi = cues.size - 1
            var anchor = -1
            while (lo <= hi) {
                val mid = (lo + hi) ushr 1
                val c = cues[mid]
                when {
                    t < c.start -> hi = mid - 1
                    t > c.end -> lo = mid + 1
                    else -> {
                        anchor = mid
                        break
                    }
                }
            }
            if (anchor < 0) return ""
            var left = anchor
            while (left > 0 && cues[left - 1].end >= t - 0.05) left--
            var right = anchor
            while (right + 1 < cues.size && cues[right + 1].start <= t + 0.05) right++
            val activeLines = LinkedHashSet<String>()
            val seenNorm = HashSet<String>()
            for (idx in left..right) {
                val c = cues[idx]
                val trimmed = c.text.trim()
                if (trimmed.isNotEmpty() && t in c.start..c.end) {
                    val norm = trimmed.lowercase()
                    if (seenNorm.add(norm)) {
                        activeLines.add(trimmed)
                    }
                }
            }
            val cappedCues = activeLines.toList().let { if (it.size > 3) it.takeLast(3) else it }
            val visualLines = cappedCues.joinToString("\n")
                .split('\n')
                .map { it.trim() }
                .filter { it.isNotEmpty() }
            return (if (visualLines.size > 4) visualLines.takeLast(4) else visualLines).joinToString("\n")
        }
    }
}
