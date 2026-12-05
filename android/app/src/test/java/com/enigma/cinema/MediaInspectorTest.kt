package com.enigma.cinema

import android.content.ContextWrapper
import com.enigma.cinema.engine.MediaInspector
import com.enigma.cinema.engine.TorrentEngine
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MediaInspectorTest {

    @Test
    fun stripsFakePngDecoyPrefixBeforeMpegTsSync() {
        val fakePng = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A, 1, 2, 3, 4)
        val ts = buildMinimalMultiAudioTs()
        val combined = fakePng + ts

        val (stripped, wasStripped) = MediaInspector.stripDecoyTsPrefix(combined)
        assertTrue(wasStripped)
        assertEquals(0x47, stripped[0].toInt() and 0xFF)
        assertEquals(ts.size, stripped.size)
    }

    @Test
    fun inspectsMpegTsAudioPidsAndNullsUnwantedDubPid() {
        val ts = buildMinimalMultiAudioTs()
        val inspected = MediaInspector.inspectMpegTsInfo(ts)
        assertTrue(inspected.isTs)
        assertEquals(2, inspected.audioStreams.size)
        assertEquals(0x0101, inspected.audioStreams[0].pid)
        assertEquals("jpn", inspected.audioStreams[0].lang)
        assertEquals(0x0102, inspected.audioStreams[1].pid)
        assertEquals("eng", inspected.audioStreams[1].lang)

        // Filter keeping 0x0101 (jpn) and dropping 0x0102 (eng)
        val filtered = MediaInspector.filterMpegTsAudioPids(ts, targetPid = 0x0101)
        // Packet index 3 was PID 0x0102 -> should now have PID 0x1FFF (null packet)
        val pkt3Pid = ((filtered[3 * 188 + 1].toInt() and 0x1F) shl 8) or (filtered[3 * 188 + 2].toInt() and 0xFF)
        assertEquals(0x1FFF, pkt3Pid)
        // Packet index 2 (PID 0x0101) remains intact
        val pkt2Pid = ((filtered[2 * 188 + 1].toInt() and 0x1F) shl 8) or (filtered[2 * 188 + 2].toInt() and 0xFF)
        assertEquals(0x0101, pkt2Pid)
    }

    @Test
    fun detectsQualityForeignTorrentsDubsAndRewritesHls() {
        assertEquals(2160, MediaInspector.parseQualityNum("4K HDR"))
        assertEquals(1080, MediaInspector.parseQualityNum("FHD 1080p"))
        assertEquals(720, MediaInspector.parseQualityNum("HD 720p"))

        assertTrue(MediaInspector.FOREIGN_TORRENT_RE.containsMatchIn("Attack.on.Titan.LATINO.1080p.WEB-DL"))
        assertTrue(MediaInspector.ENG_DUB_RE.containsMatchIn("Solo Leveling (English Dub)"))
        assertTrue(MediaInspector.DUAL_AUDIO_RE.containsMatchIn("Movie Dual Audio 1080p"))
        assertFalse(MediaInspector.DUAL_AUDIO_RE.containsMatchIn("Movie Dual Sub 1080p"))

        val playlist = """
            #EXTM3U
            #EXT-X-KEY:METHOD=AES-128,URI="keys/enc.key"
            #EXTINF:4.0,
            seg_001.ts
        """.trimIndent()
        val rewritten = MediaInspector.rewriteHlsPlaylist(playlist, "https://cdn.example.com/hls/index.m3u8") { abs, isSeg ->
            "http://127.0.0.1:9999/proxy?seg=${if (isSeg) 1 else 0}&u=$abs"
        }
        assertTrue(rewritten.contains("URI=\"http://127.0.0.1:9999/proxy?seg=0&u=https://cdn.example.com/hls/keys/enc.key\""))
        assertTrue(rewritten.contains("http://127.0.0.1:9999/proxy?seg=1&u=https://cdn.example.com/hls/seg_001.ts"))
    }

    @Test
    fun rejectsRemakesWrongSeasonsAndInstallmentMismatches() {
        // Installment parity: Gundam 00 vs Gundam, Superman II vs Superman
        assertTrue(MediaInspector.scoreTitleMatch("Mobile Suit Gundam 00", "Mobile Suit Gundam 00") >= 90)
        assertTrue(MediaInspector.scoreTitleMatch("Gundam 00", "Mobile Suit Gundam 00") >= 75)
        assertTrue(MediaInspector.scoreTitleMatch("Mobile Suit Gundam", "Mobile Suit Gundam 00") < 70)
        assertTrue(MediaInspector.scoreTitleMatch("Superman II", "Superman") < 70)
        assertTrue(MediaInspector.scoreTitleMatch("Superman Returns", "Superman") < 70)
        assertTrue(MediaInspector.scoreTitleMatch("Love & Death", "Love, Death & Robots") < 70)

        // WP pages: remake year mismatch & season mismatch
        assertFalse(
            MediaInspector.isValidWpPageForMedia(
                pageUrl = "https://uhdmovies.zip/download-superman-2025-2160p/",
                pageHeadingOrTitle = "Download Superman (2025) 2160p WEB-DL",
                expectedTitles = listOf("Superman"),
                expectedYear = "1978",
                mediaType = "movie",
                season = null,
                episode = null
            )
        )
        assertTrue(
            MediaInspector.isValidWpPageForMedia(
                pageUrl = "https://uhdmovies.zip/download-superman-1978-1080p/",
                pageHeadingOrTitle = "Download Superman (1978) 1080p BluRay",
                expectedTitles = listOf("Superman"),
                expectedYear = "1978",
                mediaType = "movie",
                season = null,
                episode = null
            )
        )
        // TV Season 1 rejected for Season 2 request; Season 1-2 pack allowed
        assertFalse(
            MediaInspector.isValidWpPageForMedia(
                pageUrl = "https://uhdmovies.zip/download-extraordinary-attorney-woo-season-1/",
                pageHeadingOrTitle = "Download Extraordinary Attorney Woo (Season 1) 1080p",
                expectedTitles = listOf("Extraordinary Attorney Woo"),
                expectedYear = "2022",
                mediaType = "tv",
                season = 2,
                episode = 1
            )
        )
        assertTrue(
            MediaInspector.isValidWpPageForMedia(
                pageUrl = "https://uhdmovies.zip/download-extraordinary-attorney-woo-season-1-2/",
                pageHeadingOrTitle = "Download Extraordinary Attorney Woo (Season 1-2) 1080p",
                expectedTitles = listOf("Extraordinary Attorney Woo"),
                expectedYear = "2022",
                mediaType = "tv",
                season = 2,
                episode = 1
            )
        )
        // Movie with year inside title (2001: A Space Odyssey, released 1968) must not self-reject on missing (1968)
        assertTrue(
            MediaInspector.isValidWpPageForMedia(
                pageUrl = "https://uhdmovies.zip/download-2001-a-space-odyssey-2160p/",
                pageHeadingOrTitle = "Download 2001: A Space Odyssey 2160p BluRay",
                expectedTitles = listOf("2001: A Space Odyssey"),
                expectedYear = "1968",
                mediaType = "movie",
                season = null,
                episode = null
            )
        )

        // Castle detail: 2025 publishTime rejected for 1978 movie
        assertFalse(
            MediaInspector.isValidCastleDetailForMedia(
                castleTitle = "Superman",
                publishTimeRaw = 1752192000000L, // 2025-07-11 UTC
                castleMovieType = 2,
                expectedTitles = listOf("Superman"),
                expectedYear = "1978",
                mediaType = "movie"
            )
        )
        // Purstream sheet: wrong TMDB ID & wrong type rejected
        assertFalse(
            MediaInspector.isValidPurstreamSheetForMedia(
                sheetTmdbId = "1061474",
                sheetType = "movie",
                sheetTitle = "Superman",
                sheetYear = "2025",
                expectedTmdbId = "1924",
                mediaType = "movie",
                expectedTitles = listOf("Superman"),
                expectedYear = "1978"
            )
        )
        assertTrue(
            MediaInspector.isValidPurstreamSheetForMedia(
                sheetTmdbId = "969681",
                sheetType = "movie",
                sheetTitle = "Spider-Man: Brand New Day",
                sheetYear = "2026",
                expectedTmdbId = "969681",
                mediaType = "movie",
                expectedTitles = listOf("Spider-Man: Brand New Day"),
                expectedYear = "2026"
            )
        )

        // Anime prefix validation
        assertFalse(MediaInspector.isValidAnimeEpisodeStreamTitle("Mobile Suit Gundam - Episode 1 (Sub)", listOf("Mobile Suit Gundam 00")))
        assertTrue(MediaInspector.isValidAnimeEpisodeStreamTitle("Mobile Suit Gundam 00 - Episode 1 (Sub)", listOf("Mobile Suit Gundam 00")))
    }

    private fun buildMinimalMultiAudioTs(): ByteArray {
        val packets = ArrayList<ByteArray>()

        // 0: PAT (PID 0x0000, PUSI=1) pointing program 1 -> PMT PID 0x1000
        packets.add(makeTsPacket(pid = 0x0000, pusi = true, payload = byteArrayOf(
            0x00, // pointer_field
            0x00, // table_id = PAT
            0xB0.toByte(), 0x0D, // section_length = 13
            0x00, 0x01, 0xC1.toByte(), 0x00, 0x00, // ts_id, flags, sec, last_sec
            0x00, 0x01, 0xF0.toByte(), 0x00 // program 1 -> PMT PID 0x1000
        )))

        // 1: PMT (PID 0x1000, PUSI=1) declaring audio 0x0101 (jpn) and audio 0x0102 (eng)
        packets.add(makeTsPacket(pid = 0x1000, pusi = true, payload = byteArrayOf(
            0x00, // pointer_field
            0x02, // table_id = PMT
            0xB0.toByte(), 0x21, // section_length = 33 (29 payload + 4 CRC)
            0x00, 0x01, 0xC1.toByte(), 0x00, 0x00, // prog, ver
            0xE1.toByte(), 0x00, // PCR PID
            0xF0.toByte(), 0x00, // program_info_length = 0
            // Stream 1: AAC (0x0F), PID 0x0101, es_info_len 5 -> ISO639 'jpn'
            0x0F, 0xE1.toByte(), 0x01, 0xF0.toByte(), 0x05,
            0x0A, 0x03, 'j'.code.toByte(), 'p'.code.toByte(), 'n'.code.toByte(),
            // Stream 2: AAC (0x0F), PID 0x0102, es_info_len 5 -> ISO639 'eng'
            0x0F, 0xE1.toByte(), 0x02, 0xF0.toByte(), 0x05,
            0x0A, 0x03, 'e'.code.toByte(), 'n'.code.toByte(), 'g'.code.toByte(),
            // 4-byte CRC32 placeholder
            0x00, 0x00, 0x00, 0x00
        )))

        // 2: Audio JPN packet (PID 0x0101)
        packets.add(makeTsPacket(pid = 0x0101, pusi = true, payload = byteArrayOf(0xAA.toByte(), 0xBB.toByte())))
        // 3: Audio ENG packet (PID 0x0102)
        packets.add(makeTsPacket(pid = 0x0102, pusi = true, payload = byteArrayOf(0xCC.toByte(), 0xDD.toByte())))

        val out = ByteArray(packets.size * 188)
        packets.forEachIndexed { idx, p -> p.copyInto(out, idx * 188) }
        return out
    }

    private fun makeTsPacket(pid: Int, pusi: Boolean, payload: ByteArray): ByteArray {
        val pkt = ByteArray(188) { 0xFF.toByte() }
        pkt[0] = 0x47
        pkt[1] = (((if (pusi) 0x40 else 0x00) or ((pid ushr 8) and 0x1F))).toByte()
        pkt[2] = (pid and 0xFF).toByte()
        pkt[3] = 0x10
        payload.copyInto(pkt, 4, 0, minOf(payload.size, 184))
        return pkt
    }

    @Test
    fun pickVideoFileIndexAvoids10bitEpisodeFalseMatchAndPrefersMp4() {
        val engine = TorrentEngine(ContextWrapper(null))
        val files = listOf(
            "Anime.S01E01.10bit.HEVC.mkv" to 400_000_000L,
            "Anime.S01E10.10bit.HEVC.mkv" to 420_000_000L,
            "Anime.S01E01.10bit.WEB-DL.mp4" to 380_000_000L
        )
        // Episode 1 must pick Ep 1 .mp4 over Ep 1 .mkv, and episode 10 must pick Ep 10 (not false-match "10bit" on Ep 1)
        assertEquals(2, engine.pickVideoFileIndex(files, requestedIdx = null, episodeNum = 1, seasonNum = 1))
        assertEquals(1, engine.pickVideoFileIndex(files, requestedIdx = null, episodeNum = 10, seasonNum = 1))
    }

    @Test
    fun classifiesCinemaScopeAndStandardVideoTiersAccurately() {
        assertEquals(2160, MediaInspector.classifyVideoTierHeight(3840, 2160))
        assertEquals(1440, MediaInspector.classifyVideoTierHeight(2560, 1440))
        assertEquals(1440, MediaInspector.classifyVideoTierHeight(2560, 1066))
        assertEquals(1080, MediaInspector.classifyVideoTierHeight(1920, 802))
        assertEquals(1080, MediaInspector.classifyVideoTierHeight(1920, 768))
        assertEquals(720, MediaInspector.classifyVideoTierHeight(1280, 536))
        assertEquals(540, MediaInspector.classifyVideoTierHeight(960, 540))
        assertEquals(480, MediaInspector.classifyVideoTierHeight(854, 480))
        assertEquals(360, MediaInspector.classifyVideoTierHeight(640, 360))
        assertEquals(360, MediaInspector.classifyVideoTierHeight(640, 268))
    }

    @Test
    fun computesDisplayVideoBoxPreservingAspectAndParInFitAndZoomModes() {
        // 2.39:1 CinemaScope inside 16:9 (1920x1080) Fit -> width 1920, height ~802
        val (fitW, fitH) = MediaInspector.computeDisplayVideoBox(
            maxW = 1920f, maxH = 1080f, videoWidth = 1920, videoHeight = 802, pixelRatio = 1.0f, resizeMode = 0
        )
        assertEquals(1920f, fitW, 0.5f)
        assertEquals(802f, fitH, 0.5f)

        // 4:3 inside 16:9 Fit -> pillarbox width 1440, height 1080
        val (pW, pH) = MediaInspector.computeDisplayVideoBox(
            maxW = 1920f, maxH = 1080f, videoWidth = 1440, videoHeight = 1080, pixelRatio = 1.0f, resizeMode = 0
        )
        assertEquals(1440f, pW, 0.5f)
        assertEquals(1080f, pH, 0.5f)

        // Anamorphic DVD (720x480 with PAR 1.185 -> 16:9 DAR inside 1920x1080 Fit) -> fills ~1920x1080 without square crop
        val (parW, parH) = MediaInspector.computeDisplayVideoBox(
            maxW = 1920f, maxH = 1080f, videoWidth = 720, videoHeight = 480, pixelRatio = 1.185185f, resizeMode = 0
        )
        assertEquals(1920f, parW, 1.0f)
        assertEquals(1080f, parH, 1.0f)

        // Zoom mode crops evenly without changing DAR
        val (zoomW, zoomH) = MediaInspector.computeDisplayVideoBox(
            maxW = 1920f, maxH = 1080f, videoWidth = 1920, videoHeight = 802, pixelRatio = 1.0f, resizeMode = 1
        )
        assertEquals(2585.5f, zoomW, 1.0f)
        assertEquals(1080f, zoomH, 0.5f)

        // Stretch mode fills container
        val (fillW, fillH) = MediaInspector.computeDisplayVideoBox(
            maxW = 1920f, maxH = 1080f, videoWidth = 1920, videoHeight = 802, pixelRatio = 1.0f, resizeMode = 2
        )
        assertEquals(1920f, fillW, 0.5f)
        assertEquals(1080f, fillH, 0.5f)
    }
}
