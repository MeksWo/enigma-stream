package com.enigma.cinema.ui.screens

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.content.pm.ActivityInfo
import android.graphics.ColorMatrix
import android.graphics.ColorMatrixColorFilter
import android.graphics.RenderEffect
import android.media.AudioManager
import android.net.Uri
import android.os.Build
import android.provider.OpenableColumns
import android.view.SurfaceView
import android.view.TextureView
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.annotation.OptIn
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.displayCutout
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.rounded.AspectRatio
import androidx.compose.material.icons.rounded.Audiotrack
import androidx.compose.material.icons.rounded.AutoAwesome
import androidx.compose.material.icons.rounded.BrightnessHigh
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.Dns
import androidx.compose.material.icons.rounded.Forward10
import androidx.compose.material.icons.rounded.GraphicEq
import androidx.compose.material.icons.rounded.HighQuality
import androidx.compose.material.icons.rounded.Lock
import androidx.compose.material.icons.rounded.LockOpen
import androidx.compose.material.icons.rounded.Pause
import androidx.compose.material.icons.rounded.PictureInPictureAlt
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.Replay10
import androidx.compose.material.icons.rounded.Search
import androidx.compose.material.icons.rounded.SkipNext
import androidx.compose.material.icons.rounded.Subtitles
import androidx.compose.material.icons.rounded.Translate
import androidx.compose.material.icons.rounded.UploadFile
import androidx.compose.material.icons.rounded.VideoLibrary
import androidx.compose.material.icons.rounded.VolumeUp
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shadow
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.zIndex
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.media3.common.util.UnstableApi
import androidx.media3.ui.AspectRatioFrameLayout
import com.enigma.cinema.core.model.EnigmaPrefs
import com.enigma.cinema.core.model.SubtitleTrack
import com.enigma.cinema.engine.MediaInspector
import com.enigma.cinema.player.AudioTrackOption
import com.enigma.cinema.player.EnigmaPlayerController
import com.enigma.cinema.player.PlayerUiState
import com.enigma.cinema.player.VideoQualityTrackOption
import com.enigma.cinema.ui.theme.EnigmaColors
import com.enigma.cinema.ui.theme.PlusJakartaSans
import java.util.Locale
import kotlinx.coroutines.delay
import kotlin.math.abs
import kotlin.math.min
import kotlin.math.roundToInt

private enum class PlayerSheetType {
    NONE, SERVER, QUALITY, AUDIO, SUBTITLE, EPISODE
}

@OptIn(UnstableApi::class)
@Composable
fun PlayerScreen(
    controller: EnigmaPlayerController,
    state: PlayerUiState,
    prefs: EnigmaPrefs,
    isInPipMode: Boolean,
    isLocked: Boolean = false,
    onLockChange: (Boolean) -> Unit = {},
    onUpdatePrefs: ((EnigmaPrefs) -> EnigmaPrefs) -> Unit,
    onEnterPip: () -> Unit,
    onClose: () -> Unit
) {
    val context = LocalContext.current
    val view = LocalView.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val activity = remember(context) { context.findActivity() }
    val audioManager = remember(context) { context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager }

    var activeSheet by remember { mutableStateOf(PlayerSheetType.NONE) }
    var controlsVisible by remember { mutableStateOf(true) }
    var interactionNonce by remember { mutableIntStateOf(0) }
    var boxSize by remember { mutableStateOf(IntSize(1920, 1080)) }

    var gestureHudLabel by remember { mutableStateOf<String?>(null) }
    var gestureHudValue by remember { mutableFloatStateOf(0.5f) }
    var gestureIsVolume by remember { mutableStateOf(true) }
    var seekFlashLabel by remember { mutableStateOf<String?>(null) }

    var isScrubbing by remember { mutableStateOf(false) }
    var scrubPosMs by remember { mutableFloatStateOf(0f) }

    LaunchedEffect(isLocked) {
        if (isLocked && activeSheet != PlayerSheetType.NONE) {
            activeSheet = PlayerSheetType.NONE
        }
    }

    BackHandler(enabled = !isInPipMode && !isLocked && activeSheet != PlayerSheetType.NONE) {
        activeSheet = PlayerSheetType.NONE
    }

    // File picker for local .srt / .vtt / .ass subtitles
    val subFilePicker = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument()
    ) { uri: Uri? ->
        if (uri != null) {
            val display = queryDisplayName(context, uri) ?: "subtitle.srt"
            controller.importLocalSubtitle(context.contentResolver, uri, display)
            activeSheet = PlayerSheetType.NONE
        }
    }

    // Lock screen to sensor-landscape, enable short-edges notch cutout, & restore brightness/bars on exit
    DisposableEffect(activity, lifecycleOwner) {
        val window = activity?.window
        val prevOrient = runCatching { activity?.requestedOrientation }.getOrNull()
            ?: ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
        val prevBrightness = runCatching { window?.attributes?.screenBrightness }.getOrNull()
            ?: WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE
        val prevCutoutMode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            runCatching { window?.attributes?.layoutInDisplayCutoutMode }.getOrNull()
        } else null

        fun applyImmersiveMode() {
            runCatching {
                activity?.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
                if (window != null) {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                        val lp = window.attributes
                        lp.layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
                        window.attributes = lp
                    }
                    val ctrl = WindowCompat.getInsetsController(window, view)
                    ctrl.hide(WindowInsetsCompat.Type.systemBars())
                    ctrl.systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
                }
            }
        }
        applyImmersiveMode()

        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                applyImmersiveMode()
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)

        onDispose {
            lifecycleOwner.lifecycle.removeObserver(observer)
            runCatching {
                activity?.requestedOrientation = prevOrient
                if (window != null) {
                    val lp = window.attributes
                    lp.screenBrightness = prevBrightness
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P && prevCutoutMode != null) {
                        lp.layoutInDisplayCutoutMode = prevCutoutMode
                    }
                    window.attributes = lp
                    WindowCompat.getInsetsController(window, view).show(WindowInsetsCompat.Type.systemBars())
                }
            }
        }
    }

    // Auto-hide HUD timer
    LaunchedEffect(controlsVisible, interactionNonce, state.isPlaying, activeSheet, prefs.autoHideDurationMs) {
        if (!controlsVisible || activeSheet != PlayerSheetType.NONE || !state.isPlaying || prefs.autoHideDurationMs <= 0L) {
            return@LaunchedEffect
        }
        delay(prefs.autoHideDurationMs)
        controlsVisible = false
    }

    // Auto-dismiss gesture HUD & seek flash
    LaunchedEffect(gestureHudLabel) {
        if (gestureHudLabel != null) {
            delay(950L)
            gestureHudLabel = null
        }
    }
    LaunchedEffect(seekFlashLabel) {
        if (seekFlashLabel != null) {
            delay(750L)
            seekFlashLabel = null
        }
    }

    // SurfaceView by default (bypasses libhwui RenderThread for sharp zero-copy Hardware Composer frames & API 28 stability);
    // only allocate TextureView when an active non-default Picture color filter (API 31+) or GPU Upscaler (API 33+) is enabled.
    val hasColorFilter = Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
        prefs.pictureMode != "cinema" && prefs.pictureMode != "standard"
    val hasGpuUpscaler = Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
        prefs.upscalerMode != "off"
    val useTextureSurface = hasColorFilter || hasGpuUpscaler
    val surfaceView = remember(context) {
        SurfaceView(context).apply {
            layoutParams = ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
        }
    }
    val textureView = remember(context) {
        TextureView(context).apply {
            layoutParams = ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
        }
    }
    val aspectLayout = remember(context) {
        AspectRatioFrameLayout(context).apply {
            layoutParams = ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
        }
    }

    DisposableEffect(controller.player, state.playerRevision, useTextureSurface) {
        val exo = controller.player
        runCatching {
            if (useTextureSurface) {
                exo?.clearVideoSurfaceView(surfaceView)
                exo?.setVideoTextureView(textureView)
            } else {
                exo?.clearVideoTextureView(textureView)
                exo?.setVideoSurfaceView(surfaceView)
            }
        }
        onDispose {
            runCatching {
                exo?.clearVideoTextureView(textureView)
                exo?.clearVideoSurfaceView(surfaceView)
            }
        }
    }

    // Apply Resize Mode & Picture Mode filters live
    LaunchedEffect(state.videoWidth, state.videoHeight, state.videoPixelRatio, state.resizeMode, state.zoomToFill, prefs.pictureMode, prefs.upscalerMode, useTextureSurface) {
        runCatching {
            val safePar = if (state.videoPixelRatio > 0f && state.videoPixelRatio.isFinite()) state.videoPixelRatio else 1.0f
            if (state.videoWidth > 0 && state.videoHeight > 0) {
                aspectLayout.setAspectRatio((state.videoWidth.toFloat() * safePar) / state.videoHeight.toFloat())
            }
            // Let Media3 AspectRatioFrameLayout handle Fit (0), Zoom (1), and Stretch/Fill (2) natively without Compose constraint clamping.
            aspectLayout.resizeMode = when (state.resizeMode) {
                1 -> AspectRatioFrameLayout.RESIZE_MODE_ZOOM
                2 -> AspectRatioFrameLayout.RESIZE_MODE_FILL
                else -> AspectRatioFrameLayout.RESIZE_MODE_FIT
            }
            if (useTextureSurface && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                val eff = buildPictureRenderEffect(prefs.pictureMode, prefs.upscalerMode)
                textureView.setRenderEffect(eff)
            }
        }
    }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(Color.Black)
            .onSizeChanged { boxSize = it }
            .pointerInput(isLocked, prefs.gestures, activeSheet, isInPipMode) {
                if (isInPipMode) return@pointerInput
                detectTapGestures(
                    onTap = {
                        if (activeSheet != PlayerSheetType.NONE) {
                            activeSheet = PlayerSheetType.NONE
                        } else {
                            controlsVisible = !controlsVisible
                            interactionNonce++
                        }
                    },
                    onDoubleTap = { offset ->
                        if (isLocked || !prefs.gestures) return@detectTapGestures
                        if (offset.x < boxSize.width / 2f) {
                            controller.seekByMs(-10_000L)
                            seekFlashLabel = "« -10 detik"
                        } else {
                            controller.seekByMs(10_000L)
                            seekFlashLabel = "+10 detik »"
                        }
                        interactionNonce++
                    }
                )
            }
            .pointerInput(isLocked, prefs.gestures, activeSheet, isInPipMode) {
                if (isLocked || !prefs.gestures || activeSheet != PlayerSheetType.NONE || isInPipMode) {
                    return@pointerInput
                }
                var isRightSide = true
                var startVol = 0f
                var startBright = 0.5f
                val maxVol = runCatching {
                    audioManager?.getStreamMaxVolume(AudioManager.STREAM_MUSIC)?.coerceAtLeast(1)
                }.getOrNull() ?: 15

                detectVerticalDragGestures(
                    onDragStart = { startOffset ->
                        isRightSide = startOffset.x >= boxSize.width / 2f
                        startVol = runCatching {
                            (audioManager?.getStreamVolume(AudioManager.STREAM_MUSIC)?.toFloat() ?: 7f) / maxVol
                        }.getOrDefault(0.5f).coerceIn(0f, 1f)
                        val curB = runCatching { activity?.window?.attributes?.screenBrightness }.getOrNull() ?: 0.5f
                        startBright = if (curB < 0f || !curB.isFinite()) 0.5f else curB
                    },
                    onVerticalDrag = { _, dragAmount ->
                        val h = boxSize.height.coerceAtLeast(400).toFloat()
                        val delta = -dragAmount / (h * 0.72f)
                        if (isRightSide) {
                            startVol = (startVol + delta).coerceIn(0f, 1f)
                            val targetStep = (startVol * maxVol).roundToInt().coerceIn(0, maxVol)
                            runCatching {
                                audioManager?.setStreamVolume(AudioManager.STREAM_MUSIC, targetStep, 0)
                            }
                            gestureIsVolume = true
                            gestureHudValue = startVol
                            gestureHudLabel = "Volume ${(startVol * 100).roundToInt()}%"
                        } else {
                            startBright = (startBright + delta).coerceIn(0.05f, 1f)
                            runCatching {
                                activity?.window?.let { win ->
                                    val lp = win.attributes
                                    lp.screenBrightness = startBright
                                    win.attributes = lp
                                }
                            }
                            gestureIsVolume = false
                            gestureHudValue = startBright
                            gestureHudLabel = "Kecerahan ${(startBright * 100).roundToInt()}%"
                        }
                    }
                )
            }
    ) {
        // Video Rendering Surface (native AspectRatioFrameLayout handles Fit / proportional Zoom / Fill cleanly)
        Box(
            modifier = Modifier
                .fillMaxSize()
                .clipToBounds(),
            contentAlignment = Alignment.Center
        ) {
            AndroidView(
                factory = {
                    (aspectLayout.parent as? ViewGroup)?.removeView(aspectLayout)
                    aspectLayout
                },
                update = { view ->
                    val target = if (useTextureSurface) textureView else surfaceView
                    if (view.childCount != 1 || view.getChildAt(0) !== target) {
                        view.removeAllViews()
                        (target.parent as? ViewGroup)?.removeView(target)
                        view.addView(target)
                    }
                },
                modifier = Modifier.fillMaxSize()
            )
        }

        // Warm/Bright/Vivid fallback tint for API < 31
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) {
            when (prefs.pictureMode) {
                "night" -> Box(Modifier.fillMaxSize().background(Color(0x26FF9800)))
                "bright" -> Box(Modifier.fillMaxSize().background(Color(0x16FFFFFF)))
                "vivid" -> Box(Modifier.fillMaxSize().background(Color(0x12FFFFFF)))
            }
        }

        // Subtitle Overlay
        if (state.subtitleEnabled && state.activeSubtitleText.isNotBlank()) {
            val hudClearance = if (controlsVisible && !isInPipMode && !isLocked) 64.dp else 0.dp
            val bottomPad = when (prefs.subPosition) {
                "high" -> 124.dp + hudClearance
                "mid" -> 64.dp + hudClearance
                else -> 20.dp + hudClearance
            }
            val fontSize = when (prefs.subSize) {
                "sm" -> if (isInPipMode) 10.sp else 14.sp
                "lg" -> if (isInPipMode) 12.sp else 21.sp
                "xl" -> if (isInPipMode) 14.sp else 25.sp
                else -> if (isInPipMode) 11.sp else 17.sp
            }
            val boxBg = when (prefs.subStyle) {
                "shadow" -> Color.Transparent
                "solid" -> Color(0xEC000000)
                else -> Color(0xAA000000)
            }

            Box(
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .zIndex(5f)
                    .then(if (!isInPipMode) Modifier.windowInsetsPadding(WindowInsets.displayCutout) else Modifier)
                    .padding(horizontal = 24.dp, vertical = bottomPad)
            ) {
                Surface(
                    color = boxBg,
                    shape = RoundedCornerShape(6.dp)
                ) {
                    Text(
                        text = state.activeSubtitleText,
                        style = TextStyle(
                            fontFamily = PlusJakartaSans,
                            fontWeight = FontWeight.SemiBold,
                            fontSize = fontSize,
                            color = Color.White,
                            textAlign = TextAlign.Center,
                            shadow = Shadow(
                                color = Color.Black,
                                offset = Offset(1.5f, 1.5f),
                                blurRadius = if (prefs.subStyle == "shadow") 6f else 2f
                            )
                        ),
                        modifier = Modifier.padding(
                            horizontal = if (prefs.subStyle == "shadow") 4.dp else 12.dp,
                            vertical = if (prefs.subStyle == "shadow") 2.dp else 6.dp
                        )
                    )
                }
            }
        }

        // Everything below is hidden in Android PiP mode!
        if (!isInPipMode) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .windowInsetsPadding(WindowInsets.displayCutout)
            ) {
            // Stats HUD
            if (prefs.statsHud && state.statsHudText.isNotBlank()) {
                Surface(
                    color = Color.Black.copy(alpha = 0.62f),
                    shape = RoundedCornerShape(6.dp),
                    modifier = Modifier
                        .align(Alignment.TopStart)
                        .padding(start = 16.dp, top = if (controlsVisible) 58.dp else 14.dp)
                ) {
                    Text(
                        text = state.statsHudText,
                        style = MaterialTheme.typography.labelSmall,
                        color = EnigmaColors.SuccessGreen,
                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp)
                    )
                }
            }

            // Loading / Buffering indicator
            if ((state.isLoadingServers || state.isBuffering) && state.errorBanner == null) {
                Column(
                    modifier = Modifier.align(Alignment.Center),
                    horizontalAlignment = Alignment.CenterHorizontally
                ) {
                    CircularProgressIndicator(color = EnigmaColors.Primary, strokeWidth = 3.dp)
                    if (state.isLoadingServers) {
                        Spacer(Modifier.height(10.dp))
                        Surface(color = Color.Black.copy(alpha = 0.68f), shape = RoundedCornerShape(8.dp)) {
                            Text(
                                "Memverifikasi & memilih server tercepat...",
                                style = MaterialTheme.typography.labelLarge,
                                color = Color.White,
                                modifier = Modifier.padding(horizontal = 14.dp, vertical = 7.dp)
                            )
                        }
                    }
                }
            }

            // Gesture Brightness/Volume HUD
            gestureHudLabel?.let { lbl ->
                Surface(
                    color = Color.Black.copy(alpha = 0.72f),
                    shape = RoundedCornerShape(12.dp),
                    modifier = Modifier
                        .align(if (gestureIsVolume) Alignment.CenterEnd else Alignment.CenterStart)
                        .padding(horizontal = 28.dp)
                ) {
                    Column(
                        horizontalAlignment = Alignment.CenterHorizontally,
                        modifier = Modifier.padding(horizontal = 14.dp, vertical = 12.dp).width(96.dp)
                    ) {
                        Icon(
                            if (gestureIsVolume) Icons.Rounded.VolumeUp else Icons.Rounded.BrightnessHigh,
                            contentDescription = null,
                            tint = Color.White,
                            modifier = Modifier.size(22.dp)
                        )
                        Spacer(Modifier.height(6.dp))
                        LinearProgressIndicator(
                            progress = { gestureHudValue },
                            color = EnigmaColors.Primary,
                            trackColor = Color.White.copy(alpha = 0.25f),
                            modifier = Modifier.fillMaxWidth().height(5.dp).clip(RoundedCornerShape(3.dp))
                        )
                        Spacer(Modifier.height(4.dp))
                        Text(lbl, style = MaterialTheme.typography.labelSmall, color = Color.White)
                    }
                }
            }

            // Double-Tap Seek Ripple Label
            seekFlashLabel?.let { lbl ->
                Surface(
                    color = Color.Black.copy(alpha = 0.72f),
                    shape = RoundedCornerShape(20.dp),
                    modifier = Modifier.align(Alignment.Center).padding(bottom = 86.dp)
                ) {
                    Text(
                        lbl,
                        style = MaterialTheme.typography.titleMedium,
                        color = Color.White,
                        modifier = Modifier.padding(horizontal = 18.dp, vertical = 8.dp)
                    )
                }
            }

            // Skip Intro / Outro Floating Pill (smoothly glides as HUD fades out so it never clips over 00:00/duration)
            val skipBottomPad by animateDpAsState(
                targetValue = if (controlsVisible) 104.dp else 32.dp,
                label = "skipBottomPad"
            )
            if ((state.showSkipIntro || state.showSkipOutro) && !isLocked) {
                Column(
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                    horizontalAlignment = Alignment.End,
                    modifier = Modifier
                        .align(Alignment.BottomEnd)
                        .windowInsetsPadding(WindowInsets.displayCutout)
                        .padding(end = 20.dp, bottom = skipBottomPad)
                ) {
                    if (state.showSkipIntro) {
                        Button(
                            onClick = { controller.skipIntroNow() },
                            colors = ButtonDefaults.buttonColors(containerColor = Color.White.copy(alpha = 0.92f)),
                            shape = RoundedCornerShape(8.dp),
                            contentPadding = PaddingValues(horizontal = 14.dp, vertical = 8.dp)
                        ) {
                            Icon(Icons.Rounded.SkipNext, contentDescription = null, tint = Color.Black, modifier = Modifier.size(18.dp))
                            Spacer(Modifier.width(4.dp))
                            Text("Lewati Intro", style = MaterialTheme.typography.labelLarge, color = Color.Black)
                        }
                    }
                    if (state.showSkipOutro) {
                        Button(
                            onClick = { controller.skipOutroNow() },
                            colors = ButtonDefaults.buttonColors(containerColor = Color.White.copy(alpha = 0.92f)),
                            shape = RoundedCornerShape(8.dp),
                            contentPadding = PaddingValues(horizontal = 14.dp, vertical = 8.dp)
                        ) {
                            Icon(Icons.Rounded.SkipNext, contentDescription = null, tint = Color.Black, modifier = Modifier.size(18.dp))
                            Spacer(Modifier.width(4.dp))
                            Text("Lewati Outro", style = MaterialTheme.typography.labelLarge, color = Color.Black)
                        }
                    }
                }
            }

            // Next Episode 5s Countdown Card
            if (!isLocked) {
                state.nextEpCountdownSec?.let { sec ->
                    state.nextEpisodeAvailable?.let { nextEp ->
                        Surface(
                            color = EnigmaColors.BgCard.copy(alpha = 0.94f),
                            shape = RoundedCornerShape(12.dp),
                            border = BorderStroke(1.dp, EnigmaColors.Primary),
                            modifier = Modifier
                                .align(Alignment.BottomEnd)
                                .windowInsetsPadding(WindowInsets.displayCutout)
                                .padding(end = 20.dp, bottom = 92.dp)
                                .width(260.dp)
                        ) {
                            Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                Text(
                                    "Episode Berikutnya dalam ${sec}d",
                                    style = MaterialTheme.typography.labelLarge,
                                    color = EnigmaColors.Gold
                                )
                                Text(
                                    "Ep ${nextEp.episodeNumber} • ${nextEp.name}",
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = Color.White,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                    OutlinedButton(
                                        onClick = { controller.cancelNextEpisodeCountdown() },
                                        modifier = Modifier.weight(1f),
                                        contentPadding = PaddingValues(vertical = 4.dp)
                                    ) {
                                        Text("Batal", style = MaterialTheme.typography.labelMedium, color = EnigmaColors.TextSecondary)
                                    }
                                    Button(
                                        onClick = { controller.playNextEpisodeNow() },
                                        colors = ButtonDefaults.buttonColors(containerColor = EnigmaColors.Primary),
                                        modifier = Modifier.weight(1f),
                                        contentPadding = PaddingValues(vertical = 4.dp)
                                    ) {
                                        Text("Putar", style = MaterialTheme.typography.labelMedium, color = Color.White)
                                    }
                                }
                            }
                        }
                    }
                }
            }

            // Lock Screen Unlock Pill (Error Recovery Banner renders above Main HUD below)
            if (isLocked && controlsVisible) {
                Surface(
                    color = Color.Black.copy(alpha = 0.7f),
                    shape = RoundedCornerShape(24.dp),
                    border = BorderStroke(1.dp, Color.White.copy(alpha = 0.3f)),
                    modifier = Modifier
                        .align(Alignment.CenterStart)
                        .padding(20.dp)
                        .clip(RoundedCornerShape(24.dp))
                        .clickable {
                            onLockChange(false)
                            controlsVisible = true
                            interactionNonce++
                        }
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        modifier = Modifier.padding(horizontal = 14.dp, vertical = 9.dp)
                    ) {
                        Icon(Icons.Rounded.LockOpen, contentDescription = "Buka Kunci", tint = Color.White, modifier = Modifier.size(18.dp))
                        Spacer(Modifier.width(6.dp))
                        Text("Layar Terkunci • Ketuk Buka", style = MaterialTheme.typography.labelLarge, color = Color.White)
                    }
                }
            }

            // Main Cinema HUD Controls
            AnimatedVisibility(
                visible = controlsVisible && !isLocked && activeSheet == PlayerSheetType.NONE,
                enter = fadeIn(),
                exit = fadeOut(),
                modifier = Modifier.fillMaxSize()
            ) {
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .background(
                            androidx.compose.ui.graphics.Brush.verticalGradient(
                                colorStops = arrayOf(
                                    0.0f to Color.Black.copy(alpha = 0.78f),
                                    0.25f to Color.Black.copy(alpha = 0.24f),
                                    0.72f to Color.Black.copy(alpha = 0.24f),
                                    1.0f to Color.Black.copy(alpha = 0.84f)
                                )
                            )
                        )
                ) {
                    // Top Bar
                    Row(
                        modifier = Modifier
                            .align(Alignment.TopCenter)
                            .fillMaxWidth()
                            .windowInsetsPadding(WindowInsets.displayCutout)
                            .padding(horizontal = 14.dp, vertical = 10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(12.dp),
                            modifier = Modifier.weight(1f)
                        ) {
                            Surface(
                                onClick = onClose,
                                color = Color.White.copy(alpha = 0.1f),
                                shape = RoundedCornerShape(6.dp),
                                border = BorderStroke(1.dp, Color.White.copy(alpha = 0.18f))
                            ) {
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(5.dp),
                                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 7.dp)
                                ) {
                                    Icon(
                                        Icons.AutoMirrored.Rounded.ArrowBack,
                                        contentDescription = "Kembali",
                                        tint = Color.White,
                                        modifier = Modifier.size(16.dp)
                                    )
                                    Text(
                                        text = "Kembali",
                                        style = MaterialTheme.typography.labelLarge,
                                        color = Color.White,
                                        fontWeight = FontWeight.SemiBold
                                    )
                                }
                            }
                            Box(
                                modifier = Modifier
                                    .width(1.dp)
                                    .height(20.dp)
                                    .background(Color.White.copy(alpha = 0.22f))
                            )
                            Column(modifier = Modifier.padding(end = 12.dp)) {
                                Text(
                                    text = state.title,
                                    style = MaterialTheme.typography.titleMedium,
                                    color = Color.White,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                                if (state.episodeLabel.isNotBlank()) {
                                    Text(
                                        text = state.episodeLabel,
                                        style = MaterialTheme.typography.labelMedium,
                                        color = Color.White.copy(alpha = 0.85f),
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                }
                            }
                        }

                        Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                            val resizeLabel = when (state.resizeMode) {
                                1 -> "Zoom"
                                2 -> "Isi"
                                else -> "Fit"
                            }
                            Surface(
                                onClick = {
                                    controller.toggleZoomToFill()
                                    interactionNonce++
                                },
                                color = if (state.resizeMode != 0) EnigmaColors.Primary.copy(alpha = 0.25f) else Color.White.copy(alpha = 0.1f),
                                shape = RoundedCornerShape(6.dp),
                                border = BorderStroke(
                                    1.dp,
                                    if (state.resizeMode != 0) EnigmaColors.Primary else Color.White.copy(alpha = 0.18f)
                                )
                            ) {
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                                    modifier = Modifier.padding(horizontal = 8.dp, vertical = 6.dp)
                                ) {
                                    Icon(
                                        Icons.Rounded.AspectRatio,
                                        contentDescription = "Rasio Layar ($resizeLabel)",
                                        tint = if (state.resizeMode != 0) EnigmaColors.Primary else Color.White,
                                        modifier = Modifier.size(16.dp)
                                    )
                                    Text(
                                        text = resizeLabel,
                                        style = MaterialTheme.typography.labelSmall,
                                        color = Color.White,
                                        fontWeight = FontWeight.SemiBold
                                    )
                                }
                            }
                            IconButton(onClick = {
                                onLockChange(true)
                                controlsVisible = false
                            }) {
                                Icon(Icons.Rounded.Lock, contentDescription = "Kunci Layar", tint = Color.White)
                            }
                            IconButton(onClick = onEnterPip) {
                                Icon(Icons.Rounded.PictureInPictureAlt, contentDescription = "PiP", tint = Color.White)
                            }
                        }
                    }

                    // Center Playback Controls (hidden when loading servers or error banner is shown)
                    if (state.errorBanner == null && !state.isLoadingServers) {
                        Row(
                            modifier = Modifier.align(Alignment.Center),
                            horizontalArrangement = Arrangement.spacedBy(34.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            IconButton(
                                onClick = {
                                    controller.seekByMs(-10_000L)
                                    interactionNonce++
                                },
                                modifier = Modifier
                                    .size(52.dp)
                                    .clip(CircleShape)
                                    .background(Color.Black.copy(alpha = 0.45f))
                            ) {
                                Icon(Icons.Rounded.Replay10, contentDescription = "Mundur 10d", tint = Color.White, modifier = Modifier.size(30.dp))
                            }

                            IconButton(
                                onClick = {
                                    controller.togglePlayPause()
                                    interactionNonce++
                                },
                                modifier = Modifier
                                    .size(66.dp)
                                    .clip(CircleShape)
                                    .background(EnigmaColors.Primary.copy(alpha = 0.92f))
                            ) {
                                Icon(
                                    if (state.isPlaying) Icons.Rounded.Pause else Icons.Rounded.PlayArrow,
                                    contentDescription = "Play/Pause",
                                    tint = Color.White,
                                    modifier = Modifier.size(38.dp)
                                )
                            }

                            IconButton(
                                onClick = {
                                    controller.seekByMs(10_000L)
                                    interactionNonce++
                                },
                                modifier = Modifier
                                    .size(52.dp)
                                    .clip(CircleShape)
                                    .background(Color.Black.copy(alpha = 0.45f))
                            ) {
                                Icon(Icons.Rounded.Forward10, contentDescription = "Maju 10d", tint = Color.White, modifier = Modifier.size(30.dp))
                            }
                        }
                    }

                    // Bottom Scrubber & Quick Feature Pills
                    Column(
                        modifier = Modifier
                            .align(Alignment.BottomCenter)
                            .fillMaxWidth()
                            .windowInsetsPadding(WindowInsets.displayCutout)
                            .padding(horizontal = 16.dp, vertical = 10.dp)
                    ) {
                        val dur = state.durationMs.coerceAtLeast(1L).toFloat()
                        val rawShown = if (isScrubbing) scrubPosMs else state.currentPositionMs.toFloat()
                        val shownPos = if (rawShown.isFinite()) rawShown.coerceIn(0f, dur) else 0f

                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(10.dp),
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Text(
                                text = formatClockMs(shownPos.toLong()),
                                style = MaterialTheme.typography.labelMedium,
                                color = Color.White
                            )
                            Slider(
                                value = shownPos,
                                onValueChange = { v ->
                                    isScrubbing = true
                                    scrubPosMs = if (v.isFinite()) v.coerceIn(0f, dur) else 0f
                                    interactionNonce++
                                },
                                onValueChangeFinished = {
                                    isScrubbing = false
                                    controller.seekToMs(scrubPosMs.toLong().coerceIn(0L, state.durationMs.coerceAtLeast(0L)))
                                    interactionNonce++
                                },
                                valueRange = 0f..dur,
                                colors = SliderDefaults.colors(
                                    thumbColor = EnigmaColors.Primary,
                                    activeTrackColor = EnigmaColors.Primary,
                                    inactiveTrackColor = Color.White.copy(alpha = 0.25f)
                                ),
                                modifier = Modifier.weight(1f).height(26.dp)
                            )
                            Text(
                                text = formatClockMs(state.durationMs),
                                style = MaterialTheme.typography.labelMedium,
                                color = EnigmaColors.TextSecondary
                            )
                        }

                        LazyRow(
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            item {
                                val srvName = state.streams.getOrNull(state.activeStreamIndex)?.provider ?: "Server"
                                PlayerPillButton(Icons.Rounded.Dns, srvName, highlighted = false) {
                                    activeSheet = PlayerSheetType.SERVER
                                }
                            }
                            item {
                                val selQ = state.qualityTracks.firstOrNull { it.isSelected }?.label
                                val actualTier = if (state.videoWidth > 0 && state.videoHeight > 0) {
                                    MediaInspector.classifyVideoTierHeight(state.videoWidth, state.videoHeight)
                                } else 0
                                val qPillLabel = when {
                                    actualTier > 0 && state.selectedAutoQuality -> "Auto (${actualTier}p)"
                                    actualTier > 0 && selQ != null && !selQ.startsWith("${actualTier}p") -> "${actualTier}p (Asli)"
                                    state.selectedAutoQuality || selQ == null -> if (actualTier > 0) "${actualTier}p" else "Auto"
                                    else -> selQ
                                }
                                PlayerPillButton(
                                    Icons.Rounded.HighQuality,
                                    qPillLabel,
                                    highlighted = !state.selectedAutoQuality
                                ) {
                                    activeSheet = PlayerSheetType.QUALITY
                                }
                            }
                            item {
                                PlayerPillButton(
                                    Icons.Rounded.Audiotrack,
                                    "Audio (${prefs.audioProfile.replaceFirstChar { it.uppercase() }})",
                                    highlighted = prefs.audioProfile != "original"
                                ) {
                                    activeSheet = PlayerSheetType.AUDIO
                                }
                            }
                            item {
                                val curCand = state.streams.getOrNull(state.activeStreamIndex)
                                val isHardsub = EnigmaPlayerController.isHardsubStream(curCand)
                                val subText = when {
                                    isHardsub && !state.subtitleEnabled -> "Hardsub Indo"
                                    !state.subtitleEnabled -> "Sub: Off"
                                    state.acousticState.status in setOf("locked", "verified") -> "Sub Sync"
                                    state.activeSubtitleTrack != null -> "Sub: ${state.activeSubtitleTrack.sourceLabel}"
                                    else -> "Subtitle"
                                }
                                PlayerPillButton(
                                    Icons.Rounded.Subtitles,
                                    subText,
                                    highlighted = state.subtitleEnabled || isHardsub
                                ) {
                                    activeSheet = PlayerSheetType.SUBTITLE
                                }
                            }
                            if (state.episodes.isNotEmpty()) {
                                item {
                                    PlayerPillButton(
                                        Icons.Rounded.VideoLibrary,
                                        "Ep (${state.episodes.size})",
                                        highlighted = false
                                    ) {
                                        activeSheet = PlayerSheetType.EPISODE
                                    }
                                }
                            }
                            state.nextEpisodeAvailable?.let { nextEp ->
                                item {
                                    PlayerPillButton(
                                        Icons.Rounded.SkipNext,
                                        "Ep ${nextEp.episodeNumber} →",
                                        highlighted = true
                                    ) {
                                        controller.playNextEpisodeNow()
                                    }
                                }
                            }
                        }
                    }
                }
            }

            // Error Recovery Banner (always rendered above Main HUD Controls)
            state.errorBanner?.let { err ->
                Surface(
                    color = EnigmaColors.BgCard.copy(alpha = 0.95f),
                    shape = RoundedCornerShape(14.dp),
                    border = BorderStroke(1.dp, EnigmaColors.Primary),
                    modifier = Modifier
                        .align(Alignment.Center)
                        .padding(24.dp)
                        .widthIn(max = 340.dp)
                        .fillMaxWidth()
                ) {
                    Column(
                        modifier = Modifier.padding(18.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        Text("Koneksi Stream Bermasalah", style = MaterialTheme.typography.titleMedium, color = Color.White)
                        Text(err, style = MaterialTheme.typography.bodyMedium, color = EnigmaColors.TextSecondary, textAlign = TextAlign.Center)
                        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                            OutlinedButton(onClick = { activeSheet = PlayerSheetType.SERVER }) {
                                Text("Pilih Server", color = Color.White)
                            }
                            Button(
                                onClick = { controller.retryActiveServer() },
                                colors = ButtonDefaults.buttonColors(containerColor = EnigmaColors.Primary)
                            ) {
                                Icon(Icons.Rounded.Refresh, contentDescription = null, modifier = Modifier.size(16.dp))
                                Spacer(Modifier.width(4.dp))
                                Text("Coba Lagi", color = Color.White)
                            }
                        }
                    }
                }
            }

            // Player Modal Side Sheet (works cleanly in Landscape!)
            if (activeSheet != PlayerSheetType.NONE && !isLocked) {
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .background(Color.Black.copy(alpha = 0.55f))
                        .clickable { activeSheet = PlayerSheetType.NONE }
                ) {
                    Surface(
                        color = EnigmaColors.BgAlt.copy(alpha = 0.97f),
                        shape = RoundedCornerShape(topStart = 18.dp, bottomStart = 18.dp),
                        border = BorderStroke(1.dp, EnigmaColors.BorderSubtle),
                        modifier = Modifier
                            .align(Alignment.CenterEnd)
                            .fillMaxHeight()
                            .fillMaxWidth(0.56f)
                            .clickable(
                                interactionSource = remember { MutableInteractionSource() },
                                indication = null
                            ) {}
                    ) {
                        Column(modifier = Modifier.fillMaxSize().padding(14.dp)) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Text(
                                    text = when (activeSheet) {
                                        PlayerSheetType.SERVER -> "Pilih Server Streaming (${state.streams.size})"
                                        PlayerSheetType.QUALITY -> "Kualitas Video"
                                        PlayerSheetType.AUDIO -> "Audio Track, DSP & Gambar"
                                        PlayerSheetType.SUBTITLE -> "Subtitle & Acoustic Auto-Sync"
                                        PlayerSheetType.EPISODE -> "Daftar Episode"
                                        else -> ""
                                    },
                                    style = MaterialTheme.typography.titleMedium,
                                    color = Color.White
                                )
                                IconButton(onClick = { activeSheet = PlayerSheetType.NONE }) {
                                    Icon(Icons.Rounded.Close, contentDescription = "Tutup", tint = Color.White)
                                }
                            }

                            when (activeSheet) {
                                PlayerSheetType.SERVER -> ServerSheetContent(state, controller) {
                                    activeSheet = PlayerSheetType.NONE
                                }
                                PlayerSheetType.QUALITY -> QualitySheetContent(
                                    tracks = state.qualityTracks,
                                    autoSelected = state.selectedAutoQuality,
                                    videoWidth = state.videoWidth,
                                    videoHeight = state.videoHeight,
                                    controller = controller
                                ) {
                                    activeSheet = PlayerSheetType.NONE
                                }
                                PlayerSheetType.AUDIO -> AudioDspSheetContent(
                                    audioTracks = state.audioTracks,
                                    playbackSpeed = state.playbackSpeed,
                                    prefs = prefs,
                                    onUpdatePrefs = onUpdatePrefs,
                                    controller = controller
                                )
                                PlayerSheetType.SUBTITLE -> SubtitleSheetContent(
                                    state = state,
                                    prefs = prefs,
                                    onUpdatePrefs = onUpdatePrefs,
                                    controller = controller,
                                    onPickLocalFile = {
                                        subFilePicker.launch(arrayOf("*/*"))
                                    }
                                )
                                PlayerSheetType.EPISODE -> EpisodeSheetContent(state, controller) {
                                    activeSheet = PlayerSheetType.NONE
                                }
                                else -> {}
                            }
                        }
                    }
                }
            }

            // Toast Notification
            state.toastMessage?.let { msg ->
                Surface(
                    color = Color.Black.copy(alpha = 0.85f),
                    shape = RoundedCornerShape(10.dp),
                    border = BorderStroke(1.dp, EnigmaColors.Primary.copy(alpha = 0.6f)),
                    modifier = Modifier
                        .align(Alignment.TopCenter)
                        .padding(top = 18.dp)
                ) {
                    Text(
                        msg,
                        style = MaterialTheme.typography.labelLarge,
                        color = Color.White,
                        modifier = Modifier.padding(horizontal = 14.dp, vertical = 8.dp)
                    )
                }
            }
            }
        }
    }
}

@Composable
private fun PlayerPillButton(
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    label: String,
    highlighted: Boolean,
    onClick: () -> Unit
) {
    Surface(
        color = if (highlighted) EnigmaColors.Primary.copy(alpha = 0.25f) else Color.Black.copy(alpha = 0.65f),
        shape = RoundedCornerShape(8.dp),
        border = BorderStroke(1.dp, if (highlighted) EnigmaColors.Primary else Color.White.copy(alpha = 0.2f)),
        modifier = Modifier
            .clip(RoundedCornerShape(8.dp))
            .clickable(onClick = onClick)
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(4.dp),
            modifier = Modifier.padding(horizontal = 8.dp, vertical = 5.dp)
        ) {
            Icon(icon, contentDescription = null, tint = Color.White, modifier = Modifier.size(15.dp))
            Text(label, style = MaterialTheme.typography.labelMedium, color = Color.White, maxLines = 1)
        }
    }
}

@Composable
private fun ServerSheetContent(
    state: PlayerUiState,
    controller: EnigmaPlayerController,
    onDismiss: () -> Unit
) {
    LazyColumn(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        itemsIndexed(state.streams) { idx, srv ->
            val act = idx == state.activeStreamIndex
            Surface(
                color = if (act) EnigmaColors.Primary.copy(alpha = 0.2f) else EnigmaColors.BgCard,
                shape = RoundedCornerShape(10.dp),
                border = BorderStroke(1.dp, if (act) EnigmaColors.Primary else EnigmaColors.BorderSubtle),
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(10.dp))
                    .clickable {
                        controller.selectServer(idx)
                        onDismiss()
                    }
            ) {
                Row(
                    modifier = Modifier.padding(12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                        Text(
                            "${srv.provider} • ${srv.name}",
                            style = MaterialTheme.typography.labelLarge,
                            color = Color.White,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            val resLbl = srv.verifiedRes.ifBlank { srv.quality }
                            SheetMiniTag(resLbl, EnigmaColors.InfoBlue)
                            SheetMiniTag(
                                if (srv.isOriginalAudio && !srv.isDub) "Audio Asli" else if (srv.isDub) "Dub" else srv.audioLang.uppercase(),
                                if (srv.isOriginalAudio && !srv.isDub) EnigmaColors.SuccessGreen else EnigmaColors.WarningAmber
                            )
                            if (srv.isP2P) {
                                SheetMiniTag("P2P ${srv.seeds} seeds", EnigmaColors.Gold)
                            } else {
                                SheetMiniTag(srv.kind.uppercase(), EnigmaColors.TextSecondary)
                            }
                        }
                        if (!srv.codecWarning.isNullOrBlank()) {
                            Text(srv.codecWarning, style = MaterialTheme.typography.labelSmall, color = EnigmaColors.WarningAmber)
                        }
                    }
                    if (act) {
                        Icon(Icons.Rounded.Check, contentDescription = null, tint = EnigmaColors.Primary)
                    }
                }
            }
        }
    }
}

@Composable
private fun QualitySheetContent(
    tracks: List<VideoQualityTrackOption>,
    autoSelected: Boolean,
    videoWidth: Int,
    videoHeight: Int,
    controller: EnigmaPlayerController,
    onDismiss: () -> Unit
) {
    LazyColumn(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        if (videoWidth > 0 && videoHeight > 0) {
            item {
                val actualTier = MediaInspector.classifyVideoTierHeight(videoWidth, videoHeight)
                Text(
                    text = "Decode aktual: ${videoWidth}×${videoHeight} (${actualTier}p asli)",
                    style = MaterialTheme.typography.labelMedium,
                    color = EnigmaColors.InfoBlue,
                    modifier = Modifier.padding(bottom = 4.dp)
                )
            }
        }
        item {
            Surface(
                color = if (autoSelected) EnigmaColors.Primary.copy(alpha = 0.2f) else EnigmaColors.BgCard,
                shape = RoundedCornerShape(10.dp),
                border = BorderStroke(1.dp, if (autoSelected) EnigmaColors.Primary else EnigmaColors.BorderSubtle),
                modifier = Modifier.fillMaxWidth().clip(RoundedCornerShape(10.dp)).clickable {
                    controller.selectVideoQuality(null)
                    onDismiss()
                }
            ) {
                Row(
                    modifier = Modifier.padding(12.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text("Auto Adaptif (Direkomendasikan)", style = MaterialTheme.typography.labelLarge, color = Color.White)
                    if (autoSelected) Icon(Icons.Rounded.Check, contentDescription = null, tint = EnigmaColors.Primary)
                }
            }
        }
        items(tracks, key = { it.id }) { q ->
            val act = !autoSelected && q.isSelected
            Surface(
                color = if (act) EnigmaColors.Primary.copy(alpha = 0.2f) else EnigmaColors.BgCard,
                shape = RoundedCornerShape(10.dp),
                border = BorderStroke(1.dp, if (act) EnigmaColors.Primary else EnigmaColors.BorderSubtle),
                modifier = Modifier.fillMaxWidth().clip(RoundedCornerShape(10.dp)).clickable {
                    controller.selectVideoQuality(q)
                    onDismiss()
                }
            ) {
                Row(
                    modifier = Modifier.padding(12.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(q.label, style = MaterialTheme.typography.labelLarge, color = Color.White)
                    if (act) Icon(Icons.Rounded.Check, contentDescription = null, tint = EnigmaColors.Primary)
                }
            }
        }
    }
}

@kotlin.OptIn(ExperimentalLayoutApi::class)
@Composable
private fun AudioDspSheetContent(
    audioTracks: List<AudioTrackOption>,
    playbackSpeed: Float,
    prefs: EnigmaPrefs,
    onUpdatePrefs: ((EnigmaPrefs) -> EnigmaPrefs) -> Unit,
    controller: EnigmaPlayerController
) {
    LazyColumn(verticalArrangement = Arrangement.spacedBy(12.dp)) {
        if (audioTracks.isNotEmpty()) {
            item {
                Text("Trek Audio Stream", style = MaterialTheme.typography.labelLarge, color = EnigmaColors.TextSecondary)
                Spacer(Modifier.height(6.dp))
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    audioTracks.forEach { tr ->
                        Surface(
                            color = if (tr.isSelected) EnigmaColors.Primary.copy(alpha = 0.2f) else EnigmaColors.BgCard,
                            shape = RoundedCornerShape(8.dp),
                            border = BorderStroke(1.dp, if (tr.isSelected) EnigmaColors.Primary else EnigmaColors.BorderSubtle),
                            modifier = Modifier.fillMaxWidth().clip(RoundedCornerShape(8.dp)).clickable {
                                controller.selectAudioTrack(tr)
                            }
                        ) {
                            Row(
                                modifier = Modifier.padding(10.dp),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Text(tr.label, style = MaterialTheme.typography.labelLarge, color = Color.White)
                                if (tr.isSelected) Icon(Icons.Rounded.Check, contentDescription = null, tint = EnigmaColors.Primary, modifier = Modifier.size(18.dp))
                            }
                        }
                    }
                }
            }
        }

        item {
            Text("Ekualiser Audio DSP 5-Band", style = MaterialTheme.typography.labelLarge, color = EnigmaColors.TextSecondary)
            Spacer(Modifier.height(6.dp))
            FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                listOf(
                    "cinema" to "Cinema",
                    "vocal" to "Vocal Dialog",
                    "bass" to "Bass Dinamis",
                    "night" to "Mode Malam",
                    "original" to "Flat"
                ).forEach { (k, lbl) ->
                    SheetSelectChip(lbl, prefs.audioProfile == k) {
                        onUpdatePrefs { it.copy(audioProfile = k) }
                    }
                }
            }
        }

        item {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text("Compressor Normalizer", style = MaterialTheme.typography.labelLarge, color = Color.White)
                Switch(
                    checked = prefs.audioNorm,
                    onCheckedChange = { v -> onUpdatePrefs { it.copy(audioNorm = v) } },
                    colors = SwitchDefaults.colors(checkedTrackColor = EnigmaColors.Primary)
                )
            }
            val safeBoost = if (prefs.audioBoost.isFinite()) prefs.audioBoost.coerceIn(0.8f, 1.5f) else 1.0f
            Text("Boost Volume ${(safeBoost * 100).roundToInt()}%", style = MaterialTheme.typography.labelMedium, color = EnigmaColors.TextSecondary)
            Slider(
                value = safeBoost,
                onValueChange = { v ->
                    val clean = if (v.isFinite()) ((v * 10f).roundToInt() / 10f).coerceIn(0.8f, 1.5f) else 1.0f
                    onUpdatePrefs { it.copy(audioBoost = clean) }
                },
                valueRange = 0.8f..1.5f,
                colors = SliderDefaults.colors(thumbColor = EnigmaColors.Primary, activeTrackColor = EnigmaColors.Primary)
            )
        }

        item {
            Text("Kecepatan Pemutaran", style = MaterialTheme.typography.labelLarge, color = EnigmaColors.TextSecondary)
            Spacer(Modifier.height(6.dp))
            FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                listOf(0.5f, 0.75f, 1.0f, 1.25f, 1.5f, 2.0f).forEach { sp ->
                    SheetSelectChip("${sp}x", abs(playbackSpeed - sp) < 0.02f) {
                        controller.setPlaybackSpeed(sp)
                    }
                }
            }
        }

        item {
            Text("Profil Gambar", style = MaterialTheme.typography.labelLarge, color = EnigmaColors.TextSecondary)
            Spacer(Modifier.height(6.dp))
            FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                listOf(
                    "cinema" to "Sinema",
                    "vivid" to "Vivid",
                    "bright" to "Terang",
                    "night" to "Malam"
                ).forEach { (k, lbl) ->
                    SheetSelectChip(lbl, prefs.pictureMode == k) {
                        onUpdatePrefs { it.copy(pictureMode = k) }
                    }
                }
            }
        }

        item {
            Text("GPU Upscaler (Anime4K & CAS)", style = MaterialTheme.typography.labelLarge, color = EnigmaColors.TextSecondary)
            Spacer(Modifier.height(6.dp))
            FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                listOf(
                    "off" to "Off (Native)",
                    "anime4k_fast" to "A4K Fast",
                    "anime4k_line" to "A4K Line (Jadul)",
                    "anime4k_sharp" to "A4K Sharp",
                    "cas_ultra" to "CAS (Film/Drakor)"
                ).forEach { (k, lbl) ->
                    SheetSelectChip(lbl, prefs.upscalerMode == k) {
                        onUpdatePrefs { it.copy(upscalerMode = k) }
                    }
                }
            }
        }
    }
}

@kotlin.OptIn(ExperimentalLayoutApi::class)
@Composable
private fun SubtitleSheetContent(
    state: PlayerUiState,
    prefs: EnigmaPrefs,
    onUpdatePrefs: ((EnigmaPrefs) -> EnigmaPrefs) -> Unit,
    controller: EnigmaPlayerController,
    onPickLocalFile: () -> Unit
) {
    var langFilter by remember { mutableStateOf("all") } // "all" | "id" | "en"
    var manualSubQuery by remember { mutableStateOf("") }
    val filteredSubs = remember(state.subtitleTracks, langFilter) {
        when (langFilter) {
            "id" -> state.subtitleTracks.filter { it.isIndo }
            "en" -> state.subtitleTracks.filter { !it.isIndo }
            else -> state.subtitleTracks
        }
    }

    LazyColumn(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        // Quick Actions Row
        item {
            FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                SheetSelectChip(
                    if (state.subtitleEnabled) "Matikan Subtitle" else "Aktifkan Subtitle",
                    !state.subtitleEnabled
                ) {
                    controller.toggleSubtitleEnabled()
                }
                state.altSubtitleCandidate?.let { alt ->
                    SheetSelectChip("Alt: ${alt.sourceLabel}", false) {
                        controller.switchToAltSubtitle()
                    }
                }
                Surface(
                    color = EnigmaColors.BgCard,
                    shape = RoundedCornerShape(8.dp),
                    border = BorderStroke(1.dp, EnigmaColors.InfoBlue.copy(alpha = 0.45f)),
                    modifier = Modifier.clip(RoundedCornerShape(8.dp)).clickable(onClick = onPickLocalFile)
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp)
                    ) {
                        Icon(Icons.Rounded.UploadFile, contentDescription = null, tint = EnigmaColors.InfoBlue, modifier = Modifier.size(15.dp))
                        Spacer(Modifier.width(4.dp))
                        Text("Upload .srt/.vtt/.ass", style = MaterialTheme.typography.labelMedium, color = EnigmaColors.InfoBlue)
                    }
                }
            }
            Spacer(Modifier.height(6.dp))
            Row(
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text("Ukuran:", style = MaterialTheme.typography.labelSmall, color = EnigmaColors.TextSecondary)
                listOf("sm" to "S", "md" to "M", "lg" to "L", "xl" to "XL").forEach { (sz, lbl) ->
                    SheetSelectChip(lbl, prefs.subSize == sz) {
                        onUpdatePrefs { it.copy(subSize = sz) }
                    }
                }
            }
        }

        // Dual-Tier Acoustic Sync & Manual Offset Card
        item {
            Surface(
                color = EnigmaColors.BgCard,
                shape = RoundedCornerShape(10.dp),
                border = BorderStroke(1.dp, EnigmaColors.BorderSubtle),
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(modifier = Modifier.padding(10.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            Icon(Icons.Rounded.GraphicEq, contentDescription = null, tint = EnigmaColors.Primary, modifier = Modifier.size(18.dp))
                            Column {
                                Text("Acoustic Audio Sync", style = MaterialTheme.typography.labelLarge, color = Color.White)
                                Text(
                                    state.acousticState.text,
                                    style = MaterialTheme.typography.labelSmall,
                                    color = if (state.acousticState.status in setOf("locked", "verified")) EnigmaColors.SuccessGreen else EnigmaColors.TextSecondary
                                )
                            }
                        }
                        Button(
                            onClick = { controller.runManualAcousticSync() },
                            colors = ButtonDefaults.buttonColors(containerColor = EnigmaColors.Primary),
                            contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
                            shape = RoundedCornerShape(7.dp)
                        ) {
                            Icon(Icons.Rounded.AutoAwesome, contentDescription = null, modifier = Modifier.size(15.dp))
                            Spacer(Modifier.width(4.dp))
                            Text("Sync Audio", style = MaterialTheme.typography.labelMedium, color = Color.White)
                        }
                    }

                    FlowRow(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(5.dp),
                        verticalArrangement = Arrangement.spacedBy(5.dp)
                    ) {
                        listOf(-2.0 to "-2s", -0.5 to "-0.5s", -0.1 to "-0.1s").forEach { (d, lbl) ->
                            MiniSyncBtn(lbl) { controller.adjustSubtitleSyncOffset(d) }
                        }
                        val sign = if (state.subtitleSyncOffsetSec >= 0) "+" else ""
                        Text(
                            "$sign${String.format(Locale.US, "%.1fs", state.subtitleSyncOffsetSec)}",
                            style = MaterialTheme.typography.labelLarge,
                            color = EnigmaColors.Gold,
                            modifier = Modifier.padding(horizontal = 6.dp)
                        )
                        listOf(0.1 to "+0.1s", 0.5 to "+0.5s", 2.0 to "+2s").forEach { (d, lbl) ->
                            MiniSyncBtn(lbl) { controller.adjustSubtitleSyncOffset(d) }
                        }
                        MiniSyncBtn("Reset") { controller.resetSubtitleSync() }
                    }

                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        listOf(
                            1.0 to "1.0x Normal",
                            0.959 to "25→23.976",
                            1.0427 to "23.976→25"
                        ).forEach { (r, lbl) ->
                            SheetSelectChip(lbl, abs(state.subtitleSyncRate - r) < 0.005) {
                                controller.setSubtitleSyncRate(r)
                            }
                        }
                    }
                }
            }
        }

        // Manual Subtitle Keyword Search (mirrors Desktop subSearchInput)
        item {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                OutlinedTextField(
                    value = manualSubQuery,
                    onValueChange = { manualSubQuery = it },
                    placeholder = { Text("Cari judul / rilis subtitle...", style = MaterialTheme.typography.bodySmall, color = EnigmaColors.TextMuted) },
                    singleLine = true,
                    textStyle = MaterialTheme.typography.bodySmall.copy(color = Color.White),
                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                    keyboardActions = KeyboardActions(onSearch = {
                        if (manualSubQuery.isNotBlank()) controller.searchSubtitlesManual(manualSubQuery)
                    }),
                    shape = RoundedCornerShape(8.dp),
                    colors = OutlinedTextFieldDefaults.colors(
                        focusedBorderColor = EnigmaColors.Primary,
                        unfocusedBorderColor = EnigmaColors.BorderSubtle,
                        focusedTextColor = Color.White,
                        unfocusedTextColor = Color.White,
                        cursorColor = EnigmaColors.Primary
                    ),
                    modifier = Modifier.weight(1f)
                )
                Button(
                    onClick = { controller.searchSubtitlesManual(manualSubQuery) },
                    enabled = manualSubQuery.isNotBlank() && !state.subtitleLoading,
                    colors = ButtonDefaults.buttonColors(containerColor = EnigmaColors.Primary),
                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 10.dp),
                    shape = RoundedCornerShape(8.dp)
                ) {
                    Icon(Icons.Rounded.Search, contentDescription = null, modifier = Modifier.size(16.dp))
                    Spacer(Modifier.width(4.dp))
                    Text("Cari", style = MaterialTheme.typography.labelMedium, color = Color.White)
                }
            }
        }

        // Language filter pills
        item {
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                SheetSelectChip("Semua (${state.subtitleTracks.size})", langFilter == "all") { langFilter = "all" }
                SheetSelectChip("Indonesia", langFilter == "id") { langFilter = "id" }
                SheetSelectChip("English", langFilter == "en") { langFilter = "en" }
                if (state.subtitleLoading) {
                    CircularProgressIndicator(modifier = Modifier.size(16.dp), strokeWidth = 2.dp, color = EnigmaColors.Primary)
                }
            }
        }

        itemsIndexed(filteredSubs, key = { idx, it -> "${idx}_${it.provider}_${it.url}" }) { _, sub ->
            val act = state.activeSubtitleTrack?.url == sub.url && state.subtitleEnabled
            Surface(
                color = if (act) EnigmaColors.Primary.copy(alpha = 0.2f) else EnigmaColors.BgCard,
                shape = RoundedCornerShape(9.dp),
                border = BorderStroke(1.dp, if (act) EnigmaColors.Primary else EnigmaColors.BorderSubtle),
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(9.dp))
                    .clickable { controller.selectSubtitleTrack(sub, translateToIndo = false) }
            ) {
                Row(
                    modifier = Modifier.padding(10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            sub.name,
                            style = MaterialTheme.typography.labelLarge,
                            color = Color.White,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            SheetMiniTag(sub.sourceLabel, if (sub.isIndo) EnigmaColors.SuccessGreen else EnigmaColors.TextSecondary)
                            SheetMiniTag(sub.lang.uppercase(), EnigmaColors.InfoBlue)
                        }
                    }
                    if (!sub.isIndo) {
                        Surface(
                            color = EnigmaColors.Gold.copy(alpha = 0.16f),
                            shape = RoundedCornerShape(6.dp),
                            modifier = Modifier
                                .clip(RoundedCornerShape(6.dp))
                                .clickable { controller.selectSubtitleTrack(sub, translateToIndo = true) }
                        ) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                modifier = Modifier.padding(horizontal = 8.dp, vertical = 5.dp)
                            ) {
                                Icon(Icons.Rounded.Translate, contentDescription = null, tint = EnigmaColors.Gold, modifier = Modifier.size(14.dp))
                                Spacer(Modifier.width(3.dp))
                                Text("Indo", style = MaterialTheme.typography.labelSmall, color = EnigmaColors.Gold)
                            }
                        }
                    } else if (act) {
                        Icon(Icons.Rounded.Check, contentDescription = null, tint = EnigmaColors.Primary)
                    }
                }
            }
        }
    }
}

@Composable
private fun EpisodeSheetContent(
    state: PlayerUiState,
    controller: EnigmaPlayerController,
    onDismiss: () -> Unit
) {
    val eps = state.episodes
    val batchSize = 40
    val batchCount = ((eps.size + batchSize - 1) / batchSize).coerceAtLeast(1)
    var batchIdx by remember(eps.size, state.episode) {
        mutableIntStateOf(((state.episode - 1).coerceAtLeast(0) / batchSize).coerceIn(0, batchCount - 1))
    }
    val startIdx = batchIdx * batchSize
    val endIdx = min(eps.size, startIdx + batchSize)
    val sliced = if (startIdx < eps.size) eps.subList(startIdx, endIdx) else emptyList()

    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        if (batchCount > 1) {
            LazyRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                items(batchCount) { b ->
                    val fromEp = eps[b * batchSize].episodeNumber
                    val toEp = eps[min(eps.size - 1, (b + 1) * batchSize - 1)].episodeNumber
                    SheetSelectChip("Ep $fromEp–$toEp", batchIdx == b) { batchIdx = b }
                }
            }
        }
        val sheetCtx = androidx.compose.ui.platform.LocalContext.current
        LazyColumn(verticalArrangement = Arrangement.spacedBy(6.dp)) {
            itemsIndexed(sliced, key = { idx, it -> "${idx}_${it.episodeNumber}" }) { _, ep ->
                val act = ep.episodeNumber == state.episode
                Surface(
                    color = if (act) EnigmaColors.Primary.copy(alpha = 0.22f) else EnigmaColors.BgCard,
                    shape = RoundedCornerShape(9.dp),
                    border = BorderStroke(
                        1.dp,
                        when {
                            act -> EnigmaColors.Primary
                            !ep.released -> EnigmaColors.WarningAmber.copy(alpha = 0.28f)
                            else -> EnigmaColors.BorderSubtle
                        }
                    ),
                    modifier = Modifier
                        .fillMaxWidth()
                        .alpha(if (ep.released) 1f else 0.58f)
                        .clip(RoundedCornerShape(9.dp))
                        .clickable {
                            if (ep.released) {
                                controller.switchEpisode(ep.episodeNumber)
                                onDismiss()
                            } else {
                                val msg = if (ep.airDate.isNotBlank()) {
                                    "Episode ${ep.episodeNumber} belum rilis (${ep.airDate})"
                                } else {
                                    "Episode ${ep.episodeNumber} belum dirilis resmi"
                                }
                                Toast.makeText(sheetCtx, msg, Toast.LENGTH_SHORT).show()
                            }
                        }
                ) {
                    Row(
                        modifier = Modifier.padding(10.dp),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            "Ep ${ep.episodeNumber}" + if (ep.name.isNotBlank()) " • ${ep.name}" else "",
                            style = MaterialTheme.typography.labelLarge,
                            color = if (ep.released) Color.White else EnigmaColors.TextMuted,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f)
                        )
                        if (act) {
                            Icon(Icons.Rounded.PlayArrow, contentDescription = null, tint = EnigmaColors.Primary)
                        } else if (!ep.released) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(4.dp)
                            ) {
                                Icon(
                                    Icons.Rounded.Lock,
                                    contentDescription = null,
                                    tint = EnigmaColors.WarningAmber,
                                    modifier = Modifier.size(14.dp)
                                )
                                Text(
                                    text = "Belum Rilis",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = EnigmaColors.WarningAmber
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun SheetSelectChip(label: String, selected: Boolean, onClick: () -> Unit) {
    Surface(
        color = if (selected) EnigmaColors.Primary else EnigmaColors.BgCard,
        shape = RoundedCornerShape(7.dp),
        border = BorderStroke(1.dp, if (selected) EnigmaColors.Primary else EnigmaColors.BorderSubtle),
        modifier = Modifier.clip(RoundedCornerShape(7.dp)).clickable(onClick = onClick)
    ) {
        Text(
            label,
            style = MaterialTheme.typography.labelMedium,
            color = if (selected) Color.White else EnigmaColors.TextSecondary,
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp)
        )
    }
}

@Composable
private fun MiniSyncBtn(label: String, onClick: () -> Unit) {
    Surface(
        color = EnigmaColors.BgAlt,
        shape = RoundedCornerShape(6.dp),
        border = BorderStroke(1.dp, EnigmaColors.BorderSubtle),
        modifier = Modifier.clip(RoundedCornerShape(6.dp)).clickable(onClick = onClick)
    ) {
        Text(
            label,
            style = MaterialTheme.typography.labelSmall,
            color = Color.White,
            modifier = Modifier.padding(horizontal = 8.dp, vertical = 6.dp)
        )
    }
}

@Composable
private fun SheetMiniTag(text: String, tint: Color) {
    Surface(
        color = tint.copy(alpha = 0.14f),
        shape = RoundedCornerShape(4.dp)
    ) {
        Text(
            text = text,
            style = MaterialTheme.typography.labelSmall,
            color = tint,
            modifier = Modifier.padding(horizontal = 5.dp, vertical = 2.dp)
        )
    }
}

private fun buildPictureRenderEffect(pictureMode: String, upscalerMode: String): RenderEffect? {
    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return null
    val shaderEffect: RenderEffect? = if (upscalerMode != "off" && Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
        val agsl = when (upscalerMode) {
            "anime4k_fast" -> """
                uniform shader image;
                float luma(half3 rgb) {
                    return dot(float3(rgb), float3(0.299, 0.587, 0.114));
                }
                half4 main(float2 coord) {
                    half4 c = image.eval(coord);
                    half3 t = image.eval(coord - float2(0.0, 1.0)).rgb;
                    half3 b = image.eval(coord + float2(0.0, 1.0)).rgb;
                    half3 l = image.eval(coord - float2(1.0, 0.0)).rgb;
                    half3 r = image.eval(coord + float2(1.0, 0.0)).rgb;
                    float lc = luma(c.rgb);
                    float lt = luma(t);
                    float lb = luma(b);
                    float ll = luma(l);
                    float lr = luma(r);
                    float minL = min(lc, min(min(lt, lb), min(ll, lr)));
                    float maxL = max(lc, max(max(lt, lb), max(ll, lr)));
                    float avgL = (lt + lb + ll + lr + lc * 2.0) / 6.0;
                    float gate = smoothstep(0.03, 0.15, maxL - minL);
                    float sharpL = clamp(lc + (lc - avgL) * 0.65 * gate, minL, maxL);
                    half3 outRgb = clamp(c.rgb + half3(sharpL - lc), 0.0, 1.0);
                    return half4(outRgb, c.a);
                }
            """.trimIndent()
            "anime4k_line" -> """
                uniform shader image;
                float luma(half3 rgb) {
                    return dot(float3(rgb), float3(0.299, 0.587, 0.114));
                }
                half4 main(float2 coord) {
                    half4 c = image.eval(coord);
                    half3 t = image.eval(coord - float2(0.0, 1.0)).rgb;
                    half3 b = image.eval(coord + float2(0.0, 1.0)).rgb;
                    half3 l = image.eval(coord - float2(1.0, 0.0)).rgb;
                    half3 r = image.eval(coord + float2(1.0, 0.0)).rgb;
                    float lc = luma(c.rgb);
                    float lt = luma(t);
                    float lb = luma(b);
                    float ll = luma(l);
                    float lr = luma(r);
                    float gx = (lr - ll) * 0.5;
                    float gy = (lb - lt) * 0.5;
                    float grad = sqrt(gx * gx + gy * gy);
                    float minL = min(lc, min(min(lt, lb), min(ll, lr)));
                    float maxL = max(lc, max(max(lt, lb), max(ll, lr)));
                    float lineDark = (lc < (minL + maxL) * 0.5) ? smoothstep(0.04, 0.18, grad) * 0.08 : 0.0;
                    float avgL = (lt + lb + ll + lr) * 0.25;
                    float sharpL = clamp(lc + (lc - avgL) * 0.85 * smoothstep(0.02, 0.14, maxL - minL) - lineDark, minL, maxL);
                    half3 outRgb = clamp(c.rgb + half3(sharpL - lc), 0.0, 1.0);
                    return half4(outRgb, c.a);
                }
            """.trimIndent()
            "anime4k_sharp" -> """
                uniform shader image;
                float luma(half3 rgb) {
                    return dot(float3(rgb), float3(0.299, 0.587, 0.114));
                }
                half4 main(float2 coord) {
                    half4 c = image.eval(coord);
                    half3 t = image.eval(coord - float2(0.0, 1.0)).rgb;
                    half3 b = image.eval(coord + float2(0.0, 1.0)).rgb;
                    half3 l = image.eval(coord - float2(1.0, 0.0)).rgb;
                    half3 r = image.eval(coord + float2(1.0, 0.0)).rgb;
                    half3 tl = image.eval(coord + float2(-1.0, -1.0)).rgb;
                    half3 tr = image.eval(coord + float2(1.0, -1.0)).rgb;
                    half3 bl = image.eval(coord + float2(-1.0, 1.0)).rgb;
                    half3 br = image.eval(coord + float2(1.0, 1.0)).rgb;
                    float lc = luma(c.rgb);
                    float lt = luma(t);
                    float lb = luma(b);
                    float ll = luma(l);
                    float lr = luma(r);
                    float minL = min(lc, min(min(lt, lb), min(ll, lr)));
                    float maxL = max(lc, max(max(lt, lb), max(ll, lr)));
                    float avgL = ((lt + lb + ll + lr) * 2.0 + luma(tl) + luma(tr) + luma(bl) + luma(br)) / 12.0;
                    float gate = smoothstep(0.02, 0.12, maxL - minL);
                    float sharpL = clamp(lc + (lc - avgL) * 1.15 * gate, minL, maxL);
                    half3 outRgb = clamp(c.rgb + half3(sharpL - lc), 0.0, 1.0);
                    return half4(outRgb, c.a);
                }
            """.trimIndent()
            else -> """
                uniform shader image;
                half4 main(float2 coord) {
                    half3 a = image.eval(coord + float2(0.0, -1.0)).rgb;
                    half3 b = image.eval(coord + float2(-1.0, 0.0)).rgb;
                    half3 e = image.eval(coord).rgb;
                    half3 f = image.eval(coord + float2(1.0, 0.0)).rgb;
                    half3 g = image.eval(coord + float2(0.0, 1.0)).rgb;
                    half3 minRgb = min(e, min(min(a, b), min(f, g)));
                    half3 maxRgb = max(e, max(max(a, b), max(f, g)));
                    half3 ampRgb = clamp(min(minRgb, 2.0 - maxRgb) / max(maxRgb, 0.0001), 0.0, 1.0);
                    half3 gate = smoothstep(half3(0.02), half3(0.10), maxRgb - minRgb);
                    half3 wRgb = -sqrt(ampRgb) * 0.165 * gate;
                    half3 res = (a * wRgb + b * wRgb + f * wRgb + g * wRgb + e) / (1.0 + 4.0 * wRgb);
                    return half4(clamp(res, 0.0, 1.0), 1.0);
                }
            """.trimIndent()
        }
        runCatching {
            val runtimeShader = android.graphics.RuntimeShader(agsl)
            RenderEffect.createRuntimeShaderEffect(runtimeShader, "image")
        }.getOrNull()
    } else null

    val cm = ColorMatrix()
    val hasColor = when (pictureMode) {
        "vivid" -> {
            cm.setSaturation(1.16f)
            val c = ColorMatrix(
                floatArrayOf(
                    1.08f, 0f, 0f, 0f, 6f,
                    0f, 1.08f, 0f, 0f, 6f,
                    0f, 0f, 1.08f, 0f, 6f,
                    0f, 0f, 0f, 1f, 0f
                )
            )
            cm.postConcat(c)
            true
        }
        "bright" -> {
            cm.set(
                floatArrayOf(
                    1.06f, 0f, 0f, 0f, 22f,
                    0f, 1.06f, 0f, 0f, 22f,
                    0f, 0f, 1.06f, 0f, 22f,
                    0f, 0f, 0f, 1f, 0f
                )
            )
            true
        }
        "night" -> {
            cm.set(
                floatArrayOf(
                    1.02f, 0.08f, 0.02f, 0f, -8f,
                    0.04f, 0.96f, 0.02f, 0f, -8f,
                    0.02f, 0.04f, 0.84f, 0f, -10f,
                    0f, 0f, 0f, 1f, 0f
                )
            )
            true
        }
        else -> false
    }
    val colorEffect = if (hasColor) RenderEffect.createColorFilterEffect(ColorMatrixColorFilter(cm)) else null
    return when {
        shaderEffect != null && colorEffect != null -> RenderEffect.createChainEffect(colorEffect, shaderEffect)
        shaderEffect != null -> shaderEffect
        else -> colorEffect
    }
}

private fun formatClockMs(ms: Long): String {
    val total = (ms / 1000L).coerceAtLeast(0L)
    val h = total / 3600L
    val m = (total % 3600L) / 60L
    val s = total % 60L
    return if (h > 0) String.format(Locale.US, "%d:%02d:%02d", h, m, s) else String.format(Locale.US, "%02d:%02d", m, s)
}

private fun queryDisplayName(context: Context, uri: Uri): String? {
    return runCatching {
        context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
            if (c.moveToFirst()) c.getString(0) else null
        }
    }.getOrNull() ?: uri.lastPathSegment
}

private tailrec fun Context.findActivity(): Activity? = when (this) {
    is Activity -> this
    is ContextWrapper -> baseContext.findActivity()
    else -> null
}
