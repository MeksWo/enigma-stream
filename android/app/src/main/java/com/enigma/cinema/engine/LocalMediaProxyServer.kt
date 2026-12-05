package com.enigma.cinema.engine

import com.enigma.cinema.EnigmaApp
import com.enigma.cinema.core.network.EnigmaHttpClient
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.ByteArrayOutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.URI
import java.net.URLDecoder
import java.net.URLEncoder
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

data class RegisteredProxyHeaders(
    val headers: Map<String, String> = emptyMap(),
    val forceHls: Boolean = false,
    val origLang: String = "",
    val tsPid: Int? = null,
    val dropPids: Set<Int> = emptySet(),
    val isP2P: Boolean = false,
    val magnet: String = "",
    val infoHash: String = "",
    val fileIdx: Int? = null,
    val episodeNum: Int? = null,
    val title: String = "",
    val createdAtMs: Long = System.currentTimeMillis()
)

/**
 * Embedded HTTP/1.1 Loopback Proxy Server (`127.0.0.1`) consumed by Media3 ExoPlayer:
 * - `/proxy?hid=...&url=...&seg=0|1`:
 *   1. Injects protected `Referer` / `Origin` / `User-Agent` headers using DoH DNS bypass (`EnigmaHttpClient`).
 *   2. Rewrites master & media `#EXTM3U` HLS playlists to keep every segment & key routed through localhost DoH proxy.
 *   3. Strips fake image decoy headers before MPEG-TS sync bytes (`findDecoyTsOffset` / `stripDecoyTsPrefix`).
 *   4. Nulls out unwanted in-band audio PIDs (`filterMpegTsAudioPids`) when multi-audio TS is selected without `#EXT-X-MEDIA`.
 * - `/torrent?hid=...`:
 *   Serves HTTP `200` / `206 Partial Content` byte ranges directly from `TorrentEngine` (`libtorrent4j`) for seamless scrubbing!
 */
class LocalMediaProxyServer(
    private val http: EnigmaHttpClient,
    private val torrentEngine: TorrentEngine
) {
    private val ceh = CoroutineExceptionHandler { _, _ -> }
    private var scope = CoroutineScope(SupervisorJob() + Dispatchers.IO + ceh)
    private val registry = ConcurrentHashMap<String, RegisteredProxyHeaders>()
    private val rawPlaylistCache = ConcurrentHashMap<String, Pair<Long, String>>()
    private val segmentClient: OkHttpClient by lazy {
        http.okHttpClient.newBuilder()
            .connectTimeout(12_000L, TimeUnit.MILLISECONDS)
            .readTimeout(35_000L, TimeUnit.MILLISECONDS)
            .build()
    }
    private var serverSocket: ServerSocket? = null
    @Volatile
    var port: Int = 0
        private set

    @Volatile
    internal var allowLoopbackUpstreamForTest: Boolean = false

    @Synchronized
    fun start() {
        if (serverSocket?.isClosed == false && port > 0) return
        if (!scope.isActive) {
            scope = CoroutineScope(SupervisorJob() + Dispatchers.IO + ceh)
        }
        runCatching {
            val ss = ServerSocket(0, 64, InetAddress.getByName("127.0.0.1"))
            serverSocket = ss
            port = ss.localPort
            scope.launch {
                while (!ss.isClosed) {
                    val client = runCatching { ss.accept() }.getOrNull() ?: break
                    launch {
                        try {
                            handleSocket(client)
                        } catch (_: Throwable) {
                            runCatching { client.close() }
                        }
                    }
                }
            }
        }
    }

    private fun pruneRegistryIfNeeded() {
        if (registry.size <= 160) return
        val excess = registry.size - 120
        registry.entries
            .sortedBy { it.value.createdAtMs }
            .take(excess)
            .forEach { registry.remove(it.key) }
    }

    fun registerHttpProxy(
        targetUrl: String,
        headers: Map<String, String>,
        forceHls: Boolean,
        origLang: String,
        tsPid: Int? = null,
        dropPids: Set<Int> = emptySet()
    ): String {
        start()
        val id = UUID.randomUUID().toString().replace("-", "").take(16)
        pruneRegistryIfNeeded()
        registry[id] = RegisteredProxyHeaders(
            headers = headers,
            forceHls = forceHls,
            origLang = origLang,
            tsPid = tsPid,
            dropPids = dropPids
        )
        return "http://127.0.0.1:$port/proxy?hid=$id&url=${enc(targetUrl)}&seg=0"
    }

    fun warmTorrentSession() {
        torrentEngine.warmSession()
    }

    fun registerTorrentProxy(
        magnet: String,
        infoHash: String,
        fileIdx: Int?,
        episodeNum: Int?,
        title: String
    ): String {
        start()
        val id = UUID.randomUUID().toString().replace("-", "").take(16)
        pruneRegistryIfNeeded()
        registry[id] = RegisteredProxyHeaders(
            isP2P = true,
            magnet = magnet,
            infoHash = infoHash,
            fileIdx = fileIdx,
            episodeNum = episodeNum,
            title = title
        )
        return "http://127.0.0.1:$port/torrent?hid=$id"
    }

    fun clearCache() {
        rawPlaylistCache.clear()
        registry.clear()
    }

    fun stop() {
        runCatching { serverSocket?.close() }
        scope.cancel()
    }

    private fun handleSocket(socket: Socket) {
        socket.soTimeout = 75_000
        socket.use { sock ->
            val inp = BufferedInputStream(sock.getInputStream())
            val out = BufferedOutputStream(sock.getOutputStream())
            val reqLine = readLineAscii(inp) ?: return
            val parts = reqLine.split(' ')
            if (parts.size < 2) return
            val method = parts[0].uppercase()
            val fullTarget = parts[1]

            val reqHeaders = HashMap<String, String>()
            while (true) {
                val line = readLineAscii(inp) ?: break
                if (line.isEmpty()) break
                val colon = line.indexOf(':')
                if (colon > 0) {
                    reqHeaders[line.substring(0, colon).trim().lowercase()] = line.substring(colon + 1).trim()
                }
            }

            if (fullTarget.startsWith("/torrent")) {
                handleTorrentRequest(fullTarget, method, reqHeaders, out) { sock.isClosed }
            } else if (fullTarget.startsWith("/proxy")) {
                handleHttpProxyRequest(fullTarget, method, reqHeaders, out)
            } else {
                writeSimpleResponse(out, 404, "text/plain", ByteArray(0))
            }
        }
    }

    private fun handleTorrentRequest(
        target: String,
        method: String,
        reqHeaders: Map<String, String>,
        out: BufferedOutputStream,
        isClosed: () -> Boolean = { false }
    ) {
        val qs = parseQuery(target)
        val hid = qs["hid"].orEmpty()
        val reg = registry[hid] ?: run {
            writeSimpleResponse(out, 404, "text/plain", ByteArray(0))
            return
        }

        val active = runBlocking {
            torrentEngine.prepareStream(
                magnet = reg.magnet,
                infoHashHex = reg.infoHash,
                requestedIdx = reg.fileIdx,
                episodeNum = reg.episodeNum,
                titleLabel = reg.title
            )
        } ?: run {
            writeSimpleResponse(out, 504, "text/plain", ByteArray(0))
            return
        }

        val totalSize = active.fileSize
        val ext = active.diskFile.name.substringAfterLast('.', "mp4").lowercase()
        val mime = when (ext) {
            "mkv" -> "video/x-matroska"
            "webm" -> "video/webm"
            "avi" -> "video/x-msvideo"
            else -> "video/mp4"
        }

        val rangeHdr = reqHeaders["range"]
        var start = 0L
        var end = totalSize - 1
        var isRange = false
        if (rangeHdr != null && rangeHdr.startsWith("bytes=", true)) {
            isRange = true
            val parsed = parseByteRange(rangeHdr, totalSize)
            if (parsed == null) {
                val h = "HTTP/1.1 416 Range Not Satisfiable\r\nContent-Range: bytes */$totalSize\r\nConnection: close\r\n\r\n"
                out.write(h.toByteArray(Charsets.US_ASCII))
                out.flush()
                return
            }
            start = parsed.first
            end = parsed.second
        }
        if (totalSize <= 0L || start >= totalSize || start > end) {
            val h = "HTTP/1.1 416 Range Not Satisfiable\r\nContent-Range: bytes */$totalSize\r\nConnection: close\r\n\r\n"
            out.write(h.toByteArray(Charsets.US_ASCII))
            out.flush()
            return
        }

        val contentLen = end - start + 1
        val initialChunkSz = 128 * 1024
        val chunkSz = 256 * 1024
        val firstBytes = if (method == "HEAD") {
            null
        } else {
            // Buffer first 128 KB before committing Content-Length so ExoPlayer gets headers fast and timeouts stay clean 503.
            val firstNeed = minOf(initialChunkSz.toLong(), contentLen).toInt()
            val b = runBlocking { torrentEngine.readRange(active, start, firstNeed, 42_000L, isClosed) }
            if (b == null || b.isEmpty()) {
                val errHdr = "HTTP/1.1 503 Service Unavailable\r\nRetry-After: 1\r\nContent-Length: 0\r\nAccess-Control-Allow-Origin: *\r\nConnection: close\r\n\r\n"
                out.write(errHdr.toByteArray(Charsets.US_ASCII))
                out.flush()
                return
            }
            b
        }

        val headerStr = buildString {
            append(if (isRange) "HTTP/1.1 206 Partial Content\r\n" else "HTTP/1.1 200 OK\r\n")
            append("Content-Type: $mime\r\n")
            append("Accept-Ranges: bytes\r\n")
            append("Content-Length: $contentLen\r\n")
            if (isRange) append("Content-Range: bytes $start-$end/$totalSize\r\n")
            append("Connection: close\r\n\r\n")
        }
        out.write(headerStr.toByteArray(Charsets.US_ASCII))
        if (firstBytes == null) {
            out.flush()
            return
        }
        out.write(firstBytes)
        out.flush()

        // Stream remaining 256 KB sequential chunks for responsive ExoPlayer buffering
        var cursor = start + firstBytes.size
        while (cursor <= end && !isClosed()) {
            val need = minOf(chunkSz.toLong(), end - cursor + 1).toInt()
            val bytes = runBlocking { torrentEngine.readRange(active, cursor, need, 24_000L, isClosed) } ?: break
            if (bytes.isEmpty()) break
            if (runCatching { out.write(bytes); out.flush() }.isFailure) break
            cursor += bytes.size
        }
    }

    private fun handleHttpProxyRequest(
        target: String,
        method: String,
        reqHeaders: Map<String, String>,
        out: BufferedOutputStream
    ) {
        val qs = parseQuery(target)
        val hid = qs["hid"].orEmpty()
        val url = qs["url"].orEmpty()
        val isSeg = qs["seg"] == "1"
        val reg = registry[hid]
        if (url.isBlank() || reg == null || !isAllowedProxyTargetUrl(url)) {
            writeSimpleResponse(out, if (reg == null) 403 else 400, "text/plain", ByteArray(0))
            return
        }
        val fwdHeaders = LinkedHashMap<String, String>(reg.headers)
        reqHeaders["range"]?.let { fwdHeaders["Range"] = it }
        reqHeaders["if-range"]?.let { fwdHeaders["If-Range"] = it }

        val needsPidFilter = reg.tsPid != null || reg.dropPids.isNotEmpty()
        if (!(isSeg && needsPidFilter)) {
            val streamHandled = runCatching {
                streamUpstreamMediaOrPlaylist(url, method, fwdHeaders, reg, hid, out, isSeg)
            }.getOrDefault(false)
            if (streamHandled) return
        }

        val maxReqBytes = if (isSeg) 32 * 1024 * 1024 else 4 * 1024 * 1024
        val resp = runBlocking {
            runCatching {
                http.smartRequest(
                    url = url,
                    method = method,
                    headers = fwdHeaders,
                    timeoutMs = 15_000L,
                    maxBytes = maxReqBytes,
                    maxTries = 2
                )
            }.getOrNull()
        } ?: run {
            EnigmaApp.logDiagnostic("Proxy", "Upstream fetch failed (502): ${url.take(100)}")
            writeSimpleResponse(out, 502, "text/plain", ByteArray(0))
            return
        }

        val status = resp.status
        val ct = resp.headers["content-type"].orEmpty().lowercase()
        val body = resp.body
        if (status >= 400) {
            writeSimpleResponse(out, status, resp.headers["content-type"] ?: "text/plain", if (method == "HEAD") ByteArray(0) else body)
            return
        }

        val trimBodyStart = if (!isSeg && body.size <= 600_000) {
            body.toString(Charsets.UTF_8).trimStart('\uFEFF', ' ', '\t', '\r', '\n')
        } else ""
        val looksLikePlaylist = !isSeg && (
            reg.forceHls ||
                url.contains(".m3u8", true) ||
                ct.contains("mpegurl") ||
                (body.size in 10..600_000 && trimBodyStart.startsWith("#EXTM3U"))
            )

        if (looksLikePlaylist && trimBodyStart.startsWith("#EXTM3U")) {
            val text = body.toString(Charsets.UTF_8).trimStart('\uFEFF')
            val rewritten = MediaInspector.rewriteHlsPlaylist(text, resp.url, origLang = reg.origLang) { absUrl, segFlag ->
                "http://127.0.0.1:$port/proxy?hid=$hid&url=${enc(absUrl)}&seg=${if (segFlag) "1" else "0"}"
            }
            val outBytes = rewritten.toByteArray(Charsets.UTF_8)
            writeSimpleResponse(out, 200, "application/vnd.apple.mpegurl; charset=utf-8", outBytes)
            return
        }

        var finalBytes = body
        var strippedDecoy = false
        if (isSeg && finalBytes.size > 376) {
            val (stripped, wasDecoy) = MediaInspector.stripDecoyTsPrefix(finalBytes)
            finalBytes = stripped
            strippedDecoy = wasDecoy
            if (needsPidFilter) {
                finalBytes = MediaInspector.filterMpegTsAudioPids(finalBytes, reg.tsPid ?: -1, reg.dropPids)
            }
        }

        val contentType = resp.headers["content-type"] ?: if (isSeg) "video/mp2t" else "application/octet-stream"
        val hdrStr = buildString {
            append("HTTP/1.1 $status ${httpReason(status)}\r\n")
            append("Content-Type: $contentType\r\n")
            append("Content-Length: ${finalBytes.size}\r\n")
            if (!strippedDecoy) resp.headers["content-range"]?.let { append("Content-Range: $it\r\n") }
            resp.headers["accept-ranges"]?.let { append("Accept-Ranges: $it\r\n") }
            append("Access-Control-Allow-Origin: *\r\n")
            append("Connection: close\r\n\r\n")
        }
        out.write(hdrStr.toByteArray(Charsets.US_ASCII))
        if (method != "HEAD") out.write(finalBytes)
        out.flush()
    }

    private fun streamUpstreamMediaOrPlaylist(
        url: String,
        method: String,
        fwdHeaders: Map<String, String>,
        reg: RegisteredProxyHeaders,
        hid: String,
        out: BufferedOutputStream,
        isSeg: Boolean
    ): Boolean {
        val client = segmentClient

        val cleaned = linkedMapOf<String, String>()
        val seenKeys = linkedMapOf<String, String>()
        cleaned["User-Agent"] = EnigmaHttpClient.DEFAULT_UA
        seenKeys["user-agent"] = "User-Agent"
        fwdHeaders.forEach { (k, v) ->
            val low = k.trim().lowercase()
            if (low.isNotEmpty() && v.isNotBlank() && low !in setOf("host", "content-length", "accept-encoding")) {
                seenKeys.remove(low)?.let { cleaned.remove(it) }
                seenKeys[low] = k.trim()
                cleaned[k.trim()] = v
            }
        }

        fun buildRequest(forceClose: Boolean): Request {
            val b = Request.Builder().url(url)
            cleaned.forEach { (k, v) -> runCatching { b.header(k, v) } }
            if (forceClose) b.header("Connection", "close")
            if (method == "HEAD") b.head() else b.get()
            return b.build()
        }

        val resp = try {
            client.newCall(buildRequest(forceClose = false)).execute()
        } catch (_: java.io.IOException) {
            client.newCall(buildRequest(forceClose = true)).execute()
        }

        var responseCommitted = false
        try {
            resp.use { r ->
                val ct = r.header("content-type").orEmpty()
                val ctLower = ct.lowercase()
                val clHeader = r.header("content-length")?.toLongOrNull() ?: -1L
                val contentRange = r.header("content-range")
                val acceptRanges = r.header("accept-ranges")
                val resolvedUrl = r.request.url.toString()

                if (method == "HEAD") {
                    val hdrStr = buildString {
                        append("HTTP/1.1 ${r.code} ${r.message.ifBlank { "OK" }}\r\n")
                        append("Content-Type: ${ct.ifBlank { if (isSeg) "video/mp2t" else "application/octet-stream" }}\r\n")
                        if (clHeader >= 0) append("Content-Length: $clHeader\r\n")
                        contentRange?.let { append("Content-Range: $it\r\n") }
                        acceptRanges?.let { append("Accept-Ranges: $it\r\n") }
                        append("Access-Control-Allow-Origin: *\r\n")
                        append("Connection: close\r\n\r\n")
                    }
                    responseCommitted = true
                    out.write(hdrStr.toByteArray(Charsets.US_ASCII))
                    out.flush()
                    return true
                }

                val stream = r.body?.byteStream() ?: run {
                    responseCommitted = true
                    writeSimpleResponse(out, r.code, ct.ifBlank { "text/plain" }, ByteArray(0))
                    return true
                }

                if (!isSeg) {
                    if (r.code >= 400) {
                        val errBytes = readBoundedBytes(stream, 256 * 1024)
                        responseCommitted = true
                        writeSimpleResponse(out, r.code, ct.ifBlank { "text/plain" }, errBytes)
                        return true
                    }

                    val headerSuggestsPlaylist = reg.forceHls ||
                        url.contains(".m3u8", true) ||
                        resolvedUrl.contains(".m3u8", true) ||
                        ctLower.contains("mpegurl")

                    val firstChunk = ByteArray(32 * 1024)
                    val firstRead = stream.read(firstChunk)
                    val sniffPrefix = if (firstRead > 0) String(firstChunk, 0, minOf(firstRead, 64), Charsets.UTF_8).trimStart() else ""
                    if (firstRead > 0 && (headerSuggestsPlaylist || clHeader < 0 || clHeader <= 600_000L) && sniffPrefix.startsWith("#EXTM3U")) {
                        val rest = ByteArrayOutputStream()
                        rest.write(firstChunk, 0, firstRead)
                        rest.write(readBoundedBytes(stream, 4 * 1024 * 1024 - firstRead))
                        val text = rest.toByteArray().toString(Charsets.UTF_8)
                        val rewritten = MediaInspector.rewriteHlsPlaylist(text, resolvedUrl, origLang = reg.origLang) { absUrl, segFlag ->
                            "http://127.0.0.1:$port/proxy?hid=$hid&url=${enc(absUrl)}&seg=${if (segFlag) "1" else "0"}"
                        }
                        responseCommitted = true
                        writeSimpleResponse(out, 200, "application/vnd.apple.mpegurl; charset=utf-8", rewritten.toByteArray(Charsets.UTF_8))
                        return true
                    }

                    responseCommitted = true
                    writeStreamResponse(
                        out = out,
                        status = r.code,
                        message = r.message,
                        contentType = ct.ifBlank { "application/octet-stream" },
                        contentLength = clHeader,
                        contentRange = contentRange,
                        acceptRanges = acceptRanges,
                        prefix = firstChunk,
                        prefixOffset = 0,
                        prefixLen = maxOf(0, firstRead),
                        remaining = stream
                    )
                    return true
                }

                // Stream HLS media segment in 32 KB chunks without buffering up to 24 MB on the Dalvik heap;
                // read only the initial <= 2 KB prefix to strip decoy image headers if present.
                val headBuf = ByteArray(2048)
                var headRead = 0
                while (headRead < headBuf.size) {
                    val n = stream.read(headBuf, headRead, headBuf.size - headRead)
                    if (n <= 0) break
                    headRead += n
                }
                val decoySkip = if (headRead > 0) MediaInspector.findDecoyTsOffset(headBuf, headRead) else 0
                val adjustedLength = if (clHeader >= decoySkip) clHeader - decoySkip else -1L
                val safeRange = if (decoySkip == 0) contentRange else null
                val defaultSegMime = if (ctLower.isNotBlank() && !ctLower.startsWith("image/")) ct else "video/mp2t"
                responseCommitted = true
                writeStreamResponse(
                    out = out,
                    status = r.code,
                    message = r.message,
                    contentType = defaultSegMime,
                    contentLength = adjustedLength,
                    contentRange = safeRange,
                    acceptRanges = acceptRanges,
                    prefix = headBuf,
                    prefixOffset = decoySkip,
                    prefixLen = (headRead - decoySkip).coerceAtLeast(0),
                    remaining = stream
                )
                return true
            }
        } catch (t: Throwable) {
            if (responseCommitted) return true
            throw t
        }
    }

    private fun readBoundedBytes(stream: java.io.InputStream, maxBytes: Int): ByteArray {
        val baos = ByteArrayOutputStream()
        val buf = ByteArray(16 * 1024)
        var total = 0
        while (total < maxBytes) {
            val n = stream.read(buf, 0, minOf(buf.size, maxBytes - total))
            if (n <= 0) break
            baos.write(buf, 0, n)
            total += n
        }
        return baos.toByteArray()
    }

    private fun writeStreamResponse(
        out: BufferedOutputStream,
        status: Int,
        message: String,
        contentType: String,
        contentLength: Long,
        contentRange: String?,
        acceptRanges: String?,
        prefix: ByteArray,
        prefixOffset: Int,
        prefixLen: Int,
        remaining: java.io.InputStream?
    ) {
        val hdrStr = buildString {
            append("HTTP/1.1 $status ${message.ifBlank { "OK" }}\r\n")
            append("Content-Type: $contentType\r\n")
            if (contentLength >= 0) append("Content-Length: $contentLength\r\n")
            contentRange?.let { append("Content-Range: $it\r\n") }
            acceptRanges?.let { append("Accept-Ranges: $it\r\n") }
            append("Access-Control-Allow-Origin: *\r\n")
            append("Connection: close\r\n\r\n")
        }
        out.write(hdrStr.toByteArray(Charsets.US_ASCII))
        if (prefixLen > 0) out.write(prefix, prefixOffset, prefixLen)
        if (remaining != null) {
            val buf = ByteArray(32 * 1024)
            while (true) {
                val n = remaining.read(buf)
                if (n <= 0) break
                out.write(buf, 0, n)
            }
        }
        out.flush()
    }

    private fun writeSimpleResponse(out: BufferedOutputStream, code: Int, contentType: String, body: ByteArray) {
        val hdr = "HTTP/1.1 $code ${httpReason(code)}\r\nContent-Type: $contentType\r\nContent-Length: ${body.size}\r\nAccess-Control-Allow-Origin: *\r\nConnection: close\r\n\r\n"
        out.write(hdr.toByteArray(Charsets.US_ASCII))
        if (body.isNotEmpty()) out.write(body)
        out.flush()
    }

    internal fun parseByteRange(rangeHeader: String, totalSize: Long): Pair<Long, Long>? {
        if (totalSize <= 0L || !rangeHeader.startsWith("bytes=", ignoreCase = true)) return null
        val raw = rangeHeader.substring(6).substringBefore(',').trim()
        val dash = raw.indexOf('-')
        if (dash < 0) return null
        val startPart = raw.substring(0, dash).trim()
        val endPart = raw.substring(dash + 1).trim()
        return if (startPart.isEmpty()) {
            val suffix = endPart.toLongOrNull() ?: return null
            if (suffix <= 0L) return null
            val start = (totalSize - suffix).coerceAtLeast(0L)
            start to (totalSize - 1)
        } else {
            val start = startPart.toLongOrNull() ?: return null
            val end = if (endPart.isEmpty()) totalSize - 1 else (endPart.toLongOrNull() ?: return null)
            val clampedEnd = minOf(end, totalSize - 1)
            if (start < 0L || start >= totalSize || start > clampedEnd) null else start to clampedEnd
        }
    }

    internal fun isAllowedProxyTargetUrl(url: String): Boolean {
        val u = runCatching { URI(url) }.getOrNull() ?: return false
        val scheme = u.scheme?.lowercase() ?: return false
        if (scheme != "http" && scheme != "https") return false
        val rawHost = u.host?.lowercase()?.trim()?.removeSurrounding("[", "]") ?: return false
        if (rawHost.isBlank() || rawHost == "0.0.0.0" || rawHost == "::" || rawHost.endsWith(".local") || rawHost.endsWith(".internal") || rawHost.endsWith(".localhost")) {
            return false
        }
        val isLoopback = rawHost == "localhost" || rawHost == "::1" || rawHost.startsWith("127.") ||
            rawHost.startsWith("::ffff:127.") || rawHost.startsWith("::ffff:7f00:")
        if (isLoopback) return allowLoopbackUpstreamForTest
        val v4Part = rawHost.removePrefix("::ffff:")
        if (Regex("^\\d+\\.\\d+\\.\\d+\\.\\d+$").matches(v4Part)) {
            val parts = v4Part.split('.').mapNotNull { it.toIntOrNull() }
            if (parts.size == 4) {
                val (a, b) = parts[0] to parts[1]
                if (a == 0 || a == 10 || a == 127) return false
                if (a == 169 && b == 254) return false
                if (a == 172 && b in 16..31) return false
                if (a == 192 && b == 168) return false
                if (a == 100 && b in 64..127) return false
            }
        }
        if (rawHost.contains(':') && (rawHost.startsWith("::") || rawHost.startsWith("fe8") || rawHost.startsWith("fe9") || rawHost.startsWith("fea") || rawHost.startsWith("feb") || rawHost.startsWith("fc") || rawHost.startsWith("fd") || rawHost.startsWith("ff"))) {
            return false
        }
        return true
    }

    private fun httpReason(code: Int): String = when (code) {
        200 -> "OK"
        206 -> "Partial Content"
        400 -> "Bad Request"
        403 -> "Forbidden"
        404 -> "Not Found"
        416 -> "Range Not Satisfiable"
        502 -> "Bad Gateway"
        503 -> "Service Unavailable"
        504 -> "Gateway Timeout"
        else -> "Status"
    }

    private fun readLineAscii(inp: BufferedInputStream): String? {
        val sb = StringBuilder()
        while (true) {
            val b = inp.read()
            if (b == -1) return if (sb.isEmpty()) null else sb.toString()
            if (b == '\n'.code) break
            if (b != '\r'.code) sb.append(b.toChar())
        }
        return sb.toString()
    }

    private fun parseQuery(target: String): Map<String, String> {
        val qIdx = target.indexOf('?')
        if (qIdx < 0) return emptyMap()
        val qs = target.substring(qIdx + 1)
        val map = HashMap<String, String>()
        for (pair in qs.split('&')) {
            val eq = pair.indexOf('=')
            if (eq > 0) {
                val k = URLDecoder.decode(pair.substring(0, eq), "UTF-8")
                val v = URLDecoder.decode(pair.substring(eq + 1), "UTF-8")
                map[k] = v
            }
        }
        return map
    }

    private fun enc(s: String): String = URLEncoder.encode(s, "UTF-8")
}
