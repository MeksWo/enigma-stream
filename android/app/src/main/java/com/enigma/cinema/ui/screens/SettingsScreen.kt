package com.enigma.cinema.ui.screens

import android.content.Intent
import android.net.Uri
import android.os.Build
import android.widget.Toast
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.AutoAwesome
import androidx.compose.material.icons.rounded.BugReport
import androidx.compose.material.icons.rounded.DeleteSweep
import androidx.compose.material.icons.rounded.Equalizer
import androidx.compose.material.icons.rounded.OpenInNew
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.RestartAlt
import androidx.compose.material.icons.rounded.SdStorage
import androidx.compose.material.icons.rounded.Subtitles
import androidx.compose.material.icons.rounded.SystemUpdate
import androidx.compose.material.icons.rounded.Tune
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.enigma.cinema.BuildConfig
import com.enigma.cinema.EnigmaApp
import com.enigma.cinema.core.model.EnigmaPrefs
import com.enigma.cinema.core.model.HistoryItem
import com.enigma.cinema.core.model.MediaItem
import com.enigma.cinema.ui.SettingsUiState
import com.enigma.cinema.ui.theme.EnigmaColors
import java.util.Locale
import kotlin.math.roundToInt
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Composable
fun SettingsScreen(
    prefs: EnigmaPrefs,
    settingsState: SettingsUiState,
    favorites: List<MediaItem>,
    history: List<HistoryItem>,
    onUpdatePrefs: ((EnigmaPrefs) -> EnigmaPrefs) -> Unit,
    onClearCache: () -> Unit,
    onClearHistory: () -> Unit,
    onClearSubSyncs: () -> Unit,
    onResetAll: () -> Unit,
    onCheckUpdate: () -> Unit
) {
    val ctx = LocalContext.current
    val clipboard = LocalClipboardManager.current
    val scope = rememberCoroutineScope()
    var crashLogText by remember { mutableStateOf<String?>(null) }
    LaunchedEffect(Unit) {
        crashLogText = withContext(Dispatchers.IO) { EnigmaApp.instance.readCombinedDiagnosticLog() }
    }

    Box(modifier = Modifier.fillMaxSize().background(EnigmaColors.Bg)) {
        LazyColumn(
            modifier = Modifier.fillMaxSize(),
            contentPadding = PaddingValues(top = 12.dp, bottom = 40.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp)
        ) {
            item {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Text(
                        text = "Pengaturan & Preferensi",
                        style = MaterialTheme.typography.headlineSmall,
                        fontWeight = FontWeight.ExtraBold,
                        color = Color.White
                    )
                    Text(
                        text = "Atur kualitas video 1080p, mesin anti-freeze, pemrosesan audio sinema, sinkronisasi subtitle, dan kenyamanan menonton.",
                        style = MaterialTheme.typography.bodySmall,
                        color = EnigmaColors.TextSecondary
                    )
                    Surface(
                        color = Color(0xFF10B981).copy(alpha = 0.14f),
                        shape = RoundedCornerShape(20.dp),
                        border = BorderStroke(1.dp, Color(0xFF10B981).copy(alpha = 0.4f))
                    ) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            modifier = Modifier.padding(horizontal = 12.dp, vertical = 5.dp),
                            horizontalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            Box(
                                modifier = Modifier
                                    .size(8.dp)
                                    .clip(CircleShape)
                                    .background(Color(0xFF10B981))
                            )
                            Text(
                                text = "Sistem Siap • v${BuildConfig.VERSION_NAME}",
                                fontSize = 11.sp,
                                fontWeight = FontWeight.Bold,
                                color = Color(0xFF10B981)
                            )
                        }
                    }
                }
            }

            val crashLog = crashLogText
            if (!crashLog.isNullOrBlank()) {
                item {
                    SettingsCard(
                        icon = Icons.Rounded.BugReport,
                        title = "Log Diagnostik & Error Terakhir",
                        subtitle = "Log playback, DoH, subtitle sync, & crash tersimpan lokal."
                    ) {
                        Text(
                            text = crashLog.takeLast(1200),
                            fontFamily = FontFamily.Monospace,
                            fontSize = 11.sp,
                            color = Color(0xFFFCA5A5),
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(6.dp))
                                .background(EnigmaColors.BgAlt)
                                .padding(10.dp)
                        )
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            OutlinedButton(
                                onClick = {
                                    clipboard.setText(AnnotatedString(crashLog))
                                    Toast.makeText(ctx, "Log disalin ke clipboard", Toast.LENGTH_SHORT).show()
                                },
                                shape = RoundedCornerShape(6.dp)
                            ) {
                                Text("Salin Log")
                            }
                            OutlinedButton(
                                onClick = {
                                    scope.launch {
                                        crashLogText = withContext(Dispatchers.IO) {
                                            EnigmaApp.instance.readCombinedDiagnosticLog()
                                        }
                                    }
                                },
                                shape = RoundedCornerShape(6.dp)
                            ) {
                                Text("Muat Ulang")
                            }
                            OutlinedButton(
                                onClick = {
                                    EnigmaApp.instance.clearLastCrashLog()
                                    crashLogText = null
                                },
                                shape = RoundedCornerShape(6.dp)
                            ) {
                                Text("Hapus Log")
                            }
                        }
                    }
                }
            }

            // 1. Video, Anti-Freeze & Visual
            item {
                SettingsCard(
                    icon = Icons.Rounded.AutoAwesome,
                    title = "Video, Anti-Freeze & Visual",
                    subtitle = "Kunci resolusi awal sebelum memutar dan atur ketahanan buffer serta filter warna."
                ) {
                    SettingsOptionChipsRow(
                        title = "Resolusi Default Streaming",
                        desc = "Jika tersedia, pilih resolusi tertinggi sebelum segmen pertama diputar.",
                        selected = prefs.qualityPref,
                        options = listOf(
                            "1080p" to "1080p Full HD",
                            "max" to "Max / 4K",
                            "720p" to "720p HD",
                            "auto" to "Auto Adaptif"
                        ),
                        onSelect = { q -> onUpdatePrefs { it.copy(qualityPref = q) } }
                    )
                    SettingsOptionChipsRow(
                        title = "Mode Buffer & Anti-Freeze",
                        desc = "Perbesar cadangan segmen untuk mencegah tayangan macet.",
                        selected = prefs.bufferMode,
                        options = listOf(
                            "stable" to "Stabil (28s)",
                            "normal" to "Seimbang (20s)",
                            "lite" to "Cepat (12s)"
                        ),
                        onSelect = { b -> onUpdatePrefs { it.copy(bufferMode = b) } }
                    )
                    SettingsOptionChipsRow(
                        title = "Profil Gambar & Kecerahan Video",
                        desc = "Sesuaikan kontras, saturasi warna, atau kecerahan secara langsung.",
                        selected = prefs.pictureMode,
                        options = listOf(
                            "cinema" to "Sinema Asli",
                            "vivid" to "Vivid (+10%)",
                            "bright" to "Terang (+18%)",
                            "night" to "Mode Malam"
                        ),
                        onSelect = { m -> onUpdatePrefs { it.copy(pictureMode = m) } }
                    )
                    SettingsOptionChipsRow(
                        title = "GPU Video Upscaler (Anime4K & CAS)",
                        desc = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                            "Teknologi real-time shader Nuvio Anime4K & AMD CAS untuk rekonstruksi garis anime & ketajaman film."
                        } else {
                            "Memerlukan Android 13+ (RuntimeShader). Perangkat ini (Android ${Build.VERSION.RELEASE}) memakai profil gambar standar."
                        },
                        selected = prefs.upscalerMode,
                        options = listOf(
                            "off" to "Mati (Native)",
                            "anime4k_fast" to "Anime4K Fast",
                            "anime4k_line" to "Anime4K Line",
                            "anime4k_sharp" to "Anime4K Sharp",
                            "cas_ultra" to "FidelityFX CAS"
                        ),
                        onSelect = { m -> onUpdatePrefs { it.copy(upscalerMode = m) } }
                    )
                    SettingsToggleRow(
                        title = "Tampilkan Info Resolusi Asli (HUD)",
                        desc = "Tampilkan piksel terdecode (mis. 1920×1080), buffer, dan profil DSP di sudut pemutar.",
                        checked = prefs.statsHud,
                        onCheckedChange = { v -> onUpdatePrefs { it.copy(statsHud = v) } }
                    )
                }
            }

            // 2. Kualitas Audio & DSP Engine
            item {
                SettingsCard(
                    icon = Icons.Rounded.Equalizer,
                    title = "Kualitas Audio & DSP Engine",
                    subtitle = "Ekualiser PCM 5-Band & Compressor real-time langsung di jalur audio ExoPlayer."
                ) {
                    SettingsOptionChipsRow(
                        title = "Profil Ekualiser Audio",
                        desc = "Sempurnakan suara dialog bawaan stream yang datar atau mendem.",
                        selected = prefs.audioProfile,
                        options = listOf(
                            "cinema" to "Cinema Clarity",
                            "vocal" to "Vocal DSP",
                            "bass" to "Bass Dinamis",
                            "night" to "Mode Malam",
                            "original" to "Original Flat"
                        ),
                        onSelect = { p -> onUpdatePrefs { it.copy(audioProfile = p) } }
                    )
                    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text("Penguat Volume Master (Boost)", style = MaterialTheme.typography.titleMedium, color = Color.White)
                            Text(
                                text = "${(prefs.audioBoost * 100).roundToInt()}% (${String.format(Locale.US, "%.1fx", prefs.audioBoost)})",
                                style = MaterialTheme.typography.labelLarge,
                                color = EnigmaColors.Primary
                            )
                        }
                        Slider(
                            value = prefs.audioBoost,
                            onValueChange = { v ->
                                val snapped = (v * 10f).roundToInt() / 10f
                                onUpdatePrefs { it.copy(audioBoost = snapped.coerceIn(0.8f, 1.5f)) }
                            },
                            valueRange = 0.8f..1.5f,
                            steps = 6,
                            colors = SliderDefaults.colors(
                                thumbColor = EnigmaColors.Primary,
                                activeTrackColor = EnigmaColors.Primary
                            )
                        )
                    }
                    SettingsToggleRow(
                        title = "Normalisasi Volume Otomatis (Compressor)",
                        desc = "Angkat suara dialog pelan dan jaga ledakan keras tetap nyaman.",
                        checked = prefs.audioNorm,
                        onCheckedChange = { v -> onUpdatePrefs { it.copy(audioNorm = v) } }
                    )
                }
            }

            // 3. Subtitle & Sinkronisasi
            item {
                SettingsCard(
                    icon = Icons.Rounded.Subtitles,
                    title = "Subtitle & Sinkronisasi",
                    subtitle = "Atur prioritas sumber otomatis, Acoustic Sync, ukuran, dan tampilan teks."
                ) {
                    SettingsOptionChipsRow(
                        title = "Prioritas Auto-Subtitle",
                        desc = "Pada Anime, terjemahan sub bawaan server sering paling sinkron.",
                        selected = prefs.subPriority,
                        options = listOf(
                            "smart" to "Otomatis Smart",
                            "provider" to "Bawaan Sumber",
                            "opensub" to "OpenSubtitles",
                            "off" to "Nonaktif"
                        ),
                        onSelect = { s -> onUpdatePrefs { it.copy(subPriority = s) } }
                    )
                    SettingsOptionChipsRow(
                        title = "Ukuran Teks Subtitle",
                        desc = "Ukuran huruf dialog di layar pemutar.",
                        selected = prefs.subSize,
                        options = listOf("sm" to "S", "md" to "M (Standar)", "lg" to "L", "xl" to "XL"),
                        onSelect = { s -> onUpdatePrefs { it.copy(subSize = s) } }
                    )
                    SettingsOptionChipsRow(
                        title = "Gaya Latar Belakang",
                        desc = "Pilih tanpa kotak (bayangan bersih) atau kotak gelap.",
                        selected = prefs.subStyle,
                        options = listOf("box" to "Kotak Transparan", "shadow" to "Bayangan Bersih", "solid" to "Hitam Solid"),
                        onSelect = { s -> onUpdatePrefs { it.copy(subStyle = s) } }
                    )
                    SettingsOptionChipsRow(
                        title = "Posisi Ketinggian Subtitle",
                        desc = "Atur posisi vertikal agar tidak menutupi HUD atau teks bawah.",
                        selected = prefs.subPosition,
                        options = listOf("low" to "Bawah", "mid" to "Tengah Bawah", "high" to "Tinggi"),
                        onSelect = { p -> onUpdatePrefs { it.copy(subPosition = p) } }
                    )
                }
            }

            // 4. Kenyamanan Menonton & Kontrol
            item {
                SettingsCard(
                    icon = Icons.Rounded.Tune,
                    title = "Kenyamanan Menonton & Gestur",
                    subtitle = "Otomatisasi episode, posisi terakhir, dan gestur sentuh layar."
                ) {
                    SettingsOptionChipsRow(
                        title = "Auto-Hide Bilah Kontrol",
                        desc = "Durasi sebelum tombol pemutar tersembunyi otomatis.",
                        selected = prefs.autoHideDurationMs.toString(),
                        options = listOf(
                            "2000" to "2.0 dtk",
                            "3500" to "3.5 dtk (Default)",
                            "6000" to "6.0 dtk",
                            "-1" to "Manual Tap"
                        ),
                        onSelect = { d -> onUpdatePrefs { it.copy(autoHideDurationMs = d.toLongOrNull() ?: 3500L) } }
                    )
                    SettingsToggleRow(
                        title = "Otomatis Lewati Intro (Anime)",
                        desc = "Langsung lompati opening anime 85 detik saat tersedia.",
                        checked = prefs.autoSkipIntro,
                        onCheckedChange = { v -> onUpdatePrefs { it.copy(autoSkipIntro = v) } }
                    )
                    SettingsToggleRow(
                        title = "Putar Episode Berikutnya Otomatis",
                        desc = "Tampilkan hitung mundur 5 detik ke episode selanjutnya di akhir tayangan.",
                        checked = prefs.autoNextEp,
                        onCheckedChange = { v -> onUpdatePrefs { it.copy(autoNextEp = v) } }
                    )
                    SettingsToggleRow(
                        title = "Lanjutkan Posisi Menonton (Auto-Resume)",
                        desc = "Ingat detik terakhir secara otomatis per judul dan episode.",
                        checked = prefs.autoResume,
                        onCheckedChange = { v -> onUpdatePrefs { it.copy(autoResume = v) } }
                    )
                    SettingsToggleRow(
                        title = "Gestur Layar Pemutar (Volume / Kecerahan / Double-Tap)",
                        desc = "Geser kiri untuk kecerahan, kanan untuk volume, ketuk 2x untuk maju/mundur 10s.",
                        checked = prefs.gestures,
                        onCheckedChange = { v -> onUpdatePrefs { it.copy(gestures = v) } }
                    )
                }
            }

            // 5. Penyimpanan, Cache & Sync
            item {
                SettingsCard(
                    icon = Icons.Rounded.SdStorage,
                    title = "Penyimpanan, Cache & Sync",
                    subtitle = "Kelola cache poster/torrent, riwayat menonton, dan offset subtitle tersimpan."
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        StatBadgeBox("Cache Lokal", settingsState.cacheSizeMb, Modifier.weight(1f))
                        StatBadgeBox("Offset Sync", "${settingsState.savedSubSyncCount} Judul", Modifier.weight(1f))
                        StatBadgeBox("Koleksi", "${favorites.size} Fav • ${history.size} Riw", Modifier.weight(1f))
                    }
                    Button(
                        onClick = onClearCache,
                        colors = ButtonDefaults.buttonColors(containerColor = EnigmaColors.Primary),
                        shape = RoundedCornerShape(9.dp),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Icon(Icons.Rounded.DeleteSweep, contentDescription = null, modifier = Modifier.size(18.dp))
                        Spacer(Modifier.width(6.dp))
                        Text("Bersihkan Seluruh Cache Streaming & Poster", color = Color.White)
                    }
                    OutlinedButton(
                        onClick = onClearHistory,
                        shape = RoundedCornerShape(9.dp),
                        border = BorderStroke(1.dp, EnigmaColors.BorderSubtle),
                        colors = ButtonDefaults.outlinedButtonColors(contentColor = Color.White),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Text("Kosongkan Riwayat Tontonan")
                    }
                    OutlinedButton(
                        onClick = onClearSubSyncs,
                        shape = RoundedCornerShape(9.dp),
                        border = BorderStroke(1.dp, EnigmaColors.BorderSubtle),
                        colors = ButtonDefaults.outlinedButtonColors(contentColor = Color.White),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Text("Reset Offset Sync Subtitle Tersimpan")
                    }
                    OutlinedButton(
                        onClick = onResetAll,
                        shape = RoundedCornerShape(9.dp),
                        border = BorderStroke(1.dp, Color(0xFFFF6B6B).copy(alpha = 0.45f)),
                        colors = ButtonDefaults.outlinedButtonColors(contentColor = Color(0xFFFF6B6B)),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Icon(Icons.Rounded.RestartAlt, contentDescription = null, modifier = Modifier.size(18.dp))
                        Spacer(Modifier.width(6.dp))
                        Text("Reset Seluruh Pengaturan ke Standar")
                    }
                }
            }

            // 6. Sistem & Pembaruan Aplikasi
            item {
                SettingsCard(
                    icon = Icons.Rounded.SystemUpdate,
                    title = "Sistem & Pembaruan Aplikasi",
                    subtitle = "Informasi versi aktif ENIGMA Cinema Mobile serta pemeriksaan pembaruan APK."
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column {
                            Text("ENIGMA Cinema Mobile", style = MaterialTheme.typography.titleMedium, color = Color.White)
                            Text(
                                "Versi ${BuildConfig.VERSION_NAME} • Native Android (FFmpeg + P2P)",
                                style = MaterialTheme.typography.bodyMedium,
                                color = EnigmaColors.TextSecondary
                            )
                        }
                        Surface(color = EnigmaColors.Primary.copy(alpha = 0.16f), shape = RoundedCornerShape(6.dp)) {
                            Text(
                                "v${BuildConfig.VERSION_NAME}",
                                style = MaterialTheme.typography.labelLarge,
                                color = EnigmaColors.PrimaryHover,
                                modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp)
                            )
                        }
                    }

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        Button(
                            onClick = onCheckUpdate,
                            enabled = !settingsState.isCheckingUpdate,
                            colors = ButtonDefaults.buttonColors(containerColor = EnigmaColors.BgCardHover),
                            shape = RoundedCornerShape(9.dp),
                            modifier = Modifier.weight(1f)
                        ) {
                            if (settingsState.isCheckingUpdate) {
                                CircularProgressIndicator(
                                    modifier = Modifier.size(16.dp),
                                    strokeWidth = 2.dp,
                                    color = Color.White
                                )
                            } else {
                                Icon(Icons.Rounded.Refresh, contentDescription = null, modifier = Modifier.size(18.dp), tint = Color.White)
                            }
                            Spacer(Modifier.width(6.dp))
                            Text("Periksa Pembaruan", color = Color.White)
                        }

                        OutlinedButton(
                            onClick = {
                                runCatching {
                                    ctx.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("https://enigmastream.my.id")))
                                }
                            },
                            shape = RoundedCornerShape(9.dp),
                            border = BorderStroke(1.dp, EnigmaColors.BorderSubtle),
                            colors = ButtonDefaults.outlinedButtonColors(contentColor = Color.White)
                        ) {
                            Text("Website")
                            Spacer(Modifier.width(4.dp))
                            Icon(Icons.Rounded.OpenInNew, contentDescription = null, modifier = Modifier.size(15.dp))
                        }
                    }

                    settingsState.updateInfo?.let { info ->
                        Surface(
                            color = EnigmaColors.BgAlt,
                            shape = RoundedCornerShape(8.dp),
                            border = BorderStroke(1.dp, EnigmaColors.BorderSubtle),
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable {
                                    runCatching {
                                        ctx.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(info.downloadUrl)))
                                    }
                                }
                        ) {
                            Text(
                                text = info.message,
                                style = MaterialTheme.typography.bodyMedium,
                                color = if (info.hasUpdate) EnigmaColors.SuccessGreen else EnigmaColors.TextSecondary,
                                modifier = Modifier.padding(10.dp)
                            )
                        }
                    }
                }
            }
        }

        settingsState.feedbackToast?.let { msg ->
            Surface(
                color = EnigmaColors.SurfaceElevated,
                shape = RoundedCornerShape(10.dp),
                border = BorderStroke(1.dp, EnigmaColors.Primary.copy(alpha = 0.5f)),
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .padding(16.dp)
            ) {
                Text(
                    text = msg,
                    style = MaterialTheme.typography.labelLarge,
                    color = Color.White,
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 10.dp)
                )
            }
        }
    }
}

@Composable
private fun SettingsCard(
    icon: ImageVector,
    title: String,
    subtitle: String,
    content: @Composable () -> Unit
) {
    Surface(
        color = EnigmaColors.BgCard,
        shape = RoundedCornerShape(14.dp),
        border = BorderStroke(1.dp, EnigmaColors.BorderSubtle),
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp)
    ) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp)
        ) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                Box(
                    contentAlignment = Alignment.Center,
                    modifier = Modifier
                        .size(38.dp)
                        .clip(RoundedCornerShape(10.dp))
                        .background(EnigmaColors.Primary.copy(alpha = 0.14f))
                ) {
                    Icon(icon, contentDescription = null, tint = EnigmaColors.Primary, modifier = Modifier.size(20.dp))
                }
                Column(modifier = Modifier.weight(1f)) {
                    Text(title, style = MaterialTheme.typography.titleMedium, color = Color.White)
                    Text(subtitle, style = MaterialTheme.typography.bodyMedium, color = EnigmaColors.TextMuted)
                }
            }
            content()
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun SettingsOptionChipsRow(
    title: String,
    desc: String,
    selected: String,
    options: List<Pair<String, String>>,
    onSelect: (String) -> Unit
) {
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Text(title, style = MaterialTheme.typography.titleMedium, color = Color.White)
        Text(desc, style = MaterialTheme.typography.bodyMedium, color = EnigmaColors.TextSecondary)
        FlowRow(
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            options.forEach { (key, label) ->
                val act = selected == key
                Surface(
                    color = if (act) EnigmaColors.Primary else EnigmaColors.BgAlt,
                    shape = RoundedCornerShape(8.dp),
                    border = BorderStroke(1.dp, if (act) EnigmaColors.Primary else EnigmaColors.BorderSubtle),
                    modifier = Modifier
                        .clip(RoundedCornerShape(8.dp))
                        .clickable { onSelect(key) }
                ) {
                    Text(
                        text = label,
                        style = MaterialTheme.typography.labelLarge,
                        color = if (act) Color.White else EnigmaColors.TextSecondary,
                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 7.dp)
                    )
                }
            }
        }
    }
}

@Composable
private fun SettingsToggleRow(
    title: String,
    desc: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable { onCheckedChange(!checked) },
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
    ) {
        Column(modifier = Modifier.weight(1f).padding(end = 12.dp)) {
            Text(title, style = MaterialTheme.typography.titleMedium, color = Color.White)
            Text(desc, style = MaterialTheme.typography.bodyMedium, color = EnigmaColors.TextSecondary)
        }
        Switch(
            checked = checked,
            onCheckedChange = onCheckedChange,
            colors = SwitchDefaults.colors(
                checkedThumbColor = Color.White,
                checkedTrackColor = EnigmaColors.Primary,
                uncheckedTrackColor = EnigmaColors.BgAlt
            )
        )
    }
}

@Composable
private fun StatBadgeBox(label: String, value: String, modifier: Modifier = Modifier) {
    Surface(
        color = EnigmaColors.BgAlt,
        shape = RoundedCornerShape(10.dp),
        border = BorderStroke(1.dp, EnigmaColors.BorderSubtle),
        modifier = modifier
    ) {
        Column(modifier = Modifier.padding(10.dp)) {
            Text(label, style = MaterialTheme.typography.labelSmall, color = EnigmaColors.TextMuted)
            Spacer(Modifier.height(2.dp))
            Text(value, style = MaterialTheme.typography.labelLarge, color = Color.White)
        }
    }
}
