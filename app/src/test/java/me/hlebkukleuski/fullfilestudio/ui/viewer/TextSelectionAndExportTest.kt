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
import android.graphics.Color as AndroidColor
import android.graphics.RectF
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.sin
import kotlinx.coroutines.runBlocking
import me.hlebkukleuski.fullfilestudio.core.engine.DocumentSession
import me.hlebkukleuski.fullfilestudio.ocr.OcrQuad
import me.hlebkukleuski.fullfilestudio.ocr.OcrRecognizedChar
import me.hlebkukleuski.fullfilestudio.ocr.OcrRecognizedLine
import me.hlebkukleuski.fullfilestudio.ocr.OcrResultPayload
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class TextSelectionAndExportTest {

    private fun lineOf(text: String, lineIndex: Int, top: Float, height: Float = 30f, charWidth: Float = 20f, startX: Float = 0f): List<RecognizedCharUi> =
        text.mapIndexed { i, c ->
            val left = startX + i * charWidth
            val rect = RectF(left, top, left + charWidth - 2f, top + height)
            RecognizedCharUi(c.toString(), lineIndex, rect, RectF(rect.left / 1000f, rect.top / 1000f, rect.right / 1000f, rect.bottom / 1000f))
        }

    @Test
    fun hitTestPrefersVerticallyNearestLineWhenLinesAreTight() {
        val chars = lineOf("first line", 0, top = 100f) + lineOf("second", 1, top = 133f)
        val idx = findCharIndexAt(targetX = 30f, targetY = 150f, chars = chars)
        assertEquals(1, chars[idx].lineIndex)
        assertEquals("e", chars[idx].text)
        val upper = findCharIndexAt(targetX = 30f, targetY = 110f, chars = chars)
        assertEquals(0, chars[upper].lineIndex)
    }

    @Test
    fun ocrSelectionTextKeepsWordGapsAndLineBreaks() {
        val first = lineOf("ab", 0, top = 0f) + lineOf("cd", 0, top = 0f, startX = 100f)
        val second = lineOf("ef", 1, top = 50f)
        val chars = first + second
        assertEquals("ab cd\nef", buildOcrSelectionText(chars, 0, chars.lastIndex))
        assertEquals("cd", buildOcrSelectionText(chars, 2, 3))
        assertEquals("", buildOcrSelectionText(chars, -1, 3))
    }

    @Test
    fun frameSelectionProjectsNormalizedBoxesAndExtendsFromAnchorBothWays() {
        val state = FrameTextSelectionState()
        val normalized = "hello world".mapIndexed { i, c ->
            val n = RectF(0.1f + i * 0.05f, 0.5f, 0.1f + i * 0.05f + 0.045f, 0.55f)
            RecognizedCharUi(c.toString(), 0, RectF(n), n)
        }
        state.updatePlacement(Rect(0f, 100f, 1000f, 700f))
        state.replaceChars(normalized)
        assertEquals(100f + 0.5f * 600f, state.chars[0].rect.top, 0.01f)
        assertEquals(1000f * 0.1f, state.chars[0].rect.left, 0.01f)

        assertTrue(state.beginAt(Offset(state.chars[7].rect.centerX(), state.chars[7].rect.centerY()), 50f))
        assertEquals(6, state.selectionStart)
        assertEquals(10, state.selectionEnd)
        assertEquals("world", state.selectedText())

        state.extendTo(Offset(state.chars[1].rect.centerX(), state.chars[1].rect.centerY()))
        assertEquals(1, state.selectionStart)
        assertEquals(10, state.selectionEnd)

        val bounds = state.selectionBounds()!!
        assertEquals(state.chars[1].rect.left, bounds.left, 0.01f)

        state.updatePlacement(Rect(0f, 0f, 500f, 300f))
        assertEquals(0.5f * 300f, state.chars[0].rect.top, 0.01f)

        val handle = state.handleAt(Offset(state.chars[10].rect.right, state.chars[10].rect.bottom), 30f)
        assertEquals(FrameTextSelectionState.HANDLE_END, handle)

        state.selectAll()
        assertEquals("hello world", state.selectedText())
        state.clear()
        assertFalse(state.hasSelection)
        assertTrue(state.chars.isEmpty())
    }

    @Test
    fun collectDocumentTextUsesNativeTextAndOcrOnlyForRasterPages() {
        val session = object : DocumentSession {
            override val pageCount: Int = 3
            override fun getPageText(pageIndex: Int): String = when (pageIndex) {
                0 -> "Native page one"
                1 -> ""
                else -> "Native page three"
            }
            override fun close() {}
        }
        val progress = mutableListOf<Pair<Int, Int>>()
        val ocrPages = mutableListOf<Int>()
        val result = runBlocking {
            collectDocumentText(
                session = session,
                useReflowLayout = false,
                fullReflowText = "",
                totalPages = 3,
                allowRasterOcr = true,
                recognizePage = { page -> ocrPages += page; "Scanned page two" },
                onProgress = { page, total -> progress += page to total }
            )
        }
        assertEquals("Native page one\n\nScanned page two\n\nNative page three", result.text)
        assertTrue(result.usedOcr)
        assertFalse(result.isTruncated)
        assertEquals(listOf(1), ocrPages)
        assertEquals(listOf(1 to 3, 2 to 3, 3 to 3), progress)

        val noOcr = runBlocking {
            collectDocumentText(session, false, "", 3, allowRasterOcr = false, recognizePage = { error("must not OCR") }, onProgress = { _, _ -> })
        }
        assertEquals("Native page one\n\nNative page three", noOcr.text)
        assertFalse(noOcr.usedOcr)

        val reflow = runBlocking {
            collectDocumentText(session, true, "Whole reflowed book", 3, allowRasterOcr = true, recognizePage = { error("unused") }, onProgress = { _, _ -> })
        }
        assertEquals("Whole reflowed book", reflow.text)
    }

    @Test
    fun selectionColorsSwitchToPurpleOnGreenBackgroundsAndStayGreenOtherwise() {
        val darkGreen = SelectionColors.resolve(isDarkTheme = true, onGreenBackground = false, fillAlpha = 0.40f)
        assertEquals(SelectionColors.GreenHandleDark, darkGreen.handle)
        val lightGreen = SelectionColors.resolve(isDarkTheme = false, onGreenBackground = false, fillAlpha = 0.40f)
        assertEquals(SelectionColors.GreenHandleLight, lightGreen.handle)
        val darkPurple = SelectionColors.resolve(isDarkTheme = true, onGreenBackground = true, fillAlpha = 0.40f)
        assertEquals(SelectionColors.PurpleHandleDark, darkPurple.handle)
        val lightPurple = SelectionColors.resolve(isDarkTheme = false, onGreenBackground = true, fillAlpha = 0.40f)
        assertEquals(SelectionColors.PurpleHandleLight, lightPurple.handle)

        assertTrue(SelectionColors.isGreenArgb(0xFF00E676.toInt()))
        assertTrue(SelectionColors.isGreenArgb(0xFF15803D.toInt()))
        assertTrue(SelectionColors.isGreenArgb(0xFFC6EFCE.toInt()))
        assertTrue(SelectionColors.isGreenArgb(0xFF1B4332.toInt()))
        assertTrue(SelectionColors.isGreenArgb(0xFF84CC16.toInt()))

        assertFalse(SelectionColors.isGreenArgb(0xFFFFFFFF.toInt()))
        assertFalse(SelectionColors.isGreenArgb(0xFF121212.toInt()))
        assertFalse(SelectionColors.isGreenArgb(0xFFFFF8E7.toInt()))
        assertFalse(SelectionColors.isGreenArgb(0xFFFFEB3B.toInt()))
        assertFalse(SelectionColors.isGreenArgb(0xFF00BCD4.toInt()))
        assertFalse(SelectionColors.isGreenArgb(0xFF2563EB.toInt()))
        assertFalse(SelectionColors.isGreenArgb(0xFFEF4444.toInt()))
        assertFalse(SelectionColors.isGreenArgb(0xFFA855F7.toInt()))

        val bmp = Bitmap.createBitmap(200, 200, Bitmap.Config.ARGB_8888)
        try {
            val pixels = IntArray(200 * 200) { idx ->
                if (idx / 200 < 100) AndroidColor.WHITE else 0xFF22C55E.toInt()
            }
            bmp.setPixels(pixels, 0, 200, 0, 0, 200, 200)

            assertFalse(SelectionColors.isBitmapRegionGreen(bmp, 20f, 20f, 180f, 80f))
            assertTrue(SelectionColors.isBitmapRegionGreen(bmp, 20f, 120f, 180f, 180f))

            val whiteChars = lineOf("white", lineIndex = 0, top = 30f, height = 30f, charWidth = 20f, startX = 20f)
            val greenChars = lineOf("green", lineIndex = 1, top = 130f, height = 30f, charWidth = 20f, startX = 20f)
            val detected = detectGreenLineIndices(bmp, whiteChars + greenChars)
            assertFalse(0 in detected)
            assertTrue(1 in detected)

            val frameState = FrameTextSelectionState()
            frameState.updatePlacement(Rect(0f, 0f, 1000f, 1000f))
            frameState.replaceChars(whiteChars + greenChars, detected)
            assertTrue(frameState.beginAt(Offset(frameState.chars[0].rect.centerX(), frameState.chars[0].rect.centerY()), 40f))
            assertFalse(frameState.isSelectionOnGreenBackground())
            assertTrue(frameState.beginAt(Offset(frameState.chars[6].rect.centerX(), frameState.chars[6].rect.centerY()), 40f))
            assertTrue(frameState.isSelectionOnGreenBackground())
        } finally {
            bmp.recycle()
        }
    }

    private fun orientedLine(
        text: String,
        lineIndex: Int,
        originX: Float,
        originY: Float,
        angleDeg: Float,
        charW: Float = 22f,
        charH: Float = 30f,
        pageW: Float = 1400f,
        pageH: Float = 900f
    ): List<RecognizedCharUi> {
        val rad = (angleDeg * PI / 180.0).toFloat()
        val ux = cos(rad)
        val uy = sin(rad)
        val pageBounds = RectF(0f, 0f, pageW, pageH)
        return text.mapIndexed { idx, c ->
            val uCenter = (idx + 0.5f) * charW
            val q = OcrQuad.fromObb(
                cx = originX + uCenter * ux,
                cy = originY + uCenter * uy,
                width = charW - 2f,
                height = charH,
                angleRad = rad
            )
            val nq = normalizeQuadToPage(q, pageBounds)
            RecognizedCharUi(
                text = c.toString(),
                lineIndex = lineIndex,
                rect = q.boundingRectF(),
                normRect = nq.boundingRectF(),
                quad = q,
                normQuad = nq
            )
        }
    }

    @Test
    fun orientedHitTestingWordSelectionCopyTextAndGreenDetectionWorkAtAnyAngle() {
        // Two closely stacked parallel lines tilted at +25° (their AABBs heavily overlap!)
        val line0 = orientedLine("Alpha Beta", lineIndex = 0, originX = 200f, originY = 200f, angleDeg = 25f)
        val rad25 = (25.0 * PI / 180.0).toFloat()
        val line1 = orientedLine(
            "Gamma Delta",
            lineIndex = 1,
            originX = 200f - sin(rad25) * 42f,
            originY = 200f + cos(rad25) * 42f,
            angleDeg = 25f
        )
        val tiltedChars = line0 + line1

        // Tap dead center of 'B' in "Alpha Beta" (line 0) and 'D' in "Gamma Delta" (line 1)
        val hitBeta = findCharIndexAt(line0[6].quad.centerX, line0[6].quad.centerY, tiltedChars)
        assertEquals(6, hitBeta)
        val hitDelta = findCharIndexAt(line1[6].quad.centerX, line1[6].quad.centerY, tiltedChars)
        assertEquals(line0.size + 6, hitDelta)

        // Word range selection stops cleanly at space along the 25° reading axis
        val betaWord = findWordRangeAt(hitBeta, tiltedChars)
        assertEquals("Beta", buildOcrSelectionText(tiltedChars, betaWord.first, betaWord.last))
        val deltaWord = findWordRangeAt(hitDelta, tiltedChars)
        assertEquals("Delta", buildOcrSelectionText(tiltedChars, deltaWord.first, deltaWord.last))

        // Non-uniform page normalization (1400x900) -> screen projection preserves exact 25° angle
        val payload = OcrResultPayload(
            lines = listOf(OcrRecognizedLine("Alpha Beta", OcrQuad.enclosingSpan(line0.map { it.quad }).boundingRect(), OcrQuad.enclosingSpan(line0.map { it.quad }))),
            chars = line0.map { OcrRecognizedChar(it.text, it.quad.boundingRect(), 0, it.quad) }
        )
        val (_, uiChars) = mapOcrPayloadToUi(payload, RectF(0f, 0f, 1400f, 900f))
        val screenQuad = projectNormQuadToScreen(
            normQuad = uiChars[0].normQuad,
            livePageBoundsBuf = RectF(0f, 0f, 700f, 450f),
            screenScaleX = 1f,
            screenScaleY = 1f
        )
        assertEquals(25f, screenQuad.angleDeg(), 0.25f)

        // Vertical +90° and -90° and upside-down 180° word gap & copy text (without explicit space tokens)
        for (angle in listOf(90f, -90f, 180f)) {
            val rad = (angle * PI / 180.0).toFloat()
            val w1 = orientedLine("one", lineIndex = 0, originX = 500f, originY = 450f, angleDeg = angle, charW = 24f)
            val w2 = orientedLine(
                "two",
                lineIndex = 0,
                originX = 500f + cos(rad) * 100f,
                originY = 450f + sin(rad) * 100f,
                angleDeg = angle,
                charW = 24f
            )
            val combined = w1 + w2
            assertEquals("Spacing at $angle°", "one two", buildOcrSelectionText(combined, 0, combined.lastIndex))
            val word1Range = findWordRangeAt(1, combined)
            assertEquals("Word range at $angle°", 0..2, word1Range)
            val hitTwo = findCharIndexAt(w2[1].quad.centerX, w2[1].quad.centerY, combined)
            assertEquals("Hit test at $angle°", 4, hitTwo)
        }

        // FrameTextSelectionState handles rotated quads & rotated handle anchors cleanly
        val frameState = FrameTextSelectionState()
        frameState.updatePlacement(Rect(0f, 0f, 1400f, 900f))
        frameState.replaceChars(line0)
        assertTrue(frameState.beginAt(Offset(line0[7].quad.centerX, line0[7].quad.centerY), 40f))
        assertEquals("Beta", frameState.selectedText())
        val endQuad = frameState.chars[frameState.selectionEnd].quad
        assertEquals(
            FrameTextSelectionState.HANDLE_END,
            frameState.handleAt(Offset(endQuad.brX, endQuad.brY), 30f)
        )

        // Diagonal white banner surrounded by green triangles: quad sampling sees WHITE, while AABB would see GREEN
        val diagBmp = Bitmap.createBitmap(300, 300, Bitmap.Config.ARGB_8888)
        try {
            val px = IntArray(300 * 300) { idx ->
                val x = idx % 300
                val y = idx / 300
                if (abs(y - x) <= 24) AndroidColor.WHITE else 0xFF22C55E.toInt()
            }
            diagBmp.setPixels(px, 0, 300, 0, 0, 300, 300)
            val diagQuad = OcrQuad.fromObb(cx = 150f, cy = 150f, width = 220f, height = 28f, angleRad = (45.0 * PI / 180.0).toFloat())
            assertTrue("AABB includes huge green corners", SelectionColors.isBitmapRegionGreen(diagBmp, 60f, 60f, 240f, 240f))
            assertFalse("Oriented quad must sample only along the white diagonal stripe", SelectionColors.isBitmapQuadGreen(diagBmp, diagQuad))
        } finally {
            diagBmp.recycle()
        }
    }

    @Test
    fun zoomedProjectionHandleDragOffsetAndStretchedVideoQuadWorkAccurately() {
        // 1. Zoomed/panned projection invariant: rendered bounds (zoom=1000) + live effScale/offset must NOT double-zoom
        val bufW = 1000f
        val bufH = 1000f
        val screenW = 1000f
        val screenH = 1000f
        val liveScale = 2.5f
        val liveOffsetX = 120f
        val liveOffsetY = -80f
        val dstW = screenW * liveScale
        val dstH = screenH * liveScale
        val dstX = (screenW - dstW) / 2f + liveOffsetX * (screenW / bufW)
        val dstY = (screenH - dstH) / 2f + liveOffsetY * (screenH / bufH)
        val effScaleX = dstW / bufW
        val effScaleY = dstH / bufH

        val renderedPageBounds = computeDocumentPageBoundsOnBuffer(
            bufWidth = bufW, bufHeight = bufH,
            docWidth = bufW, docHeight = bufH,
            zoomPermille = 1000, tileX = 0, tileY = 0, isHexLayout = false
        )
        val normQuad = OcrQuad.fromRectF(RectF(0.25f, 0.40f, 0.75f, 0.50f))
        val screenQuad = projectNormQuadToScreen(normQuad, renderedPageBounds, effScaleX, effScaleY, dstX, dstY)
        // Exact pixel where drawImage(bmp, dstOffset, dstSize) places bitmap pixel (750, 500)
        assertEquals(dstX + 750f * effScaleX, screenQuad.trX, 0.01f)
        assertEquals(dstY + 500f * effScaleY, screenQuad.brY, 0.01f)

        // 2. Dragging a selection handle whose finger rests below line 0 (inside tight line 1) must stay on line 0
        val tightLine0 = lineOf("Alpha Beta", lineIndex = 0, top = 100f, height = 30f, charWidth = 22f, startX = 40f)
        val tightLine1 = lineOf("Gamma Delta", lineIndex = 1, top = 134f, height = 30f, charWidth = 22f, startX = 40f)
        val state = FrameTextSelectionState()
        state.updatePlacement(Rect(0f, 0f, 1000f, 1000f))
        state.replaceChars(tightLine0 + tightLine1)
        assertTrue(state.beginAt(Offset(state.chars[0].rect.centerX(), state.chars[0].rect.centerY()), 40f))
        assertEquals("Alpha", state.selectedText())

        // Finger grabs the right handle at y=144 (physically inside tightLine1 [134..164]!)
        val grabPos = Offset(state.chars[4].rect.right, 144f)
        state.beginHandleDrag(FrameTextSelectionState.HANDLE_END, grabPos)
        // Drag right along y=144 across "Beta" — must extend along line 0, NOT jump onto line 1
        assertTrue(state.extendTo(Offset(state.chars[9].rect.right, 144f)))
        assertEquals("Alpha Beta", state.selectedText())
        // Deliberately drag down by 36px into line 1 — now must extend cleanly into line 1
        assertTrue(state.extendTo(Offset(state.chars[tightLine0.size + 4].rect.right, 180f)))
        assertEquals("Alpha Beta\nGamma", state.selectedText())

        // 3. Non-uniformly stretched (sheared) quad as in VideoAspectMode.FILL
        val baseRotated = OcrQuad.fromObb(cx = 200f, cy = 200f, width = 120f, height = 30f, angleRad = (30.0 * PI / 180.0).toFloat())
        val stretched = OcrQuad(
            baseRotated.tlX * 2f, baseRotated.tlY,
            baseRotated.trX * 2f, baseRotated.trY,
            baseRotated.brX * 2f, baseRotated.brY,
            baseRotated.blX * 2f, baseRotated.blY
        )
        assertTrue("Non-uniformly stretched rotated quad must report isSheared()", stretched.isSheared())
        assertTrue(stretched.containsPoint(stretched.centerX, stretched.centerY))
        // Point just outside the sheared edge must NOT be falsely inside
        val outsideX = stretched.pointAtX(0.5f, 1.35f)
        val outsideY = stretched.pointAtY(0.5f, 1.35f)
        assertFalse(stretched.containsPoint(outsideX, outsideY))

        val halfA = stretched.subQuad(0f, 0f, 0.45f, 1f)
        val halfB = stretched.subQuad(0.55f, 0f, 1f, 1f)
        val spanned = OcrQuad.enclosingSpan(listOf(halfA, halfB))
        assertEquals(stretched.tlX, spanned.tlX, 1.0f)
        assertEquals(stretched.brX, spanned.brX, 1.0f)
        assertEquals(stretched.brY, spanned.brY, 1.0f)
    }

    @Test
    fun selectionMenuAnchorCompactsTallVerticalSelectionsWithoutOverlappingGlyphs() {
        val screenW = 1080f
        val screenH = 1920f

        // 1. Standard horizontal line -> untouched full union rect
        val horiz = computeSelectionMenuAnchorRect(
            listOf(RectF(100f, 400f, 300f, 448f), RectF(300f, 400f, 600f, 448f)),
            screenW,
            screenH
        )
        assertEquals(Rect(100f, 400f, 600f, 448f), horiz)

        // 2. Tall vertical line with plenty of room above -> compact anchor at top end
        val verticalTopRoom = computeSelectionMenuAnchorRect(
            listOf(RectF(500f, 400f, 548f, 1500f)),
            screenW,
            screenH
        )
        assertTrue("Vertical anchor height ${verticalTopRoom.height} must be compact", verticalTopRoom.height <= screenH * 0.15f)
        assertEquals(400f, verticalTopRoom.top, 0.01f)

        // 3. Tall vertical line touching top edge but with room below -> preserve unionTop (< minToolbarRoom)
        //    so Android's FloatingToolbar cannot fit above and places itself cleanly below unionBottom (1200f).
        val verticalBottomRoom = computeSelectionMenuAnchorRect(
            listOf(RectF(500f, 30f, 548f, 1200f)),
            screenW,
            screenH
        )
        assertEquals(30f, verticalBottomRoom.top, 0.01f)
        assertEquals(1200f, verticalBottomRoom.bottom, 0.01f)

        // 4. Full-height vertical column touching both top & bottom -> shifted beside column into clear margin
        val fullHeightVertical = computeSelectionMenuAnchorRect(
            listOf(RectF(120f, 20f, 168f, 1900f)),
            screenW,
            screenH
        )
        assertTrue("Full-height vertical anchor must shift clear of column text", fullHeightVertical.left >= 175f)
        assertTrue("Full-height vertical anchor must stay compact", fullHeightVertical.height <= screenH * 0.15f)
    }

    @Test
    fun fallbackPageTextBuildsOrientedQuadsAndStripsPdfQuadMarkers() {
        val raw = """
            [PDF_BOX:0.1000,0.0500,0.6000,0.1000]Top Heading
            [PDF_QUAD:0.0800,0.7500,0.0800,0.2500,0.1300,0.2500,0.1300,0.7500]Y-Axis Title
        """.trimIndent()
        assertEquals("Top Heading\nY-Axis Title", stripBoundedNativeMarkers(raw))

        val (lines, chars) = buildFallbackCharsFromPageText(
            rawPageText = raw,
            bmpWidth = 1000,
            bmpHeight = 1000,
            isHexLayout = false,
            docWidth = 1000f,
            docHeight = 1000f
        )
        assertEquals(listOf("Top Heading", "Y-Axis Title"), lines.map { it.text })
        assertTrue("Heading must be horizontal", abs(lines[0].quad.angleDeg()) <= 1f)
        assertTrue("Vertical fallback line must be -90°, got ${lines[1].quad.angleDeg()}", abs(lines[1].quad.angleDeg() + 90f) <= 1f)

        val axisChars = chars.filter { it.lineIndex == 1 }
        assertEquals("Y-Axis Title".length, axisChars.size)
        assertTrue("First char 'Y' must be below last char 'e' along -90° reading axis", axisChars.first().quad.centerY > axisChars.last().quad.centerY + 200f)

        // Hit-test along the vertical quad must find 'Y' near the bottom of the vertical label
        val hitIdx = findCharIndexAt(105f, 735f, chars, maxDistance = 30f)
        assertTrue("Touch on vertical native PDF_QUAD char must hit", hitIdx >= 0)
        assertEquals("Y", chars[hitIdx].text)
    }

    @Test
    fun perspectiveTrapezoidHitTestingAndEnclosingSpanFollowTaper() {
        // Trapezoid: left height 60px at x=0, right height 30px at x=400
        val trap = OcrQuad(
            tlX = 0f, tlY = 0f,
            trX = 400f, trY = 15f,
            brX = 400f, brY = 45f,
            blX = 0f, blY = 60f
        )
        assertTrue("Trapezoid must report isPerspective()", trap.isPerspective())
        assertFalse("Axis-aligned rect must NOT report isPerspective()", OcrQuad.fromRectF(RectF(0f, 0f, 400f, 60f)).isPerspective())
        val obb = OcrQuad.fromObb(200f, 200f, 120f, 30f, 0.5f)
        assertFalse("OBB must NOT report isPerspective()", obb.isPerspective())

        // Inside both near and far ends
        assertTrue(trap.containsPoint(10f, 30f))
        assertTrue(trap.containsPoint(390f, 30f))
        // Inside AABB [0..400, 0..60] but ABOVE the narrow right end -> must be OUTSIDE!
        assertFalse(trap.containsPoint(390f, 5f))
        assertFalse(trap.containsPoint(390f, 55f))

        // Enclosing span of tapered sub-quads preserves perspective trapezoid shape
        val subQuads = listOf(
            trap.subQuad(0.0f, 0f, 0.25f, 1f),
            trap.subQuad(0.25f, 0f, 0.50f, 1f),
            trap.subQuad(0.50f, 0f, 0.75f, 1f),
            trap.subQuad(0.75f, 0f, 1.00f, 1f)
        )
        val span = OcrQuad.enclosingSpan(subQuads)
        assertTrue("Span of perspective sub-quads must preserve perspective", span.isPerspective())
        assertEquals(60f, kotlin.math.hypot(span.blX - span.tlX, span.blY - span.tlY), 0.5f)
        assertEquals(30f, kotlin.math.hypot(span.brX - span.trX, span.brY - span.trY), 0.5f)
    }

    @Test
    fun curvedCharQuadSequenceIsDetectedWhileStraightAndPerspectiveLinesStayNonCurved() {
        val straight = (0 until 6).map { i ->
            OcrQuad.fromRectF(RectF(50f + i * 30f, 100f, 80f + i * 30f, 132f))
        }
        assertFalse("Straight line must not trigger curved highlight path", isCurvedCharQuadSequence(straight))

        val arched = (0 until 7).map { i ->
            val deg = -24f + i * 8f
            val rad = (deg * PI / 180.0).toFloat()
            val cx = 200f + i * 45f
            val cy = 300f - kotlin.math.cos((deg * PI / 180.0).toFloat()) * 140f
            OcrQuad.fromObb(cx = cx, cy = cy, width = 32f, height = 34f, angleRad = rad)
        }
        assertTrue("Arched sequence of tangent quads must trigger smooth curved ribbon highlight", isCurvedCharQuadSequence(arched))
    }

    @Test
    fun rtlAndMixedBidiSelectionWordBoundariesCopyAndHandlesWorkAccurately() {
        val raw = """
            [PDF_BOX:0.1000,0.2000,0.9000,0.2600]שלום 2026 עולם
            [PDF_BOX:0.1000,0.3200,0.9000,0.3800]مرحبا 2026 العالم
        """.trimIndent()

        val (lines, chars) = buildFallbackCharsFromPageText(
            rawPageText = raw,
            bmpWidth = 1000,
            bmpHeight = 1000,
            isHexLayout = false,
            docWidth = 1000f,
            docHeight = 1000f
        )
        assertEquals(2, lines.size)
        assertTrue("Hebrew line must be marked RTL", lines[0].isRtl)
        assertTrue("Arabic line must be marked RTL", lines[1].isRtl)

        val hebChars = chars.filter { it.lineIndex == 0 }
        // First logical Hebrew char 'ש' must be visually near the right edge (~880), last 'ם' near left (~120)
        assertEquals("ש", hebChars.first().text)
        assertEquals("ם", hebChars.last().text)
        assertTrue("First logical RTL char must be visually right of last char", hebChars.first().quad.centerX > hebChars.last().quad.centerX + 500f)

        // Embedded LTR number "2026" inside RTL line stays left-to-right visually ('2' left of '6')
        val first2 = hebChars.first { it.text == "2" }
        val digit6 = hebChars.first { it.text == "6" }
        assertFalse("Embedded digits inside RTL line must keep LTR run flag", first2.isRtl)
        assertTrue("Digit '2' must be visually left of '6'", first2.quad.centerX < digit6.quad.centerX)

        // Tap on the rightmost Hebrew word -> selects logical "שלום"
        val hitRight = findCharIndexAt(hebChars[1].quad.centerX, hebChars[1].quad.centerY, chars, maxDistance = 30f)
        assertTrue(hitRight >= 0)
        val wordRange = findWordRangeAt(hitRight, chars)
        assertEquals("שלום", buildOcrSelectionText(chars, wordRange.first, wordRange.last))

        // Tap on "2026" -> selects "2026"
        val hitNum = findCharIndexAt(first2.quad.centerX, first2.quad.centerY, chars, maxDistance = 30f)
        val numRange = findWordRangeAt(hitNum, chars)
        assertEquals("2026", buildOcrSelectionText(chars, numRange.first, numRange.last))

        // Full RTL line selection anchors START handle on the RIGHT (br of first logical char) and END handle on the LEFT (bl of last logical char)
        val startHandle = orientedStartHandleAnchor(hebChars.first().quad, hebChars.first().isRtl)
        val endHandle = orientedEndHandleAnchor(hebChars.last().quad, hebChars.last().isRtl)
        assertTrue("RTL start handle ($startHandle) must sit visually right of end handle ($endHandle)", startHandle.x > endHandle.x + 600f)

        // Full Arabic line copy produces exact logical Unicode string
        val arStart = chars.indexOfFirst { it.lineIndex == 1 }
        val arEnd = chars.indexOfLast { it.lineIndex == 1 }
        assertEquals("مرحبا 2026 العالم", buildOcrSelectionText(chars, arStart, arEnd))
    }

    @Test
    fun splitLineQuadsIntoVisualRunsSplitsDisjointMixedBidiSelectionAndMergesContiguousSelection() {
        val raw = "[PDF_BOX:0.1000,0.2000,0.9000,0.2600]שלום 2026 עולם"
        val (_, chars) = buildFallbackCharsFromPageText(
            rawPageText = raw,
            bmpWidth = 1000,
            bmpHeight = 1000,
            isHexLayout = false,
            docWidth = 1000f,
            docHeight = 1000f
        )
        // Logical string: 0:ש 1:ל 2:ו 3:ם 4:' ' 5:2 6:0 7:2 8:6 9:' ' 10:ע 11:ו 12:ל 13:ם
        // Selecting logical 2..6 ("ום 20") skips unselected "26" visually sitting between them -> must split into 2 runs
        val crossRtlToLtr = chars.subList(2, 7)
        val crossRuns = splitLineQuadsIntoVisualRuns(crossRtlToLtr, crossRtlToLtr.map { it.quad })
        assertEquals("Disjoint mixed Bidi slice 'ום 20' must split into 2 separate visual runs", 2, crossRuns.size)
        val unselectedDigit6 = chars[8].quad
        for (run in crossRuns) {
            val span = OcrQuad.enclosingSpan(run)
            assertFalse(
                "Neither visual highlight run may paint over unselected digit '6'",
                span.containsPoint(unselectedDigit6.centerX, unselectedDigit6.centerY)
            )
        }

        // Selecting logical 7..11 ("26 עו") skips unselected "20" visually sitting between them -> must split into 2 runs
        val crossLtrToRtl = chars.subList(7, 12)
        val crossRuns2 = splitLineQuadsIntoVisualRuns(crossLtrToRtl, crossLtrToRtl.map { it.quad })
        assertEquals("Disjoint mixed Bidi slice '26 עו' must split into 2 separate visual runs", 2, crossRuns2.size)
        val unselectedDigit2 = chars[5].quad
        for (run in crossRuns2) {
            val span = OcrQuad.enclosingSpan(run)
            assertFalse(
                "Neither visual highlight run may paint over unselected digit '2'",
                span.containsPoint(unselectedDigit2.centerX, unselectedDigit2.centerY)
            )
        }

        // Selecting contiguous logical 0..8 ("שלום 2026") covers adjacent RTL + full LTR run -> merges cleanly into 1 visual run
        val contiguous = chars.subList(0, 9)
        val mergedRuns = splitLineQuadsIntoVisualRuns(contiguous, contiguous.map { it.quad })
        assertEquals("Visually adjacent RTL + full LTR run must merge into 1 seamless highlight", 1, mergedRuns.size)
    }

    @Test
    fun curvedGreenBannerWithWhiteHollowInteriorDetectsGreenInsteadOfChordCenter() {
        val w = 700
        val h = 360
        val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)

        // Rasterize a curved green arch band directly into bitmap pixels with a pure white hollow center underneath
        val cxArc = 350f
        val cyArc = 410f
        val radius = 300f
        val halfBand = 20f
        val greenPx = AndroidColor.rgb(24, 168, 75)
        val pixels = IntArray(w * h) { AndroidColor.WHITE }
        for (y in 0 until h) {
            val dy = y - cyArc
            for (x in 0 until w) {
                val dx = x - cxArc
                val dist = kotlin.math.hypot(dx, dy)
                if (abs(dist - radius) <= halfBand) {
                    val degFromTop = (kotlin.math.atan2(dx.toDouble(), (-dy).toDouble()) * 180.0 / PI).toFloat()
                    if (abs(degFromTop) <= 48f) {
                        pixels[y * w + x] = greenPx
                    }
                }
            }
        }
        bmp.setPixels(pixels, 0, w, 0, 0, w, h)

        // Build 9 tangent character quads sitting squarely along the green arch
        val chars = (0 until 9).map { i ->
            val deg = -44f + i * 11f
            val theta = ((-90f + deg) * PI / 180.0)
            val px = cxArc + (cos(theta) * radius).toFloat()
            val py = cyArc + (sin(theta) * radius).toFloat()
            val q = OcrQuad.fromObb(cx = px, cy = py, width = 32f, height = 32f, angleRad = (deg * PI / 180.0).toFloat())
            RecognizedCharUi(
                text = ('A' + i).toString(),
                lineIndex = 0,
                rect = q.boundingRectF(),
                normRect = RectF(q.boundingRectF().left / w, q.boundingRectF().top / h, q.boundingRectF().right / w, q.boundingRectF().bottom / h),
                quad = q,
                normQuad = OcrQuad(
                    q.tlX / w, q.tlY / h, q.trX / w, q.trY / h,
                    q.brX / w, q.brY / h, q.blX / w, q.blY / h
                )
            )
        }
        assertTrue(isCurvedCharQuadSequence(chars.map { it.quad }))
        // Confirm the straight chord alone fails on the white hollow center, proving curved sampling is required
        val chordSpan = OcrQuad.enclosingSpan(chars.map { it.quad })
        assertFalse("Straight chord passes through white hollow center", SelectionColors.isBitmapQuadGreen(bmp, chordSpan, expandByMargin = true))
        // detectGreenLineIndices must sample along the curved ribbon and detect green -> purple highlight
        val greenLines = detectGreenLineIndices(bmp, chars)
        assertTrue("Curved green banner must be detected as green even with white hollow interior", 0 in greenLines)
        bmp.recycle()
    }

    @Test
    fun frameTextSelectionHandleAtMatchesOrientedTeardropCentersAtMinus90AndRtl() {
        val state = FrameTextSelectionState()
        state.updatePlacement(androidx.compose.ui.geometry.Rect(0f, 0f, 1000f, 1000f))

        // Vertical -90° word (reading bottom-to-top)
        val verticalChars = (0 until 4).map { i ->
            val q = OcrQuad.fromObb(cx = 200f, cy = 700f - i * 36f, width = 32f, height = 34f, angleRad = (-PI / 2.0).toFloat())
            RecognizedCharUi(
                text = "VERT"[i].toString(),
                lineIndex = 0,
                rect = q.boundingRectF(),
                normRect = RectF(q.boundingRectF().left / 1000f, q.boundingRectF().top / 1000f, q.boundingRectF().right / 1000f, q.boundingRectF().bottom / 1000f),
                quad = q,
                normQuad = OcrQuad(
                    q.tlX / 1000f, q.tlY / 1000f, q.trX / 1000f, q.trY / 1000f,
                    q.brX / 1000f, q.brY / 1000f, q.blX / 1000f, q.blY / 1000f
                ),
                isRtl = false
            )
        }
        state.replaceChars(verticalChars)
        state.selectAll()
        val visRadius = 18f
        val startCenter = orientedStartHandleCenter(state.chars.first().quad, visRadius, isRtl = false)
        val endCenter = orientedEndHandleCenter(state.chars.last().quad, visRadius, isRtl = false)
        assertEquals(FrameTextSelectionState.HANDLE_START, state.handleAt(startCenter, radius = 48f, visualHandleRadiusPx = visRadius))
        assertEquals(FrameTextSelectionState.HANDLE_END, state.handleAt(endCenter, radius = 48f, visualHandleRadiusPx = visRadius))

        // RTL horizontal word (logical index 0 on the right, last on the left)
        val rtlChars = (0 until 4).map { i ->
            val left = 600f - i * 40f
            val q = OcrQuad.fromRectF(RectF(left, 300f, left + 36f, 340f))
            RecognizedCharUi(
                text = "שלום"[i].toString(),
                lineIndex = 0,
                rect = q.boundingRectF(),
                normRect = RectF(left / 1000f, 0.30f, (left + 36f) / 1000f, 0.34f),
                quad = q,
                normQuad = OcrQuad(
                    q.tlX / 1000f, q.tlY / 1000f, q.trX / 1000f, q.trY / 1000f,
                    q.brX / 1000f, q.brY / 1000f, q.blX / 1000f, q.blY / 1000f
                ),
                isRtl = true
            )
        }
        state.replaceChars(rtlChars)
        state.selectAll()
        val rtlStartCenter = orientedStartHandleCenter(state.chars.first().quad, visRadius, isRtl = true)
        val rtlEndCenter = orientedEndHandleCenter(state.chars.last().quad, visRadius, isRtl = true)
        assertTrue("RTL start handle center must be visually right of end handle center", rtlStartCenter.x > rtlEndCenter.x + 100f)
        assertEquals(FrameTextSelectionState.HANDLE_START, state.handleAt(rtlStartCenter, radius = 48f, visualHandleRadiusPx = visRadius))
        assertEquals(FrameTextSelectionState.HANDLE_END, state.handleAt(rtlEndCenter, radius = 48f, visualHandleRadiusPx = visRadius))
    }

    @Test
    fun verticalAndUpsideDownMenuAnchorClearsProtrudingOrientedTeardrops() {
        // Medium-height -90° vertical selection (~180px tall, below tall-vertical threshold)
        val verticalQuads = (0 until 5).map { i ->
            OcrQuad.fromObb(cx = 100f, cy = 700f - i * 36f, width = 32f, height = 34f, angleRad = (-PI / 2.0).toFloat())
        }
        val verticalRects = verticalQuads.map { it.boundingRectF() }
        val handleR = 24f
        val (hMinY, hMaxY) = computeOrientedHandlesVerticalBounds(
            startQuad = verticalQuads.first(),
            startIsRtl = false,
            endQuad = verticalQuads.last(),
            endIsRtl = false,
            handleRadiusPx = handleR
        )
        val anchorVert = computeSelectionMenuAnchorRect(verticalRects, 1080f, 2400f, hMinY, hMaxY)
        val endCenter = orientedEndHandleCenter(verticalQuads.last(), handleR, isRtl = false)
        val startCenter = orientedStartHandleCenter(verticalQuads.first(), handleR, isRtl = false)
        assertTrue("Menu anchor top (${anchorVert.top}) must clear upper -90° teardrop (${endCenter.y - handleR})", anchorVert.top < endCenter.y - handleR)
        assertTrue("Menu anchor bottom (${anchorVert.bottom}) must clear lower -90° teardrop (${startCenter.y + handleR})", anchorVert.bottom > startCenter.y + handleR)
        assertEquals("Horizontal left edge must stay aligned to text", verticalRects.minOf { it.left }, anchorVert.left, 0.01f)

        // Upside-down 180° selection: teardrops protrude UPWARD above the text
        val upsideDownQuads = (0 until 4).map { i ->
            OcrQuad.fromObb(cx = 500f - i * 36f, cy = 600f, width = 32f, height = 34f, angleRad = PI.toFloat())
        }
        val upsideDownRects = upsideDownQuads.map { it.boundingRectF() }
        val (uMinY, uMaxY) = computeOrientedHandlesVerticalBounds(
            startQuad = upsideDownQuads.first(),
            startIsRtl = false,
            endQuad = upsideDownQuads.last(),
            endIsRtl = false,
            handleRadiusPx = handleR
        )
        val anchor180 = computeSelectionMenuAnchorRect(upsideDownRects, 1080f, 2400f, uMinY, uMaxY)
        val start180Center = orientedStartHandleCenter(upsideDownQuads.first(), handleR, isRtl = false)
        assertTrue("Menu anchor top (${anchor180.top}) must clear 180° upward teardrop (${start180Center.y - handleR})", anchor180.top < start180Center.y - handleR)
    }

    @Test
    fun reflectedQuadsMixedBidiPerspectiveSpan270ArchAndPixelGreenSamplingWork() {
        // 1. Reflected orthogonal quad (det < 0, e.g. SVG scale(-1, 1)): containsPoint & enclosingSpan must preserve reflection
        val reflA = OcrQuad(200f, 100f, 150f, 100f, 150f, 140f, 200f, 140f)
        val reflB = OcrQuad(150f, 100f, 100f, 100f, 100f, 140f, 150f, 140f)
        assertTrue("Center of reflected quad must be inside", reflA.containsPoint(175f, 120f))
        assertFalse("Point above reflected quad must be outside", reflA.containsPoint(175f, 80f))
        val reflSpan = OcrQuad.enclosingSpan(listOf(reflA, reflB))
        assertTrue("Enclosing span of reflected quads must contain midpoint", reflSpan.containsPoint(150f, 120f))
        assertFalse("Enclosing span of reflected quads must exclude point above", reflSpan.containsPoint(150f, 80f))

        // 2. Mixed-Bidi perspective quads where first/last are NOT the visual endpoints must still cover full trapezoid
        val trap = OcrQuad(0f, 0f, 400f, 15f, 400f, 45f, 0f, 60f)
        val q0 = trap.subQuad(0.0f, 0f, 0.25f, 1f)
        val q1 = trap.subQuad(0.25f, 0f, 0.50f, 1f)
        val q2 = trap.subQuad(0.50f, 0f, 0.75f, 1f)
        val q3 = trap.subQuad(0.75f, 0f, 1.00f, 1f)
        val shuffledSpan = OcrQuad.enclosingSpan(listOf(q2, q3, q0, q1))
        assertTrue("Shuffled perspective quads must preserve perspective trapezoid", shuffledSpan.isPerspective())
        assertEquals(0f, shuffledSpan.tlX, 1f)
        assertEquals(400f, shuffledSpan.trX, 1f)

        // 3. 270° circular seal arch: LTR order stays intact, RTL reversed order reverses cleanly
        val arch270 = (0 until 13).map { i ->
            val deg = -135f + i * 22.5f
            val theta = ((-90f + deg) * PI / 180.0)
            val cx = 300f + (cos(theta) * 180.0).toFloat()
            val cy = 300f + (sin(theta) * 180.0).toFloat()
            OcrQuad.fromObb(cx = cx, cy = cy, width = 26f, height = 28f, angleRad = (deg * PI / 180.0).toFloat())
        }
        val orderedLtr = orderCurvedRibbonQuads(arch270)
        assertEquals("270° LTR arch must NOT reverse", arch270.first(), orderedLtr.first())
        val orderedRtl = orderCurvedRibbonQuads(arch270.asReversed())
        assertEquals("270° RTL arch must reverse to visual TL->TR order", arch270.first(), orderedRtl.first())

        // 4. Pixel-space green sampling via collectBitmapSelectionSampleQuads must NOT collapse diagonal normalized quads into AABB
        val bmp = Bitmap.createBitmap(300, 300, Bitmap.Config.ARGB_8888)
        try {
            val px = IntArray(300 * 300) { idx ->
                val x = idx % 300
                val y = idx / 300
                if (abs(y - x) <= 24) AndroidColor.WHITE else 0xFF22C55E.toInt()
            }
            bmp.setPixels(px, 0, 300, 0, 0, 300, 300)
            val diagChars = (0 until 6).map { i ->
                val t = 60f + i * 32f
                val q = OcrQuad.fromObb(cx = t, cy = t, width = 28f, height = 24f, angleRad = (45.0 * PI / 180.0).toFloat())
                RecognizedCharUi(
                    text = ('A' + i).toString(),
                    lineIndex = 0,
                    rect = q.boundingRectF(),
                    normRect = RectF(q.boundingRectF().left / 300f, q.boundingRectF().top / 300f, q.boundingRectF().right / 300f, q.boundingRectF().bottom / 300f),
                    quad = q,
                    normQuad = OcrQuad(q.tlX / 300f, q.tlY / 300f, q.trX / 300f, q.trY / 300f, q.brX / 300f, q.brY / 300f, q.blX / 300f, q.blY / 300f)
                )
            }
            val sampleQuads = collectBitmapSelectionSampleQuads(diagChars, RectF(0f, 0f, 300f, 300f))
            assertFalse(
                "Diagonal white stripe on green canvas must NOT falsely report green via [0..1] AABB collapse",
                SelectionColors.isBitmapQuadsGreen(bmp, sampleQuads, expandByMargin = true)
            )
        } finally {
            bmp.recycle()
        }
    }

    @Test
    fun perspectiveVanishingLineRejectionNearClosedSealLandscapeAnchorAndViewportZoomWork() {
        // 1. Point beyond perspective vanishing line must NEVER falsely satisfy containsPoint()
        val trap = OcrQuad(0f, 0f, 200f, 10f, 200f, 20f, 0f, 30f)
        assertTrue("Center of perspective trapezoid must be inside", trap.containsPoint(100f, 15f))
        assertFalse("Point past vanishing line (5000, 15) must return false", trap.containsPoint(5000f, 15f))
        assertFalse("Point on vanishing line (300, 15) must return false", trap.containsPoint(300f, 15f))

        // 2. Mixed-height upright quads must NOT clip tall middle glyph via false trapezoid fit
        val mixedQuads = listOf(
            OcrQuad.fromRectF(RectF(0f, 10f, 30f, 30f)),   // h=20
            OcrQuad.fromRectF(RectF(32f, 0f, 70f, 36f)),   // tall h=36 protruding above & below!
            OcrQuad.fromRectF(RectF(72f, 12f, 100f, 27f))  // h=15
        )
        val mixedSpan = OcrQuad.enclosingSpan(mixedQuads)
        assertTrue("Enclosing span must contain top of tall middle glyph", mixedSpan.containsPoint(50f, 1f, marginV = 1f))
        assertTrue("Enclosing span must contain bottom of tall middle glyph", mixedSpan.containsPoint(50f, 35f, marginV = 1f))

        // 3. Near-closed 330° circular seal (chord < 10px) must STILL be detected as curved
        val seal330 = (0 until 12).map { i ->
            val deg = -165f + i * 30f
            val theta = ((-90f + deg) * PI / 180.0)
            val cx = 200f + (cos(theta) * 80.0).toFloat()
            val cy = 200f + (sin(theta) * 80.0).toFloat()
            OcrQuad.fromObb(cx = cx, cy = cy, width = 20f, height = 18f, angleRad = (deg * PI / 180.0).toFloat())
        }
        assertTrue("Near-closed 330° circular seal must report isCurvedCharQuadSequence=true", isCurvedCharQuadSequence(seal330))

        // 4. Landscape screen (1920x600) vertical selection with <168px top/bottom margin shifts clear beside column
        val landscapeAnchor = computeSelectionMenuAnchorRect(
            rects = listOf(RectF(100f, 110f, 148f, 520f)),
            viewportW = 1920f,
            viewportH = 600f
        )
        assertTrue(
            "Landscape vertical anchor must shift well clear of column [100..148], got left=${landscapeAnchor.left}",
            landscapeAnchor.left >= 250f
        )

        // 5. FrameTextSelectionState with zoomed placement must use true viewport bounds for selectionBounds()
        val state = FrameTextSelectionState()
        state.updatePlacement(Rect(-500f, -500f, 2500f, 2500f), viewportW = 1080f, viewportH = 1920f)
        val normLine = (0 until 6).map { i ->
            val l = 0.25f
            val t = 0.20f + i * 0.08f
            val r = 0.27f
            val b = t + 0.07f
            val nq = OcrQuad.fromRectF(RectF(l, t, r, b))
            RecognizedCharUi(
                text = ('A' + i).toString(),
                lineIndex = 0,
                rect = RectF(l, t, r, b),
                normRect = RectF(l, t, r, b),
                quad = nq,
                normQuad = nq
            )
        }
        state.replaceChars(normLine)
        state.selectAll()
        val menuRect = state.selectionBounds()
        org.junit.Assert.assertNotNull(menuRect)
        assertTrue("Menu anchor bottom (${menuRect!!.bottom}) must stay clamped inside true 1920px viewport", menuRect.bottom <= 1920f)
    }
}
