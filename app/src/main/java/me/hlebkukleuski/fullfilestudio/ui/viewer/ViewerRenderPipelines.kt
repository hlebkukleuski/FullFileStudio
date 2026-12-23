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

import android.graphics.Bitmap
import android.graphics.RectF
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.AnimationVector1D
import androidx.compose.animation.core.AnimationVector2D
import androidx.compose.animation.core.LinearOutSlowInEasing
import androidx.compose.animation.core.tween
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.AnnotatedString
import androidx.core.graphics.createBitmap
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import java.util.Locale
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import me.hlebkukleuski.fullfilestudio.core.engine.DocumentPageFlags
import me.hlebkukleuski.fullfilestudio.core.engine.DocumentSession
import me.hlebkukleuski.fullfilestudio.core.engine.PackedTileKey
import me.hlebkukleuski.fullfilestudio.core.engine.SessionRenderOptions
import me.hlebkukleuski.fullfilestudio.data.settings.AppLanguage
import me.hlebkukleuski.fullfilestudio.ocr.PaddleOcrManager
import me.hlebkukleuski.fullfilestudio.ocr.hasNativeBoundsMarkers
import me.hlebkukleuski.fullfilestudio.ui.reader.PersistedViewerState
import me.hlebkukleuski.fullfilestudio.ui.reader.ProxyDocumentSession

internal fun renderSessionTileTyped(
    session: DocumentSession,
    options: SessionRenderOptions,
    key: PackedTileKey,
    bitmap: Bitmap
) {
    session.configureRenderOptions(options)
    if (session is ProxyDocumentSession) {
        session.renderTile(key, bitmap)
    } else {
        val legacyMask = DocumentPageFlags.encodeLegacyPageMask(key.pageIndex, options)
        session.renderTile(legacyMask, key.tileX, key.tileY, key.zoomPermille, bitmap)
    }
}

internal fun renderSessionRegionTileTyped(
    session: DocumentSession,
    options: SessionRenderOptions,
    key: PackedTileKey,
    referenceWidth: Int,
    referenceHeight: Int,
    bitmap: Bitmap
) {
    session.configureRenderOptions(options)
    session.renderRegionTile(
        pageIndex = key.pageIndex,
        tileCenterX = key.tileX,
        tileCenterY = key.tileY,
        referenceWidth = referenceWidth,
        referenceHeight = referenceHeight,
        zoomPermille = key.zoomPermille,
        tileBitmap = bitmap
    )
}

/**
 * Persists [PersistedViewerState] strictly when viewport motion settles (`!isGestureActive`,
 * `!isDraggingSlider`, `!flingAnimatable.isRunning`, `!orbit3d.animPlaying` + `350ms` idle debounce)
 * and flushes once on `Lifecycle.Event.ON_STOP` / `onDispose` — guaranteeing **zero**
 * `SavedStateHandle` writes during 60/90/120 Hz pan, zoom, fling, or 3D orbit gestures while
 * preserving exact state across rotation and OS process death.
 */
@Composable
internal fun ObserveSettledViewerStatePersistence(
    controller: ViewerCanvasController,
    flingAnimatable: Animatable<Offset, AnimationVector2D>,
    onSyncViewerState: (PersistedViewerState) -> Unit
) {
    val latestSyncCallback by rememberUpdatedState(onSyncViewerState)
    val lifecycleOwner = LocalLifecycleOwner.current

    LaunchedEffect(controller, flingAnimatable) {
        snapshotFlow {
            val tr = controller.transform
            val orb = controller.orbit3d
            val inMotion = tr.isGestureActive || tr.isDraggingSlider || flingAnimatable.isRunning || orb.animPlaying
            inMotion to controller.toPersistedViewerState()
        }
            .distinctUntilChanged()
            .conflate()
            .collect { (inMotion, candidateState) ->
                if (inMotion) return@collect
                delay(350L)
                val trNow = controller.transform
                val orbNow = controller.orbit3d
                if (!trNow.isGestureActive && !trNow.isDraggingSlider && !flingAnimatable.isRunning && !orbNow.animPlaying) {
                    latestSyncCallback(candidateState)
                }
            }
    }

    DisposableEffect(lifecycleOwner, controller) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_STOP) {
                latestSyncCallback(controller.toPersistedViewerState())
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose {
            lifecycleOwner.lifecycle.removeObserver(observer)
            latestSyncCallback(controller.toPersistedViewerState())
        }
    }
}

@Composable
internal fun ViewerMetadataAndAnimationEffects(
    session: DocumentSession,
    flags: ViewerSessionFlags,
    controller: ViewerCanvasController,
    tileCache: ViewerTileGridCache,
    useReflowLayout: Boolean,
    normalReflowTextColor: Color,
    accentHeadingColor: Color
) {
    val transform = controller.transform
    val frame = controller.frame
    val reflow = controller.reflow
    val orbit3d = controller.orbit3d

    LaunchedEffect(session, orbit3d.animPlaying, orbit3d.animDuration) {
        if (!orbit3d.animPlaying || orbit3d.animDuration <= 0f) return@LaunchedEffect
        var last = 0L
        while (isActive) {
            withFrameNanos { now ->
                if (last != 0L) {
                    val dur = controller.orbit3d.animDuration
                    if (dur > 0f) {
                        val next = controller.orbit3d.animTime.coerceAtLeast(0f) + (now - last) / 1_000_000_000f
                        val wrapped = if (next > dur) next % dur else next
                        controller.updateOrbit3d { it.copy(animTime = wrapped) }
                    }
                }
                last = now
            }
        }
    }

    DisposableEffect(session) {
        if (session is ProxyDocumentSession) {
            session.setSessionStateListener {
                controller.updateFrame { it.copy(stateChangeTrigger = it.stateChangeTrigger + 1) }
            }
        }
        onDispose {
            controller.cancelSearchJob()
            if (session is ProxyDocumentSession) session.setSessionStateListener(null)
            tileCache.clear()
            controller.updateFrame { it.copy(activeBitmap = null, previousPageBitmap = null) }
        }
    }

    LaunchedEffect(
        reflow.rawFullText,
        transform.fontScaleMultiplier,
        transform.isHtmlBrowserMode,
        flags.isHtmlSession,
        normalReflowTextColor,
        accentHeadingColor
    ) {
        val parsed = if (reflow.rawFullText.isEmpty() || (flags.isHtmlSession && transform.isHtmlBrowserMode)) {
            StructuredReflowDocument(AnnotatedString(""), "", emptyList(), emptyList())
        } else {
            withContext(Dispatchers.Default) {
                parseStructuredReflowDocument(
                    rawFullText = reflow.rawFullText,
                    baseFontSizeSp = BASE_REFLOW_FONT_SIZE_SP * transform.fontScaleMultiplier,
                    normalTextColor = normalReflowTextColor,
                    accentHeadingColor = accentHeadingColor,
                    isHtmlSource = flags.isHtmlSession
                )
            }
        }
        controller.updateReflow { it.copy(structuredDoc = parsed) }
    }

    LaunchedEffect(session, flags.isTextReflowCandidate, flags.isSpreadsheet, frame.stateChangeTrigger) {
        withContext(Dispatchers.IO) {
            val err = session.getLastError()
            val w = try { session.getDocumentWidth() } catch (_: Exception) { 0f }
            val h = try { session.getDocumentHeight() } catch (_: Exception) { 0f }
            val pCount = try { session.pageCount.coerceAtLeast(1) } catch (_: Exception) { 1 }
            val loadedSheets = if (flags.isSpreadsheet) try { session.getSheetNames() } catch (_: Exception) { emptyList() } else emptyList()
            val loadedSheetIdx = if (flags.isSpreadsheet) try { session.getActiveSheetIndex() } catch (_: Exception) { 0 } else 0
            val loadedColWidths = if (flags.isSpreadsheet) try { session.getColumnWidths().takeIf { it.isNotEmpty() } } catch (_: Exception) { null } else null
            val loadedRowHeights = if (flags.isSpreadsheet) try { session.getRowHeights().takeIf { it.isNotEmpty() } } catch (_: Exception) { null } else null
            val curRawReflow = controller.reflow.rawFullText
            val loadedReflow = if (flags.isTextReflowCandidate && curRawReflow.isEmpty()) {
                try { session.getPageText(-1) } catch (_: Throwable) { "" }
            } else {
                curRawReflow
            }
            val isHexDetected = loadedReflow.startsWith("HEX INSPECTOR |")

            withContext(Dispatchers.Main) {
                controller.updateFrame { fr ->
                    fr.copy(
                        sessionError = err,
                        cachedDocWidth = w,
                        cachedDocHeight = h,
                        isDetectedHexContent = fr.isDetectedHexContent || isHexDetected,
                        sheetNames = if (flags.isSpreadsheet) loadedSheets else fr.sheetNames,
                        cachedColWidthsPx = if (flags.isSpreadsheet) loadedColWidths else fr.cachedColWidthsPx,
                        cachedRowHeightsPx = if (flags.isSpreadsheet) loadedRowHeights else fr.cachedRowHeightsPx,
                        isInitialMetaLoaded = true
                    )
                }
                val loadedHasText = if (flags.isHtmlSession) {
                    loadedReflow.isNotBlank()
                } else {
                    loadedReflow.replace(REFLOW_IMAGE_MARKER_REGEX, "").isNotBlank()
                }
                if (flags.isTextReflowCandidate && controller.reflow.rawFullText.isEmpty() && !isHexDetected) {
                    controller.updateReflow { it.copy(rawFullText = loadedReflow) }
                }
                controller.updateTransform { tr ->
                    val nextTotal = if (!flags.isTextReflowCandidate || !loadedHasText || isHexDetected) pCount else tr.totalPages
                    val nextPage = if (!flags.isTextReflowCandidate || !loadedHasText || isHexDetected) {
                        if (tr.currentPage >= pCount) (pCount - 1).coerceAtLeast(0) else tr.currentPage
                    } else {
                        tr.currentPage
                    }
                    tr.copy(
                        totalPages = nextTotal,
                        currentPage = nextPage,
                        activeSheetIndex = if (flags.isSpreadsheet) loadedSheetIdx else tr.activeSheetIndex
                    )
                }
            }
        }
    }

    LaunchedEffect(session, transform.currentPage, useReflowLayout, transform.isDraggingSlider) {
        if (!useReflowLayout && !flags.is3D && !flags.isSpreadsheet) {
            if (transform.isDraggingSlider) delay(180L)
            val targetPage = transform.currentPage
            val text = withContext(Dispatchers.IO) { try { session.getPageText(targetPage) } catch (_: Throwable) { "" } }
            if (controller.transform.currentPage == targetPage) {
                controller.updateReflow { it.copy(currentPageNativeText = text) }
                if (text.startsWith("HEX INSPECTOR |")) {
                    controller.updateFrame { it.copy(isDetectedHexContent = true) }
                }
            }
        }
    }

    LaunchedEffect(flags.isPresentation, reflow.currentPageNativeText) {
        if (flags.isPresentation) {
            val metaMatch = SLIDE_META_TAG_REGEX.find(reflow.currentPageNativeText)
            if (metaMatch != null) {
                controller.updateSlide {
                    it.copy(
                        transitionType = metaMatch.groupValues[1].lowercase(Locale.ROOT),
                        transitionDurationMs = (metaMatch.groupValues[2].toIntOrNull() ?: 280).coerceIn(140, 900),
                        totalAnimSteps = (metaMatch.groupValues[3].toIntOrNull() ?: 0).coerceIn(0, 15)
                    )
                }
            } else {
                controller.updateSlide {
                    it.copy(transitionType = "push", transitionDurationMs = 260, totalAnimSteps = 0)
                }
            }
        }
    }
}

@Composable
internal fun ViewerTileAndRegionRenderEffects(
    session: DocumentSession,
    flags: ViewerSessionFlags,
    controller: ViewerCanvasController,
    tileCache: ViewerTileGridCache,
    shouldRunTileRenderer: Boolean,
    useReflowLayout: Boolean,
    activeReflowIllustrationIndex: Int,
    isDarkTheme: Boolean,
    activeLang: AppLanguage,
    errorRenderFallbackMessage: String
) {
    val frame = controller.frame
    val slide = controller.slide
    val latestDarkTheme by rememberUpdatedState(isDarkTheme)
    val latestLang by rememberUpdatedState(activeLang)
    val latestFallbackError by rememberUpdatedState(errorRenderFallbackMessage)

    /* Overview & bounded-table/3D viewport double-buffered renderer */
    LaunchedEffect(session, frame.isInitialMetaLoaded, shouldRunTileRenderer) {
        if (!frame.isInitialMetaLoaded || !shouldRunTileRenderer) return@LaunchedEffect
        var bmpW = frame.activeBufferWidth.coerceIn(256, 2560)
        var bmpH = frame.activeBufferHeight.coerceIn(256, 2560)
        var doubleBuffers = try {
            arrayOf(createBitmap(bmpW, bmpH), createBitmap(bmpW, bmpH))
        } catch (_: Throwable) {
            return@LaunchedEffect
        }
        val retiredBuffers = ArrayList<android.graphics.Bitmap>(2)
        var bufferIndex = 0

        try {
        snapshotFlow {
            val tr = controller.transform
            val fr = controller.frame
            val orb = controller.orbit3d
            val sl = controller.slide
            val isLight = !latestDarkTheme
            val langOrd = latestLang.ordinal
            val slideStep = if (flags.isPresentation && sl.totalAnimSteps > 0) {
                sl.currentAnimStep.coerceIn(0, 15)
            } else {
                0
            }
            when {
                flags.is3D -> TileRenderRequest(
                    page = 0,
                    tileX = 0,
                    tileY = 0,
                    zoomPermille = (tr.scale * 1000f).toInt().coerceIn(100, 40_000),
                    is3D = true,
                    isLightTheme = isLight,
                    localeOrdinal = langOrd,
                    yawDeg = orb.yaw,
                    pitchDeg = orb.pitch,
                    panX = orb.panX,
                    panY = orb.panY,
                    isOrtho2d = orb.is2dMode,
                    modelColorOverride = orb.modelColorOverride,
                    stateTrigger = fr.stateChangeTrigger,
                    bufferWidth = fr.activeBufferWidth.coerceIn(256, 2560),
                    bufferHeight = fr.activeBufferHeight.coerceIn(256, 2560),
                    animTimeMs = if (orb.animTime < 0f) -1 else (orb.animTime * 1000f).toInt(),
                    animClip = orb.animClip
                )
                useReflowLayout && activeReflowIllustrationIndex >= 0 -> TileRenderRequest(
                    page = activeReflowIllustrationIndex,
                    tileX = 0,
                    tileY = 0,
                    zoomPermille = 1000,
                    is3D = false,
                    isLightTheme = isLight,
                    localeOrdinal = langOrd,
                    illustrationOnlyIndex = activeReflowIllustrationIndex,
                    stateTrigger = fr.stateChangeTrigger,
                    bufferWidth = fr.activeBufferWidth.coerceIn(256, 2560),
                    bufferHeight = fr.activeBufferHeight.coerceIn(256, 2560)
                )
                !flags.isTableBoundedLayout -> TileRenderRequest(
                    page = tr.currentPage.coerceIn(0, 0xFFFFF),
                    tileX = 0,
                    tileY = 0,
                    zoomPermille = 1000,
                    is3D = false,
                    isLightTheme = isLight,
                    localeOrdinal = langOrd,
                    slideAnimationStep = slideStep,
                    stateTrigger = fr.stateChangeTrigger,
                    bufferWidth = fr.activeBufferWidth.coerceIn(256, 2560),
                    bufferHeight = fr.activeBufferHeight.coerceIn(256, 2560)
                )
                else -> TileRenderRequest(
                    page = tr.currentPage.coerceIn(0, 0xFFFFF),
                    tileX = (-tr.offset.x).toInt(),
                    tileY = (-tr.offset.y).toInt(),
                    zoomPermille = (tr.scale * 1000f).toInt().coerceIn(500, if (flags.isSpreadsheet) 4_000 else 8_000),
                    is3D = false,
                    isLightTheme = isLight,
                    localeOrdinal = langOrd,
                    stateTrigger = fr.stateChangeTrigger,
                    bufferWidth = fr.activeBufferWidth.coerceIn(256, 2560),
                    bufferHeight = fr.activeBufferHeight.coerceIn(256, 2560)
                )
            }
        }.conflate().collect { firstReq ->
            var req = firstReq
            val wantW = controller.frame.activeBufferWidth.coerceIn(256, 2560)
            val wantH = controller.frame.activeBufferHeight.coerceIn(256, 2560)
            if (wantW != bmpW || wantH != bmpH) {
                /* Viewport is animating (docked bars, keyboard, rotation): keep showing the
                   current bitmap (stretched by the canvas) and reallocate once it settles. */
                var settledW = wantW
                var settledH = wantH
                while (true) {
                    delay(RESIZE_SETTLE_MS)
                    val nw = controller.frame.activeBufferWidth.coerceIn(256, 2560)
                    val nh = controller.frame.activeBufferHeight.coerceIn(256, 2560)
                    if (nw == settledW && nh == settledH) break
                    settledW = nw
                    settledH = nh
                }
                if (settledW != bmpW || settledH != bmpH) {
                    val fresh = try {
                        arrayOf(createBitmap(settledW, settledH), createBitmap(settledW, settledH))
                    } catch (_: Throwable) {
                        null
                    }
                    if (fresh != null) {
                        retiredBuffers.addAll(doubleBuffers)
                        doubleBuffers = fresh
                        bufferIndex = 0
                        bmpW = settledW
                        bmpH = settledH
                    }
                }
                req = req.copy(bufferWidth = bmpW, bufferHeight = bmpH)
            }
            val backBmp = doubleBuffers[bufferIndex]
            bufferIndex = 1 - bufferIndex

            withContext(Dispatchers.Default) {
                try {
                    if (!flags.is3D && !flags.isTableBoundedLayout) {
                        backBmp.eraseColor(android.graphics.Color.TRANSPARENT)
                    } else {
                        backBmp.eraseColor(if (!req.isLightTheme) android.graphics.Color.rgb(0x10, 0x10, 0x14) else android.graphics.Color.rgb(0xE9, 0xEC, 0xF2))
                    }
                    if (req.is3D) {
                        session.setAnimationClip(req.animClip)
                        session.setAnimationTime(if (req.animTimeMs < 0) -1f else req.animTimeMs / 1000f)
                        session.render3dViewport(
                            yawDeg = req.yawDeg,
                            pitchDeg = req.pitchDeg,
                            zoomPermille = req.zoomPermille,
                            isLightTheme = req.isLightTheme,
                            localeOrdinal = req.localeOrdinal,
                            bitmap = backBmp,
                            panX = req.panX,
                            panY = req.panY,
                            isOrtho2d = req.isOrtho2d,
                            modelColorOverride = req.modelColorOverride
                        )
                    } else {
                        val opts = SessionRenderOptions(
                            isLightTheme = req.isLightTheme,
                            localeOrdinal = req.localeOrdinal,
                            slideAnimationStep = req.slideAnimationStep,
                            illustrationOnlyIndex = req.illustrationOnlyIndex
                        )
                        val key = PackedTileKey.create(req.page, req.tileX, req.tileY, req.zoomPermille)
                        renderSessionTileTyped(session, opts, key, backBmp)
                    }
                    val latestErr = session.getLastError()
                    val animDur = if (req.is3D) session.getAnimationDuration() else 0f
                    val clipList = if (req.is3D) session.getAnimationClips() else emptyList()
                    val w = session.getDocumentWidth()
                    val h = session.getDocumentHeight()
                    val cw = if (flags.isSpreadsheet) try { session.getColumnWidths() } catch (_: Exception) { null } else null
                    val rh = if (flags.isSpreadsheet) try { session.getRowHeights() } catch (_: Exception) { null } else null
                    val pCount = session.pageCount.coerceAtLeast(1)

                    withContext(Dispatchers.Main) {
                        if (req.is3D) {
                            controller.updateOrbit3d { orb ->
                                orb.copy(
                                    animClips = clipList,
                                    animDuration = animDur,
                                    animPlaying = if (animDur <= 0f) false else orb.animPlaying,
                                    animTime = if (animDur <= 0f) -1f else orb.animTime
                                )
                            }
                        }
                        controller.updateFrame { fr ->
                            fr.copy(
                                activeBitmap = backBmp,
                                renderedPage = req.page,
                                renderedTileX = req.tileX,
                                renderedTileY = req.tileY,
                                renderedZoomPermille = req.zoomPermille,
                                sessionError = latestErr,
                                cachedDocWidth = if (w > 0f) w else fr.cachedDocWidth,
                                cachedDocHeight = if (h > 0f) h else fr.cachedDocHeight,
                                cachedColWidthsPx = if (flags.isSpreadsheet && cw != null) cw.takeIf { it.isNotEmpty() } else fr.cachedColWidthsPx,
                                cachedRowHeightsPx = if (flags.isSpreadsheet && rh != null) rh.takeIf { it.isNotEmpty() } else fr.cachedRowHeightsPx,
                                renderVersion = fr.renderVersion + 1
                            )
                        }
                        if (retiredBuffers.isNotEmpty() && retiredBuffers.none { it === controller.frame.activeBitmap }) {
                            withFrameNanos { }
                            retiredBuffers.forEach { if (!it.isRecycled) it.recycle() }
                            retiredBuffers.clear()
                        }
                        controller.updateTransform { tr ->
                            val nextOffset = if (flags.isTableBoundedLayout) {
                                clampCanvasOffset(tr.offset, tr.scale, true, flags.isHorizontalLayout, w, h, bmpW.toFloat(), bmpH.toFloat())
                            } else {
                                tr.offset
                            }
                            tr.copy(
                                totalPages = if (!useReflowLayout) pCount else tr.totalPages,
                                offset = nextOffset
                            )
                        }
                    }
                } catch (ce: CancellationException) {
                    throw ce
                } catch (e: Throwable) {
                    withContext(Dispatchers.Main) {
                        controller.updateFrame { it.copy(sessionError = e.localizedMessage ?: latestFallbackError) }
                    }
                }
            }
        }
        } finally {
            val owned = doubleBuffers.toList() + retiredBuffers
            controller.updateFrame { fr ->
                if (owned.any { it === fr.activeBitmap }) fr.copy(activeBitmap = null) else fr
            }
            for (buf in owned) {
                if (!buf.isRecycled) buf.recycle()
            }
        }
    }

    LaunchedEffect(session, isDarkTheme, slide.currentAnimStep, frame.stateChangeTrigger) {
        tileCache.clear()
    }

    LaunchedEffect(session, frame.isInitialMetaLoaded, useReflowLayout, flags.is3D, flags.isTableBoundedLayout) {
        if (!frame.isInitialMetaLoaded || useReflowLayout || flags.is3D || flags.isTableBoundedLayout) return@LaunchedEffect
        snapshotFlow {
            val tr = controller.transform
            val fr = controller.frame
            Triple(
                tr.currentPage,
                Triple(tr.scale, tr.offset, tr.isGestureActive),
                Pair(fr.cachedDocWidth to fr.cachedDocHeight, fr.activeBufferWidth to fr.activeBufferHeight)
            )
        }.conflate().collect { (pageIdx, gestureSnap, dimsSnap) ->
            val (liveScale, liveOffset, gestureActive) = gestureSnap
            val (docW, docH) = dimsSnap.first
            val (bufW, bufH) = dimsSnap.second
            if (liveScale < 1.6f || docW <= 0f || docH <= 0f) {
                if (liveScale < 1.45f && tileCache.activeTileZoomPermille != 0) {
                    tileCache.activeTileZoomPermille = 0
                }
                return@collect
            }
            if (gestureActive) return@collect
            delay(45L)

            val targetZoomPermille = ViewerTileGridCache.computeDiscreteTileZoomPermille(
                liveScale = liveScale,
                docWidth = docW,
                docHeight = docH
            )
            val window = ViewerTileGridCache.computeVisibleWindow(
                tileZoomPermille = targetZoomPermille,
                liveScale = liveScale,
                offset = liveOffset,
                overviewBufW = bufW,
                overviewBufH = bufH,
                docWidth = docW,
                docHeight = docH
            ) ?: return@collect

            val visibleKeys = ViewerTileGridCache.buildVisibleTileKeys(pageIdx, window)
            if (visibleKeys.isEmpty()) return@collect
            tileCache.activeTileZoomPermille = targetZoomPermille

            val sl = controller.slide
            val opts = SessionRenderOptions(
                isLightTheme = !latestDarkTheme,
                localeOrdinal = latestLang.ordinal,
                slideAnimationStep = if (flags.isPresentation && sl.totalAnimSteps > 0) {
                    sl.currentAnimStep.coerceIn(0, 15)
                } else {
                    0
                }
            )
            for (tileKey in visibleKeys) {
                if (tileCache.get(tileKey) != null) continue
                val renderedTile = withContext(Dispatchers.Default) {
                    coroutineContext.ensureActive()
                    val bmp = createBitmap(
                        ViewerTileGridCache.TILE_SIZE_PX,
                        ViewerTileGridCache.TILE_SIZE_PX
                    )
                    try {
                        bmp.eraseColor(android.graphics.Color.TRANSPARENT)
                        renderSessionRegionTileTyped(session, opts, tileKey, bufW, bufH, bmp)
                        coroutineContext.ensureActive()
                        bmp
                    } catch (t: Throwable) {
                        if (!bmp.isRecycled) bmp.recycle()
                        throw t
                    }
                }
                if (controller.transform.currentPage == pageIdx && coroutineContext.isActive) {
                    tileCache.put(tileKey, renderedTile)
                } else {
                    if (!renderedTile.isRecycled) renderedTile.recycle()
                    break
                }
            }
        }
    }
}

@Composable
internal fun ViewerOcrAndHighlightEffects(
    session: DocumentSession,
    flags: ViewerSessionFlags,
    controller: ViewerCanvasController,
    ocrCache: MutableMap<Long, OcrCacheEntry>,
    ocrDispatcher: CoroutineDispatcher,
    isDarkTheme: Boolean,
    activeLang: AppLanguage,
    useReflowLayout: Boolean,
    rawCurrentPageNativeTextWithoutNotes: String,
    cleanCurrentPageNativeText: String,
    pageTransitionProgress: Animatable<Float, AnimationVector1D>,
    searchHighlightAlpha: Animatable<Float, AnimationVector1D>,
    onClearAllSelections: () -> Unit
) {
    val transform = controller.transform
    val frame = controller.frame
    val search = controller.search
    val latestClearSelections by rememberUpdatedState(onClearAllSelections)
    val latestLang by rememberUpdatedState(activeLang)

    LaunchedEffect(transform.currentPage, transform.activeSheetIndex, isDarkTheme, session) {
        latestClearSelections()
        val cacheKey = buildOcrCacheKey(transform.currentPage, transform.activeSheetIndex, isDarkTheme, 1000, 0, 0)
        val cached = ocrCache[cacheKey]
        if (cached != null) {
            controller.updateSelection { it.copy(ocrLines = cached.lines, ocrChars = cached.chars, ocrSourceZoomPermille = 1000) }
        } else {
            controller.updateSelection { it.copy(ocrLines = emptyList(), ocrChars = emptyList(), ocrSourceZoomPermille = 0) }
        }
    }

    LaunchedEffect(
        frame.renderedPage, frame.renderedZoomPermille, frame.renderedTileX, frame.renderedTileY, rawCurrentPageNativeTextWithoutNotes,
        transform.activeSheetIndex, isDarkTheme, useReflowLayout, flags.is3D, flags.isHexSession, flags.isSpreadsheet,
        transform.isDraggingSlider, frame.cachedDocWidth, frame.cachedDocHeight, search.isVisible, search.highlightPage, search.highlightText,
        transform.isHtmlBrowserMode, frame.activeBitmap != null
    ) {
        if (transform.isDraggingSlider || useReflowLayout || flags.is3D || flags.isSpreadsheet) return@LaunchedEffect
        if (flags.isHtmlSession && transform.isHtmlBrowserMode) return@LaunchedEffect
        val bmp = frame.activeBitmap ?: return@LaunchedEffect
        if (bmp.isRecycled) return@LaunchedEffect

        val snapPage = frame.renderedPage
        val snapZoomPermille = frame.renderedZoomPermille
        val snapTileX = frame.renderedTileX
        val snapTileY = frame.renderedTileY
        val key = buildOcrCacheKey(snapPage, transform.activeSheetIndex, isDarkTheme, snapZoomPermille, snapTileX, snapTileY)
        if (session.isCopyRestricted) {
            controller.updateSelection { it.copy(ocrLines = emptyList(), ocrChars = emptyList()) }
            return@LaunchedEffect
        }
        val needsSearchOcr = search.isVisible || (search.highlightPage == snapPage && search.highlightText.isNotEmpty())
        val cached = ocrCache[key]
        if (cached != null) {
            if (controller.selection.selStartChar < 0 || controller.selection.ocrChars.isEmpty()) {
                controller.updateSelection { it.copy(ocrLines = cached.lines, ocrChars = cached.chars, ocrSourceZoomPermille = snapZoomPermille) }
            }
            if (!needsSearchOcr || cached.includesRasterOcr || flags.isHexSession) {
                return@LaunchedEffect
            }
        }

        if (flags.isHexSession) {
            if (cleanCurrentPageNativeText.isNotEmpty()) {
                val (fbLines, fbChars) = buildFallbackCharsFromPageText(
                    cleanCurrentPageNativeText, bmp.width, bmp.height, true, frame.cachedDocWidth, frame.cachedDocHeight, snapZoomPermille, snapTileX, snapTileY
                )
                controller.updateSelection { it.copy(ocrLines = fbLines, ocrChars = fbChars) }
                ocrCache[key] = OcrCacheEntry(fbLines, fbChars, cleanCurrentPageNativeText, includesRasterOcr = false)
            }
            return@LaunchedEffect
        }

        val isFontSpecimenOrGrid = (rawCurrentPageNativeTextWithoutNotes.startsWith("[U+", ignoreCase = true) &&
            rawCurrentPageNativeTextWithoutNotes.contains("]")) ||
            (rawCurrentPageNativeTextWithoutNotes.contains("UnitsPerEm:") &&
                rawCurrentPageNativeTextWithoutNotes.contains("SFNT Tables"))

        /* Fast-path native geometry for instant selection; when Search is active on a page whose cache lacks */
        /* includesRasterOcr, keep selection populated and continue into PaddleOcrManager for hybrid raster stitching. */
        val hasPdfBoxes = hasNativeBoundsMarkers(rawCurrentPageNativeTextWithoutNotes)
        if (cached == null && snapPage == transform.currentPage && cleanCurrentPageNativeText.isNotEmpty() && !isFontSpecimenOrGrid) {
            val sourceText = if (hasPdfBoxes) {
                rawCurrentPageNativeTextWithoutNotes
            } else {
                cleanCurrentPageNativeText
            }
            val (nativeLines, nativeChars) = buildFallbackCharsFromPageText(
                sourceText, bmp.width, bmp.height, false, frame.cachedDocWidth, frame.cachedDocHeight, snapZoomPermille, snapTileX, snapTileY
            )
            if (nativeChars.isNotEmpty()) {
                controller.updateSelection { it.copy(ocrLines = nativeLines, ocrChars = nativeChars, ocrSourceZoomPermille = snapZoomPermille) }
                if (ocrCache.size > 24) ocrCache.clear()
                ocrCache[key] = OcrCacheEntry(nativeLines, nativeChars, cleanCurrentPageNativeText, includesRasterOcr = false)
                if (!needsSearchOcr) {
                    return@LaunchedEffect
                }
            }
        }

        val selectionBeforeOcr = controller.selection
        val isZoomUpgrade = selectionBeforeOcr.ocrChars.isNotEmpty() &&
            selectionBeforeOcr.selStartChar < 0 &&
            selectionBeforeOcr.ocrSourceZoomPermille > 0 &&
            snapZoomPermille * 2 >= selectionBeforeOcr.ocrSourceZoomPermille * 3
        val needsProactiveRasterOcr = cleanCurrentPageNativeText.isBlank() &&
            (selectionBeforeOcr.ocrChars.isEmpty() || isZoomUpgrade)
        if (!needsSearchOcr && !isFontSpecimenOrGrid && !needsProactiveRasterOcr) return@LaunchedEffect

        controller.updateSelection { it.copy(isRecognizingText = true) }
        try {
            while (pageTransitionProgress.isRunning) delay(24L)
            delay(if (search.highlightPage == transform.currentPage && search.highlightText.isNotEmpty()) 30L else 120L)

            val latestFrame = controller.frame
            val latestBmp = latestFrame.activeBitmap ?: return@LaunchedEffect
            if (latestBmp.isRecycled || latestFrame.renderedPage != snapPage) return@LaunchedEffect
            val snapHint = if (snapPage == controller.transform.currentPage) rawCurrentPageNativeTextWithoutNotes else ""
            val snapDocW = latestFrame.cachedDocWidth
            val snapDocH = latestFrame.cachedDocHeight
            val isolatedOcrBmp = try { latestBmp.copy(Bitmap.Config.ARGB_8888, false) } catch (_: Throwable) { null } ?: return@LaunchedEffect

            withContext(ocrDispatcher) {
                try {
                    val ocrPayload = PaddleOcrManager.recognize(
                        isolatedOcrBmp, snapHint, snapZoomPermille, snapTileX, snapTileY, snapDocW, snapDocH, latestLang.code
                    )
                    val snapPageBounds = computeDocumentPageBoundsOnBuffer(
                        isolatedOcrBmp.width.toFloat(), isolatedOcrBmp.height.toFloat(), snapDocW, snapDocH, snapZoomPermille, snapTileX, snapTileY, false
                    )
                    val (lineList, charList) = mapOcrPayloadToUi(ocrPayload, snapPageBounds)
                    val fullOcr = lineList.joinToString(" ") { it.text }
                    withContext(Dispatchers.Main) {
                        if (controller.frame.renderedPage == snapPage) {
                            if (ocrCache.size > 24) ocrCache.clear()
                            ocrCache[key] = OcrCacheEntry(lineList, charList, fullOcr, includesRasterOcr = true)
                            val curSel = controller.selection
                            val hasActiveSelection = curSel.selStartChar >= 0 && curSel.selEndChar >= 0 && curSel.ocrChars.isNotEmpty()
                            if (charList.isNotEmpty() && !hasActiveSelection && (curSel.ocrChars.isEmpty() || !hasPdfBoxes || needsSearchOcr)) {
                                controller.updateSelection { it.copy(ocrLines = lineList, ocrChars = charList, ocrSourceZoomPermille = snapZoomPermille) }
                            }
                        }
                    }
                } catch (ce: kotlinx.coroutines.CancellationException) {
                    throw ce
                } catch (_: Throwable) {
                } finally {
                    if (!isolatedOcrBmp.isRecycled) isolatedOcrBmp.recycle()
                }
            }
        } finally {
            controller.updateSelection { it.copy(isRecognizingText = false) }
        }
    }

    LaunchedEffect(search.highlightTrigger) {
        if (search.highlightTrigger > 0) {
            searchHighlightAlpha.snapTo(1f)
            if (!useReflowLayout) {
                val minVer = search.highlightMinRenderVersion
                withTimeoutOrNull(3.seconds) {
                    snapshotFlow { controller.frame.renderVersion to controller.selection.ocrChars.isNotEmpty() }
                        .first { (ver, hasOcr) -> if (flags.isSpreadsheet) ver >= minVer else ver >= minVer && (hasOcr || flags.isHexSession) }
                }
            }
            delay(12_000L)
            searchHighlightAlpha.animateTo(0f, tween(durationMillis = 2000, easing = LinearOutSlowInEasing))
            controller.clearSearchHighlight()
        }
    }
}

private const val RESIZE_SETTLE_MS = 120L
