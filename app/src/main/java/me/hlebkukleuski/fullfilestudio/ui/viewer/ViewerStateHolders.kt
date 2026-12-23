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
import android.util.LongSparseArray
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.TextLayoutResult
import androidx.core.util.size
import kotlin.math.floor
import kotlinx.coroutines.Job
import me.hlebkukleuski.fullfilestudio.core.engine.PackedTileKey
import me.hlebkukleuski.fullfilestudio.ui.reader.PersistedViewerState

@Immutable
internal data class CanvasTransformSnapshot(
    val scale: Float = 1f,
    val offset: Offset = Offset.Zero,
    val currentPage: Int = 0,
    val totalPages: Int = 1,
    val activeSheetIndex: Int = 0,
    val fontScaleMultiplier: Float = 1f,
    val anchorCharOffset: Int = 0,
    val isHtmlBrowserMode: Boolean = false,
    val htmlBrowserZoomPercent: Int = 100,
    val isDraggingSlider: Boolean = false,
    val isGestureActive: Boolean = false,
    val pageTransitionDirection: Int = 1,
    val previousReflowPageIdx: Int = -1
)

@Immutable
internal data class RenderedFrameSnapshot(
    val activeBitmap: Bitmap? = null,
    val previousPageBitmap: Bitmap? = null,
    val renderedPage: Int = 0,
    val renderedTileX: Int = 0,
    val renderedTileY: Int = 0,
    val renderedZoomPermille: Int = 1000,
    val renderVersion: Int = 0,
    val activeBufferWidth: Int = 1080,
    val activeBufferHeight: Int = 1920,
    val cachedDocWidth: Float = 0f,
    val cachedDocHeight: Float = 0f,
    val cachedColWidthsPx: FloatArray? = null,
    val cachedRowHeightsPx: FloatArray? = null,
    val sheetNames: List<String> = emptyList(),
    val sessionError: String? = null,
    val blockedExternalUrlPrompt: String? = null,
    val isInitialMetaLoaded: Boolean = false,
    val isDetectedHexContent: Boolean = false,
    val stateChangeTrigger: Int = 0
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is RenderedFrameSnapshot) return false
        return activeBitmap === other.activeBitmap &&
            previousPageBitmap === other.previousPageBitmap &&
            renderedPage == other.renderedPage &&
            renderedTileX == other.renderedTileX &&
            renderedTileY == other.renderedTileY &&
            renderedZoomPermille == other.renderedZoomPermille &&
            renderVersion == other.renderVersion &&
            activeBufferWidth == other.activeBufferWidth &&
            activeBufferHeight == other.activeBufferHeight &&
            cachedDocWidth == other.cachedDocWidth &&
            cachedDocHeight == other.cachedDocHeight &&
            cachedColWidthsPx.contentEquals(other.cachedColWidthsPx) &&
            cachedRowHeightsPx.contentEquals(other.cachedRowHeightsPx) &&
            sheetNames == other.sheetNames &&
            sessionError == other.sessionError &&
            blockedExternalUrlPrompt == other.blockedExternalUrlPrompt &&
            isInitialMetaLoaded == other.isInitialMetaLoaded &&
            isDetectedHexContent == other.isDetectedHexContent &&
            stateChangeTrigger == other.stateChangeTrigger
    }

    override fun hashCode(): Int {
        var result = activeBitmap?.hashCode() ?: 0
        result = 31 * result + (previousPageBitmap?.hashCode() ?: 0)
        result = 31 * result + renderedPage
        result = 31 * result + renderedTileX
        result = 31 * result + renderedTileY
        result = 31 * result + renderedZoomPermille
        result = 31 * result + renderVersion
        result = 31 * result + activeBufferWidth
        result = 31 * result + activeBufferHeight
        result = 31 * result + cachedDocWidth.hashCode()
        result = 31 * result + cachedDocHeight.hashCode()
        result = 31 * result + (cachedColWidthsPx?.contentHashCode() ?: 0)
        result = 31 * result + (cachedRowHeightsPx?.contentHashCode() ?: 0)
        result = 31 * result + sheetNames.hashCode()
        result = 31 * result + (sessionError?.hashCode() ?: 0)
        result = 31 * result + (blockedExternalUrlPrompt?.hashCode() ?: 0)
        result = 31 * result + isInitialMetaLoaded.hashCode()
        result = 31 * result + isDetectedHexContent.hashCode()
        result = 31 * result + stateChangeTrigger
        return result
    }
}

@Immutable
internal data class ReflowContentSnapshot(
    val rawFullText: String = "",
    val currentPageNativeText: String = "",
    val viewportPageRanges: List<IntRange> = emptyList(),
    val structuredDoc: StructuredReflowDocument = StructuredReflowDocument(
        AnnotatedString(""),
        "",
        emptyList(),
        emptyList()
    )
)

@Immutable
internal data class DocumentSearchSnapshot(
    val isVisible: Boolean = false,
    val query: String = "",
    val lastExecutedQuery: String = "",
    val results: List<SearchMatchItem> = emptyList(),
    val isDropdownExpanded: Boolean = false,
    val isSearching: Boolean = false,
    val hasExecuted: Boolean = false,
    val selectedMatchIndex: Int = -1,
    val highlightPage: Int = -1,
    val highlightStart: Int = -1,
    val highlightEnd: Int = -1,
    val highlightOccurrence: Int = 0,
    val highlightText: String = "",
    val highlightSheet: Int = -1,
    val highlightRow: Int = -1,
    val highlightCol: Int = -1,
    val highlightMinRenderVersion: Int = 0,
    val highlightTrigger: Int = 0
)

@Immutable
internal data class SelectionOverlaySnapshot(
    val selStartChar: Int = -1,
    val selEndChar: Int = -1,
    val sheetSelStartRow: Int = -1,
    val sheetSelStartCol: Int = -1,
    val sheetSelEndRow: Int = -1,
    val sheetSelEndCol: Int = -1,
    val activeDragPoint: Offset? = null,
    val lastDragPoint: Offset = Offset.Zero,
    val textLayoutResult: TextLayoutResult? = null,
    val textSelStart: Int = -1,
    val textSelEnd: Int = -1,
    val lastTapTimeMs: Long = 0L,
    val lastTapPosition: Offset = Offset.Zero,
    val ocrLines: List<RecognizedLineUi> = emptyList(),
    val ocrChars: List<RecognizedCharUi> = emptyList(),
    val ocrSourceZoomPermille: Int = 0,
    val isRecognizingText: Boolean = false
) {
    val hasActiveTextSelection: Boolean
        get() = selStartChar >= 0 || sheetSelStartRow >= 0 || textSelStart >= 0

    fun hasAnyActiveSelection(useReflowLayout: Boolean, isSpreadsheet: Boolean): Boolean {
        return (useReflowLayout && textSelStart >= 0 && textSelEnd >= 0) ||
            (!useReflowLayout && isSpreadsheet && sheetSelStartRow >= 0 && sheetSelStartCol >= 0 && sheetSelEndRow >= 0 && sheetSelEndCol >= 0) ||
            (!useReflowLayout && !isSpreadsheet && selStartChar >= 0 && selEndChar >= 0)
    }
}

@Immutable
internal data class Orbit3dSnapshot(
    val yaw: Float = 25f,
    val pitch: Float = -20f,
    val panX: Float = 0f,
    val panY: Float = 0f,
    val is2dMode: Boolean = false,
    val default2dMode: Boolean = false,
    val hasExplicitModeToggle: Boolean = false,
    val hasInitializedSceneMode: Boolean = false,
    val supportsModelColor: Boolean = false,
    val modelColorOverride: Int = 0,
    val animDuration: Float = 0f,
    val animTime: Float = -1f,
    val animPlaying: Boolean = false,
    val animClips: List<String> = emptyList(),
    val animClip: Int = 0
)

@Immutable
internal data class SlidePlaybackSnapshot(
    val showSpeakerNotesDialog: Boolean = false,
    val transitionType: String = "fade",
    val transitionDurationMs: Int = 280,
    val totalAnimSteps: Int = 0,
    val currentAnimStep: Int = 0
)

/**
 * Consolidated state controller backed by immutable domain snapshots and synchronized with
 * [PersistedViewerState] in `ReaderViewModel` (`SavedStateHandle`) across rotation & process death.
 */
@Stable
internal class ViewerCanvasController(
    initialState: PersistedViewerState,
    isHorizontalLayout: Boolean,
    private val defaultHtmlBrowserMode: Boolean
) {
    var transform by mutableStateOf(
        CanvasTransformSnapshot(
            scale = initialState.zoomScale.coerceIn(0.2f, 40.0f),
            offset = Offset(initialState.panOffsetX, initialState.panOffsetY),
            currentPage = initialState.pageIndex.coerceAtLeast(0),
            activeSheetIndex = initialState.sheetIndex.coerceAtLeast(0),
            fontScaleMultiplier = initialState.reflowFontScale.coerceIn(0.5f, 3.5f),
            isHtmlBrowserMode = initialState.htmlBrowserMode ?: defaultHtmlBrowserMode,
            htmlBrowserZoomPercent = initialState.htmlZoomPercent.coerceIn(50, 300)
        )
    )
        private set

    var frame by mutableStateOf(
        RenderedFrameSnapshot(
            activeBufferWidth = if (isHorizontalLayout) 1920 else 1080,
            activeBufferHeight = if (isHorizontalLayout) 1080 else 1920
        )
    )
        private set

    var reflow by mutableStateOf(ReflowContentSnapshot())
        private set

    var search by mutableStateOf(
        DocumentSearchSnapshot(
            isVisible = initialState.isSearchVisible,
            query = initialState.searchQuery
        )
    )
        private set

    var selection by mutableStateOf(SelectionOverlaySnapshot())
        private set

    var orbit3d by mutableStateOf(
        Orbit3dSnapshot(
            yaw = initialState.orbitYaw,
            pitch = initialState.orbitPitch.coerceIn(-89f, 89f),
            panX = initialState.orbitPanX,
            panY = initialState.orbitPanY,
            is2dMode = initialState.orbitIs2dMode ?: false,
            hasExplicitModeToggle = initialState.orbitIs2dMode != null,
            modelColorOverride = initialState.modelColorOverride
        )
    )
        private set

    var slide by mutableStateOf(SlidePlaybackSnapshot())
        private set

    private var activeSearchJob: Job? = null

    fun updateTransform(reducer: (CanvasTransformSnapshot) -> CanvasTransformSnapshot) {
        val next = reducer(transform)
        if (next != transform) transform = next
    }

    fun updateFrame(reducer: (RenderedFrameSnapshot) -> RenderedFrameSnapshot) {
        val next = reducer(frame)
        if (next != frame) frame = next
    }

    fun updateReflow(reducer: (ReflowContentSnapshot) -> ReflowContentSnapshot) {
        val next = reducer(reflow)
        if (next != reflow) reflow = next
    }

    fun updateSearch(reducer: (DocumentSearchSnapshot) -> DocumentSearchSnapshot) {
        val next = reducer(search)
        if (next != search) search = next
    }

    fun updateSelection(reducer: (SelectionOverlaySnapshot) -> SelectionOverlaySnapshot) {
        val next = reducer(selection)
        if (next != selection) selection = next
    }

    fun updateOrbit3d(reducer: (Orbit3dSnapshot) -> Orbit3dSnapshot) {
        val next = reducer(orbit3d)
        if (next != orbit3d) orbit3d = next
    }

    fun updateSlide(reducer: (SlidePlaybackSnapshot) -> SlidePlaybackSnapshot) {
        val next = reducer(slide)
        if (next != slide) slide = next
    }

    fun replaceSearchJob(job: Job?) {
        activeSearchJob?.cancel()
        activeSearchJob = job
    }

    fun cancelSearchJob() {
        activeSearchJob?.cancel()
        activeSearchJob = null
    }

    fun clearSearchHighlight() {
        updateSearch {
            it.copy(
                highlightPage = -1,
                highlightStart = -1,
                highlightEnd = -1,
                highlightText = "",
                highlightSheet = -1,
                highlightRow = -1,
                highlightCol = -1
            )
        }
    }

    fun clearSelectionFields() {
        updateSelection {
            it.copy(
                selStartChar = -1,
                selEndChar = -1,
                textSelStart = -1,
                textSelEnd = -1,
                sheetSelStartRow = -1,
                sheetSelStartCol = -1,
                sheetSelEndRow = -1,
                sheetSelEndCol = -1,
                activeDragPoint = null
            )
        }
    }

    fun reset3dCamera() {
        updateOrbit3d { orb ->
            val target2d = orb.default2dMode
            orb.copy(
                yaw = if (target2d) 0f else 25f,
                pitch = if (target2d) 0f else -20f,
                panX = 0f,
                panY = 0f,
                is2dMode = target2d,
                hasExplicitModeToggle = false
            )
        }
    }

    fun set3dViewMode(is2d: Boolean) {
        updateOrbit3d { orb ->
            orb.copy(
                is2dMode = is2d,
                hasExplicitModeToggle = true,
                yaw = if (is2d) 0f else 25f,
                pitch = if (is2d) 0f else -20f,
                panX = 0f,
                panY = 0f
            )
        }
        updateTransform { tr ->
            val maxScale = if (is2d) 40f else 16f
            tr.copy(scale = tr.scale.coerceIn(0.2f, maxScale))
        }
    }

    fun toPersistedViewerState(): PersistedViewerState {
        val t = transform
        val o = orbit3d
        val s = search
        return PersistedViewerState(
            pageIndex = t.currentPage,
            sheetIndex = t.activeSheetIndex,
            zoomScale = t.scale,
            panOffsetX = t.offset.x,
            panOffsetY = t.offset.y,
            orbitYaw = o.yaw,
            orbitPitch = o.pitch,
            orbitPanX = o.panX,
            orbitPanY = o.panY,
            orbitIs2dMode = if (o.hasExplicitModeToggle) o.is2dMode else null,
            modelColorOverride = o.modelColorOverride,
            reflowFontScale = t.fontScaleMultiplier,
            htmlBrowserMode = if (t.isHtmlBrowserMode == defaultHtmlBrowserMode) null else t.isHtmlBrowserMode,
            htmlZoomPercent = t.htmlBrowserZoomPercent,
            isSearchVisible = s.isVisible,
            searchQuery = s.query
        )
    }
}

internal data class TileGridWindowSpec(
    val tileZoomPermille: Int,
    val effectiveScaleS: Float,
    val gxMin: Int,
    val gxMax: Int,
    val gyMin: Int,
    val gyMax: Int
)

/**
 * Bounded LRU bitmap cache for `512x512` high-DPI viewport region tiles indexed directly by
 * 64-bit [PackedTileKey] (`pageIndex`, `zoomPermille`, `tileX`, `tileY`) with zero boxing.
 */
@Stable
internal class ViewerTileGridCache(private val maxTiles: Int = 24) {
    private val tiles = LongSparseArray<Bitmap>(maxTiles + 4)
    private val lruOrder = ArrayDeque<Long>(maxTiles + 4)

    var tileCacheVersion by mutableIntStateOf(0)
        private set
    var activeTileZoomPermille by mutableIntStateOf(0)

    @Synchronized
    fun get(key: PackedTileKey): Bitmap? {
        val bmp = tiles.get(key.raw) ?: return null
        if (bmp.isRecycled) {
            tiles.remove(key.raw)
            lruOrder.remove(key.raw)
            return null
        }
        return bmp
    }

    @Synchronized
    fun put(key: PackedTileKey, bitmap: Bitmap) {
        val raw = key.raw
        tiles.get(raw)?.let { old ->
            if (old !== bitmap && !old.isRecycled) old.recycle()
            lruOrder.remove(raw)
        }
        while (tiles.size >= maxTiles && lruOrder.isNotEmpty()) {
            val evictedKey = lruOrder.removeFirst()
            tiles.get(evictedKey)?.let { evicted ->
                if (!evicted.isRecycled) evicted.recycle()
            }
            tiles.remove(evictedKey)
        }
        tiles.put(raw, bitmap)
        lruOrder.addLast(raw)
        tileCacheVersion++
    }

    @Synchronized
    fun clear() {
        for (i in 0 until tiles.size) {
            val bmp = tiles.valueAt(i)
            if (!bmp.isRecycled) bmp.recycle()
        }
        tiles.clear()
        lruOrder.clear()
        activeTileZoomPermille = 0
        tileCacheVersion++
    }

    companion object {
        const val TILE_SIZE_PX = 512
        const val HALF_TILE_PX = 256f

        fun computeDiscreteTileZoomPermille(
            liveScale: Float,
            docWidth: Float,
            docHeight: Float
        ): Int {
            if (docWidth <= 0f || docHeight <= 0f) return 0
            return when {
                liveScale >= 6.8f -> 8_000
                liveScale >= 4.8f -> 6_000
                liveScale >= 3.0f -> 4_000
                liveScale >= 1.6f -> 2_200
                else -> 0
            }
        }

        fun computeVisibleWindow(
            tileZoomPermille: Int,
            liveScale: Float,
            offset: Offset,
            overviewBufW: Int,
            overviewBufH: Int,
            docWidth: Float,
            docHeight: Float
        ): TileGridWindowSpec? {
            if (tileZoomPermille <= 0 || docWidth <= 0f || docHeight <= 0f || liveScale <= 0.05f) return null
            val safeBufW = overviewBufW.coerceAtLeast(1).toFloat()
            val safeBufH = overviewBufH.coerceAtLeast(1).toFloat()
            val effectiveScaleS = (tileZoomPermille / 1000f).coerceIn(0.25f, 8.0f)

            val baseScaleOverview = minOf(safeBufW / docWidth, safeBufH / docHeight).coerceAtLeast(0.001f)
            val unzoomedPageSpanW = minOf(safeBufW, docWidth * baseScaleOverview + 96f)
            val unzoomedPageSpanH = minOf(safeBufH, docHeight * baseScaleOverview + 96f)
            val pageHalfTileW = unzoomedPageSpanW * effectiveScaleS * 0.5f
            val pageHalfTileH = unzoomedPageSpanH * effectiveScaleS * 0.5f

            val viewHalfTileW = (safeBufW * 0.5f / liveScale) * effectiveScaleS
            val viewHalfTileH = (safeBufH * 0.5f / liveScale) * effectiveScaleS
            val viewCenterTileX = (-offset.x / liveScale) * effectiveScaleS
            val viewCenterTileY = (-offset.y / liveScale) * effectiveScaleS

            val visLeft = maxOf(-pageHalfTileW, viewCenterTileX - viewHalfTileW)
            val visRight = minOf(pageHalfTileW, viewCenterTileX + viewHalfTileW)
            val visTop = maxOf(-pageHalfTileH, viewCenterTileY - viewHalfTileH)
            val visBottom = minOf(pageHalfTileH, viewCenterTileY + viewHalfTileH)
            if (visRight <= visLeft || visBottom <= visTop) return null

            val maxGridCoord = 16_383 / TILE_SIZE_PX
            val gxMin = floor((visLeft + HALF_TILE_PX) / TILE_SIZE_PX).toInt().coerceIn(-maxGridCoord, maxGridCoord)
            val gxMax = floor((visRight + HALF_TILE_PX) / TILE_SIZE_PX).toInt().coerceIn(gxMin, maxGridCoord)
            val gyMin = floor((visTop + HALF_TILE_PX) / TILE_SIZE_PX).toInt().coerceIn(-maxGridCoord, maxGridCoord)
            val gyMax = floor((visBottom + HALF_TILE_PX) / TILE_SIZE_PX).toInt().coerceIn(gyMin, maxGridCoord)

            return TileGridWindowSpec(
                tileZoomPermille = tileZoomPermille,
                effectiveScaleS = effectiveScaleS,
                gxMin = gxMin,
                gxMax = gxMax,
                gyMin = gyMin,
                gyMax = gyMax
            )
        }

        fun buildVisibleTileKeys(
            pageIndex: Int,
            window: TileGridWindowSpec,
            maxCount: Int = 20
        ): List<PackedTileKey> {
            val out = ArrayList<PackedTileKey>(maxCount)
            for (gy in window.gyMin..window.gyMax) {
                for (gx in window.gxMin..window.gxMax) {
                    if (out.size >= maxCount) return out
                    out.add(
                        PackedTileKey.create(
                            pageIndex = pageIndex,
                            tileX = gx * TILE_SIZE_PX,
                            tileY = gy * TILE_SIZE_PX,
                            zoomPermille = window.tileZoomPermille
                        )
                    )
                }
            }
            return out
        }
    }
}
