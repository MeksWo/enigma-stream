package com.enigma.cinema.engine

import android.content.Context
import android.content.Intent
import android.os.Build
import android.util.Log
import com.enigma.cinema.core.network.EnigmaHttpClient
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.libtorrent4j.AnnounceEntry
import org.libtorrent4j.Priority
import org.libtorrent4j.SessionManager
import org.libtorrent4j.SessionParams
import org.libtorrent4j.SettingsPack
import org.libtorrent4j.Sha1Hash
import org.libtorrent4j.TcpEndpoint
import org.libtorrent4j.TorrentFlags
import org.libtorrent4j.TorrentHandle
import org.libtorrent4j.TorrentInfo
import org.libtorrent4j.swig.settings_pack
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import java.io.File
import java.io.RandomAccessFile
import java.net.URI
import java.net.URLDecoder
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.max
import kotlin.math.min

data class ActiveTorrentFile(
    val infoHash: String,
    val handle: TorrentHandle,
    val info: TorrentInfo,
    val fileIdx: Int,
    val diskFile: File,
    val fileSize: Long,
    val fileOffset: Long,
    val pieceLength: Int,
    val firstPiece: Int,
    val lastPiece: Int,
    @Volatile var windowStart: Int = -1,
    @Volatile var windowEnd: Int = -1,
    @Volatile var lastFlushedPiece: Int = -1
)

/**
 * Native Android BitTorrent P2P Streaming Engine built on `libtorrent4j` (`2.1.0-39`).
 * Mirrors ENIGMA desktop `lib/torrent.js` behavior:
 * - Same tracker swarm (`TRACKERS`) + HTTP/HTTPS trackers for restricted NAT networks
 * - Fast HTTPS `.torrent` metadata cache (`itorrents.org` via DoH) with zero-peer-teardown magnet fallback
 * - Smart video file picker (`pickVideoFile`) matching requested episode & size
 * - Isolates target file (`Priority.IGNORE` on everything else)
 * - Sequential mode + rolling high-priority window (`updateRollingPieceWindow`) around active byte offset
 * - Direct byte-range reader backing `LocalMediaProxyServer` (`/torrent`) with fast dead-swarm bailout
 */
class TorrentEngine(
    private val context: Context,
    private val http: EnigmaHttpClient? = null
) {

    companion object {
        val TRACKERS = listOf(
            "udp://open.demonii.com:1337/announce",
            "udp://tracker.opentrackr.org:1337/announce",
            "udp://open.tracker.cl:1337/announce",
            "udp://open.stealth.si:80/announce",
            "udp://tracker.torrent.eu.org:451/announce",
            "udp://tracker.bittor.pw:1337/announce",
            "udp://explodie.org:6969/announce",
            "udp://tracker.cyberia.is:6969/announce",
            "udp://tracker-udp.gbitt.info:80/announce",
            "https://tracker.tamersunion.org:443/announce",
            "https://tracker.pmman.tech:443/announce",
            "https://tracker.zhuqiy.com:443/announce",
            "https://004430.xyz:443/announce"
        )

        val DOH_HTTPS_TRACKERS = listOf(
            "https://tracker.pmman.tech:443/announce",
            "https://tracker.zhuqiy.com:443/announce",
            "https://ht.therarbg.to:443/announce",
            "https://tracker.nekomi.cn:443/announce",
            "https://004430.xyz:443/announce",
            "https://tr.nyacat.pw:443/announce",
            "https://tracker.7471.top:443/announce",
            "https://open.ftorrent.com:443/announce"
        )

        private val DEAD_TRACKER_HOST_RE = Regex(
            "(?:^|\\.)(?:opentracker\\.i2p\\.rocks|tracker\\.openbittorrent\\.com|exodus\\.desync\\.com|9\\.rarbg\\.(?:to|me)|1337x\\.to|p4p\\.arenabg\\.com|tracker\\.tiny-vps\\.com|tracker\\.moeking\\.me|tracker\\.auctor\\.tv|tracker\\.theoks\\.net|tracker\\.leechers-paradise\\.org|tracker\\.coppersurfer\\.tk|zer0day\\.ch|tracker\\.internetwarriors\\.net|retracker\\.lanta-net\\.ru|bt\\.xxx-tracker\\.com|tracker\\.bittorrent\\.pw|tracker\\.dler\\.org|nyaa\\.tracker\\.wf|open\\.acgnxtracker\\.com|tracker\\.gbitt\\.info)$",
            RegexOption.IGNORE_CASE
        )

        private const val DEAD_SWARM_BAILOUT_MS = 18_000L
        private const val STALLED_PIECE_BAILOUT_MS = 22_000L
        private const val MAGNET_META_TIMEOUT_MS = 20_000L

        internal fun isLiveTrackerUrl(raw: String): Boolean {
            val clean = raw.removePrefix("tracker:").trim()
            if (!Regex("^(?:https?|udp|wss?)://", RegexOption.IGNORE_CASE).containsMatchIn(clean)) return false
            val host = runCatching { URI(clean).host }.getOrNull()?.trim().orEmpty()
            if (host.isBlank()) return false
            return !DEAD_TRACKER_HOST_RE.containsMatchIn(host)
        }

        internal fun extractTrackersFromMagnet(magnet: String): List<String> {
            val out = LinkedHashSet<String>(TRACKERS)
            val query = magnet.substringAfter('?', "")
            for (part in query.split('&')) {
                if (part.startsWith("tr=", ignoreCase = true)) {
                    val tr = runCatching { URLDecoder.decode(part.substring(3), "UTF-8") }.getOrNull()?.trim()
                    if (!tr.isNullOrBlank() && isLiveTrackerUrl(tr)) {
                        out.add(tr)
                        if (out.size >= 24) break
                    }
                }
            }
            return out.toList()
        }

        internal fun parseCompactPeersFromBencode(body: ByteArray): List<Pair<String, Int>> {
            if (body.size < 12) return emptyList()
            val key = "5:peers".toByteArray(Charsets.US_ASCII)
            var idx = -1
            outer@ for (i in 0..(body.size - key.size)) {
                for (j in key.indices) {
                    if (body[i + j] != key[j]) continue@outer
                }
                idx = i
                break
            }
            if (idx < 0) return emptyList()
            val pos = idx + key.size
            if (pos >= body.size || body[pos] < '1'.code.toByte() || body[pos] > '9'.code.toByte()) {
                return emptyList()
            }
            var colon = -1
            val limit = min(body.size, pos + 7)
            for (i in pos until limit) {
                if (body[i] == ':'.code.toByte()) {
                    colon = i
                    break
                }
                if (body[i] < '0'.code.toByte() || body[i] > '9'.code.toByte()) return emptyList()
            }
            if (colon <= pos) return emptyList()
            val len = String(body, pos, colon - pos, Charsets.US_ASCII).toIntOrNull() ?: return emptyList()
            val start = colon + 1
            if (len < 6 || start + len > body.size) return emptyList()
            val peers = ArrayList<Pair<String, Int>>(len / 6)
            var off = 0
            while (off + 6 <= len) {
                val p = start + off
                val a = body[p].toInt() and 0xFF
                val b = body[p + 1].toInt() and 0xFF
                val c = body[p + 2].toInt() and 0xFF
                val d = body[p + 3].toInt() and 0xFF
                val port = ((body[p + 4].toInt() and 0xFF) shl 8) or (body[p + 5].toInt() and 0xFF)
                val isPrivate = (a == 0 || a == 127 || a == 10 || (a == 192 && b == 168))
                if (!isPrivate && port in 1..65535) {
                    peers.add("$a.$b.$c.$d" to port)
                }
                off += 6
            }
            return peers
        }
    }

    private val announceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private fun launchHttpsDohAnnounce(handle: TorrentHandle, infoHashHex: String) {
        val client = http ?: return
        if (!Regex("^[a-fA-F0-9]{40}$").matches(infoHashHex) || !handle.isValid) return
        announceScope.launch {
            try {
                val encodedHash = buildString {
                    val clean = infoHashHex.lowercase()
                    var i = 0
                    while (i + 1 < clean.length) {
                        append('%')
                        append(clean[i])
                        append(clean[i + 1])
                        i += 2
                    }
                }
                val peerId = "-qB4650-" + (100000000000L..999999999999L).random()
                val qs = "?info_hash=$encodedHash&peer_id=$peerId&port=6881&uploaded=0&downloaded=0&left=104857600&compact=1&numwant=50"
                val injected = LinkedHashSet<Pair<String, Int>>()
                coroutineScope {
                    for (tr in DOH_HTTPS_TRACKERS) {
                        launch {
                            val resp = runCatching {
                                client.smartRequest(
                                    url = tr + qs,
                                    headers = mapOf("User-Agent" to "qBittorrent/4.6.5"),
                                    timeoutMs = 2_800L,
                                    maxBytes = 256 * 1024,
                                    maxTries = 1
                                )
                            }.getOrNull() ?: return@launch
                            if (resp.status == 200 && handle.isValid) {
                                for (peer in parseCompactPeersFromBencode(resp.body)) {
                                    val added = synchronized(injected) { injected.add(peer) }
                                    if (added && handle.isValid) {
                                        runCatching {
                                            handle.swig().connect_peer(TcpEndpoint(peer.first, peer.second).swig())
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            } catch (_: Throwable) {}
        }
    }

    private val mutex = Mutex()
    private val prepSeq = AtomicLong(0L)
    private var session: SessionManager? = null
    private var current: ActiveTorrentFile? = null
    private var inflightHash: String? = null
    private var inflightDeferred: CompletableDeferred<ActiveTorrentFile?>? = null
    @Volatile
    private var fgServiceStarted = false
    private val saveRoot: File = File(context.filesDir, "torrents").apply { mkdirs() }

    private fun ensureSession(): SessionManager? {
        return try {
            val existing = session
            if (existing != null && existing.isRunning) return existing
            val sp = SettingsPack().apply {
                setEnableDht(true)
                setEnableLsd(true)
                setString(
                    settings_pack.string_types.dht_bootstrap_nodes.swigValue(),
                    "router.bittorrent.com:6881,dht.transmissionbt.com:6881,router.utorrent.com:6881,dht.libtorrent.org:25401"
                )
                setBoolean(settings_pack.bool_types.enable_outgoing_utp.swigValue(), true)
                setBoolean(settings_pack.bool_types.enable_incoming_utp.swigValue(), true)
                setBoolean(settings_pack.bool_types.enable_outgoing_tcp.swigValue(), true)
                setBoolean(settings_pack.bool_types.enable_incoming_tcp.swigValue(), true)
                setBoolean(settings_pack.bool_types.enable_upnp.swigValue(), true)
                setBoolean(settings_pack.bool_types.enable_natpmp.swigValue(), true)
                setBoolean(settings_pack.bool_types.announce_to_all_trackers.swigValue(), true)
                setBoolean(settings_pack.bool_types.announce_to_all_tiers.swigValue(), true)
                setBoolean(settings_pack.bool_types.use_dht_as_fallback.swigValue(), false)
                setBoolean(settings_pack.bool_types.dht_aggressive_lookups.swigValue(), true)
                connectionsLimit(240)
                activeDownloads(4)
                activeTrackerLimit(48)
                activeDhtLimit(120)
                setInteger(
                    settings_pack.int_types.mixed_mode_algorithm.swigValue(),
                    settings_pack.bandwidth_mixed_algo_t.prefer_tcp.swigValue()
                )
                setInteger(settings_pack.int_types.max_out_request_queue.swigValue(), 2500)
                setInteger(settings_pack.int_types.request_timeout.swigValue(), 10)
                setInteger(settings_pack.int_types.peer_timeout.swigValue(), 16)
                setInteger(settings_pack.int_types.aio_threads.swigValue(), 4)
                setInteger(
                    settings_pack.int_types.out_enc_policy.swigValue(),
                    settings_pack.enc_policy.pe_enabled.swigValue()
                )
                setInteger(
                    settings_pack.int_types.in_enc_policy.swigValue(),
                    settings_pack.enc_policy.pe_enabled.swigValue()
                )
                setInteger(
                    settings_pack.int_types.allowed_enc_level.swigValue(),
                    settings_pack.enc_level.pe_both.swigValue()
                )
            }
            SessionManager().also {
                runCatching { it.start(SessionParams(sp)) }.onFailure { _ -> it.start() }
                session = it
            }
        } catch (_: Throwable) {
            null
        }
    }

    fun warmSession() {
        runCatching { ensureSession() }
    }

    private suspend fun fetchTorrentInfoFromHttps(hashHex: String): TorrentInfo? {
        val client = http ?: return null
        if (!Regex("^[a-fA-F0-9]{40}$").matches(hashHex)) return null
        val upper = hashHex.uppercase()
        val urls = listOf(
            "https://itorrents.org/torrent/$upper.torrent",
            "https://btcache.me/torrent/$upper"
        )
        return withTimeoutOrNull(1_800L) {
            coroutineScope {
                val winner = CompletableDeferred<TorrentInfo?>()
                val jobs = urls.map { url ->
                    async {
                        val resp = runCatching {
                            client.smartRequest(url = url, timeoutMs = 1_600L, maxBytes = 4 * 1024 * 1024, maxTries = 1)
                        }.getOrNull() ?: return@async null
                        if (resp.status in 200..299 && resp.body.size > 64) {
                            val ti = runCatching { TorrentInfo.bdecode(resp.body) }.getOrNull()
                            if (ti != null && ti.isValid) {
                                Log.i("EnigmaTorrent", "Fetched cached .torrent ($upper) via HTTPS (${resp.body.size}B)")
                                winner.complete(ti)
                                return@async ti
                            }
                        }
                        null
                    }
                }
                async {
                    jobs.forEach { it.await() }
                    if (!winner.isCompleted) winner.complete(null)
                }
                val ti = winner.await()
                jobs.forEach { it.cancel() }
                ti
            }
        }
    }

    suspend fun prepareStream(
        magnet: String,
        infoHashHex: String,
        requestedIdx: Int? = null,
        episodeNum: Int? = null,
        titleLabel: String = "P2P Video"
    ): ActiveTorrentFile? = withContext(Dispatchers.IO) {
        val cleanHash = infoHashHex.trim().lowercase()
        val myGen: Long
        val myDeferred: CompletableDeferred<ActiveTorrentFile?>
        var joinExisting: CompletableDeferred<ActiveTorrentFile?>? = null

        mutex.withLock {
            current?.let { act ->
                if (act.infoHash == cleanHash && act.handle.isValid) {
                    return@withContext act
                }
            }
            val curInflight = inflightDeferred
            if (inflightHash == cleanHash && curInflight != null && !curInflight.isCompleted) {
                joinExisting = curInflight
                myGen = prepSeq.get()
                myDeferred = curInflight
            } else {
                myGen = prepSeq.incrementAndGet()
                curInflight?.complete(null)
                stopAllLocked()
                myDeferred = CompletableDeferred()
                inflightHash = cleanHash
                inflightDeferred = myDeferred
            }
        }

        joinExisting?.let {
            return@withContext it.await()
        }

        try {
            val sm = ensureSession()
            if (sm == null || myGen != prepSeq.get()) {
                myDeferred.complete(null)
                return@withContext null
            }
            startForegroundNotif(titleLabel)

            val workDir = File(saveRoot, cleanHash.ifBlank { "cur" }).apply { mkdirs() }
            val trackers = extractTrackersFromMagnet(magnet)
            val torrentFlags = TorrentFlags.SEQUENTIAL_DOWNLOAD.or_(TorrentFlags.AUTO_MANAGED)

            // Fast path: fetch cached .torrent via HTTPS/DoH first (bypasses cold DHT + peer teardown).
            val cachedTi = fetchTorrentInfoFromHttps(cleanHash)
            if (myGen != prepSeq.get()) {
                myDeferred.complete(null)
                return@withContext null
            }

            var ti: TorrentInfo? = cachedTi
            var validHandle: TorrentHandle? = null

            if (ti != null && ti.isValid) {
                val fileIdx = pickVideoFile(ti, requestedIdx, episodeNum)
                if (fileIdx < 0) {
                    mutex.withLock { if (myGen == prepSeq.get()) stopAllLocked() }
                    myDeferred.complete(null)
                    return@withContext null
                }
                val numFiles = ti.files().numFiles()
                val priorities = Array(numFiles) { idx ->
                    if (idx == fileIdx) Priority.DEFAULT else Priority.IGNORE
                }
                mutex.withLock {
                    if (myGen != prepSeq.get()) {
                        myDeferred.complete(null)
                        return@withContext null
                    }
                    sm.download(ti, workDir, null, priorities, null, torrentFlags)
                }
                val sha = runCatching { ti.infoHash() }.getOrElse {
                    runCatching { Sha1Hash.parseHex(cleanHash) }.getOrNull()
                }
                if (sha != null) {
                    repeat(20) {
                        if (myGen != prepSeq.get()) return@repeat
                        val h = runCatching { sm.find(sha) }.getOrNull()
                        if (h?.isValid == true) {
                            validHandle = h
                            launchHttpsDohAnnounce(h, cleanHash)
                            return@repeat
                        }
                        delay(100)
                    }
                }
            } else {
                // Direct magnet download keeps peers alive as soon as metadata arrives (no fetchMagnet teardown).
                if (!Regex("^[a-fA-F0-9]{40}$").matches(cleanHash)) {
                    myDeferred.complete(null)
                    return@withContext null
                }
                val sha = runCatching { Sha1Hash.parseHex(cleanHash) }.getOrNull()
                mutex.withLock {
                    if (myGen != prepSeq.get()) {
                        myDeferred.complete(null)
                        return@withContext null
                    }
                    sm.download(magnet, workDir, torrentFlags)
                }
                val metaDeadline = System.currentTimeMillis() + MAGNET_META_TIMEOUT_MS
                var announced = false
                while (System.currentTimeMillis() < metaDeadline && myGen == prepSeq.get()) {
                    val h = sha?.let { runCatching { sm.find(it) }.getOrNull() }
                    if (h != null && h.isValid) {
                        if (!announced) {
                            announced = true
                            trackers.forEach { tr -> runCatching { h.addTracker(AnnounceEntry(tr)) } }
                            runCatching { h.forceReannounce(); h.forceDHTAnnounce() }
                            launchHttpsDohAnnounce(h, cleanHash)
                        }
                        val parsed = runCatching { h.torrentFile() }.getOrNull()
                        if (parsed != null && parsed.isValid) {
                            validHandle = h
                            ti = parsed
                            break
                        }
                    }
                    delay(150)
                }
            }

            val finalHandle = validHandle
            val finalTi = ti
            if (finalHandle == null || !finalHandle.isValid || finalTi == null || !finalTi.isValid || myGen != prepSeq.get()) {
                Log.w("EnigmaTorrent", "Metadata timeout/aborted for $cleanHash")
                if (myGen != prepSeq.get()) {
                    shaOrNull(cleanHash)?.let { s ->
                        runCatching { sm.find(s)?.takeIf { it.isValid }?.let { sm.remove(it) } }
                    }
                } else {
                    mutex.withLock { if (myGen == prepSeq.get()) stopAllLocked() }
                }
                myDeferred.complete(null)
                return@withContext null
            }

            val fileIdx = pickVideoFile(finalTi, requestedIdx, episodeNum)
            if (fileIdx < 0) {
                mutex.withLock { if (myGen == prepSeq.get()) stopAllLocked() }
                myDeferred.complete(null)
                return@withContext null
            }

            val fs = finalTi.files()
            val numFiles = fs.numFiles()
            val priorities = Array(numFiles) { idx ->
                if (idx == fileIdx) Priority.DEFAULT else Priority.IGNORE
            }
            val relPath = fs.filePath(fileIdx)
            val diskFile = File(workDir, relPath)
            val fileSize = fs.fileSize(fileIdx)
            val fileOffset = fs.fileOffset(fileIdx)
            val pieceLen = max(16384, finalTi.pieceLength())
            val firstPiece = fs.pieceIndexAtFile(fileIdx)
            val lastPiece = fs.lastPieceIndexAtFile(fileIdx)

            val active = mutex.withLock {
                if (myGen != prepSeq.get() || !finalHandle.isValid) {
                    null
                } else {
                    val initWin = runCatching {
                        finalHandle.setFlags(torrentFlags)
                        finalHandle.prioritizeFiles(priorities)
                        // Replace stale baked-in .torrent trackers with curated live + Torrentio trackers at tier 0.
                        val liveEntries = trackers.map { tr -> AnnounceEntry(tr).apply { tier(0.toShort()) } }
                        runCatching { finalHandle.replaceTrackers(liveEntries) }.onFailure {
                            trackers.forEach { tr -> runCatching { finalHandle.addTracker(AnnounceEntry(tr).apply { tier(0.toShort()) }) } }
                        }
                        finalHandle.forceReannounce(0, -1, TorrentHandle.IGNORE_MIN_INTERVAL)
                        finalHandle.forceDHTAnnounce()
                        // Mask ALL pieces to IGNORE outside the initial head + tail probe window so rarest-first
                        // never scatters tens of MBs across the movie while piece 0 is still downloading.
                        initPieceWindowMask(finalHandle, finalTi.numPieces(), firstPiece, lastPiece, pieceLen)
                    }.getOrNull() ?: (firstPiece to min(lastPiece, firstPiece + maxWindowAheadPieces(pieceLen, isColdStart = true)))
                    ActiveTorrentFile(
                        infoHash = cleanHash,
                        handle = finalHandle,
                        info = finalTi,
                        fileIdx = fileIdx,
                        diskFile = diskFile,
                        fileSize = fileSize,
                        fileOffset = fileOffset,
                        pieceLength = pieceLen,
                        firstPiece = firstPiece,
                        lastPiece = lastPiece,
                        windowStart = initWin.first,
                        windowEnd = initWin.second
                    ).also { current = it }
                }
            }
            myDeferred.complete(active)
            active
        } catch (ce: kotlinx.coroutines.CancellationException) {
            myDeferred.complete(null)
            throw ce
        } catch (t: Throwable) {
            Log.w("EnigmaTorrent", "prepareStream failed ($cleanHash): ${t.message}")
            myDeferred.complete(null)
            null
        }
    }

    suspend fun readRange(
        active: ActiveTorrentFile,
        offsetByte: Long,
        length: Int,
        timeoutMs: Long = 28_000L,
        shouldAbort: () -> Boolean = { false }
    ): ByteArray? = withContext(Dispatchers.IO) {
        try {
            if (offsetByte >= active.fileSize || length <= 0) return@withContext ByteArray(0)
            val clampedLen = min(length.toLong(), active.fileSize - offsetByte).toInt()
            val absStart = active.fileOffset + offsetByte
            val absEnd = absStart + clampedLen - 1
            val startPiece = (absStart / active.pieceLength).toInt().coerceIn(active.firstPiece, active.lastPiece)
            val endPiece = (absEnd / active.pieceLength).toInt().coerceIn(active.firstPiece, active.lastPiece)

            val isTailProbe = offsetByte > (active.fileSize * 80L) / 100L && active.windowStart <= active.firstPiece + 8
            if (isTailProbe) {
                for (p in startPiece..endPiece) {
                    runCatching {
                        active.handle.piecePriority(p, Priority.TOP_PRIORITY)
                        active.handle.setPieceDeadline(p, 0)
                    }
                }
            } else {
                updateRollingPieceWindow(active, startPiece)
            }

            val startMs = System.currentTimeMillis()
            var lastLogMs = startMs
            var lastDlBytes = runCatching { active.handle.status().totalPayloadDownload() }.getOrDefault(0L)
            var lastDlAdvanceMs = startMs
            var effectiveDeadline = startMs + timeoutMs
            val hardDeadline = startMs + max(timeoutMs, 95_000L)
            for (p in startPiece..endPiece) {
                runCatching {
                    active.handle.piecePriority(p, Priority.TOP_PRIORITY)
                    active.handle.setPieceDeadline(p, 0)
                }
                while (!active.handle.havePiece(p)) {
                    val now = System.currentTimeMillis()
                    if (shouldAbort() || !active.handle.isValid || current?.infoHash != active.infoHash) return@withContext null
                    val st = runCatching { active.handle.status() }.getOrNull()
                    val dlBytes = st?.totalPayloadDownload() ?: 0L
                    if (dlBytes > lastDlBytes) {
                        if (dlBytes - lastDlBytes >= 16_384L) {
                            effectiveDeadline = min(hardDeadline, max(effectiveDeadline, now + 18_000L))
                        }
                        lastDlBytes = dlBytes
                        lastDlAdvanceMs = now
                    } else if ((st?.downloadPayloadRate() ?: 0) >= 4_096) {
                        effectiveDeadline = min(hardDeadline, max(effectiveDeadline, now + 12_000L))
                    }
                    if (now - lastLogMs >= 3_000L) {
                        lastLogMs = now
                        Log.i(
                            "EnigmaTorrent",
                            "wait piece=$p (${active.pieceLength / 1024}KB) peers=${st?.numPeers() ?: -1} " +
                                "seeds=${st?.numSeeds() ?: -1} rate=${(st?.downloadRate() ?: 0) / 1024}KB/s " +
                                "dl=${dlBytes / 1024}KB state=${st?.state()}"
                        )
                    }
                    if (now > effectiveDeadline) {
                        Log.w("EnigmaTorrent", "Timeout (${now - startMs}ms) waiting piece=$p hash=${active.infoHash} peers=${st?.numPeers()} dl=${dlBytes / 1024}KB")
                        return@withContext null
                    }
                    val deadWaitMs = if ((st?.numPeers() ?: 0) > 0) 30_000L else DEAD_SWARM_BAILOUT_MS
                    if (now - startMs >= deadWaitMs && st != null &&
                        dlBytes == 0L && st.downloadPayloadRate() == 0
                    ) {
                        Log.w("EnigmaTorrent", "Bailing out dead/choked swarm (${active.infoHash}): peers=${st.numPeers()} dl=0KB after ${deadWaitMs}ms")
                        return@withContext null
                    }
                    if (now - lastDlAdvanceMs >= STALLED_PIECE_BAILOUT_MS && st != null &&
                        st.downloadPayloadRate() < 2048
                    ) {
                        Log.w("EnigmaTorrent", "Bailing out stalled swarm (${active.infoHash}): no payload progress for ${STALLED_PIECE_BAILOUT_MS / 1000}s")
                        return@withContext null
                    }
                    delay(100)
                }
            }

            // Flush newly verified pieces at most once per piece instead of stalling libtorrent's disk I/O thread every chunk.
            if (endPiece > active.lastFlushedPiece || !active.diskFile.exists() || active.diskFile.length() < offsetByte + clampedLen) {
                runCatching { active.handle.flushCache() }
                active.lastFlushedPiece = max(active.lastFlushedPiece, endPiece)
            }
            val flushDeadline = System.currentTimeMillis() + 3000L
            while ((!active.diskFile.exists() || active.diskFile.length() < offsetByte + clampedLen) &&
                System.currentTimeMillis() < flushDeadline
            ) {
                if (shouldAbort() || !active.handle.isValid || current?.infoHash != active.infoHash) return@withContext null
                delay(60)
            }
            if (!active.diskFile.exists()) return@withContext null

            val out = ByteArray(clampedLen)
            var readTotal = 0
            RandomAccessFile(active.diskFile, "r").use { raf ->
                raf.seek(offsetByte)
                while (readTotal < clampedLen) {
                    val n = raf.read(out, readTotal, clampedLen - readTotal)
                    if (n < 0) break
                    readTotal += n
                }
            }
            if (readTotal <= 0) return@withContext null
            if (readTotal < clampedLen) out.copyOf(readTotal) else out
        } catch (ce: kotlinx.coroutines.CancellationException) {
            throw ce
        } catch (_: Throwable) {
            null
        }
    }

    internal fun maxWindowAheadPieces(pieceLength: Int, isColdStart: Boolean = true): Int {
        val targetBytes = if (isColdStart) 10 * 1024 * 1024 else 24 * 1024 * 1024
        val minPieces = if (isColdStart) 1 else 3
        val maxPieces = if (isColdStart) 5 else 16
        return (targetBytes / max(16384, pieceLength)).coerceIn(minPieces, maxPieces)
    }

    private fun initPieceWindowMask(
        handle: TorrentHandle,
        numPieces: Int,
        firstPiece: Int,
        lastPiece: Int,
        pieceLength: Int
    ): Pair<Int, Int> {
        val total = max(1, numPieces)
        val winEnd = min(lastPiece, firstPiece + maxWindowAheadPieces(pieceLength, isColdStart = true))
        val mask = Priority.array(Priority.IGNORE, total)
        for (p in firstPiece..winEnd) {
            if (p !in 0 until total) continue
            mask[p] = when {
                p == firstPiece -> Priority.TOP_PRIORITY
                p == firstPiece + 1 -> Priority.SIX
                p <= firstPiece + 3 -> Priority.FIVE
                else -> Priority.THREE
            }
        }
        if (lastPiece > winEnd && lastPiece in 0 until total) {
            mask[lastPiece] = Priority.DEFAULT
        }
        runCatching {
            handle.prioritizePieces(mask)
            handle.setPieceDeadline(firstPiece, 0)
        }
        return firstPiece to winEnd
    }

    private fun updateRollingPieceWindow(active: ActiveTorrentFile, anchorPiece: Int) {
        val start = max(active.firstPiece, anchorPiece)
        val isCold = start <= active.firstPiece + 1
        val maxAhead = maxWindowAheadPieces(active.pieceLength, isColdStart = isCold)
        val newEnd = min(active.lastPiece, start + maxAhead)
        val prevStart = active.windowStart
        val prevEnd = active.windowEnd
        if (prevStart in active.firstPiece..active.lastPiece &&
            start >= prevStart &&
            prevEnd >= newEnd &&
            prevStart == start
        ) {
            return
        }
        // Clear stale pieces outside the new rolling window so rarest-first cannot leak bandwidth elsewhere.
        if (prevStart in active.firstPiece..active.lastPiece && prevEnd >= prevStart) {
            for (p in prevStart..prevEnd) {
                if (p !in start..newEnd && p != active.lastPiece) {
                    runCatching {
                        if (!active.handle.havePiece(p)) active.handle.piecePriority(p, Priority.IGNORE)
                    }
                }
            }
        }
        for (p in start..newEnd) {
            val priority = when {
                p == start -> Priority.TOP_PRIORITY
                p == start + 1 -> Priority.SIX
                p <= start + 4 -> Priority.FIVE
                else -> Priority.THREE
            }
            runCatching {
                active.handle.piecePriority(p, priority)
                if (p == start) active.handle.setPieceDeadline(p, 0)
            }
        }
        active.windowStart = start
        active.windowEnd = newEnd
    }

    private fun pickVideoFile(ti: TorrentInfo, requestedIdx: Int?, episodeNum: Int?): Int {
        val fs = ti.files()
        val count = fs.numFiles()
        if (count <= 0) return -1
        val entries = (0 until count).map { idx -> fs.fileName(idx) to fs.fileSize(idx) }
        return pickVideoFileIndex(entries, requestedIdx, episodeNum)
    }

    internal fun pickVideoFileIndex(
        files: List<Pair<String, Long>>,
        requestedIdx: Int?,
        episodeNum: Int?,
        seasonNum: Int? = null
    ): Int {
        if (files.isEmpty()) return -1
        val videoExts = setOf("mp4", "mkv", "avi", "mov", "webm", "m4v")
        if (requestedIdx != null && requestedIdx in files.indices) {
            val ext = files[requestedIdx].first.substringAfterLast('.', "").lowercase()
            if (ext in videoExts) return requestedIdx
        }
        val candidates = files.mapIndexedNotNull { idx, (name, sz) ->
            val ext = name.substringAfterLast('.', "").lowercase()
            val low = name.lowercase()
            val isExtra = low.contains("sample") ||
                Regex("""\b(?:ncop|nced|pv|preview|trailer|bonus|special)\b""", RegexOption.IGNORE_CASE).containsMatchIn(low)
            if (ext in videoExts && sz > 15L * 1024 * 1024 && !isExtra) {
                Triple(idx, name, sz)
            } else null
        }
        if (candidates.isEmpty()) {
            return files.indices.maxByOrNull { files[it].second } ?: -1
        }
        if (episodeNum != null && candidates.size > 1) {
            val padEp = episodeNum.toString().padStart(2, '0')
            val sRe = seasonNum?.let { s ->
                val padS = s.toString().padStart(2, '0')
                Regex("""\bs0?$s|s$padS|season\s*$s\b""", RegexOption.IGNORE_CASE)
            }
            val strictRe = if (seasonNum != null) {
                val padS = seasonNum.toString().padStart(2, '0')
                Regex("""[sS]0?$seasonNum[eE]0?$episodeNum(?!\d)|[sS]${padS}[eE]$padEp(?!\d)|(?<!\d)${seasonNum}x$padEp(?!\d)""")
            } else {
                Regex("""[sS]\d{1,2}[eE]0?$episodeNum(?!\d)""")
            }
            val looseRe = Regex("""(?:^|[\s._\-\[\(])(?:e|ep|episode)?\s*0?$episodeNum(?=$|[\s._\-\]\)v])""", RegexOption.IGNORE_CASE)

            val matched = candidates.filter { (_, name, _) ->
                if (strictRe.containsMatchIn(name)) true
                else looseRe.containsMatchIn(name) && (sRe == null || !Regex("""\bS\d{1,2}E""", RegexOption.IGNORE_CASE).containsMatchIn(name) || sRe.containsMatchIn(name))
            }
            if (matched.isNotEmpty()) {
                return matched.maxByOrNull { (_, name, sz) ->
                    val ext = name.substringAfterLast('.', "").lowercase()
                    (if (ext == "mp4") 1_000_000_000_000L else 0L) + sz
                }!!.first
            }
        }
        return candidates.maxByOrNull { (_, name, sz) ->
            val ext = name.substringAfterLast('.', "").lowercase()
            (if (ext == "mp4") 1_000_000_000_000L else 0L) + sz
        }?.first ?: 0
    }

    private fun shaOrNull(cleanHash: String): Sha1Hash? =
        if (Regex("^[a-fA-F0-9]{40}$").matches(cleanHash)) runCatching { Sha1Hash.parseHex(cleanHash) }.getOrNull() else null

    fun hasActiveDownload(): Boolean {
        val act = current ?: return false
        return try {
            val st = act.handle.status()
            act.handle.isValid && (st.totalPayloadDownload() > 32_768L || st.downloadPayloadRate() > 8_192)
        } catch (_: Throwable) {
            false
        }
    }

    fun hasActiveSwarm(): Boolean {
        val act = current ?: return false
        return try {
            val st = act.handle.status()
            act.handle.isValid && (st.numPeers() > 0 || hasActiveDownload())
        } catch (_: Throwable) {
            false
        }
    }

    fun getStatusTelemetry(): String {
        val act = current ?: return ""
        return try {
            val st = act.handle.status()
            val peers = st.numPeers()
            val seeds = st.numSeeds()
            val kb = st.downloadRate() / 1024
            "$peers peers ($seeds seeds) • ${kb} KB/s"
        } catch (_: Throwable) {
            ""
        }
    }

    suspend fun stopAll() = withContext(Dispatchers.IO) {
        prepSeq.incrementAndGet()
        mutex.withLock {
            inflightDeferred?.complete(null)
            inflightDeferred = null
            inflightHash = null
            stopAllLocked()
        }
    }

    private fun stopAllLocked() {
        current?.let { act ->
            runCatching {
                if (act.handle.isValid) session?.remove(act.handle)
            }
        }
        current = null
        if (fgServiceStarted) {
            fgServiceStarted = false
            runCatching {
                context.stopService(Intent(context, TorrentForegroundService::class.java))
            }
        }
        runCatching {
            saveRoot.listFiles()?.forEach { it.deleteRecursively() }
        }
    }

    private fun startForegroundNotif(title: String) {
        val ok = runCatching {
            val intent = Intent(context, TorrentForegroundService::class.java).apply {
                putExtra(TorrentForegroundService.EXTRA_TITLE, title)
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.startForegroundService(intent)
            } else {
                context.startService(intent)
            }
        }.isSuccess
        if (ok) {
            fgServiceStarted = true
        }
    }
}
