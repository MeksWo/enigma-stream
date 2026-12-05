package com.enigma.cinema.core.prefs

import android.content.Context
import android.content.SharedPreferences
import com.enigma.cinema.core.model.EnigmaPrefs
import com.enigma.cinema.core.model.HistoryItem
import com.enigma.cinema.core.model.MediaItem
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.File

class EnigmaPreferences(private val context: Context) {

    companion object {
        fun isMovieCompletedForHistory(type: String, watchedSeconds: Long, durationSec: Long): Boolean {
            return type == "movie" && durationSec > 60L && watchedSeconds >= 0L &&
                (watchedSeconds.toDouble() / durationSec.toDouble()) >= 0.99
        }
    }

    private val sp: SharedPreferences =
        context.getSharedPreferences("enigma_prefs_store", Context.MODE_PRIVATE)

    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
    }

    private val spLock = Any()

    private val _prefs = MutableStateFlow(loadPrefs())
    val prefs: StateFlow<EnigmaPrefs> = _prefs.asStateFlow()

    private val _favorites = MutableStateFlow(loadFavorites())
    val favorites: StateFlow<List<MediaItem>> = _favorites.asStateFlow()

    private val _history = MutableStateFlow(loadHistory())
    val history: StateFlow<List<HistoryItem>> = _history.asStateFlow()

    private fun loadPrefs(): EnigmaPrefs = EnigmaPrefs(
        qualityPref = sp.getString("qualityPref", "1080p") ?: "1080p",
        bufferMode = sp.getString("bufferMode", "stable") ?: "stable",
        pictureMode = sp.getString("pictureMode", "cinema") ?: "cinema",
        upscalerMode = sp.getString("upscalerMode", "off") ?: "off",
        statsHud = sp.getString("statsHud", "0") == "1",
        audioProfile = sp.getString("audioProfile", "cinema") ?: "cinema",
        audioNorm = sp.getString("audioNorm", "1") != "0",
        audioBoost = (sp.getString("audioBoost", "1.0")?.toFloatOrNull() ?: 1.0f).coerceIn(0.8f, 1.5f),
        subPriority = sp.getString("subPriority", "smart") ?: "smart",
        subSize = sp.getString("subSize", "md") ?: "md",
        subStyle = sp.getString("subStyle", "box") ?: "box",
        subPosition = sp.getString("subPosition", "low") ?: "low",
        autoHideDurationMs = sp.getString("autoHideDuration", "3500")?.toLongOrNull() ?: 3500L,
        autoSkipIntro = sp.getString("autoSkipIntro", "0") == "1",
        autoNextEp = sp.getString("autoNextEp", "1") != "0",
        autoResume = sp.getString("autoResume", "1") != "0",
        gestures = sp.getString("gestures", "1") != "0"
    )

    fun updatePrefs(transform: (EnigmaPrefs) -> EnigmaPrefs) {
        synchronized(spLock) {
            val next = transform(_prefs.value)
            sp.edit()
                .putString("qualityPref", next.qualityPref)
                .putString("bufferMode", next.bufferMode)
                .putString("pictureMode", next.pictureMode)
                .putString("upscalerMode", next.upscalerMode)
                .putString("statsHud", if (next.statsHud) "1" else "0")
                .putString("audioProfile", next.audioProfile)
                .putString("audioNorm", if (next.audioNorm) "1" else "0")
                .putString("audioBoost", next.audioBoost.toString())
                .putString("subPriority", next.subPriority)
                .putString("subSize", next.subSize)
                .putString("subStyle", next.subStyle)
                .putString("subPosition", next.subPosition)
                .putString("autoHideDuration", next.autoHideDurationMs.toString())
                .putString("autoSkipIntro", if (next.autoSkipIntro) "1" else "0")
                .putString("autoNextEp", if (next.autoNextEp) "1" else "0")
                .putString("autoResume", if (next.autoResume) "1" else "0")
                .putString("gestures", if (next.gestures) "1" else "0")
                .apply()
            _prefs.value = next
        }
    }

    fun resetAllPrefs() {
        val def = EnigmaPrefs()
        updatePrefs { def }
    }

    private fun loadFavorites(): List<MediaItem> = try {
        val raw = sp.getString("enigma_favorites_v2", "[]") ?: "[]"
        json.decodeFromString<List<MediaItem>>(raw)
    } catch (_: Exception) {
        emptyList()
    }

    fun isFavorite(itemId: String, type: String? = null): Boolean =
        _favorites.value.any { it.id == itemId && (type == null || it.type.isEmpty() || it.type == type) }

    fun toggleFavorite(item: MediaItem): Boolean {
        val cur = _favorites.value.toMutableList()
        val idx = cur.indexOfFirst { it.id == item.id && (it.type == item.type || it.type.isEmpty()) }
        val added: Boolean
        if (idx >= 0) {
            cur.removeAt(idx)
            added = false
        } else {
            cur.add(0, item)
            added = true
        }
        sp.edit().putString("enigma_favorites_v2", json.encodeToString(cur)).apply()
        _favorites.value = cur
        return added
    }

    private fun loadHistory(): List<HistoryItem> = try {
        val raw = sp.getString("enigma_history_v2", "[]") ?: "[]"
        json.decodeFromString<List<HistoryItem>>(raw).map { h ->
            val isSeries = h.type in setOf("tv", "anime", "drakor", "drachin", "series")
            if (!isSeries || h.type == "movie") {
                h.copy(type = "movie", season = null, episode = null)
            } else h
        }
    } catch (_: Exception) {
        emptyList()
    }

    fun saveToHistory(item: MediaItem, season: Int?, episode: Int?, watchedSeconds: Long = 2L, durationSec: Long = 0L) {
        val isSeries = item.type in setOf("tv", "anime", "drakor", "drachin", "series")
        val isMovie = item.type == "movie" || !isSeries
        if (isMovie && isMovieCompletedForHistory("movie", watchedSeconds, durationSec)) {
            clearResumePosition(item.id, "movie", 1, 1)
            removeHistoryItem(item.id, "movie")
            return
        }
        val estSec = if (durationSec > 60) durationSec else if (isMovie) 7200L else 1440L
        val calcProgress = ((watchedSeconds.toDouble() / estSec.toDouble()) * 100.0).toInt().coerceIn(1, 98)

        val cur = _history.value.filterNot { it.id == item.id && (it.type == item.type || it.type.isEmpty()) }.toMutableList()
        cur.add(
            0,
            HistoryItem(
                id = item.id,
                title = item.title,
                type = if (isMovie) "movie" else item.type,
                poster = item.poster,
                backdrop = item.backdrop,
                year = item.year,
                rating = item.rating,
                tmdbId = item.tmdbId,
                imdbId = item.imdbId,
                idMal = item.idMal,
                origLang = item.origLang,
                season = if (isMovie) null else (season ?: 1),
                episode = if (isMovie) null else (episode ?: 1),
                timestamp = System.currentTimeMillis(),
                progress = calcProgress,
                watchedSeconds = watchedSeconds
            )
        )
        val trimmed = if (cur.size > 30) cur.take(30) else cur
        sp.edit().putString("enigma_history_v2", json.encodeToString(trimmed)).apply()
        _history.value = trimmed
    }

    fun removeHistoryItem(mediaId: String, type: String) {
        val cur = _history.value.filterNot { it.id == mediaId && (it.type == type || it.type.isEmpty()) }
        sp.edit().putString("enigma_history_v2", json.encodeToString(cur)).apply()
        _history.value = cur
    }

    fun clearAllHistory() {
        val editor = sp.edit().putString("enigma_history_v2", "[]")
        sp.all.keys.filter { it.startsWith("enigma_resume_") }.forEach { editor.remove(it) }
        editor.apply()
        _history.value = emptyList()
    }

    fun saveResumePosition(mediaId: String, type: String, season: Int, episode: Int, positionSec: Long) {
        val key = resumeKey(mediaId, type, season, episode)
        if (positionSec >= 5L) {
            sp.edit().putLong(key, positionSec).apply()
        }
    }

    fun clearResumePosition(mediaId: String, type: String, season: Int, episode: Int) {
        sp.edit()
            .remove(resumeKey(mediaId, type, season, episode))
            .remove(legacyResumeKey(mediaId, type, season, episode))
            .apply()
    }

    fun getResumePosition(mediaId: String, type: String, season: Int, episode: Int): Long {
        if (!_prefs.value.autoResume) return 0L
        val scoped = sp.getLong(resumeKey(mediaId, type, season, episode), 0L)
        if (scoped > 0L) return scoped
        return sp.getLong(legacyResumeKey(mediaId, type, season, episode), 0L)
    }

    private fun resumeKey(mediaId: String, type: String, season: Int, episode: Int): String =
        if (type == "movie") "enigma_resume_${type}_${mediaId}" else "enigma_resume_${type}_${mediaId}_${season}_${episode}"

    private fun legacyResumeKey(mediaId: String, type: String, season: Int, episode: Int): String =
        if (type == "movie") "enigma_resume_m_$mediaId" else "enigma_resume_s_${mediaId}_${season}_${episode}"

    fun saveSubSyncOffset(mediaKey: String, offsetSec: Double, fpsRate: Double) {
        if (mediaKey.isBlank()) return
        val map = loadSubSyncMap().toMutableMap()
        map[mediaKey] = listOf(offsetSec, fpsRate, System.currentTimeMillis().toDouble())
        if (map.size > 80) {
            val lruKey = map.entries.minByOrNull { it.value.getOrNull(2) ?: 0.0 }?.key
            if (lruKey != null) map.remove(lruKey)
        }
        sp.edit().putString("enigma_sub_sync_v1", json.encodeToString(map)).apply()
    }

    fun removeSubSyncOffset(mediaKey: String) {
        if (mediaKey.isBlank()) return
        val map = loadSubSyncMap().toMutableMap()
        if (map.remove(mediaKey) != null) {
            sp.edit().putString("enigma_sub_sync_v1", json.encodeToString(map)).apply()
        }
    }

    fun getSubSyncOffset(mediaKey: String): Pair<Double, Double> {
        if (mediaKey.isBlank()) return 0.0 to 1.0
        val entry = loadSubSyncMap()[mediaKey] ?: return 0.0 to 1.0
        return (entry.getOrNull(0) ?: 0.0) to (entry.getOrNull(1) ?: 1.0)
    }

    fun resetAllSubSyncs() {
        sp.edit().remove("enigma_sub_sync_v1").apply()
    }

    fun getSavedSubSyncCount(): Int = loadSubSyncMap().size

    private fun loadSubSyncMap(): Map<String, List<Double>> = try {
        val raw = sp.getString("enigma_sub_sync_v1", "{}") ?: "{}"
        json.decodeFromString<Map<String, List<Double>>>(raw)
    } catch (_: Exception) {
        emptyMap()
    }

    fun clearAppCache() {
        // Preserve active DiskLruCache directories (doh_dns_cache, coil_posters); ServiceLocator evicts those safely.
        val protectedDirs = setOf("doh_dns_cache", "coil_posters")
        runCatching {
            context.cacheDir.listFiles()?.forEach { child ->
                if (child.name !in protectedDirs) child.deleteRecursively()
            }
            File(context.cacheDir, "nuvio_cache").mkdirs()
        }
        runCatching { File(context.filesDir, "torrents").deleteRecursively() }
    }

    fun getCacheSizeMb(): String {
        val bytes = dirSize(context.cacheDir) + dirSize(File(context.filesDir, "torrents"))
        return String.format(java.util.Locale.US, "%.1f MB", bytes / (1024.0 * 1024.0))
    }

    private fun dirSize(f: File): Long {
        if (!f.exists()) return 0L
        if (f.isFile) return f.length()
        return f.listFiles()?.sumOf { dirSize(it) } ?: 0L
    }
}
