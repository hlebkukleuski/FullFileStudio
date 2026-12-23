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
import java.io.File
import java.util.Locale
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.sin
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
            hasUnmaskedForegroundInk(sparseBmp, listOf(OcrQuad.fromRect(Rect(14, 22, 156, 38))))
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
        val masked = createMaskedBitmapCopy(twoTone, listOf(OcrQuad.fromRect(Rect(20, 40, 60, 80)), OcrQuad.fromRect(Rect(130, 40, 170, 80))))!!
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

    private fun renderRotatedLineBitmap(
        lines: List<Triple<String, Pair<Float, Float>, Pair<Float, Float>>>,
        background: Int = Color.WHITE,
        foreground: Int = Color.BLACK
    ): Bitmap {
        val bitmap = Bitmap.createBitmap(pageWidth, pageHeight, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        canvas.drawColor(background)
        for ((text, origin, sizeAndAngle) in lines) {
            val (cx, cy) = origin
            val (textSize, angleDeg) = sizeAndAngle
            val paint = textPaint(textSize).apply { color = foreground }
            val w = paint.measureText(text)
            val fm = paint.fontMetrics
            val baselineOffset = -(fm.ascent + fm.descent) * 0.5f
            canvas.save()
            canvas.translate(cx, cy)
            canvas.rotate(angleDeg)
            canvas.drawText(text, -w * 0.5f, baselineOffset, paint)
            canvas.restore()
        }
        return bitmap
    }

    @Test
    fun minAreaObbRecoversExactAngleAndSizeAcrossFullRotationRange() {
        for (targetDeg in listOf(-75f, -30f, 0f, 17f, 45f, 90f)) {
            val rad = (targetDeg * PI / 180.0).toFloat()
            val expectedQuad = OcrQuad.fromObb(cx = 400f, cy = 300f, width = 260f, height = 34f, angleRad = rad)
            val xs = FloatArray(120)
            val ys = FloatArray(120)
            var n = 0
            for (i in 0 until 30) {
                val u = i / 29f
                xs[n] = expectedQuad.pointAtX(u, 0f); ys[n] = expectedQuad.pointAtY(u, 0f); n++
                xs[n] = expectedQuad.pointAtX(u, 1f); ys[n] = expectedQuad.pointAtY(u, 1f); n++
            }
            for (i in 0 until 30) {
                val v = i / 29f
                xs[n] = expectedQuad.pointAtX(0f, v); ys[n] = expectedQuad.pointAtY(0f, v); n++
                xs[n] = expectedQuad.pointAtX(1f, v); ys[n] = expectedQuad.pointAtY(1f, v); n++
            }
            val obb = computeMinAreaObb(xs, ys, n, pixelFootprintX = 0f, pixelFootprintY = 0f)!!
            val gotDeg = (obb.angleRad * 180.0 / PI).toFloat()
            assertTrue("Angle mismatch for $targetDeg°: got $gotDeg°", angularDiffMod180Deg(targetDeg, gotDeg) <= 0.5f)
            assertEquals("Width for $targetDeg°", 260f, obb.width, 1.5f)
            assertEquals("Height for $targetDeg°", 34f, obb.height, 1.5f)
            assertEquals(400f, obb.cx, 1.0f)
            assertEquals(300f, obb.cy, 1.0f)
        }
    }

    @Test
    fun recognizesTiltedLinesWithAccurateOrientedCharacterQuads() {
        val tiltedSpec = listOf(
            Triple("Tilted document line 2026", 550f to 280f, 44f to 20f),
            Triple("Наклонная строка текста", 700f to 620f, 44f to -28f)
        )
        val bitmap = renderRotatedLineBitmap(tiltedSpec)
        try {
            val payload = recognize(bitmap)
            assertEquals(2, payload.lines.size)

            for ((idx, spec) in tiltedSpec.withIndex()) {
                val (expectedText, center, sizeAndAngle) = spec
                val (cx, cy) = center
                val (textSize, expectedAngle) = sizeAndAngle
                val line = payload.lines.firstOrNull { it.text == expectedText }
                assertTrue("Expected '$expectedText' in ${payload.lines.map { it.text }}", line != null)
                line!!
                assertTrue(
                    "Line #$idx angle ${line.quad.angleDeg()}° should match $expectedAngle°",
                    abs(line.quad.angleDeg() - expectedAngle) <= 4.0f
                )
                val lineIdx = payload.lines.indexOf(line)
                val lineChars = payload.chars.filter { it.lineIndex == lineIdx }
                val paint = textPaint(textSize)
                val totalW = paint.measureText(expectedText)
                val rad = expectedAngle * PI / 180.0
                val cosA = cos(rad).toFloat()
                val sinA = sin(rad).toFloat()
                val graphemes = PaddleOcrManager.splitIntoGraphemes(expectedText)
                assertEquals(graphemes.size, lineChars.size)
                var consumed = 0
                for (gIdx in graphemes.indices) {
                    val g = graphemes[gIdx]
                    val leftLocal = paint.measureText(expectedText, 0, consumed) - totalW * 0.5f
                    consumed += g.length
                    val rightLocal = paint.measureText(expectedText, 0, consumed) - totalW * 0.5f
                    if (g.isBlank()) continue
                    val midLocal = (leftLocal + rightLocal) * 0.5f
                    val expX = cx + midLocal * cosA
                    val expY = cy + midLocal * sinA
                    val cq = lineChars[gIdx].quad
                    val err = hypot(cq.centerX - expX, cq.centerY - expY)
                    assertTrue(
                        "Tilted '$expectedText'[$gIdx]='$g' quad center (${cq.centerX},${cq.centerY}) vs ($expX,$expY) err=$err",
                        err <= textSize * 0.45f
                    )
                    assertTrue(
                        "Char quad angle ${cq.angleDeg()}° should match $expectedAngle°",
                        abs(cq.angleDeg() - expectedAngle) <= 4.0f
                    )
                }
            }
        } finally {
            bitmap.recycle()
        }
    }

    @Test
    fun recognizesVerticalLinesBothClockwiseAndCounterClockwise() {
        val verticalSpec = listOf(
            Triple("Vertical downward label", 350f to 450f, 44f to 90f),
            Triple("Вертикальная подпись", 1000f to 450f, 44f to -90f)
        )
        val bitmap = renderRotatedLineBitmap(verticalSpec)
        try {
            val payload = recognize(bitmap)
            val cwLine = payload.lines.firstOrNull { it.text == "Vertical downward label" }
            val ccwLine = payload.lines.firstOrNull { it.text == "Вертикальная подпись" }
            assertTrue("CW +90° vertical line missing from ${payload.lines.map { it.text }}", cwLine != null)
            assertTrue("CCW -90° vertical line missing from ${payload.lines.map { it.text }}", ccwLine != null)
            cwLine!!; ccwLine!!

            assertTrue("CW angle ${cwLine.quad.angleDeg()}° should be near +90°", abs(cwLine.quad.angleDeg() - 90f) <= 5f)
            assertTrue("CCW angle ${ccwLine.quad.angleDeg()}° should be near -90°", abs(ccwLine.quad.angleDeg() + 90f) <= 5f)

            val cwChars = payload.chars.filter { it.lineIndex == payload.lines.indexOf(cwLine) }
            val ccwChars = payload.chars.filter { it.lineIndex == payload.lines.indexOf(ccwLine) }
            assertTrue("CW vertical chars must descend in Y", cwChars.first().quad.centerY < cwChars.last().quad.centerY - 100f)
            assertTrue("CCW vertical chars must ascend in Y", ccwChars.first().quad.centerY > ccwChars.last().quad.centerY + 100f)
        } finally {
            bitmap.recycle()
        }
    }

    @Test
    fun recognizesUpsideDownTextWithInvertedReadingQuads() {
        val bitmap = renderRotatedLineBitmap(
            listOf(Triple("Upside down sample 2026", 700f to 450f, 48f to 180f))
        )
        try {
            val payload = recognize(bitmap)
            assertEquals(listOf("Upside down sample 2026"), payload.lines.map { it.text })
            val line = payload.lines.first()
            assertTrue("180° angle expected, got ${line.quad.angleDeg()}°", abs(abs(line.quad.angleDeg()) - 180f) <= 5f)
            assertTrue(
                "First char of 180° text must be to the visual right of last char",
                payload.chars.first().quad.centerX > payload.chars.last().quad.centerX + 100f
            )
        } finally {
            bitmap.recycle()
        }
    }

    @Test
    fun recognizesIsoluminantColoredTextOnColoredBackground() {
        val lines = listOf(
            DrawnLine("Colored banner text 2026", 120f, 300f, 48f),
            DrawnLine("Цветная строка на фоне", 120f, 520f, 48f)
        )
        // Bright red foreground (luma ~95) on teal-blue background (luma ~94): luminance diff < 2
        val bitmap = renderPage(
            lines = lines,
            background = Color.rgb(36, 112, 148),
            foreground = Color.rgb(220, 42, 42)
        )
        try {
            val payload = recognize(bitmap)
            assertEquals(lines.map { it.text }, payload.lines.map { it.text })
            for (lineIndex in lines.indices) {
                assertCharsFollowGlyphs(lines[lineIndex], payload.chars.filter { it.lineIndex == lineIndex }, 1f, 0f)
            }
        } finally {
            bitmap.recycle()
        }
    }

    @Test
    fun recognizesTightTiltedParagraphShortTiltedWordsAndMixedOrientations() {
        // 1. Tightly stacked 3-line paragraph tilted at +18° (like a photographed book/receipt)
        val angle18 = 18f
        val rad18 = angle18 * PI / 180.0
        val paragraphTexts = listOf(
            "Первая наклонная строка абзаца",
            "вторая строка идёт под углом",
            "третья строка завершает текст"
        )
        val baseCx = 700f
        val baseCy = 320f
        val lineStep = 56f
        val paragraphSpec = paragraphTexts.mapIndexed { i, text ->
            val offsetV = i * lineStep
            val cx = baseCx - (sin(rad18) * offsetV).toFloat()
            val cy = baseCy + (cos(rad18) * offsetV).toFloat()
            Triple(text, cx to cy, 34f to angle18)
        }
        val paraBmp = renderRotatedLineBitmap(paragraphSpec)
        try {
            val payload = recognize(paraBmp)
            assertEquals(paragraphTexts, payload.lines.map { it.text })
            for (line in payload.lines) {
                assertTrue(
                    "Paragraph line '${line.text}' angle ${line.quad.angleDeg()}° should be near 18°",
                    abs(line.quad.angleDeg() - 18f) <= 4.5f
                )
            }
        } finally {
            paraBmp.recycle()
        }

        // 2. Mixed orientation page: 0° horizontal header + 30° diagonal stamp + -90° vertical margin note
        //    plus a tilted line close to the top-left border (testing out-of-bounds OBB margin handling)
        val mixedSpec = listOf(
            Triple("Official Document Header", 650f to 110f, 40f to 0f),
            Triple("APPROVED STAMP", 680f to 460f, 44f to -30f),
            Triple("Side margin note 2026", 1260f to 470f, 38f to -90f),
            Triple("Edge tilted", 170f to 130f, 32f to -18f)
        )
        val mixedBmp = renderRotatedLineBitmap(mixedSpec)
        try {
            val payload = recognize(mixedBmp)
            val foundTexts = payload.lines.map { it.text }
            assertEquals("Mixed page must not create duplicate or missing lines: $foundTexts", 4, payload.lines.size)

            val header = payload.lines.first { it.text == "Official Document Header" }
            val stamp = payload.lines.first { it.text == "APPROVED STAMP" }
            val margin = payload.lines.first { it.text == "Side margin note 2026" }
            val edge = payload.lines.first { it.text == "Edge tilted" }

            assertTrue("Header angle ${header.quad.angleDeg()}°", abs(header.quad.angleDeg()) <= 3f)
            assertTrue("Stamp angle ${stamp.quad.angleDeg()}°", abs(stamp.quad.angleDeg() + 30f) <= 4.5f)
            assertTrue("Margin angle ${margin.quad.angleDeg()}°", abs(margin.quad.angleDeg() + 90f) <= 5f)
            assertTrue("Edge angle ${edge.quad.angleDeg()}°", abs(edge.quad.angleDeg() + 18f) <= 5f)
        } finally {
            mixedBmp.recycle()
        }

        // 3. High-res (>= 1920px) image with small tilted text triggering 2x2 tiled DBNet pass
        val hiW = 2200
        val hiH = 1400
        val hiBmp = Bitmap.createBitmap(hiW, hiH, Bitmap.Config.ARGB_8888)
        try {
            val canvas = Canvas(hiBmp)
            canvas.drawColor(Color.WHITE)
            val paint = textPaint(26f)
            val smallTilted = "Small tiled rotated line 2026"
            val w = paint.measureText(smallTilted)
            canvas.save()
            canvas.translate(1500f, 950f)
            canvas.rotate(16f)
            canvas.drawText(smallTilted, -w * 0.5f, 9f, paint)
            canvas.restore()

            val payload = runBlocking {
                PaddleOcrManager.recognize(
                    bitmap = hiBmp,
                    docWidth = hiW.toFloat(),
                    docHeight = hiH.toFloat(),
                    preferredLanguageCode = "en"
                )
            }
            assertEquals(listOf(smallTilted), payload.lines.map { it.text })
            assertTrue(
                "High-res tiled rotated angle ${payload.lines[0].quad.angleDeg()}° should be near 16°",
                abs(payload.lines[0].quad.angleDeg() - 16f) <= 4.5f
            )
        } finally {
            hiBmp.recycle()
        }
    }

    @Test
    fun reordersMultiLineUpsideDownAndSidewaysPagesIntoTrueReadingOrder() {
        // 3-line paragraph rotated 180° (visual top of inverted page is largest Y)
        val invertedTexts = listOf(
            "First inverted paragraph line",
            "Second inverted paragraph line",
            "Third inverted paragraph line"
        )
        val invertedSpec = invertedTexts.mapIndexed { idx, text ->
            Triple(text, 700f to (680f - idx * 140f), 42f to 180f)
        }
        val invertedBmp = renderRotatedLineBitmap(invertedSpec)
        try {
            val payload = recognize(invertedBmp)
            assertEquals(invertedTexts, payload.lines.map { it.text })
            assertEquals(listOf(0, 1, 2), payload.chars.map { it.lineIndex }.distinct())
        } finally {
            invertedBmp.recycle()
        }

        // 3-line paragraph rotated -90° CCW (reading bottom-to-top, lines advance left-to-right)
        val sidewaysTexts = listOf(
            "First sideways column line",
            "Second sideways column line",
            "Third sideways column line"
        )
        val sidewaysSpec = sidewaysTexts.mapIndexed { idx, text ->
            Triple(text, (380f + idx * 180f) to 450f, 40f to -90f)
        }
        val sidewaysBmp = renderRotatedLineBitmap(sidewaysSpec)
        try {
            val payload = recognize(sidewaysBmp)
            assertEquals(sidewaysTexts, payload.lines.map { it.text })
            assertEquals(listOf(0, 1, 2), payload.chars.map { it.lineIndex }.distinct())
        } finally {
            sidewaysBmp.recycle()
        }
    }

    @Test
    fun splitsUltraTightTiltedLinesAndPreservesLoneShortTiltedWordAngle() {
        // Ultra-tight 2-line tilted block (1.25x line step at +22°)
        val angle22 = 22f
        val rad22 = angle22 * PI / 180.0
        val tightTexts = listOf(
            "Tight tilted top line 2026",
            "Tight tilted bottom line 2026"
        )
        val tightSpec = tightTexts.mapIndexed { i, text ->
            val offsetV = i * 42f
            val cx = 700f - (sin(rad22) * offsetV).toFloat()
            val cy = 410f + (cos(rad22) * offsetV).toFloat()
            Triple(text, cx to cy, 32f to angle22)
        }
        val tightBmp = renderRotatedLineBitmap(tightSpec)
        try {
            val payload = recognize(tightBmp)
            assertEquals(tightTexts, payload.lines.map { it.text })
            for (line in payload.lines) {
                assertTrue(
                    "Tight tilted line '${line.text}' angle ${line.quad.angleDeg()}° should be near 22°",
                    abs(line.quad.angleDeg() - 22f) <= 5f
                )
            }
        } finally {
            tightBmp.recycle()
        }

        // Lone short tilted word ("EXIT" at 30°) with no neighboring lines must not be flattened to 0°
        val loneBmp = renderRotatedLineBitmap(listOf(Triple("EXIT", 700f to 450f, 72f to 30f)))
        try {
            val payload = recognize(loneBmp)
            assertEquals(listOf("EXIT"), payload.lines.map { it.text })
            assertTrue(
                "Lone short tilted word angle ${payload.lines[0].quad.angleDeg()}° must stay near 30°",
                abs(payload.lines[0].quad.angleDeg() - 30f) <= 7f
            )
        } finally {
            loneBmp.recycle()
        }
    }

    @Test
    fun handlesShadowGradientPhotoWithoutCollapsingCharacterAlignment() {
        val bmp = Bitmap.createBitmap(pageWidth, pageHeight, Bitmap.Config.ARGB_8888)
        try {
            val canvas = Canvas(bmp)
            val gradPaint = Paint().apply {
                shader = android.graphics.LinearGradient(
                    0f, 0f, pageWidth.toFloat(), pageHeight.toFloat(),
                    Color.rgb(245, 245, 240),
                    Color.rgb(120, 125, 130),
                    android.graphics.Shader.TileMode.CLAMP
                )
            }
            canvas.drawRect(0f, 0f, pageWidth.toFloat(), pageHeight.toFloat(), gradPaint)
            val line = DrawnLine("Shadowed photo receipt 2026", 120f, 440f, 44f)
            canvas.drawText(line.text, line.left, line.baseline, textPaint(line.textSize))

            val payload = recognize(bmp)
            assertEquals(listOf(line.text), payload.lines.map { it.text })
            assertCharsFollowGlyphs(line, payload.chars, 1f, 0f)
        } finally {
            bmp.recycle()
        }
    }

    @Test
    fun normalizeCtcTokensTrimsSpacesAndSyncsHomoglyphsCharacterForCharacter() {
        val raw = listOf(
            DecodedCtcToken(" ", 0, 1, 0.9f),
            DecodedCtcToken("П", 2, 3, 0.95f),
            DecodedCtcToken("p", 4, 5, 0.88f), // Latin 'p' inside Cyrillic word
            DecodedCtcToken("и", 6, 7, 0.97f),
            DecodedCtcToken("в", 8, 9, 0.96f),
            DecodedCtcToken("e", 10, 11, 0.90f), // Latin 'e' inside Cyrillic word
            DecodedCtcToken("т", 12, 13, 0.95f),
            DecodedCtcToken(" ", 14, 15, 0.85f),
            DecodedCtcToken("H", 16, 17, 0.92f),
            DecodedCtcToken("е", 18, 19, 0.89f), // Cyrillic 'е' inside Latin word
            DecodedCtcToken("l", 20, 21, 0.94f),
            DecodedCtcToken("l", 22, 23, 0.95f),
            DecodedCtcToken("о", 24, 25, 0.91f), // Cyrillic 'о' inside Latin word
            DecodedCtcToken(" ", 26, 27, 0.80f)
        )
        val normalized = PaddleOcrManager.normalizeCtcTokens(raw)
        assertEquals("Привет Hello", normalized.joinToString("") { it.text })
        assertEquals(12, normalized.size)
        assertEquals("р", normalized[1].text)
        assertEquals(4, normalized[1].startStep)
        assertEquals(5, normalized[1].endStep)
        assertEquals("е", normalized[4].text)
        assertEquals("e", normalized[8].text)
        assertEquals("o", normalized[11].text)
    }

    @Test
    fun alignsRotatedNativePdfQuadAndPreservesNeighboringRasterTextOnHybridPage() {
        // Render a -90° vertical native label on the left + horizontal raster-only text nearby
        val w = pageWidth
        val h = pageHeight
        val bitmap = renderRotatedLineBitmap(
            listOf(
                Triple("Vertical Native Axis", 180f to 520f, 44f to -90f),
                Triple("Embedded raster note 2026", 760f to 520f, 42f to 0f)
            )
        )
        try {
            val paint = textPaint(44f)
            val textW = paint.measureText("Vertical Native Axis")
            val fm = paint.fontMetrics
            val textH = fm.descent - fm.ascent
            val verticalQuad = OcrQuad.fromObb(
                cx = 180f,
                cy = 520f,
                width = textW + 8f,
                height = textH + 6f,
                angleRad = (-90.0 * PI / 180.0).toFloat()
            )
            val quadTag = String.format(
                Locale.US,
                "[PDF_QUAD:%.4f,%.4f,%.4f,%.4f,%.4f,%.4f,%.4f,%.4f]%s",
                verticalQuad.tlX / w, verticalQuad.tlY / h,
                verticalQuad.trX / w, verticalQuad.trY / h,
                verticalQuad.brX / w, verticalQuad.brY / h,
                verticalQuad.blX / w, verticalQuad.blY / h,
                "Vertical Native Axis"
            )
            val payload = recognize(bitmap, hint = quadTag)
            val nativeLine = payload.lines.firstOrNull { it.text == "Vertical Native Axis" }
            val rasterLine = payload.lines.firstOrNull { it.text == "Embedded raster note 2026" }
            assertTrue("Rotated native [PDF_QUAD] line must be emitted: ${payload.lines.map { it.text }}", nativeLine != null)
            assertTrue("Neighboring raster text must survive quad masking on hybrid page: ${payload.lines.map { it.text }}", rasterLine != null)
            assertTrue(
                "Rotated native line angle ${nativeLine!!.quad.angleDeg()}° should be near -90°",
                abs(nativeLine.quad.angleDeg() + 90f) <= 2.5f
            )
            val nativeChars = payload.chars.filter { it.lineIndex == payload.lines.indexOf(nativeLine) }
            assertEquals("Vertical Native Axis".length, nativeChars.size)
            assertTrue(
                "First char of -90° vertical native line must be visually below last char",
                nativeChars.first().quad.centerY > nativeChars.last().quad.centerY + 120f
            )
        } finally {
            bitmap.recycle()
        }
    }

    @Test
    fun recognizesStronglyForeshortenedPerspectiveTrapezoidAndNarrowsCharQuads() {
        val text = "PERSPECTIVE SIGN 2026"
        val paint = textPaint(76f)
        val textW = paint.measureText(text)
        val fm = paint.fontMetrics
        val stripW = (textW + 64f).toInt()
        val stripH = ((fm.descent - fm.ascent) + 40f).toInt()
        val flatStrip = Bitmap.createBitmap(stripW, stripH, Bitmap.Config.ARGB_8888)
        val pageBmp = Bitmap.createBitmap(pageWidth, pageHeight, Bitmap.Config.ARGB_8888)
        try {
            val flatCanvas = Canvas(flatStrip)
            flatCanvas.drawColor(Color.WHITE)
            flatCanvas.drawText(text, 32f, 20f - fm.ascent, paint)

            val pageCanvas = Canvas(pageBmp)
            pageCanvas.drawColor(Color.WHITE)

            // Warp flat strip into a strong 3D side-view trapezoid: left edge 130px tall, right edge 56px tall
            val srcPts = floatArrayOf(
                0f, 0f,
                stripW.toFloat(), 0f,
                stripW.toFloat(), stripH.toFloat(),
                0f, stripH.toFloat()
            )
            val dstPts = floatArrayOf(
                140f, 340f,
                1180f, 410f,
                1180f, 466f,
                140f, 470f
            )
            val warp = android.graphics.Matrix()
            assertTrue(warp.setPolyToPoly(srcPts, 0, dstPts, 0, 4))
            pageCanvas.drawBitmap(flatStrip, warp, Paint(Paint.FILTER_BITMAP_FLAG))

            val payload = recognize(pageBmp)
            assertEquals(listOf(text), payload.lines.map { it.text })
            val line = payload.lines[0]
            assertTrue("Detected perspective line quad must report isPerspective(): ${line.quad}", line.quad.isPerspective())

            val nonBlankChars = payload.chars.filter { it.text.isNotBlank() }
            val nearH = nonBlankChars.first().quad.height()
            val farH = nonBlankChars.last().quad.height()
            assertTrue(
                "Near-end char height ($nearH) must be significantly taller than foreshortened far-end ($farH)",
                nearH > farH * 1.40f
            )
        } finally {
            flatStrip.recycle()
            pageBmp.recycle()
        }
    }

    @Test
    fun recognizesArchedCurvedBannerTextWithTangentCharacterQuads() {
        val text = "ARCHED LABEL 2026"
        val bmp = Bitmap.createBitmap(pageWidth, pageHeight, Bitmap.Config.ARGB_8888)
        try {
            val canvas = Canvas(bmp)
            canvas.drawColor(Color.WHITE)
            val paint = textPaint(48f)
            // Circular arch centered at (700, 920), radius 580: spans ~60° with curved baseline
            val arcPath = android.graphics.Path().apply {
                val oval = android.graphics.RectF(700f - 580f, 920f - 580f, 700f + 580f, 920f + 580f)
                addArc(oval, 240f, 60f)
            }
            val pathMeasure = android.graphics.PathMeasure(arcPath, false)
            val hOffset = ((pathMeasure.length - paint.measureText(text)) * 0.5f).coerceAtLeast(10f)
            canvas.drawTextOnPath(text, arcPath, hOffset, 0f, paint)

            val payload = recognize(bmp)
            assertEquals(listOf(text), payload.lines.map { it.text })
            val line = payload.lines[0]
            assertTrue("Arched banner must produce a curvedRibbon polygon", line.curvedRibbon != null)

            val nonBlank = payload.chars.filter { it.text.isNotBlank() }
            val startAngle = nonBlank.first().quad.angleDeg()
            val endAngle = nonBlank.last().quad.angleDeg()
            assertTrue("Left end of arch must slope upward (< -12°), got $startAngle°", startAngle < -12f)
            assertTrue("Right end of arch must slope downward (> +12°), got $endAngle°", endAngle > 12f)
            val midY = nonBlank[nonBlank.size / 2].quad.centerY
            val endMinY = minOf(nonBlank.first().quad.centerY, nonBlank.last().quad.centerY)
            assertTrue(
                "Middle of arch ($midY) must sit visually higher than endpoints ($endMinY)",
                midY < endMinY - 22f
            )
            assertTrue(
                "Arched character quads must be detected as curved sequence for smooth ribbon highlight",
                me.hlebkukleuski.fullfilestudio.ui.viewer.isCurvedCharQuadSequence(nonBlank.map { it.quad })
            )
        } finally {
            bmp.recycle()
        }
    }

    @Test
    fun bidiVisualToLogicalCtcReorderingPreservesStepCoordsAndLtrNumbers() {
        // Visual left-to-right sequence of logical "فاتورة 2026 الرياض":
        // left word "الرياض" reversed visually -> "ضايرلا", middle digits "2026" stay LTR, right word "فاتورة" -> "ةروتاف"
        val visualGlyphs = listOf(
            "ض", "ا", "ي", "ر", "ل", "ا", " ",
            "2", "0", "2", "6", " ",
            "ة", "ر", "و", "ت", "ا", "ف"
        )
        val visualTokens = visualGlyphs.mapIndexed { idx, g ->
            DecodedCtcToken(g, idx * 2, idx * 2 + 1, 0.95f)
        }
        val (logicalText, logicalTokens) = OcrBidiUtils.reorderVisualCtcTokensToLogical(visualTokens)
        assertEquals("فاتورة 2026 الرياض", logicalText)
        assertEquals(visualTokens.size, logicalTokens.size)
        // Logical index 0 ('ف') must retain its rightmost visual step (34), logical last ('ض') keeps leftmost step (0)
        assertEquals("ف", logicalTokens.first().text)
        assertEquals(34, logicalTokens.first().startStep)
        assertEquals("ض", logicalTokens.last().text)
        assertEquals(0, logicalTokens.last().startStep)
        // Embedded LTR digits "2026" must keep left-to-right visual order ('2' at step 14 < '6' at step 20)
        val idx2 = logicalTokens.indexOfFirst { it.text == "2" }
        val idx6 = logicalTokens.indexOfFirst { it.text == "6" }
        assertTrue(idx2 in logicalTokens.indices && idx6 > idx2)
        assertTrue(logicalTokens[idx2].startStep < logicalTokens[idx6].startStep)

        fun toTokens(s: String): List<DecodedCtcToken> =
            s.mapIndexed { idx, ch -> DecodedCtcToken(ch.toString(), idx * 2, idx * 2 + 1, 0.95f) }

        // LTR-majority mixed line must reverse embedded RTL islands while keeping outer LTR flow
        assertEquals(
            "Hello World שלום עולם!",
            OcrBidiUtils.reorderVisualCtcTokensToLogical(toTokens("Hello World םלוע םולש!")).first
        )
        // RTL-majority lines must keep formatted numbers and multi-word LTR phrases intact
        assertEquals(
            "שלום 3.14 עולם",
            OcrBidiUtils.reorderVisualCtcTokensToLogical(toTokens("םלוע 3.14 םולש")).first
        )
        assertEquals(
            "שלום 2026-12-16 עולם",
            OcrBidiUtils.reorderVisualCtcTokensToLogical(toTokens("םלוע 2026-12-16 םולש")).first
        )
        assertEquals(
            "שלום \$10 50% עולם",
            OcrBidiUtils.reorderVisualCtcTokensToLogical(toTokens("םלוע 50% \$10 םולש")).first
        )
        assertEquals(
            "שלום New York עולם",
            OcrBidiUtils.reorderVisualCtcTokensToLogical(toTokens("םלוע New York םולש")).first
        )
        // UAX #9 per-token RTL flags: trailing punctuation inherits RTL in RTL lines, digits stay LTR
        val arPunctFlags = OcrBidiUtils.computeLogicalTokenRtlFlags(toTokens("مرحبا 2026!"), lineIsRtl = true)
        assertTrue("First Arabic char must be RTL", arPunctFlags[0])
        assertFalse("Embedded digits must be LTR", arPunctFlags[6])
        assertTrue("Trailing '!' in RTL line must inherit RTL", arPunctFlags.last())
    }

    private fun loadHostScriptTypeface(vararg candidatePaths: String): android.graphics.Typeface {
        for (p in candidatePaths) {
            val f = java.io.File(p)
            if (f.isFile && f.canRead()) {
                try {
                    return android.graphics.Typeface.createFromFile(f)
                } catch (_: Throwable) {
                }
            }
        }
        return android.graphics.Typeface.SANS_SERIF
    }

    @Test
    fun predictsTextlineOrientation180ProbAccuratelyForUprightAndInvertedStrips() {
        val text = "ORIENTATION CHECK 2026"
        val paint = textPaint(44f)
        val w = (paint.measureText(text) + 48f).toInt()
        val h = 72
        val upright = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val inverted = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        try {
            Canvas(upright).apply {
                drawColor(Color.WHITE)
                drawText(text, 24f, 52f, paint)
            }
            Canvas(inverted).apply {
                drawColor(Color.WHITE)
                rotate(180f, w * 0.5f, h * 0.5f)
                drawText(text, 24f, 52f, paint)
            }
            val pUp = PaddleOcrManager.predictTextlineOrientation180Prob(upright)
            val pInv = PaddleOcrManager.predictTextlineOrientation180Prob(inverted)
            assertTrue("textline_ori.onnx must load and return a valid probability", pUp != null && pInv != null)
            assertTrue("Upright strip must predict low 180° prob (<0.25), got $pUp", pUp!! < 0.25f)
            assertTrue("Inverted 180° strip must predict high 180° prob (>0.75), got $pInv", pInv!! > 0.75f)
        } finally {
            upright.recycle()
            inverted.recycle()
        }
    }

    @Test
    fun mergesMixedCyrillicAndDiacriticLatinWordsViaWordLevelArbitration() {
        val lineText = "Поездка в Łódź и München"
        val bitmap = renderPage(listOf(DrawnLine(lineText, 120f, 320f, 48f)))
        try {
            val payload = recognize(bitmap)
            val full = payload.lines.joinToString(" ") { it.text }
            assertTrue("Cyrillic words must survive mixed line: $full", full.contains("Поездка"))
            assertTrue("Polish diacritics must survive via word-level arbitration: $full", full.contains("Łódź"))
            assertTrue("German umlaut must survive via word-level arbitration: $full", full.contains("München"))
        } finally {
            bitmap.recycle()
        }
    }

    @Test
    fun consensusPassAlignsShortSymmetricWordToUpsideDownPageDirection() {
        val spec = listOf(
            Triple("INVOICE SUMMARY REPORT", 660f to 240f, 44f to 180f),
            Triple("DOCUMENT NUMBER TWO", 660f to 420f, 44f to 180f),
            Triple("808", 660f to 600f, 44f to 180f)
        )
        val bmp = renderRotatedLineBitmap(spec)
        try {
            val payload = recognize(bmp)
            assertEquals(3, payload.lines.size)
            val line808 = payload.lines.firstOrNull { it.text.contains("808") }
            assertTrue("Short symmetric '808' line must be recognized: ${payload.lines.map { it.text }}", line808 != null)
            assertTrue(
                "Short symmetric '808' on 180° page must align to 180° consensus, got ${line808!!.quad.angleDeg()}°",
                abs(line808.quad.angleDeg()) > 150f
            )
        } finally {
            bmp.recycle()
        }
    }

    @Test
    fun curvedRibbonTranslateFlipped180SCurveWaveAndDeepCircularStampArcWork() {
        // 1. OcrCurvedRibbon.translate & flipped180 geometric invariants
        val baseRibbon = OcrCurvedRibbon(
            topX = listOf(10f, 50f, 90f),
            topY = listOf(40f, 20f, 40f),
            botX = listOf(10f, 50f, 90f),
            botY = listOf(70f, 50f, 70f),
            cumArcLen = listOf(0f, 45f, 90f),
            ribbonHeight = 30f
        )
        val shifted = baseRibbon.translate(100f, 200f)
        assertEquals(110f, shifted.topX.first(), 0.01f)
        assertEquals(240f, shifted.topY.first(), 0.01f)
        // Apex box sitting on the middle arch peak (above the chord) must overlap the curved ribbon,
        // while a box far below the arch must not.
        assertTrue(baseRibbon.overlapsQuad(OcrQuad.fromRect(Rect(42, 22, 58, 44))))
        assertFalse(baseRibbon.overlapsQuad(OcrQuad.fromRect(Rect(42, 90, 58, 110))))
        val flipped = baseRibbon.flipped180()
        assertEquals(90f, flipped.topX.first(), 0.01f)
        assertEquals(70f, flipped.topY.first(), 0.01f)
        assertEquals(10f, flipped.botX.last(), 0.01f)
        assertEquals(40f, flipped.botY.last(), 0.01f)
        assertEquals(0f, flipped.cumArcLen.first(), 0.01f)
        assertEquals(90f, flipped.cumArcLen.last(), 0.01f)

        // 2. Cubic S-curve (two inflections: v(t) = 60 * sin(pi * t))
        val nS = 80
        val sXs = FloatArray(nS * 2)
        val sYs = FloatArray(nS * 2)
        for (i in 0 until nS) {
            val t = -1.0 + 2.0 * i / (nS - 1)
            val x = 500.0 + t * 280.0
            val y = 400.0 + 64.0 * kotlin.math.sin(PI * t)
            sXs[2 * i] = x.toFloat(); sYs[2 * i] = (y - 16.0).toFloat()
            sXs[2 * i + 1] = x.toFloat(); sYs[2 * i + 1] = (y + 16.0).toFloat()
        }
        val sObb = computeMinAreaObb(sXs, sYs, nS * 2)!!
        val sRibbon = fitCurvedRibbonFromBoundary(sXs, sYs, nS * 2, sObb, areaOrig = 560f * 32f, avgScale = 1f)
        assertTrue("Cubic S-curve wave must produce a 13-station OcrCurvedRibbon", sRibbon != null && sRibbon.stationCount == 13)
        // Left half rises then falls, right half falls then rises (two opposite inflections)
        val sMidYFirstQuarter = sRibbon!!.topY[3]
        val sMidYThirdQuarter = sRibbon.topY[9]
        assertTrue(
            "S-curve ribbon must reflect opposite vertical inflections ($sMidYFirstQuarter vs $sMidYThirdQuarter)",
            abs(sMidYFirstQuarter - sMidYThirdQuarter) > 50f
        )

        // 3. Deep 210° circular horseshoe stamp (hollow center, aspect < 2)
        val nC = 90
        val cXs = FloatArray(nC * 2)
        val cYs = FloatArray(nC * 2)
        val rMid = 180.0
        for (i in 0 until nC) {
            val deg = 165.0 + 210.0 * i / (nC - 1) // 165° -> 375° (210° arch across top)
            val rad = deg * PI / 180.0
            val ca = kotlin.math.cos(rad)
            val sa = kotlin.math.sin(rad)
            cXs[2 * i] = (500.0 + (rMid + 16.0) * ca).toFloat()
            cYs[2 * i] = (500.0 + (rMid + 16.0) * sa).toFloat()
            cXs[2 * i + 1] = (500.0 + (rMid - 16.0) * ca).toFloat()
            cYs[2 * i + 1] = (500.0 + (rMid - 16.0) * sa).toFloat()
        }
        val cObb = computeMinAreaObb(cXs, cYs, nC * 2)!!
        val cArea = (rMid * (210.0 * PI / 180.0) * 32.0).toFloat()
        val cRibbon = fitCurvedRibbonFromBoundary(cXs, cYs, nC * 2, cObb, areaOrig = cArea, avgScale = 1f)
        assertTrue("Deep 210° circular stamp must produce a 15-station polar OcrCurvedRibbon", cRibbon != null && cRibbon.stationCount == 15)
        assertTrue("Deep 210° arc length (${cRibbon!!.totalArcLength}) must exceed 600px", cRibbon.totalArcLength > 600f)
    }

    @Test
    fun hybridPdfTextFilterSkipsSolidChartsAndPreservesOverlaidColoredStamp() {
        // 1. Solid horizontal divider + filled chart bar (no text) must NOT trigger wasted DBNet pass
        val chartBmp = Bitmap.createBitmap(400, 300, Bitmap.Config.ARGB_8888)
        try {
            Canvas(chartBmp).apply {
                drawColor(Color.WHITE)
                drawRect(20f, 60f, 380f, 66f, Paint().apply { color = Color.DKGRAY })
                drawRect(40f, 120f, 260f, 220f, Paint().apply { color = Color.rgb(60, 120, 200) })
            }
            assertFalse(
                "Solid divider and filled chart rectangle must NOT trigger hybrid text OCR",
                hasUnmaskedTextLikeForeground(chartBmp, emptyList())
            )
        } finally {
            chartBmp.recycle()
        }

        // 2. Native black text overlaid by a bright red stamp: stamp pixels must survive masking!
        val stampBmp = Bitmap.createBitmap(500, 200, Bitmap.Config.ARGB_8888)
        try {
            val nativePaint = textPaint(36f)
            val stampPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = Color.rgb(220, 24, 24)
                textSize = 44f
                isFakeBoldText = true
            }
            Canvas(stampBmp).apply {
                drawColor(Color.WHITE)
                drawText("Contract Line One", 40f, 110f, nativePaint)
                drawText("PAID", 120f, 112f, stampPaint)
            }
            val nativeQuad = OcrQuad.fromRect(Rect(36, 72, 340, 122))
            val masked = createMaskedBitmapCopy(stampBmp, listOf(nativeQuad))!!
            try {
                // Count surviving red pixels vs erased black pixels inside the native quad
                var redSurviving = 0
                var blackRemaining = 0
                for (y in 76..118) {
                    for (x in 40..330) {
                        val px = masked.getPixel(x, y)
                        val r = Color.red(px); val g = Color.green(px); val b = Color.blue(px)
                        if (r > 170 && g < 80 && b < 80) redSurviving++
                        if (r < 60 && g < 60 && b < 60) blackRemaining++
                    }
                }
                assertTrue("Red stamp pixels overlapping native text must be preserved (got $redSurviving)", redSurviving >= 100)
                assertTrue("Neutral black native text pixels must be erased (remaining $blackRemaining)", blackRemaining < 20)
            } finally {
                masked.recycle()
            }
        } finally {
            stampBmp.recycle()
        }
    }

    @Test
    fun slicesUltraLongDynamicWidthLineWithoutHorizontalSquish() {
        val longText = "The quick brown fox jumps over the lazy dog 0123456789 " +
            "Pack my box with five dozen liquor jugs 2026"
        val paint = textPaint(28f)
        val textW = paint.measureText(longText).toInt()
        val bmpW = (textW + 160).coerceAtLeast(2200)
        val bmp = Bitmap.createBitmap(bmpW, 240, Bitmap.Config.ARGB_8888)
        try {
            Canvas(bmp).apply {
                drawColor(Color.WHITE)
                drawText(longText, 80f, 130f, paint)
            }
            val payload = recognize(bmp)
            val full = payload.lines.joinToString(" ") { it.text }
            assertTrue("Beginning of ultra-long line must decode cleanly: $full", full.contains("quick brown fox"))
            assertTrue("End of ultra-long line must decode cleanly: $full", full.contains("liquor jugs 2026"))
        } finally {
            bmp.recycle()
        }
    }

    @Test
    fun recognizesMultilingualScriptsCjkArabicHebrewKoreanGreekDevanagariThai() {
        data class ScriptCase(
            val label: String,
            val text: String,
            val langHint: String,
            val expectedSubstrings: List<String>,
            val expectRtl: Boolean,
            val fontPaths: List<String>
        )
        val cases = listOf(
            ScriptCase(
                label = "CJK/Japanese",
                text = "東京テスト 2026",
                langHint = "ja",
                expectedSubstrings = listOf("東京", "2026"),
                expectRtl = false,
                fontPaths = listOf("/System/Library/Fonts/Hiragino Sans GB.ttc", "/System/Library/Fonts/Supplemental/Arial Unicode.ttf")
            ),
            ScriptCase(
                label = "Arabic RTL",
                text = "مرحبا بالعالم",
                langHint = "ar",
                expectedSubstrings = listOf("مرحبا", "بالعالم"),
                expectRtl = true,
                fontPaths = listOf("/System/Library/Fonts/SFArabic.ttf", "/System/Library/Fonts/GeezaPro.ttc")
            ),
            ScriptCase(
                label = "Hebrew RTL",
                text = "שלום עולם",
                langHint = "he",
                expectedSubstrings = listOf("שלום", "עולם"),
                expectRtl = true,
                fontPaths = listOf("/System/Library/Fonts/SFHebrew.ttf", "/System/Library/Fonts/ArialHB.ttc")
            ),
            ScriptCase(
                label = "Korean",
                text = "안녕하세요 2026",
                langHint = "ko",
                expectedSubstrings = listOf("안녕", "2026"),
                expectRtl = false,
                fontPaths = listOf("/System/Library/Fonts/AppleSDGothicNeo.ttc", "/System/Library/Fonts/Supplemental/AppleGothic.ttf")
            ),
            ScriptCase(
                label = "Greek",
                text = "Αθήνα Ελλάδα 2026",
                langHint = "el",
                expectedSubstrings = listOf("Αθήνα", "2026"),
                expectRtl = false,
                fontPaths = listOf("/System/Library/Fonts/Supplemental/Arial.ttf")
            ),
            ScriptCase(
                label = "Devanagari",
                text = "नमस्ते भारत 2026",
                langHint = "hi",
                expectedSubstrings = listOf("नम", "2026"),
                expectRtl = false,
                fontPaths = listOf("/System/Library/Fonts/Kohinoor.ttc", "/System/Library/Fonts/Supplemental/Devanagari Sangam MN.ttc")
            ),
            ScriptCase(
                label = "Thai",
                text = "สวัสดี 2026",
                langHint = "th",
                expectedSubstrings = listOf("สวัสดี", "2026"),
                expectRtl = false,
                fontPaths = listOf("/System/Library/Fonts/ThonburiUI.ttc")
            )
        )

        for (c in cases) {
            val tf = loadHostScriptTypeface(*c.fontPaths.toTypedArray())
            val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = Color.BLACK
                textSize = 54f
                typeface = tf
            }
            val bmp = Bitmap.createBitmap(1000, 260, Bitmap.Config.ARGB_8888)
            try {
                Canvas(bmp).apply {
                    drawColor(Color.WHITE)
                    drawText(c.text, 120f, 150f, paint)
                }
                val payload = runBlocking {
                    PaddleOcrManager.recognize(
                        bitmap = bmp,
                        pageTextHint = "",
                        zoomPermille = 1000,
                        tileX = 0,
                        tileY = 0,
                        docWidth = bmp.width.toFloat(),
                        docHeight = bmp.height.toFloat(),
                        preferredLanguageCode = c.langHint
                    )
                }
                val full = payload.lines.joinToString(" ") { it.text }
                for (sub in c.expectedSubstrings) {
                    assertTrue("${c.label} expected '$sub' in OCR output: '$full'", full.contains(sub))
                }
                if (c.expectRtl) {
                    assertTrue("${c.label} line must be marked isRtl=true: ${payload.lines}", payload.lines.any { it.isRtl })
                    val nonBlank = payload.chars.filter { it.text.isNotBlank() }
                    assertTrue(
                        "${c.label} first logical char must lie right of last logical char",
                        nonBlank.first().quad.centerX > nonBlank.last().quad.centerX + 30f
                    )
                }
            } finally {
                bmp.recycle()
            }
        }
    }

    @Test
    fun autoDetectsNonLatinScriptsWithoutLanguageHintViaFallbackCascade() {
        val autoCases = listOf(
            Triple("CJK auto", "東京テスト 2026", listOf("東京テスト", "2026") to listOf("/System/Library/Fonts/Hiragino Sans GB.ttc")),
            Triple("Arabic auto", "مرحبا بالعالم", listOf("مرحبا", "بالعالم") to listOf("/System/Library/Fonts/SFArabic.ttf", "/System/Library/Fonts/GeezaPro.ttc")),
            Triple("Hebrew auto", "שלום עולם", listOf("שלום", "עולם") to listOf("/System/Library/Fonts/SFHebrew.ttf", "/System/Library/Fonts/ArialHB.ttc")),
            Triple("Korean auto", "안녕하세요 2026", listOf("안녕", "2026") to listOf("/System/Library/Fonts/AppleSDGothicNeo.ttc"))
        )
        for ((label, text, expectAndFonts) in autoCases) {
            val (expected, fonts) = expectAndFonts
            val tf = loadHostScriptTypeface(*fonts.toTypedArray())
            val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = Color.BLACK
                textSize = 54f
                typeface = tf
            }
            val bmp = Bitmap.createBitmap(1000, 260, Bitmap.Config.ARGB_8888)
            try {
                Canvas(bmp).apply {
                    drawColor(Color.WHITE)
                    drawText(text, 120f, 150f, paint)
                }
                // preferredLanguageCode = "" forces automatic multi-script cascade routing
                val payload = recognize(bmp)
                val full = payload.lines.joinToString(" ") { it.text }
                for (sub in expected) {
                    assertTrue("$label (no langHint) expected '$sub' in OCR output: '$full'", full.contains(sub))
                }
            } finally {
                bmp.recycle()
            }
        }
    }

    @Test
    fun loadsOnnxAssetsWithoutCacheDirDuplicationAndPurgesLegacyCopies() {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val legacyDet = File(ctx.cacheDir, "models_det_legacy.onnx")
        val legacyRec = File(ctx.cacheDir, "models_rec_ppocrv6_small_rec.onnx")
        val unrelated = File(ctx.cacheDir, "keep_unrelated_cache_file.txt")
        try {
            legacyDet.writeBytes(byteArrayOf(1, 2, 3, 4))
            legacyRec.writeBytes(byteArrayOf(5, 6, 7, 8))
            unrelated.writeText("keep")

            PaddleOcrManager.release()
            runBlocking { PaddleOcrManager.initialize(ctx) }

            assertFalse("Legacy cached det model must be purged", legacyDet.exists())
            assertFalse("Legacy cached rec model must be purged", legacyRec.exists())
            assertTrue("Unrelated cache files must not be touched", unrelated.exists())

            val bmp = renderPage(listOf(DrawnLine("Direct memory load 2026", 120f, 180f, 44f)))
            try {
                val payload = recognize(bmp)
                val full = payload.lines.joinToString(" ") { it.text }
                assertTrue("Expected OCR output to contain 'Direct memory load', got '$full'", full.contains("Direct memory load"))
            } finally {
                bmp.recycle()
            }

            val leftoverOnnx = (ctx.cacheDir.listFiles() ?: emptyArray()).filter {
                it.name.startsWith("models_") && it.name.endsWith(".onnx")
            }
            assertTrue("No models_*.onnx files may be written to cacheDir, found: $leftoverOnnx", leftoverOnnx.isEmpty())
        } finally {
            legacyDet.delete()
            legacyRec.delete()
            unrelated.delete()
        }
    }

    @Test
    fun lruCacheCapsActiveRecSessionsAndTrimMemoryReloadsCleanly() {
        val scriptSamples = listOf(
            Triple("Arabic", "ar", Triple("مرحبا بالعالم", listOf("/System/Library/Fonts/SFArabic.ttf", "/System/Library/Fonts/GeezaPro.ttc"), "مرحبا")),
            Triple("Hebrew", "he", Triple("שלום עולם", listOf("/System/Library/Fonts/SFHebrew.ttf", "/System/Library/Fonts/ArialHB.ttc"), "שלום")),
            Triple("Korean", "ko", Triple("안녕하세요 2026", listOf("/System/Library/Fonts/AppleSDGothicNeo.ttc"), "안녕")),
            Triple("Greek", "el", Triple("Καλημέρα 2026", listOf("/System/Library/Fonts/Supplemental/Arial.ttf"), "Καλημέρα")),
            Triple("Devanagari", "hi", Triple("नमस्ते दुनिया", listOf("/System/Library/Fonts/Kohinoor.ttc", "/System/Library/Fonts/DevanagariMT.ttc"), "नमस्ते")),
            Triple("Thai", "th", Triple("สวัสดีครับ", listOf("/System/Library/Fonts/Thonburi.ttc", "/System/Library/Fonts/Ayuthaya.ttf"), "สวัสดี"))
        )
        for ((label, langHint, spec) in scriptSamples) {
            val (text, fonts, expected) = spec
            val tf = loadHostScriptTypeface(*fonts.toTypedArray())
            val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = Color.BLACK
                textSize = 54f
                typeface = tf
            }
            val bmp = Bitmap.createBitmap(1000, 260, Bitmap.Config.ARGB_8888)
            try {
                Canvas(bmp).apply {
                    drawColor(Color.WHITE)
                    drawText(text, 120f, 150f, paint)
                }
                val payload = runBlocking {
                    PaddleOcrManager.recognize(
                        bitmap = bmp,
                        pageTextHint = "",
                        zoomPermille = 1000,
                        tileX = 0,
                        tileY = 0,
                        docWidth = bmp.width.toFloat(),
                        docHeight = bmp.height.toFloat(),
                        preferredLanguageCode = langHint
                    )
                }
                val full = payload.lines.joinToString(" ") { it.text }
                assertTrue("$label expected '$expected' in '$full'", full.contains(expected))
                val activeCount = PaddleOcrManager.activeRecSessionCount()
                assertTrue(
                    "LRU cap exceeded after $label: activeCount=$activeCount active=${PaddleOcrManager.activeRecHeadKinds()}",
                    activeCount <= 3
                )
            } finally {
                bmp.recycle()
            }
        }
        assertTrue(
            "Most recently used specialized head (THAI) must remain resident in LRU cache: ${PaddleOcrManager.activeRecHeadKinds()}",
            PaddleOcrManager.activeRecHeadKinds().contains(RecHeadKind.THAI)
        )

        PaddleOcrManager.trimMemory(aggressive = false)
        assertTrue("Moderate trimMemory must keep det session warm", PaddleOcrManager.isDetSessionLoaded())
        assertTrue(
            "Moderate trimMemory must evict all specialized heads (keeping only base CYRILLIC_ESLAV/LATIN), found: ${PaddleOcrManager.activeRecHeadKinds()}",
            PaddleOcrManager.activeRecHeadKinds().all {
                it == RecHeadKind.CYRILLIC_ESLAV || it == RecHeadKind.LATIN
            }
        )

        PaddleOcrManager.trimMemory(aggressive = true)
        assertFalse("Aggressive trimMemory must close det session", PaddleOcrManager.isDetSessionLoaded())
        assertEquals("Aggressive trimMemory must close all rec sessions", 0, PaddleOcrManager.activeRecSessionCount())

        val reloadBmp = renderPage(listOf(DrawnLine("Reload after trim 2026", 120f, 180f, 44f)))
        try {
            val payload = recognize(reloadBmp)
            val full = payload.lines.joinToString(" ") { it.text }
            assertTrue("Transparent reload after aggressive trim failed: '$full'", full.contains("Reload after trim"))
            assertTrue("Det session should be reloaded on demand", PaddleOcrManager.isDetSessionLoaded())
            assertTrue("At least one rec session should be reloaded on demand", PaddleOcrManager.activeRecSessionCount() >= 1)
        } finally {
            reloadBmp.recycle()
        }
    }

    @Test
    fun stickyBaseHeadAndUprightFastPathStillHandleSuddenMixedAndInvertedLines() {
        val w = 1400
        val h = 1050
        val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        try {
            val canvas = Canvas(bmp)
            canvas.drawColor(Color.WHITE)
            val paint = textPaint(44f)
            canvas.drawText("Первый абзац документа", 120f, 120f, paint)
            canvas.drawText("Вторая строка проверки", 120f, 250f, paint)
            canvas.drawText("Третья строка отчета", 120f, 380f, paint)
            canvas.drawText("Поездка в Łódź и München", 120f, 520f, paint)
            canvas.drawText("Quarterly summary 2026", 120f, 660f, paint)

            val invText = "UPSIDE DOWN FOOTER"
            val invW = paint.measureText(invText)
            canvas.save()
            canvas.rotate(180f, 120f + invW / 2f, 820f)
            canvas.drawText(invText, 120f, 835f, paint)
            canvas.restore()

            val payload = runBlocking {
                PaddleOcrManager.recognize(
                    bitmap = bmp,
                    pageTextHint = "",
                    zoomPermille = 1000,
                    tileX = 0,
                    tileY = 0,
                    docWidth = w.toFloat(),
                    docHeight = h.toFloat(),
                    preferredLanguageCode = "ru"
                )
            }
            val full = payload.lines.joinToString("\n") { it.text }
            for (expected in listOf(
                "Первый абзац",
                "Вторая строка",
                "Третья строка",
                "Łódź",
                "München",
                "Quarterly summary",
                "UPSIDE DOWN FOOTER"
            )) {
                assertTrue("Expected '$expected' in fast-path OCR output:\n$full", full.contains(expected))
            }
        } finally {
            bmp.recycle()
        }
    }

    @Test
    fun recognizesSinglePageWithSixMixedScriptsIncludingCjkWithTrailingDigits() {
        val w = 1400
        val h = 1100
        val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        try {
            val canvas = Canvas(bmp)
            canvas.drawColor(Color.WHITE)
            fun p(tf: Typeface) = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = Color.BLACK
                textSize = 48f
                typeface = tf
            }
            canvas.drawText("Поездка в Łódź и München", 110f, 130f, p(Typeface.SANS_SERIF))
            canvas.drawText(
                "مرحبا بالعالم",
                160f,
                280f,
                p(loadHostScriptTypeface("/System/Library/Fonts/SFArabic.ttf", "/System/Library/Fonts/GeezaPro.ttc"))
            )
            canvas.drawText(
                "שלום עולם",
                160f,
                430f,
                p(loadHostScriptTypeface("/System/Library/Fonts/SFHebrew.ttf", "/System/Library/Fonts/ArialHB.ttc"))
            )
            canvas.drawText(
                "東京テスト 2026",
                160f,
                580f,
                p(loadHostScriptTypeface("/System/Library/Fonts/Hiragino Sans GB.ttc"))
            )
            canvas.drawText(
                "안녕하세요 2026",
                160f,
                730f,
                p(loadHostScriptTypeface("/System/Library/Fonts/AppleSDGothicNeo.ttc"))
            )
            val invPaint = p(Typeface.SANS_SERIF)
            val invText = "UPSIDE DOWN CHECK 2026"
            val invW = invPaint.measureText(invText)
            canvas.save()
            canvas.rotate(180f, 340f + invW / 2f, 900f)
            canvas.drawText(invText, 340f, 916f, invPaint)
            canvas.restore()

            val payload = runBlocking {
                PaddleOcrManager.recognize(
                    bitmap = bmp,
                    pageTextHint = "",
                    zoomPermille = 1000,
                    tileX = 0,
                    tileY = 0,
                    docWidth = w.toFloat(),
                    docHeight = h.toFloat(),
                    preferredLanguageCode = "en"
                )
            }
            val full = payload.lines.joinToString("\n") { it.text }
            for (expected in listOf(
                "Поездка",
                "Łódź",
                "München",
                "مرحبا بالعالم",
                "שלום עולם",
                "東京テスト",
                "안녕하세요",
                "UPSIDE DOWN CHECK 2026"
            )) {
                assertTrue("Expected '$expected' in 6-script mixed page OCR output:\n$full", full.contains(expected))
            }
            val cjkLine = payload.lines.firstOrNull { it.text.contains("東京テスト") }?.text.orEmpty()
            assertTrue("Expected CJK line to include trailing digits 2026, got '$cjkLine'", cjkLine.contains("2026"))
            val koLine = payload.lines.firstOrNull { it.text.contains("안녕하세요") }?.text.orEmpty()
            assertTrue("Expected Korean line to include trailing digits 2026, got '$koLine'", koLine.contains("2026"))
        } finally {
            bmp.recycle()
        }
    }

    @Test
    fun rowStreamedContrastDetectorHandles4kBitmapCleanly() {
        val w = 3840
        val h = 2160
        val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        try {
            val canvas = Canvas(bmp)
            canvas.drawColor(Color.WHITE)
            val paint = textPaint(60f)
            val baselines = listOf(340f, 1080f, 1820f)
            canvas.drawText("FourK Resolution Header Benchmark 2026", 260f, baselines[0], paint)
            canvas.drawText("Middle paragraph line with sharp contrast", 260f, baselines[1], paint)
            canvas.drawText("Bottom footer line verification sample", 260f, baselines[2], paint)

            val boxes = detectBipolarHighContrastLineBoxes(bmp)
            assertTrue("Expected at least 3 detected lines on 4K bitmap, got ${boxes.size}: $boxes", boxes.size >= 3)
            for (baseline in baselines) {
                val matched = boxes.any { box ->
                    box.top <= baseline.toInt() && box.bottom >= (baseline - 60f).toInt() && box.width() >= 400
                }
                assertTrue("Expected detected box overlapping baseline=$baseline in $boxes", matched)
            }
        } finally {
            bmp.recycle()
        }
    }

    @Test
    fun disambiguatesPureHomoglyphLinesUsingDocumentContextAndLocale() {
        // 1. English invoice with Line 1 pure-homoglyph "TAX" and footer "MAP" opened on a Russian phone ("ru")
        val enPage = renderPage(
            listOf(
                DrawnLine("TAX", 120f, 140f, 48f),
                DrawnLine("Quarterly Invoice Report 2026", 120f, 280f, 44f),
                DrawnLine("Payment Terms Net 30 Days", 120f, 420f, 44f),
                DrawnLine("MAP", 120f, 560f, 48f)
            )
        )
        try {
            val payload = recognize(enPage, languageCode = "ru")
            val texts = payload.lines.map { it.text.trim() }
            assertTrue("English invoice must keep ASCII 'TAX' (not Cyrillic 'ТАХ'), got: $texts", texts.any { it == "TAX" })
            assertTrue("English invoice must keep ASCII 'MAP' (not Cyrillic 'МАР'), got: $texts", texts.any { it == "MAP" })
            val taxLineIdx = payload.lines.indexOfFirst { it.text.trim() == "TAX" }
            val taxChars = payload.chars.filter { it.lineIndex == taxLineIdx }.joinToString("") { it.text }
            assertEquals("Character-level array must match ASCII 'TAX'", "TAX", taxChars)
        } finally {
            enPage.recycle()
        }

        // 2. Russian document with Line 1 pure-homoglyph "СОК" and footer "АВТО" opened on an English phone ("en")
        val ruPage = renderPage(
            listOf(
                DrawnLine("СОК", 120f, 140f, 48f),
                DrawnLine("Натуральный яблочный напиток", 120f, 280f, 44f),
                DrawnLine("Срок годности 12 месяцев", 120f, 420f, 44f),
                DrawnLine("АВТО", 120f, 560f, 48f)
            )
        )
        try {
            val payload = recognize(ruPage, languageCode = "en")
            val texts = payload.lines.map { it.text.trim() }
            assertTrue("Russian page must keep Cyrillic 'СОК' (not Latin 'COK'), got: $texts", texts.any { it == "СОК" })
            assertTrue("Russian page must keep Cyrillic 'АВТО' (not Latin 'ABTO'), got: $texts", texts.any { it == "АВТО" })
            val sokLineIdx = payload.lines.indexOfFirst { it.text.trim() == "СОК" }
            val sokChars = payload.chars.filter { it.lineIndex == sokLineIdx }.joinToString("") { it.text }
            assertEquals("Character-level array must match Cyrillic 'СОК'", "СОК", sokChars)
        } finally {
            ruPage.recycle()
        }

        // 3. Single-line pure-homoglyph images use locale preference cleanly
        val singleTax = renderPage(listOf(DrawnLine("TAX", 140f, 200f, 52f)))
        try {
            val texts = recognize(singleTax, languageCode = "en").lines.map { it.text.trim() }
            assertTrue("Single-line 'TAX' with en locale must be ASCII Latin, got: $texts", texts.any { it == "TAX" })
        } finally {
            singleTax.recycle()
        }
        val singleSok = renderPage(listOf(DrawnLine("СОК", 140f, 200f, 52f)))
        try {
            val texts = recognize(singleSok, languageCode = "ru").lines.map { it.text.trim() }
            assertTrue("Single-line 'СОК' with ru locale must be Cyrillic, got: $texts", texts.any { it == "СОК" })
        } finally {
            singleSok.recycle()
        }

        // 4. Bilingual 50/50 page preserves local paragraph script for each homoglyph line
        val bilingual = Bitmap.createBitmap(1400, 1280, Bitmap.Config.ARGB_8888)
        try {
            val canvas = Canvas(bilingual)
            canvas.drawColor(Color.WHITE)
            val paint = textPaint(42f)
            canvas.drawText("Первый русский абзац текста", 120f, 120f, paint)
            canvas.drawText("Вторая строка русского раздела", 120f, 250f, paint)
            canvas.drawText("Третья строка русского блока", 120f, 380f, paint)
            canvas.drawText("СОК", 120f, 510f, paint)
            canvas.drawText("First English paragraph heading", 120f, 670f, paint)
            canvas.drawText("Second English summary sentence", 120f, 800f, paint)
            canvas.drawText("Third English documentation line", 120f, 930f, paint)
            canvas.drawText("TAX", 120f, 1060f, paint)

            val payload = runBlocking {
                PaddleOcrManager.recognize(
                    bitmap = bilingual,
                    pageTextHint = "",
                    zoomPermille = 1000,
                    tileX = 0,
                    tileY = 0,
                    docWidth = 1400f,
                    docHeight = 1280f,
                    preferredLanguageCode = "en"
                )
            }
            val texts = payload.lines.map { it.text.trim() }
            assertTrue("Bilingual page must keep Cyrillic 'СОК' in Russian section, got: $texts", texts.any { it == "СОК" })
            assertTrue("Bilingual page must keep ASCII 'TAX' in English section, got: $texts", texts.any { it == "TAX" })
        } finally {
            bilingual.recycle()
        }
    }

    @Test
    fun stickySpecializedHeadDecaysAfterConsecutiveBaseScriptLinesAndResumesOnDemand() {
        // Part A: Compare (1 Arabic header + 2 Russian lines) vs (1 Arabic header + 6 Russian lines + 1 sudden Arabic footer)
        // Adding 4 extra Russian lines after decay MUST add 0 ARABIC calls, 0 LATIN calls, and exactly 4 CYRILLIC_ESLAV calls!
        val w = 1400
        val arFont = loadHostScriptTypeface("/System/Library/Fonts/SFArabic.ttf", "/System/Library/Fonts/GeezaPro.ttc")
        val arPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.BLACK; textSize = 52f; typeface = arFont }
        val ruPaint = textPaint(42f)

        val pageShort = Bitmap.createBitmap(w, 600, Bitmap.Config.ARGB_8888)
        val shortArabic: Int
        val shortLatin: Int
        val shortEslav: Int
        try {
            val canvas = Canvas(pageShort)
            canvas.drawColor(Color.WHITE)
            canvas.drawText("مرحبا بالعالم", 140f, 120f, arPaint)
            canvas.drawText("Первый абзац документа", 140f, 270f, ruPaint)
            canvas.drawText("Вторая строка проверки", 140f, 410f, ruPaint)
            PaddleOcrManager.trimMemory(aggressive = false)
            PaddleOcrManager.resetRecHeadInvocationCountsForTest()
            runBlocking {
                PaddleOcrManager.recognize(
                    bitmap = pageShort,
                    pageTextHint = "",
                    zoomPermille = 1000,
                    tileX = 0,
                    tileY = 0,
                    docWidth = w.toFloat(),
                    docHeight = 600f,
                    preferredLanguageCode = "en"
                )
            }
            shortArabic = PaddleOcrManager.recHeadInvocationCountForTest(RecHeadKind.ARABIC)
            shortLatin = PaddleOcrManager.recHeadInvocationCountForTest(RecHeadKind.LATIN)
            shortEslav = PaddleOcrManager.recHeadInvocationCountForTest(RecHeadKind.CYRILLIC_ESLAV)
        } finally {
            pageShort.recycle()
        }

        val pageLongRu = Bitmap.createBitmap(w, 1120, Bitmap.Config.ARGB_8888)
        try {
            val canvas = Canvas(pageLongRu)
            canvas.drawColor(Color.WHITE)
            canvas.drawText("مرحبا بالعالم", 140f, 120f, arPaint)
            canvas.drawText("Первый абзац документа", 140f, 270f, ruPaint)
            canvas.drawText("Вторая строка проверки", 140f, 410f, ruPaint)
            canvas.drawText("Третья строка отчета", 140f, 550f, ruPaint)
            canvas.drawText("Четвертая строка текста", 140f, 690f, ruPaint)
            canvas.drawText("Пятая строка договора", 140f, 830f, ruPaint)
            canvas.drawText("Шестая строка раздела", 140f, 970f, ruPaint)

            PaddleOcrManager.trimMemory(aggressive = false)
            PaddleOcrManager.resetRecHeadInvocationCountsForTest()
            val payload = runBlocking {
                PaddleOcrManager.recognize(
                    bitmap = pageLongRu,
                    pageTextHint = "",
                    zoomPermille = 1000,
                    tileX = 0,
                    tileY = 0,
                    docWidth = w.toFloat(),
                    docHeight = 1120f,
                    preferredLanguageCode = "en"
                )
            }
            val full = payload.lines.joinToString("\n") { it.text }
            for (expected in listOf(
                "مرحبا",
                "Первый абзац",
                "Вторая строка",
                "Третья строка",
                "Четвертая строка",
                "Пятая строка",
                "Шестая строка"
            )) {
                assertTrue("Expected '$expected' in output:\n$full", full.contains(expected))
            }
            val deltaArabic = PaddleOcrManager.recHeadInvocationCountForTest(RecHeadKind.ARABIC) - shortArabic
            val deltaLatin = PaddleOcrManager.recHeadInvocationCountForTest(RecHeadKind.LATIN) - shortLatin
            val deltaEslav = PaddleOcrManager.recHeadInvocationCountForTest(RecHeadKind.CYRILLIC_ESLAV) - shortEslav
            assertEquals("After 2 Russian lines, 4 extra Russian lines must trigger 0 ARABIC calls", 0, deltaArabic)
            assertEquals("After decay, stickyBaseHead must trigger 0 LATIN calls on 4 extra Russian lines", 0, deltaLatin)
            assertEquals("4 extra Russian lines must trigger exactly 4 CYRILLIC_ESLAV calls", 4, deltaEslav)
        } finally {
            pageLongRu.recycle()
        }

        // Part A2: Sudden Arabic footer AFTER decay must still be rescued via fallback cascade
        val pageWithFooter = Bitmap.createBitmap(w, 1300, Bitmap.Config.ARGB_8888)
        try {
            val canvas = Canvas(pageWithFooter)
            canvas.drawColor(Color.WHITE)
            canvas.drawText("مرحبا بالعالم", 140f, 120f, arPaint)
            canvas.drawText("Первый абзац документа", 140f, 270f, ruPaint)
            canvas.drawText("Вторая строка проверки", 140f, 410f, ruPaint)
            canvas.drawText("Третья строка отчета", 140f, 550f, ruPaint)
            canvas.drawText("Четвертая строка текста", 140f, 690f, ruPaint)
            canvas.drawText("مرحبا بالعالم", 140f, 860f, arPaint)
            val payload = runBlocking {
                PaddleOcrManager.recognize(
                    bitmap = pageWithFooter,
                    pageTextHint = "",
                    zoomPermille = 1000,
                    tileX = 0,
                    tileY = 0,
                    docWidth = w.toFloat(),
                    docHeight = 1300f,
                    preferredLanguageCode = "en"
                )
            }
            val arabicLineCount = payload.lines.count { it.text.contains("مرحبا") }
            assertEquals(
                "Both Arabic header and sudden Arabic footer after decay must decode: ${payload.lines.map { it.text }}",
                2,
                arabicLineCount
            )
        } finally {
            pageWithFooter.recycle()
        }

        // Part B: 6-line English page opened with Japanese UI locale ("ja") must suppress wasted CJK lead after 2 lines
        val enPage = Bitmap.createBitmap(1400, 1020, Bitmap.Config.ARGB_8888)
        try {
            val canvas = Canvas(enPage)
            canvas.drawColor(Color.WHITE)
            val paint = textPaint(42f)
            val enLines = listOf(
                "Quarterly Revenue Overview",
                "Operating Expenses Summary",
                "Customer Retention Metrics",
                "Engineering Delivery Schedule",
                "Regional Growth Projections",
                "Annual Compliance Statement"
            )
            for ((i, line) in enLines.withIndex()) {
                canvas.drawText(line, 120f, 120f + i * 145f, paint)
            }

            PaddleOcrManager.trimMemory(aggressive = false)
            PaddleOcrManager.resetRecHeadInvocationCountsForTest()
            val payload = runBlocking {
                PaddleOcrManager.recognize(
                    bitmap = enPage,
                    pageTextHint = "",
                    zoomPermille = 1000,
                    tileX = 0,
                    tileY = 0,
                    docWidth = 1400f,
                    docHeight = 1020f,
                    preferredLanguageCode = "ja"
                )
            }
            val full = payload.lines.joinToString("\n") { it.text }
            for (line in enLines) {
                assertTrue("Expected '$line' with ja UI locale:\n$full", full.contains(line.substringBefore(' ')))
            }
            val cjkCalls = PaddleOcrManager.recHeadInvocationCountForTest(RecHeadKind.PRIMARY_MULTILINGUAL)
            val eslavCalls = PaddleOcrManager.recHeadInvocationCountForTest(RecHeadKind.CYRILLIC_ESLAV)
            assertTrue("Locale CJK lead must be suppressed after 2 English lines (expected <= 2 calls, got $cjkCalls)", cjkCalls <= 2)
            assertTrue("Latin stickyBaseHead must skip CYRILLIC_ESLAV on lines 3..6 (expected <= 2 calls, got $eslavCalls)", eslavCalls <= 2)
        } finally {
            enPage.recycle()
        }

        // Part C: Pure-digit lines between Japanese lines must NOT decay stickySpecializedHead
        val jaFont = loadHostScriptTypeface("/System/Library/Fonts/Hiragino Sans GB.ttc")
        val jaNumericPage = Bitmap.createBitmap(1200, 760, Bitmap.Config.ARGB_8888)
        try {
            val canvas = Canvas(jaNumericPage)
            canvas.drawColor(Color.WHITE)
            val jaPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.BLACK; textSize = 50f; typeface = jaFont }
            canvas.drawText("東京テスト", 140f, 130f, jaPaint)
            canvas.drawText("2026", 140f, 290f, jaPaint)
            canvas.drawText("100%", 140f, 450f, jaPaint)
            canvas.drawText("日本語テスト", 140f, 610f, jaPaint)

            PaddleOcrManager.trimMemory(aggressive = false)
            PaddleOcrManager.resetRecHeadInvocationCountsForTest()
            val payload = runBlocking {
                PaddleOcrManager.recognize(
                    bitmap = jaNumericPage,
                    pageTextHint = "",
                    zoomPermille = 1000,
                    tileX = 0,
                    tileY = 0,
                    docWidth = 1200f,
                    docHeight = 760f,
                    preferredLanguageCode = "en"
                )
            }
            val full = payload.lines.joinToString("\n") { it.text }
            assertTrue("Expected '東京テスト' in:\n$full", full.contains("東京テスト"))
            assertTrue("Expected '2026' in:\n$full", full.contains("2026"))
            assertTrue("Expected '日本語テスト' in:\n$full", full.contains("日本語テスト"))
            val arabicFallbackCalls = PaddleOcrManager.recHeadInvocationCountForTest(RecHeadKind.ARABIC)
            assertEquals("Sticky CJK head must survive numeric lines so Arabic fallback never runs", 0, arabicFallbackCalls)
        } finally {
            jaNumericPage.recycle()
        }
    }

    @Test
    fun cascadeReusesBasePassWithoutDuplicateRunsAndHandlesUpsideDownNonLatin() {
        // 1. Single upright Arabic line with no language hint ("en"):
        //    must reuse Stage 1/2 base runs (<=2 eslav, <=2 latin), run ARABIC exactly once (no altCasc),
        //    and never touch later cascade heads (KOREAN/HEBREW/GREEK/DEVANAGARI/THAI == 0).
        val arFont = loadHostScriptTypeface("/System/Library/Fonts/SFArabic.ttf", "/System/Library/Fonts/GeezaPro.ttc")
        val arBmp = Bitmap.createBitmap(1000, 260, Bitmap.Config.ARGB_8888)
        try {
            val canvas = Canvas(arBmp)
            canvas.drawColor(Color.WHITE)
            val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.BLACK; textSize = 54f; typeface = arFont }
            canvas.drawText("مرحبا بالعالم", 140f, 150f, paint)

            PaddleOcrManager.trimMemory(aggressive = false)
            PaddleOcrManager.resetRecHeadInvocationCountsForTest()
            val payload = runBlocking {
                PaddleOcrManager.recognize(
                    bitmap = arBmp,
                    pageTextHint = "",
                    zoomPermille = 1000,
                    tileX = 0,
                    tileY = 0,
                    docWidth = 1000f,
                    docHeight = 260f,
                    preferredLanguageCode = "en"
                )
            }
            val full = payload.lines.joinToString(" ") { it.text }
            assertTrue("Expected Arabic text in '$full'", full.contains("مرحبا") && full.contains("بالعالم"))

            val eslavCalls = PaddleOcrManager.recHeadInvocationCountForTest(RecHeadKind.CYRILLIC_ESLAV)
            val latinCalls = PaddleOcrManager.recHeadInvocationCountForTest(RecHeadKind.LATIN)
            val arabicCalls = PaddleOcrManager.recHeadInvocationCountForTest(RecHeadKind.ARABIC)
            val tailCalls = listOf(
                RecHeadKind.KOREAN, RecHeadKind.HEBREW, RecHeadKind.GREEK,
                RecHeadKind.DEVANAGARI, RecHeadKind.THAI
            ).sumOf { PaddleOcrManager.recHeadInvocationCountForTest(it) }

            assertTrue("Base CYRILLIC_ESLAV must not re-run during cascade (expected <= 2, got $eslavCalls)", eslavCalls <= 2)
            assertTrue("Base LATIN must not re-run during cascade (expected <= 2, got $latinCalls)", latinCalls <= 2)
            assertEquals("Upright Arabic line must run ARABIC exactly once (no wasted upside-down altCasc)", 1, arabicCalls)
            assertEquals("Early exit on Arabic must skip all remaining specialized heads", 0, tailCalls)
        } finally {
            arBmp.recycle()
        }

        // 2. 180° upside-down Japanese line with no language hint ("en") must still flip and decode accurately
        val jaFont = loadHostScriptTypeface("/System/Library/Fonts/Hiragino Sans GB.ttc")
        val invJaBmp = Bitmap.createBitmap(1000, 280, Bitmap.Config.ARGB_8888)
        try {
            val canvas = Canvas(invJaBmp)
            canvas.drawColor(Color.WHITE)
            val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.BLACK; textSize = 54f; typeface = jaFont }
            val text = "東京テスト 2026"
            val tw = paint.measureText(text)
            canvas.save()
            canvas.rotate(180f, 180f + tw / 2f, 140f)
            canvas.drawText(text, 180f, 158f, paint)
            canvas.restore()

            val payload = runBlocking {
                PaddleOcrManager.recognize(
                    bitmap = invJaBmp,
                    pageTextHint = "",
                    zoomPermille = 1000,
                    tileX = 0,
                    tileY = 0,
                    docWidth = 1000f,
                    docHeight = 280f,
                    preferredLanguageCode = "en"
                )
            }
            val full = payload.lines.joinToString(" ") { it.text }
            assertTrue("180° upside-down Japanese must still flip & decode cleanly, got '$full'", full.contains("東京テスト") && full.contains("2026"))
        } finally {
            invJaBmp.recycle()
        }
    }

    @Test
    fun recognizesSingleCharRareScriptSymbolsWithoutCorruptingSingleLatinLetters() {
        val greekFont = loadHostScriptTypeface("/System/Library/Fonts/Supplemental/Arial.ttf")
        val cjkFont = loadHostScriptTypeface("/System/Library/Fonts/Hiragino Sans GB.ttc")
        val koFont = loadHostScriptTypeface("/System/Library/Fonts/AppleSDGothicNeo.ttc")

        val rareSingles = listOf(
            Triple("Greek Omega", listOf("Ω"), greekFont),
            Triple("Greek Psi", listOf("Ψ"), greekFont),
            Triple("Greek Phi", listOf("Φ"), greekFont),
            Triple("Greek Sigma", listOf("Σ", "∑"), greekFont),
            Triple("Greek Pi", listOf("π", "Π"), greekFont),
            Triple("CJK Zhong", listOf("中"), cjkFont),
            Triple("CJK Den", listOf("電"), cjkFont),
            Triple("Korean Han", listOf("한"), koFont)
        )
        val mismatches = ArrayList<String>()
        for ((label, accepted, tf) in rareSingles) {
            val symbol = accepted.first()
            val bmp = Bitmap.createBitmap(420, 220, Bitmap.Config.ARGB_8888)
            try {
                val canvas = Canvas(bmp)
                canvas.drawColor(Color.WHITE)
                val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                    color = Color.BLACK
                    textSize = 72f
                    typeface = tf
                }
                canvas.drawText(symbol, 160f, 145f, paint)
                val payload = runBlocking {
                    PaddleOcrManager.recognize(
                        bitmap = bmp,
                        pageTextHint = "",
                        zoomPermille = 1000,
                        tileX = 0,
                        tileY = 0,
                        docWidth = 420f,
                        docHeight = 220f,
                        preferredLanguageCode = "en"
                    )
                }
                val full = payload.lines.joinToString(" ") { it.text }.trim()
                if (accepted.none { full.contains(it) }) {
                    mismatches.add("$label: expected one of $accepted, got '$full'")
                }
            } finally {
                bmp.recycle()
            }
        }

        // Negative safety guard: single-char Latin letters & homoglyphs must NOT turn into Greek/CJK/Korean
        val latinChecks = listOf(
            "A" to setOf("A"),
            "B" to setOf("B"),
            "E" to setOf("E"),
            "O" to setOf("O", "0"),
            "Q" to setOf("Q"),
            "X" to setOf("X"),
            "4" to setOf("4")
        )
        for ((latinChar, allowed) in latinChecks) {
            val bmp = Bitmap.createBitmap(420, 220, Bitmap.Config.ARGB_8888)
            try {
                val canvas = Canvas(bmp)
                canvas.drawColor(Color.WHITE)
                val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                    color = Color.BLACK
                    textSize = 72f
                    typeface = Typeface.SANS_SERIF
                }
                canvas.drawText(latinChar, 165f, 145f, paint)
                val payload = runBlocking {
                    PaddleOcrManager.recognize(
                        bitmap = bmp,
                        pageTextHint = "",
                        zoomPermille = 1000,
                        tileX = 0,
                        tileY = 0,
                        docWidth = 420f,
                        docHeight = 220f,
                        preferredLanguageCode = "en"
                    )
                }
                val full = payload.lines.joinToString(" ") { it.text }.trim()
                if (full !in allowed) {
                    mismatches.add("Latin '$latinChar': expected one of $allowed, got '$full'")
                }
            } finally {
                bmp.recycle()
            }
        }
        assertTrue("Single-char OCR mismatches:\n${mismatches.joinToString("\n")}", mismatches.isEmpty())
    }

    @Test
    fun mergesMixedCyrillicAndDiacriticLatinWithNonEuropeanScriptsInSameLine() {
        val cjkFont = loadHostScriptTypeface("/System/Library/Fonts/Hiragino Sans GB.ttc")
        val arFont = loadHostScriptTypeface("/System/Library/Fonts/SFArabic.ttf", "/System/Library/Fonts/GeezaPro.ttc")
        val grkFont = loadHostScriptTypeface("/System/Library/Fonts/Supplemental/Arial.ttf")
        val koFont = loadHostScriptTypeface("/System/Library/Fonts/AppleSDGothicNeo.ttc")

        data class MixedLineCase(
            val label: String,
            val leftText: String,
            val rightText: String,
            val rightFont: Typeface,
            val expectedParts: List<String>
        )

        val cases = listOf(
            MixedLineCase("Cyrillic + Japanese", "Привет", "東京テスト", cjkFont, listOf("Привет", "東京テスト")),
            MixedLineCase("Cyrillic + Arabic RTL", "Москва", "مرحبا بالعالم", arFont, listOf("Москва", "مرحبا", "بالعالم")),
            MixedLineCase("Cyrillic + Greek", "Цена", "Καλημέρα", grkFont, listOf("Цена", "Καλημέρα")),
            MixedLineCase("Cyrillic + Korean", "Привет", "안녕하세요", koFont, listOf("Привет", "안녕")),
            MixedLineCase("Polish diacritics + Japanese", "Łódź", "東京テスト", cjkFont, listOf("Łódź", "東京テスト"))
        )

        val mismatches = ArrayList<String>()
        for (c in cases) {
            val bmp = Bitmap.createBitmap(1200, 260, Bitmap.Config.ARGB_8888)
            try {
                val canvas = Canvas(bmp)
                canvas.drawColor(Color.WHITE)
                val leftPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                    color = Color.BLACK
                    textSize = 52f
                    typeface = Typeface.SANS_SERIF
                }
                val rightPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                    color = Color.BLACK
                    textSize = 52f
                    typeface = c.rightFont
                }
                val startX = 120f
                val baseline = 150f
                canvas.drawText(c.leftText, startX, baseline, leftPaint)
                val rightX = startX + leftPaint.measureText(c.leftText) + 26f
                canvas.drawText(c.rightText, rightX, baseline, rightPaint)

                val payload = runBlocking {
                    PaddleOcrManager.recognize(
                        bitmap = bmp,
                        pageTextHint = "",
                        zoomPermille = 1000,
                        tileX = 0,
                        tileY = 0,
                        docWidth = 1200f,
                        docHeight = 260f,
                        preferredLanguageCode = "en"
                    )
                }
                val full = payload.lines.joinToString(" ") { it.text }.trim()
                val missing = c.expectedParts.filterNot { full.contains(it) }
                if (missing.isNotEmpty()) {
                    mismatches.add("${c.label}: missing $missing in '$full' lines=${payload.lines.map { "${it.text}@${it.rect}" }}")
                } else if (c.label.contains("Arabic")) {
                    val idxMarhaba = full.indexOf("مرحبا")
                    val idxBialam = full.indexOf("بالعالم")
                    if (idxMarhaba < 0 || idxBialam < 0 || idxMarhaba > idxBialam) {
                        mismatches.add("${c.label}: Arabic RTL word order must be 'مرحبا ... بالعالم', got '$full'")
                    }
                    // Verify space char between LTR 'Москва' and RTL 'مرحبا بالعالم' has a tight visual gap
                    // (not spanning across the Arabic run!)
                    val cyrChars = payload.chars.filter { it.text.any { ch -> ch in '\u0400'..'\u052F' } }
                    val arChars = payload.chars.filter { it.text.any { ch -> ch in '\u0600'..'\u06FF' } }
                    val cyrMaxX = cyrChars.maxOfOrNull { it.rect.right } ?: 0
                    val arMinX = arChars.minOfOrNull { it.rect.left } ?: 0
                    if (cyrMaxX <= 0 || arMinX <= cyrMaxX - 12) {
                        mismatches.add("${c.label}: expected Cyrillic on left (maxX=$cyrMaxX) and Arabic on right (minX=$arMinX)")
                    }
                    val badWideSpace = payload.chars.firstOrNull { ch ->
                        ch.text.isBlank() && ch.rect.width() > 90
                    }
                    if (badWideSpace != null) {
                        mismatches.add("${c.label}: space char quad unexpectedly spans across RTL text: ${badWideSpace.rect}")
                    }
                }
            } finally {
                bmp.recycle()
            }
        }
        assertTrue("Mixed-script same-line merge failures:\n${mismatches.joinToString("\n")}", mismatches.isEmpty())
    }

    @Test
    fun geometryPrioritizerAcceleratesColdSpecializedCascadeWithoutHurtingRecall() {
        val cjkFont = loadHostScriptTypeface("/System/Library/Fonts/Hiragino Sans GB.ttc")
        val arFont = loadHostScriptTypeface("/System/Library/Fonts/SFArabic.ttf", "/System/Library/Fonts/GeezaPro.ttc")
        val koFont = loadHostScriptTypeface("/System/Library/Fonts/AppleSDGothicNeo.ttc")
        val heFont = loadHostScriptTypeface("/System/Library/Fonts/SFHebrew.ttf", "/System/Library/Fonts/Supplemental/Arial.ttf")
        val elFont = loadHostScriptTypeface("/System/Library/Fonts/Supplemental/Arial.ttf")
        val hiFont = loadHostScriptTypeface("/System/Library/Fonts/Kohinoor.ttc", "/System/Library/Fonts/Supplemental/DevanagariMT.ttc")
        val thFont = loadHostScriptTypeface("/System/Library/Fonts/Thonburi.ttc", "/System/Library/Fonts/Supplemental/Ayuthaya.ttf")

        data class ColdScriptCase(
            val label: String,
            val text: String,
            val font: Typeface,
            val expectedHead: RecHeadKind,
            val expectedSubstr: String,
            val maxSpecCalls: Int
        )

        val specKinds = listOf(
            RecHeadKind.PRIMARY_MULTILINGUAL,
            RecHeadKind.ARABIC,
            RecHeadKind.KOREAN,
            RecHeadKind.HEBREW,
            RecHeadKind.GREEK,
            RecHeadKind.DEVANAGARI,
            RecHeadKind.THAI
        )

        val cases = listOf(
            ColdScriptCase("Devanagari", "नमस्ते दुनिया", hiFont, RecHeadKind.DEVANAGARI, "नमस्त", maxSpecCalls = 1),
            ColdScriptCase("Arabic", "مرحبا بالعالم", arFont, RecHeadKind.ARABIC, "مرحبا", maxSpecCalls = 1),
            ColdScriptCase("Thai", "สวัสดีครับ", thFont, RecHeadKind.THAI, "สวัสดี", maxSpecCalls = 1),
            ColdScriptCase("Japanese", "東京テスト", cjkFont, RecHeadKind.PRIMARY_MULTILINGUAL, "東京", maxSpecCalls = 1),
            ColdScriptCase("Korean", "안녕하세요", koFont, RecHeadKind.KOREAN, "안녕", maxSpecCalls = 2),
            ColdScriptCase("Hebrew", "שלום עולם", heFont, RecHeadKind.HEBREW, "שלום", maxSpecCalls = 2),
            ColdScriptCase("Greek", "Καλημέρα κόσμε", elFont, RecHeadKind.GREEK, "Καλημέρα", maxSpecCalls = 2)
        )

        var totalSpecCalls = 0
        val report = ArrayList<String>()
        val failures = ArrayList<String>()

        for (c in cases) {
            // Start each script cold (no resident specialized head) to test pure geometric prioritization
            PaddleOcrManager.trimMemory(aggressive = true)
            PaddleOcrManager.resetRecHeadInvocationCountsForTest()

            val bmp = Bitmap.createBitmap(1000, 220, Bitmap.Config.ARGB_8888)
            try {
                val canvas = Canvas(bmp)
                canvas.drawColor(Color.WHITE)
                val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                    color = Color.BLACK
                    textSize = 54f
                    typeface = c.font
                }
                canvas.drawText(c.text, 100f, 130f, paint)

                // Verify permutation invariant & sub-millisecond speed directly on strip crop
                val stripCrop = Bitmap.createBitmap(bmp, 85, 65, 560, 100)
                val t0 = System.nanoTime()
                val order = OcrScriptGeometryPrioritizer.prioritize(stripCrop, specKinds, emptySet())
                val elapsedUs = (System.nanoTime() - t0) / 1000L
                val feats = OcrScriptGeometryPrioritizer.extractFeatures(stripCrop)
                stripCrop.recycle()
                assertEquals(
                    "${c.label}: prioritizer must return exact permutation of candidates",
                    specKinds.toSet(),
                    order.toSet()
                )
                assertEquals(specKinds.size, order.size)

                val payload = runBlocking {
                    PaddleOcrManager.recognize(
                        bitmap = bmp,
                        pageTextHint = "",
                        zoomPermille = 1000,
                        tileX = 0,
                        tileY = 0,
                        docWidth = 1000f,
                        docHeight = 220f,
                        preferredLanguageCode = "en"
                    )
                }
                val full = payload.lines.joinToString(" ") { it.text }.trim()
                val specCalls = specKinds.sumOf { PaddleOcrManager.recHeadInvocationCountForTest(it) }
                totalSpecCalls += specCalls
                val rank = order.indexOf(c.expectedHead) + 1
                report.add("${c.label}: rank=$rank/${specKinds.size} order=${order.take(3)} specCalls=$specCalls us=$elapsedUs text='$full' feats=$feats")
                if (!full.contains(c.expectedSubstr)) {
                    failures.add("${c.label}: expected '${c.expectedSubstr}' in '$full'")
                }
                if (specCalls > c.maxSpecCalls) {
                    failures.add("${c.label}: specCalls=$specCalls > ${c.maxSpecCalls} (rank=$rank order=$order feats=$feats)")
                }
            } finally {
                bmp.recycle()
            }
        }
        // Static default order across these 7 scripts requires 1+2+3+4+5+6+7 = 28 specialized invocations.
        if (totalSpecCalls > 10) {
            failures.add("Total specialized calls across 7 cold scripts was $totalSpecCalls (expected <= 10 vs 28 static)")
        }

        // Verify upside-down (180°) Devanagari does NOT falsely trigger upright shirorekha guard and still decodes!
        val flippedHiBmp = Bitmap.createBitmap(1000, 220, Bitmap.Config.ARGB_8888)
        try {
            val canvas = Canvas(flippedHiBmp)
            canvas.drawColor(Color.WHITE)
            canvas.rotate(180f, 500f, 110f)
            val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = Color.BLACK
                textSize = 54f
                typeface = hiFont
            }
            canvas.drawText("नमस्ते दुनिया", 260f, 130f, paint)
            val stripCrop = Bitmap.createBitmap(flippedHiBmp, 380, 65, 420, 100)
            val falseShirorekha = OcrScriptGeometryPrioritizer.hasStrongUprightShirorekha(stripCrop)
            stripCrop.recycle()
            if (falseShirorekha) {
                failures.add("Upside-down Devanagari falsely triggered hasStrongUprightShirorekha")
            }
            val payload = runBlocking {
                PaddleOcrManager.recognize(
                    bitmap = flippedHiBmp,
                    pageTextHint = "",
                    zoomPermille = 1000,
                    tileX = 0,
                    tileY = 0,
                    docWidth = 1000f,
                    docHeight = 220f,
                    preferredLanguageCode = "en"
                )
            }
            val full = payload.lines.joinToString(" ") { it.text }.trim()
            if (!full.contains("नमस्त")) {
                failures.add("Upside-down Devanagari failed to decode: got '$full'")
            }
        } finally {
            flippedHiBmp.recycle()
        }

        assertTrue(
            "Geometry prioritization failures:\n${failures.joinToString("\n")}\nDetails:\n${report.joinToString("\n")}",
            failures.isEmpty()
        )
    }

    @Test
    fun bidiVisualDirectionBracketsHarakatUrlsSignedCurrencyAndVisualWordOrderWork() {
        fun toTokens(s: String): List<DecodedCtcToken> =
            s.mapIndexed { idx, ch -> DecodedCtcToken(ch.toString(), idx * 2, idx * 2 + 1, 0.95f) }

        // 1. Visual LTR-majority line starting with an RTL word must NOT reverse the English tail
        assertEquals(
            "שלום means hello in Hebrew",
            OcrBidiUtils.reorderVisualCtcTokensToLogical(toTokens("םולש means hello in Hebrew")).first
        )

        // 2. UAX #9 bracket mirroring for RTL-enclosed numbers/RTL words vs N0 LTR-enclosed parens
        assertEquals(
            "שלום (2026) עולם",
            OcrBidiUtils.reorderVisualCtcTokensToLogical(toTokens("םלוע (2026) םולש")).first
        )
        assertEquals(
            "שלום (New York) עולם",
            OcrBidiUtils.reorderVisualCtcTokensToLogical(toTokens("םלוע (New York) םולש")).first
        )

        // 3. Arabic harakat combining mark (fatha U+064E) stays AFTER its base letter when reversed
        //    both for normal trailing mark `[ب, ا, ب, َ]` and leading visual mark `[َ, ب, ا, ب]`
        val visualHarakat = listOf("ب", "ا", "ب", "\u064E").mapIndexed { idx, s ->
            DecodedCtcToken(s, idx * 2, idx * 2 + 1, 0.95f)
        }
        assertEquals(
            "ب\u064Eاب",
            OcrBidiUtils.reorderVisualCtcTokensToLogical(visualHarakat).first
        )
        val leadingVisualHarakat = listOf("\u064E", "ب", "ا", "ب").mapIndexed { idx, s ->
            DecodedCtcToken(s, idx * 2, idx * 2 + 1, 0.95f)
        }
        assertEquals(
            "باب\u064E",
            OcrBidiUtils.reorderVisualCtcTokensToLogical(leadingVisualHarakat).first
        )

        // 4. URLs, comma-separated LTR phrases, and signed currency prefixes stay intact inside RTL lines
        assertEquals(
            "שלום https://example.com/a?x=1&y=2 עולם",
            OcrBidiUtils.reorderVisualCtcTokensToLogical(toTokens("םלוע https://example.com/a?x=1&y=2 םולש")).first
        )
        assertEquals(
            "שלום New York, USA עולם",
            OcrBidiUtils.reorderVisualCtcTokensToLogical(toTokens("םלוע New York, USA םולש")).first
        )
        assertEquals(
            "שלום -\$5 +\$10 עולם",
            OcrBidiUtils.reorderVisualCtcTokensToLogical(toTokens("םלוע +\$10 -\$5 םולש")).first
        )

        // 5. Visual word reordering preserves RTL order for separate numbers & bridges numeric RTL islands in LTR lines
        val (rtlLine, rtlOrdered) = OcrBidiUtils.orderVisualWordsToLogical(listOf("עולם", "100", "200", "שלום")) { it }
        assertTrue(rtlLine)
        assertEquals(listOf("שלום", "200", "100", "עולם"), rtlOrdered.map { it.item })

        val (ltrLine, ltrOrdered) = OcrBidiUtils.orderVisualWordsToLogical(listOf("Hello", "world", "עולם", "2026", "שלום")) { it }
        assertFalse(ltrLine)
        assertEquals(listOf("Hello", "world", "שלום", "2026", "עולם"), ltrOrdered.map { it.item })
    }
}
