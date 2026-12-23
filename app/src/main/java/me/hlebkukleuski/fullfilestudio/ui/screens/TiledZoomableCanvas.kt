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

package me.hlebkukleuski.fullfilestudio.ui.screens

import me.hlebkukleuski.fullfilestudio.ui.viewer.CopyAllTextProgressPill
import me.hlebkukleuski.fullfilestudio.ui.viewer.buildOcrSelectionText
import me.hlebkukleuski.fullfilestudio.ui.viewer.recognizeSessionPageText
import me.hlebkukleuski.fullfilestudio.ui.viewer.collectDocumentText
import me.hlebkukleuski.fullfilestudio.ui.viewer.MAX_CLIPBOARD_TEXT_CHARS
import kotlinx.coroutines.Job
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.graphics.Bitmap
import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.activity.compose.LocalActivity
import android.content.pm.ActivityInfo
import androidx.compose.runtime.DisposableEffect
import androidx.activity.compose.PredictiveBackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import me.hlebkukleuski.fullfilestudio.browser.HtmlSandboxActivity
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.VectorConverter
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.displayCutoutPadding
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.magnifier
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInRoot
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlin.math.abs
import kotlin.math.min
import kotlin.math.roundToInt
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import me.hlebkukleuski.fullfilestudio.core.document.mesh.MeshScene
import me.hlebkukleuski.fullfilestudio.core.engine.DocumentSession
import me.hlebkukleuski.fullfilestudio.data.settings.AppLanguage
import me.hlebkukleuski.fullfilestudio.data.settings.AppThemeMode
import me.hlebkukleuski.fullfilestudio.ui.theme.LocalAppSettingsManager
import me.hlebkukleuski.fullfilestudio.ocr.PaddleOcrManager
import me.hlebkukleuski.fullfilestudio.ui.i18n.stringsForLanguage
import me.hlebkukleuski.fullfilestudio.ui.reader.PersistedViewerState
import me.hlebkukleuski.fullfilestudio.ui.reader.ProxyDocumentSession
import me.hlebkukleuski.fullfilestudio.ui.theme.LocalAppPalette
import me.hlebkukleuski.fullfilestudio.ui.theme.LocalAppStrings
import me.hlebkukleuski.fullfilestudio.ui.viewer.BASE_REFLOW_FONT_SIZE_SP
import me.hlebkukleuski.fullfilestudio.ui.viewer.BitmapGestureContext
import me.hlebkukleuski.fullfilestudio.ui.viewer.BitmapTileCanvasViewport
import me.hlebkukleuski.fullfilestudio.ui.viewer.FloatingTextSelectionBar
import me.hlebkukleuski.fullfilestudio.ui.viewer.HtmlViewerController
import me.hlebkukleuski.fullfilestudio.ui.viewer.MediaRenderScreen
import me.hlebkukleuski.fullfilestudio.ui.viewer.Mesh3dSurfaceViewport
import me.hlebkukleuski.fullfilestudio.ui.viewer.ObserveSettledViewerStatePersistence
import me.hlebkukleuski.fullfilestudio.ui.viewer.OcrCacheEntry
import me.hlebkukleuski.fullfilestudio.ui.viewer.OfflineHtmlViewer
import me.hlebkukleuski.fullfilestudio.ui.viewer.PresentationFloatingControlRail
import me.hlebkukleuski.fullfilestudio.ui.viewer.PresentationFloatingSearchBar
import me.hlebkukleuski.fullfilestudio.ui.viewer.REFLOW_IMAGE_MARKER_REGEX
import me.hlebkukleuski.fullfilestudio.ui.viewer.computeDocumentPageBoundsOnBuffer
import me.hlebkukleuski.fullfilestudio.ui.viewer.mapOcrPayloadToUi
import me.hlebkukleuski.fullfilestudio.ui.viewer.ReflowDocumentViewport
import me.hlebkukleuski.fullfilestudio.ui.viewer.SpeakerNotesDialog
import me.hlebkukleuski.fullfilestudio.ui.viewer.SpreadsheetColumnFilterDialog
import me.hlebkukleuski.fullfilestudio.ui.viewer.SpreadsheetDockedCopyBar
import me.hlebkukleuski.fullfilestudio.ui.viewer.SpreadsheetFilterColumnUi
import me.hlebkukleuski.fullfilestudio.ui.viewer.SpreadsheetFilterStateUi
import me.hlebkukleuski.fullfilestudio.ui.viewer.SpreadsheetFilterStatusBar
import me.hlebkukleuski.fullfilestudio.ui.viewer.SpreadsheetSheetTabsRow
import me.hlebkukleuski.fullfilestudio.ui.viewer.buildClearAllFiltersCommand
import me.hlebkukleuski.fullfilestudio.ui.viewer.buildClearColumnFilterCommand
import me.hlebkukleuski.fullfilestudio.ui.viewer.buildSetColumnCustomFilterCommand
import me.hlebkukleuski.fullfilestudio.ui.viewer.buildSetColumnFilterCommand
import me.hlebkukleuski.fullfilestudio.ui.viewer.buildSortColumnCommand
import me.hlebkukleuski.fullfilestudio.ui.viewer.buildToggleAutoFilterCommand
import me.hlebkukleuski.fullfilestudio.ui.viewer.parseSheetFilterColumnValuesJson
import me.hlebkukleuski.fullfilestudio.ui.viewer.parseSheetFilterStateJson
import me.hlebkukleuski.fullfilestudio.ui.viewer.TableRowLayoutMeta
import me.hlebkukleuski.fullfilestudio.ui.viewer.ViewerBottomControlBar
import me.hlebkukleuski.fullfilestudio.ui.viewer.ViewerCanvasController
import me.hlebkukleuski.fullfilestudio.ui.viewer.ViewerMetadataAndAnimationEffects
import me.hlebkukleuski.fullfilestudio.ui.viewer.ViewerOcrAndHighlightEffects
import me.hlebkukleuski.fullfilestudio.ui.viewer.ViewerReflowPaginationEffect
import me.hlebkukleuski.fullfilestudio.ui.viewer.ViewerSearchResultsDropdown
import me.hlebkukleuski.fullfilestudio.ui.viewer.ViewerSessionErrorOverlay
import me.hlebkukleuski.fullfilestudio.ui.viewer.ViewerTileAndRegionRenderEffects
import me.hlebkukleuski.fullfilestudio.ui.viewer.ViewerTileGridCache
import me.hlebkukleuski.fullfilestudio.ui.viewer.ViewerTopToolbar
import me.hlebkukleuski.fullfilestudio.ui.viewer.applyViewerZoomStep
import me.hlebkukleuski.fullfilestudio.ui.viewer.copyViewerSelectionToClipboard
import me.hlebkukleuski.fullfilestudio.ui.viewer.extractSlideSpeakerNotes
import me.hlebkukleuski.fullfilestudio.ui.viewer.rememberViewerSessionFlags
import me.hlebkukleuski.fullfilestudio.ui.viewer.resolveMediaPlaybackSession
import me.hlebkukleuski.fullfilestudio.ui.viewer.selectViewerSearchResult
import me.hlebkukleuski.fullfilestudio.ui.viewer.stripBoundedNativeMarkers
import me.hlebkukleuski.fullfilestudio.ui.viewer.stripSlideNotesAndMeta
import me.hlebkukleuski.fullfilestudio.ui.viewer.triggerViewerDocumentSearch
import me.hlebkukleuski.fullfilestudio.ui.viewer.rememberSelectionActionMenu
import me.hlebkukleuski.fullfilestudio.ui.viewer.TextRecognitionIndicator
import me.hlebkukleuski.fullfilestudio.ui.theme.LocalSupportState

@OptIn(ExperimentalCoroutinesApi::class)
private val OCR_BACKGROUND_DISPATCHER = Dispatchers.Default.limitedParallelism(1)

@Composable
fun TiledZoomableCanvas(
    session: DocumentSession?,
    modifier: Modifier = Modifier,
    initialViewerState: PersistedViewerState = PersistedViewerState(),
    initialViewerStateProvider: (() -> PersistedViewerState)? = null,
    onSyncViewerState: (PersistedViewerState) -> Unit = {},
    onOpenFileRequest: () -> Unit = {},
    onOpenSettingsRequest: () -> Unit = {},
    onOpenHexFallbackRequest: () -> Unit = {},
    onNavigateBack: (() -> Unit)? = null,
    onAttachCompanionFolder: (() -> Unit)? = null,
    onCopyFileRequest: (suspend () -> Boolean)? = null,
    onCopyLargeTextRequest: suspend (String) -> Boolean = { false },
    documentTitleProvider: () -> String = { "" },
    isExternalDrawerOpen: Boolean = false
) {
    if (session == null) return

    val mediaPlaybackSession = remember(session) { resolveMediaPlaybackSession(session) }
    if (mediaPlaybackSession != null) {
        MediaRenderScreen(
            session = mediaPlaybackSession,
            onOpenFileRequest = onOpenFileRequest,
            onOpenSettingsRequest = onOpenSettingsRequest,
            onNavigateBack = onNavigateBack,
            onCopyFileRequest = onCopyFileRequest,
            modifier = modifier
        )
        return
    }

    val palette = LocalAppPalette.current
    val strings = LocalAppStrings.current
    val settingsManager = LocalAppSettingsManager.current
    val currentLang = remember(strings) {
        AppLanguage.entries.firstOrNull { strings == stringsForLanguage(it) } ?: AppLanguage.EN
    }
    val coroutineScope = rememberCoroutineScope()
    val focusManager = LocalFocusManager.current
    val haptic = LocalHapticFeedback.current
    val selectionMenu = rememberSelectionActionMenu(strings)
    val viewportRootOffset = remember { mutableStateOf(Offset.Zero) }
    val supportSettings = LocalSupportState.current

    val initialFlags = rememberViewerSessionFlags(session, isDetectedHexContent = false)
    val controller = remember(session) {
        val seedState = initialViewerStateProvider?.invoke() ?: initialViewerState
        ViewerCanvasController(
            initialState = seedState,
            isHorizontalLayout = initialFlags.isHorizontalLayout,
            defaultHtmlBrowserMode = initialFlags.isHtmlSession
        )
    }
    val transform = controller.transform
    val frame = controller.frame
    val reflow = controller.reflow
    val search = controller.search
    val selection = controller.selection
    val orbit3d = controller.orbit3d
    val slide = controller.slide

    val flags = rememberViewerSessionFlags(session, frame.isDetectedHexContent)
    var hasManualHtmlModeToggle by remember(session) { mutableStateOf(false) }
    LaunchedEffect(session, flags.isHtmlSession) {
        val seedMode = (initialViewerStateProvider?.invoke() ?: initialViewerState).htmlBrowserMode
        if (flags.isHtmlSession && seedMode == null && !hasManualHtmlModeToggle && !controller.transform.isHtmlBrowserMode) {
            controller.updateTransform { it.copy(isHtmlBrowserMode = true) }
        }
    }
    val tileCache = remember(session) { ViewerTileGridCache() }
    val htmlController = remember(session) { HtmlViewerController() }

    val predictiveBackScale = remember { Animatable(1f) }
    val predictiveBackAlpha = remember { Animatable(1f) }
    val predictiveBackCornerRadius = remember { Animatable(0f) }
    val searchDropdownListState = rememberLazyListState()
    val searchFocusRequester = remember { FocusRequester() }
    val searchHighlightAlpha = remember(session) { Animatable(0f) }
    val flingAnimatable = remember { Animatable(Offset.Zero, Offset.VectorConverter) }
    val pageTransitionProgress = remember(session) { Animatable(1f) }

    ObserveSettledViewerStatePersistence(
        controller = controller,
        flingAnimatable = flingAnimatable,
        onSyncViewerState = onSyncViewerState
    )

    var focusSearchFieldOnOpen by remember(session) { mutableStateOf(true) }
    LaunchedEffect(search.isVisible) {
        if (search.isVisible) {
            if (focusSearchFieldOnOpen) {
                delay(40)
                runCatching { searchFocusRequester.requestFocus() }
            } else {
                focusManager.clearFocus()
            }
        }
        focusSearchFieldOnOpen = true
    }

    fun clearActiveSearchHighlight() {
        controller.clearSearchHighlight()
        coroutineScope.launch { searchHighlightAlpha.snapTo(0f) }
    }

    fun clearAllSelections() {
        controller.clearSelectionFields()
        selectionMenu.hide()
    }

    val normalReflowTextColor = if (palette.isDark) Color(0xFFE0E0E0) else Color(0xFF1A1C24)
    val fullReflowText = reflow.structuredDoc.cleanText
    val hasMeaningfulReflowText = remember(fullReflowText, reflow.rawFullText) {
        fullReflowText.replace(REFLOW_IMAGE_MARKER_REGEX, "").isNotBlank() ||
            reflow.rawFullText.replace(REFLOW_IMAGE_MARKER_REGEX, "").isNotBlank()
    }
    val useReflowLayout = flags.isTextReflowCandidate && hasMeaningfulReflowText && !flags.isHexSession

    ViewerMetadataAndAnimationEffects(
        session = session,
        flags = flags,
        controller = controller,
        tileCache = tileCache,
        useReflowLayout = useReflowLayout,
        normalReflowTextColor = normalReflowTextColor,
        accentHeadingColor = palette.accent
    )

    val currentSlideSpeakerNotes = remember(flags.isPresentation, reflow.currentPageNativeText) {
        extractSlideSpeakerNotes(reflow.currentPageNativeText, flags.isPresentation)
    }
    val rawCurrentPageNativeTextWithoutNotes = remember(reflow.currentPageNativeText) {
        stripSlideNotesAndMeta(reflow.currentPageNativeText)
    }
    val cleanCurrentPageNativeText = remember(rawCurrentPageNativeTextWithoutNotes) {
        stripBoundedNativeMarkers(rawCurrentPageNativeTextWithoutNotes).trim()
    }

    fun navigateToPageSmoothly(targetPage: Int) {
        val tr = controller.transform
        val clampedTarget = targetPage.coerceIn(0, (tr.totalPages - 1).coerceAtLeast(0))
        if (clampedTarget == tr.currentPage) return
        val dir = if (clampedTarget > tr.currentPage) 1 else -1
        if (!useReflowLayout) {
            controller.frame.activeBitmap?.let { bmp ->
                if (!bmp.isRecycled) {
                    try {
                        val prevCopy = controller.frame.previousPageBitmap
                        if (prevCopy != null && !prevCopy.isRecycled && prevCopy.width == bmp.width && prevCopy.height == bmp.height) {
                            android.graphics.Canvas(prevCopy).drawBitmap(bmp, 0f, 0f, null)
                        } else {
                            val freshCopy = bmp.copy(Bitmap.Config.ARGB_8888, true)
                            controller.updateFrame { it.copy(previousPageBitmap = freshCopy) }
                        }
                    } catch (_: Throwable) {}
                }
            }
        }
        controller.updateTransform {
            it.copy(
                pageTransitionDirection = dir,
                previousReflowPageIdx = if (useReflowLayout) it.currentPage else it.previousReflowPageIdx,
                currentPage = clampedTarget,
                offset = Offset.Zero
            )
        }
        controller.updateSlide { it.copy(currentAnimStep = 0) }
        tileCache.clear()
        coroutineScope.launch {
            if (!controller.transform.isDraggingSlider) {
                val durMs = if (flags.isPresentation) controller.slide.transitionDurationMs else 220
                pageTransitionProgress.snapTo(0f)
                pageTransitionProgress.animateTo(1f, tween(durationMillis = durMs, easing = FastOutSlowInEasing))
            } else {
                pageTransitionProgress.snapTo(1f)
            }
            controller.updateTransform { it.copy(previousReflowPageIdx = -1) }
        }
    }

    val activeReflowIllustrationIndices = remember(
        transform.currentPage, reflow.viewportPageRanges, reflow.structuredDoc.imageAnchors, useReflowLayout, fullReflowText
    ) {
        if (!useReflowLayout || reflow.structuredDoc.imageAnchors.isEmpty()) {
            emptyList()
        } else {
            val range = reflow.viewportPageRanges.getOrElse(transform.currentPage.coerceIn(0, (reflow.viewportPageRanges.size - 1).coerceAtLeast(0))) {
                0 until minOf(3500, fullReflowText.length)
            }
            val isLastPage = reflow.viewportPageRanges.isEmpty() || transform.currentPage >= reflow.viewportPageRanges.size - 1
            val upperBound = if (isLastPage) Int.MAX_VALUE else range.last
            val matched = reflow.structuredDoc.imageAnchors.filter { it.charOffsetInCleanText in range.first..upperBound }.map { it.imageIndex }.distinct()
            when {
                matched.isNotEmpty() -> matched
                transform.currentPage == 0 && reflow.structuredDoc.imageAnchors.first().charOffsetInCleanText == 0 -> listOf(reflow.structuredDoc.imageAnchors.first().imageIndex)
                else -> emptyList()
            }
        }
    }
    var selectedReflowIllustrationPos by remember(transform.currentPage, activeReflowIllustrationIndices) { mutableIntStateOf(0) }
    val activeReflowIllustrationIndex = activeReflowIllustrationIndices.getOrElse(
        selectedReflowIllustrationPos.coerceIn(0, (activeReflowIllustrationIndices.size - 1).coerceAtLeast(0))
    ) { -1 }

    var direct3dScene by remember(session) { mutableStateOf<MeshScene?>(null) }
    var direct3dUnavailable by remember(session) { mutableStateOf(false) }

    var sheetFilterState by remember(session) { mutableStateOf<SpreadsheetFilterStateUi?>(null) }
    var activeSheetFilterColumn by remember(session) { mutableStateOf<SpreadsheetFilterColumnUi?>(null) }
    LaunchedEffect(session, flags.isSpreadsheet, transform.activeSheetIndex, frame.stateChangeTrigger, frame.isInitialMetaLoaded) {
        if (!flags.isSpreadsheet || !frame.isInitialMetaLoaded) {
            sheetFilterState = null
            activeSheetFilterColumn = null
            return@LaunchedEffect
        }
        val expectedSheet = transform.activeSheetIndex
        val parsed = withContext(Dispatchers.IO) {
            val activeNow = try { session.getActiveSheetIndex() } catch (_: Exception) { expectedSheet }
            if (activeNow != expectedSheet) return@withContext null
            try { parseSheetFilterStateJson(session.getSheetFilterStateJson()) } catch (_: Exception) { null }
        }
        if (parsed != null && controller.transform.activeSheetIndex == expectedSheet) {
            sheetFilterState = parsed
        }
    }

    fun openSpreadsheetFilterColumn(col: Int) {
        coroutineScope.launch(Dispatchers.IO) {
            val colUi = try {
                parseSheetFilterColumnValuesJson(session.getSheetFilterColumnValuesJson(col))
            } catch (_: Exception) {
                null
            }
            withContext(Dispatchers.Main) {
                if (colUi != null) {
                    activeSheetFilterColumn = colUi
                }
            }
        }
    }

    fun executeSpreadsheetFilterCommand(commandJson: String, closeDialog: Boolean = true) {
        coroutineScope.launch(Dispatchers.IO) {
            val changed = try { session.applySheetFilterCommand(commandJson) } catch (_: Exception) { false }
            val refreshed = try { parseSheetFilterStateJson(session.getSheetFilterStateJson()) } catch (_: Exception) { null }
            withContext(Dispatchers.Main) {
                if (closeDialog) activeSheetFilterColumn = null
                if (refreshed != null) sheetFilterState = refreshed
                if (changed) {
                    clearAllSelections()
                    clearActiveSearchHighlight()
                    controller.replaceSearchJob(null)
                    controller.updateSearch {
                        it.copy(
                            lastExecutedQuery = "",
                            hasExecuted = false,
                            isSearching = false,
                            results = emptyList(),
                            selectedMatchIndex = -1,
                            isDropdownExpanded = false
                        )
                    }
                    controller.updateTransform { it.copy(offset = Offset(it.offset.x, 0f)) }
                    controller.updateFrame { it.copy(stateChangeTrigger = it.stateChangeTrigger + 1) }
                }
            }
        }
    }
    LaunchedEffect(session, flags.is3D, frame.stateChangeTrigger, frame.isInitialMetaLoaded, direct3dUnavailable) {
        if (!flags.is3D || !frame.isInitialMetaLoaded) {
            direct3dScene = null
            return@LaunchedEffect
        }
        val proxy = session as? ProxyDocumentSession
        val directSource = session as? me.hlebkukleuski.fullfilestudio.core.document.mesh.MeshSceneSource
        val loaded = if ((proxy != null || directSource != null) && !direct3dUnavailable) {
            withContext(Dispatchers.Default) {
                proxy?.getHostMeshScene() ?: directSource?.exportMeshScene()
            }
        } else {
            null
        }
        val animDur = withContext(Dispatchers.Default) { session.getAnimationDuration() }
        val clipList = withContext(Dispatchers.Default) { session.getAnimationClips() }
        direct3dScene = loaded?.takeIf { it.vertexCount > 0 }
        val flatDefault: Boolean
        val supportsColor: Boolean
        if (loaded != null && loaded.vertexCount > 0) {
            flatDefault = loaded.isFlat2dDefault
            supportsColor = loaded.supportsModelColorOverride
        } else {
            val caps = withContext(Dispatchers.IO) {
                try { session.get3dSceneCapabilities() } catch (_: Throwable) { 0 }
            }
            flatDefault = (caps and 1) != 0
            supportsColor = (caps and 2) != 0
        }
        controller.updateOrbit3d { orb ->
            val shouldAutoInit = !orb.hasInitializedSceneMode
            val effective2d = when {
                orb.hasExplicitModeToggle -> orb.is2dMode
                shouldAutoInit -> flatDefault
                else -> orb.is2dMode
            }
            orb.copy(
                default2dMode = flatDefault,
                supportsModelColor = supportsColor,
                modelColorOverride = if (supportsColor) orb.modelColorOverride else 0,
                is2dMode = effective2d,
                hasInitializedSceneMode = true,
                yaw = if (shouldAutoInit && !orb.hasExplicitModeToggle && flatDefault) 0f else orb.yaw,
                pitch = if (shouldAutoInit && !orb.hasExplicitModeToggle && flatDefault) 0f else orb.pitch,
                animClips = clipList,
                animDuration = animDur,
                animPlaying = if (animDur <= 0f) false else orb.animPlaying,
                animTime = if (animDur <= 0f) -1f else orb.animTime
            )
        }
    }
    val useDirectZeroCopy3d = flags.is3D && !direct3dUnavailable && direct3dScene != null
    val shouldRunTileRenderer = (!useReflowLayout || activeReflowIllustrationIndex >= 0) && !useDirectZeroCopy3d

    ViewerTileAndRegionRenderEffects(
        session = session,
        flags = flags,
        controller = controller,
        tileCache = tileCache,
        shouldRunTileRenderer = shouldRunTileRenderer,
        useReflowLayout = useReflowLayout,
        activeReflowIllustrationIndex = activeReflowIllustrationIndex,
        isDarkTheme = palette.isDark,
        activeLang = currentLang,
        errorRenderFallbackMessage = strings.errorRenderFailed
    )

    val ocrCache = remember(session) { mutableMapOf<Long, OcrCacheEntry>() }
    val appContext = LocalContext.current.applicationContext
    val clipManager = remember { appContext.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager }
    LaunchedEffect(Unit) { PaddleOcrManager.initialize(appContext) }

    val hasUiStateToDismiss = transform.isHtmlBrowserMode || search.isVisible ||
        slide.showSpeakerNotesDialog || selection.hasActiveTextSelection || transform.scale > 1.05f ||
        (flags.is3D && (abs(orbit3d.panX) > 0.05f || abs(orbit3d.panY) > 0.05f))

    BackHandler(enabled = !isExternalDrawerOpen && hasUiStateToDismiss) {
        when {
            selection.hasActiveTextSelection -> clearAllSelections()
            search.isVisible -> {
                controller.updateSearch { it.copy(isVisible = false, query = "", isDropdownExpanded = false) }
                controller.replaceSearchJob(null)
                clearActiveSearchHighlight()
                htmlController.clearMatches()
                focusManager.clearFocus()
            }
            transform.isHtmlBrowserMode -> controller.updateTransform { it.copy(isHtmlBrowserMode = false) }
            slide.showSpeakerNotesDialog -> controller.updateSlide { it.copy(showSpeakerNotesDialog = false) }
            flags.is3D && (transform.scale > 1.05f || abs(orbit3d.panX) > 0.05f || abs(orbit3d.panY) > 0.05f) -> {
                controller.reset3dCamera()
                controller.updateTransform { it.copy(scale = 1f, offset = Offset.Zero) }
            }
            transform.scale > 1.05f -> {
                controller.updateTransform { it.copy(scale = 1f, offset = Offset.Zero) }
                tileCache.activeTileZoomPermille = 0
            }
        }
    }

    val hostActivity = LocalActivity.current
    DisposableEffect(hostActivity, flags.isPresentation) {
        val act = hostActivity
        if (act == null || !flags.isPresentation) {
            onDispose { }
        } else {
            val previous = act.requestedOrientation
            act.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
            onDispose { act.requestedOrientation = previous }
        }
    }

    LaunchedEffect(session) {
        predictiveBackScale.snapTo(1f)
        predictiveBackAlpha.snapTo(1f)
        predictiveBackCornerRadius.snapTo(0f)
    }

    PredictiveBackHandler(enabled = !isExternalDrawerOpen && onNavigateBack != null && !hasUiStateToDismiss) { progress ->
        try {
            progress.collect { backEvent ->
                val p = backEvent.progress
                predictiveBackScale.snapTo(1f - p * 0.14f)
                predictiveBackAlpha.snapTo(1f - p * 0.15f)
                predictiveBackCornerRadius.snapTo(p * 28f)
            }
            onNavigateBack?.invoke()
        } catch (_: CancellationException) {
            kotlinx.coroutines.withContext(kotlinx.coroutines.NonCancellable) {
                predictiveBackScale.animateTo(1f, tween(250, easing = FastOutSlowInEasing))
                predictiveBackAlpha.animateTo(1f, tween(250, easing = FastOutSlowInEasing))
                predictiveBackCornerRadius.animateTo(0f, tween(250, easing = FastOutSlowInEasing))
            }
        } finally {
            kotlinx.coroutines.withContext(kotlinx.coroutines.NonCancellable) {
                predictiveBackScale.snapTo(1f)
                predictiveBackAlpha.snapTo(1f)
                predictiveBackCornerRadius.snapTo(0f)
            }
        }
    }

    ViewerOcrAndHighlightEffects(
        session = session,
        flags = flags,
        controller = controller,
        ocrCache = ocrCache,
        ocrDispatcher = OCR_BACKGROUND_DISPATCHER,
        isDarkTheme = palette.isDark,
        activeLang = currentLang,
        useReflowLayout = useReflowLayout,
        rawCurrentPageNativeTextWithoutNotes = rawCurrentPageNativeTextWithoutNotes,
        cleanCurrentPageNativeText = cleanCurrentPageNativeText,
        pageTransitionProgress = pageTransitionProgress,
        searchHighlightAlpha = searchHighlightAlpha,
        onClearAllSelections = ::clearAllSelections
    )

    val isSearchSupported = (flags.isHtmlSession && transform.isHtmlBrowserMode) || !flags.is3D

    fun triggerDocumentSearch() {
        triggerViewerDocumentSearch(
            session = session,
            flags = flags,
            controller = controller,
            htmlController = htmlController,
            focusManager = focusManager,
            coroutineScope = coroutineScope,
            searchDropdownListState = searchDropdownListState,
            useReflowLayout = useReflowLayout,
            fullReflowText = fullReflowText,
            ocrCache = ocrCache,
            ocrDispatcher = OCR_BACKGROUND_DISPATCHER,
            isDarkTheme = palette.isDark,
            langCode = currentLang.code,
            langOrdinal = currentLang.ordinal,
            htmlSourceText = reflow.rawFullText.ifBlank { cleanCurrentPageNativeText },
            reflowIllustrationAnchors = reflow.structuredDoc.imageAnchors
        )
    }

    fun findInDocument(query: String) {
        val q = query.trim()
        if (q.isEmpty()) return
        clearAllSelections()
        if (!controller.search.isVisible) focusSearchFieldOnOpen = false
        controller.updateSearch { it.copy(isVisible = true, query = q, hasExecuted = false) }
        triggerDocumentSearch()
    }

    val htmlSandboxLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.StartActivityForResult()
    ) { result ->
        if (result.resultCode == HtmlSandboxActivity.RESULT_VIEW_SOURCE) {
            hasManualHtmlModeToggle = true
            clearAllSelections()
            controller.updateTransform { it.copy(isHtmlBrowserMode = false) }
        }
    }

    fun openInHtmlJsSandbox() {
        val htmlPayload = reflow.rawFullText.ifBlank { cleanCurrentPageNativeText }
        val docTitle = documentTitleProvider().ifBlank { strings.openHtmlJsSandboxButton }
        val activeThemeMode = settingsManager?.themeMode?.value
            ?: if (palette.isDark) AppThemeMode.DARK else AppThemeMode.LIGHT
        val intent = HtmlSandboxActivity.createLaunchIntent(
            context = appContext,
            htmlSource = htmlPayload,
            title = docTitle,
            initialJavascriptEnabled = true,
            themeMode = activeThemeMode,
            language = currentLang
        )
        if (intent == null) {
            Toast.makeText(appContext, strings.errorRenderFailed, Toast.LENGTH_SHORT).show()
            return
        }
        try {
            htmlSandboxLauncher.launch(intent)
        } catch (_: Throwable) {
            Toast.makeText(appContext, strings.errorRenderFailed, Toast.LENGTH_SHORT).show()
        }
    }

    fun copyActiveSelection(fullPageTextForReflow: String) {
        val sel = controller.selection
        if (!useReflowLayout && sel.selStartChar >= 0 && sel.ocrChars.isNotEmpty() && cleanCurrentPageNativeText.isBlank()) {
            supportSettings?.onLongTextRecognized(sel.ocrChars.size)
        }
        copyViewerSelectionToClipboard(
            session = session, clipManager = clipManager, coroutineScope = coroutineScope,
            useReflowLayout = useReflowLayout, isSpreadsheet = flags.isSpreadsheet,
            fullPageTextForReflow = fullPageTextForReflow, textSelStart = sel.textSelStart, textSelEnd = sel.textSelEnd,
            sheetSelStartRow = sel.sheetSelStartRow, sheetSelStartCol = sel.sheetSelStartCol,
            sheetSelEndRow = sel.sheetSelEndRow, sheetSelEndCol = sel.sheetSelEndCol,
            ocrChars = sel.ocrChars, selStartChar = sel.selStartChar, selEndChar = sel.selEndChar,
            cleanCurrentPageNativeText = cleanCurrentPageNativeText, onClearSelections = ::clearAllSelections,
            onCopiedFeedback = { copied ->
                Toast.makeText(appContext, "${strings.copyActionButton}: ${copied.take(40)}", Toast.LENGTH_SHORT).show()
            }
        )
    }

    var copyAllProgress by remember(session) { mutableStateOf<Pair<Int, Int>?>(null) }
    var copyAllJob by remember(session) { mutableStateOf<Job?>(null) }

    fun deliverCopiedText(text: String, usedOcr: Boolean) {
        coroutineScope.launch {
            val trimmed = text.trim()
            if (trimmed.isEmpty()) {
                Toast.makeText(appContext, strings.noTextFoundMessage, Toast.LENGTH_SHORT).show()
                return@launch
            }
            val ok = if (trimmed.length <= MAX_CLIPBOARD_TEXT_CHARS) {
                try {
                    clipManager?.setPrimaryClip(ClipData.newPlainText("Document Text", trimmed))
                    clipManager != null
                } catch (_: RuntimeException) {
                    false
                }
            } else {
                onCopyLargeTextRequest(trimmed)
            }
            if (ok) {
                Toast.makeText(appContext, strings.copiedAllText(trimmed.length), Toast.LENGTH_SHORT).show()
                if (usedOcr) supportSettings?.onLongTextRecognized(trimmed.length)
            } else {
                Toast.makeText(appContext, strings.copyFileFailedMessage, Toast.LENGTH_SHORT).show()
            }
        }
    }

    fun copyAllDocumentText() {
        if (session.isCopyRestricted || copyAllJob?.isActive == true) return
        val snapLang = currentLang
        val snapDark = palette.isDark
        val snapBufW = controller.frame.activeBufferWidth.coerceIn(720, 1440)
        val snapBufH = controller.frame.activeBufferHeight.coerceIn(960, 1440)
        val snapReflow = useReflowLayout
        val snapReflowText = fullReflowText
        val snapPages = controller.transform.totalPages
        val snapActiveSheet = if (flags.isSpreadsheet) controller.transform.activeSheetIndex else -1
        val allowOcr = !flags.isHexSession && !flags.isSpreadsheet && !flags.is3D && !snapReflow
        copyAllJob = coroutineScope.launch {
            try {
                val collected = withContext(Dispatchers.IO) {
                    collectDocumentText(
                        session = session,
                        useReflowLayout = snapReflow,
                        fullReflowText = snapReflowText,
                        totalPages = snapPages,
                        allowRasterOcr = allowOcr,
                        recognizePage = { page ->
                            recognizeSessionPageText(
                                session = session,
                                pageIdx = page,
                                ocrCache = ocrCache,
                                ocrDispatcher = OCR_BACKGROUND_DISPATCHER,
                                isDarkTheme = snapDark,
                                langOrdinal = snapLang.ordinal,
                                langCode = snapLang.code,
                                maxBufWidth = snapBufW,
                                maxBufHeight = snapBufH
                            )
                        },
                        onProgress = { page, total ->
                            withContext(Dispatchers.Main) { copyAllProgress = page to total }
                        },
                        spreadsheetSheetIndex = snapActiveSheet
                    )
                }
                deliverCopiedText(collected.text, collected.usedOcr)
            } finally {
                copyAllProgress = null
                copyAllJob = null
            }
        }
    }

    fun copyCurrentFile() {
        val request = onCopyFileRequest ?: return
        coroutineScope.launch {
            val ok = try { request() } catch (ce: CancellationException) { throw ce } catch (_: Throwable) { false }
            if (!ok) {
                Toast.makeText(appContext, strings.copyFileFailedMessage, Toast.LENGTH_SHORT).show()
            }
        }
    }

    if (slide.showSpeakerNotesDialog && currentSlideSpeakerNotes.isNotEmpty()) {
        SpeakerNotesDialog(transform.currentPage, currentSlideSpeakerNotes, session.isCopyRestricted, clipManager) {
            controller.updateSlide { it.copy(showSpeakerNotesDialog = false) }
        }
    }

    val hasAnyActiveSelection = selection.hasAnyActiveSelection(useReflowLayout, flags.isSpreadsheet)
    val rootInsetsModifier = if (flags.isPresentation) Modifier.displayCutoutPadding() else Modifier.statusBarsPadding().navigationBarsPadding().displayCutoutPadding()
    val magnifierModifier = if (selection.activeDragPoint != null) {
        Modifier.magnifier(
            sourceCenter = { controller.selection.activeDragPoint ?: controller.selection.lastDragPoint },
            magnifierCenter = { (controller.selection.activeDragPoint ?: controller.selection.lastDragPoint) - Offset(0f, 110f) },
            zoom = 1.35f
        )
    } else Modifier

    Column(
        modifier = modifier
            .fillMaxSize()
            .graphicsLayer { scaleX = predictiveBackScale.value; scaleY = predictiveBackScale.value; alpha = predictiveBackAlpha.value }
            .clip(RoundedCornerShape(predictiveBackCornerRadius.value.dp))
            .background(if (flags.is3D || flags.isPresentation || flags.isTableBoundedLayout) palette.background else palette.canvasBackground)
            .then(rootInsetsModifier)
    ) {
        if (!flags.isPresentation) {
            ViewerTopToolbar(
                session = session, is3D = flags.is3D, isSearchSupported = isSearchSupported, isSearchVisible = search.isVisible,
                canShowQuickCopy = !session.isCopyRestricted && !useReflowLayout && !flags.isSpreadsheet && !(flags.isHtmlSession && transform.isHtmlBrowserMode) && !flags.is3D,
                searchQuery = search.query,
                onSearchQueryChange = { q ->
                    controller.updateSearch { s ->
                        s.copy(query = q, hasExecuted = if (q.trim() != s.lastExecutedQuery) false else s.hasExecuted)
                    }
                },
                hasExecutedSearch = search.hasExecuted, searchResultCount = search.results.size, isSearchDropdownExpanded = search.isDropdownExpanded,
                onToggleSearchVisible = {
                    val nextVis = !controller.search.isVisible
                    if (!nextVis) {
                        focusManager.clearFocus()
                        controller.updateSearch { it.copy(isVisible = false, isDropdownExpanded = false) }
                        clearActiveSearchHighlight()
                        htmlController.clearMatches()
                    } else {
                        controller.updateSearch { s ->
                            s.copy(
                                isVisible = true,
                                isDropdownExpanded = !controller.transform.isHtmlBrowserMode && s.hasExecuted && s.results.isNotEmpty()
                            )
                        }
                    }
                },
                onToggleSearchDropdown = { controller.updateSearch { it.copy(isDropdownExpanded = !it.isDropdownExpanded) } },
                onTriggerSearch = ::triggerDocumentSearch, searchFocusRequester = searchFocusRequester,
                onQuickCopyOrSelectAll = {
                    if (!session.isCopyRestricted) {
                        val curChars = controller.selection.ocrChars
                        if (cleanCurrentPageNativeText.isNotBlank()) {
                            deliverCopiedText(cleanCurrentPageNativeText, usedOcr = false)
                        } else if (curChars.isNotEmpty()) {
                            deliverCopiedText(buildOcrSelectionText(curChars, 0, curChars.lastIndex), usedOcr = true)
                        } else {
                            val fr = controller.frame
                            val liveBmp = fr.activeBitmap
                            if (liveBmp != null && !liveBmp.isRecycled) {
                                val bmpCopy = try { liveBmp.copy(Bitmap.Config.ARGB_8888, false) } catch (_: Throwable) { null }
                                if (bmpCopy != null) {
                                    val bmpCopyW = bmpCopy.width.toFloat()
                                    val bmpCopyH = bmpCopy.height.toFloat()
                                    val snapPage = fr.renderedPage
                                    val snapZ = fr.renderedZoomPermille
                                    val snapTX = fr.renderedTileX
                                    val snapTY = fr.renderedTileY
                                    val snapDocW = fr.cachedDocWidth
                                    val snapDocH = fr.cachedDocHeight
                                    val snapLang = currentLang.code
                                    coroutineScope.launch {
                                        controller.updateSelection { it.copy(isRecognizingText = true) }
                                        val payload = try {
                                            withContext(OCR_BACKGROUND_DISPATCHER) {
                                                try {
                                                    PaddleOcrManager.recognize(
                                                        bmpCopy, rawCurrentPageNativeTextWithoutNotes, snapZ, snapTX, snapTY, snapDocW, snapDocH, snapLang
                                                    )
                                                } finally {
                                                    if (!bmpCopy.isRecycled) bmpCopy.recycle()
                                                }
                                            }
                                        } finally {
                                            controller.updateSelection { it.copy(isRecognizingText = false) }
                                        }
                                        if (payload.chars.isNotEmpty() && controller.frame.renderedPage == snapPage) {
                                            val pageBounds = computeDocumentPageBoundsOnBuffer(
                                                bmpCopyW, bmpCopyH, snapDocW, snapDocH, snapZ, snapTX, snapTY, false
                                            )
                                            val (lList, cList) = mapOcrPayloadToUi(payload, pageBounds)
                                            if (controller.selection.selStartChar < 0) {
                                                controller.updateSelection { it.copy(ocrLines = lList, ocrChars = cList, ocrSourceZoomPermille = snapZ) }
                                            }
                                            deliverCopiedText(lList.joinToString("\n") { it.text }, usedOcr = true)
                                        } else if (controller.frame.renderedPage == snapPage) {
                                            Toast.makeText(appContext, strings.noTextFoundMessage, Toast.LENGTH_SHORT).show()
                                        }
                                    }
                                }
                            }
                        }
                    }
                },
                canCopyAllText = !session.isCopyRestricted && !flags.is3D,
                onCopyAllText = ::copyAllDocumentText,
                onCopyFile = if (onCopyFileRequest != null) ::copyCurrentFile else null,
                onReset3dCamera = {
                    controller.reset3dCamera()
                    controller.updateTransform { it.copy(scale = 1f, fontScaleMultiplier = 1f, offset = Offset.Zero) }
                },
                is3d2dMode = orbit3d.is2dMode,
                onToggle3dViewMode = { mode2d -> controller.set3dViewMode(mode2d) },
                supportsModelColor = orbit3d.supportsModelColor,
                selectedModelColor = orbit3d.modelColorOverride,
                onSelectModelColor = { color ->
                    controller.updateOrbit3d { it.copy(modelColorOverride = color) }
                },
                onOpenSettingsRequest = onOpenSettingsRequest, onOpenFileRequest = onOpenFileRequest,
                onNavigateBack = onNavigateBack,
                stateChangeTrigger = frame.stateChangeTrigger,
                onResourcesProvided = { controller.updateFrame { it.copy(stateChangeTrigger = it.stateChangeTrigger + 1) } },
                onAttachCompanionFolder = onAttachCompanionFolder,
                animDuration = orbit3d.animDuration, animTime = orbit3d.animTime, animPlaying = orbit3d.animPlaying,
                animClips = orbit3d.animClips, animClip = orbit3d.animClip,
                onSelectAnimClip = { idx ->
                    controller.updateOrbit3d { it.copy(animClip = idx, animTime = if (it.animPlaying) 0f else -1f) }
                },
                onToggleAnimPlay = { controller.updateOrbit3d { it.copy(animPlaying = !it.animPlaying) } },
                onSeekAnim = { t -> controller.updateOrbit3d { it.copy(animPlaying = false, animTime = t) } }
            )
        }

        if (flags.isSpreadsheet) {
            sheetFilterState?.let { filterUi ->
                SpreadsheetFilterStatusBar(
                    state = filterUi,
                    onToggleAutoFilter = { executeSpreadsheetFilterCommand(buildToggleAutoFilterCommand()) },
                    onOpenColumnFilter = ::openSpreadsheetFilterColumn,
                    onClearAllFilters = { executeSpreadsheetFilterCommand(buildClearAllFiltersCommand()) }
                )
            }
        }

        activeSheetFilterColumn?.let { colUi ->
            SpreadsheetColumnFilterDialog(
                column = colUi,
                onDismiss = { activeSheetFilterColumn = null },
                onSort = { asc ->
                    executeSpreadsheetFilterCommand(buildSortColumnCommand(colUi.col, asc), closeDialog = true)
                },
                onApplyValues = { values, allSelected, excludeMode ->
                    executeSpreadsheetFilterCommand(
                        buildSetColumnFilterCommand(colUi.col, values, allSelected, excludeMode),
                        closeDialog = true
                    )
                },
                onApplyCustomRule = { matchAll, criteria ->
                    executeSpreadsheetFilterCommand(
                        buildSetColumnCustomFilterCommand(colUi.col, matchAll, criteria),
                        closeDialog = true
                    )
                },
                onClearColumn = {
                    executeSpreadsheetFilterCommand(buildClearColumnFilterCommand(colUi.col), closeDialog = true)
                }
            )
        }

        BoxWithConstraints(
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth()
                .clipToBounds()
                .onGloballyPositioned { viewportRootOffset.value = it.positionInRoot() }
                .then(magnifierModifier)
        ) {
            val density = LocalDensity.current
            val rawViewportWidthPx = constraints.maxWidth.coerceAtLeast(100)
            val rawViewportHeightPx = constraints.maxHeight.coerceAtLeast(100)

            LaunchedEffect(rawViewportWidthPx, rawViewportHeightPx) {
                val scaleFactor = 1920f / maxOf(rawViewportWidthPx.toFloat(), rawViewportHeightPx.toFloat()).coerceAtLeast(1f)
                val targetW = ((rawViewportWidthPx * scaleFactor).roundToInt() and -2).coerceIn(320, 2400)
                val targetH = ((rawViewportHeightPx * scaleFactor).roundToInt() and -2).coerceIn(320, 2400)
                val fr = controller.frame
                if (abs(targetW - fr.activeBufferWidth) > 8 || abs(targetH - fr.activeBufferHeight) > 8) {
                    controller.updateFrame { it.copy(activeBufferWidth = targetW, activeBufferHeight = targetH) }
                }
            }

            val paddingHorizPx = with(density) { 20.dp.toPx() }
            val paddingVertPx = with(density) { 14.dp.toPx() }
            val availWidthPx = (rawViewportWidthPx - (paddingHorizPx * 2f).toInt()).coerceAtLeast(100)
            val availHeightPx = (rawViewportHeightPx - (paddingVertPx * 2f).toInt()).coerceAtLeast(100)
            val illustrationReservedHeightPx = with(density) { 216.dp.toPx() }.toInt()
            val textMeasurer = rememberTextMeasurer(cacheSize = 0)
            val reflowTextStyle = remember(transform.fontScaleMultiplier, normalReflowTextColor) {
                TextStyle(
                    color = normalReflowTextColor,
                    fontSize = (BASE_REFLOW_FONT_SIZE_SP * transform.fontScaleMultiplier).sp,
                    lineHeight = (BASE_REFLOW_FONT_SIZE_SP * 1.4f * transform.fontScaleMultiplier).sp
                )
            }

            ViewerReflowPaginationEffect(
                controller = controller,
                useReflowLayout = useReflowLayout,
                fullReflowText = fullReflowText,
                textMeasurer = textMeasurer,
                reflowTextStyle = reflowTextStyle,
                availWidthPx = availWidthPx,
                availHeightPx = availHeightPx,
                illustrationReservedHeightPx = illustrationReservedHeightPx
            )

            val currentRange = remember(useReflowLayout, fullReflowText, reflow.viewportPageRanges, transform.currentPage) {
                if (useReflowLayout && fullReflowText.isNotEmpty()) {
                    if (reflow.viewportPageRanges.isNotEmpty()) reflow.viewportPageRanges.getOrElse(transform.currentPage.coerceIn(0, reflow.viewportPageRanges.lastIndex)) { 0 until 0 }
                    else 0 until min(fullReflowText.length, 4500)
                } else 0 until 0
            }
            LaunchedEffect(currentRange) {
                if (useReflowLayout && !currentRange.isEmpty()) {
                    controller.updateTransform { it.copy(anchorCharOffset = currentRange.first) }
                }
            }

            val pageText = remember(useReflowLayout, fullReflowText, currentRange, cleanCurrentPageNativeText) {
                if (useReflowLayout && fullReflowText.isNotEmpty()) {
                    if (currentRange.first <= currentRange.last && currentRange.last < fullReflowText.length) fullReflowText.substring(currentRange.first, currentRange.last + 1) else ""
                } else cleanCurrentPageNativeText
            }
            val previousReflowText = remember(useReflowLayout, reflow.viewportPageRanges, transform.previousReflowPageIdx, reflow.structuredDoc.annotatedText) {
                if (useReflowLayout && transform.previousReflowPageIdx in reflow.viewportPageRanges.indices) {
                    val prevR = reflow.viewportPageRanges[transform.previousReflowPageIdx]
                    if (!prevR.isEmpty() && prevR.last < reflow.structuredDoc.annotatedText.length) reflow.structuredDoc.annotatedText.subSequence(prevR.first, prevR.last + 1) else null
                } else null
            }
            val pageTableRows = remember(useReflowLayout, reflow.structuredDoc.tableRows, currentRange) {
                if (!useReflowLayout || reflow.structuredDoc.tableRows.isEmpty() || currentRange.isEmpty()) emptyList() else {
                    val pStart = currentRange.first; val pEnd = currentRange.last + 1
                    reflow.structuredDoc.tableRows.mapNotNull { row ->
                        val ovS = maxOf(row.charStart, pStart); val ovE = min(row.charEndExclusive, pEnd)
                        if (ovE > ovS) TableRowLayoutMeta(ovS - pStart, ovE - pStart, row.isHeaderRow, row.separatorOffsets.filter { it in ovS until ovE }.map { it - pStart }) else null
                    }
                }
            }

            if (flags.isHtmlSession && transform.isHtmlBrowserMode && !session.isCopyRestricted) {
                OfflineHtmlViewer(
                    htmlSource = reflow.rawFullText.ifBlank { cleanCurrentPageNativeText },
                    htmlBrowserZoomPercent = transform.htmlBrowserZoomPercent,
                    searchQuery = search.query,
                    isSearchVisible = search.isVisible,
                    controller = htmlController,
                    blockedExternalUrlPrompt = frame.blockedExternalUrlPrompt,
                    onBlockedUrlChanged = { url -> controller.updateFrame { it.copy(blockedExternalUrlPrompt = url) } },
                    onOpenInJsSandbox = ::openInHtmlJsSandbox,
                    modifier = Modifier.fillMaxSize()
                )
            } else if (useReflowLayout && pageText.isNotBlank()) {
                ReflowDocumentViewport(
                    session = session, structuredDoc = reflow.structuredDoc, currentRange = currentRange, pageText = pageText,
                    previousReflowText = previousReflowText, pageTableRows = pageTableRows, reflowTextStyle = reflowTextStyle,
                    normalReflowTextColor = normalReflowTextColor, currentPage = transform.currentPage, totalPages = transform.totalPages,
                    pageTransitionProgress = pageTransitionProgress.value, pageTransitionDirection = transform.pageTransitionDirection,
                    activeBitmap = frame.activeBitmap, renderVersion = frame.renderVersion,
                    activeReflowIllustrationIndex = activeReflowIllustrationIndex, activeReflowIllustrationIndices = activeReflowIllustrationIndices,
                    selectedReflowIllustrationPos = selectedReflowIllustrationPos, onSelectIllustrationPos = { selectedReflowIllustrationPos = it },
                    activeSearchHighlightPage = search.highlightPage, activeSearchHighlightStart = search.highlightStart,
                    activeSearchHighlightEnd = search.highlightEnd, searchHighlightAlpha = searchHighlightAlpha.value,
                    textLayoutResult = selection.textLayoutResult,
                    onTextLayout = { res -> controller.updateSelection { it.copy(textLayoutResult = res) } },
                    textSelStart = selection.textSelStart, textSelEnd = selection.textSelEnd,
                    onUpdateTextSelection = { s, e -> controller.updateSelection { it.copy(textSelStart = s, textSelEnd = e) } },
                    onUpdateDragPoint = { active, last ->
                        controller.updateSelection { it.copy(activeDragPoint = active, lastDragPoint = last ?: it.lastDragPoint) }
                    },
                    fontScaleMultiplier = transform.fontScaleMultiplier,
                    onUpdateFontScale = { fs -> controller.updateTransform { it.copy(fontScaleMultiplier = fs) } },
                    lastTapTimeMs = selection.lastTapTimeMs, lastTapPosition = selection.lastTapPosition,
                    onUpdateLastTap = { ms, pos -> controller.updateSelection { it.copy(lastTapTimeMs = ms, lastTapPosition = pos) } },
                    isSearchDropdownExpanded = search.isDropdownExpanded,
                    onDismissSearchDropdown = { controller.updateSearch { it.copy(isDropdownExpanded = false) } },
                    onCopySelection = ::copyActiveSelection, onNavigateToPage = ::navigateToPageSmoothly,
                    selectionMenu = selectionMenu, rootOffset = { viewportRootOffset.value }, onFindInDocument = ::findInDocument,
                    paddingHorizPx = paddingHorizPx, paddingVertPx = paddingVertPx,
                    preferredLanguageCode = currentLang.code, ocrDispatcher = OCR_BACKGROUND_DISPATCHER
                )
            } else {
                val gestureContext = remember(session, flags, controller) {
                    BitmapGestureContext(
                        session = session,
                        flags = flags,
                        controller = controller,
                        coroutineScope = coroutineScope,
                        ocrDispatcher = OCR_BACKGROUND_DISPATCHER,
                        ocrCache = ocrCache,
                        haptic = haptic,
                        selectionMenu = selectionMenu,
                        rootOffset = { viewportRootOffset.value },
                        focusManager = focusManager,
                        flingAnimatable = flingAnimatable,
                        isDarkTheme = { palette.isDark },
                        activeLangCode = { currentLang.code },
                        activeLangOrdinal = { currentLang.ordinal },
                        rawNativePageText = { rawCurrentPageNativeTextWithoutNotes },
                        onCopySelection = { copyActiveSelection("") },
                        onFindInDocument = ::findInDocument,
                        onTextRecognized = { count -> supportSettings?.onLongTextRecognized(count) },
                        onNavigateToPage = ::navigateToPageSmoothly,
                        spreadsheetFilterRange = { sheetFilterState?.headerCellRange() },
                        onSpreadsheetFilterHeaderTap = ::openSpreadsheetFilterColumn
                    )
                }
                if (useDirectZeroCopy3d && direct3dScene != null) {
                    Mesh3dSurfaceViewport(
                        scene = direct3dScene!!,
                        gestureContext = gestureContext,
                        controller = controller,
                        activeLang = currentLang,
                        onHardwareUnavailable = { direct3dUnavailable = true },
                        modifier = Modifier.fillMaxSize()
                    )
                } else {
                    BitmapTileCanvasViewport(
                        flags = flags,
                        gestureContext = gestureContext,
                        controller = controller,
                        tileCache = tileCache,
                        pageTransitionProgress = pageTransitionProgress.value,
                        searchHighlightAlpha = searchHighlightAlpha.value
                    )
                }
            }

            FloatingTextSelectionBar(
                visible = !session.isCopyRestricted && hasAnyActiveSelection && !flags.isSpreadsheet && !selectionMenu.isShown,
                onCopy = { copyActiveSelection(pageText) },
                onSelectAll = {
                    if (useReflowLayout && pageText.isNotEmpty()) {
                        controller.updateSelection { it.copy(textSelStart = 0, textSelEnd = pageText.length - 1) }
                    } else if (controller.selection.ocrChars.isNotEmpty()) {
                        controller.updateSelection { it.copy(selStartChar = 0, selEndChar = it.ocrChars.lastIndex) }
                    }
                },
                onClear = ::clearAllSelections,
                modifier = Modifier.align(Alignment.TopCenter)
            )

            copyAllProgress?.let { (page, total) ->
                CopyAllTextProgressPill(
                    label = strings.collectingTextProgress(page, total),
                    onStop = { copyAllJob?.cancel() },
                    modifier = Modifier.align(Alignment.BottomCenter)
                )
            }

            TextRecognitionIndicator(
                visible = selection.isRecognizingText && !useReflowLayout && !flags.is3D &&
                    !(flags.isHtmlSession && transform.isHtmlBrowserMode),
                modifier = Modifier.align(Alignment.BottomCenter)
            )

            PresentationFloatingSearchBar(
                visible = flags.isPresentation && search.isVisible,
                searchQuery = search.query,
                onQueryChange = { q ->
                    controller.updateSearch { s ->
                        s.copy(query = q, hasExecuted = if (q.trim() != s.lastExecutedQuery) false else s.hasExecuted)
                    }
                },
                hasExecutedSearch = search.hasExecuted, resultCount = search.results.size, isDropdownExpanded = search.isDropdownExpanded,
                onToggleDropdown = { controller.updateSearch { it.copy(isDropdownExpanded = !it.isDropdownExpanded) } },
                onTriggerSearch = ::triggerDocumentSearch, focusRequester = searchFocusRequester,
                modifier = Modifier.align(Alignment.TopCenter)
            )

            if (search.isVisible && search.isDropdownExpanded && (search.isSearching || search.hasExecuted)) {
                ViewerSearchResultsDropdown(
                    isPresentation = flags.isPresentation, isSearchingInProgress = search.isSearching,
                    searchResults = search.results, selectedMatchIndex = search.selectedMatchIndex, listState = searchDropdownListState,
                    onSelectResult = { idx, item ->
                        selectViewerSearchResult(
                            idx = idx,
                            item = item,
                            session = session,
                            flags = flags,
                            controller = controller,
                            htmlController = htmlController,
                            focusManager = focusManager,
                            coroutineScope = coroutineScope,
                            useReflowLayout = useReflowLayout,
                            onNavigateToPageSmoothly = ::navigateToPageSmoothly
                        )
                    },
                    modifier = Modifier.align(Alignment.TopCenter)
                )
            }

            frame.sessionError?.let { errText ->
                ViewerSessionErrorOverlay(
                    errText = errText, currentLang = currentLang, isCopyRestricted = session.isCopyRestricted,
                    onOpenHexFallbackRequest = onOpenHexFallbackRequest,
                    onDismiss = { controller.updateFrame { it.copy(sessionError = null) } },
                    modifier = Modifier.align(Alignment.Center)
                )
            }

            if (flags.isPresentation) {
                PresentationFloatingControlRail(
                    currentPage = transform.currentPage, totalPages = transform.totalPages, scale = transform.scale, isSearchVisible = search.isVisible,
                    hasSpeakerNotes = currentSlideSpeakerNotes.isNotEmpty(), activeSlideTotalAnimSteps = slide.totalAnimSteps,
                    currentSlideAnimStep = slide.currentAnimStep, onOpenSettingsRequest = onOpenSettingsRequest, onOpenFileRequest = onOpenFileRequest,
                    onNavigateBack = onNavigateBack,
                    onToggleSearch = {
                        val nextVis = !controller.search.isVisible
                        if (!nextVis) {
                            focusManager.clearFocus()
                            controller.updateSearch { it.copy(isVisible = false, isDropdownExpanded = false) }
                            clearActiveSearchHighlight()
                        } else {
                            controller.updateSearch { it.copy(isVisible = true, isDropdownExpanded = it.hasExecuted && it.results.isNotEmpty()) }
                        }
                    },
                    onOpenSpeakerNotes = { controller.updateSlide { it.copy(showSpeakerNotesDialog = true) } },
                    onAdvanceAnimStep = { controller.updateSlide { it.copy(currentAnimStep = (it.currentAnimStep + 1) % (it.totalAnimSteps + 1)) } },
                    onPrevSlideOrStep = {
                        if (controller.slide.currentAnimStep > 1) controller.updateSlide { it.copy(currentAnimStep = it.currentAnimStep - 1) }
                        else if (controller.transform.currentPage > 0) navigateToPageSmoothly(controller.transform.currentPage - 1)
                    },
                    onNextSlideOrStep = {
                        val sl = controller.slide
                        if (sl.currentAnimStep in 1 until sl.totalAnimSteps) controller.updateSlide { it.copy(currentAnimStep = it.currentAnimStep + 1) }
                        else if (controller.transform.currentPage < controller.transform.totalPages - 1) navigateToPageSmoothly(controller.transform.currentPage + 1)
                    },
                    onZoomDelta = { d -> applyViewerZoomStep(controller, flags, d) },
                    onResetZoom = {
                        controller.updateTransform { it.copy(scale = 1f, offset = Offset.Zero) }
                        tileCache.activeTileZoomPermille = 0
                    },
                    modifier = Modifier.align(Alignment.CenterEnd)
                )
            }
        }

        SpreadsheetDockedCopyBar(
            visible = !session.isCopyRestricted && flags.isSpreadsheet && hasAnyActiveSelection,
            sheetSelStartRow = selection.sheetSelStartRow, sheetSelStartCol = selection.sheetSelStartCol,
            sheetSelEndRow = selection.sheetSelEndRow, sheetSelEndCol = selection.sheetSelEndCol,
            onCopy = { copyActiveSelection("") }, onClear = ::clearAllSelections
        )

        if (flags.isSpreadsheet && frame.sheetNames.size > 1) {
            SpreadsheetSheetTabsRow(frame.sheetNames, transform.activeSheetIndex) { index ->
                clearActiveSearchHighlight()
                clearAllSelections()
                activeSheetFilterColumn = null
                controller.updateFrame { it.copy(sessionError = null) }
                coroutineScope.launch(Dispatchers.IO) {
                    try { session.setActiveSheetIndex(index) } catch (_: Exception) {}
                    val refreshedFilter = try { parseSheetFilterStateJson(session.getSheetFilterStateJson()) } catch (_: Exception) { null }
                    withContext(Dispatchers.Main) {
                        sheetFilterState = refreshedFilter
                        controller.updateTransform { it.copy(activeSheetIndex = index, offset = Offset.Zero) }
                        controller.updateFrame { it.copy(stateChangeTrigger = it.stateChangeTrigger + 1) }
                    }
                }
            }
        }

        if (!flags.isPresentation) {
            ViewerBottomControlBar(
                sessionKey = session, is3D = flags.is3D, isHtmlSession = flags.isHtmlSession && !session.isCopyRestricted, isHtmlBrowserMode = transform.isHtmlBrowserMode,
                currentPage = transform.currentPage, totalPages = transform.totalPages, isDraggingSlider = transform.isDraggingSlider,
                zoomPercentDisplay = when {
                    flags.isHtmlSession && transform.isHtmlBrowserMode -> transform.htmlBrowserZoomPercent
                    useReflowLayout -> (transform.fontScaleMultiplier * 100).roundToInt()
                    else -> (transform.scale * 100).roundToInt()
                },
                onSliderPageJump = { targetPage, dragging ->
                    controller.updateTransform { tr ->
                        if (targetPage != tr.currentPage || !dragging) {
                            tileCache.clear()
                            tr.copy(isDraggingSlider = dragging, currentPage = targetPage, offset = Offset.Zero)
                        } else {
                            tr.copy(isDraggingSlider = dragging)
                        }
                    }
                },
                onPrevPage = { if (controller.transform.currentPage > 0) navigateToPageSmoothly(controller.transform.currentPage - 1) },
                onNextPage = { if (controller.transform.currentPage < controller.transform.totalPages - 1) navigateToPageSmoothly(controller.transform.currentPage + 1) },
                onToggleHtmlBrowserMode = {
                    hasManualHtmlModeToggle = true
                    clearAllSelections()
                    controller.updateSearch { it.copy(isDropdownExpanded = false) }
                    controller.updateTransform { it.copy(isHtmlBrowserMode = !it.isHtmlBrowserMode) }
                },
                onOpenHtmlJsSandbox = if (flags.isHtmlSession && !session.isCopyRestricted) {
                    ::openInHtmlJsSandbox
                } else {
                    null
                },
                onZoomIn = {
                    val tr = controller.transform
                    if (flags.isHtmlSession && tr.isHtmlBrowserMode && !session.isCopyRestricted) {
                        controller.updateTransform { it.copy(htmlBrowserZoomPercent = (it.htmlBrowserZoomPercent + 15).coerceAtMost(300)) }
                    } else if (useReflowLayout) {
                        controller.updateTransform { it.copy(fontScaleMultiplier = (it.fontScaleMultiplier + 0.15f).coerceAtMost(3.5f)) }
                    } else {
                        applyViewerZoomStep(controller, flags, 0.25f)
                    }
                },
                onZoomOut = {
                    val tr = controller.transform
                    if (flags.isHtmlSession && tr.isHtmlBrowserMode && !session.isCopyRestricted) {
                        controller.updateTransform { it.copy(htmlBrowserZoomPercent = (it.htmlBrowserZoomPercent - 15).coerceAtLeast(50)) }
                    } else if (useReflowLayout) {
                        controller.updateTransform { it.copy(fontScaleMultiplier = (it.fontScaleMultiplier - 0.15f).coerceAtLeast(0.5f)) }
                    } else {
                        applyViewerZoomStep(controller, flags, -0.25f)
                    }
                },
                onResetZoom = {
                    val tr = controller.transform
                    if (flags.isHtmlSession && tr.isHtmlBrowserMode && !session.isCopyRestricted) {
                        controller.updateTransform { it.copy(htmlBrowserZoomPercent = 100) }
                    } else if (flags.is3D) {
                        controller.reset3dCamera()
                        controller.updateTransform { it.copy(scale = 1f, fontScaleMultiplier = 1f, offset = Offset.Zero) }
                    } else {
                        controller.updateTransform { it.copy(scale = 1f, fontScaleMultiplier = 1f, offset = Offset.Zero) }
                        tileCache.activeTileZoomPermille = 0
                    }
                }
            )
        }
    }
}
