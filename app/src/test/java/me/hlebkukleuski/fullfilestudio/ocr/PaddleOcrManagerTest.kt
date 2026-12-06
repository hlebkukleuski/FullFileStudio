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

package me.hlebkukleuski.fullfilestudio.ocr

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Typeface
import android.util.Base64
import android.webkit.WebView
import androidx.test.core.app.ApplicationProvider
import java.io.ByteArrayOutputStream
import java.util.Locale
import kotlin.math.abs
import kotlinx.coroutines.runBlocking
import me.hlebkukleuski.fullfilestudio.core.engine.DocumentSession
import me.hlebkukleuski.fullfilestudio.ui.viewer.HtmlViewerController
import me.hlebkukleuski.fullfilestudio.ui.viewer.ImageAnchorMeta
import me.hlebkukleuski.fullfilestudio.ui.viewer.collectDocumentSearchMatches
import me.hlebkukleuski.fullfilestudio.ui.viewer.extractHtmlEmbeddedDataImages
import me.hlebkukleuski.fullfilestudio.ui.viewer.projectNormRectToScreen
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35])
class PaddleOcrManagerTest {

    private data class DrawnLine(val text: String, val left: Float, val baseline: Float, val textSize: Float)

    private val pageWidth = 1400
    private val pageHeight = 900

    private fun textPaint(textSize: Float): Paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.BLACK
        this.textSize = textSize
        typeface = Typeface.SANS_SERIF
    }

    private fun renderPage(
        lines: List<DrawnLine>,
        background: Int = Color.WHITE,
        foreground: Int = Color.BLACK,
        typeface: Typeface = Typeface.SANS_SERIF
    ): Bitmap {
        val bitmap = Bitmap.createBitmap(pageWidth, pageHeight, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        canvas.drawColor(background)
        for (line in lines) {
            val paint = textPaint(line.textSize)
            paint.color = foreground
            paint.typeface = typeface
            canvas.drawText(line.text, line.left, line.baseline, paint)
        }
        return bitmap
    }

    private fun recognizedTexts(lines: List<DrawnLine>, bitmap: Bitmap = renderPage(lines)): List<String> =
        recognize(bitmap).lines.map { it.text }

    private fun recognize(
        bitmap: Bitmap,
        hint: String = "",
        zoomPermille: Int = 1000,
        tileX: Int = 0,
        tileY: Int = 0,
        languageCode: String = "en"
    ): OcrResultPayload = runBlocking {
        PaddleOcrManager.recognize(
            bitmap = bitmap,
            pageTextHint = hint,
            zoomPermille = zoomPermille,
            tileX = tileX,
            tileY = tileY,
            docWidth = pageWidth.toFloat(),
            docHeight = pageHeight.toFloat(),
            preferredLanguageCode = languageCode
        )
    }

    private fun pdfBoxHint(line: DrawnLine): String {
        val paint = textPaint(line.textSize)
        val metrics = paint.fontMetrics
        val left = line.left / pageWidth
        val right = (line.left + paint.measureText(line.text)) / pageWidth
        val top = (line.baseline + metrics.ascent) / pageHeight
        val bottom = (line.baseline + metrics.descent) / pageHeight
        return String.format(Locale.US, "[PDF_BOX:%.4f,%.4f,%.4f,%.4f]%s", left, top, right, bottom, line.text)
    }

    private fun assertCharsFollowGlyphs(
        line: DrawnLine,
        chars: List<OcrRecognizedChar>,
        scale: Float,
        shiftX: Float,
        typeface: Typeface = Typeface.SANS_SERIF
    ) {
        val paint = textPaint(line.textSize)
        paint.typeface = typeface
        val graphemes = PaddleOcrManager.splitIntoGraphemes(line.text)
        assertEquals(line.text, graphemes.size, chars.size)
        val tolerance = line.textSize * scale * 0.30f
        var consumed = 0
        for (i in graphemes.indices) {
            val expectedLeft = (line.left + paint.measureText(line.text, 0, consumed)) * scale - shiftX
            consumed += graphemes[i].length
            val expectedRight = (line.left + paint.measureText(line.text, 0, consumed)) * scale - shiftX
            val rect = chars[i].rect
            assertEquals(graphemes[i], chars[i].text)
            if (graphemes[i].isBlank()) continue
            assertTrue(
                "${line.text} [$i] '${graphemes[i]}' left ${rect.left} vs $expectedLeft",
                abs(rect.left - expectedLeft) <= tolerance
            )
            assertTrue(
                "${line.text} [$i] '${graphemes[i]}' right ${rect.right} vs $expectedRight",
                abs(rect.right - expectedRight) <= tolerance
            )
            if (i > 0) {
                assertTrue("${line.text} [$i] overlaps previous", rect.left >= chars[i - 1].rect.left)
            }
        }
    }

    @Before
    fun setUp() {
        runBlocking { PaddleOcrManager.initialize(ApplicationProvider.getApplicationContext<Context>()) }
    }

    @After
    fun tearDown() {
        PaddleOcrManager.release()
    }

    @Test
    fun recognizesRussianPolishGermanAndEnglishRasterLines() {
        val lines = listOf(
            DrawnLine("Съешь ещё этих мягких французских булок", 60f, 120f, 44f),
            DrawnLine("Zażółć gęślą jaźń i wypij trochę", 60f, 260f, 44f),
            DrawnLine("Über Straße größer façade", 60f, 400f, 44f),
            DrawnLine("The quick brown fox jumps over 1234", 60f, 540f, 44f),
            DrawnLine("Договор № 17 от 05.03.2024 г. Москва", 60f, 680f, 44f)
        )

        assertEquals(lines.map { it.text }, recognizedTexts(lines))
    }

    @Test
    fun recognizesTextFromSmallToHeadlineSizes() {
        for (textSize in listOf(14f, 20f, 28f, 44f, 60f, 80f, 96f)) {
            val lines = listOf(
                DrawnLine("Съешь ещё этих", 60f, 200f, textSize),
                DrawnLine("The quick brown fox jumps", 60f, 500f, textSize)
            )

            assertEquals("text size $textSize", lines.map { it.text }, recognizedTexts(lines))
        }
    }

    @Test
    fun recognizesLightTextOnDarkBackground() {
        val lines = listOf(
            DrawnLine("Тёмная тема: белый текст", 60f, 200f, 40f),
            DrawnLine("Dark theme light text 2024", 60f, 400f, 40f)
        )
        val bitmap = renderPage(lines, background = Color.rgb(22, 23, 30), foreground = Color.rgb(232, 235, 244))

        assertEquals(lines.map { it.text }, recognizedTexts(lines, bitmap))
    }

    @Test
    fun keepsTightParagraphLinesSeparate() {
        val texts = listOf(
            "Первая строка плотного абзаца текста,",
            "вторая строка идёт сразу под ней,",
            "третья строка завершает абзац.",
            "Zwykły akapit po polsku: żółw i gęś.",
            "Druga linia tego samego akapitu."
        )
        val lines = texts.mapIndexed { i, text -> DrawnLine(text, 80f, 120f + i * 38f, 30f) }

        assertEquals(texts, recognizedTexts(lines))
    }

    @Test
    fun readsTableColumnsAsSeparateCellsColumnByColumn() {
        val lines = ArrayList<DrawnLine>()
        for (row in 0 until 4) {
            lines.add(DrawnLine("Товар номер ${row + 1}", 80f, 150f + row * 70f, 28f))
            lines.add(DrawnLine("${(row + 1) * 1250},00 руб.", 760f, 150f + row * 70f, 28f))
        }

        assertEquals(
            listOf(
                "Товар номер 1", "Товар номер 2", "Товар номер 3", "Товар номер 4",
                "1250,00 руб.", "2500,00 руб.", "3750,00 руб.", "5000,00 руб."
            ),
            recognizedTexts(lines)
        )
    }

    @Test
    fun recognizesSerifAndMonospaceTypefaces() {
        val serif = listOf(
            DrawnLine("Глава 1. Введение в предмет", 60f, 200f, 36f),
            DrawnLine("The quick brown fox jumps", 60f, 320f, 36f)
        )
        assertEquals(serif.map { it.text }, recognizedTexts(serif, renderPage(serif, typeface = Typeface.SERIF)))

        val mono = listOf(DrawnLine("val total = items.sum() // 42", 60f, 200f, 36f))
        assertEquals(mono.map { it.text }, recognizedTexts(mono, renderPage(mono, typeface = Typeface.MONOSPACE)))
    }

    @Test
    fun wordsInMixedCyrillicAndLatinLinesKeepTheirOwnScript() {
        val lines = listOf(DrawnLine("Счёт на оплату Invoice total 1500 USD", 60f, 200f, 34f))

        assertEquals(lines.map { it.text }, recognizedTexts(lines))
    }

    @Test
    fun rasterCharacterBoxesFollowTheRenderedGlyphs() {
        for (typeface in listOf(Typeface.SANS_SERIF, Typeface.SERIF)) {
            for (textSize in listOf(18f, 30f, 48f)) {
                val lines = listOf(
                    DrawnLine("Съешь ещё этих мягких французских булок", 70f, 150f, textSize),
                    DrawnLine("The quick brown fox jumps over 1234", 70f, 330f, textSize),
                    DrawnLine("Zażółć gęślą jaźń i wypij trochę", 70f, 510f, textSize),
                    DrawnLine("Договор № 17 от 05.03.2024 г.", 70f, 690f, textSize)
                )
                val payload = recognize(renderPage(lines, typeface = typeface))

                assertEquals(lines.map { it.text }, payload.lines.map { it.text })
                for (lineIndex in lines.indices) {
                    assertCharsFollowGlyphs(
                        lines[lineIndex],
                        payload.chars.filter { it.lineIndex == lineIndex },
                        1f,
                        0f,
                        typeface
                    )
                }
            }
        }
    }

    @Test
    fun pdfNativeLinesGetCharacterBoxesOnTheRenderedGlyphs() {
        val lines = listOf(
            DrawnLine("Hello wide world", 100f, 200f, 48f),
            DrawnLine("Миру мир и труд", 100f, 400f, 48f)
        )
        val payload = recognize(renderPage(lines), hint = lines.joinToString("\n") { pdfBoxHint(it) })

        assertEquals(lines.map { it.text }, payload.lines.map { it.text })
        for (lineIndex in lines.indices) {
            assertCharsFollowGlyphs(lines[lineIndex], payload.chars.filter { it.lineIndex == lineIndex }, 1f, 0f)
        }
    }

    @Test
    fun pdfNativeLineRunningPastTheBufferKeepsItsTrueExtent() {
        val line = DrawnLine("Zoomed line that leaves the visible buffer", 100f, 450f, 40f)
        val zoom = 2f
        val tileX = 300
        val zoomedBitmap = Bitmap.createBitmap(pageWidth, pageHeight, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(zoomedBitmap)
        canvas.drawColor(Color.WHITE)
        val originX = (pageWidth - pageWidth * zoom) / 2f - tileX
        val originY = (pageHeight - pageHeight * zoom) / 2f
        canvas.translate(originX, originY)
        canvas.scale(zoom, zoom)
        canvas.drawText(line.text, line.left, line.baseline, textPaint(line.textSize))

        val payload = recognize(zoomedBitmap, hint = pdfBoxHint(line), zoomPermille = 2000, tileX = tileX)

        assertEquals(listOf(line.text), payload.lines.map { it.text })
        val chars = payload.chars
        val expectedLeft = line.left * zoom + originX
        val expectedRight = (line.left + textPaint(line.textSize).measureText(line.text)) * zoom + originX
        assertTrue("line must start left of the buffer, was $expectedLeft", expectedLeft < 0f)
        assertTrue(abs(chars.first().rect.left - expectedLeft) <= 6f)
        assertTrue(abs(chars.last().rect.right - expectedRight) <= 6f)
        assertCharsFollowGlyphs(line, chars, zoom, -originX)
    }

    @Test
    fun hybridPdfPageKeepsNativeAndRasterLinesInReadingOrder() {
        val nativeTop = DrawnLine("Native heading text", 100f, 150f, 48f)
        val rasterMiddle = DrawnLine("Скан печати организации", 100f, 430f, 48f)
        val nativeBottom = DrawnLine("Native footer text", 100f, 720f, 48f)
        val bitmap = renderPage(listOf(nativeTop, rasterMiddle, nativeBottom))
        val hint = pdfBoxHint(nativeBottom) + "\n" + pdfBoxHint(nativeTop)

        val payload = recognize(bitmap, hint = hint)

        assertEquals(listOf(nativeTop.text, rasterMiddle.text, nativeBottom.text), payload.lines.map { it.text })
        assertEquals(listOf(0, 1, 2), payload.chars.map { it.lineIndex }.distinct())
    }

    @Test
    fun unpositionedPageHintNeverOverridesActualNeuralRecognition() {
        val drawn = listOf(
            DrawnLine("Hello visual scan line", 100f, 250f, 48f),
            DrawnLine("Second rasterized row", 100f, 500f, 48f)
        )
        val unrelatedHint = "Completely unrelated hint paragraph one\nUnrelated hint paragraph two"

        val payload = recognize(renderPage(drawn), hint = unrelatedHint)

        assertEquals(drawn.map { it.text }, payload.lines.map { it.text })

        val blankBitmap = Bitmap.createBitmap(pageWidth, pageHeight, Bitmap.Config.ARGB_8888).apply {
            eraseColor(Color.WHITE)
        }
        val blankPayload = recognize(blankBitmap, hint = unrelatedHint)
        assertTrue("Blank image must never fabricate OCR bounding boxes from hint text", blankPayload.lines.isEmpty())
        assertTrue(blankPayload.chars.isEmpty())
    }

    @Test
    fun recognitionThatAgreesWithNativePageTextIsKept() {
        val drawn = listOf(
            DrawnLine("Первая строка настоящего текста", 100f, 250f, 48f),
            DrawnLine("Вторая строка этого документа", 100f, 500f, 48f)
        )

        val payload = recognize(renderPage(drawn), hint = drawn.joinToString("\n") { it.text })

        assertEquals(drawn.map { it.text }, payload.lines.map { it.text })
        val firstLineChars = payload.chars.filter { it.lineIndex == 0 }
        val inkRight = drawn[0].left + textPaint(48f).measureText(drawn[0].text)
        assertTrue(abs(firstLineChars.last().rect.right - inkRight) <= 20f)
    }

    @Test
    fun homoglyphsInsideOneWordAreNormalizedOnlyWhenOneScriptIsUnambiguous() {
        assertEquals("оплату", PaddleOcrManager.normalizeIntraWordHomoglyphs("oплатy"))
        assertEquals("Москва", PaddleOcrManager.normalizeIntraWordHomoglyphs("Mocква"))
        assertEquals("Invoice", PaddleOcrManager.normalizeIntraWordHomoglyphs("Invоiсе"))
        assertEquals("infо@ехатрlе.com", PaddleOcrManager.normalizeIntraWordHomoglyphs("infо@ехатрlе.com"))
        assertEquals("Привет", PaddleOcrManager.normalizeIntraWordHomoglyphs("Привет"))
        assertEquals("Hello", PaddleOcrManager.normalizeIntraWordHomoglyphs("Hello"))
    }

    @Test
    fun antiHallucinationArbitrationHomoglyphsAndNormalizedGeometryMappingBehaveConsistently() {
        val whiteBmp = Bitmap.createBitmap(200, 160, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.WHITE) }
        val inkBmp = Bitmap.createBitmap(200, 160, Bitmap.Config.ARGB_8888).apply {
            eraseColor(Color.WHITE)
            Canvas(this).drawText("Valid line", 14f, 52f, textPaint(26f))
        }
        val box = Rect(10, 20, 180, 58)
        assertFalse(
            "Pure white background crop must fail contrast gate",
            PaddleOcrManager.isPlausibleRecognizedLine(
                "Ghost text",
                CtcDecodeResult("Ghost text", emptyList(), 10, 0.92f, 0.92f, RecHeadKind.LATIN),
                box,
                whiteBmp
            )
        )
        assertFalse(
            "Degenerate repeated punctuation run must be rejected",
            PaddleOcrManager.isPlausibleRecognizedLine(
                "-----",
                CtcDecodeResult("-----", emptyList(), 10, 0.92f, 0.92f, RecHeadKind.LATIN),
                box,
                inkBmp
            )
        )
        assertTrue(
            PaddleOcrManager.isPlausibleRecognizedLine(
                "Valid line",
                CtcDecodeResult("Valid line", emptyList(), 10, 0.85f, 0.85f, RecHeadKind.LATIN),
                box,
                inkBmp
            )
        )
        whiteBmp.recycle()
        inkBmp.recycle()

        val cyrRubScore = PaddleOcrManager.computeScriptArbitrationScore(
            text = "3750,00 руб.",
            avgMarginalConfidence = 0.82f,
            headKind = RecHeadKind.CYRILLIC_ESLAV,
            counterpartText = "3750,00 pyá.",
            counterpartConfidence = 0.85f
        )
        val latPseudoScore = PaddleOcrManager.computeScriptArbitrationScore(
            text = "3750,00 pyá.",
            avgMarginalConfidence = 0.85f,
            headKind = RecHeadKind.LATIN,
            counterpartText = "3750,00 руб.",
            counterpartConfidence = 0.82f
        )
        assertTrue("Cyrillic руб. ($cyrRubScore) must outscore Latin pyá. ($latPseudoScore)", cyrRubScore > latPseudoScore)

        val latReportScore = PaddleOcrManager.computeScriptArbitrationScore(
            text = "Monthly Report",
            avgMarginalConfidence = 0.90f,
            headKind = RecHeadKind.LATIN,
            counterpartText = "Моnthlу Rероrt",
            counterpartConfidence = 0.86f
        )
        val cyrPseudoScore = PaddleOcrManager.computeScriptArbitrationScore(
            text = "Моnthlу Rероrt",
            avgMarginalConfidence = 0.86f,
            headKind = RecHeadKind.CYRILLIC_ESLAV,
            counterpartText = "Monthly Report",
            counterpartConfidence = 0.90f
        )
        assertTrue("Pure English phrase must outscore Cyrillic head ($latReportScore > $cyrPseudoScore)", latReportScore > cyrPseudoScore)

        val cyrLexicon = setOf("оплату", "руб.", "окно")
        assertEquals("оплату", normalizeHomoglyphsToTargetScript("oплатy", cyrLexicon))
        assertEquals("100", normalizeHomoglyphsToTargetScript("100", cyrLexicon))
        assertEquals("Окно", normalizeHomoglyphsToTargetScript("0кно", cyrLexicon))

        val projected = projectNormRectToScreen(
            normRect = RectF(0.25f, 0.5f, 0.75f, 1.0f),
            livePageBoundsBuf = RectF(20f, 40f, 120f, 240f),
            screenScaleX = 2f,
            screenScaleY = 1.5f,
            screenOffsetX = 10f,
            screenOffsetY = -5f
        )
        assertEquals(100f, projected.left, 0.01f)
        assertEquals(205f, projected.top, 0.01f)
        assertEquals(200f, projected.right, 0.01f)
        assertEquals(355f, projected.bottom, 0.01f)
    }

    @Test
    fun unmaskedInkThresholdLocalBoxMaskingHtmlDataImagesAndRasterHybridSearchWork() {
        val sparseBmp = Bitmap.createBitmap(200, 160, Bitmap.Config.ARGB_8888).apply {
            eraseColor(Color.WHITE)
            val paint = Paint().apply {
                color = Color.BLACK
                strokeWidth = 6f
            }
            Canvas(this).drawLine(20f, 30f, 150f, 30f, paint)
        }
        assertTrue("Threshold >= 18 hits must detect unmasked foreground stroke", hasUnmaskedForegroundInk(sparseBmp, emptyList()))
        assertFalse(
            "Masking the stroke box must clear unmasked ink detection",
            hasUnmaskedForegroundInk(sparseBmp, listOf(Rect(14, 22, 156, 38)))
        )
        sparseBmp.recycle()

        val twoTone = Bitmap.createBitmap(200, 160, Bitmap.Config.ARGB_8888)
        val c = Canvas(twoTone)
        val leftColor = Color.rgb(208, 232, 255)
        val rightColor = Color.rgb(255, 248, 192)
        c.drawRect(0f, 0f, 100f, 160f, Paint().apply { color = leftColor })
        c.drawRect(100f, 0f, 200f, 160f, Paint().apply { color = rightColor })
        c.drawRect(20f, 40f, 60f, 80f, Paint().apply { color = Color.BLACK })
        c.drawRect(130f, 40f, 170f, 80f, Paint().apply { color = Color.BLACK })
        val masked = createMaskedBitmapCopy(twoTone, listOf(Rect(20, 40, 60, 80), Rect(130, 40, 170, 80)))!!
        assertEquals(leftColor, masked.getPixel(40, 60))
        assertEquals(rightColor, masked.getPixel(150, 60))
        twoTone.recycle()
        masked.recycle()

        val icon = Bitmap.createBitmap(24, 24, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.DKGRAY) }
        val pngBytes = ByteArrayOutputStream().also { icon.compress(Bitmap.CompressFormat.PNG, 100, it) }.toByteArray()
        icon.recycle()
        val b64 = Base64.encodeToString(pngBytes, Base64.NO_WRAP)
        val html = "<html><body><img src=\"data:image/png;base64,$b64\"><img src=\"data:image/png;base64,!!!\"></body></html>"
        val extracted = extractHtmlEmbeddedDataImages(html)
        assertEquals(1, extracted.size)
        assertEquals(24, extracted[0].width)
        assertEquals(24, extracted[0].height)
        extracted.forEach { it.recycle() }

        val rasterSession = object : DocumentSession {
            override val pageCount: Int = 2
            override fun getPageText(pageIndex: Int): String = if (pageIndex == 0) "" else "Native Header"
            override fun close() {}
        }
        val rasterMatches = runBlocking {
            collectDocumentSearchMatches(
                query = "Invoice",
                useReflowLayout = false,
                fullReflowText = "",
                viewportPageRanges = emptyList(),
                totalPages = 2,
                isHexSession = false,
                session = rasterSession,
                pageOcrProvider = { idx -> if (idx == 0) "Scanned Invoice 42" else "" },
                includeHybridRasterSearch = false
            )
        }
        assertEquals(1, rasterMatches.size)
        assertEquals(0, rasterMatches[0].pageIndex)
        assertEquals("Invoice", rasterMatches[0].matchedText)

        val hybridMatches = runBlocking {
            collectDocumentSearchMatches(
                query = "Raster Stamp",
                useReflowLayout = false,
                fullReflowText = "",
                viewportPageRanges = emptyList(),
                totalPages = 2,
                isHexSession = false,
                session = rasterSession,
                pageOcrProvider = { idx -> if (idx == 1) "Native Header\nRaster Stamp 99" else "" },
                includeHybridRasterSearch = true
            )
        }
        assertEquals(1, hybridMatches.size)
        assertEquals(1, hybridMatches[0].pageIndex)
        assertEquals("Raster Stamp", hybridMatches[0].matchedText)

        val reflowMatches = runBlocking {
            collectDocumentSearchMatches(
                query = "Diagram Label",
                useReflowLayout = true,
                fullReflowText = "Body paragraph",
                viewportPageRanges = listOf(0..14),
                totalPages = 1,
                isHexSession = false,
                session = rasterSession,
                reflowIllustrationAnchors = listOf(ImageAnchorMeta(charOffsetInCleanText = 4, imageIndex = 0)),
                reflowIllustrationOcrProvider = { idx -> if (idx == 0) "Diagram Label 7" else "" }
            )
        }
        assertEquals(1, reflowMatches.size)
        assertEquals("OCR • #1", reflowMatches[0].customBadge)

        val htmlController = HtmlViewerController()
        assertEquals(null, runBlocking { htmlController.captureRenderedSnapshot() })
        val webView = object : WebView(ApplicationProvider.getApplicationContext<Context>()) {
            override fun draw(canvas: Canvas) {
                canvas.drawRect(80f, 80f, 240f, 240f, Paint().apply { color = Color.BLUE })
            }
        }
        webView.left = 0
        webView.top = 0
        webView.right = 480
        webView.bottom = 320
        assertEquals(480, webView.width)
        assertEquals(320, webView.height)
        htmlController.attach(webView)
        val snap = runBlocking { htmlController.captureRenderedSnapshot(maxDim = 300) }
        assertTrue(
            "Attached sized WebView must produce a scaled snapshot bitmap (was ${snap?.width}x${snap?.height})",
            snap != null && snap.width == 300 && snap.height == 200
        )
        assertEquals(Color.BLUE, snap!!.getPixel(100, 100))
        assertEquals(Color.WHITE, snap.getPixel(2, 2))
        snap.recycle()
        htmlController.attach(null)
    }
}
