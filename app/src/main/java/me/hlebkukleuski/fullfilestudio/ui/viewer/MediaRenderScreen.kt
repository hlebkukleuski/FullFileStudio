/*
 * Copyright (C) 2026 Hleb Kukleuski <hlebkukleuskiprojectssupport@gmail.com>
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 *
 * This program is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE. See the
 * GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License
 * along with this program. If not, see <https://gnu.org>.
 */

package me.hlebkukleuski.fullfilestudio.ui.viewer

import me.hlebkukleuski.fullfilestudio.ui.theme.LocalSupportState
import androidx.compose.foundation.layout.widthIn
import me.hlebkukleuski.fullfilestudio.ui.components.AdaptiveButtonLabel
import androidx.compose.material3.LocalContentColor
import androidx.compose.runtime.SideEffect
import androidx.compose.ui.geometry.Rect
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.ui.layout.positionInRoot
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.runtime.rememberUpdatedState
import android.content.ClipboardManager
import android.content.ClipData
import me.hlebkukleuski.fullfilestudio.ui.settings.SettingsLauncherButton
import android.app.Activity
import android.content.Context
import android.graphics.BitmapFactory
import android.graphics.Matrix
import android.graphics.SurfaceTexture
import android.media.AudioFormat
import android.media.AudioManager
import android.view.Surface
import android.view.TextureView
import android.view.WindowManager
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.calculatePan
import androidx.compose.foundation.gestures.calculateZoom
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.material3.ButtonDefaults
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.displayCutoutPadding
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.sizeIn
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Slider
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.positionChanged
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import java.util.Locale
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import me.hlebkukleuski.fullfilestudio.core.media.AudioQualitySpec
import me.hlebkukleuski.fullfilestudio.core.media.MediaPlaybackSession
import me.hlebkukleuski.fullfilestudio.data.settings.AppAudioQualityMode
import me.hlebkukleuski.fullfilestudio.data.settings.AppLanguage
import me.hlebkukleuski.fullfilestudio.service.MediaPlaybackController
import me.hlebkukleuski.fullfilestudio.ui.icons.AppIcons
import me.hlebkukleuski.fullfilestudio.ui.i18n.localizeEngineMessage
import me.hlebkukleuski.fullfilestudio.ui.i18n.stringsForLanguage
import me.hlebkukleuski.fullfilestudio.ui.settings.localizedAudioQualityAuto
import me.hlebkukleuski.fullfilestudio.ui.settings.rememberActiveAudioDeviceCapabilities
import me.hlebkukleuski.fullfilestudio.ui.theme.LocalAppPalette
import me.hlebkukleuski.fullfilestudio.ui.theme.LocalAppSettingsManager
import me.hlebkukleuski.fullfilestudio.ui.theme.LocalAppStrings

private const val FRAME_OCR_SETTLE_MS = 450L
private const val FRAME_OCR_CAPTURE_WIDTH = 1280

@Composable
fun MediaRenderScreen(
    session: MediaPlaybackSession,
    onOpenFileRequest: () -> Unit,
    onOpenSettingsRequest: () -> Unit = {},
    onNavigateBack: (() -> Unit)? = null,
    onCopyFileRequest: (suspend () -> Boolean)? = null,
    modifier: Modifier
) {
    val palette = LocalAppPalette.current
    val strings = LocalAppStrings.current
    val context = LocalContext.current
    val controller = MediaPlaybackController
    val currentLang = remember(strings) {
        AppLanguage.entries.firstOrNull { strings == stringsForLanguage(it) }
            ?: AppLanguage.EN
    }
    fun titleOf(x: MediaPlaybackSession): String = if (!x.hasEmbeddedTitle) {
        controller.queue.value.getOrNull(controller.index.value)?.title?.takeIf { x === controller.session.value } ?: strings.defaultMediaTitle
    } else x.trackTitle
    fun artistOf(x: MediaPlaybackSession): String = if (!x.hasEmbeddedArtist) strings.defaultMediaArtist else x.trackArtist

    LaunchedEffect(currentLang) {
        controller.setDisplayLocale(Locale.forLanguageTag(currentLang.code))
    }
    LaunchedEffect(session) {
        controller.init(context)
        if (!controller.isKnown(session) && !session.isClosed) controller.attach(session, titleOf(session))
    }
    val active by controller.session.collectAsState()
    val s = active ?: session
    LaunchedEffect(active, session.isClosed) {
        if (active == null && session.isClosed && onNavigateBack != null) {
            onNavigateBack()
        }
    }
    val isPlaying by controller.isPlaying.collectAsState()
    val seekRevision by controller.seekRevision.collectAsState()
    val speed by controller.speed.collectAsState()
    val queue by controller.queue.collectAsState()
    val queueIndex by controller.index.collectAsState()
    val subtitle by controller.subtitleText.collectAsState()
    val subtitleCues by controller.subtitleCues.collectAsState()
    val audioTracks by controller.audioTracks.collectAsState()
    val textTracks by controller.textTracks.collectAsState()
    val selectedAudio by controller.selectedAudio.collectAsState()
    val selectedText by controller.selectedText.collectAsState()

    val queuePicker = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenMultipleDocuments()
    ) { uris -> if (uris.isNotEmpty()) controller.addToQueue(uris) }
    val subtitlePicker = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri != null) {
            controller.loadSubtitles(uri) { ok ->
                if (!ok) Toast.makeText(context, strings.mediaSubtitlesFailed, Toast.LENGTH_SHORT).show()
            }
        }
    }
    var showQueue by remember { mutableStateOf(false) }

    val activeAudioDevice = rememberActiveAudioDeviceCapabilities()
    val settingsManager = LocalAppSettingsManager.current
    val audioQualityMode = settingsManager?.audioQualityMode?.collectAsState()?.value
        ?: AppAudioQualityMode.AUTO
    val liveOutputConfig by s.activeAudioOutputConfig.collectAsState()

    LaunchedEffect(audioQualityMode, activeAudioDevice.maxSampleRateHz, s) {
        controller.setAudioQualitySpec(
            AudioQualitySpec(
                modeId = audioQualityMode.id,
                targetSampleRateHz = audioQualityMode.sampleRateHz,
                targetBitDepth = audioQualityMode.bitDepth,
                maxDeviceSampleRateHz = activeAudioDevice.maxSampleRateHz
            )
        )
    }

    val effectiveAudioQualityText = remember(activeAudioDevice, strings, audioQualityMode, liveOutputConfig) {
        val (liveRate, liveEnc) = liveOutputConfig
        if (liveRate > 0) {
            val rateKhz = if (liveRate % 1000 == 0) "${liveRate / 1000}" else String.format(Locale.US, "%.1f", liveRate / 1000.0)
            val bitLabel = when (liveEnc) {
                AudioFormat.ENCODING_PCM_32BIT -> "32-bit"
                AudioFormat.ENCODING_PCM_FLOAT, AudioFormat.ENCODING_PCM_24BIT_PACKED -> "24-bit"
                else -> "16-bit"
            }
            "$rateKhz kHz / $bitLabel"
        } else {
            when (audioQualityMode) {
                AppAudioQualityMode.AUTO -> strings.localizedAudioQualityAuto(activeAudioDevice)
                AppAudioQualityMode.STUDIO_96 -> strings.audioQuality96
                AppAudioQualityMode.HIGH_48 -> strings.audioQuality48
                AppAudioQualityMode.STANDARD_44 -> strings.audioQuality44
            }
        }
    }

    LaunchedEffect(strings, activeAudioDevice, effectiveAudioQualityText) {
        val devName = activeAudioDevice.getLocalizedDeviceName(strings)
        val info = listOf(activeAudioDevice.deviceTypeIcon, devName, effectiveAudioQualityText)
            .filter { it.isNotBlank() }
            .joinToString(" • ")
        controller.metadataProvider = { x -> Triple(titleOf(x), artistOf(x), info) }
        controller.notifyState()
    }

    key(s) {
        val view = LocalView.current
        val uiScope = rememberCoroutineScope()
        val isInPip = LocalIsInPictureInPicture.current
        var currentPosition by remember { mutableFloatStateOf(0f) }
        var duration by remember { mutableFloatStateOf(1f) }
        val isPrepared by s.isPrepared.collectAsState()
        val hasVideo by s.hasVideoState.collectAsState()
        val videoRotation by s.videoRotationDegrees.collectAsState()
        val playbackError by s.playbackError.collectAsState()
        val resolvedTitle = titleOf(s)
        val resolvedArtist = artistOf(s)

        var isDragging by remember { mutableStateOf(false) }
        var sliderPosition by remember { mutableFloatStateOf(0f) }

        var videoAspectRatio by remember { mutableFloatStateOf(16f / 9f) }
        var videoScale by remember { mutableFloatStateOf(1f) }
        var videoOffset by remember { mutableStateOf(Offset.Zero) }
        var lastVideoTapMs by remember { mutableLongStateOf(0L) }
        var lastVideoTapPos by remember { mutableStateOf(Offset.Zero) }
        var singleTapJob by remember { mutableStateOf<Job?>(null) }
        var aspectMode by remember { mutableStateOf(VideoAspectMode.FIT) }
        var showVideoHud by remember { mutableStateOf(true) }
        var didAdjustBrightness by remember { mutableStateOf(false) }
        var didPrimeInitialFrame by remember { mutableStateOf(false) }
        var gestureIndicatorText by remember { mutableStateOf<String?>(null) }
        var videoTextureView by remember { mutableStateOf<TextureView?>(null) }
        val frameText = remember(s) { FrameTextSelectionState() }
        val frameSelectionMenu = rememberSelectionActionMenu(strings)
        val videoRootOffset = remember { mutableStateOf(Offset.Zero) }
        val latestIsPlaying by rememberUpdatedState(isPlaying)
        val haptic = LocalHapticFeedback.current
        val clipboard = remember(context) { context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager }
        val supportState = LocalSupportState.current

        val frameHandleRadiusPx = with(androidx.compose.ui.platform.LocalDensity.current) { 9.dp.toPx() }

        fun showFrameSelectionMenu() {
            val bounds = frameText.selectionBounds(frameHandleRadiusPx) ?: return
            frameSelectionMenu.show(
                rectInRoot = bounds.translate(videoRootOffset.value),
                menuActions = SelectionMenuActions(
                    selectedText = { frameText.selectedText() },
                    onCopy = {
                        val text = frameText.selectedText()
                        if (text.isNotEmpty()) {
                            clipboard?.setPrimaryClip(ClipData.newPlainText("Video Frame Text", text))
                            Toast.makeText(context, "${strings.copyActionButton}: ${text.take(40)}", Toast.LENGTH_SHORT).show()
                            supportState?.onLongTextRecognized(frameText.chars.size)
                        }
                        frameText.clearSelection()
                    },
                    onSelectAll = {
                        frameText.selectAll()
                        showFrameSelectionMenu()
                    }
                )
            )
        }

        DisposableEffect(s) {
            onDispose {
                singleTapJob?.cancel()
                try { s.mediaPlayer.setOnVideoSizeChangedListener(null) } catch (_: Exception) {}
                if (didAdjustBrightness) {
                    (context as? Activity)?.window?.let { win ->
                        try {
                            win.attributes = win.attributes.apply {
                                screenBrightness = WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE
                            }
                        } catch (_: Throwable) {}
                    }
                }
            }
        }

        DisposableEffect(view, hasVideo, isPlaying) {
            view.keepScreenOn = hasVideo && isPlaying
            onDispose {
                view.keepScreenOn = false
            }
        }

        LaunchedEffect(hasVideo, showVideoHud, isPlaying, isDragging, isInPip) {
            if (hasVideo && showVideoHud && isPlaying && !isDragging && !isInPip) {
                delay(3500L)
                showVideoHud = false
            }
        }

        LaunchedEffect(gestureIndicatorText) {
            if (gestureIndicatorText != null) {
                delay(1100L)
                gestureIndicatorText = null
            }
        }

        LaunchedEffect(s, isPrepared, videoRotation, videoTextureView) {
            if (isPrepared) {
                try {
                    duration = s.mediaPlayer.duration.toFloat().coerceAtLeast(1f)
                    val (dw, dh) = s.resolveDisplayVideoSize(s.mediaPlayer.videoWidth, s.mediaPlayer.videoHeight)
                    if (dw > 0 && dh > 0) videoAspectRatio = (dw.toFloat() / dh.toFloat()).coerceIn(0.2f, 5.0f)
                    s.mediaPlayer.setOnVideoSizeChangedListener { _, w, h ->
                        val (rw, rh) = s.resolveDisplayVideoSize(w, h)
                        if (rw > 0 && rh > 0) videoAspectRatio = (rw.toFloat() / rh.toFloat()).coerceIn(0.2f, 5.0f)
                    }
                    // Render the initial paused frame once when prepareAsync finishes after TextureView is available
                    if (!didPrimeInitialFrame && !latestIsPlaying && !controller.isAutoPlayPending &&
                        !s.mediaPlayer.isPlaying && videoTextureView?.isAvailable == true
                    ) {
                        didPrimeInitialFrame = true
                        try {
                            s.mediaPlayer.seekTo(s.mediaPlayer.currentPosition.coerceAtLeast(1))
                        } catch (_: Throwable) {}
                    }
                } catch (_: Exception) {}
            } else {
                duration = 1f
                currentPosition = 0f
                sliderPosition = 0f
            }
        }

        LaunchedEffect(s, isPrepared, isPlaying, isDragging, seekRevision) {
            if (!isPrepared) {
                currentPosition = 0f
                sliderPosition = 0f
                return@LaunchedEffect
            }
            while (isActive) {
                if (!isDragging) {
                    try {
                        val pos = s.mediaPlayer.currentPosition.toFloat().coerceIn(0f, duration)
                        currentPosition = pos
                        sliderPosition = pos
                    } catch (_: Exception) {}
                }
                if (!isPlaying) break
                delay(250)
            }
        }

        LaunchedEffect(s, isPlaying, hasVideo, isPrepared, videoTextureView, currentPosition, videoAspectRatio, isInPip) {
            frameSelectionMenu.hide()
            if (isPlaying || !hasVideo || !isPrepared || isInPip) {
                frameText.clear()
                frameText.isRecognizing = false
                return@LaunchedEffect
            }
            frameText.clear()
            delay(FRAME_OCR_SETTLE_MS)
            val textureView = videoTextureView ?: return@LaunchedEffect
            if (!textureView.isAvailable) return@LaunchedEffect
            val captureWidth = FRAME_OCR_CAPTURE_WIDTH
            val captureHeight = (captureWidth / videoAspectRatio.coerceIn(0.2f, 5f)).roundToInt().coerceIn(64, FRAME_OCR_CAPTURE_WIDTH * 3)
            val frame = try { textureView.getBitmap(captureWidth, captureHeight) } catch (_: Throwable) { null } ?: return@LaunchedEffect
            frameText.isRecognizing = true
            try {
                val chars = recognizeFrameChars(frame, currentLang.code, FRAME_OCR_DISPATCHER)
                val greenLines = withContext(FRAME_OCR_DISPATCHER) { detectGreenLineIndices(frame, chars) }
                if (!latestIsPlaying) frameText.replaceChars(chars, greenLines)
            } catch (ce: kotlinx.coroutines.CancellationException) {
                throw ce
            } catch (_: Throwable) {
            } finally {
                frameText.isRecognizing = false
                if (!frame.isRecycled) frame.recycle()
            }
        }

        val controlsVisible = !isInPip && (!hasVideo || showVideoHud)
        val insetsModifier = if (isInPip) {
            Modifier
        } else {
            Modifier.statusBarsPadding().navigationBarsPadding().displayCutoutPadding()
        }

        @Composable
        fun RenderTopBar(overlay: Boolean) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(if (overlay) palette.surface.copy(alpha = 0.88f) else palette.surface)
                    .then(if (overlay) Modifier.statusBarsPadding().displayCutoutPadding() else Modifier)
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp, vertical = 8.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                        if (onNavigateBack != null) {
                            OutlinedButton(
                                onClick = onNavigateBack,
                                modifier = Modifier.sizeIn(minWidth = 48.dp, minHeight = 48.dp),
                                contentPadding = PaddingValues(0.dp)
                            ) {
                                Icon(
                                    imageVector = AppIcons.ArrowBack,
                                    contentDescription = strings.backButton,
                                    tint = palette.primaryText,
                                    modifier = Modifier.size(18.dp)
                                )
                            }
                        }
                        SettingsLauncherButton(
                            onClick = onOpenSettingsRequest,
                            shape = ButtonDefaults.outlinedShape
                        )
                        if (onCopyFileRequest != null) {
                            OutlinedButton(
                                onClick = {
                                    uiScope.launch {
                                        val ok = try { onCopyFileRequest() } catch (ce: kotlinx.coroutines.CancellationException) { throw ce } catch (_: Throwable) { false }
                                        if (!ok) {
                                            Toast.makeText(context, strings.copyFileFailedMessage, Toast.LENGTH_SHORT).show()
                                        }
                                    }
                                },
                                modifier = Modifier.sizeIn(minWidth = 48.dp, minHeight = 48.dp)
                            ) {
                                Icon(
                                    imageVector = AppIcons.Share,
                                    contentDescription = strings.copyFileAction,
                                    tint = palette.primaryText,
                                    modifier = Modifier.size(18.dp)
                                )
                            }
                        }
                    }
                    Button(
                        onClick = onOpenFileRequest,
                        modifier = Modifier.widthIn(max = 200.dp).height(48.dp),
                        contentPadding = PaddingValues(horizontal = 14.dp, vertical = 4.dp)
                    ) {
                        AdaptiveButtonLabel(strings.changeFileButton, color = LocalContentColor.current)
                    }
                }
                HorizontalDivider(color = palette.border)
            }
        }

        @OptIn(ExperimentalLayoutApi::class)
        @Composable
        fun RenderBottomControls(overlay: Boolean) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(if (overlay) palette.surface.copy(alpha = 0.88f) else palette.surface)
                    .then(if (overlay) Modifier.navigationBarsPadding().displayCutoutPadding() else Modifier)
            ) {
                if (isPrepared) {
                    Column(modifier = Modifier.padding(horizontal = 16.dp, vertical = 6.dp)) {
                        Slider(
                            value = sliderPosition.coerceIn(0f, duration),
                            onValueChange = { pos -> isDragging = true; sliderPosition = pos },
                            onValueChangeFinished = {
                                isDragging = false
                                currentPosition = sliderPosition
                                controller.seekTo(sliderPosition.toLong())
                            },
                            valueRange = 0f..duration,
                            modifier = Modifier.fillMaxWidth()
                        )
                        Row(
                            modifier = Modifier.fillMaxWidth().padding(horizontal = 8.dp),
                            horizontalArrangement = Arrangement.SpaceBetween
                        ) {
                            Text(formatTime(currentPosition.toInt()), color = palette.secondaryText, fontSize = 14.sp)
                            Text(formatTime(duration.toInt()), color = palette.secondaryText, fontSize = 14.sp)
                        }
                    }
                }

                Row(
                    modifier = Modifier.fillMaxWidth().padding(bottom = 8.dp),
                    horizontalArrangement = Arrangement.Center,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    OutlinedButton(
                        enabled = isPrepared,
                        onClick = { controller.previous() },
                        modifier = Modifier.sizeIn(minWidth = 48.dp, minHeight = 48.dp)
                    ) {
                        Icon(
                            imageVector = AppIcons.SkipPrevious,
                            contentDescription = strings.backButton,
                            tint = palette.primaryText,
                            modifier = Modifier.size(20.dp)
                        )
                    }
                    Spacer(Modifier.width(12.dp))
                    Button(
                        enabled = isPrepared,
                        onClick = { controller.toggle() },
                        modifier = Modifier.sizeIn(minHeight = 48.dp)
                    ) {
                        if (isPrepared) {
                            Icon(
                                imageVector = if (isPlaying) AppIcons.Pause else AppIcons.Play,
                                contentDescription = null,
                                modifier = Modifier.size(18.dp)
                            )
                            Spacer(Modifier.width(6.dp))
                        }
                        Text(
                            text = if (!isPrepared) strings.preparingMedia else if (isPlaying) strings.pauseMedia else strings.playMedia,
                            fontSize = 16.sp,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                    Spacer(Modifier.width(12.dp))
                    OutlinedButton(
                        enabled = isPrepared && queueIndex < queue.size - 1,
                        onClick = { controller.next() },
                        modifier = Modifier.sizeIn(minWidth = 48.dp, minHeight = 48.dp)
                    ) {
                        Icon(
                            imageVector = AppIcons.SkipNext,
                            contentDescription = strings.nextTrackAction,
                            tint = palette.primaryText,
                            modifier = Modifier.size(20.dp)
                        )
                    }
                }

                FlowRow(
                    modifier = Modifier.fillMaxWidth().padding(start = 12.dp, end = 12.dp, bottom = 12.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.CenterHorizontally),
                    verticalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    PlayerMenuButton("${strings.mediaSpeed} ${formatSpeed(speed)}", palette) { close ->
                        for (v in listOf(0.5f, 0.75f, 1f, 1.25f, 1.5f, 1.75f, 2f)) {
                            DropdownMenuItem(
                                text = { Text(formatSpeed(v)) },
                                leadingIcon = if (v == speed) {
                                    { Icon(AppIcons.Check, contentDescription = null, modifier = Modifier.size(16.dp)) }
                                } else null,
                                onClick = { controller.setSpeed(v); close() }
                            )
                        }
                    }
                    if (audioTracks.size > 1) {
                        PlayerMenuButton(strings.mediaAudioTrack, palette) { close ->
                            for (t in audioTracks) {
                                DropdownMenuItem(
                                    text = { Text(t.label, maxLines = 1, overflow = TextOverflow.Ellipsis) },
                                    leadingIcon = if (t.id == selectedAudio) {
                                        { Icon(AppIcons.Check, contentDescription = null, modifier = Modifier.size(16.dp)) }
                                    } else null,
                                    onClick = { controller.selectAudioTrack(t.id); close() }
                                )
                            }
                        }
                    }
                    PlayerMenuButton(strings.mediaSubtitles, palette) { close ->
                        DropdownMenuItem(
                            text = { Text(strings.mediaSubtitlesOff) },
                            leadingIcon = if (selectedText == -1) {
                                { Icon(AppIcons.Check, contentDescription = null, modifier = Modifier.size(16.dp)) }
                            } else null,
                            onClick = { controller.selectTextTrack(-1); close() }
                        )
                        for (t in textTracks) {
                            DropdownMenuItem(
                                text = { Text(t.label, maxLines = 1, overflow = TextOverflow.Ellipsis) },
                                leadingIcon = if (t.id == selectedText) {
                                    { Icon(AppIcons.Check, contentDescription = null, modifier = Modifier.size(16.dp)) }
                                } else null,
                                onClick = { controller.selectTextTrack(t.id); close() }
                            )
                        }
                        DropdownMenuItem(
                            text = { Text(strings.mediaLoadSubtitles) },
                            onClick = { close(); subtitlePicker.launch(arrayOf("*/*")) }
                        )
                    }
                    OutlinedButton(
                        onClick = { showQueue = true },
                        modifier = Modifier.sizeIn(minHeight = 48.dp),
                        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp)
                    ) {
                        Text("${strings.mediaQueue} ${queueIndex + 1}/${queue.size.coerceAtLeast(1)}", color = palette.primaryText, fontSize = 13.sp, maxLines = 1)
                    }
                }
            }
        }

        if (playbackError != null) {
            Column(
                modifier = modifier
                    .fillMaxSize()
                    .background(palette.background)
                    .then(insetsModifier)
            ) {
                if (controlsVisible) RenderTopBar(overlay = false)
                Box(modifier = Modifier.weight(1f).fillMaxWidth()) {
                    val localizedErr = localizeEngineMessage(playbackError ?: "", currentLang)
                    Box(
                        modifier = Modifier
                            .align(Alignment.Center)
                            .fillMaxWidth(0.9f)
                            .background(palette.surface, RoundedCornerShape(20.dp))
                            .border(1.5.dp, palette.errorBadge, RoundedCornerShape(20.dp))
                            .padding(24.dp),
                        contentAlignment = Alignment.Center
                    ) {
                        Column(
                            modifier = Modifier.verticalScroll(rememberScrollState()),
                            horizontalAlignment = Alignment.CenterHorizontally
                        ) {
                            Text(
                                text = strings.formatErrorBadge,
                                color = palette.errorBadge,
                                fontWeight = FontWeight.Bold,
                                fontSize = 13.sp
                            )
                            Spacer(Modifier.height(10.dp))
                            Text(
                                text = localizedErr,
                                color = palette.primaryText,
                                fontSize = 15.sp,
                                textAlign = TextAlign.Center
                            )
                            Spacer(Modifier.height(16.dp))
                            Button(onClick = onOpenFileRequest) {
                                Text(strings.changeFileButton)
                            }
                        }
                    }
                }
            }
        } else if (hasVideo) {
            Box(
                modifier = modifier
                    .fillMaxSize()
                    .background(Color.Black)
            ) {
                val density = LocalDensity.current
                BoxWithConstraints(
                    modifier = Modifier
                        .fillMaxSize()
                        .clipToBounds()
                        .background(Color.Black)
                        .onGloballyPositioned { videoRootOffset.value = it.positionInRoot() }
                        .pointerInput(s, duration) {
                            val audioManager = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
                            val maxVol = audioManager?.getStreamMaxVolume(AudioManager.STREAM_MUSIC)?.coerceAtLeast(1) ?: 15
                            awaitEachGesture {
                                val down = awaitFirstDown(requireUnconsumed = false)
                                val downPos = down.position
                                var moved = false
                                var multiTouch = false
                                var frameLongPress = false
                                val frameHandle = if (!latestIsPlaying) {
                                    frameText.handleAt(downPos, 38.dp.toPx(), 9.dp.toPx())
                                } else {
                                    0
                                }
                                if (frameHandle != 0) {
                                    frameText.beginHandleDrag(frameHandle, downPos)
                                    frameSelectionMenu.hide()
                                }
                                val frameLongPressJob = if (frameHandle == 0 && !latestIsPlaying && frameText.chars.isNotEmpty()) {
                                    val timeout = viewConfiguration.longPressTimeoutMillis
                                    val hitDistance = maxOf(size.width, size.height) * 0.2f
                                    uiScope.launch {
                                        delay(timeout)
                                        if (!moved && !multiTouch && frameText.beginAt(downPos, hitDistance)) {
                                            frameLongPress = true
                                            singleTapJob?.cancel()
                                            frameSelectionMenu.hide()
                                            haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                                        }
                                    }
                                } else {
                                    null
                                }
                                var verticalMode = 0 // 0=none, 1=brightness(left), 2=volume(right)
                                val slop = viewConfiguration.touchSlop
                                var accPan = Offset.Zero
                                val activity = context as? Activity
                                val startBrightness = (activity?.window?.attributes?.screenBrightness ?: -1f)
                                    .let { if (it < 0f) 0.5f else it }
                                var curBrightness = startBrightness
                                val startVol = audioManager?.getStreamVolume(AudioManager.STREAM_MUSIC)?.toFloat() ?: (maxVol / 2f)
                                var curVol = startVol

                                do {
                                    val ev = awaitPointerEvent(PointerEventPass.Main)
                                    val pointerCount = ev.changes.count { it.pressed }
                                    if (pointerCount > 1) multiTouch = true
                                    if ((frameLongPress || frameHandle != 0) && pointerCount <= 1) {
                                        val pointer = ev.changes.firstOrNull { it.pressed } ?: ev.changes.first()
                                        if (frameText.extendTo(pointer.position)) {
                                            haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                        }
                                        ev.changes.forEach { it.consume() }
                                        continue
                                    }
                                    val zoomChange = ev.calculateZoom()
                                    val panChange = ev.calculatePan()
                                    accPan += panChange
                                    val totalDist = accPan.getDistance()
                                    if (pointerCount > 1 || zoomChange != 1f || videoScale > 1.05f) {
                                        if (zoomChange != 1f || totalDist > slop) {
                                            moved = true
                                            val oldScale = videoScale
                                            val newScale = (oldScale * zoomChange).coerceIn(1f, 5f)
                                            videoScale = newScale
                                            if (newScale <= 1.01f) {
                                                videoOffset = Offset.Zero
                                            } else {
                                                val maxOffX = (size.width * (newScale - 1f)) / 2f
                                                val maxOffY = (size.height * (newScale - 1f)) / 2f
                                                val rawOff = videoOffset * (newScale / oldScale) + panChange
                                                videoOffset = Offset(
                                                    rawOff.x.coerceIn(-maxOffX, maxOffX),
                                                    rawOff.y.coerceIn(-maxOffY, maxOffY)
                                                )
                                            }
                                            ev.changes.forEach { if (it.positionChanged()) it.consume() }
                                        }
                                    } else if (totalDist > slop) {
                                        moved = true
                                        if (verticalMode == 0 && abs(accPan.y) > abs(accPan.x) * 1.4f) {
                                            verticalMode = if (downPos.x < size.width / 2f) 1 else 2
                                        }
                                        if (verticalMode == 1 && activity != null) {
                                            curBrightness = (curBrightness - panChange.y / (size.height.coerceAtLeast(200) * 0.65f)).coerceIn(0.05f, 1f)
                                            didAdjustBrightness = true
                                            activity.window.attributes = activity.window.attributes.apply {
                                                screenBrightness = curBrightness
                                            }
                                            gestureIndicatorText = "${strings.brightnessLabel} ${(curBrightness * 100).roundToInt()}%"
                                            ev.changes.forEach { if (it.positionChanged()) it.consume() }
                                        } else if (verticalMode == 2 && audioManager != null) {
                                            curVol = (curVol - (panChange.y / (size.height.coerceAtLeast(200) * 0.65f)) * maxVol).coerceIn(0f, maxVol.toFloat())
                                            val targetVol = curVol.roundToInt().coerceIn(0, maxVol)
                                            try { audioManager.setStreamVolume(AudioManager.STREAM_MUSIC, targetVol, 0) } catch (_: Exception) {}
                                            val pct = ((targetVol * 100f) / maxVol).roundToInt()
                                            gestureIndicatorText = "${strings.volumeLabel} $pct%"
                                            ev.changes.forEach { if (it.positionChanged()) it.consume() }
                                        }
                                    }
                                } while (ev.changes.any { it.pressed })

                                frameLongPressJob?.cancel()
                                if (frameLongPress || frameHandle != 0) {
                                    showFrameSelectionMenu()
                                    return@awaitEachGesture
                                }
                                if (!moved && frameText.hasSelection) {
                                    frameText.clearSelection()
                                    frameSelectionMenu.hide()
                                    return@awaitEachGesture
                                }

                                if (!moved) {
                                    val now = System.currentTimeMillis()
                                    if (now - lastVideoTapMs in 40L..280L &&
                                        (downPos - lastVideoTapPos).getDistance() < 56.dp.toPx()
                                    ) {
                                        singleTapJob?.cancel()
                                        singleTapJob = null
                                        val third = size.width / 3f
                                        when {
                                            downPos.x < third && isPrepared -> {
                                                val target = (currentPosition.toLong() - 10_000L).coerceAtLeast(0L)
                                                controller.seekTo(target)
                                                currentPosition = target.toFloat()
                                                sliderPosition = currentPosition
                                                gestureIndicatorText = "-10s"
                                            }
                                            downPos.x > third * 2f && isPrepared -> {
                                                val target = (currentPosition.toLong() + 10_000L).coerceAtMost(duration.toLong())
                                                controller.seekTo(target)
                                                currentPosition = target.toFloat()
                                                sliderPosition = currentPosition
                                                gestureIndicatorText = "+10s"
                                            }
                                            else -> {
                                                if (videoScale > 1.15f) {
                                                    videoScale = 1f
                                                    videoOffset = Offset.Zero
                                                } else {
                                                    controller.toggle()
                                                }
                                            }
                                        }
                                        lastVideoTapMs = 0L
                                    } else {
                                        lastVideoTapMs = now
                                        lastVideoTapPos = downPos
                                        singleTapJob?.cancel()
                                        singleTapJob = uiScope.launch {
                                            delay(220L)
                                            showVideoHud = !showVideoHud
                                        }
                                    }
                                }
                            }
                        },
                    contentAlignment = Alignment.Center
                ) {
                    val boxW = constraints.maxWidth.toFloat().coerceAtLeast(1f)
                    val boxH = constraints.maxHeight.toFloat().coerceAtLeast(1f)
                    var lastViewportOrientation by remember { mutableStateOf(boxW > boxH) }
                    LaunchedEffect(isInPip, boxW > boxH) {
                        val curLandscape = boxW > boxH
                        if (isInPip || curLandscape != lastViewportOrientation) {
                            lastViewportOrientation = curLandscape
                            videoScale = 1f
                            videoOffset = Offset.Zero
                        }
                    }

                    val containerRatio = boxW / boxH
                    val (fittedW, fittedH) = when (aspectMode) {
                        VideoAspectMode.FIT -> if (videoAspectRatio >= containerRatio) {
                            boxW to (boxW / videoAspectRatio).coerceAtMost(boxH)
                        } else {
                            (boxH * videoAspectRatio).coerceAtMost(boxW) to boxH
                        }
                        VideoAspectMode.CROP -> if (videoAspectRatio >= containerRatio) {
                            (boxH * videoAspectRatio) to boxH
                        } else {
                            boxW to (boxW / videoAspectRatio)
                        }
                        VideoAspectMode.FILL -> boxW to boxH
                    }

                    val transformMatrix = remember(boxW, boxH, fittedW, fittedH, videoScale, videoOffset) {
                        val sx = (fittedW * videoScale) / boxW
                        val sy = (fittedH * videoScale) / boxH
                        Matrix().apply {
                            setScale(sx, sy, boxW / 2f, boxH / 2f)
                            postTranslate(videoOffset.x, videoOffset.y)
                        }
                    }
                    val latestTransformMatrix by rememberUpdatedState(transformMatrix)

                    AndroidView(
                        factory = { ctx ->
                            TextureView(ctx).apply {
                                videoTextureView = this
                                isOpaque = false
                                setTransform(latestTransformMatrix)
                                surfaceTextureListener = object : TextureView.SurfaceTextureListener {
                                    override fun onSurfaceTextureAvailable(surfaceTexture: SurfaceTexture, width: Int, height: Int) {
                                        val surf = Surface(surfaceTexture)
                                        tag = surf
                                        setTransform(latestTransformMatrix)
                                        try {
                                            s.mediaPlayer.setSurface(surf)
                                            if (isPrepared && !s.mediaPlayer.isPlaying && !controller.isAutoPlayPending) {
                                                didPrimeInitialFrame = true
                                                s.mediaPlayer.seekTo(s.mediaPlayer.currentPosition.coerceAtLeast(1))
                                            }
                                        } catch (_: Exception) {}
                                    }

                                    override fun onSurfaceTextureSizeChanged(surfaceTexture: SurfaceTexture, width: Int, height: Int) {
                                        setTransform(latestTransformMatrix)
                                    }

                                    override fun onSurfaceTextureDestroyed(surfaceTexture: SurfaceTexture): Boolean {
                                        val surf = tag as? Surface
                                        tag = null
                                        if (surf != null) {
                                            try { s.detachSurface(surf) } catch (_: Exception) {}
                                            try { surf.release() } catch (_: Exception) {}
                                        }
                                        return true
                                    }

                                    override fun onSurfaceTextureUpdated(surfaceTexture: SurfaceTexture) {}
                                }
                            }
                        },
                        update = { tv ->
                            tv.setTransform(transformMatrix)
                        },
                        modifier = Modifier.fillMaxSize()
                    )

                    val displayedFrameRect = Rect(
                        (boxW - fittedW * videoScale) / 2f + videoOffset.x,
                        (boxH - fittedH * videoScale) / 2f + videoOffset.y,
                        (boxW - fittedW * videoScale) / 2f + videoOffset.x + fittedW * videoScale,
                        (boxH - fittedH * videoScale) / 2f + videoOffset.y + fittedH * videoScale
                    )
                    SideEffect { frameText.updatePlacement(displayedFrameRect, boxW, boxH) }
                    FrameTextSelectionOverlay(
                        state = frameText,
                        isDarkTheme = true,
                        modifier = Modifier.fillMaxSize()
                    )

                    if (!isPlaying && !isInPip && (frameText.isRecognizing || (frameText.chars.isNotEmpty() && !frameText.hasSelection))) {
                        Surface(
                            color = Color(0xCC000000),
                            shape = RoundedCornerShape(16.dp),
                            modifier = Modifier
                                .align(Alignment.BottomCenter)
                                .navigationBarsPadding()
                                .padding(bottom = if (showVideoHud) 150.dp else 24.dp)
                        ) {
                            Row(
                                modifier = Modifier.padding(horizontal = 12.dp, vertical = 7.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                if (frameText.isRecognizing) {
                                    Icon(AppIcons.TextSnippet, contentDescription = null, tint = Color.White, modifier = Modifier.size(14.dp))
                                    Spacer(Modifier.width(8.dp))
                                }
                                Text(
                                    text = if (frameText.isRecognizing) strings.recognizingTextLabel else strings.frameTextAvailableHint,
                                    color = Color.White,
                                    fontSize = 12.sp
                                )
                            }
                        }
                    }

                    val zw = fittedW * videoScale
                    val zh = fittedH * videoScale
                    val rawFrameLeft = (boxW - zw) / 2f + videoOffset.x
                    val rawFrameTop = (boxH - zh) / 2f + videoOffset.y

                    val graphicCues = subtitleCues.filter { it.isGraphical && it.bitmapPng != null }
                    if (graphicCues.isNotEmpty()) {
                        Box(
                            modifier = Modifier
                                .align(Alignment.TopStart)
                                .offset { IntOffset(rawFrameLeft.roundToInt(), rawFrameTop.roundToInt()) }
                                .size(with(density) { zw.toDp() }, with(density) { zh.toDp() })
                        ) {
                            for (cue in graphicCues) {
                                key(cue) {
                                    val pngBytes = cue.bitmapPng
                                    if (pngBytes != null) {
                                        val bmp by produceState<ImageBitmap?>(initialValue = null, key1 = cue) {
                                            value = withContext(Dispatchers.Default) {
                                                try { BitmapFactory.decodeByteArray(pngBytes, 0, pngBytes.size)?.asImageBitmap() } catch (_: Exception) { null }
                                            }
                                        }
                                        val loadedBmp = bmp
                                        if (loadedBmp != null) {
                                            val cw = cue.canvasWidth.coerceAtLeast(1).toFloat()
                                            val ch = cue.canvasHeight.coerceAtLeast(1).toFloat()
                                            val rx = (cue.rectX / cw) * zw
                                            val ry = (cue.rectY / ch) * zh
                                            val rw = (cue.rectW.coerceAtLeast(1) / cw) * zw
                                            val rh = (cue.rectH.coerceAtLeast(1) / ch) * zh
                                            Image(
                                                bitmap = loadedBmp,
                                                contentDescription = null,
                                                contentScale = ContentScale.FillBounds,
                                                modifier = Modifier
                                                    .offset { IntOffset(rx.roundToInt(), ry.roundToInt()) }
                                                    .size(with(density) { rw.toDp() }, with(density) { rh.toDp() })
                                            )
                                        }
                                    }
                                }
                            }
                        }
                    }

                    // Anchor text subtitles to the visible viewport so CROP and pinch-to-zoom never push captions off-screen
                    subtitle?.let { text ->
                        val textBottomPad = when {
                            isInPip -> 6.dp
                            showVideoHud -> 156.dp
                            else -> with(density) { (minOf(boxH, zh) * 0.05f).toDp() }.coerceIn(12.dp, 36.dp)
                        }
                        SubtitleOverlay(
                            text = text,
                            modifier = Modifier
                                .align(Alignment.BottomCenter)
                                .then(if (isInPip) Modifier else Modifier.navigationBarsPadding().displayCutoutPadding())
                                .padding(bottom = textBottomPad, start = 14.dp, end = 14.dp),
                            fontSize = with(density) { (minOf(boxH, zh) * 0.055f).toSp() }.value.coerceIn(12f, 22f).sp
                        )
                    }

                    if (showVideoHud && !isInPip) {
                        Surface(
                            color = Color(0x99000000),
                            shape = RoundedCornerShape(8.dp),
                            modifier = Modifier
                                .align(Alignment.TopEnd)
                                .statusBarsPadding()
                                .displayCutoutPadding()
                                .padding(top = 72.dp, end = 12.dp)
                                .clickable {
                                    aspectMode = when (aspectMode) {
                                        VideoAspectMode.FIT -> VideoAspectMode.CROP
                                        VideoAspectMode.CROP -> VideoAspectMode.FILL
                                        VideoAspectMode.FILL -> VideoAspectMode.FIT
                                    }
                                }
                        ) {
                            Text(
                                text = when (aspectMode) {
                                    VideoAspectMode.FIT -> strings.aspectFit
                                    VideoAspectMode.CROP -> strings.aspectCrop
                                    VideoAspectMode.FILL -> strings.aspectFill
                                },
                                color = Color.White,
                                fontSize = 12.sp,
                                fontWeight = FontWeight.Medium,
                                modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp)
                            )
                        }
                    }

                    gestureIndicatorText?.let { indicator ->
                        Surface(
                            color = Color(0xB3000000),
                            shape = RoundedCornerShape(10.dp),
                            modifier = Modifier.align(Alignment.Center)
                        ) {
                            Text(
                                text = indicator,
                                color = Color.White,
                                fontSize = 16.sp,
                                fontWeight = FontWeight.SemiBold,
                                modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp)
                            )
                        }
                    }
                }

                if (controlsVisible) {
                    Box(modifier = Modifier.align(Alignment.TopCenter)) {
                        RenderTopBar(overlay = true)
                    }
                    Box(modifier = Modifier.align(Alignment.BottomCenter)) {
                        RenderBottomControls(overlay = true)
                    }
                }
            }
        } else {
            Column(
                modifier = modifier
                    .fillMaxSize()
                    .background(palette.background)
                    .then(insetsModifier)
            ) {
                if (controlsVisible) RenderTopBar(overlay = false)
                Column(
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxWidth()
                        .verticalScroll(rememberScrollState())
                        .padding(horizontal = 16.dp, vertical = 12.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.Center
                ) {
                    val art = s.albumArt
                    if (art != null && !art.isRecycled) {
                        Image(
                            bitmap = art.asImageBitmap(),
                            contentDescription = strings.albumArtDescription,
                            modifier = Modifier.sizeIn(maxWidth = 220.dp, maxHeight = 220.dp).padding(12.dp)
                        )
                    } else {
                        Box(
                            modifier = Modifier
                                .size(180.dp)
                                .background(palette.surface, RoundedCornerShape(16.dp))
                                .border(1.dp, palette.border, RoundedCornerShape(16.dp)),
                            contentAlignment = Alignment.Center
                        ) {
                            Text(strings.audioLabel, color = palette.accent, fontSize = 20.sp, fontWeight = FontWeight.Bold)
                        }
                    }
                    Spacer(Modifier.height(18.dp))
                    Text(resolvedTitle, color = palette.primaryText, fontSize = 22.sp, fontWeight = FontWeight.Bold, textAlign = TextAlign.Center)
                    Spacer(Modifier.height(4.dp))
                    Text(resolvedArtist, color = palette.secondaryText, fontSize = 16.sp, textAlign = TextAlign.Center)
                    Spacer(Modifier.height(10.dp))
                    Surface(
                        shape = RoundedCornerShape(12.dp),
                        color = palette.surfaceElevated,
                        border = BorderStroke(1.dp, palette.border)
                    ) {
                        Row(
                            modifier = Modifier.padding(horizontal = 10.dp, vertical = 5.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            val deviceIcon = when (activeAudioDevice.category) {
                                me.hlebkukleuski.fullfilestudio.ui.settings.AudioDeviceCategory.BLUETOOTH,
                                me.hlebkukleuski.fullfilestudio.ui.settings.AudioDeviceCategory.WIRED -> AppIcons.Headphones
                                me.hlebkukleuski.fullfilestudio.ui.settings.AudioDeviceCategory.USB_DAC -> AppIcons.UsbAudio
                                else -> AppIcons.VolumeUp
                            }
                            Icon(
                                imageVector = deviceIcon,
                                contentDescription = activeAudioDevice.getLocalizedDeviceName(strings),
                                tint = palette.accent,
                                modifier = Modifier.size(16.dp)
                            )
                            Text(
                                text = "${activeAudioDevice.getLocalizedDeviceName(strings)} • $effectiveAudioQualityText",
                                color = palette.accent,
                                fontSize = 12.sp,
                                fontWeight = FontWeight.SemiBold
                            )
                        }
                    }
                    subtitle?.let {
                        Spacer(Modifier.height(16.dp))
                        Text(it, color = palette.primaryText, fontSize = 18.sp, textAlign = TextAlign.Center)
                    }
                }
                if (controlsVisible) RenderBottomControls(overlay = false)
            }
        }

        if (showQueue) {
            AlertDialog(
                onDismissRequest = { showQueue = false },
                title = { Text(strings.mediaQueue) },
                text = {
                    LazyColumn(modifier = Modifier.fillMaxWidth().heightIn(max = 420.dp)) {
                        itemsIndexed(queue) { i, item ->
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clickable(enabled = i != queueIndex && (item.uri != null || item.archivePfd != null)) { controller.playAt(i) }
                                    .padding(vertical = 6.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                if (i == queueIndex) {
                                    Icon(
                                        imageVector = AppIcons.Play,
                                        contentDescription = null,
                                        tint = palette.accent,
                                        modifier = Modifier.size(16.dp)
                                    )
                                    Spacer(Modifier.width(6.dp))
                                }
                                Text(
                                    text = if (i == queueIndex) item.title else "${i + 1}. ${item.title}",
                                    color = if (i == queueIndex) palette.accent else palette.primaryText,
                                    fontWeight = if (i == queueIndex) FontWeight.Bold else FontWeight.Normal,
                                    maxLines = 2,
                                    overflow = TextOverflow.Ellipsis,
                                    modifier = Modifier.weight(1f)
                                )
                                if (i > 0) {
                                    TextButton(
                                        onClick = { controller.moveInQueue(i, i - 1) },
                                        modifier = Modifier.sizeIn(minWidth = 48.dp, minHeight = 48.dp),
                                        contentPadding = PaddingValues(0.dp)
                                    ) {
                                        Icon(AppIcons.ArrowUpward, contentDescription = strings.moveUpAction, modifier = Modifier.size(18.dp))
                                    }
                                }
                                if (i < queue.size - 1) {
                                    TextButton(
                                        onClick = { controller.moveInQueue(i, i + 1) },
                                        modifier = Modifier.sizeIn(minWidth = 48.dp, minHeight = 48.dp),
                                        contentPadding = PaddingValues(0.dp)
                                    ) {
                                        Icon(AppIcons.ArrowDownward, contentDescription = strings.moveDownAction, modifier = Modifier.size(18.dp))
                                    }
                                }
                                if (i != queueIndex) {
                                    TextButton(
                                        onClick = { controller.removeFromQueue(i) },
                                        modifier = Modifier.sizeIn(minWidth = 48.dp, minHeight = 48.dp),
                                        contentPadding = PaddingValues(0.dp)
                                    ) {
                                        Icon(AppIcons.Close, contentDescription = strings.closeBtn, modifier = Modifier.size(18.dp))
                                    }
                                }
                            }
                        }
                    }
                },
                confirmButton = {
                    TextButton(onClick = { queuePicker.launch(arrayOf("audio/*", "video/*")) }) { Text(strings.mediaAddFiles) }
                },
                dismissButton = {
                    TextButton(onClick = { showQueue = false }) { Text(strings.mediaClose) }
                }
            )
        }
    }
}
