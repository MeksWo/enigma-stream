package com.enigma.cinema

import com.enigma.cinema.core.model.SubtitleCue
import com.enigma.cinema.core.model.SubtitlePiecewiseSegment
import com.enigma.cinema.core.model.SubtitleTrack
import com.enigma.cinema.core.network.EnigmaHttpClient
import com.enigma.cinema.core.prefs.EnigmaPreferences
import com.enigma.cinema.player.EnigmaPlayerController
import com.enigma.cinema.subtitle.SubtitleParser
import com.enigma.cinema.subtitle.SubtitleRepository
import java.io.File
import java.nio.file.Files
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

class SubtitleParserTest {

    @Test
    fun decryptsKissKhTxt1AesCbcAndParsesSrtCues() {
        val plainLines = listOf(
            "Halo semuanya, selamat datang di Akademi!",
            "Jangan menyerah, kita pasti bisa menang!"
        )
        val cipher = Cipher.getInstance("AES/CBC/PKCS5Padding")
        val key = SecretKeySpec("AmSmZVcH93UQUezi".toByteArray(Charsets.UTF_8), "AES")
        val iv = IvParameterSpec("ReBKWW8cqdjPEnF6".toByteArray(Charsets.UTF_8))
        cipher.init(Cipher.ENCRYPT_MODE, key, iv)
        val enc0 = Base64.getEncoder().encodeToString(cipher.doFinal(plainLines[0].toByteArray(Charsets.UTF_8)))
        val enc1 = Base64.getEncoder().encodeToString(cipher.doFinal(plainLines[1].toByteArray(Charsets.UTF_8)))

        val encryptedSrt = """
            1
            00:00:01,500 --> 00:00:04,200
            $enc0

            2
            00:00:05,000 --> 00:00:08,500
            $enc1
        """.trimIndent()

        val cues = SubtitleParser.parseToCues(encryptedSrt, "https://cdn.kisskh.ovh/subs/ep1.txt1")
        assertEquals(2, cues.size)
        assertEquals(1.5, cues[0].start, 0.01)
        assertEquals(4.2, cues[0].end, 0.01)
        assertEquals(plainLines[0], cues[0].text)
        assertEquals(plainLines[1], cues[1].text)
    }

    @Test
    fun parsesAssStripsPromoAndCollapsesTypingStreaks() {
        val ass = """
            [Script Info]
            Title: Test
            [Events]
            Format: Layer, Start, End, Style, Name, MarginL, MarginR, MarginV, Effect, Text
            Dialogue: 0,0:00:01.00,0:00:02.00,Default,,0,0,0,,Download subtitles at opensubtitles.org
            Dialogue: 0,0:00:03.00,0:00:03.15,Default,,0,0,0,,{\i1}Aku{\i0}
            Dialogue: 0,0:00:03.16,0:00:03.30,Default,,0,0,0,,Aku p
            Dialogue: 0,0:00:03.31,0:00:03.45,Default,,0,0,0,,Aku per
            Dialogue: 0,0:00:03.46,0:00:05.00,Default,,0,0,0,,Aku pergi\Nsekarang!
        """.trimIndent()

        val cues = SubtitleParser.parseToCues(ass, "local.ass")
        assertEquals(1, cues.size)
        assertEquals(3.0, cues[0].start, 0.02)
        assertEquals(5.0, cues[0].end, 0.02)
        assertTrue(cues[0].text.contains("Aku pergi"))
        assertTrue(cues[0].text.contains("sekarang!"))
    }

    @Test
    fun validatesIndonesianTextAndBakesPiecewiseAlignment() {
        val indoCues = (1..12).map { i ->
            SubtitleCue(
                start = i * 5.0,
                end = i * 5.0 + 3.0,
                text = "Aku tidak mau pergi karena dia juga sudah bilang begitu untuk kita semua."
            )
        }
        assertTrue(SubtitleParser.isValidIndonesianSubtitle(indoCues))

        val engCues = (1..12).map { i ->
            SubtitleCue(
                start = i * 5.0,
                end = i * 5.0 + 3.0,
                text = "Please wait for tomorrow morning before leaving the station completely."
            )
        }
        assertFalse(SubtitleParser.isValidIndonesianSubtitle(engCues))

        val malayCues = (1..12).map { i ->
            SubtitleCue(
                start = i * 5.0,
                end = i * 5.0 + 3.0,
                text = "Awak tak boleh buat macam tu encik, kerana kerajaan dan polis tengah cari kita kat sini."
            )
        }
        assertFalse(SubtitleParser.isValidIndonesianSubtitle(malayCues))

        val piecewise = listOf(
            SubtitlePiecewiseSegment(untilSec = 30.0, bakeScale = 1.0, bakeOffset = 1.5, rawOffset = -1.5),
            SubtitlePiecewiseSegment(untilSec = 100.0, bakeScale = 1.0, bakeOffset = -2.0, rawOffset = 2.0)
        )
        val baked = SubtitleParser.bakeCueAlignment(
            rawCues = listOf(SubtitleCue(10.0, 12.0, "Awal"), SubtitleCue(45.0, 48.0, "Akhir")),
            piecewise = piecewise
        )
        assertEquals(11.5, baked[0].start, 0.01)
        assertEquals(43.0, baked[1].start, 0.01)
    }

    @Test
    fun syncFormulaAppliesRateOffsetAndJoinsSimultaneousCues() {
        val cues = listOf(
            SubtitleCue(start = 10.0, end = 14.0, text = "Baris Pertama"),
            SubtitleCue(start = 11.0, end = 15.0, text = "Baris Kedua"),
            SubtitleCue(start = 20.0, end = 22.0, text = "Nanti")
        )
        // t = (posSec * rate) + offset = (12.0 * 1.0) + 9.0 = 21.0 -> strictly hits cue "Nanti" [20..22], while minus yields 3.0 (miss)
        val lateHit = EnigmaPlayerController.selectActiveSubtitleCueText(
            cues = cues,
            posSec = 12.0,
            syncRate = 1.0,
            syncOffsetSec = 9.0
        )
        assertEquals("Nanti", lateHit)

        // Asymmetric check with rate + negative offset: (12.0 * 1.05) + (-1.0) = 11.6 -> matches cues[0] and cues[1]
        val hit = EnigmaPlayerController.selectActiveSubtitleCueText(
            cues = cues,
            posSec = 12.0,
            syncRate = 1.05,
            syncOffsetSec = -1.0
        )
        assertEquals("Baris Pertama\nBaris Kedua", hit)

        // Positive push past cue 1 end from pos=13: 13.0 + 5.0 = 18.0 -> empty (minus 5 = 8.0 also empty)
        val miss = EnigmaPlayerController.selectActiveSubtitleCueText(
            cues = cues,
            posSec = 13.0,
            syncRate = 1.0,
            syncOffsetSec = 5.0
        )
        assertEquals("", miss)
    }

    @Test
    fun lineByLineSrtParserHandlesDialogueArrowsAndHtmlTags() {
        val srt = "\uFEFF1\r\n00:00:01,000 --> 00:00:04,000\r\n<i>Pergi -> sana</i>\r\nBaris 2 --> aman\r\n\r\n2\r\n00:00:05,200 --> 00:00:07,000\r\nSelesai\r\n"
        val cues = SubtitleParser.parseToCues(srt, "dialogue_arrows.srt")
        assertEquals(2, cues.size)
        assertEquals(1.0, cues[0].start, 0.01)
        assertTrue(cues[0].text.contains("Pergi -> sana"))
        assertTrue(cues[0].text.contains("Baris 2 --> aman"))
        assertEquals("Selesai", cues[1].text)
    }

    @Test
    fun failedTranslationIsNeverCachedAndSubsequentRetrySucceeds() = runBlocking {
        val tempDir = Files.createTempDirectory("sub_repo_test").toFile()
        try {
            val repo = SubtitleRepository(EnigmaHttpClient(File(tempDir, "http_cache").apply { mkdirs() }))
            val track = SubtitleTrack(
                url = "https://example.com/en.srt",
                name = "English",
                label = "English (Test)",
                lang = "en",
                provider = "Test",
                sourceLabel = "Test"
            )
            val engCues = listOf(
                SubtitleCue(1.0, 3.0, "Hello world"),
                SubtitleCue(4.0, 6.0, "See you tomorrow")
            )

            val failed = repo.translateSubtitleToIndoWith(track, engCues) { batch ->
                batch to false
            }
            assertTrue(failed.isEmpty())
            assertFalse("Failed translation must NEVER be cached", repo.isTranslatedCached(track.url))

            val retried = repo.translateSubtitleToIndoWith(track, engCues) { batch ->
                batch.map { it.copy(text = "ID: ${it.text}") } to true
            }
            assertEquals(2, retried.size)
            assertEquals("ID: Hello world", retried[0].text)
            assertTrue("Successful translation should be cached", repo.isTranslatedCached(track.url))
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun zipExtractorHandlesAudio51AndRejectsWrongSeason() {
        val baos = java.io.ByteArrayOutputStream()
        java.util.zip.ZipOutputStream(baos).use { zos ->
            zos.putNextEntry(java.util.zip.ZipEntry("Show.S02E01.1080p.DDP5.1.srt"))
            zos.write("1\n00:00:01,000 --> 00:00:03,000\nSeason Two Ep One\n".toByteArray())
            zos.closeEntry()
            zos.putNextEntry(java.util.zip.ZipEntry("Show.S01E01.1080p.DDP5.1.srt"))
            zos.write("1\n00:00:01,000 --> 00:00:03,000\nSeason One Ep One\n".toByteArray())
            zos.closeEntry()
        }
        val zip = baos.toByteArray()
        val s2e1 = SubtitleRepository.extractSubtitleFromZipBytes(zip, season = 2, ep = 1)
        assertTrue(s2e1?.contains("Season Two Ep One") == true)
        val s1e1 = SubtitleRepository.extractSubtitleFromZipBytes(zip, season = 1, ep = 1)
        assertTrue(s1e1?.contains("Season One Ep One") == true)
    }

    @Test
    fun preservesPureDigitDialogueOnBlankLineOrEofWhileStrippingMissingBlankLineCueIndex() {
        val srt = "1\n00:00:01,000 --> 00:00:03,000\n42\n\n2\n00:00:04,000 --> 00:00:06,000\nMissing blank line\n3\n00:00:07,000 --> 00:00:09,000\n1999\n"
        val cues = SubtitleParser.parseToCues(srt, "digits.srt")
        assertEquals(3, cues.size)
        assertEquals("42", cues[0].text)
        assertEquals("Missing blank line", cues[1].text)
        assertEquals("1999", cues[2].text)
    }

    @Test
    fun movieCompletedThresholdOnlyRemovesMoviesAtOrAbove99Percent() {
        assertTrue(EnigmaPreferences.isMovieCompletedForHistory("movie", 7128L, 7200L))
        assertTrue(EnigmaPreferences.isMovieCompletedForHistory("movie", 7200L, 7200L))
        assertFalse(EnigmaPreferences.isMovieCompletedForHistory("movie", 7127L, 7200L))
        assertFalse(EnigmaPreferences.isMovieCompletedForHistory("movie", 5000L, 7200L))
        assertFalse(EnigmaPreferences.isMovieCompletedForHistory("movie", 60L, 60L))
        assertFalse(EnigmaPreferences.isMovieCompletedForHistory("tv", 1435L, 1440L))
        assertFalse(EnigmaPreferences.isMovieCompletedForHistory("anime", 1439L, 1440L))
    }

    @Test
    fun negativeBakeOffsetDropsPreZeroCuesAndCapsSimultaneousLines() {
        val raw = listOf(
            SubtitleCue(1.69, 6.45, "Pada awalnya, Tuhan menciptakan manusia"),
            SubtitleCue(7.05, 11.44, "Tuhan membagikan kekuatan-Nya"),
            SubtitleCue(46.30, 51.15, "Saya harap kamu mati, manusia!"),
            SubtitleCue(55.00, 60.00, "Masuk ke adegan berikutnya")
        )
        val baked = SubtitleParser.bakeCueAlignment(rawCues = raw, bakeScale = 1.0, bakeOffset = -52.0)
        // Cues ending <= 52.05s must be dropped rather than clamped into [0.0, 0.15]
        assertEquals(1, baked.size)
        assertEquals(3.0, baked[0].start, 0.01)
        assertEquals(8.0, baked[0].end, 0.01)
        assertEquals("Masuk ke adegan berikutnya", baked[0].text)

        // At t = 0.0 no cue should stack or render
        val atZero = EnigmaPlayerController.selectActiveSubtitleCueText(
            cues = baked,
            posSec = 0.0,
            syncRate = 1.0,
            syncOffsetSec = 0.0
        )
        assertEquals("", atZero)

        // Genuine simultaneous overlapping cues must be capped to at most 3 cues / 4 lines
        val overlapping = (1..8).map { idx ->
            SubtitleCue(10.0, 14.0, "Baris $idx")
        }
        val capped = EnigmaPlayerController.selectActiveSubtitleCueText(
            cues = overlapping,
            posSec = 12.0,
            syncRate = 1.0,
            syncOffsetSec = 0.0
        )
        assertEquals("Baris 5\nBaris 6\nBaris 7\nBaris 8".lines().takeLast(3).joinToString("\n"), capped)
        assertTrue(capped.lines().size <= 4)
    }
}
