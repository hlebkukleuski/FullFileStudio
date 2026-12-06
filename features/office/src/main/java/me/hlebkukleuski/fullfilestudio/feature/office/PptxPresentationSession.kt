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

package me.hlebkukleuski.fullfilestudio.feature.office

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.os.ParcelFileDescriptor
import android.system.Os
import android.system.OsConstants
import java.io.FileOutputStream
import java.nio.ByteBuffer
import java.util.Locale
import me.hlebkukleuski.fullfilestudio.core.document.DmlNode
import me.hlebkukleuski.fullfilestudio.core.document.DmlPackage
import me.hlebkukleuski.fullfilestudio.core.document.DmlPresentation
import me.hlebkukleuski.fullfilestudio.core.document.DmlSlideRenderer
import me.hlebkukleuski.fullfilestudio.core.document.OfficeCrypto
import me.hlebkukleuski.fullfilestudio.core.engine.DocumentSession
import me.hlebkukleuski.fullfilestudio.core.engine.ScratchFiles

class PptxPresentationSession(
    private val pfd: ParcelFileDescriptor,
    private val password: String? = null
) : DocumentSession {
    @Volatile private var isClosed = false
    @Volatile private var lastErrorMsg: String? = null
    override val isPresentationContent: Boolean = true

    private class SlideMeta(val transition: String, val durationMs: Int, val animatedIds: List<String>)

    private var dmlPackage: DmlPackage? = null
    private var presentation: DmlPresentation? = null
    private var renderer: DmlSlideRenderer? = null
    private val metas = ArrayList<SlideMeta>()
    private val textCache = HashMap<Int, String>()
    @Volatile private var lastCanvasWidth = 1920f
    @Volatile private var lastCanvasHeight = 1080f

    init {
        load()
    }

    private fun load() {
        val filter: (String) -> Boolean = { name ->
            val lower = name.lowercase(Locale.ROOT)
            !lower.startsWith("ppt/embeddings/") && SKIPPED_MEDIA.none { lower.endsWith(it) }
        }
        val pkg: DmlPackage = try {
            if (isEncryptedOle2Container(pfd.fileDescriptor)) {
                val raw = OfficeZipContainerLoader.readRawBytes(pfd, 128L * 1024L * 1024L)
                val decZip = OfficeCrypto.decryptOoxmlBytes(raw, password)
                if (decZip == null) {
                    lastErrorMsg = if (password.isNullOrEmpty()) {
                        "PASSWORD_REQUIRED: PowerPoint presentation (.pptx) is encrypted or password protected."
                    } else {
                        "PASSWORD_REQUIRED: Incorrect password for PowerPoint presentation (.pptx)."
                    }
                    return
                }
                openDecryptedPackageInScratchFd(decZip, filter)
            } else {
                val lazyLoader = OfficeZipContainerLoader.openLazyZipPartLoader(
                    pfd = pfd,
                    maxSingleEntryBytes = 48L * 1024L * 1024L,
                    entryFilter = filter
                )
                if (lazyLoader != null) {
                    DmlPackage(lazyLoader)
                } else {
                    DmlPackage(OfficeZipContainerLoader.readZipEntries(pfd = pfd, maxTotalBytes = 64L * 1024L * 1024L, entryFilter = filter))
                }
            }
        } catch (sec: SecurityException) {
            lastErrorMsg = sec.message
            return
        } catch (e: Exception) {
            lastErrorMsg = "Corrupted PPTX container: ${e.localizedMessage ?: e.message}"
            return
        }

        val pres = try {
            DmlPresentation(pkg)
        } catch (e: Exception) {
            pkg.close()
            lastErrorMsg = "Corrupted PPTX presentation structure: ${e.localizedMessage ?: e.message}"
            return
        }
        if (pres.slides.isEmpty()) {
            pkg.close()
            lastErrorMsg = "PPTX container contains no slides."
            return
        }
        dmlPackage = pkg
        presentation = pres
        renderer = DmlSlideRenderer(pres)
        for (slide in pres.slides) metas.add(metaFor(slide.root))
    }

    private fun openDecryptedPackageInScratchFd(decZipBytes: ByteArray, filter: (String) -> Boolean): DmlPackage {
        val scratchPfd = try {
            val memFd = Os.memfd_create("pptx_dec", OsConstants.MFD_CLOEXEC)
            var written = 0
            while (written < decZipBytes.size) {
                val n = Os.write(memFd, ByteBuffer.wrap(decZipBytes, written, decZipBytes.size - written))
                if (n <= 0) break
                written += n
            }
            Os.lseek(memFd, 0L, OsConstants.SEEK_SET)
            ParcelFileDescriptor.dup(memFd).also {
                try { Os.close(memFd) } catch (_: Throwable) {}
            }
        } catch (_: Throwable) {
            val tmpFile = ScratchFiles.createTempFile("pptx_dec_", ".zip")
            FileOutputStream(tmpFile).use { it.write(decZipBytes) }
            val opened = ParcelFileDescriptor.open(tmpFile, ParcelFileDescriptor.MODE_READ_ONLY)
            ScratchFiles.delete(tmpFile)
            opened
        }
        val lazyLoader = OfficeZipContainerLoader.openLazyZipPartLoader(
            pfd = scratchPfd,
            maxSingleEntryBytes = 48L * 1024L * 1024L,
            entryFilter = filter
        )
        return if (lazyLoader != null) {
            DmlPackage(lazyLoader) {
                try { scratchPfd.close() } catch (_: Throwable) {}
            }
        } else {
            try { scratchPfd.close() } catch (_: Throwable) {}
            DmlPackage(OfficeZipContainerLoader.readZipEntriesFromBytes(decZipBytes, 64L * 1024L * 1024L, filter))
        }
    }

    private fun metaFor(root: DmlNode): SlideMeta {
        val tr = root.child("transition")
        var type = "fade"
        var dur = 320
        if (tr != null) {
            val explicit = tr.attr("dur")?.toIntOrNull()
            dur = when {
                explicit != null && explicit in 100..2500 -> explicit
                tr.attr("spd") == "slow" -> 520
                tr.attr("spd") == "fast" -> 200
                else -> 320
            }
            tr.children.firstOrNull { it.name.lowercase(Locale.ROOT) in TRANSITIONS }?.let { type = it.name.lowercase(Locale.ROOT) }
        }
        val ids = LinkedHashSet<String>()
        root.child("timing")?.descendants("spTgt")?.forEach { t ->
            t.attr("spid")?.trim()?.takeIf { it.isNotEmpty() }?.let { if (ids.size < 64) ids.add(it) }
        }
        return SlideMeta(type, dur, ids.toList())
    }

    private fun computeSlideCardSize(canvasWidth: Float = lastCanvasWidth, canvasHeight: Float = lastCanvasHeight): Pair<Float, Float> {
        val margin = 2f
        val availW = (canvasWidth - margin * 2f).coerceAtLeast(100f)
        val availH = (canvasHeight - margin * 2f).coerceAtLeast(100f)
        val pres = presentation
        val aspect = if (pres != null) (pres.slideWidth.toFloat() / pres.slideHeight.coerceAtLeast(1L)).coerceIn(0.2f, 5f) else 16f / 9f
        var cardH = availH
        var cardW = cardH * aspect
        if (cardW > availW) {
            cardW = availW
            cardH = cardW / aspect
        }
        return cardW to cardH
    }

    override val pageCount: Int get() = (presentation?.slides?.size ?: 0).coerceAtLeast(1)
    override fun getLastError(): String? = lastErrorMsg
    override fun getDocumentWidth(): Float = computeSlideCardSize().first
    override fun getDocumentHeight(): Float = computeSlideCardSize().second

    private fun plainText(index: Int): String {
        val pres = presentation ?: return ""
        synchronized(textCache) {
            return textCache.getOrPut(index) {
                val body = pres.slideText(index)
                val notes = pres.slides.getOrNull(index)?.let { pres.notesText(it) }.orEmpty()
                if (notes.isNotBlank()) "$body\n\n[Notes]\n$notes".trim() else body
            }
        }
    }

    override fun getPageText(pageIndex: Int): String {
        val pres = presentation ?: return ""
        if (pageIndex == -1) return pres.slides.indices.joinToString("\n\n") { plainText(it) }
        val idx = pageIndex and PAGE_INDEX_MASK
        if (idx !in pres.slides.indices) return ""
        val meta = metas.getOrNull(idx) ?: SlideMeta("fade", 320, emptyList())
        val metaLine = "[SLIDE_META:transition=${meta.transition};dur=${meta.durationMs};steps=${meta.animatedIds.size.coerceAtMost(15)}]"
        val boxedBody = pres.slideTextWithBoxes(idx).ifEmpty { pres.slideText(idx) }
        val notes = pres.slides.getOrNull(idx)?.let { pres.notesText(it) }.orEmpty()
        val base = if (notes.isNotBlank()) "$boxedBody\n\n[Notes]\n$notes".trim() else boxedBody
        return if (base.isEmpty()) metaLine else "$base\n$metaLine"
    }

    override fun renderTile(pageIndex: Int, tileX: Int, tileY: Int, zoomPermille: Int, bitmap: Bitmap) {
        renderSlideRegionInternal(
            pageIndex = pageIndex,
            tileCenterX = tileX,
            tileCenterY = tileY,
            refWidth = bitmap.width.toFloat(),
            refHeight = bitmap.height.toFloat(),
            zoomPermille = zoomPermille,
            bitmap = bitmap
        )
    }

    override fun renderRegionTile(
        pageIndex: Int,
        tileCenterX: Int,
        tileCenterY: Int,
        referenceWidth: Int,
        referenceHeight: Int,
        zoomPermille: Int,
        tileBitmap: Bitmap
    ) {
        renderSlideRegionInternal(
            pageIndex = pageIndex,
            tileCenterX = tileCenterX,
            tileCenterY = tileCenterY,
            refWidth = referenceWidth.toFloat(),
            refHeight = referenceHeight.toFloat(),
            zoomPermille = zoomPermille,
            bitmap = tileBitmap
        )
    }

    private fun renderSlideRegionInternal(
        pageIndex: Int,
        tileCenterX: Int,
        tileCenterY: Int,
        refWidth: Float,
        refHeight: Float,
        zoomPermille: Int,
        bitmap: Bitmap
    ) {
        if (isClosed) return
        lastCanvasWidth = refWidth
        lastCanvasHeight = refHeight
        val isLightTheme = (pageIndex and LIGHT_THEME_PAGE_FLAG) != 0
        val animStep = (pageIndex ushr ANIM_STEP_SHIFT) and 0xF
        val cleanPageIndex = (pageIndex and PAGE_INDEX_MASK).coerceAtLeast(0)
        val canvas = Canvas(bitmap)
        canvas.drawColor(if (isLightTheme) LIGHT_PRESENTATION_BG_COLOR else DARK_PRESENTATION_BG_COLOR)
        val pres = presentation ?: return
        val r = renderer ?: return
        val index = cleanPageIndex.coerceIn(0, pres.slides.size - 1)
        val zoom = (zoomPermille / 1000f).coerceIn(0.25f, 8.0f)
        val (cardW, cardH) = computeSlideCardSize(refWidth, refHeight)
        val left = (refWidth - cardW) / 2f
        val top = (refHeight - cardH) / 2f
        canvas.save()
        canvas.translate(
            (bitmap.width - refWidth) * 0.5f - tileCenterX.toFloat(),
            (bitmap.height - refHeight) * 0.5f - tileCenterY.toFloat()
        )
        canvas.scale(zoom, zoom, refWidth * 0.5f, refHeight * 0.5f)
        val ids = metas.getOrNull(index)?.animatedIds.orEmpty()
        val hidden = if (animStep in 1..ids.size) ids.subList(animStep, ids.size).toSet() else emptySet()
        try {
            synchronized(this) { r.draw(canvas, index, left, top, cardW / pres.slideWidth, hidden) }
        } catch (e: Exception) {
            lastErrorMsg = "PPTX slide render error: ${e.localizedMessage}"
        }
        canvas.drawRect(RectF(left, top, left + cardW, top + cardH), Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = if (isLightTheme) Color.rgb(200, 206, 220) else Color.rgb(70, 75, 95)
            style = Paint.Style.STROKE
            strokeWidth = 1f
        })
        canvas.restore()
    }

    override fun search(query: String, startPage: Int): Long {
        if (query.isBlank()) return -1L
        val pres = presentation ?: return -1L
        for (i in startPage.coerceAtLeast(0) until pres.slides.size) {
            if (plainText(i).contains(query, ignoreCase = true)) return i.toLong()
        }
        return -1L
    }

    override fun close() {
        if (isClosed) return
        isClosed = true
        presentation?.clearCaches()
        try { dmlPackage?.close() } catch (_: Throwable) {}
        dmlPackage = null
        try { pfd.close() } catch (_: Exception) {}
    }

    companion object {
        private val SKIPPED_MEDIA = listOf(".mp4", ".m4v", ".mov", ".wmv", ".avi", ".mpg", ".mpeg", ".mp3", ".wav", ".m4a", ".wma", ".aac", ".mkv", ".webm", ".swf")
        private val TRANSITIONS = setOf("fade", "push", "wipe", "split", "cover", "pull", "zoom", "wheel", "dissolve", "cut", "blinds", "checker", "circle", "comb", "diamond", "plus", "wedge")
    }
}
