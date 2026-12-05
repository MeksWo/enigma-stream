package com.enigma.cinema

import android.content.ContextWrapper
import androidx.media3.common.C
import androidx.media3.common.audio.AudioProcessor
import com.enigma.cinema.core.network.EnigmaHttpClient
import com.enigma.cinema.engine.LocalMediaProxyServer
import com.enigma.cinema.engine.TorrentEngine
import com.enigma.cinema.player.EnigmaAudioProcessor
import com.enigma.cinema.ui.MainNavTab
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.URL
import java.net.URLEncoder
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.sin

class PlaybackSafetyAndProxyTest {

    @Test
    fun audioProcessorConcurrentConfigureAndFlushDoesNotCrashOrOverflow() {
        val proc = EnigmaAudioProcessor()
        proc.configureDsp("vocal", normOn = true, boost = 1.6f)
        val outFmt = proc.configure(AudioProcessor.AudioFormat(48000, 2, C.ENCODING_PCM_16BIT))
        assertEquals(48000, outFmt.sampleRate)
        proc.flush()

        val failure = AtomicReference<Throwable?>(null)
        val running = AtomicBoolean(true)

        val reconfigurer = thread(name = "dsp-reconfig") {
            val profiles = arrayOf("original", "cinema", "vocal", "night", "bass")
            var idx = 0
            try {
                while (running.get()) {
                    proc.configureDsp(profiles[idx % profiles.size], normOn = idx % 2 == 0, boost = 1.0f + (idx % 5) * 0.25f)
                    idx++
                    Thread.sleep(2)
                }
            } catch (t: Throwable) {
                failure.compareAndSet(null, t)
            }
        }

        try {
            val frames = 480
            val template = ByteBuffer.allocateDirect(frames * 4).order(ByteOrder.LITTLE_ENDIAN)
            for (i in 0 until frames) {
                val sample = (sin(2.0 * PI * 880.0 * i / 48000.0) * 28000.0).toInt().toShort()
                template.putShort(sample)
                template.putShort(sample)
            }
            template.flip()

            for (iter in 0 until 60) {
                val chunk = ByteBuffer.allocateDirect(frames * 4).order(ByteOrder.LITTLE_ENDIAN)
                template.rewind()
                chunk.put(template)
                chunk.flip()

                proc.queueInput(chunk)
                val outBuf = proc.getOutput().order(ByteOrder.LITTLE_ENDIAN)
                assertEquals(frames * 4, outBuf.remaining())
                while (outBuf.remaining() >= 2) {
                    val sample = abs(outBuf.short.toInt())
                    assertTrue("Expected clamped PCM output <= 32767, got $sample", sample <= 32767)
                }
                if (iter == 25) {
                    proc.flush()
                }
            }
        } finally {
            running.set(false)
            reconfigurer.join(2000)
        }

        val err = failure.get()
        assertTrue("Unexpected background DSP error: ${err?.stackTraceToString()}", err == null)
    }

    @Test
    fun localProxyRewritesHlsPlaylistAndSurvivesAbruptClientDisconnect() {
        val tempDir = Files.createTempDirectory("enigma_proxy_test").toFile()
        val serverErrors = AtomicReference<Throwable?>(null)
        val upstream = ServerSocket(0, 16, InetAddress.getByName("127.0.0.1"))
        val upstreamAlive = AtomicBoolean(true)

        val upstreamThread = thread(name = "fake-hls-upstream") {
            while (upstreamAlive.get()) {
                try {
                    val sock = upstream.accept()
                    thread(isDaemon = true) {
                        sock.use { client ->
                            val reader = client.getInputStream().bufferedReader()
                            val requestLine = reader.readLine().orEmpty()
                            while (true) {
                                val line = reader.readLine() ?: break
                                if (line.isEmpty()) break
                            }
                            val out = client.getOutputStream()
                            if (requestLine.contains("/playlist.m3u8")) {
                                val body = (
                                    "#EXTM3U\n" +
                                        "#EXT-X-VERSION:3\n" +
                                        "#EXT-X-TARGETDURATION:6\n" +
                                        "#EXTINF:6.0,\n" +
                                        "seg0.ts\n" +
                                        "#EXT-X-ENDLIST\n"
                                    ).toByteArray(Charsets.UTF_8)
                                val headers = (
                                    "HTTP/1.1 200 OK\r\n" +
                                        "Content-Type: application/vnd.apple.mpegurl\r\n" +
                                        "Content-Length: ${body.size}\r\n" +
                                        "Connection: close\r\n\r\n"
                                    ).toByteArray(Charsets.ISO_8859_1)
                                out.write(headers)
                                out.write(body)
                                out.flush()
                            } else {
                                val headers = (
                                    "HTTP/1.1 200 OK\r\n" +
                                        "Content-Type: video/mp4\r\n" +
                                        "Content-Length: 524288\r\n" +
                                        "Connection: close\r\n\r\n"
                                    ).toByteArray(Charsets.ISO_8859_1)
                                out.write(headers)
                                out.flush()
                                val block = ByteArray(16384) { 0x55 }
                                repeat(32) {
                                    out.write(block)
                                    out.flush()
                                    Thread.sleep(5)
                                }
                            }
                        }
                    }
                } catch (t: Throwable) {
                    if (upstreamAlive.get()) serverErrors.compareAndSet(null, t)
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
            assertTrue("Expected LocalMediaProxyServer to bind port > 0", proxy.port > 0)

            val playlistUpstreamUrl = "http://127.0.0.1:${upstream.localPort}/playlist.m3u8"
            val proxiedPlaylistUrl = proxy.registerHttpProxy(
                targetUrl = playlistUpstreamUrl,
                headers = mapOf("Referer" to "http://127.0.0.1/"),
                forceHls = false,
                origLang = "id"
            )
            assertTrue(proxiedPlaylistUrl.startsWith("http://127.0.0.1:${proxy.port}/proxy?hid="))

            // 1) HLS playlist must be fetched & rewritten through localhost with seg=1
            val conn1 = (URL(proxiedPlaylistUrl).openConnection() as HttpURLConnection).apply {
                connectTimeout = 5000
                readTimeout = 5000
            }
            val code1 = conn1.responseCode
            val m3u8Text = conn1.inputStream.bufferedReader().use { it.readText() }
            conn1.disconnect()

            assertEquals(200, code1)
            assertTrue("Expected rewritten #EXTM3U header", m3u8Text.startsWith("#EXTM3U"))
            val expectedSegUrlEncoded = URLEncoder.encode(
                "http://127.0.0.1:${upstream.localPort}/seg0.ts",
                Charsets.UTF_8.name()
            )
            assertTrue(
                "Expected segment rewritten to localhost proxy seg=1:\n$m3u8Text",
                m3u8Text.contains("http://127.0.0.1:${proxy.port}/proxy?hid=") &&
                    m3u8Text.contains(expectedSegUrlEncoded) &&
                    m3u8Text.contains("&seg=1")
            )

            // 2) Simulate ExoPlayer abrupt socket close mid-transfer (Broken pipe)
            val streamUpstreamUrl = "http://127.0.0.1:${upstream.localPort}/large.bin"
            val proxiedStreamUrl = proxy.registerHttpProxy(
                targetUrl = streamUpstreamUrl,
                headers = emptyMap(),
                forceHls = false,
                origLang = "id"
            )
            val parsed = URL(proxiedStreamUrl)
            Socket("127.0.0.1", proxy.port).use { rawSock ->
                val rawOut = rawSock.getOutputStream()
                rawOut.write(
                    "GET ${parsed.file} HTTP/1.1\r\nHost: 127.0.0.1:${proxy.port}\r\nConnection: close\r\n\r\n"
                        .toByteArray(Charsets.ISO_8859_1)
                )
                rawOut.flush()
                rawSock.getInputStream().read() // read first byte then immediately drop TCP socket
            }

            // 3) Verify proxy scope remained alive and handles subsequent request cleanly
            val conn2 = (URL(proxiedPlaylistUrl).openConnection() as HttpURLConnection).apply {
                connectTimeout = 5000
                readTimeout = 5000
            }
            val code2 = conn2.responseCode
            val m3u8AfterDisconnect = conn2.inputStream.bufferedReader().use { it.readText() }
            conn2.disconnect()

            assertEquals(200, code2)
            assertFalse(m3u8AfterDisconnect.isBlank())
            assertTrue("Unexpected upstream error: ${serverErrors.get()}", serverErrors.get() == null)
        } finally {
            upstreamAlive.set(false)
            runCatching { upstream.close() }
            proxy.stop()
            upstreamThread.join(1000)
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun mainNavTabMatchesEnigmaDesktopNavigationLabels() {
        assertEquals(
            listOf(
                "Beranda",
                "Anime",
                "Film Bioskop",
                "Drama Korea",
                "Series Barat",
                "Daftar Saya",
                "Riwayat",
                "Cari",
                "Pengaturan"
            ),
            MainNavTab.entries.map { it.label }
        )
    }

    @Test
    fun proxyHandlesSuffixRangeBytesMinusNAndEnforcesLoopbackFlag() {
        val payload = "0123456789ABCDEF".toByteArray(Charsets.US_ASCII)
        val tempDir = Files.createTempDirectory("enigma_suffix_range").toFile()
        val upstream = ServerSocket(0, 8, InetAddress.getByName("127.0.0.1"))
        val observedRange = AtomicReference<String?>(null)
        val alive = AtomicBoolean(true)

        val srvThread = thread(isDaemon = true) {
            try {
                while (alive.get()) {
                    val sock = upstream.accept()
                    val reader = sock.getInputStream().bufferedReader(Charsets.ISO_8859_1)
                    var reqRange: String? = null
                    while (true) {
                        val line = reader.readLine() ?: break
                        if (line.isEmpty()) break
                        if (line.startsWith("Range:", ignoreCase = true)) {
                            reqRange = line.substringAfter(':').trim()
                        }
                    }
                    observedRange.set(reqRange)
                    val out = sock.getOutputStream()
                    val suffixMatch = Regex("""^bytes=-(\d+)$""").find(reqRange.orEmpty())
                    if (suffixMatch != null) {
                        val n = suffixMatch.groupValues[1].toInt().coerceAtMost(payload.size)
                        val start = payload.size - n
                        val slice = payload.copyOfRange(start, payload.size)
                        out.write(
                            ("HTTP/1.1 206 Partial Content\r\n" +
                                "Content-Type: video/mp4\r\n" +
                                "Content-Range: bytes $start-${payload.size - 1}/${payload.size}\r\n" +
                                "Content-Length: ${slice.size}\r\n" +
                                "Connection: close\r\n\r\n").toByteArray(Charsets.US_ASCII)
                        )
                        out.write(slice)
                    } else {
                        out.write(
                            ("HTTP/1.1 200 OK\r\n" +
                                "Content-Type: video/mp4\r\n" +
                                "Content-Length: ${payload.size}\r\n" +
                                "Connection: close\r\n\r\n").toByteArray(Charsets.US_ASCII)
                        )
                        out.write(payload)
                    }
                    out.flush()
                    sock.close()
                }
            } catch (_: Throwable) {
            }
        }

        val testCtx = object : ContextWrapper(null) {
            override fun getFilesDir(): File = tempDir
        }
        val http = EnigmaHttpClient(File(tempDir, "http_cache").apply { mkdirs() })
        val proxy = LocalMediaProxyServer(http, TorrentEngine(testCtx))
        try {
            val targetUrl = "http://127.0.0.1:${upstream.localPort}/clip.mp4"
            val proxiedUrl = proxy.registerHttpProxy(targetUrl, emptyMap(), forceHls = false, origLang = "en")

            // Loopback upstream must be blocked by SSRF guard (400) until explicitly permitted, and invalid hid -> 403
            val blockedConn = (URL(proxiedUrl).openConnection() as HttpURLConnection).apply {
                connectTimeout = 3000
                readTimeout = 3000
            }
            assertEquals(400, blockedConn.responseCode)
            blockedConn.disconnect()

            val bogusHidUrl = proxiedUrl.replace(Regex("hid=[^&]+"), "hid=invalid_token")
            val invalidHidConn = (URL(bogusHidUrl).openConnection() as HttpURLConnection).apply {
                connectTimeout = 3000
                readTimeout = 3000
            }
            assertEquals(403, invalidHidConn.responseCode)
            invalidHidConn.disconnect()

            proxy.allowLoopbackUpstreamForTest = true
            val rangeConn = (URL(proxiedUrl).openConnection() as HttpURLConnection).apply {
                connectTimeout = 3000
                readTimeout = 3000
                setRequestProperty("Range", "bytes=-6")
            }
            assertEquals(206, rangeConn.responseCode)
            assertEquals("bytes 10-15/16", rangeConn.getHeaderField("Content-Range"))
            assertEquals("bytes=-6", observedRange.get())
            val body = rangeConn.inputStream.use { it.readBytes().toString(Charsets.US_ASCII) }
            rangeConn.disconnect()
            assertEquals("ABCDEF", body)
        } finally {
            alive.set(false)
            runCatching { upstream.close() }
            proxy.stop()
            srvThread.join(1000)
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun torrentEngineFiltersDeadTrackersAndSizesRollingWindowCorrectly() {
        val magnet = "magnet:?xt=urn:btih:89599bf4dc369a3a8eca26411c5ccf922d78b486" +
            "&tr=udp%3A%2F%2Fopentracker.i2p.rocks%3A6969%2Fannounce" +
            "&tr=udp%3A%2F%2Ftracker.openbittorrent.com%3A6969%2Fannounce" +
            "&tr=udp%3A%2F%2Fexodus.desync.com%3A6969%2Fannounce" +
            "&tr=udp%3A%2F%2Fopen.demonii.com%3A1337%2Fannounce" +
            "&tr=udp%3A%2F%2Ftracker.torrent.eu.org%3A451%2Fannounce" +
            "&tr=https%3A%2F%2Flive.example.org%3A443%2Fannounce"
        val extracted = TorrentEngine.extractTrackersFromMagnet(magnet)
        assertFalse(extracted.any { it.contains("opentracker.i2p.rocks", ignoreCase = true) })
        assertFalse(extracted.any { it.contains("openbittorrent.com", ignoreCase = true) })
        assertFalse(extracted.any { it.contains("exodus.desync.com", ignoreCase = true) })
        assertTrue(extracted.any { it.contains("open.demonii.com", ignoreCase = true) })
        assertTrue(extracted.any { it.contains("tracker.torrent.eu.org", ignoreCase = true) })
        assertTrue(extracted.any { it.contains("live.example.org", ignoreCase = true) })

        val tempDir = Files.createTempDirectory("enigma_tor_window").toFile()
        val testCtx = object : ContextWrapper(null) {
            override fun getFilesDir(): File = tempDir
        }
        try {
            val engine = TorrentEngine(testCtx)
            assertEquals(5, engine.maxWindowAheadPieces(512 * 1024, isColdStart = true))
            assertEquals(5, engine.maxWindowAheadPieces(2 * 1024 * 1024, isColdStart = true))
            assertEquals(1, engine.maxWindowAheadPieces(8 * 1024 * 1024, isColdStart = true))

            assertEquals(16, engine.maxWindowAheadPieces(512 * 1024, isColdStart = false))
            assertEquals(12, engine.maxWindowAheadPieces(2 * 1024 * 1024, isColdStart = false))
            assertEquals(3, engine.maxWindowAheadPieces(8 * 1024 * 1024, isColdStart = false))
        } finally {
            tempDir.deleteRecursively()
        }

        // Verify compact bencode IPv4 peer parsing & HTML block-page rejection
        val peersBytes = byteArrayOf(
            185.toByte(), 159.toByte(), 158.toByte(), 111.toByte(), 0x1A, 0xE1.toByte(), // 185.159.158.111:6881
            127, 0, 0, 1, 0x1A, 0xE1.toByte(), // loopback skipped
            82.toByte(), 26.toByte(), 72.toByte(), 131.toByte(), 0x1A, 0xE2.toByte() // 82.26.72.131:6882
        )
        val bencode = "d8:intervali900e5:peers${peersBytes.size}:".toByteArray(Charsets.US_ASCII) +
            peersBytes + "e".toByteArray(Charsets.US_ASCII)
        val parsed = TorrentEngine.parseCompactPeersFromBencode(bencode)
        assertEquals(listOf("185.159.158.111" to 6881, "82.26.72.131" to 6882), parsed)
        assertEquals(emptyList<Pair<String, Int>>(), TorrentEngine.parseCompactPeersFromBencode("<!DOCTYPE html><html>403</html>".toByteArray()))
    }

    @Test
    fun localProxyRejectsIpv6AndPrivateSsrfTargets() {
        val tempDir = Files.createTempDirectory("enigma_ssrf_test").toFile()
        val testCtx = object : ContextWrapper(null) {
            override fun getFilesDir(): File = tempDir
        }
        try {
            val proxy = LocalMediaProxyServer(EnigmaHttpClient(tempDir), TorrentEngine(testCtx))
            proxy.allowLoopbackUpstreamForTest = false
            assertFalse(proxy.isAllowedProxyTargetUrl("http://[::1]:8080/"))
            assertFalse(proxy.isAllowedProxyTargetUrl("http://[::ffff:7f00:1]/"))
            assertFalse(proxy.isAllowedProxyTargetUrl("http://[fe80::1]/"))
            assertFalse(proxy.isAllowedProxyTargetUrl("http://100.64.0.1/"))
            assertFalse(proxy.isAllowedProxyTargetUrl("http://evil.localhost/"))
            assertTrue(proxy.isAllowedProxyTargetUrl("https://cdn.example.com/playlist.m3u8"))
        } finally {
            tempDir.deleteRecursively()
        }
    }
}
