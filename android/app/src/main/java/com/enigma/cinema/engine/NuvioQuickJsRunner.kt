package com.enigma.cinema.engine

import android.content.Context
import android.util.Base64
import android.util.Log
import com.dokar.quickjs.QuickJs
import com.dokar.quickjs.binding.asyncFunction
import com.dokar.quickjs.binding.define
import com.dokar.quickjs.binding.function
import com.enigma.cinema.core.model.StreamCandidate
import com.enigma.cinema.core.model.SubtitleTrack
import com.enigma.cinema.core.network.EnigmaHttpClient
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONObject
import org.jsoup.Jsoup
import org.jsoup.nodes.Element
import java.io.File
import java.net.URLEncoder
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * Embedded QuickJS Runtime bridging 100% ENIGMA dynamic Nuvio GitHub provider plugins:
 * - Manifests: `yoruix/nuvio-providers` (`castle`, `4khdhub`, `vidlink`) +
 *   `D3adlyRocket/All-in-One-Nuvio` (`reanime`, `purstream`, `vidrock`)
 * - Bundles `assets/crypto-js.js`, Jsoup-powered `cheerio` shim, Kotlin `crypto`, `fetch` (routed over DoH),
 *   `Buffer`, `URL`, `URLSearchParams`, `atob`/`btoa`, `console`, timers.
 * - Applies exact ENIGMA per-provider audio/original-language filtering & tags.
 */
class NuvioQuickJsRunner(
    private val context: Context,
    private val http: EnigmaHttpClient
) {
    companion object {
        val MANIFESTS = mapOf(
            "yoruix" to "https://raw.githubusercontent.com/yoruix/nuvio-providers/refs/heads/main/manifest.json",
            "d3adly" to "https://raw.githubusercontent.com/D3adlyRocket/All-in-One-Nuvio/refs/heads/main/manifest.json"
        )

        private const val CACHE_TTL_MS = 6L * 60 * 60 * 1000L

        fun extractScriptPath(scraper: JSONObject): String {
            return scraper.optString("filename")
                .ifBlank { scraper.optString("url") }
                .ifBlank { scraper.optString("path") }
                .trim()
        }

        fun resolveScriptUrl(manifestUrl: String, pathOrUrl: String): String {
            if (pathOrUrl.startsWith("http://") || pathOrUrl.startsWith("https://")) return pathOrUrl
            val base = manifestUrl.substringBeforeLast('/')
            return "$base/${pathOrUrl.trimStart('/')}"
        }

        fun normalizeBase64(raw: String): String {
            val cleaned = raw.trim()
                .replace('-', '+')
                .replace('_', '/')
                .replace(Regex("\\s+"), "")
            if (cleaned.isEmpty()) return ""
            val rem = cleaned.length % 4
            return if (rem == 0) cleaned else cleaned + "=".repeat(4 - rem)
        }
    }

    private val diskCacheDir = File(context.cacheDir, "nuvio_cache").apply { mkdirs() }
    private val manifestCache = ConcurrentHashMap<String, Pair<Long, JSONObject>>()
    private val scriptCache = ConcurrentHashMap<String, Pair<Long, String>>()
    private val deadProbeHostUntil = ConcurrentHashMap<String, Long>()
    private val deadHostStrikes = ConcurrentHashMap<String, Int>()
    private val cryptoJsSource: String by lazy {
        context.assets.open("crypto-js.js").bufferedReader().use { it.readText() }
    }

    fun clearCache() {
        manifestCache.clear()
        scriptCache.clear()
        deadProbeHostUntil.clear()
        deadHostStrikes.clear()
        runCatching { diskCacheDir.listFiles()?.forEach { it.delete() } }
        runCatching { diskCacheDir.mkdirs() }
    }

    suspend fun warmUp() = withContext(Dispatchers.IO) {
        val allPlugins = listOf(
            "yoruix" to "vidlink",
            "yoruix" to "castle",
            "yoruix" to "4khdhub",
            "yoruix" to "streamflix",
            "d3adly" to "uhdmovies",
            "d3adly" to "dahmermovies",
            "d3adly" to "vidrock",
            "d3adly" to "purstream",
            "d3adly" to "reanime",
            "d3adly" to "kurage"
        )
        runCatching {
            coroutineScope {
                allPlugins.map { (repo, key) ->
                    async { runCatching { fetchPluginScript(repo, key) } }
                }.awaitAll()
            }
        }
    }

    suspend fun runPlugins(
        tmdbId: String,
        mediaType: String, // "movie" | "tv"
        season: Int?,
        episode: Int?,
        origLang: String,
        expectedTitle: String,
        isAnime: Boolean = false,
        expectedYear: String = ""
    ): Pair<List<StreamCandidate>, List<SubtitleTrack>> = withContext(Dispatchers.IO) {
        val ceh = CoroutineExceptionHandler { _, _ -> }
        val videoJobs = if (isAnime) {
            listOf(
                "d3adly" to "reanime",
                "d3adly" to "kurage",
                "d3adly" to "purstream"
            )
        } else {
            listOf(
                "d3adly" to "purstream",
                "yoruix" to "castle",
                "yoruix" to "4khdhub",
                "yoruix" to "streamflix",
                "d3adly" to "uhdmovies",
                "d3adly" to "dahmermovies",
                "d3adly" to "vidrock"
            )
        }

        val (videoResults, vidlinkSubs) = coroutineScope {
            val videoDeferreds = videoJobs.map { (repo, key) ->
                async(Dispatchers.IO + ceh) {
                    val res = withTimeoutOrNull(14_000L) {
                        try {
                            runSinglePlugin(repo, key, tmdbId, mediaType, season, episode, origLang, expectedTitle, isAnime, expectedYear)
                        } catch (ce: CancellationException) {
                            throw ce
                        } catch (t: Throwable) {
                            Log.e("EnigmaNuvio", "Plugin $repo/$key threw", t)
                            null
                        }
                    }
                    if (res == null) Log.w("EnigmaNuvio", "Plugin $repo/$key returned null/timed out (14s)")
                    res
                }
            }
            val vidlinkSubDeferred = async(Dispatchers.IO + ceh) {
                withTimeoutOrNull(10_500L) {
                    try {
                        runSinglePlugin("yoruix", "vidlink", tmdbId, mediaType, season, episode, origLang, expectedTitle).second
                    } catch (ce: CancellationException) {
                        throw ce
                    } catch (t: Throwable) {
                        Log.w("EnigmaNuvio", "vidlink subs failed: ${t.message}")
                        emptyList()
                    }
                }.orEmpty()
            }
            videoDeferreds.awaitAll().filterNotNull() to vidlinkSubDeferred.await()
        }
        val streams = videoResults.flatMap { it.first }
        val subs = (videoResults.flatMap { it.second } + vidlinkSubs).distinctBy { it.url }
        streams to subs
    }

    private suspend fun fetchManifest(repoKey: String): JSONObject? {
        val now = System.currentTimeMillis()
        manifestCache[repoKey]?.let { if (now - it.first < CACHE_TTL_MS) return it.second }

        val manifestUrl = MANIFESTS[repoKey] ?: return null
        val diskFile = File(diskCacheDir, "${repoKey}_manifest.json")
        val freshText = try {
            http.getText(manifestUrl, timeoutMs = 6000L)
        } catch (ce: CancellationException) {
            throw ce
        } catch (t: Throwable) {
            Log.w("EnigmaNuvio", "fetchManifest($repoKey) HTTP failed: ${t.message}")
            null
        }
        val jsonText = when {
            !freshText.isNullOrBlank() -> {
                runCatching {
                    diskFile.parentFile?.mkdirs()
                    diskFile.writeText(freshText)
                }
                freshText
            }
            diskFile.exists() -> runCatching { diskFile.readText() }.getOrNull()
            else -> null
        } ?: run {
            Log.w("EnigmaNuvio", "fetchManifest($repoKey) returned null")
            return null
        }

        val mJson = runCatching { JSONObject(jsonText) }
            .onFailure { Log.w("EnigmaNuvio", "fetchManifest($repoKey) JSON parse failed: ${it.message}") }
            .getOrNull() ?: return null
        manifestCache[repoKey] = now to mJson
        return mJson
    }

    private suspend fun fetchPluginScript(repoKey: String, pluginKey: String): String? {
        val cacheKey = "${repoKey}_$pluginKey"
        val now = System.currentTimeMillis()
        scriptCache[cacheKey]?.let { if (now - it.first < CACHE_TTL_MS) return it.second }

        val diskFile = File(diskCacheDir, "${cacheKey}.js")
        if (diskFile.exists() && now - diskFile.lastModified() < CACHE_TTL_MS) {
            val cached = runCatching { diskFile.readText() }.getOrNull()
            if (!cached.isNullOrBlank()) {
                scriptCache[cacheKey] = now to cached
                return cached
            }
        }

        val manifestUrl = MANIFESTS[repoKey] ?: return null
        val mJson = fetchManifest(repoKey) ?: return if (diskFile.exists()) runCatching { diskFile.readText() }.getOrNull() else null
        val scrapers = mJson.optJSONArray("scrapers") ?: return null
        var rawPath: String? = null
        for (i in 0 until scrapers.length()) {
            val s = scrapers.optJSONObject(i) ?: continue
            val id = s.optString("id").lowercase()
            val name = s.optString("name").lowercase()
            if (id == pluginKey || id.contains(pluginKey) || name.contains(pluginKey)) {
                val p = extractScriptPath(s)
                if (p.isNotBlank()) {
                    rawPath = p
                    break
                }
            }
        }
        if (rawPath.isNullOrBlank()) {
            Log.w("EnigmaNuvio", "fetchPluginScript($cacheKey) not found in manifest")
            return if (diskFile.exists()) runCatching { diskFile.readText() }.getOrNull() else null
        }
        val absUrl = resolveScriptUrl(manifestUrl, rawPath)
        val code = try {
            http.getText(absUrl, timeoutMs = 6500L)
        } catch (ce: CancellationException) {
            throw ce
        } catch (t: Throwable) {
            Log.w("EnigmaNuvio", "fetchPluginScript($cacheKey) HTTP failed ($absUrl): ${t.message}")
            null
        } ?: if (diskFile.exists()) runCatching { diskFile.readText() }.getOrNull() else null
        if (code.isNullOrBlank()) {
            Log.w("EnigmaNuvio", "fetchPluginScript($cacheKey) blank/null")
            return null
        }
        scriptCache[cacheKey] = now to code
        runCatching {
            diskFile.parentFile?.mkdirs()
            diskFile.writeText(code)
        }
        return code
    }

    private suspend fun runSinglePlugin(
        repoKey: String,
        pluginKey: String,
        tmdbId: String,
        mediaType: String,
        season: Int?,
        episode: Int?,
        origLang: String,
        expectedTitle: String,
        isAnime: Boolean = false,
        expectedYear: String = ""
    ): Pair<List<StreamCandidate>, List<SubtitleTrack>> {
        val code = fetchPluginScript(repoKey, pluginKey) ?: return emptyList<StreamCandidate>() to emptyList()
        val vidrockMasterMap = ConcurrentHashMap<String, String>()
        val purstreamTitles = java.util.Collections.synchronizedList(mutableListOf<String>())
        val purstreamSheets = java.util.Collections.synchronizedList(mutableListOf<JSONObject>())
        val wpPages = java.util.Collections.synchronizedList(mutableListOf<Pair<String, String>>())
        val tmdbExpectedTitles = java.util.Collections.synchronizedList(mutableListOf<String>())

        // Pin QuickJS JSRuntime strictly to a dedicated single-threaded dispatcher for its entire lifecycle + close.
        val executor = Executors.newSingleThreadExecutor { r ->
            Thread(r, "EnigmaQJS-$pluginKey").apply { isDaemon = true }
        }
        val qjsDispatcher = executor.asCoroutineDispatcher()
        return try {
            withContext(qjsDispatcher) {
                var qjs: QuickJs? = null
                val isClosed = java.util.concurrent.atomic.AtomicBoolean(false)
                val timerJobs = ConcurrentHashMap<Int, kotlinx.coroutines.Job>()
                val capturedPayload = java.util.concurrent.atomic.AtomicReference<String?>(null)
                try {
                    val engine = QuickJs.create(qjsDispatcher).also {
                        it.maxStackSize = 2L * 1024 * 1024
                        it.evaluationTimeoutMillis = 15_000L
                        qjs = it
                    }
                    engine.asyncFunction("__nativeDelay") { args ->
                        if (isClosed.get()) return@asyncFunction ""
                        val id = args.getOrNull(0)?.toString()?.toIntOrNull() ?: -1
                        val ms = (args.getOrNull(1)?.toString()?.toLongOrNull() ?: 0L).coerceIn(0L, 12_000L)
                        val job = kotlin.coroutines.coroutineContext[kotlinx.coroutines.Job]
                        if (id >= 0 && job != null) timerJobs[id] = job
                        try {
                            if (ms > 0L) delay(ms)
                        } finally {
                            if (id >= 0) timerJobs.remove(id)
                        }
                        ""
                    }
                    engine.asyncFunction("__nativeFetch") { args ->
                        if (isClosed.get()) {
                            return@asyncFunction JSONObject().put("networkError", true).put("error", "closed").toString()
                        }
                    val url = args.getOrNull(0)?.toString().orEmpty()
                    val method = args.getOrNull(1)?.toString()?.ifBlank { "GET" } ?: "GET"
                    val hdrJson = args.getOrNull(2)?.toString().orEmpty()
                    val body = args.getOrNull(3)?.toString()?.takeIf { it.isNotEmpty() }
                    val reqTimeout = (args.getOrNull(4)?.toString()?.toLongOrNull() ?: 8000L).coerceIn(500L, 10_500L)
                    val isVidrockExternalProbe = pluginKey == "vidrock" && !url.matches(
                        Regex("^https://(?:raw\\.githubusercontent\\.com|api\\.themoviedb\\.org/3|vidrock\\.net)/.*", RegexOption.IGNORE_CASE)
                    )
                    val timeout = if (isVidrockExternalProbe) minOf(reqTimeout, 2650L) else reqTimeout
                    val wantBytes = args.getOrNull(5)?.toString() == "1"
                    val host = if (isVidrockExternalProbe) runCatching { java.net.URI(url).host?.lowercase() }.getOrNull().orEmpty() else ""
                    if (host.isNotEmpty()) {
                        val blockedUntil = deadProbeHostUntil[host] ?: 0L
                        if (blockedUntil > System.currentTimeMillis()) {
                            return@asyncFunction JSONObject()
                                .put("networkError", true)
                                .put("error", "fast-fail dead probe host: $host")
                                .toString()
                        }
                    }
                    try {
                        val hdrs = mutableMapOf<String, String>()
                        if (hdrJson.startsWith("{")) {
                            runCatching {
                                val obj = JSONObject(hdrJson)
                                obj.keys().forEach { k -> hdrs[k] = obj.optString(k) }
                            }
                        }
                        val resp = http.smartRequest(
                            url = url,
                            method = method,
                            headers = hdrs,
                            body = body,
                            timeoutMs = timeout,
                            maxBytes = if (wantBytes) 12 * 1024 * 1024 else 4 * 1024 * 1024
                        )
                        if (host.isNotEmpty()) {
                            if (resp.status >= 502) {
                                deadProbeHostUntil[host] = System.currentTimeMillis() + 90_000L
                            } else {
                                deadProbeHostUntil.remove(host)
                                deadHostStrikes.remove(host)
                            }
                        }
                        val bodyStr = resp.text()
                        if (pluginKey == "vidrock" && bodyStr.contains("#EXTM3U") && !url.contains("api.themoviedb.org")) {
                            vidrockMasterMap[resp.url] = bodyStr
                            vidrockMasterMap[url] = bodyStr
                        }
                        if (url.contains("api.themoviedb.org/3/")) {
                            runCatching {
                                val tj = JSONObject(bodyStr)
                                listOf("title", "name", "original_title", "original_name").forEach { f ->
                                    val t = tj.optString(f).trim()
                                    if (t.isNotBlank() && t != "null") {
                                        tmdbExpectedTitles.add(t)
                                        if (pluginKey == "purstream") purstreamTitles.add(t)
                                    }
                                }
                            }
                        }
                        if (pluginKey == "purstream" && url.contains("/api/v1/media/") && url.contains("/sheet")) {
                            runCatching { purstreamSheets.add(JSONObject(bodyStr)) }
                        }
                        val wpIgnoreHostRe = Regex("""(?:drive\.google|mega\.nz|mediafire|hubcloud|hubdrive|gdflix|vcloud|gofile|pixeldrain|1fichier|workers\.dev|filepress)""", RegexOption.IGNORE_CASE)
                        if (pluginKey in setOf("4khdhub", "uhdmovies", "moviesdrive") &&
                            resp.status in 200..299 &&
                            !url.contains("?s=") &&
                            !url.contains("/wp-json/") &&
                            !wpIgnoreHostRe.containsMatchIn(resp.url.ifBlank { url }) &&
                            bodyStr.contains("<html", ignoreCase = true)
                        ) {
                            runCatching {
                                val doc = Jsoup.parse(bodyStr)
                                val heading = (doc.selectFirst("h1")?.text() ?: doc.title()).trim()
                                val finalUrl = resp.url.ifBlank { url }
                                if (finalUrl.isNotBlank()) wpPages.add(finalUrl to heading)
                            }
                        }
                        val respHdrObj = JSONObject()
                        resp.headers.forEach { (k, v) -> respHdrObj.put(k, v) }
                        JSONObject()
                            .put("ok", resp.status in 200..299)
                            .put("status", resp.status)
                            .put("url", resp.url)
                            .put("headers", respHdrObj)
                            .put("body", bodyStr)
                            .put("bytesB64", if (wantBytes) Base64.encodeToString(resp.body, Base64.NO_WRAP) else "")
                            .toString()
                    } catch (ce: CancellationException) {
                        throw ce
                    } catch (t: Throwable) {
                        if (host.isNotEmpty()) {
                            val msg = t.message.orEmpty()
                            val hardDead = t is java.net.UnknownHostException ||
                                t is java.net.ConnectException ||
                                t is javax.net.ssl.SSLException ||
                                msg.contains("ENOTFOUND", true) ||
                                msg.contains("certificate", true)
                            val strikes = (deadHostStrikes[host] ?: 0) + 1
                            if (deadHostStrikes.size > 256) deadHostStrikes.clear()
                            deadHostStrikes[host] = strikes
                            if (hardDead || strikes >= 2) {
                                deadProbeHostUntil[host] = System.currentTimeMillis() + 90_000L
                                if (deadProbeHostUntil.size > 40) {
                                    deadProbeHostUntil.keys.firstOrNull()?.let { deadProbeHostUntil.remove(it) }
                                }
                            }
                        }
                        Log.w("EnigmaNuvio", "[$pluginKey] __nativeFetch error ($url): ${t.message}")
                        JSONObject()
                            .put("networkError", true)
                            .put("error", t.message ?: "Network request failed")
                            .toString()
                    }
                }

                engine.define("__bridge") {
                    function("log") { args ->
                        val lvl = args.getOrNull(0)?.toString().orEmpty()
                        val msg = args.getOrNull(1)?.toString().orEmpty().take(500)
                        when (lvl) {
                            "error" -> Log.e("EnigmaNuvioJS", "[$pluginKey] $msg")
                            "warn" -> Log.w("EnigmaNuvioJS", "[$pluginKey] $msg")
                            else -> Log.d("EnigmaNuvioJS", "[$pluginKey] $msg")
                        }
                        ""
                    }
                    function("cancelTimer") { args ->
                        val id = args.getOrNull(0)?.toString()?.toIntOrNull() ?: -1
                        if (id >= 0) timerJobs.remove(id)?.cancel()
                        ""
                    }
                    function("deliverResult") { args ->
                        capturedPayload.set(args.getOrNull(0)?.toString())
                        timerJobs.values.toList().forEach { it.cancel() }
                        timerJobs.clear()
                        ""
                    }
                    function("b64Encode") { args ->
                        runCatching {
                            val s = args.getOrNull(0)?.toString().orEmpty()
                            Base64.encodeToString(s.toByteArray(Charsets.ISO_8859_1), Base64.NO_WRAP)
                        }.getOrDefault("")
                    }
                    function("b64Decode") { args ->
                        runCatching {
                            val s = normalizeBase64(args.getOrNull(0)?.toString().orEmpty())
                            if (s.isEmpty()) "" else String(Base64.decode(s, Base64.DEFAULT), Charsets.ISO_8859_1)
                        }.getOrDefault("")
                    }
                    function("utf8Decode") { args ->
                        runCatching {
                            val csv = args.getOrNull(0)?.toString().orEmpty()
                            if (csv.isBlank()) return@runCatching ""
                            val parts = csv.split(',')
                            val bytes = ByteArray(parts.size) { i ->
                                (parts[i].toIntOrNull() ?: 0).toByte()
                            }
                            bytes.toString(Charsets.UTF_8)
                        }.getOrDefault("")
                    }
                    function("utf8Encode") { args ->
                        runCatching {
                            val s = args.getOrNull(0)?.toString().orEmpty()
                            s.toByteArray(Charsets.UTF_8).joinToString(",") { (it.toInt() and 0xFF).toString() }
                        }.getOrDefault("")
                    }
                    function("hash") { args ->
                        runCatching {
                            val rawAlg = args.getOrNull(0)?.toString().orEmpty().uppercase().replace("_", "")
                            val alg = when {
                                rawAlg == "SHA256" || rawAlg == "SHA-256" -> "SHA-256"
                                rawAlg == "SHA1" || rawAlg == "SHA-1" -> "SHA-1"
                                rawAlg == "SHA512" || rawAlg == "SHA-512" -> "SHA-512"
                                rawAlg == "SHA384" || rawAlg == "SHA-384" -> "SHA-384"
                                else -> rawAlg
                            }
                            val b64 = normalizeBase64(args.getOrNull(1)?.toString().orEmpty())
                            val enc = args.getOrNull(2)?.toString()?.lowercase()?.ifBlank { "hex" } ?: "hex"
                            val dataBytes = if (b64.isEmpty()) ByteArray(0) else Base64.decode(b64, Base64.DEFAULT)
                            val bytes = MessageDigest.getInstance(alg).digest(dataBytes)
                            when (enc) {
                                "base64" -> Base64.encodeToString(bytes, Base64.NO_WRAP)
                                "base64url" -> Base64.encodeToString(bytes, Base64.NO_WRAP or Base64.URL_SAFE).trimEnd('=')
                                else -> bytes.joinToString("") { "%02x".format(it) }
                            }
                        }.getOrDefault("")
                    }
                    function("hmac") { args ->
                        runCatching {
                            val normAlg = args.getOrNull(0)?.toString().orEmpty().uppercase().replace("-", "").replace("_", "")
                            val alg = "Hmac$normAlg"
                            val keyB64 = normalizeBase64(args.getOrNull(1)?.toString().orEmpty())
                            val dataB64 = normalizeBase64(args.getOrNull(2)?.toString().orEmpty())
                            val enc = args.getOrNull(3)?.toString()?.lowercase()?.ifBlank { "hex" } ?: "hex"
                            val keyBytes = if (keyB64.isEmpty()) ByteArray(1) else Base64.decode(keyB64, Base64.DEFAULT)
                            val dataBytes = if (dataB64.isEmpty()) ByteArray(0) else Base64.decode(dataB64, Base64.DEFAULT)
                            val mac = Mac.getInstance(alg)
                            mac.init(SecretKeySpec(keyBytes, alg))
                            val bytes = mac.doFinal(dataBytes)
                            when (enc) {
                                "base64" -> Base64.encodeToString(bytes, Base64.NO_WRAP)
                                "base64url" -> Base64.encodeToString(bytes, Base64.NO_WRAP or Base64.URL_SAFE).trimEnd('=')
                                else -> bytes.joinToString("") { "%02x".format(it) }
                            }
                        }.getOrDefault("")
                    }
                    function("aesDecrypt") { args ->
                        runCatching {
                            val algRaw = args.getOrNull(0)?.toString().orEmpty().lowercase()
                            val dataStr = args.getOrNull(1)?.toString().orEmpty()
                            val inEnc = args.getOrNull(2)?.toString()?.lowercase()?.ifBlank { "base64" } ?: "base64"
                            val keyB64 = normalizeBase64(args.getOrNull(3)?.toString().orEmpty())
                            val keyIsBuf = args.getOrNull(4)?.toString() == "1"
                            val ivB64 = normalizeBase64(args.getOrNull(5)?.toString().orEmpty())
                            val ivIsBuf = args.getOrNull(6)?.toString() == "1"

                            val rawKeyBytes = if (keyB64.isEmpty()) ByteArray(0) else Base64.decode(keyB64, Base64.DEFAULT)
                            val rawIvBytes = if (ivB64.isEmpty()) ByteArray(0) else Base64.decode(ivB64, Base64.DEFAULT)
                            val expectedKeyLen = when {
                                algRaw.contains("128") -> 16
                                algRaw.contains("192") -> 24
                                else -> 32
                            }
                            val keyStr = rawKeyBytes.toString(Charsets.UTF_8)
                            val hexRe = Regex("^[0-9a-fA-F]+$")
                            val keyBytes = when {
                                keyIsBuf -> rawKeyBytes
                                rawKeyBytes.size == expectedKeyLen -> rawKeyBytes
                                keyStr.length == expectedKeyLen * 2 && hexRe.matches(keyStr) -> hexToBytes(keyStr)
                                else -> rawKeyBytes
                            }
                            val ivStr = rawIvBytes.toString(Charsets.UTF_8)
                            val ivBytes = when {
                                ivIsBuf -> rawIvBytes
                                rawIvBytes.size == 16 -> rawIvBytes
                                ivStr.length == 32 && hexRe.matches(ivStr) -> hexToBytes(ivStr)
                                else -> rawIvBytes
                            }
                            val cipherBytes = when (inEnc) {
                                "hex" -> hexToBytes(dataStr)
                                else -> Base64.decode(normalizeBase64(dataStr), Base64.DEFAULT)
                            }
                            val transform = when {
                                algRaw.contains("ctr") -> "AES/CTR/NoPadding"
                                algRaw.contains("ecb") -> "AES/ECB/PKCS5Padding"
                                else -> "AES/CBC/PKCS5Padding"
                            }
                            val cipher = Cipher.getInstance(transform)
                            if (transform.contains("/ECB/")) {
                                cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(keyBytes, "AES"))
                            } else {
                                cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(keyBytes, "AES"), IvParameterSpec(ivBytes))
                            }
                            String(cipher.doFinal(cipherBytes), Charsets.UTF_8)
                        }.getOrDefault("")
                    }
                    function("randomHex") { args ->
                        runCatching {
                            val n = (args.getOrNull(0)?.toString()?.toIntOrNull() ?: 16).coerceIn(1, 256)
                            val b = ByteArray(n)
                            SecureRandom().nextBytes(b)
                            b.joinToString("") { "%02x".format(it) }
                        }.getOrDefault("")
                    }
                    function("jsoupQuery") { args ->
                        runCatching {
                            val html = args.getOrNull(0)?.toString().orEmpty()
                            val sel = args.getOrNull(1)?.toString().orEmpty()
                            val doc = parseHtmlSafe(html)
                            val els = if (sel.isBlank()) listOf(doc) else doc.select(sel)
                            val arr = JSONArray()
                            els.forEach { el -> arr.put(elementToJson(el)) }
                            arr.toString()
                        }.getOrDefault("[]")
                    }
                    function("jsoupMatches") { args ->
                        runCatching {
                            val html = args.getOrNull(0)?.toString().orEmpty()
                            val sel = args.getOrNull(1)?.toString().orEmpty()
                            if (sel.isBlank()) return@runCatching "0"
                            val doc = parseHtmlSafe(html)
                            val el = doc.children().firstOrNull() ?: return@runCatching "0"
                            if (el.`is`(sel)) "1" else "0"
                        }.getOrDefault("0")
                    }
                    function("jsoupChildren") { args ->
                        runCatching {
                            val html = args.getOrNull(0)?.toString().orEmpty()
                            val sel = args.getOrNull(1)?.toString().orEmpty()
                            val doc = parseHtmlSafe(html)
                            val root = doc.children().firstOrNull() ?: doc
                            val children = root.children().let { kids ->
                                if (sel.isBlank()) kids else kids.filter { it.`is`(sel) }
                            }
                            val arr = JSONArray()
                            children.forEach { el -> arr.put(elementToJson(el)) }
                            arr.toString()
                        }.getOrDefault("[]")
                    }
                }

                // Initialize JS environment + CryptoJS + cheerio + fetch + Buffer + URL
                // NOTE: Always terminate setup evaluate<Any?> blocks with `; null;` so QuickJS-kt never
                // attempts to marshal circular JS objects (e.g. CryptoJS.$super / globalThis) back to Kotlin.
                engine.evaluate<Any?>(buildBootstrapJs() + "\n; null;")
                engine.evaluate<Any?>(cryptoJsSource + "\n; null;")
                engine.evaluate<Any?>(
                    "globalThis.CryptoJS = globalThis.CryptoJS || (typeof CryptoJS !== 'undefined' ? CryptoJS : undefined); null;"
                )

                // Execute Nuvio module wrapper
                val wrappedCode = """
                    var exports = {};
                    var module = { exports: exports };
                    (function(module, exports, require) {
                        $code
                    })(module, exports, __require);
                    globalThis.__nuvioModule = module.exports || exports;
                    null;
                """.trimIndent()
                engine.evaluate<Any?>(wrappedCode)

                val seasonArg = if (mediaType == "movie") "null" else (season ?: 1).toString()
                val epArg = if (mediaType == "movie") "null" else (episode ?: 1).toString()
                engine.evaluate<Any?>(
                    """
                    (async function() {
                        try {
                            var mod = globalThis.__nuvioModule;
                            if (!mod || typeof mod.getStreams !== 'function') {
                                __bridge.deliverResult(JSON.stringify({ streams: [], castleTracks: [] }));
                                return;
                            }
                            var res = await Promise.resolve(mod.getStreams(${JSONObject.quote(tmdbId)}, ${JSONObject.quote(mediaType)}, $seasonArg, $epArg)).catch(function(err) {
                                __bridge.log('error', 'getStreams rejected: ' + (err && (err.stack || err.message) || String(err)));
                                return [];
                            });
                            var list = Array.isArray(res) ? res : [];
                            __bridge.deliverResult(JSON.stringify({
                                streams: list,
                                castleTracks: (globalThis.__castleCapture && Array.isArray(globalThis.__castleCapture.tracks)) ? globalThis.__castleCapture.tracks : [],
                                castleDetail: (globalThis.__castleCapture && globalThis.__castleCapture.detail) ? globalThis.__castleCapture.detail : null
                            }));
                        } catch (e) {
                            __bridge.log('error', 'async wrapper error: ' + (e && (e.stack || e.message) || String(e)));
                            __bridge.deliverResult(JSON.stringify({ streams: [], castleTracks: [], castleDetail: null }));
                        }
                    })();
                    null;
                    """.trimIndent()
                )
                val rawCaptured = capturedPayload.get()
                if (rawCaptured == null) {
                    Log.w("EnigmaNuvio", "[$repoKey/$pluginKey] capturedPayload was null!")
                }
                val payloadJson = rawCaptured ?: "{}"
                val payloadObj = runCatching { JSONObject(payloadJson) }.getOrNull()
                val streamsArrStr = payloadObj?.optJSONArray("streams")?.toString() ?: "[]"
                val castleTracksArr = payloadObj?.optJSONArray("castleTracks")
                val castleDetailObj = payloadObj?.optJSONObject("castleDetail")
                val allowYearFilter = mediaType == "movie" || (season ?: 1) <= 1
                val extraTitles = (purstreamTitles + tmdbExpectedTitles).distinct()
                val out = postProcessPluginStreams(
                    pluginKey = pluginKey,
                    resultJson = streamsArrStr,
                    origLang = origLang,
                    expectedTitle = expectedTitle,
                    purstreamTitles = extraTitles,
                    vidrockMasterMap = vidrockMasterMap,
                    castleTracks = castleTracksArr,
                    tmdbId = tmdbId,
                    isAnime = isAnime,
                    expectedYear = expectedYear,
                    allowYearFilter = allowYearFilter,
                    mediaType = mediaType,
                    season = season,
                    episode = episode,
                    castleDetail = castleDetailObj,
                    purstreamSheets = purstreamSheets.toList(),
                    wpPages = wpPages.toList()
                )
                Log.i("EnigmaNuvio", "[$repoKey/$pluginKey] done tmdb=$tmdbId streams=${out.first.size} subs=${out.second.size}")
                out
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                Log.e("EnigmaNuvio", "[$repoKey/$pluginKey] execution failed", t)
                emptyList<StreamCandidate>() to emptyList()
            } finally {
                isClosed.set(true)
                timerJobs.values.toList().forEach { it.cancel() }
                timerJobs.clear()
                withContext(NonCancellable) {
                    runCatching { qjs?.close() }
                }
            }
            }
        } finally {
            runCatching { executor.shutdown() }
        }
    }

    private fun parseHtmlSafe(html: String): Element {
        val t = html.trimStart()
        if (t.startsWith("<!doctype", true) || t.startsWith("<html", true)) {
            return Jsoup.parse(html)
        }
        val lower = t.lowercase()
        return when {
            lower.startsWith("<td") || lower.startsWith("<th") ->
                Jsoup.parseBodyFragment("<table><tbody><tr>$html</tr></tbody></table>").body().selectFirst("tr") ?: Jsoup.parseBodyFragment(html).body()
            lower.startsWith("<tr") || lower.startsWith("<tbody") || lower.startsWith("<thead") || lower.startsWith("<tfoot") ->
                Jsoup.parseBodyFragment("<table>$html</table>").body().selectFirst("table") ?: Jsoup.parseBodyFragment(html).body()
            else -> Jsoup.parseBodyFragment(html).body()
        }
    }

    private fun elementToJson(el: Element): JSONObject {
        val attrs = JSONObject()
        el.attributes().forEach { attrs.put(it.key, it.value) }
        return JSONObject()
            .put("tag", el.tagName())
            .put("name", el.tagName())
            .put("text", el.text())
            .put("html", el.html())
            .put("outerHtml", el.outerHtml())
            .put("attrs", attrs)
            .put("attribs", attrs)
    }

    private fun postProcessPluginStreams(
        pluginKey: String,
        resultJson: String,
        origLang: String,
        expectedTitle: String,
        purstreamTitles: List<String>,
        vidrockMasterMap: Map<String, String>,
        castleTracks: JSONArray? = null,
        tmdbId: String = "",
        isAnime: Boolean = false,
        expectedYear: String = "",
        allowYearFilter: Boolean = true,
        mediaType: String = "movie",
        season: Int? = null,
        episode: Int? = null,
        castleDetail: JSONObject? = null,
        purstreamSheets: List<JSONObject> = emptyList(),
        wpPages: List<Pair<String, String>> = emptyList()
    ): Pair<List<StreamCandidate>, List<SubtitleTrack>> {
        val arr = runCatching { JSONArray(resultJson) }.getOrNull() ?: return emptyList<StreamCandidate>() to emptyList()
        val outStreams = mutableListOf<StreamCandidate>()
        val outSubs = mutableListOf<SubtitleTrack>()
        val origIso = origLang.lowercase().ifBlank { "en" }
        val expectedTitlesList = (listOf(expectedTitle) + purstreamTitles)
            .map { it.trim() }
            .filter { it.isNotBlank() }
            .distinct()

        if (pluginKey == "castle" && castleDetail != null) {
            val cTitle = castleDetail.optString("title").takeIf { it != "null" }.orEmpty()
            val cPub = if (castleDetail.has("publishTime") && !castleDetail.isNull("publishTime")) castleDetail.optLong("publishTime", 0L) else null
            val cType = if (castleDetail.has("movieType") && !castleDetail.isNull("movieType")) castleDetail.optInt("movieType", 0) else null
            if (!MediaInspector.isValidCastleDetailForMedia(cTitle, cPub, cType, expectedTitlesList, expectedYear, mediaType)) {
                Log.w("EnigmaNuvio", "[castle] Rejected mismatched title/year: cTitle='$cTitle' pub=$cPub exp='$expectedTitle' ($expectedYear)")
                return emptyList<StreamCandidate>() to emptyList()
            }
        }

        if (pluginKey == "purstream" && purstreamSheets.isNotEmpty()) {
            val anyValidSheet = purstreamSheets.any { sheet ->
                val itemObj = sheet.optJSONObject("data")?.optJSONObject("items")
                    ?: sheet.optJSONObject("data")
                    ?: sheet
                val sTmdb = itemObj.opt("tmdbId")?.toString()?.takeIf { it != "null" && it.isNotBlank() }
                    ?: itemObj.optString("tmdb_id").takeIf { it.isNotBlank() && it != "null" }
                val sType = itemObj.optString("type").takeIf { it.isNotBlank() && it != "null" }
                val sTitle = itemObj.optString("title").ifBlank { itemObj.optString("name") }.takeIf { it != "null" }
                val sYear = itemObj.optString("releaseDate")
                    .ifBlank { itemObj.optString("firstAirDate") }
                    .ifBlank { itemObj.optString("year") }
                    .take(4)
                MediaInspector.isValidPurstreamSheetForMedia(
                    sheetTmdbId = sTmdb,
                    sheetType = sType,
                    sheetTitle = sTitle,
                    sheetYear = sYear,
                    expectedTmdbId = tmdbId,
                    mediaType = mediaType,
                    expectedTitles = expectedTitlesList,
                    expectedYear = expectedYear
                )
            }
            if (!anyValidSheet) {
                Log.w("EnigmaNuvio", "[purstream] Rejected mismatched sheet for tmdb=$tmdbId ($expectedTitle $expectedYear)")
                return emptyList<StreamCandidate>() to emptyList()
            }
        }

        if (pluginKey in setOf("4khdhub", "uhdmovies", "moviesdrive") && wpPages.isNotEmpty()) {
            val anyValidWp = wpPages.any { (u, h) ->
                MediaInspector.isValidWpPageForMedia(u, h, expectedTitlesList, expectedYear, mediaType, season, episode)
            }
            if (!anyValidWp) {
                Log.w("EnigmaNuvio", "[$pluginKey] Rejected mismatched WP pages ${wpPages.map { it.first }} for '$expectedTitle' ($expectedYear) S$season")
                return emptyList<StreamCandidate>() to emptyList()
            }
        }

        val provLabel = when (pluginKey) {
            "4khdhub" -> "4KHDHub"
            "moviesdrive" -> "MoviesDrive"
            "reanime" -> "Reanime"
            "kurage" -> "Kurage"
            "anizone" -> "AniZone"
            "hianime" -> "HiAnime"
            "vidrock" -> "VidRock"
            "purstream" -> "Purstream"
            "vidlink" -> "Vidlink"
            "streamflix" -> "Streamflix"
            "uhdmovies" -> "UHDMovies"
            "dahmermovies" -> "DahmerMovies"
            else -> pluginKey.replaceFirstChar { it.uppercase() }
        }

        val targetYearNum = expectedYear.trim().take(4).toIntOrNull()

        for (i in 0 until arr.length()) {
            val s = arr.optJSONObject(i) ?: continue
            val streamUrl = normalizeMediaUrl(s.optString("url"))
            if (streamUrl.isBlank() ||
                MediaInspector.JUNK_URL_RE.containsMatchIn(streamUrl) ||
                MediaInspector.DUB_URL_RE.containsMatchIn(streamUrl)
            ) continue

            val sName = s.optString("name", pluginKey)
            val sTitle = s.optString("title")
            val labelStr = "$sName $sTitle"
            if (!isAnime && allowYearFilter && targetYearNum != null) {
                var cleanForYear = labelStr.replace(Regex("""\b(?:2160|1440|1080|720|540|480|360)p?\b""", RegexOption.IGNORE_CASE), "")
                if (expectedTitle.isNotBlank()) {
                    cleanForYear = cleanForYear.replace(expectedTitle, " ", ignoreCase = true)
                }
                val labelYears = Regex("""\b(19\d{2}|20\d{2})\b""").findAll(cleanForYear).mapNotNull { it.groupValues[1].toIntOrNull() }.toList()
                if (labelYears.isNotEmpty() && labelYears.none { kotlin.math.abs(it - targetYearNum) <= 1 }) continue
            }
            var isOriginalAudio = true
            var wrongDefaultAudio = false
            var isDub = false
            var needsPmtAudioCheck = false
            var audioLang = origIso
            var cleanName = MediaInspector.stripEmoji(sName).ifBlank { provLabel }

            when (pluginKey) {
                "vidrock" -> {
                    val hasBadDub = MediaInspector.hasForeignDubTag(labelStr, origIso)
                    val isProbeable = Regex("\\[\\s*(?:orion|nova|atlas|astra)\\s*\\]", RegexOption.IGNORE_CASE).containsMatchIn(cleanName)
                    when {
                        hasBadDub -> {
                            isOriginalAudio = false; wrongDefaultAudio = true; isDub = true
                            audioLang = if (origIso == "en") "foreign" else "en"
                        }
                        origIso == "en" -> {
                            isOriginalAudio = true; audioLang = "en"
                        }
                        isProbeable -> {
                            needsPmtAudioCheck = true; isOriginalAudio = true; audioLang = origIso
                        }
                        MediaInspector.matchesAudioLang(labelStr, origIso, false) && !Regex("\\benglish\\b", RegexOption.IGNORE_CASE).containsMatchIn(labelStr) -> {
                            isOriginalAudio = true; audioLang = origIso
                        }
                        else -> {
                            isOriginalAudio = false; wrongDefaultAudio = true; isDub = true
                            audioLang = "en"; cleanName = "$cleanName [EN Dub]"
                        }
                    }
                }
                "purstream" -> {
                    val slugOk = checkPurstreamSlug(streamUrl, listOf(expectedTitle) + purstreamTitles, tmdbId, isAnime, origIso)
                    if (!slugOk) continue
                    val isVf = Regex("\\b(?:vf|vff|vfq)\\b|french\\s*only", RegexOption.IGNORE_CASE).containsMatchIn(labelStr) && origIso != "fr"
                    val isEngDub = MediaInspector.ENG_DUB_RE.containsMatchIn(labelStr) && origIso != "en"
                    if (isVf || isEngDub) {
                        isOriginalAudio = false; wrongDefaultAudio = true; isDub = true
                        audioLang = if (isVf) "fr" else "en"
                    }
                }
                "reanime" -> {
                    if (!MediaInspector.isValidAnimeEpisodeStreamTitle(sTitle, expectedTitlesList) ||
                        !MediaInspector.isValidAnimeEpisodeStreamTitle(sName, expectedTitlesList)
                    ) continue
                    val isSubVo = Regex("\\[sub\\]|\\bsub\\b|\\bvo\\b|\\bvost|\\boriginal\\b", RegexOption.IGNORE_CASE).containsMatchIn(labelStr)
                    val isDubTag = (Regex("\\[dub\\]|\\bdubbed\\b|\\bvf\\b|english\\s*dub|\\ben\\s*dub", RegexOption.IGNORE_CASE).containsMatchIn(labelStr) && !isSubVo && origIso != "en") ||
                        (MediaInspector.HINDI_FIRST_RE.containsMatchIn(labelStr) && origIso != "hi")
                    if (isDubTag) {
                        isOriginalAudio = false; wrongDefaultAudio = true; isDub = true; audioLang = "en"
                    } else {
                        audioLang = origIso.ifBlank { "ja" }
                    }
                }
                "4khdhub", "moviesdrive", "uhdmovies" -> {
                    if (!MediaInspector.isValidWpPageForMedia("", labelStr, expectedTitlesList, expectedYear, mediaType, season, episode)) {
                        continue
                    }
                    val hasHindi = MediaInspector.HINDI_FIRST_RE.containsMatchIn(labelStr)
                    val hasDual = MediaInspector.DUAL_AUDIO_RE.containsMatchIn(labelStr)
                    if (MediaInspector.hasForeignDubTag(labelStr, origIso) || (hasDual && origIso != "hi")) {
                        isOriginalAudio = false; wrongDefaultAudio = true; isDub = true
                        audioLang = if (hasHindi) "hi" else "multi/dub"
                        cleanName = "$cleanName [${if (hasHindi || hasDual) "Hindi/Dual" else "Dub"}]"
                    }
                }
                "castle" -> {
                    val tag = Regex("\\[([^\\]]+)]").find(sName)?.groupValues?.get(1).orEmpty()
                    val tracksList = (0 until (castleTracks?.length() ?: 0)).mapNotNull { idx ->
                        castleTracks?.optJSONObject(idx)
                    }
                    val origKeywords = Regex("^(?:ost|vo|vost|original)$", RegexOption.IGNORE_CASE)
                    val genericTrackRe = Regex("^(?:shared|multi|unknown|auto|default)$", RegexOption.IGNORE_CASE)
                    val hasOrigTrack = tracksList.any { tr ->
                        val abbr = tr.optString("abbreviate").trim()
                        val trName = tr.optString("name").trim()
                        origKeywords.matches(abbr) ||
                            origKeywords.matches(trName) ||
                            abbr.equals(origIso, ignoreCase = true) ||
                            (abbr.isNotBlank() && MediaInspector.matchesAudioLang(abbr, origIso, true)) ||
                            (trName.isNotBlank() && MediaInspector.matchesAudioLang(trName, origIso, true))
                    }
                    val explicitNonOrigTag = tracksList.firstNotNullOfOrNull { tr ->
                        val lbl = tr.optString("abbreviate").trim().ifBlank { tr.optString("name").trim() }
                        lbl.takeIf { it.isNotBlank() && !genericTrackRe.matches(it) }
                    }
                    when {
                        tag.equals("shared", ignoreCase = true) -> {
                            when {
                                hasOrigTrack -> {
                                    isOriginalAudio = true
                                    audioLang = origIso
                                    needsPmtAudioCheck = tracksList.size > 1
                                }
                                explicitNonOrigTag != null -> {
                                    isOriginalAudio = false
                                    wrongDefaultAudio = true
                                    isDub = true
                                    audioLang = explicitNonOrigTag
                                }
                                else -> {
                                    needsPmtAudioCheck = true; isOriginalAudio = true; audioLang = origIso
                                }
                            }
                        }
                        tag.isNotBlank() -> {
                            if (origKeywords.matches(tag) || MediaInspector.matchesAudioLang(tag, origIso, true)) {
                                isOriginalAudio = true; audioLang = origIso
                            } else {
                                isOriginalAudio = false; wrongDefaultAudio = true; isDub = true; audioLang = tag
                            }
                        }
                        hasOrigTrack -> {
                            isOriginalAudio = true
                            audioLang = origIso
                            needsPmtAudioCheck = tracksList.size > 1
                        }
                        explicitNonOrigTag != null -> {
                            isOriginalAudio = false
                            wrongDefaultAudio = true
                            isDub = true
                            audioLang = explicitNonOrigTag
                        }
                        else -> {
                            needsPmtAudioCheck = true
                            isOriginalAudio = true
                            audioLang = origIso
                        }
                    }
                }
                "kurage", "anizone", "animepahe", "hianime", "allanime" -> {
                    if (!MediaInspector.isValidAnimeEpisodeStreamTitle(sTitle, expectedTitlesList) ||
                        !MediaInspector.isValidAnimeEpisodeStreamTitle(sName, expectedTitlesList)
                    ) continue
                    val isDubTag = Regex("""\[dub\]|\bdubbed\b|english\s*dub|\ben\s*dub\b""", RegexOption.IGNORE_CASE).containsMatchIn(labelStr) && origIso != "en"
                    if (isDubTag) {
                        isOriginalAudio = false; wrongDefaultAudio = true; isDub = true; audioLang = "en"
                        cleanName = "$cleanName [EN Dub]"
                    } else {
                        isOriginalAudio = true; wrongDefaultAudio = false; isDub = false; audioLang = origIso.ifBlank { "ja" }
                    }
                }
                else -> {
                    if (MediaInspector.hasForeignDubTag(labelStr, origIso)) {
                        isOriginalAudio = false; wrongDefaultAudio = true; isDub = true
                        audioLang = "dub"
                        cleanName = "$cleanName [Dub]"
                    } else {
                        isOriginalAudio = true; wrongDefaultAudio = false; isDub = false; audioLang = origIso
                    }
                }
            }

            val headersMap = mutableMapOf<String, String>()
            s.optJSONObject("headers")?.let { ho ->
                ho.keys().forEach { k -> headersMap[k] = ho.optString(k) }
            }

            s.optJSONArray("subtitles")?.let { subArr ->
                for (si in 0 until subArr.length()) {
                    val sub = subArr.optJSONObject(si) ?: continue
                    val u = normalizeMediaUrl(sub.optString("url"))
                    if (u.isBlank()) continue
                    val lang = sub.optString("language", "en")
                    val lbl = sub.optString("name", lang)
                    val sHdrs = mutableMapOf<String, String>().apply {
                        putAll(headersMap)
                        sub.optJSONObject("headers")?.let { sh -> sh.keys().forEach { k -> put(k, sh.optString(k)) } }
                    }
                    outSubs.add(
                        SubtitleTrack(
                            url = u,
                            name = lbl,
                            label = lbl,
                            lang = lang,
                            provider = provLabel,
                            sourceLabel = provLabel,
                            headers = sHdrs
                        )
                    )
                }
            }

            val fallbackQ = MediaInspector.parseQualityNum("${s.optString("_rawQuality")} $labelStr")
            val qualityStr = s.optString("quality").ifBlank { if (fallbackQ > 0) "${fallbackQ}p" else "HD" }
            val fmtHint = s.optString("format").lowercase()
            val kind = when {
                fmtHint == "m3u8" || fmtHint == "hls" || streamUrl.contains(".m3u8", true) -> "hls"
                fmtHint == "mkv" || streamUrl.contains(".mkv", true) -> "mkv"
                fmtHint == "mp4" || streamUrl.contains(".mp4", true) -> "mp4"
                pluginKey == "4khdhub" || labelStr.contains("mkv", true) -> "mkv"
                else -> "hls"
            }

            outStreams.add(
                StreamCandidate(
                    provider = provLabel,
                    name = cleanName,
                    url = streamUrl,
                    rawUrl = streamUrl,
                    kind = kind,
                    quality = qualityStr,
                    size = s.optString("size"),
                    audioLang = audioLang,
                    isOriginalAudio = isOriginalAudio,
                    wrongDefaultAudio = wrongDefaultAudio,
                    isDub = isDub,
                    needsPmtAudioCheck = needsPmtAudioCheck,
                    prefetchedMaster = if (pluginKey == "vidrock") vidrockMasterMap[streamUrl].orEmpty() else "",
                    codecWarning = if (MediaInspector.AC3_CODEC_RE.containsMatchIn(labelStr) && kind == "mkv") "mkv-ac3" else null,
                    headers = headersMap
                )
            )
        }
        return outStreams to outSubs
    }

    private fun checkPurstreamSlug(streamUrl: String, titles: List<String>, tmdbId: String, isAnime: Boolean, origIso: String): Boolean {
        if (!isAnime && origIso != "ja" && Regex("/animes?/", RegexOption.IGNORE_CASE).containsMatchIn(streamUrl)) return false
        val idMatch = Regex("/(?:tv|movies?)/(\\d+)(?:-|/|\\$)", RegexOption.IGNORE_CASE).find(streamUrl)
        if (idMatch != null && tmdbId.isNotBlank()) {
            return idMatch.groupValues[1] == tmdbId
        }
        if (!streamUrl.contains(".m3u8", true) && !streamUrl.contains(".mp4", true)) return true
        val lowUrl = streamUrl.lowercase()
        val tokens = titles.flatMap { t ->
            t.lowercase().replace(Regex("[^a-z0-9]+"), " ").split(' ').filter { it.length >= 4 }
        }.distinct()
        if (tokens.isEmpty()) return true
        return tokens.any { lowUrl.contains(it) }
    }

    private fun normalizeMediaUrl(u: String): String {
        val t = u.trim()
        return if (t.startsWith("//")) "https:$t" else t
    }

    private fun hexToBytes(hex: String): ByteArray {
        val clean = hex.trim()
        return ByteArray(clean.length / 2) { i ->
            clean.substring(i * 2, i * 2 + 2).toInt(16).toByte()
        }
    }

    private fun buildBootstrapJs(): String = """
        var global = globalThis;
        var window = globalThis;
        var self = globalThis;
        function _fmtArgs(a) {
            var out = [];
            for (var i = 0; i < a.length; i++) {
                var x = a[i];
                if (x && typeof x === 'object') {
                    try { out.push(JSON.stringify(x)); } catch(e) { out.push(String(x)); }
                } else {
                    out.push(String(x));
                }
            }
            return out.join(' ');
        }
        var console = {
            log: function(){ __bridge.log('debug', _fmtArgs(arguments)); },
            info: function(){ __bridge.log('info', _fmtArgs(arguments)); },
            warn: function(){ __bridge.log('warn', _fmtArgs(arguments)); },
            error: function(){ __bridge.log('error', _fmtArgs(arguments)); },
            debug: function(){ __bridge.log('debug', _fmtArgs(arguments)); }
        };
        if (!globalThis.crypto) globalThis.crypto = {};
        if (typeof globalThis.crypto.getRandomValues !== 'function') {
            globalThis.crypto.getRandomValues = function(arr) {
                if (!arr || !arr.byteLength) return arr;
                var hx = __bridge.randomHex(arr.byteLength);
                var view = new Uint8Array(arr.buffer, arr.byteOffset || 0, arr.byteLength);
                for (var i = 0; i < view.length; i++) {
                    view[i] = parseInt(hx.substr(i * 2, 2), 16) || 0;
                }
                return arr;
            };
        }
        function AbortController() {
            this.signal = { aborted: false };
            this.abort = function() { this.signal.aborted = true; };
        }
        function Headers(init) {
            this._h = {};
            if (init && typeof init === 'object') {
                var hSelf = this;
                if (typeof init.forEach === 'function') {
                    init.forEach(function(v, k) { hSelf.set(k, v); });
                } else {
                    Object.keys(init).forEach(function(k) { hSelf.set(k, init[k]); });
                }
            }
        }
        Headers.prototype.get = function(k) { return this._h[String(k || '').toLowerCase()] || null; };
        Headers.prototype.set = function(k, v) { this._h[String(k || '').toLowerCase()] = String(v); };
        Headers.prototype.append = function(k, v) {
            var lk = String(k || '').toLowerCase();
            this._h[lk] = this._h[lk] ? (this._h[lk] + ', ' + String(v)) : String(v);
        };
        Headers.prototype.has = function(k) { return Object.prototype.hasOwnProperty.call(this._h, String(k || '').toLowerCase()); };
        Headers.prototype.forEach = function(cb) { var h = this._h; Object.keys(h).forEach(function(k) { cb(h[k], k); }); };
        globalThis.__castleCapture = { tracks: [], detail: null };
        (function() {
            var _origParse = JSON.parse;
            function _captureDetail(obj) {
                if (!obj || typeof obj !== 'object') return;
                if (obj.episodeNumber != null || obj.episode != null) return;
                if (typeof obj.title === 'string' && obj.title.trim() && (obj.publishTime != null || obj.movieType != null || Array.isArray(obj.episodes))) {
                    if (!globalThis.__castleCapture.detail || obj.publishTime != null || Array.isArray(obj.episodes)) {
                        globalThis.__castleCapture.detail = {
                            title: String(obj.title || ''),
                            publishTime: obj.publishTime != null ? Number(obj.publishTime) : null,
                            movieType: obj.movieType != null ? Number(obj.movieType) : null
                        };
                    }
                }
            }
            function _captureTracks(obj) {
                if (!obj || typeof obj !== 'object') return false;
                _captureDetail(obj);
                if (Array.isArray(obj.tracks) && obj.tracks.length > 0) {
                    var first = obj.tracks[0];
                    if (first && (first.languageId != null || first.abbreviate || first.name)) {
                        globalThis.__castleCapture.tracks = obj.tracks;
                        return true;
                    }
                }
                return false;
            }
            JSON.parse = function() {
                var r = _origParse.apply(this, arguments);
                try {
                    if (r && typeof r === 'object') {
                        _captureDetail(r.data || r);
                        if (!_captureTracks(r) && !_captureTracks(r.data) && Array.isArray(r.episodes)) {
                            for (var ei = 0; ei < r.episodes.length; ei++) {
                                if (_captureTracks(r.episodes[ei])) break;
                            }
                        }
                    }
                } catch(e) {}
                return r;
            };
        })();
        function atob(s) { return __bridge.b64Decode(String(s || '')); }
        function btoa(s) { return __bridge.b64Encode(String(s || '')); }
        var _timerSeq = 1;
        var _cancelledTimers = {};
        function setTimeout(fn, ms) {
            var id = _timerSeq++;
            var wait = Math.max(0, Number(ms) || 0);
            Promise.resolve(__nativeDelay(id, wait)).then(function() {
                if (!_cancelledTimers[id] && typeof fn === 'function') {
                    try { fn(); } catch(e) {}
                }
                delete _cancelledTimers[id];
            }, function() {
                delete _cancelledTimers[id];
            });
            return id;
        }
        function clearTimeout(id) {
            _cancelledTimers[id] = true;
            __bridge.cancelTimer(id);
        }
        function URLSearchParams(init) {
            this._map = [];
            if (typeof init === 'string') {
                var s = init.charAt(0) === '?' ? init.slice(1) : init;
                s.split('&').forEach(function(p) {
                    if (!p) return;
                    var eq = p.indexOf('=');
                    var k = eq >= 0 ? decodeURIComponent(p.slice(0, eq).replace(/\+/g, ' ')) : decodeURIComponent(p);
                    var v = eq >= 0 ? decodeURIComponent(p.slice(eq + 1).replace(/\+/g, ' ')) : '';
                    this._map.push([k, v]);
                }, this);
            } else if (init && typeof init === 'object') {
                Object.keys(init).forEach(function(k) { this._map.push([k, String(init[k])]); }, this);
            }
        }
        URLSearchParams.prototype.append = function(k, v) { this._map.push([String(k), String(v)]); };
        URLSearchParams.prototype.set = function(k, v) {
            this._map = this._map.filter(function(p){ return p[0] !== String(k); });
            this._map.push([String(k), String(v)]);
        };
        URLSearchParams.prototype['delete'] = function(k) {
            this._map = this._map.filter(function(p){ return p[0] !== String(k); });
        };
        URLSearchParams.prototype.get = function(k) {
            for (var i = 0; i < this._map.length; i++) if (this._map[i][0] === String(k)) return this._map[i][1];
            return null;
        };
        URLSearchParams.prototype.getAll = function(k) {
            var out = [];
            for (var i = 0; i < this._map.length; i++) if (this._map[i][0] === String(k)) out.push(this._map[i][1]);
            return out;
        };
        URLSearchParams.prototype.has = function(k) { return this.get(k) !== null; };
        URLSearchParams.prototype.forEach = function(cb) { this._map.forEach(function(p){ cb(p[1], p[0]); }); };
        URLSearchParams.prototype.entries = function() { return this._map.slice()[Symbol.iterator](); };
        URLSearchParams.prototype.keys = function() { return this._map.map(function(p){ return p[0]; })[Symbol.iterator](); };
        URLSearchParams.prototype.values = function() { return this._map.map(function(p){ return p[1]; })[Symbol.iterator](); };
        if (typeof Symbol !== 'undefined' && Symbol.iterator) {
            URLSearchParams.prototype[Symbol.iterator] = URLSearchParams.prototype.entries;
        }
        URLSearchParams.prototype.toString = function() {
            return this._map.map(function(p) { return encodeURIComponent(p[0]) + '=' + encodeURIComponent(p[1]); }).join('&');
        };
        function _normPath(p) {
            var parts = String(p || '/').split('/');
            var stack = [];
            for (var i = 0; i < parts.length; i++) {
                var seg = parts[i];
                if (!seg || seg === '.') continue;
                if (seg === '..') { if (stack.length) stack.pop(); }
                else stack.push(seg);
            }
            return '/' + stack.join('/') + (p.length > 1 && p.charAt(p.length - 1) === '/' && stack.length ? '/' : '');
        }
        function URL(urlStr, baseStr) {
            var u = String(urlStr || '');
            if (baseStr && !/^[a-zA-Z]+:\/\//.test(u)) {
                var b = String(baseStr);
                if (u.indexOf('//') === 0) {
                    u = (b.match(/^[a-zA-Z]+:/) || ['https:'])[0] + u;
                } else if (u.charAt(0) === '#') {
                    u = b.replace(/#.*$/, '') + u;
                } else if (u.charAt(0) === '?') {
                    u = b.replace(/[?#].*$/, '') + u;
                } else if (u.charAt(0) === '/') {
                    u = (b.match(/^[a-zA-Z]+:\/\/[^\/]+/) || [''])[0] + u;
                } else {
                    var cleanBase = b.replace(/[?#].*$/, '');
                    u = cleanBase.replace(/[^\/]*$/, '') + u;
                }
            }
            var m = u.match(/^([a-zA-Z]+:)\/\/([^\/:?#]+)(?::(\d+))?(\/[^?#]*)?(\?[^#]*)?(#.*)?$/);
            this.protocol = m ? m[1] : 'https:';
            this.hostname = m ? m[2] : '';
            this.port = m && m[3] ? m[3] : '';
            this.host = m ? (m[3] ? m[2] + ':' + m[3] : m[2]) : '';
            this.origin = m ? (this.protocol + '//' + this.host) : '';
            this.pathname = m && m[4] ? _normPath(m[4]) : '/';
            this.search = m && m[5] ? m[5] : '';
            this.hash = m && m[6] ? m[6] : '';
            this.searchParams = new URLSearchParams(this.search);
            this.href = this.toString();
        }
        URL.prototype.toString = function() {
            var sp = this.searchParams.toString();
            return (this.origin || '') + (this.pathname || '/') + (sp ? '?' + sp : '') + (this.hash || '');
        };
        function _wrapBuf(raw) {
            var s = String(raw || '');
            return {
                _s: s,
                length: s.length,
                slice: function(start, end) { return _wrapBuf(this._s.slice(start || 0, end)); },
                subarray: function(start, end) { return _wrapBuf(this._s.slice(start || 0, end)); },
                readUInt8: function(o) { return this._s.charCodeAt(o || 0) & 0xff; },
                readInt32LE: function(o) {
                    var i = o || 0;
                    return ((this._s.charCodeAt(i) & 0xff)) |
                        ((this._s.charCodeAt(i + 1) & 0xff) << 8) |
                        ((this._s.charCodeAt(i + 2) & 0xff) << 16) |
                        ((this._s.charCodeAt(i + 3) & 0xff) << 24);
                },
                readUInt32LE: function(o) { return this.readInt32LE(o) >>> 0; },
                readInt32BE: function(o) {
                    var i = o || 0;
                    return ((this._s.charCodeAt(i) & 0xff) << 24) |
                        ((this._s.charCodeAt(i + 1) & 0xff) << 16) |
                        ((this._s.charCodeAt(i + 2) & 0xff) << 8) |
                        ((this._s.charCodeAt(i + 3) & 0xff));
                },
                readUInt32BE: function(o) { return this.readInt32BE(o) >>> 0; },
                toString: function(outEnc) {
                    if (outEnc === 'base64') return btoa(this._s);
                    if (outEnc === 'base64url') return btoa(this._s).replace(/\+/g, '-').replace(/\//g, '_').replace(/=+$/, '');
                    if (outEnc === 'hex') {
                        var hx = '';
                        for (var j = 0; j < this._s.length; j++) hx += ('0' + (this._s.charCodeAt(j) & 0xff).toString(16)).slice(-2);
                        return hx;
                    }
                    if (outEnc === 'latin1' || outEnc === 'binary') return this._s;
                    var arr = [];
                    for (var k = 0; k < this._s.length; k++) arr.push(this._s.charCodeAt(k) & 0xff);
                    return __bridge.utf8Decode(arr.join(','));
                }
            };
        }
        var Buffer = {
            alloc: function(len, fill) {
                var c = fill != null ? String.fromCharCode(Number(fill) & 0xff) : '\u0000';
                var n = Math.max(0, Number(len) || 0);
                return _wrapBuf(new Array(n + 1).join(c));
            },
            from: function(val, enc) {
                var raw = '';
                if (typeof val === 'string') {
                    var e = String(enc || 'utf8').toLowerCase();
                    if (e === 'base64' || e === 'base64url') raw = atob(val);
                    else if (e === 'hex') raw = val.replace(/../g, function(h){ return String.fromCharCode(parseInt(h,16)); });
                    else if (e === 'latin1' || e === 'binary') raw = val;
                    else {
                        var csv = __bridge.utf8Encode(val);
                        if (csv) {
                            var parts = csv.split(',');
                            for (var p = 0; p < parts.length; p++) raw += String.fromCharCode(parseInt(parts[p], 10) & 0xff);
                        }
                    }
                } else if (val && typeof val._s === 'string') {
                    raw = val._s;
                } else if (val && val instanceof ArrayBuffer) {
                    var u8 = new Uint8Array(val);
                    for (var a = 0; a < u8.length; a++) raw += String.fromCharCode(u8[a] & 0xff);
                } else if (val && val.length != null) {
                    for (var i = 0; i < val.length; i++) raw += String.fromCharCode(val[i] & 0xff);
                }
                return _wrapBuf(raw);
            },
            concat: function(list, totalLen) {
                var out = '';
                for (var i = 0; i < (list ? list.length : 0); i++) {
                    var it = list[i];
                    out += (it && typeof it._s === 'string') ? it._s : Buffer.from(it)._s;
                }
                if (typeof totalLen === 'number' && totalLen >= 0) out = out.slice(0, totalLen);
                return _wrapBuf(out);
            },
            isBuffer: function(v) { return !!(v && typeof v._s === 'string' && typeof v.toString === 'function'); }
        };
        function TextEncoder() {}
        TextEncoder.prototype.encode = function(s) {
            var csv = __bridge.utf8Encode(String(s || ''));
            if (!csv) return new Uint8Array(0);
            var nums = csv.split(',').map(function(n){ return parseInt(n, 10) || 0; });
            return new Uint8Array(nums);
        };
        function TextDecoder() {}
        TextDecoder.prototype.decode = function(a) {
            if (!a) return '';
            var u8 = (a instanceof ArrayBuffer) ? new Uint8Array(a) : a;
            var out = [];
            for (var i = 0; i < u8.length; i++) out.push(u8[i] & 0xff);
            return __bridge.utf8Decode(out.join(','));
        };
        async function fetch(url, init) {
            var u = typeof url === 'string' ? url : (url && (url.href || url.url)) || '';
            var opts = init || {};
            if (opts.signal && opts.signal.aborted) {
                var abErr = new Error('The operation was aborted');
                abErr.name = 'AbortError';
                throw abErr;
            }
            var hdrs = {};
            if (opts.headers) {
                if (typeof opts.headers.forEach === 'function') {
                    opts.headers.forEach(function(v, k) { hdrs[k] = String(v); });
                } else {
                    Object.keys(opts.headers).forEach(function(k) { hdrs[k] = String(opts.headers[k]); });
                }
            }
            var wantBytes = opts.skipSizeCheck ? '1' : '0';
            var rawJson = await __nativeFetch(u, opts.method || 'GET', JSON.stringify(hdrs), opts.body != null ? String(opts.body) : '', opts.timeoutMs || 8000, wantBytes);
            if (opts.signal && opts.signal.aborted) {
                var abErr2 = new Error('The operation was aborted');
                abErr2.name = 'AbortError';
                throw abErr2;
            }
            var res = JSON.parse(rawJson);
            if (res.networkError) {
                throw new Error(res.error || 'Network request failed');
            }
            return {
                ok: !!res.ok,
                status: res.status || 500,
                statusText: String(res.status || 500),
                url: res.url || u,
                headers: {
                    get: function(name) { return (res.headers || {})[String(name || '').toLowerCase()] || null; },
                    forEach: function(cb) { Object.keys(res.headers || {}).forEach(function(k){ cb(res.headers[k], k); }); }
                },
                text: async function() { return res.body || ''; },
                json: async function() { return JSON.parse(res.body || 'null'); },
                arrayBuffer: async function() {
                    if (res.bytesB64) {
                        var bStr = atob(String(res.bytesB64).replace(/[\s\r\n]+/g, ''));
                        var u8 = new Uint8Array(bStr.length);
                        for (var i = 0; i < bStr.length; i++) u8[i] = bStr.charCodeAt(i) & 0xff;
                        return u8.buffer;
                    }
                    var tStr = String(res.body || '');
                    var u8t = new Uint8Array(tStr.length);
                    for (var j = 0; j < tStr.length; j++) u8t[j] = tStr.charCodeAt(j) & 0xff;
                    return u8t.buffer;
                }
            };
        }
        var __cheerio = {
            load: function(html) {
                var src = String(html || '');
                function wrap(items) {
                    var api = {
                        length: items.length,
                        each: function(fn) {
                            for (var i = 0; i < items.length; i++) fn.call(items[i], i, items[i]);
                            return api;
                        },
                        map: function(fn) {
                            var mapped = [];
                            for (var i = 0; i < items.length; i++) {
                                var r = fn.call(items[i], i, items[i]);
                                if (r != null) mapped.push(r);
                            }
                            var res = wrap(mapped);
                            res.get = function(idx) { return typeof idx === 'number' ? mapped[idx] : mapped.slice(); };
                            return res;
                        },
                        get: function(idx) {
                            if (typeof idx !== 'number') return items.slice();
                            var n = idx < 0 ? items.length + idx : idx;
                            return items[n];
                        },
                        toArray: function() { return items.slice(); },
                        filter: function(fnOrSel) {
                            if (typeof fnOrSel === 'function') {
                                var keep = [];
                                for (var i = 0; i < items.length; i++) {
                                    if (fnOrSel.call(items[i], i, items[i])) keep.push(items[i]);
                                }
                                return wrap(keep);
                            }
                            var selKeep = [];
                            var selStr = String(fnOrSel || '');
                            for (var j = 0; j < items.length; j++) {
                                var snippet = items[j].outerHtml || ('<div>' + (items[j].html || '') + '</div>');
                                if (__bridge.jsoupMatches(snippet, selStr) === '1') selKeep.push(items[j]);
                            }
                            return wrap(selKeep);
                        },
                        text: function() {
                            return items.map(function(x){ return typeof x === 'string' ? x : (x.text || ''); }).join('');
                        },
                        html: function() { return items[0] ? (items[0].html || '') : ''; },
                        attr: function(k) {
                            if (!items[0]) return undefined;
                            var a = items[0].attrs || items[0].attribs;
                            return a && a[k] !== undefined ? a[k] : undefined;
                        },
                        first: function() { return wrap(items.length ? [items[0]] : []); },
                        last: function() { return wrap(items.length ? [items[items.length - 1]] : []); },
                        eq: function(i) {
                            var idx = i < 0 ? items.length + i : i;
                            return wrap(items[idx] ? [items[idx]] : []);
                        },
                        children: function(subSel) {
                            var out = [];
                            var s = String(subSel || '');
                            items.forEach(function(x) {
                                var outer = x.outerHtml || ('<div>' + (x.html || '') + '</div>');
                                var kids = JSON.parse(__bridge.jsoupChildren(outer, s));
                                out = out.concat(kids);
                            });
                            return wrap(out);
                        },
                        find: function(subSel) {
                            var out = [];
                            items.forEach(function(x) {
                                var inner = x.html || x.outerHtml || '';
                                var found = JSON.parse(__bridge.jsoupQuery(inner, String(subSel || '')));
                                out = out.concat(found);
                            });
                            return wrap(out);
                        }
                    };
                    for (var i = 0; i < items.length; i++) api[i] = items[i];
                    return api;
                }
                return function(sel, ctx) {
                    if (typeof sel === 'object' && sel) {
                        if (Array.isArray(sel)) return wrap(sel);
                        if (sel.attrs !== undefined || sel.attribs !== undefined || sel.html !== undefined || sel.text !== undefined) return wrap([sel]);
                        if (typeof sel.get === 'function') return sel;
                        return wrap([]);
                    }
                    var scopeHtml = src;
                    if (ctx) {
                        if (typeof ctx === 'string') scopeHtml = ctx;
                        else if (ctx.outerHtml || ctx.html) scopeHtml = String(ctx.outerHtml || ctx.html || '');
                        else if (typeof ctx.html === 'function') scopeHtml = String(ctx.html() || '');
                    }
                    var found = JSON.parse(__bridge.jsoupQuery(scopeHtml, String(sel || '')));
                    return wrap(found);
                };
            }
        };
        function _toRawStr(d, inEnc) {
            if (d == null) return '';
            if (Buffer.isBuffer(d)) return d._s;
            if (d instanceof ArrayBuffer || (d.buffer && typeof d.byteLength === 'number')) return Buffer.from(d)._s;
            return Buffer.from(String(d), inEnc || 'utf8')._s;
        }
        var __nodeCrypto = {
            createHash: function(alg) {
                var rawBuf = '';
                return {
                    update: function(d, inEnc) { rawBuf += _toRawStr(d, inEnc); return this; },
                    digest: function(enc) { return __bridge.hash(alg, btoa(rawBuf), enc || 'hex'); }
                };
            },
            createHmac: function(alg, key) {
                var rawBuf = '';
                var rawKey = _toRawStr(key, 'utf8');
                return {
                    update: function(d, inEnc) { rawBuf += _toRawStr(d, inEnc); return this; },
                    digest: function(enc) { return __bridge.hmac(alg, btoa(rawKey), btoa(rawBuf), enc || 'hex'); }
                };
            },
            createDecipheriv: function(alg, key, iv) {
                var buf = '';
                var inFmt = '';
                var keyIsBuf = Buffer.isBuffer(key) || (key && key.byteLength != null);
                var ivIsBuf = Buffer.isBuffer(iv) || (iv && iv.byteLength != null);
                var rawKey = _toRawStr(key, 'utf8');
                var rawIv = iv != null ? _toRawStr(iv, 'utf8') : '';
                return {
                    update: function(d, inEnc) {
                        if (inEnc && !inFmt) inFmt = String(inEnc).toLowerCase();
                        buf += Buffer.isBuffer(d) ? d.toString(inFmt || 'base64') : String(d || '');
                        return '';
                    },
                    final: function() {
                        return __bridge.aesDecrypt(alg, buf, inFmt || 'base64', btoa(rawKey), keyIsBuf ? '1' : '0', btoa(rawIv), ivIsBuf ? '1' : '0');
                    }
                };
            },
            randomBytes: function(n) { return Buffer.from(__bridge.randomHex(n), 'hex'); }
        };
        function __require(name) {
            if (name === 'crypto-js') return globalThis.CryptoJS;
            if (name === 'cheerio' || name === 'cheerio-without-node-native') {
                return { load: __cheerio.load, default: __cheerio };
            }
            if (name === 'crypto' || name === 'node:crypto') return __nodeCrypto;
            return {};
        }
    """.trimIndent()
}
