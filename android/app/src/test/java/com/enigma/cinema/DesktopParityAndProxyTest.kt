package com.enigma.cinema

import android.content.ContextWrapper
import android.content.SharedPreferences
import com.enigma.cinema.core.model.MediaItem
import com.enigma.cinema.core.model.StreamCandidate
import com.enigma.cinema.core.network.EnigmaHttpClient
import com.enigma.cinema.core.prefs.EnigmaPreferences
import com.enigma.cinema.data.CatalogRepository
import com.enigma.cinema.engine.Extractors
import com.enigma.cinema.engine.LocalMediaProxyServer
import com.enigma.cinema.engine.MediaContext
import com.enigma.cinema.engine.MediaInspector
import com.enigma.cinema.engine.NuvioQuickJsRunner
import com.enigma.cinema.engine.StreamAggregator
import com.enigma.cinema.engine.TorrentEngine
import com.enigma.cinema.player.EnigmaPlayerController
import com.enigma.cinema.subtitle.AcousticSyncEngine
import com.enigma.cinema.subtitle.SubtitleRepository
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.BufferedReader
import java.io.File
import java.io.InputStreamReader
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.ServerSocket
import java.net.URL
import java.nio.file.Files
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread

class DesktopParityAndProxyTest {

    @Test
    fun nuvioExtractScriptPathSupportsFilenameUrlAndPathPriority() {
        val filenameOnly = JSONObject("""{"id":"vidrock","filename":"  providers/vidrock.js  "}""")
        assertEquals("providers/vidrock.js", NuvioQuickJsRunner.extractScriptPath(filenameOnly))

        val urlOnly = JSONObject("""{"id":"custom","url":"https://cdn.example.com/plugin.js"}""")
        assertEquals("https://cdn.example.com/plugin.js", NuvioQuickJsRunner.extractScriptPath(urlOnly))

        val pathOnly = JSONObject("""{"id":"reanime","path":"/scrapers/reanime.js"}""")
        assertEquals("/scrapers/reanime.js", NuvioQuickJsRunner.extractScriptPath(pathOnly))

        val blankObj = JSONObject("""{"id":"empty"}""")
        assertEquals("", NuvioQuickJsRunner.extractScriptPath(blankObj))

        val priorityObj = JSONObject(
            """{"filename":"providers/castle.js","url":"https://ignored.invalid/old.js","path":"old/path.js"}"""
        )
        assertEquals("providers/castle.js", NuvioQuickJsRunner.extractScriptPath(priorityObj))
    }

    @Test
    fun nuvioResolveScriptUrlResolvesRelativeAndAbsolutePaths() {
        val manifestUrl = "https://raw.githubusercontent.com/yoruix/nuvio-providers/refs/heads/main/manifest.json"

        assertEquals(
            "https://raw.githubusercontent.com/yoruix/nuvio-providers/refs/heads/main/providers/castle.js",
            NuvioQuickJsRunner.resolveScriptUrl(manifestUrl, "providers/castle.js")
        )
        assertEquals(
            "https://raw.githubusercontent.com/yoruix/nuvio-providers/refs/heads/main/providers/4khdhub.js",
            NuvioQuickJsRunner.resolveScriptUrl(manifestUrl, "/providers/4khdhub.js")
        )
        assertEquals(
            "https://other.cdn.example/scripts/custom.js",
            NuvioQuickJsRunner.resolveScriptUrl(manifestUrl, "https://other.cdn.example/scripts/custom.js")
        )
        assertEquals(
            "http://localhost:8080/dev.js",
            NuvioQuickJsRunner.resolveScriptUrl(manifestUrl, "http://localhost:8080/dev.js")
        )
    }

    @Test
    fun nuvioNormalizeBase64HandlesUrlSafeAndUnpaddedTokens() {
        assertEquals("", NuvioQuickJsRunner.normalizeBase64(""))
        assertEquals("", NuvioQuickJsRunner.normalizeBase64("   \n\t  "))
        assertEquals("ab+c/d==", NuvioQuickJsRunner.normalizeBase64("ab-c_d"))
        assertEquals("ab+=", NuvioQuickJsRunner.normalizeBase64("ab-"))
        assertEquals("Zm9v", NuvioQuickJsRunner.normalizeBase64("Zm9v"))
        assertEquals("SGVsbG8/", NuvioQuickJsRunner.normalizeBase64(" SGVs\nbG8_ "))
    }

    @Test
    fun localMediaProxyStripsUnsafeHeadersDeduplicatesCaseAndRetriesOnReset() {
        val tempDir = Files.createTempDirectory("enigma_parity_proxy_test").toFile()
        val upstream = ServerSocket(0, 16, InetAddress.getByName("127.0.0.1"))
        val alive = AtomicBoolean(true)
        val attempts = AtomicInteger(0)
        val capturedHeaderBatches = CopyOnWriteArrayList<List<Pair<String, String>>>()
        val serverErr = AtomicReference<Throwable?>(null)

        val upstreamThread = thread(name = "mock-upstream-retry") {
            while (alive.get() && !upstream.isClosed) {
                try {
                    val sock = upstream.accept()
                    sock.use { client ->
                        client.soTimeout = 5000
                        val reader = BufferedReader(InputStreamReader(client.getInputStream(), Charsets.ISO_8859_1))
                        val requestLine = reader.readLine() ?: return@use
                        val parsedHeaders = mutableListOf<Pair<String, String>>()
                        while (true) {
                            val line = reader.readLine() ?: break
                            if (line.isEmpty()) break
                            val colon = line.indexOf(':')
                            if (colon > 0) {
                                parsedHeaders += line.substring(0, colon).trim() to line.substring(colon + 1).trim()
                            }
                        }
                        capturedHeaderBatches += parsedHeaders
                        val attemptNo = attempts.incrementAndGet()
                        if (attemptNo == 1 && requestLine.contains("/stream.mp4")) {
                            // Drop first socket before responding so LocalMediaProxyServer retries with Connection: close.
                            return@use
                        }
                        val out = client.getOutputStream()
                        val body = "ENIG".toByteArray(Charsets.ISO_8859_1)
                        val responseHeaders = (
                            "HTTP/1.1 200 OK\r\n" +
                                "Content-Type: video/mp4\r\n" +
                                "Content-Length: ${body.size}\r\n" +
                                "Connection: close\r\n\r\n"
                            ).toByteArray(Charsets.ISO_8859_1)
                        out.write(responseHeaders)
                        out.write(body)
                        out.flush()
                    }
                } catch (t: Throwable) {
                    if (alive.get()) serverErr.compareAndSet(null, t)
                }
            }
        }

        val testCtx = object : ContextWrapper(null) {
            override fun getFilesDir(): File = tempDir
        }
        val http = EnigmaHttpClient(File(tempDir, "http_cache").apply { mkdirs() })
        val torrent = TorrentEngine(testCtx)
        val proxy = LocalMediaProxyServer(http, torrent).apply {
            allowLoopbackUpstreamForTest = true
        }

        try {
            proxy.start()
            assertTrue("Expected LocalMediaProxyServer port > 0", proxy.port > 0)

            val targetUrl = "http://127.0.0.1:${upstream.localPort}/stream.mp4"
            val proxiedUrl = proxy.registerHttpProxy(
                targetUrl = targetUrl,
                headers = linkedMapOf(
                    "Host" to "spoofed.invalid",
                    "Content-Length" to "999",
                    "Accept-Encoding" to "br",
                    "Referer" to "https://first.invalid/",
                    "referer" to "https://vidrock.net/embed/1",
                    "X-Custom" to "val1"
                ),
                forceHls = false,
                origLang = "en"
            )
            assertTrue(proxiedUrl.startsWith("http://127.0.0.1:${proxy.port}/proxy?hid="))

            val conn = (URL(proxiedUrl).openConnection() as HttpURLConnection).apply {
                connectTimeout = 5000
                readTimeout = 5000
            }
            val statusCode = conn.responseCode
            val payload = conn.inputStream.use { it.readBytes().toString(Charsets.ISO_8859_1) }
            conn.disconnect()

            assertEquals(200, statusCode)
            assertEquals("ENIG", payload)
            assertEquals(null, serverErr.get())
            assertTrue("Expected retry after first EOF (attempts=${attempts.get()})", attempts.get() >= 2)

            val lastHeaders = capturedHeaderBatches.last()
            val hosts = lastHeaders.filter { it.first.equals("host", ignoreCase = true) }.map { it.second }
            assertEquals(listOf("127.0.0.1:${upstream.localPort}"), hosts)

            assertFalse(
                "Spoofed Content-Length must not be forwarded",
                lastHeaders.any { it.first.equals("content-length", ignoreCase = true) && it.second == "999" }
            )
            assertFalse(
                "Custom Accept-Encoding must be stripped",
                lastHeaders.any { it.first.equals("accept-encoding", ignoreCase = true) && it.second == "br" }
            )

            val referers = lastHeaders.filter { it.first.equals("referer", ignoreCase = true) }
            assertEquals("Case-variant Referer headers must deduplicate to 1 header: $lastHeaders", 1, referers.size)

            val customVals = lastHeaders.filter { it.first.equals("x-custom", ignoreCase = true) }.map { it.second }
            assertEquals(listOf("val1"), customVals)
        } finally {
            alive.set(false)
            runCatching { upstream.close() }
            proxy.stop()
            upstreamThread.join(1000)
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun mapAnimeSequelSeasonResolvesExplicitSequelsAndTmdbSeasonMetadata() {
        assertEquals(2, StreamAggregator.mapAnimeSequelSeason("Jujutsu Kaisen Season 2", "", "", null))
        assertEquals(3, StreamAggregator.mapAnimeSequelSeason("Mob Psycho 100 III", "", "", null))
        assertEquals(2, StreamAggregator.mapAnimeSequelSeason("Solo Leveling 2nd Season", "", "", null))
        assertEquals(1, StreamAggregator.mapAnimeSequelSeason("Frieren Beyond Journey's End", "", "", null))

        val seasons = JSONArray().apply {
            put(JSONObject().put("season_number", 0).put("air_date", "2020-01-01"))
            put(JSONObject().put("season_number", 1).put("air_date", "2013-04-07"))
            put(JSONObject().put("season_number", 2).put("air_date", "2017-04-01"))
            put(JSONObject().put("season_number", 4).put("air_date", "2020-12-07"))
        }
        assertEquals(2, StreamAggregator.mapAnimeSequelSeason("Shingeki no Kyojin Part 2", "", "2017", seasons))
        assertEquals(4, StreamAggregator.mapAnimeSequelSeason("Attack on Titan Final Season", "", "", seasons))
    }

    @Test
    fun subtitleEpisodeFilterAndReleaseScoringMatchDesktopBehavior() {
        assertFalse(SubtitleRepository.isWrongEpisodeTag("Show.S02E05.1080p.WEB-DL.srt", 2, 5, isSeries = true))
        assertFalse(SubtitleRepository.isWrongEpisodeTag("Show.2x05.HDTV.srt", 2, 5, isSeries = true))
        assertTrue(SubtitleRepository.isWrongEpisodeTag("Show.S02E06.1080p.WEB-DL.srt", 2, 5, isSeries = true))
        assertTrue(SubtitleRepository.isWrongEpisodeTag("Show.1x05.WEB-DL.srt", 2, 5, isSeries = true))
        assertFalse(SubtitleRepository.isWrongEpisodeTag("Show.NoEpisodeTag.WEB-DL.srt", 2, 5, isSeries = true))
        assertFalse(SubtitleRepository.isWrongEpisodeTag("Movie.S01E01.srt", 2, 5, isSeries = false))

        assertEquals("WEB-DL" to 28, SubtitleRepository.classifyRelease("Movie.2025.1080p.AMZN.WEB-DL.DDP5.1.srt"))
        assertEquals("BluRay" to 22, SubtitleRepository.classifyRelease("Movie.2025.1080p.BluRay.x264.srt"))
        assertEquals("HDTV" to 6, SubtitleRepository.classifyRelease("Show.S01E02.720p.HDTV.srt"))
        assertEquals("CAM" to -80, SubtitleRepository.classifyRelease("Movie.2025.HDTS.CAMRip.srt"))
        assertEquals(null to 0, SubtitleRepository.classifyRelease("Generic.Subtitle.srt"))
    }

    @Test
    fun exploreSortParametersMapCleanlyForMoviesSeriesAndAnime() {
        assertEquals("popularity.desc", CatalogRepository.mapMovieSort("popularity.desc"))
        assertEquals("primary_release_date.desc", CatalogRepository.mapMovieSort("release_date.desc"))
        assertEquals("vote_average.desc", CatalogRepository.mapMovieSort("vote_average.desc"))
        assertEquals(20, CatalogRepository.movieMinVotes("popular"))
        assertEquals(250, CatalogRepository.movieMinVotes("vote_average.desc"))
        assertEquals(250, CatalogRepository.movieMinVotes("rating"))

        assertEquals("popularity.desc", CatalogRepository.mapSeriesSort("popularity.desc"))
        assertEquals("first_air_date.desc", CatalogRepository.mapSeriesSort("release_date.desc"))
        assertEquals("vote_average.desc", CatalogRepository.mapSeriesSort("vote_average.desc"))
        assertEquals(15, CatalogRepository.seriesMinVotes("popular"))
        assertEquals(150, CatalogRepository.seriesMinVotes("vote_average.desc"))
        assertEquals(150, CatalogRepository.seriesMinVotes("top_rated"))

        assertEquals("POPULARITY_DESC", CatalogRepository.mapAnimeSort("popularity.desc"))
        assertEquals("START_DATE_DESC", CatalogRepository.mapAnimeSort("release_date.desc"))
        assertEquals("SCORE_DESC", CatalogRepository.mapAnimeSort("vote_average.desc"))
        assertEquals("TRENDING_DESC", CatalogRepository.mapAnimeSort("TRENDING_DESC"))
    }

    @Test
    fun discoverUrlsNeverDuplicateVoteCountAndEnforceDrakorParity() {
        val voteRe = Regex("vote_count\\.gte=")
        listOf("popular", "rating", "vote_average.desc", "newest").forEach { sort ->
            val movUrl = CatalogRepository.buildDiscoverMoviesUrl(1, "28", sort, "2026-11-15")
            assertEquals("Movies $sort must emit vote_count.gte once: $movUrl", 1, voteRe.findAll(movUrl).count())
            assertFalse("Movies $sort must omit language=id-ID: $movUrl", movUrl.contains("language=id-ID"))

            val serUrl = CatalogRepository.buildDiscoverSeriesUrl(1, "18", sort, "series", "2026-11-15")
            assertEquals("Series $sort must emit vote_count.gte once: $serUrl", 1, voteRe.findAll(serUrl).count())
            assertTrue("Series must exclude Reality/Talk: $serUrl", serUrl.contains("without_genres=16,10764,10767"))

            val drakorUrl = CatalogRepository.buildDiscoverSeriesUrl(1, "", sort, "drakor", "2026-11-15")
            assertEquals("Drakor $sort must emit vote_count.gte once: $drakorUrl", 1, voteRe.findAll(drakorUrl).count())
            assertTrue("Drakor must enforce drama genre 18: $drakorUrl", drakorUrl.contains("with_genres=18&"))
            assertTrue("Drakor must exclude Animation/Reality/Talk: $drakorUrl", drakorUrl.contains("without_genres=16,10764,10767"))
            assertTrue("Drakor must enforce Korean lang: $drakorUrl", drakorUrl.contains("with_original_language=ko"))
        }

        val drakorAction = CatalogRepository.buildDiscoverSeriesUrl(1, "10759", "popular", "drakor", "2026-11-15")
        assertTrue("Drakor secondary genre appends to 18: $drakorAction", drakorAction.contains("with_genres=18,10759&"))

        val drakorExplicit18 = CatalogRepository.buildDiscoverSeriesUrl(1, "18", "popular", "drakor", "2026-11-15")
        assertFalse("Drakor genre=18 must not duplicate 18,18: $drakorExplicit18", drakorExplicit18.contains("18,18"))
    }

    @Test
    fun isHardsubStreamDetectsIndonesianHardsubStreamsOnly() {
        val hardsubOtakudesu = StreamCandidate(
            name = "Otakudesu Pdrain (720p, Sub Indo)",
            url = "https://example.com/otaku.mp4",
            rawUrl = "https://example.com/otaku.mp4",
            provider = "Otakudesu",
            kind = "mp4",
            quality = "720p"
        )
        val hardsubGeneric = hardsubOtakudesu.copy(name = "Direct Hardsub")
        val softsubMegaplay = hardsubOtakudesu.copy(name = "Megaplay HD", provider = "Megaplay", kind = "hls")

        assertTrue(EnigmaPlayerController.isHardsubStream(hardsubOtakudesu))
        assertTrue(EnigmaPlayerController.isHardsubStream(hardsubGeneric))
        assertFalse(EnigmaPlayerController.isHardsubStream(softsubMegaplay))
        assertFalse(EnigmaPlayerController.isHardsubStream(null))
    }

    @Test
    fun acousticSyncEngineBinHzAndBakeTransformAreWellFormed() {
        assertTrue("Acoustic bin frequency must be positive", AcousticSyncEngine.BIN_HZ > 0.0)
        val (identityScale, identityOffset) = AcousticSyncEngine.acousticToBakeTransform(1.0, 0.0)
        assertEquals(1.0, identityScale, 1e-6)
        assertEquals(0.0, identityOffset, 1e-6)

        val (shiftedScale, shiftedOffset) = AcousticSyncEngine.acousticToBakeTransform(1.02, -3.0)
        assertTrue(shiftedScale > 0.0)
        assertTrue(shiftedOffset.isFinite())
        assertTrue(AcousticSyncEngine.formatLabel(-1.5, 1.0, 0.42, false).isNotBlank())
    }

    @Test
    fun streamingSegmentProxyStripsPngDecoyAndAdjustsContentLength() {
        val tsPayload = ByteArray(188 * 4) { idx ->
            if (idx % 188 == 0) 0x47.toByte() else (idx and 0x7F).toByte()
        }
        val pngHeader = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A) + ByteArray(24) { 0x11 }
        val disguised = pngHeader + tsPayload

        assertEquals(pngHeader.size, MediaInspector.findDecoyTsOffset(disguised))
        assertEquals(0, MediaInspector.findDecoyTsOffset(tsPayload))

        val tempDir = Files.createTempDirectory("enigma_seg_proxy_test").toFile()
        val upstream = ServerSocket(0, 8, InetAddress.getByName("127.0.0.1"))
        val serverErr = AtomicReference<Throwable?>(null)
        val upstreamThread = thread(start = true) {
            try {
                upstream.soTimeout = 3000
                upstream.accept().use { sock ->
                    val reader = BufferedReader(InputStreamReader(sock.getInputStream()))
                    while (true) {
                        val line = reader.readLine() ?: break
                        if (line.isEmpty()) break
                    }
                    val out = sock.getOutputStream()
                    out.write(
                        ("HTTP/1.1 200 OK\r\n" +
                            "Content-Type: image/png\r\n" +
                            "Content-Length: ${disguised.size}\r\n" +
                            "Connection: close\r\n\r\n").toByteArray(Charsets.US_ASCII)
                    )
                    out.write(disguised)
                    out.flush()
                }
            } catch (t: Throwable) {
                serverErr.set(t)
            }
        }

        val testCtx = object : ContextWrapper(null) {
            override fun getFilesDir(): File = tempDir
        }
        val http = EnigmaHttpClient(File(tempDir, "http_cache").apply { mkdirs() })
        val proxy = LocalMediaProxyServer(http, TorrentEngine(testCtx)).apply {
            allowLoopbackUpstreamForTest = true
        }
        try {
            val playlistUrl = "http://127.0.0.1:${upstream.localPort}/seg0.png"
            val proxiedMaster = proxy.registerHttpProxy(playlistUrl, emptyMap(), forceHls = true, origLang = "en")
            val hid = Regex("hid=([^&]+)").find(proxiedMaster)!!.groupValues[1]
            val segUrl = "http://127.0.0.1:${proxy.port}/proxy?hid=$hid&url=${java.net.URLEncoder.encode(playlistUrl, "UTF-8")}&seg=1"

            val conn = (URL(segUrl).openConnection() as HttpURLConnection).apply {
                connectTimeout = 3000
                readTimeout = 3000
            }
            val code = conn.responseCode
            val contentLength = conn.contentLength
            val received = conn.inputStream.use { it.readBytes() }
            conn.disconnect()

            assertEquals(null, serverErr.get())
            assertEquals(200, code)
            assertEquals(tsPayload.size, contentLength)
            assertEquals(tsPayload.toList(), received.toList())
        } finally {
            runCatching { upstream.close() }
            proxy.stop()
            upstreamThread.join(1000)
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun catalogEpisodeReleaseAndCleanStrHandleNullAirDateSafely() {
        val raw = JSONObject("""{"air_date":null,"name":"null","overview":"Episode 1"}""")
        with(CatalogRepository) {
            assertEquals("", raw.cleanStr("air_date"))
            assertEquals("", raw.cleanStr("name"))
            assertEquals("Episode 1", raw.cleanStr("overview"))
        }
        assertTrue(CatalogRepository.isTmdbEpisodeReleased("", "2026-11-16"))
        assertTrue(CatalogRepository.isTmdbEpisodeReleased("null", "2026-11-16"))
        assertTrue(CatalogRepository.isTmdbEpisodeReleased("2026-11-15", "2026-11-16"))
        assertFalse(CatalogRepository.isTmdbEpisodeReleased("2099-01-01", "2026-11-16"))
    }

    @Test
    fun preferencesIsolateFavoritesHistoryAndResumeByTypeAndId() {
        val sp = inMemorySharedPreferences()
        val ctx = object : ContextWrapper(null) {
            override fun getSharedPreferences(name: String?, mode: Int): SharedPreferences = sp
        }
        val prefs = EnigmaPreferences(ctx)
        val movieSameId = MediaItem(id = "1396", title = "Movie 1396", type = "movie")
        val tvSameId = MediaItem(id = "1396", title = "TV 1396", type = "tv")

        assertTrue(prefs.toggleFavorite(movieSameId))
        assertTrue(prefs.toggleFavorite(tvSameId))
        assertEquals(2, prefs.favorites.value.size)
        assertTrue(prefs.isFavorite("1396", "movie"))
        assertTrue(prefs.isFavorite("1396", "tv"))

        // Toggling movie off keeps tv favorite intact
        assertFalse(prefs.toggleFavorite(movieSameId))
        assertFalse(prefs.isFavorite("1396", "movie"))
        assertTrue(prefs.isFavorite("1396", "tv"))

        prefs.saveToHistory(movieSameId, season = null, episode = null, watchedSeconds = 300L, durationSec = 7200L)
        prefs.saveToHistory(tvSameId, season = 2, episode = 5, watchedSeconds = 600L, durationSec = 2400L)
        val drachinItem = MediaItem(id = "8888", title = "Drachin Test", type = "drachin")
        prefs.saveToHistory(drachinItem, season = 1, episode = 3, watchedSeconds = 400L, durationSec = 2700L)

        assertEquals(3, prefs.history.value.size)
        val drachinHist = prefs.history.value.first { it.id == "8888" }
        assertEquals("drachin", drachinHist.type)
        assertEquals(3, drachinHist.episode)

        prefs.saveResumePosition("1396", "movie", 1, 1, 420L)
        prefs.saveResumePosition("1396", "tv", 2, 5, 915L)
        assertEquals(420L, prefs.getResumePosition("1396", "movie", 1, 1))
        assertEquals(915L, prefs.getResumePosition("1396", "tv", 2, 5))

        prefs.removeHistoryItem("1396", "movie")
        assertEquals(2, prefs.history.value.size)
        assertTrue(prefs.history.value.any { it.id == "1396" && it.type == "tv" })
    }

    @Test
    fun pickBestKissKhIdMatchesDoctorXMafiaAndRejectsDubOrWrongSeason() {
        val tempDir = Files.createTempDirectory("enigma_kisskh_test").toFile()
        val ext = Extractors(EnigmaHttpClient(tempDir))
        val results = JSONArray(
            """
            [
              {"id": 99999, "title": "Doctor X: Mafia in White (Dub)", "episodesCount": 12},
              {"id": 12318, "title": "My Husband Is a Mafia Boss", "episodesCount": 20},
              {"id": 14018, "title": "Doctor X: The Movie Final (2024)", "episodesCount": 1},
              {"id": 12209, "title": "Doctor X: Mafia in White (2026)", "episodesCount": 12},
              {"id": 77777, "title": "Doctor X: Mafia in White Season 2", "episodesCount": 8}
            ]
            """.trimIndent()
        )
        val ctx = MediaContext(
            id = "293610",
            mediaType = "tv",
            isMovie = false,
            isAnime = false,
            isDrakor = true,
            season = 1,
            ep = 1,
            title = "Doctor X: Mafia in White",
            altTitle = "닥터X: 하얀 마피아의 시대",
            origLang = "ko"
        )
        assertEquals("12209", ext.pickBestKissKhId(results, ctx))

        val s2Ctx = ctx.copy(season = 2)
        assertEquals("77777", ext.pickBestKissKhId(results, s2Ctx))
    }

    @Test
    fun extractTrackersFromMagnetMergesDefaultHttpUdpAndSourceTrackers() {
        val magnet = "magnet:?xt=urn:btih:d5797a582c2b531071acb132c18cca6cc1ba75ae&dn=DoctorX" +
            "&tr=https%3A%2F%2Fcustom.tracker.test%2Fannounce" +
            "&tr=http%3A%2F%2Ftracker.opentrackr.org%3A1337%2Fannounce"
        val merged = TorrentEngine.extractTrackersFromMagnet(magnet)
        assertTrue(merged.contains("https://custom.tracker.test/announce"))
        assertTrue(merged.contains("https://tracker.tamersunion.org:443/announce"))
        assertEquals(merged.distinct().size, merged.size)
    }

    @Test
    fun tmdbEpisodeReleasedLocksNextUnAiredAndSameDayPendingEpisodes() {
        val today = "2026-11-16"
        // Love in Disguise: Ep 8 aired Nov 10; Ep 9 is today's pending next_episode_to_air; Ep 10 is Nov 17.
        assertTrue(
            CatalogRepository.isTmdbEpisodeReleased(
                epNum = 8,
                seasonNum = 1,
                airDate = "2026-11-10",
                today = today,
                nextUnAiredSeason = 1,
                nextUnAiredEp = 9,
                nextUnAiredDate = "2026-11-16",
                lastAiredSeason = 1,
                lastAiredEp = 8,
                seriesStatus = "Returning Series",
                hasStillOrRuntime = true
            )
        )
        assertFalse(
            "Episode scheduled later today (TMDB next_episode_to_air=9) must not unlock early",
            CatalogRepository.isTmdbEpisodeReleased(
                epNum = 9,
                seasonNum = 1,
                airDate = "2026-11-16",
                today = today,
                nextUnAiredSeason = 1,
                nextUnAiredEp = 9,
                nextUnAiredDate = "2026-11-16",
                lastAiredSeason = 1,
                lastAiredEp = 8,
                seriesStatus = "Returning Series",
                hasStillOrRuntime = false
            )
        )
        assertFalse(
            CatalogRepository.isTmdbEpisodeReleased(
                epNum = 10,
                seasonNum = 1,
                airDate = "2026-11-17",
                today = today,
                nextUnAiredSeason = 1,
                nextUnAiredEp = 9,
                nextUnAiredDate = "2026-11-16",
                lastAiredSeason = 1,
                lastAiredEp = 8,
                seriesStatus = "Returning Series",
                hasStillOrRuntime = false
            )
        )
        assertFalse(
            "Blank TBA airDate beyond last_episode_to_air on Returning Series must remain locked",
            CatalogRepository.isTmdbEpisodeReleased(
                epNum = 12,
                seasonNum = 1,
                airDate = "",
                today = today,
                nextUnAiredSeason = null,
                nextUnAiredEp = null,
                lastAiredSeason = 1,
                lastAiredEp = 8,
                seriesStatus = "Returning Series",
                hasStillOrRuntime = false
            )
        )
        assertTrue(
            "Completed Ended series with missing metadata stays playable",
            CatalogRepository.isTmdbEpisodeReleased(
                epNum = 12,
                seasonNum = 1,
                airDate = "",
                today = today,
                seriesStatus = "Ended",
                hasStillOrRuntime = false
            )
        )
    }

    @Test
    fun torrentioDubAndCodecClassificationMatchesDesktop() {
        assertTrue(MediaInspector.hasForeignDubTag("Vincenzo 1080p DVO (SOFTBOX) Rutracker | 🇷🇺", "ko"))
        assertFalse(MediaInspector.hasForeignDubTag("Vincenzo S01E01 KOREAN 720p WEBRip x264-GalaxyTV", "ko"))
        assertTrue(MediaInspector.AC3_CODEC_RE.containsMatchIn("Fight.Club.1999.1080p.BluRay.DDP5.1.x265-GalaxyRG265"))
        assertTrue(MediaInspector.AC3_CODEC_RE.containsMatchIn("Movie 1080p DD+ Atmos"))
    }

    @Test
    fun zipExtractorPicksExactEpisodeFromOutOfOrderSeasonPackAndAvoidsChainsawTrap() {
        val baos = java.io.ByteArrayOutputStream()
        java.util.zip.ZipOutputStream(baos).use { zos ->
            zos.putNextEntry(java.util.zip.ZipEntry("Kidou_Senshi_Gundam_00_04_BD_track3_und.ass"))
            zos.write("Dialogue: 0,0:00:01.00,0:00:04.00,Default,,0,0,0,,Episode Empat".toByteArray())
            zos.closeEntry()
            zos.putNextEntry(java.util.zip.ZipEntry("Kidou_Senshi_Gundam_00_01_BD_track3_und.ass"))
            zos.write("Dialogue: 0,0:00:01.00,0:00:04.00,Default,,0,0,0,,Episode Satu".toByteArray())
            zos.closeEntry()
            zos.putNextEntry(java.util.zip.ZipEntry("Kidou_Senshi_Gundam_00_02_BD_track3_und.ass"))
            zos.write("Dialogue: 0,0:00:01.00,0:00:04.00,Default,,0,0,0,,Episode Dua".toByteArray())
            zos.closeEntry()
        }
        val zipBytes = baos.toByteArray()
        val ep1Txt = com.enigma.cinema.subtitle.SubtitleRepository.extractSubtitleFromZipBytes(zipBytes, season = 1, ep = 1)
        val ep2Txt = com.enigma.cinema.subtitle.SubtitleRepository.extractSubtitleFromZipBytes(zipBytes, season = 1, ep = 2)
        assertTrue("Episode 1 must pick ep 1 instead of first entry ep 4", ep1Txt?.contains("Episode Satu") == true)
        assertTrue("Episode 2 must pick ep 2 instead of ep 4 or ep 1", ep2Txt?.contains("Episode Dua") == true)

        assertFalse("Texas Chainsaw Massacre must not match anime", MediaInspector.isAnimeFranchise("The Texas Chainsaw Massacre"))
        assertTrue(MediaInspector.isAnimeFranchise("Chainsaw Man"))
        assertTrue(MediaInspector.isAnimeFranchise("Mobile Suit Gundam 00"))
    }

    @Test
    fun titleMatcherRejectsInstallmentMismatchBetweenGundam1979AndGundam00() {
        assertEquals(0, com.enigma.cinema.engine.StreamAggregator.scoreTitleMatch("Mobile Suit Gundam", "Mobile Suit Gundam 00"))
        assertEquals(0, com.enigma.cinema.engine.StreamAggregator.scoreTitleMatch("Mobile Suit Gundam 00", "Mobile Suit Gundam"))
        assertEquals(100, com.enigma.cinema.engine.StreamAggregator.scoreTitleMatch("Mobile Suit Gundam 00", "Mobile Suit Gundam 00"))
        assertEquals(0, com.enigma.cinema.engine.StreamAggregator.scoreTitleMatch("Code Geass", "Code Geass R2"))
    }

    @Test
    fun torrentWindowAheadBoundsPreventLargePieceStarvation() {
        val tempDir = Files.createTempDirectory("enigma_tor_unit").toFile()
        try {
            val engine = TorrentEngine(object : ContextWrapper(null) {
                override fun getFilesDir(): File = tempDir
            })
            assertEquals(5, engine.maxWindowAheadPieces(1 * 1024 * 1024, isColdStart = true))
            assertEquals(2, engine.maxWindowAheadPieces(4 * 1024 * 1024, isColdStart = true))
            assertEquals(1, engine.maxWindowAheadPieces(8 * 1024 * 1024, isColdStart = true))
            assertEquals(6, engine.maxWindowAheadPieces(4 * 1024 * 1024, isColdStart = false))
            assertEquals(3, engine.maxWindowAheadPieces(8 * 1024 * 1024, isColdStart = false))
            val picked = engine.pickVideoFileIndex(
                listOf(
                    "sample.mp4" to 25_000_000L,
                    "Movie.2014.1080p.mkv" to 3_500_000_000L,
                    "Movie.2014.1080p.mp4" to 2_800_000_000L
                ),
                requestedIdx = null,
                episodeNum = null
            )
            assertEquals(2, picked)
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun proxyRegistryPruningKeepsRecentEntriesInsteadOfClearingAll() {
        val tempDir = Files.createTempDirectory("enigma_proxy_prune").toFile()
        val testCtx = object : ContextWrapper(null) {
            override fun getFilesDir(): File = tempDir
        }
        val http = EnigmaHttpClient(File(tempDir, "http_cache").apply { mkdirs() })
        val proxy = LocalMediaProxyServer(http, TorrentEngine(testCtx))
        try {
            val urls = mutableListOf<String>()
            repeat(175) { idx ->
                urls += proxy.registerHttpProxy("http://127.0.0.1:1/seg_$idx.ts", emptyMap(), forceHls = false, origLang = "en")
                if (idx % 30 == 0) Thread.sleep(2)
            }
            val recentConn = (URL(urls.last()).openConnection() as HttpURLConnection).apply {
                connectTimeout = 2000
                readTimeout = 2000
            }
            // Must remain registered (400 SSRF loopback check) instead of 403 wiped hid
            assertEquals(400, recentConn.responseCode)
            recentConn.disconnect()
        } finally {
            proxy.stop()
            tempDir.deleteRecursively()
        }
    }

    private fun inMemorySharedPreferences(): SharedPreferences {
        val data = linkedMapOf<String, Any?>()
        return object : SharedPreferences {
            override fun getAll(): MutableMap<String, *> = LinkedHashMap(data)
            override fun getString(key: String?, defValue: String?): String? = (data[key] as? String) ?: defValue
            @Suppress("UNCHECKED_CAST")
            override fun getStringSet(key: String?, defValues: MutableSet<String>?): MutableSet<String>? =
                (data[key] as? Set<String>)?.toMutableSet() ?: defValues
            override fun getInt(key: String?, defValue: Int): Int = (data[key] as? Int) ?: defValue
            override fun getLong(key: String?, defValue: Long): Long = (data[key] as? Long) ?: defValue
            override fun getFloat(key: String?, defValue: Float): Float = (data[key] as? Float) ?: defValue
            override fun getBoolean(key: String?, defValue: Boolean): Boolean = (data[key] as? Boolean) ?: defValue
            override fun contains(key: String?): Boolean = data.containsKey(key)
            override fun edit(): SharedPreferences.Editor = object : SharedPreferences.Editor {
                private val pending = linkedMapOf<String, Any?>()
                private var clearFirst = false
                override fun putString(key: String?, value: String?) = apply { if (key != null) pending[key] = value }
                override fun putStringSet(key: String?, values: MutableSet<String>?) = apply { if (key != null) pending[key] = values?.toSet() }
                override fun putInt(key: String?, value: Int) = apply { if (key != null) pending[key] = value }
                override fun putLong(key: String?, value: Long) = apply { if (key != null) pending[key] = value }
                override fun putFloat(key: String?, value: Float) = apply { if (key != null) pending[key] = value }
                override fun putBoolean(key: String?, value: Boolean) = apply { if (key != null) pending[key] = value }
                override fun remove(key: String?) = apply { if (key != null) pending[key] = null }
                override fun clear() = apply { clearFirst = true; pending.clear() }
                override fun commit(): Boolean { apply(); return true }
                override fun apply() {
                    if (clearFirst) data.clear()
                    pending.forEach { (k, v) -> if (v == null) data.remove(k) else data[k] = v }
                }
            }
            override fun registerOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) {}
            override fun unregisterOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) {}
        }
    }
}
