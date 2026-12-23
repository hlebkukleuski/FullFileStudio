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

import android.graphics.Color
import android.graphics.RectF
import androidx.core.graphics.createBitmap
import kotlin.math.roundToInt
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import me.hlebkukleuski.fullfilestudio.core.engine.DocumentSession
import me.hlebkukleuski.fullfilestudio.core.engine.PackedTileKey
import me.hlebkukleuski.fullfilestudio.core.engine.SessionRenderOptions
import me.hlebkukleuski.fullfilestudio.ocr.PaddleOcrManager

internal const val MAX_CLIPBOARD_TEXT_CHARS = 200_000
internal const val MAX_COLLECTED_DOCUMENT_CHARS = 16_000_000

internal data class CollectedDocumentText(
    val text: String,
    val usedOcr: Boolean,
    val isTruncated: Boolean
)

internal suspend fun recognizeSessionPageText(
    session: DocumentSession,
    pageIdx: Int,
    ocrCache: MutableMap<Long, OcrCacheEntry>,
    ocrDispatcher: CoroutineDispatcher,
    isDarkTheme: Boolean,
    langOrdinal: Int,
    langCode: String,
    maxBufWidth: Int,
    maxBufHeight: Int
): String {
    val cacheKey = buildOcrCacheKey(pageIdx, 0, isDarkTheme, 1000, 0, 0)
    val existing = withContext(Dispatchers.Main) { ocrCache[cacheKey] }
    if (existing != null && existing.includesRasterOcr) {
        return existing.lines.joinToString("\n") { it.text }
    }
    val aspect = try { session.getPageAspectRatio(pageIdx).coerceIn(0.2f, 5.0f) } catch (_: Throwable) { 0.707f }
    val bmpW = if (aspect >= 1f) maxBufWidth else (maxBufHeight * aspect).roundToInt().coerceIn(480, maxBufWidth)
    val bmpH = if (aspect >= 1f) (maxBufWidth / aspect).roundToInt().coerceIn(480, maxBufHeight) else maxBufHeight
    val pageHint = try { stripSlideNotesAndMeta(session.getPageText(pageIdx)) } catch (_: Throwable) { "" }
    val docW = try { session.getDocumentWidth().takeIf { it > 0f } ?: bmpW.toFloat() } catch (_: Throwable) { bmpW.toFloat() }
    val docH = try { session.getDocumentHeight().takeIf { it > 0f } ?: bmpH.toFloat() } catch (_: Throwable) { bmpH.toFloat() }
    val bmp = try { createBitmap(bmpW, bmpH) } catch (_: Throwable) { null } ?: return ""
    try {
        bmp.eraseColor(Color.TRANSPARENT)
        val opts = SessionRenderOptions(isLightTheme = !isDarkTheme, localeOrdinal = langOrdinal)
        renderSessionTileTyped(session, opts, PackedTileKey.create(pageIdx, 0, 0, 1000), bmp)
        val payload = withContext(ocrDispatcher) {
            PaddleOcrManager.recognize(
                bitmap = bmp,
                pageTextHint = pageHint,
                zoomPermille = 1000,
                tileX = 0,
                tileY = 0,
                docWidth = docW,
                docHeight = docH,
                preferredLanguageCode = langCode
            )
        }
        val snapBounds = computeDocumentPageBoundsOnBuffer(bmpW.toFloat(), bmpH.toFloat(), docW, docH, 1000, 0, 0, false)
        val (lList, cList) = mapOcrPayloadToUi(payload, snapBounds)
        val fullTxt = lList.joinToString(" ") { it.text }
        withContext(Dispatchers.Main) {
            if (ocrCache.size > 24) ocrCache.clear()
            ocrCache[cacheKey] = OcrCacheEntry(lList, cList, fullTxt, includesRasterOcr = true)
        }
        return lList.joinToString("\n") { it.text }
    } finally {
        if (!bmp.isRecycled) bmp.recycle()
    }
}

internal suspend fun collectDocumentText(
    session: DocumentSession,
    useReflowLayout: Boolean,
    fullReflowText: String,
    totalPages: Int,
    allowRasterOcr: Boolean,
    recognizePage: suspend (Int) -> String,
    onProgress: suspend (page: Int, total: Int) -> Unit,
    spreadsheetSheetIndex: Int = -1
): CollectedDocumentText {
    if (useReflowLayout && fullReflowText.isNotBlank()) {
        val cleaned = fullReflowText.replace(REFLOW_IMAGE_MARKER_REGEX, "").trim()
        return CollectedDocumentText(cleaned.take(MAX_COLLECTED_DOCUMENT_CHARS), usedOcr = false, isTruncated = cleaned.length > MAX_COLLECTED_DOCUMENT_CHARS)
    }
    if (spreadsheetSheetIndex >= 0) {
        onProgress(1, 1)
        val raw = try {
            stripBoundedNativeMarkers(stripSlideNotesAndMeta(session.getPageText(spreadsheetSheetIndex))).trim()
        } catch (_: Throwable) {
            ""
        }
        return CollectedDocumentText(raw.take(MAX_COLLECTED_DOCUMENT_CHARS), usedOcr = false, isTruncated = raw.length > MAX_COLLECTED_DOCUMENT_CHARS)
    }
    val pages = totalPages.coerceAtLeast(1)
    val out = StringBuilder()
    var usedOcr = false
    var truncated = false
    for (page in 0 until pages) {
        kotlin.coroutines.coroutineContext.ensureActive()
        onProgress(page + 1, pages)
        val native = try {
            stripBoundedNativeMarkers(stripSlideNotesAndMeta(session.getPageText(page))).trim()
        } catch (_: Throwable) {
            ""
        }
        val pageText = if (native.isBlank() && allowRasterOcr) {
            val recognized = try { recognizePage(page).trim() } catch (ce: kotlinx.coroutines.CancellationException) { throw ce } catch (_: Throwable) { "" }
            if (recognized.isNotEmpty()) usedOcr = true
            recognized
        } else {
            native
        }
        if (pageText.isEmpty()) continue
        if (out.isNotEmpty()) out.append("\n\n")
        val remaining = MAX_COLLECTED_DOCUMENT_CHARS - out.length
        if (pageText.length > remaining) {
            out.append(pageText, 0, remaining.coerceAtLeast(0))
            truncated = true
            break
        }
        out.append(pageText)
    }
    return CollectedDocumentText(out.toString(), usedOcr, truncated)
}
