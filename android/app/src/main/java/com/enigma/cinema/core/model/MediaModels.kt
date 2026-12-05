package com.enigma.cinema.core.model

import kotlinx.serialization.Serializable

@Serializable
data class MediaItem(
    val id: String,
    val title: String,
    val type: String, // "anime" | "movie" | "tv" | "drakor" | "series"
    val poster: String = "",
    val backdrop: String = "",
    val year: String = "",
    val rating: String = "",
    val synopsis: String = "",
    val genres: List<String> = emptyList(),
    val status: String = "",
    val episodesCount: Int? = null,
    val tmdbId: String? = null,
    val imdbId: String? = null,
    val idMal: Int? = null,
    val origLang: String = "",
    val isAdult: Boolean = false,
    val source: String = "",
    val tmdbMediaType: String = ""
)

@Serializable
data class ScheduleDayInfo(
    val offset: Int,
    val dayName: String,
    val dateFormatted: String,
    val isToday: Boolean = false,
    val isActive: Boolean = false
)

@Serializable
data class AnimeScheduleItem(
    val media: MediaItem,
    val episode: Int,
    val airingAt: Long,
    val airingTimeWib: String,
    val timeUntilAiring: Long,
    val isAired: Boolean,
    val isStreamReady: Boolean = false,
    val statusLabel: String,
    val studio: String = ""
)

@Serializable
data class HistoryItem(
    val id: String,
    val title: String,
    val type: String,
    val poster: String = "",
    val backdrop: String = "",
    val year: String = "",
    val rating: String = "",
    val tmdbId: String? = null,
    val imdbId: String? = null,
    val idMal: Int? = null,
    val origLang: String = "",
    val season: Int? = null,
    val episode: Int? = null,
    val timestamp: Long = System.currentTimeMillis(),
    val progress: Int = 1,
    val watchedSeconds: Long = 2L
) {
    fun toMediaItem(): MediaItem = MediaItem(
        id = id,
        title = title,
        type = type,
        poster = poster,
        backdrop = backdrop,
        year = year,
        rating = rating,
        tmdbId = tmdbId,
        imdbId = imdbId,
        idMal = idMal,
        origLang = origLang
    )
}

@Serializable
data class CastMember(
    val name: String,
    val character: String = "",
    val profileUrl: String = ""
)

@Serializable
data class SeasonItem(
    val seasonNumber: Int,
    val name: String = "",
    val episodeCount: Int = 0
)

@Serializable
data class EpisodeItem(
    val episodeNumber: Int,
    val name: String = "",
    val overview: String = "",
    val stillUrl: String = "",
    val airDate: String = "",
    val released: Boolean = true,
    val duration: String = "",
    val rating: String = ""
)

@Serializable
data class NextAiringInfo(
    val episode: Int,
    val airingAtSec: Long,
    val timeUntilSec: Long
)

@Serializable
data class MediaDetails(
    val id: String,
    val title: String,
    val originalTitle: String = "",
    val tagline: String = "",
    val ageRating: String = "",
    val format: String = "",
    val type: String,
    val poster: String = "",
    val backdrop: String = "",
    val year: String = "",
    val rating: String = "",
    val runtime: String = "",
    val status: String = "",
    val synopsis: String = "",
    val genres: List<String> = emptyList(),
    val studios: String = "",
    val tmdbId: String? = null,
    val imdbId: String? = null,
    val idMal: Int? = null,
    val origLang: String = "",
    val cast: List<CastMember> = emptyList(),
    val seasons: List<SeasonItem> = emptyList(),
    val episodes: List<EpisodeItem> = emptyList(),
    val similar: List<MediaItem> = emptyList(),
    val nextAiring: NextAiringInfo? = null,
    val currentSeason: Int = 1
)

@Serializable
data class GenreOption(
    val name: String,
    val slug: String,
    val tmdbId: Int? = null
)

@Serializable
data class StreamCandidate(
    val provider: String,
    val name: String,
    val url: String,
    val rawUrl: String = url,
    val kind: String = "hls", // "hls" | "mp4" | "mkv" | "p2p"
    val quality: String = "HD",
    val playable1080Tier: String = "",
    val verifiedRes: String = "",
    val bitrateBps: Int = 0,
    val width: Int = 0,
    val height: Int = 0,
    val size: String = "",
    val audioLang: String = "en",
    val isOriginalAudio: Boolean = true,
    val wrongDefaultAudio: Boolean = false,
    val isDub: Boolean = false,
    val needsPmtAudioCheck: Boolean = false,
    val prefetchedMaster: String = "",
    val codecWarning: String? = null,
    val isP2P: Boolean = false,
    val infoHash: String = "",
    val magnet: String = "",
    val fileIdx: Int? = null,
    val fileName: String = "",
    val seeds: Int = 0,
    val headers: Map<String, String> = emptyMap(),
    val targetAudioPid: Int? = null,
    val dropAudioPids: List<Int> = emptyList(),
    val multiLangPlaylistUrl: String? = null,
    val introStartSec: Double? = null,
    val introEndSec: Double? = null,
    val outroStartSec: Double? = null,
    val outroEndSec: Double? = null
)

@Serializable
data class SubtitleTrack(
    val url: String,
    val name: String,
    val label: String,
    val lang: String = "en",
    val provider: String = "",
    val sourceLabel: String = provider,
    val sourceType: String = "ext", // "id" | "ext" | "local"
    val isIndo: Boolean = false,
    val needsTranslation: Boolean = false,
    val cueCount: Int = 0,
    val headers: Map<String, String> = emptyMap(),
    val score: Int = 0,
    val zipSeason: Int = 1,
    val zipEp: Int = 0
)

@Serializable
data class SubtitleCue(
    val start: Double,
    val end: Double,
    val text: String
)

data class SubtitlePiecewiseSegment(
    val untilSec: Double,
    val bakeScale: Double,
    val bakeOffset: Double,
    val rawOffset: Double
)

@Serializable
data class AcousticSyncState(
    val status: String = "idle", // "idle" | "analyzing" | "listening" | "locked" | "verified" | "failed"
    val text: String = "Belum dianalisis",
    val r: Double = 0.0,
    val margin: Double = 0.0,
    val offset: Double = 0.0,
    val scale: Double = 1.0
)

@Serializable
data class EnigmaPrefs(
    val qualityPref: String = "1080p",
    val bufferMode: String = "stable", // "lite" | "normal" | "stable"
    val pictureMode: String = "cinema", // "cinema" | "vivid" | "bright" | "night"
    val upscalerMode: String = "off", // "off" | "anime4k_fast" | "anime4k_line" | "anime4k_sharp" | "cas_ultra"
    val statsHud: Boolean = false,
    val audioProfile: String = "cinema", // "cinema" | "vocal" | "bass" | "night" | "original"
    val audioNorm: Boolean = true,
    val audioBoost: Float = 1.0f, // 0.8..1.5
    val subPriority: String = "smart", // "smart" | "provider" | "opensub" | "off"
    val subSize: String = "md", // "sm" | "md" | "lg" | "xl"
    val subStyle: String = "box", // "box" | "solid" | "shadow"
    val subPosition: String = "low", // "low" | "mid" | "high"
    val autoHideDurationMs: Long = 3500L,
    val autoSkipIntro: Boolean = false,
    val autoNextEp: Boolean = true,
    val autoResume: Boolean = true,
    val gestures: Boolean = true
)

data class ServerResponsePayload(
    val streams: List<StreamCandidate> = emptyList(),
    val subtitles: List<SubtitleTrack> = emptyList(),
    val origLang: String = "en",
    val imdbId: String? = null,
    val tmdbId: String? = null,
    val resolvedSeason: Int = 1
)

data class AppUpdateInfo(
    val hasUpdate: Boolean = false,
    val currentVersion: String,
    val latestVersion: String,
    val downloadUrl: String = "https://enigmastream.my.id",
    val message: String = ""
)
