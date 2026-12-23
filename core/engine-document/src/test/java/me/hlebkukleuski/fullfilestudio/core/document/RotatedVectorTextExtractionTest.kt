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

package me.hlebkukleuski.fullfilestudio.core.document

import android.os.ParcelFileDescriptor
import java.io.ByteArrayOutputStream
import java.nio.charset.StandardCharsets
import java.util.Locale
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.atan2
import me.hlebkukleuski.fullfilestudio.core.document.svg.SvgDoc
import me.hlebkukleuski.fullfilestudio.core.document.svg.SvgDocumentSession
import me.hlebkukleuski.fullfilestudio.core.security.ZeroCacheReadableSource
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class RotatedVectorTextExtractionTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private fun buildSinglePagePdf(contentStream: String, pageExtraDict: String = ""): ByteArray {
        val out = ByteArrayOutputStream()
        val offsets = HashMap<Int, Int>()
        fun writeAscii(s: String) = out.write(s.toByteArray(StandardCharsets.ISO_8859_1))
        fun writeObj(objNum: Int, body: String) {
            offsets[objNum] = out.size()
            writeAscii("$objNum 0 obj\n$body\nendobj\n")
        }

        writeAscii("%PDF-1.7\n")
        val contentBytes = contentStream.toByteArray(StandardCharsets.ISO_8859_1)
        offsets[5] = out.size()
        writeAscii("5 0 obj\n<< /Length ${contentBytes.size} >>\nstream\n")
        out.write(contentBytes)
        writeAscii("\nendstream\nendobj\n")

        writeObj(4, "<< /Type /Font /Subtype /Type1 /BaseFont /Helvetica >>")
        writeObj(1, "<< /Type /Catalog /Pages 2 0 R >>")
        writeObj(2, "<< /Type /Pages /Count 1 /Kids [ 3 0 R ] /Resources << /Font << /F1 4 0 R >> >> >>")
        writeObj(3, "<< /Type /Page /Parent 2 0 R /MediaBox [ 0 0 600 800 ] $pageExtraDict /Contents 5 0 R >>")

        val xrefOffset = out.size()
        writeAscii("xref\n0 6\n")
        writeAscii("0000000000 65535 f \n")
        for (id in 1..5) {
            writeAscii(String.format(Locale.US, "%010d 00000 n \n", offsets[id] ?: 0))
        }
        writeAscii("trailer\n<< /Size 6 /Root 1 0 R >>\nstartxref\n$xrefOffset\n%%EOF\n")
        return out.toByteArray()
    }

    private fun angleDegOf(tag: NativeBoundsTagCodec.ParsedTag, pageW: Float, pageH: Float): Float {
        val vx = (tag.trX - tag.tlX) * pageW
        val vy = (tag.trY - tag.tlY) * pageH
        return (atan2(vy.toDouble(), vx.toDouble()) * 180.0 / PI).toFloat()
    }

    @Test
    fun pdfExtractorEmitsBoxForUprightAndExactQuadsForVerticalDiagonalAndPageRotate() {
        // Horizontal header + -90° vertical Y-axis label (bottom-to-top) + -30° diagonal stamp
        val content = """
            BT /F1 18 Tf 1 0 0 1 80 720 Tm (Horizontal Header) Tj ET
            BT /F1 16 Tf 0 1 -1 0 60 220 Tm (Vertical Axis) Tj ET
            BT /F1 20 Tf 0.866 0.5 -0.5 0.866 200 320 Tm (Diagonal Stamp) Tj ET
        """.trimIndent()
        val pdfFile = tempFolder.newFile("rotated_text.pdf")
        pdfFile.writeBytes(buildSinglePagePdf(content))

        ParcelFileDescriptor.open(pdfFile, ParcelFileDescriptor.MODE_READ_ONLY).use { pfd ->
            ZeroCacheReadableSource(pfd.fileDescriptor).use { src ->
                val extractor = PdfStructureTextExtractor(src)
                val lines = extractor.extractPageTextWithBoxes(0).lines().filter { it.isNotBlank() }
                assertEquals(3, lines.size)

                assertTrue("Upright line must keep [PDF_BOX:] format", lines[0].startsWith("[PDF_BOX:"))
                assertTrue("Vertical line must emit [PDF_QUAD:] format", lines[1].startsWith("[PDF_QUAD:"))
                assertTrue("Diagonal line must emit [PDF_QUAD:] format", lines[2].startsWith("[PDF_QUAD:"))

                val t0 = NativeBoundsTagCodec.parseLine(lines[0])
                val t1 = NativeBoundsTagCodec.parseLine(lines[1])
                val t2 = NativeBoundsTagCodec.parseLine(lines[2])
                assertNotNull(t0)
                assertNotNull(t1)
                assertNotNull(t2)
                assertEquals("Horizontal Header", t0!!.text)
                assertEquals("Vertical Axis", t1!!.text)
                assertEquals("Diagonal Stamp", t2!!.text)

                assertTrue("Header angle ${angleDegOf(t0, 600f, 800f)}°", abs(angleDegOf(t0, 600f, 800f)) <= 1.5f)
                assertTrue("Vertical Y-axis angle ${angleDegOf(t1, 600f, 800f)}° should be -90°", abs(angleDegOf(t1, 600f, 800f) + 90f) <= 1.5f)
                // PDF Y-up +30° CCW becomes -30° in screen Y-down coordinates
                assertTrue("Diagonal stamp angle ${angleDegOf(t2, 600f, 800f)}° should be -30°", abs(angleDegOf(t2, 600f, 800f) + 30f) <= 2.0f)
            }
        }

        // Page-level /Rotate 90 rotates horizontal text into +90° (top-to-bottom)
        val rotFile = tempFolder.newFile("page_rotate_90.pdf")
        rotFile.writeBytes(buildSinglePagePdf("BT /F1 18 Tf 1 0 0 1 80 700 Tm (Rotated Page) Tj ET", "/Rotate 90"))
        ParcelFileDescriptor.open(rotFile, ParcelFileDescriptor.MODE_READ_ONLY).use { pfd ->
            ZeroCacheReadableSource(pfd.fileDescriptor).use { src ->
                val extractor = PdfStructureTextExtractor(src)
                val line = extractor.extractPageTextWithBoxes(0).trim()
                assertTrue("Rotated page text must emit [PDF_QUAD:]", line.startsWith("[PDF_QUAD:"))
                val parsed = NativeBoundsTagCodec.parseLine(line)!!
                assertEquals("Rotated Page", parsed.text)
                // Effective displayed page dimensions after /Rotate 90 are 800 x 600
                val ang = angleDegOf(parsed, 800f, 600f)
                assertTrue("Page /Rotate 90 should turn upright text to +90°, got $ang°", abs(ang - 90f) <= 2.0f)
            }
        }
    }

    @Test
    fun svgExtractorEmitsOrientedQuadsForTransformedTextAndBoxesForUprightText() {
        val svg = """
            <svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 1000 1000">
              <text x="100" y="120" font-size="40">Upright Title</text>
              <text x="80" y="600" font-size="36" transform="rotate(-90 80 600)">Vertical Label</text>
              <g transform="translate(400, 400) rotate(30)">
                <text x="0" y="0" font-size="36">Tilted Group Text</text>
              </g>
            </svg>
        """.trimIndent()
        val doc = SvgDoc.parse(svg)
        val extracted = SvgDocumentSession.extractTextWithBoxes(doc, 1000f, 1000f)
        val lines = extracted.lines().filter { it.isNotBlank() }
        assertEquals(3, lines.size)

        assertTrue("Upright SVG text keeps [PDF_BOX:]", lines[0].startsWith("[PDF_BOX:"))
        assertTrue("Vertical SVG text emits [PDF_QUAD:]", lines[1].startsWith("[PDF_QUAD:"))
        assertTrue("Tilted group SVG text emits [PDF_QUAD:]", lines[2].startsWith("[PDF_QUAD:"))

        val t1 = NativeBoundsTagCodec.parseLine(lines[1])!!
        val t2 = NativeBoundsTagCodec.parseLine(lines[2])!!
        assertEquals("Vertical Label", t1.text)
        assertEquals("Tilted Group Text", t2.text)
        assertTrue("SVG -90° angle ${angleDegOf(t1, 1000f, 1000f)}°", abs(angleDegOf(t1, 1000f, 1000f) + 90f) <= 1.5f)
        assertTrue("SVG +30° angle ${angleDegOf(t2, 1000f, 1000f)}°", abs(angleDegOf(t2, 1000f, 1000f) - 30f) <= 1.5f)
        assertFalse(t1.isAxisAligned)
        assertFalse(t2.isAxisAligned)
    }

    @Test
    fun pdfStructureExtractorHandlesCrlfAndInheritedResourcesFromPagesTree() {
        val stream = "BT /F1 26 Tf 1 0 0 1 110 710 Tm (Vector PDF Upright Header) Tj ET\r\n" +
            "BT /F1 22 Tf 0 1 -1 0 90 190 Tm (Vertical Y-Axis Label 2026) Tj ET\r\n" +
            "BT /F1 26 Tf 0.866 0.5 -0.5 0.866 210 310 Tm (Diagonal Vector Stamp) Tj ET\r\n"
        val sb = StringBuilder()
        val offsets = IntArray(6)
        sb.append("%PDF-1.7\r\n")
        offsets[5] = sb.length
        sb.append("5 0 obj\r\n<< /Length ${stream.length} >>\r\nstream\r\n$stream\r\nendstream\r\nendobj\r\n")
        offsets[4] = sb.length
        sb.append("4 0 obj\r\n<< /Type /Font /Subtype /Type1 /BaseFont /Helvetica >>\r\nendobj\r\n")
        offsets[1] = sb.length
        sb.append("1 0 obj\r\n<< /Type /Catalog /Pages 2 0 R >>\r\nendobj\r\n")
        offsets[2] = sb.length
        sb.append("2 0 obj\r\n<< /Type /Pages /Count 1 /Kids [ 3 0 R ] /Resources << /Font << /F1 4 0 R >> >> >>\r\nendobj\r\n")
        offsets[3] = sb.length
        sb.append("3 0 obj\r\n<< /Type /Page /Parent 2 0 R /MediaBox [ 0 0 600 800 ] /Contents 5 0 R >>\r\nendobj\r\n")
        val xrefOff = sb.length
        sb.append("xref\r\n0 6\r\n0000000000 65535 f \r\n")
        for (i in 1..5) {
            sb.append(String.format(java.util.Locale.US, "%010d 00000 n \r\n", offsets[i]))
        }
        sb.append("trailer\r\n<< /Size 6 /Root 1 0 R >>\r\nstartxref\r\n$xrefOff\r\n%%EOF\r\n")

        val pdfFile = tempFolder.newFile("crlf_inherited_rotated.pdf")
        pdfFile.writeBytes(sb.toString().toByteArray(Charsets.ISO_8859_1))
        ParcelFileDescriptor.open(pdfFile, ParcelFileDescriptor.MODE_READ_ONLY).use { pfd ->
            ZeroCacheReadableSource(pfd.fileDescriptor).use { src ->
                val extracted = PdfStructureTextExtractor(src).extractPageTextWithBoxes(0)
                val lines = extracted.lines().filter { it.isNotBlank() }
                assertEquals("Expected all 3 lines extracted, got:\n$extracted", 3, lines.size)
                assertTrue("Expected [PDF_BOX:] for upright header", lines[0].startsWith("[PDF_BOX:"))
                assertTrue("Expected [PDF_QUAD:] for vertical label", lines[1].startsWith("[PDF_QUAD:"))
                assertTrue("Expected [PDF_QUAD:] for diagonal stamp", lines[2].startsWith("[PDF_QUAD:"))
                val t1 = NativeBoundsTagCodec.parseLine(lines[1])!!
                val t2 = NativeBoundsTagCodec.parseLine(lines[2])!!
                assertEquals("Vertical Y-Axis Label 2026", t1.text)
                assertEquals("Diagonal Vector Stamp", t2.text)
                assertTrue("Expected -90° vertical angle, got ${angleDegOf(t1, 600f, 800f)}", abs(angleDegOf(t1, 600f, 800f) + 90f) <= 1.5f)
                assertTrue("Expected -30° diagonal angle, got ${angleDegOf(t2, 600f, 800f)}", abs(angleDegOf(t2, 600f, 800f) + 30f) <= 2.0f)
            }
        }
    }

    @Test
    fun pdfStructureExtractorSplitsMultiColumnTablesAndUsesFontWidthsAndCjkMetrics() {
        val out = ByteArrayOutputStream()
        val offsets = HashMap<Int, Int>()
        fun writeAscii(s: String) = out.write(s.toByteArray(StandardCharsets.ISO_8859_1))
        fun writeObj(objNum: Int, body: String) {
            offsets[objNum] = out.size()
            writeAscii("$objNum 0 obj\n$body\nendobj\n")
        }

        writeAscii("%PDF-1.7\n")

        // /F1: Helvetica proportional
        writeObj(10, "<< /Type /Font /Subtype /Type1 /BaseFont /Helvetica >>")
        // /F2: Custom wide font with explicit /FirstChar 65 /Widths [1000 1000 1000] for A,B,C
        writeObj(11, "<< /Type /Font /Subtype /Type1 /BaseFont /WideDisplay /FirstChar 65 /LastChar 67 /Widths [ 1000 1000 1000 ] >>")
        // /F3: Monospace Courier
        writeObj(12, "<< /Type /Font /Subtype /Type1 /BaseFont /Courier >>")
        // /F4: Type0 CJK font with /ToUnicode mapping <0001>..<0005> to "東京テスト" and CIDFont /DW 1000
        val cmap = """
            /CIDInit /ProcSet findresource begin
            12 dict begin begincmap
            1 begincodespacerange <0000> <FFFF> endcodespacerange
            5 beginbfchar
            <0001> <6771>
            <0002> <4EAC>
            <0003> <30C6>
            <0004> <30B9>
            <0005> <30C8>
            endbfchar
            endcmap
        """.trimIndent().toByteArray(StandardCharsets.ISO_8859_1)
        offsets[15] = out.size()
        writeAscii("15 0 obj\n<< /Length ${cmap.size} >>\nstream\n")
        out.write(cmap)
        writeAscii("\nendstream\nendobj\n")
        writeObj(14, "<< /Type /Font /Subtype /CIDFontType2 /BaseFont /NotoSansCJK /DW 1000 >>")
        writeObj(13, "<< /Type /Font /Subtype /Type0 /BaseFont /NotoSansCJK /Encoding /Identity-H /DescendantFonts [ 14 0 R ] /ToUnicode 15 0 R >>")

        val stream = """
            BT /F1 20 Tf 1 0 0 1 50 720 Tm (Item) Tj 1 0 0 1 380 720 Tm (Price) Tj ET
            BT /F1 20 Tf 1 0 0 1 50 660 Tm [(ColA) -3500 (ColB)] TJ ET
            BT /F1 20 Tf 50 600 Td (Left) Tj 260 0 Td (Right) Tj ET
            BT /F2 20 Tf 1 0 0 1 50 540 Tm (ABC) Tj ET
            BT /F3 20 Tf 1 0 0 1 50 480 Tm (iiii) Tj ET
            BT /F4 20 Tf 1 0 0 1 50 420 Tm <00010002000300040005> Tj ET
        """.trimIndent().toByteArray(StandardCharsets.ISO_8859_1)
        offsets[5] = out.size()
        writeAscii("5 0 obj\n<< /Length ${stream.size} >>\nstream\n")
        out.write(stream)
        writeAscii("\nendstream\nendobj\n")

        writeObj(1, "<< /Type /Catalog /Pages 2 0 R >>")
        writeObj(2, "<< /Type /Pages /Count 1 /Kids [ 3 0 R ] >>")
        writeObj(
            3,
            "<< /Type /Page /Parent 2 0 R /MediaBox [ 0 0 600 800 ] " +
                "/Resources << /Font << /F1 10 0 R /F2 11 0 R /F3 12 0 R /F4 13 0 R >> >> /Contents 5 0 R >>"
        )

        val xrefOff = out.size()
        val maxObj = 15
        writeAscii("xref\n0 ${maxObj + 1}\n0000000000 65535 f \n")
        for (id in 1..maxObj) {
            val off = offsets[id]
            if (off != null) {
                writeAscii(String.format(java.util.Locale.US, "%010d 00000 n \n", off))
            } else {
                writeAscii("0000000000 65535 f \n")
            }
        }
        writeAscii("trailer\n<< /Size ${maxObj + 1} /Root 1 0 R >>\nstartxref\n$xrefOff\n%%EOF\n")

        val pdfFile = tempFolder.newFile("multicolumn_metrics_cjk.pdf")
        pdfFile.writeBytes(out.toByteArray())
        ParcelFileDescriptor.open(pdfFile, ParcelFileDescriptor.MODE_READ_ONLY).use { pfd ->
            ZeroCacheReadableSource(pfd.fileDescriptor).use { src ->
                val extracted = PdfStructureTextExtractor(src).extractPageTextWithBoxes(0)
                val tags = extracted.lines().mapNotNull { NativeBoundsTagCodec.parseLine(it) }
                val byText = tags.associateBy { it.text }

                // 1) Tm two-column split: "Item" at x=50/600 (~0.083) and "Price" at x=380/600 (~0.633)
                val item = byText["Item"]
                val price = byText["Price"]
                assertNotNull("Tm column 1 must split separately:\n$extracted", item)
                assertNotNull("Tm column 2 must split separately:\n$extracted", price)
                assertTrue("Item right edge (${item!!.trX}) must stay well left of Price (${price!!.tlX})", item.trX < 0.30f && price.tlX > 0.60f)

                // 2) TJ large kerning jump (-3500 = +70pt at 20pt font) splits ColA and ColB
                val colA = byText["ColA"]
                val colB = byText["ColB"]
                assertNotNull("TJ col 1 must split:\n$extracted", colA)
                assertNotNull("TJ col 2 must split:\n$extracted", colB)
                assertTrue("ColB (${colB!!.tlX}) must start right of ColA (${colA!!.trX}) + gap", colB.tlX - colA.trX > 0.08f)

                // 3) Td large horizontal jump (260pt on same y) splits Left and Right
                val left = byText["Left"]
                val right = byText["Right"]
                assertNotNull("Td col 1 must split:\n$extracted", left)
                assertNotNull("Td col 2 must split:\n$extracted", right)
                assertTrue("Right (${right!!.tlX}) must start near 310/600 (~0.517)", abs(right.tlX - 310f / 600f) < 0.02f)

                // 4) Explicit /Widths [1000 1000 1000] for "ABC" at 20pt -> width = 60pt / 600 = 0.100
                val wideAbc = byText["ABC"]!!
                assertEquals("Explicit /Widths must drive exact box width", 60f / 600f, wideAbc.trX - wideAbc.tlX, 0.005f)

                // 5) Monospace Courier "iiii" at 20pt -> 4 * 0.60 * 20 = 48pt / 600 = 0.080 (NOT narrow 0.30 * 4 = 0.040)
                val monoI = byText["iiii"]!!
                assertEquals("Monospace Courier must use 0.60em width", 48f / 600f, monoI.trX - monoI.tlX, 0.005f)

                // 6) Type0 CJK "東京テスト" at 20pt -> 5 * 1.0 * 20 = 100pt / 600 = 0.1667
                val cjk = byText["東京テスト"]!!
                assertEquals("CJK /DW 1000 must give full 1.0em width", 100f / 600f, cjk.trX - cjk.tlX, 0.006f)
            }
        }
    }

    @Test
    fun pdfStructureExtractorAppliesFormXObjectMatrixResourcesAndTcTwTzAndSmallTf() {
        val out = ByteArrayOutputStream()
        val offsets = HashMap<Int, Int>()
        fun writeAscii(s: String) = out.write(s.toByteArray(StandardCharsets.ISO_8859_1))
        fun writeObj(objNum: Int, body: String) {
            offsets[objNum] = out.size()
            writeAscii("$objNum 0 obj\n$body\nendobj\n")
        }

        writeAscii("%PDF-1.7\n")
        writeObj(10, "<< /Type /Font /Subtype /Type1 /BaseFont /Helvetica >>")

        // Form-private font /Fx with custom /ToUnicode mapping <0001> -> "FORM"
        val formCmap = """
            /CIDInit /ProcSet findresource begin
            12 dict begin begincmap
            1 begincodespacerange <0000> <FFFF> endcodespacerange
            1 beginbfchar
            <0001> <0046004F0052004D>
            endbfchar
            endcmap
        """.trimIndent().toByteArray(StandardCharsets.ISO_8859_1)
        offsets[12] = out.size()
        writeAscii("12 0 obj\n<< /Length ${formCmap.size} >>\nstream\n")
        out.write(formCmap)
        writeAscii("\nendstream\nendobj\n")
        writeObj(11, "<< /Type /Font /Subtype /Type0 /BaseFont /FormFont /Encoding /Identity-H /ToUnicode 12 0 R >>")

        // Form XObject /Fm1 with its own /Matrix (90° CCW + translate to (120, 200)) and its own /Resources (/Fx)
        val formStream = "BT /Fx 20 Tf 1 0 0 1 0 0 Tm <0001> Tj ET".toByteArray(StandardCharsets.ISO_8859_1)
        offsets[13] = out.size()
        writeAscii(
            "13 0 obj\n<< /Type /XObject /Subtype /Form /BBox [ 0 0 200 100 ] " +
                "/Matrix [ 0 1 -1 0 120 200 ] /Resources << /Font << /Fx 11 0 R >> >> /Length ${formStream.size} >>\nstream\n"
        )
        out.write(formStream)
        writeAscii("\nendstream\nendobj\n")

        val pageStream = """
            /Fm1 Do
            BT /F1 0.20 Tf 100 0 0 100 80 700 Tm (Scaled) Tj ET
            BT /F1 20 Tf 100 Tz 1 0 0 1 80 620 Tm (NORMAL) Tj ET
            BT /F1 20 Tf 50 Tz 1 0 0 1 80 560 Tm (CONDENSED) Tj ET
            BT /F1 20 Tf 100 Tz 4 Tc 1 0 0 1 80 500 Tm (SPACED) Tj ET
            BT /F1 20 Tf 0 Tc 1 0 0 1 80 440 Tm (Hello) Tj ET
            BT /F1 20 Tf 0 Tc 1 0 0 1 80 380 Tm (Hello   ) Tj ET
        """.trimIndent().toByteArray(StandardCharsets.ISO_8859_1)
        offsets[5] = out.size()
        writeAscii("5 0 obj\n<< /Length ${pageStream.size} >>\nstream\n")
        out.write(pageStream)
        writeAscii("\nendstream\nendobj\n")

        writeObj(1, "<< /Type /Catalog /Pages 2 0 R >>")
        writeObj(2, "<< /Type /Pages /Count 1 /Kids [ 3 0 R ] >>")
        writeObj(
            3,
            "<< /Type /Page /Parent 2 0 R /MediaBox [ 0 0 600 800 ] " +
                "/Resources << /Font << /F1 10 0 R >> /XObject << /Fm1 13 0 R >> >> /Contents 5 0 R >>"
        )

        val xrefOff = out.size()
        val maxObj = 13
        writeAscii("xref\n0 ${maxObj + 1}\n0000000000 65535 f \n")
        for (id in 1..maxObj) {
            val off = offsets[id]
            writeAscii(if (off != null) String.format(java.util.Locale.US, "%010d 00000 n \n", off) else "0000000000 65535 f \n")
        }
        writeAscii("trailer\n<< /Size ${maxObj + 1} /Root 1 0 R >>\nstartxref\n$xrefOff\n%%EOF\n")

        val pdfFile = tempFolder.newFile("xobject_tc_tz_small_tf.pdf")
        pdfFile.writeBytes(out.toByteArray())
        ParcelFileDescriptor.open(pdfFile, ParcelFileDescriptor.MODE_READ_ONLY).use { pfd ->
            ZeroCacheReadableSource(pfd.fileDescriptor).use { src ->
                val extracted = PdfStructureTextExtractor(src).extractPageTextWithBoxes(0)
                val tags = extracted.lines().mapNotNull { NativeBoundsTagCodec.parseLine(it) }
                val byText = tags.associateBy { it.text }

                // 1) Form XObject used its own /Resources (/Fx -> "FORM") and /Matrix (-90° vertical at x=120/600=0.20)
                val formTag = byText["FORM"]
                assertNotNull("Form XObject text decoded via form-private /Fx must exist:\n$extracted", formTag)
                assertFalse("Form XObject rotated /Matrix must emit [PDF_QUAD:]", formTag!!.isAxisAligned)
                assertTrue("Form XObject angle must be -90°, got ${angleDegOf(formTag, 600f, 800f)}", abs(angleDegOf(formTag, 600f, 800f) + 90f) <= 2.0f)

                // 2) Small Tf (0.20) with 100x Tm yields 20pt effective height (23/800 ≈ 0.02875), NOT 1.0 * 100 = 115pt!
                val scaled = byText["Scaled"]!!
                val scaledH = scaled.blY - scaled.tlY
                assertTrue("Small Tf with 100x Tm height ($scaledH) must be ~0.029, not blown up", scaledH in 0.022f..0.036f)

                // 3) 50 Tz halves horizontal advance; 4 Tc widens it
                val normalW = byText["NORMAL"]!!.let { it.trX - it.tlX }
                val condW = byText["CONDENSED"]!!.let { it.trX - it.tlX }
                val spacedW = byText["SPACED"]!!.let { it.trX - it.tlX }
                // NORMAL (6 caps) at 100 Tz vs CONDENSED (9 caps) at 50 Tz: 9*0.5 = 4.5 < 6
                assertTrue("50 Tz condensed width ($condW) must be narrower than 6-char 100 Tz ($normalW)", condW < normalW * 0.85f)
                assertTrue("4 Tc spaced width ($spacedW) must be wider than 0 Tc ($normalW)", spacedW > normalW * 1.20f)

                // 4) Trailing spaces must not bloat box width
                val helloTags = tags.filter { it.text == "Hello" }
                assertEquals(2, helloTags.size)
                val wClean = helloTags[0].trX - helloTags[0].tlX
                val wTrailing = helloTags[1].trX - helloTags[1].tlX
                assertEquals("Trailing spaces must be trimmed from measured box width", wClean, wTrailing, 0.004f)
            }
        }
    }

    @Test
    fun svgExtractorHandlesPositionedTspansInlineTspansAndProportionalWidths() {
        val svg = """
            <svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 1000 1000">
              <text x="100" y="120" font-size="40">Hello <tspan font-weight="bold">World</tspan></text>
              <text x="100" y="300" font-size="32">
                <tspan x="100" y="300">Row 1</tspan>
                <tspan x="100" dy="48">Row 2</tspan>
                <tspan x="500" y="300">Col 2</tspan>
              </text>
              <text x="100" y="500" font-size="40">iiii</text>
              <text x="100" y="580" font-size="40">WWWW</text>
            </svg>
        """.trimIndent()
        val doc = SvgDoc.parse(svg)
        val extracted = SvgDocumentSession.extractTextWithBoxes(doc, 1000f, 1000f)
        val tags = extracted.lines().mapNotNull { NativeBoundsTagCodec.parseLine(it) }
        val byText = tags.associateBy { it.text }

        assertNotNull("Inline styled <tspan> must stay one selectable line:\n$extracted", byText["Hello World"])
        val r1 = byText["Row 1"]
        val r2 = byText["Row 2"]
        val c2 = byText["Col 2"]
        assertNotNull("Positioned tspan Row 1 missing:\n$extracted", r1)
        assertNotNull("Positioned tspan Row 2 missing:\n$extracted", r2)
        assertNotNull("Positioned tspan Col 2 missing:\n$extracted", c2)
        assertTrue("Row 2 (${r2!!.tlY}) must sit below Row 1 (${r1!!.tlY})", r2.tlY - r1.tlY > 0.035f)
        assertTrue("Col 2 (${c2!!.tlX}) must sit at x=0.50", abs(c2.tlX - 0.50f) < 0.02f)

        val wNarrow = byText["iiii"]!!.let { it.trX - it.tlX }
        val wWide = byText["WWWW"]!!.let { it.trX - it.tlX }
        assertTrue("Proportional SVG widths must make 'WWWW' ($wWide) much wider than 'iiii' ($wNarrow)", wWide > wNarrow * 1.8f)
    }

    @Test
    fun pptxRotatedGroupOrbitsChildShapesAroundGroupCenterAndUsesTightFontLineHeights() {
        val relsRoot = """
            <Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships">
              <Relationship Id="rId1" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/officeDocument" Target="ppt/presentation.xml"/>
            </Relationships>
        """.trimIndent()
        val presXml = """
            <p:presentation xmlns:p="http://schemas.openxmlformats.org/presentationml/2006/main"
                            xmlns:r="http://schemas.openxmlformats.org/officeDocument/2006/relationships">
              <p:sldIdLst><p:sldId id="256" r:id="rId1"/></p:sldIdLst>
              <p:sldSz cx="9144000" cy="6858000"/>
            </p:presentation>
        """.trimIndent()
        val presRels = """
            <Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships">
              <Relationship Id="rId1" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/slide" Target="slides/slide1.xml"/>
            </Relationships>
        """.trimIndent()
        // Group covers [1000000..7000000] x [1000000..5000000], center = (4000000, 3000000), rotated +90° CW (5400000).
        // Child shape sits near top-left of group: x=1000000, y=1200000, w=2000000, h=600000 -> center = (2000000, 1500000)
        // Relative to group center: (-2000000, -1500000). After +90° CW rotation (x', y') = (-dy, dx) = (+1500000, -2000000)
        // -> World center = (5500000, 1000000), so centerX = 5500000/9144000 ≈ 0.601 (right half, NOT 0.219!).
        val slideXml = """
            <p:sld xmlns:p="http://schemas.openxmlformats.org/presentationml/2006/main"
                   xmlns:a="http://schemas.openxmlformats.org/drawingml/2006/main">
              <p:cSld>
                <p:spTree>
                  <p:grpSp>
                    <p:grpSpPr>
                      <a:xfrm rot="5400000">
                        <a:off x="1000000" y="1000000"/>
                        <a:ext cx="6000000" cy="4000000"/>
                        <a:chOff x="1000000" y="1000000"/>
                        <a:chExt cx="6000000" cy="4000000"/>
                      </a:xfrm>
                    </p:grpSpPr>
                    <p:sp>
                      <p:spPr>
                        <a:xfrm>
                          <a:off x="1000000" y="1200000"/>
                          <a:ext cx="2000000" cy="600000"/>
                        </a:xfrm>
                      </p:spPr>
                      <p:txBody>
                        <a:bodyPr anchor="ctr"/>
                        <a:p><a:r><a:rPr sz="2400"/><a:t>Orbited Group Child</a:t></a:r></a:p>
                      </p:txBody>
                    </p:sp>
                  </p:grpSp>
                  <p:sp>
                    <p:spPr>
                      <a:xfrm>
                        <a:off x="500000" y="1000000"/>
                        <a:ext cx="4000000" cy="4000000"/>
                      </a:xfrm>
                    </p:spPr>
                    <p:txBody>
                      <a:bodyPr anchor="t"/>
                      <a:p><a:r><a:rPr sz="2000"/><a:t>Tight Top Line</a:t></a:r></a:p>
                    </p:txBody>
                  </p:sp>
                </p:spTree>
              </p:cSld>
            </p:sld>
        """.trimIndent()

        val pkg = DmlPackage(
            mapOf(
                "_rels/.rels" to relsRoot.toByteArray(StandardCharsets.UTF_8),
                "ppt/presentation.xml" to presXml.toByteArray(StandardCharsets.UTF_8),
                "ppt/_rels/presentation.xml.rels" to presRels.toByteArray(StandardCharsets.UTF_8),
                "ppt/slides/slide1.xml" to slideXml.toByteArray(StandardCharsets.UTF_8)
            )
        )
        val pres = DmlPresentation(pkg)
        val extracted = pres.slideTextWithBoxes(0)
        val tags = extracted.lines().mapNotNull { NativeBoundsTagCodec.parseLine(it) }
        val byText = tags.associateBy { it.text }

        val orbited = byText["Orbited Group Child"]
        assertNotNull("Group child missing:\n$extracted", orbited)
        assertFalse("Group-rotated child must emit [PDF_QUAD:]", orbited!!.isAxisAligned)
        val orbCx = (orbited.tlX + orbited.trX + orbited.brX + orbited.blX) * 0.25f
        val orbCy = (orbited.tlY + orbited.trY + orbited.brY + orbited.blY) * 0.25f
        assertTrue("Orbited child centerX ($orbCx) must move to ~0.60 after +90° group orbit", abs(orbCx - 0.601f) < 0.04f)
        assertTrue("Orbited child centerY ($orbCy) must move to ~0.146 after +90° group orbit", abs(orbCy - 0.146f) < 0.04f)
        assertTrue("Orbited child angle must be +90°, got ${angleDegOf(orbited, 9144000f, 6858000f)}", abs(angleDegOf(orbited, 9144000f, 6858000f) - 90f) <= 2.0f)

        val tight = byText["Tight Top Line"]
        assertNotNull("Tight line missing:\n$extracted", tight)
        val tightH = tight!!.blY - tight.tlY
        // 20pt * 1.25 = 25pt = 317500 EMU / 6858000 ≈ 0.0463 (NOT 4000000 / 6858000 = 0.583!)
        assertTrue("Single 20pt line in tall 4M-EMU box must keep tight height ($tightH), not stretch to 0.58", tightH in 0.03f..0.09f)
    }

    @Test
    fun pptGroupedAndRotatedShapesEmitExactQuadAndTightHeights() {
        val runStyle = PptRunStyle(
            sizePt = 20f, bold = false, italic = false, underline = false, shadow = false,
            color = 0, fontRef = 0, eaFontRef = null, symbolFontRef = null, position = 0
        )
        fun makeBody(text: String) = PptTextBody(
            textType = 0,
            paragraphs = listOf(
                PptParagraph(
                    runs = listOf(PptTextRun(text, runStyle, -1)),
                    level = 0, align = 0, hasBullet = false, bulletChar = 0,
                    bulletFontRef = null, bulletSize = 100, bulletColor = null,
                    lineSpacing = 100, spaceBefore = 0, spaceAfter = 0, leftMargin = 0, indent = 0
                )
            )
        )
        // Slide: 5760 x 4320 master units (10 in x 7.5 in, 1 pt = 8 master units)
        // Child in group coordinate space [0..1000, 0..1000]: anchored at [100..500, 100..300] -> center (300, 200)
        // Group anchor on slide: [1000..3000, 1000..3000] (square 2000x2000, center (2000, 2000)) rotated +90 deg
        // Before group rot: child maps to [1200..2000, 1200..1600], center (1600, 1400) -> offset (-400, -600) from (2000, 2000)
        // After +90 deg CW rotation: offset becomes (+600, -400) -> world center (2600, 1600) -> norm (0.451, 0.370)
        val groupChildStyle = PptRunStyle(
            sizePt = 10f, bold = false, italic = false, underline = false, shadow = false,
            color = 0, fontRef = 0, eaFontRef = null, symbolFontRef = null, position = 0
        )
        val groupChild = PptShape(
            spid = 102, spt = 202, flags = 0,
            anchor = floatArrayOf(100f, 100f, 500f, 300f),
            props = PptProps().apply { values[0x0087] = 1 }, // vertical center
            groupRect = null, children = emptyList(), placeholder = -1,
            text = PptTextBody(
                textType = 0,
                paragraphs = listOf(
                    PptParagraph(
                        runs = listOf(PptTextRun("PPT Group Child", groupChildStyle, -1)),
                        level = 0, align = 1, hasBullet = false, bulletChar = 0,
                        bulletFontRef = null, bulletSize = 100, bulletColor = null,
                        lineSpacing = 100, spaceBefore = 0, spaceAfter = 0, leftMargin = 0, indent = 0
                    )
                )
            )
        )
        val group = PptShape(
            spid = 101, spt = 0, flags = 0x1, // isGroup = true
            anchor = floatArrayOf(1000f, 1000f, 3000f, 3000f),
            props = PptProps().apply { values[0x0004] = 90 * 65536 }, // +90 deg
            groupRect = floatArrayOf(0f, 0f, 1000f, 1000f),
            children = listOf(groupChild), placeholder = -1, text = null
        )
        val tallBox = PptShape(
            spid = 103, spt = 202, flags = 0,
            anchor = floatArrayOf(200f, 200f, 2200f, 3200f), // 3000 tall (~0.694 of slide)
            props = PptProps(),
            groupRect = null, children = emptyList(), placeholder = -1,
            text = makeBody("PPT Tight Line")
        )
        val sheet = PptSheet(
            kind = 0, slideId = 1, masterIdRef = 0, notesIdRef = 0, slideFlags = 0,
            scheme = null, background = null, shapes = listOf(group, tallBox),
            styles = emptyMap(), headersFooters = null
        )
        val pres = PptPresentation(
            slideWidth = 5760, slideHeight = 4320, slides = listOf(sheet),
            masters = emptyMap(), notesText = emptyMap(), fonts = emptyList(),
            blips = emptyList(), documentHeadersFooters = null, firstSlideNumber = 1, omitTitlePlace = false
        )
        val extracted = pres.slideTextWithBoxes(0)
        val tags = extracted.lines().mapNotNull { NativeBoundsTagCodec.parseLine(it) }
        val byText = tags.associateBy { it.text }

        val childTag = byText["PPT Group Child"]
        assertNotNull("PPT group child missing:\n$extracted", childTag)
        assertFalse("Rotated PPT group child must emit [PDF_QUAD:]", childTag!!.isAxisAligned)
        val cx = (childTag.tlX + childTag.trX + childTag.brX + childTag.blX) * 0.25f
        val cy = (childTag.tlY + childTag.trY + childTag.brY + childTag.blY) * 0.25f
        assertTrue("PPT child centerX ($cx) must orbit to ~0.451", abs(cx - 2600f / 5760f) < 0.03f)
        assertTrue("PPT child centerY ($cy) must orbit to ~0.370", abs(cy - 1600f / 4320f) < 0.03f)
        assertTrue("PPT child angle must be +90°, got ${angleDegOf(childTag, 5760f, 4320f)}", abs(angleDegOf(childTag, 5760f, 4320f) - 90f) <= 2.0f)

        val tightTag = byText["PPT Tight Line"]
        assertNotNull("PPT tight line missing:\n$extracted", tightTag)
        val tightH = tightTag!!.blY - tightTag.tlY
        // 20pt * 8 * 1.25 = 200 master units / 4320 = 0.0463 (NOT 3000/4320 = 0.694!)
        assertTrue("Single 20pt PPT line must stay tight ($tightH), not stretch to 0.69", tightH in 0.03f..0.08f)
    }

    @Test
    fun nativeBoundsCodecRejectsNonFiniteStripsMarkersAndSvgPptMatchRenderer() {
        // 1. Non-finite coordinates fall back to plain text without emitting [PDF_QUAD:NaN,...]
        val nanLine = NativeBoundsTagCodec.formatNormalizedQuadLine(
            Float.NaN, 0.1f, 0.5f, 0.1f, 0.5f, 0.2f, 0.1f, 0.2f, "SafeText"
        )
        assertEquals("SafeText", nanLine)
        assertEquals(
            "SafeText",
            NativeBoundsTagCodec.formatRotatedPageBoxLine(0f, 0f, 10f, 10f, 5f, 5f, Float.POSITIVE_INFINITY, 100f, 100f, "SafeText")
        )
        assertEquals(
            "Alpha\nBeta",
            NativeBoundsTagCodec.stripMarkers(
                "[PDF_BOX:0.1000,0.2000,0.5000,0.2500]Alpha\n[PDF_QUAD:0.1000,0.7000,0.1000,0.3000,0.1500,0.3000,0.1500,0.7000]Beta"
            )
        )

        // 2. Indented SVG <text> before <tspan font-size="60"> must NOT lock parent font-size="12"
        val indentedSvg = """
            <svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 1000 1000">
              <text x="100" y="200" font-size="12">
                <tspan font-size="60" font-weight="bold">BIG</tspan>
              </text>
            </svg>
        """.trimIndent()
        val svgTags = SvgDocumentSession.extractTextWithBoxes(SvgDoc.parse(indentedSvg), 1000f, 1000f)
            .lines().mapNotNull { NativeBoundsTagCodec.parseLine(it) }
        val bigTag = svgTags.first { it.text == "BIG" }
        val bigH = bigTag.blY - bigTag.tlY
        assertTrue("Indented <tspan font-size=60> must measure ~0.06+ height, not 0.012 (got $bigH)", bigH > 0.045f)

        // 3. PPT vertical text flow (0x0088 == 5 -> +90°, 0x0088 == 3 -> horizontal) and bottom anchor (0x0087 == 7)
        val runStyle = PptRunStyle(
            sizePt = 20f, bold = false, italic = false, underline = false, shadow = false,
            color = 0, fontRef = 0, eaFontRef = null, symbolFontRef = null, position = 0
        )
        fun makePptBody(txt: String): PptTextBody = PptTextBody(
            textType = 0,
            paragraphs = listOf(
                PptParagraph(
                    runs = listOf(PptTextRun(txt, runStyle, -1)),
                    level = 0, align = 0, hasBullet = false, bulletChar = 0,
                    bulletFontRef = null, bulletSize = 100, bulletColor = null,
                    lineSpacing = 100, spaceBefore = 0, spaceAfter = 0, leftMargin = 0, indent = 0
                )
            )
        )
        val flow5Shape = PptShape(
            spid = 201, spt = 202, flags = 0,
            anchor = floatArrayOf(500f, 500f, 1500f, 2500f),
            props = PptProps().apply { values[0x0088] = 5 },
            groupRect = null, children = emptyList(), placeholder = -1,
            text = makePptBody("FlowFive")
        )
        val flow3Shape = PptShape(
            spid = 202, spt = 202, flags = 0,
            anchor = floatArrayOf(2000f, 500f, 3500f, 1500f),
            props = PptProps().apply { values[0x0088] = 3 },
            groupRect = null, children = emptyList(), placeholder = -1,
            text = makePptBody("FlowThree")
        )
        val anchor7Shape = PptShape(
            spid = 203, spt = 202, flags = 0,
            anchor = floatArrayOf(2000f, 2000f, 4000f, 4000f),
            props = PptProps().apply { values[0x0087] = 7 },
            groupRect = null, children = emptyList(), placeholder = -1,
            text = makePptBody("BottomAnchored")
        )
        val pres = PptPresentation(
            slideWidth = 5760, slideHeight = 4320,
            slides = listOf(
                PptSheet(
                    kind = 0, slideId = 1, masterIdRef = 0, notesIdRef = 0, slideFlags = 0,
                    scheme = null, background = null, shapes = listOf(flow5Shape, flow3Shape, anchor7Shape),
                    styles = emptyMap(), headersFooters = null
                )
            ),
            masters = emptyMap(), notesText = emptyMap(), fonts = emptyList(),
            blips = emptyList(), documentHeadersFooters = null, firstSlideNumber = 1, omitTitlePlace = false
        )
        val pptTags = pres.slideTextWithBoxes(0).lines().mapNotNull { NativeBoundsTagCodec.parseLine(it) }.associateBy { it.text }
        assertTrue("Flow 5 must rotate +90°", abs(angleDegOf(pptTags["FlowFive"]!!, 5760f, 4320f) - 90f) <= 2.0f)
        assertTrue("Flow 3 must stay upright horizontal", pptTags["FlowThree"]!!.isAxisAligned)
        assertTrue("Anchor 7 must place line near shape bottom (>0.80)", pptTags["BottomAnchored"]!!.tlY > 0.80f)
    }

    @Test
    fun svgViewBoxDefsUseVisibilityUnitsAndPptWrapAlignFlipVAndCodecSingleLineWork() {
        // 1. SVG with scaled viewBox="0 0 100 75" on 800x600 tree, <defs>, <use x y>, display=none, visibility=hidden, % units, large font
        val scaledSvg = """
            <svg xmlns="http://www.w3.org/2000/svg" width="800" height="600" viewBox="0 0 100 75">
              <defs>
                <text id="reused" x="10" y="20" font-size="10">ReusedLabel</text>
              </defs>
              <text x="50%" y="50%" font-size="10" text-anchor="middle">CenteredHalf</text>
              <text x="10" y="60" font-size="40">BigBanner</text>
              <text x="10" y="10" display="none">SkipDisplay</text>
              <text x="10" y="10" visibility="hidden">SkipVisibility<tspan visibility="visible">ShownTspan</tspan></text>
              <use href="#reused" x="40" y="25"/>
            </svg>
        """.trimIndent()
        val doc1 = SvgDoc.parse(scaledSvg)
        val plain1 = SvgDocumentSession.extractText(doc1)
        assertFalse("display=none must be excluded from plainText", plain1.contains("SkipDisplay"))
        assertFalse("visibility=hidden must be excluded from plainText", plain1.contains("SkipVisibility"))
        assertTrue("visibility=visible child <tspan> inside hidden <text> must be included in plainText", plain1.contains("ShownTspan"))
        assertEquals("ReusedLabel from <defs>+<use> must appear once in plainText", 1, plain1.lines().count { it == "ReusedLabel" })

        val boxed1 = SvgDocumentSession.extractTextWithBoxes(doc1, 800f, 600f)
        val tags1 = boxed1.lines().mapNotNull { NativeBoundsTagCodec.parseLine(it) }
        assertEquals("ReusedLabel must appear once in boxedText", 1, tags1.count { it.text == "ReusedLabel" })
        assertFalse(boxed1.contains("SkipDisplay"))
        assertFalse(boxed1.contains("SkipVisibility"))
        assertTrue("visibility=visible child <tspan> must be included in boxedText", tags1.any { it.text == "ShownTspan" })

        val centered = tags1.first { it.text == "CenteredHalf" }
        val cCx = (centered.tlX + centered.trX) * 0.5f
        val cCy = (centered.tlY + centered.blY) * 0.5f
        assertEquals("x=50% in viewBox 0..100 must map to ~0.50 on 800x600", 0.50f, cCx, 0.03f)
        assertEquals("y=50% in viewBox 0..75 must map near 0.45..0.52", 0.46f, cCy, 0.08f)

        val reused = tags1.first { it.text == "ReusedLabel" }
        // <use x=40 y=25> + <text x=10 y=20> -> (50, 45) in viewBox (100, 75) -> x=0.50, baseline y=0.60
        assertEquals("Translated <use> left X must be ~0.50", 0.50f, reused.tlX, 0.03f)
        assertEquals("Translated <use> bottom Y must be ~0.63", 0.63f, reused.blY, 0.06f)

        val big = tags1.first { it.text == "BigBanner" }
        assertTrue("Large font-size=40 in viewBox H=75 must not be crushed to 0.25", (big.blY - big.tlY) > 0.40f)

        // 2. Negative-origin viewBox="-100 -100 200 200" on 800x600 preserves aspect ratio & centers (0,0) at (0.5, 0.5)
        val negSvg = """
            <svg xmlns="http://www.w3.org/2000/svg" width="800" height="600" viewBox="-100 -100 200 200">
              <text x="0" y="0" font-size="20" text-anchor="middle">OriginZero</text>
            </svg>
        """.trimIndent()
        val negTags = SvgDocumentSession.extractTextWithBoxes(SvgDoc.parse(negSvg), 800f, 600f)
            .lines().mapNotNull { NativeBoundsTagCodec.parseLine(it) }
        val originTag = negTags.first { it.text == "OriginZero" }
        assertEquals("Negative-origin viewBox (0,0) must map to X=0.50", 0.50f, (originTag.tlX + originTag.trX) * 0.5f, 0.03f)
        assertEquals("Negative-origin viewBox (0,0) must map near Y=0.47", 0.47f, (originTag.tlY + originTag.blY) * 0.5f, 0.06f)

        // 3. PPT word-wrap, centered short title tight width, and leaf flipV 180° rotation
        val runStyle = PptRunStyle(
            sizePt = 24f, bold = false, italic = false, underline = false, shadow = false,
            color = 0, fontRef = 0, eaFontRef = null, symbolFontRef = null, position = 0
        )
        fun makeParaBody(txt: String, align: Int = 0) = PptTextBody(
            textType = 0,
            paragraphs = listOf(
                PptParagraph(
                    runs = listOf(PptTextRun(txt, runStyle, -1)),
                    level = 0, align = align, hasBullet = false, bulletChar = 0,
                    bulletFontRef = null, bulletSize = 100, bulletColor = null,
                    lineSpacing = 100, spaceBefore = 0, spaceAfter = 0, leftMargin = 0, indent = 0
                )
            )
        )
        val narrowWrapShape = PptShape(
            spid = 301, spt = 202, flags = 0,
            anchor = floatArrayOf(100f, 100f, 1300f, 2000f),
            props = PptProps(), groupRect = null, children = emptyList(), placeholder = -1,
            text = makeParaBody("One Two Three Four Five Six Seven Eight Nine Ten")
        )
        val centeredTitleShape = PptShape(
            spid = 302, spt = 202, flags = 0,
            anchor = floatArrayOf(0f, 2200f, 5760f, 3000f),
            props = PptProps(), groupRect = null, children = emptyList(), placeholder = -1,
            text = makeParaBody("Hi", align = 1)
        )
        val flipVShape = PptShape(
            spid = 303, spt = 202, flags = 0x80, // flipV = true
            anchor = floatArrayOf(2000f, 3200f, 4000f, 3800f),
            props = PptProps(), groupRect = null, children = emptyList(), placeholder = -1,
            text = makeParaBody("FlippedLeaf")
        )
        val pres = PptPresentation(
            slideWidth = 5760, slideHeight = 4320,
            slides = listOf(
                PptSheet(
                    kind = 0, slideId = 1, masterIdRef = 0, notesIdRef = 0, slideFlags = 0,
                    scheme = null, background = null, shapes = listOf(narrowWrapShape, centeredTitleShape, flipVShape),
                    styles = emptyMap(), headersFooters = null
                )
            ),
            masters = emptyMap(), notesText = emptyMap(), fonts = emptyList(),
            blips = emptyList(), documentHeadersFooters = null, firstSlideNumber = 1, omitTitlePlace = false
        )
        val pptLines = pres.slideTextWithBoxes(0).lines().mapNotNull { NativeBoundsTagCodec.parseLine(it) }
        val wrappedLines = pptLines.filter { it.text.contains("One") || it.text.contains("Ten") }
        assertTrue("Long PPT paragraph in narrow box must wrap onto >= 2 lines", pptLines.size >= 4 && wrappedLines.isNotEmpty())
        val hiTag = pptLines.first { it.text == "Hi" }
        assertTrue("Centered short title 'Hi' must not stretch across full slide (w=${hiTag.trX - hiTag.tlX})", (hiTag.trX - hiTag.tlX) < 0.20f)
        assertEquals("Centered short title 'Hi' must sit at X=0.50", 0.50f, (hiTag.tlX + hiTag.trX) * 0.5f, 0.03f)
        val flipTag = pptLines.first { it.text == "FlippedLeaf" }
        assertFalse("Leaf flipV shape must emit rotated [PDF_QUAD:]", flipTag.isAxisAligned)
        assertTrue("Leaf flipV angle must be ±180°, got ${angleDegOf(flipTag, 5760f, 4320f)}", abs(abs(angleDegOf(flipTag, 5760f, 4320f)) - 180f) <= 2f)

        // 4. NativeBoundsTagCodec must sanitize embedded newlines inside text
        val singleLine = NativeBoundsTagCodec.formatNormalizedQuadLine(0.1f, 0.1f, 0.5f, 0.1f, 0.5f, 0.2f, 0.1f, 0.2f, "Line1\nLine2")
        assertFalse("Formatted tag must never contain an embedded newline", singleLine.contains('\n'))
        assertEquals("Line1 Line2", NativeBoundsTagCodec.parseLine(singleLine)?.text)
    }
}
