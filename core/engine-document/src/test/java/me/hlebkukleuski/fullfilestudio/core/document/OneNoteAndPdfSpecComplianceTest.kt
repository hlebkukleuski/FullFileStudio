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
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.charset.StandardCharsets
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
class OneNoteAndPdfSpecComplianceTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private fun buildRichTextPropSet(text: String): ByteArray {
        val utf16 = text.toByteArray(StandardCharsets.UTF_16LE)
        val out = ByteArray(4 + 2 + 4 + 4 + utf16.size)
        val bb = ByteBuffer.wrap(out).order(ByteOrder.LITTLE_ENDIAN)
        bb.putInt(0, 1 shl 31) /* OIDs header: count=0, osidsNotPresent=1 */
        bb.putShort(4, 1) /* propCount = 1 */
        bb.putInt(6, (0x07 shl 26) or 0x001C22) /* PropertyID: type=0x07, RichEditTextUnicode=0x1C22 */
        bb.putInt(10, utf16.size)
        System.arraycopy(utf16, 0, out, 14, utf16.size)
        return out
    }

    private fun buildObjDecl2RefFnd(stp: Long, cb: Int, compactId: Int): ByteArray {
        val fndSize = 24
        val fndHdr = 0x0A4 or (fndSize shl 10) or (0 shl 23) or (0 shl 25) or (1 shl 27)
        val out = ByteArray(fndSize)
        val bb = ByteBuffer.wrap(out).order(ByteOrder.LITTLE_ENDIAN)
        bb.putInt(0, fndHdr)
        bb.putLong(4, stp)
        bb.putInt(12, cb)
        bb.putInt(16, compactId)
        bb.putInt(20, 0x0006000E) /* OutlineElementNode JCID */
        return out
    }

    @Test
    fun msOneStoreParserFollowsActiveFileNodeGraphPreservesDuplicatesAndIgnoresOrphanedGarbage() {
        val fileBytes = ByteArray(8192)
        val guidSection = byteArrayOf(
            0xE4.toByte(), 0x52, 0x5C, 0x7B, 0x8C.toByte(), 0xD8.toByte(), 0xA7.toByte(), 0x4D,
            0xAE.toByte(), 0xB1.toByte(), 0x53, 0x78, 0xD0.toByte(), 0x29, 0x96.toByte(), 0xD3.toByte()
        )
        System.arraycopy(guidSection, 0, fileBytes, 0, 16)

        val prop1 = buildRichTextPropSet("Repeated Paragraph")
        val prop2 = buildRichTextPropSet("Repeated Paragraph")
        val prop1Stp = 2048L
        val prop2Stp = 2560L
        System.arraycopy(prop1, 0, fileBytes, prop1Stp.toInt(), prop1.size)
        System.arraycopy(prop2, 0, fileBytes, prop2Stp.toInt(), prop2.size)

        /* Write unreferenced UTF-16LE and ASCII garbage outside the active FileNodeList graph */
        val orphanUtf16 = "ORPHANED_REVISION_SECRET_NOISE".toByteArray(StandardCharsets.UTF_16LE)
        System.arraycopy(orphanUtf16, 0, fileBytes, 6144, orphanUtf16.size)

        val fnd1 = buildObjDecl2RefFnd(prop1Stp, prop1.size, 1)
        val fnd2 = buildObjDecl2RefFnd(prop2Stp, prop2.size, 2)
        val terminator = ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN)
            .putInt(0x0FF or (4 shl 10)).array()

        val fragStp = 1024L
        val fragCb = 16 + fnd1.size + fnd2.size + terminator.size + 20
        val frag = ByteArray(fragCb)
        val fbb = ByteBuffer.wrap(frag).order(ByteOrder.LITTLE_ENDIAN)
        fbb.putLong(0, -0x5ba9854e0a080b3cL) /* 0xA4567AB1F5F7F4C4UL */
        fbb.putInt(8, 1)
        fbb.putInt(12, 0)
        var cursor = 16
        System.arraycopy(fnd1, 0, frag, cursor, fnd1.size); cursor += fnd1.size
        System.arraycopy(fnd2, 0, frag, cursor, fnd2.size); cursor += fnd2.size
        System.arraycopy(terminator, 0, frag, cursor, terminator.size)
        val footerPos = fragCb - 20
        fbb.putLong(footerPos, -1L) /* nil nextFragment stp */
        fbb.putInt(footerPos + 8, 0) /* nil nextFragment cb */
        fbb.putLong(footerPos + 12, -0x743dea3c7dcc45b5L) /* 0x8BC215C38233BA4BUL */
        System.arraycopy(frag, 0, fileBytes, fragStp.toInt(), fragCb)

        ByteBuffer.wrap(fileBytes).order(ByteOrder.LITTLE_ENDIAN).apply {
            putLong(0x0AC, fragStp)
            putInt(0x0B4, fragCb)
        }

        val oneFile = tempFolder.newFile("spec_test.one")
        oneFile.writeBytes(fileBytes)
        ParcelFileDescriptor.open(oneFile, ParcelFileDescriptor.MODE_READ_ONLY).use { pfd ->
            ZeroCacheReadableSource(pfd.fileDescriptor).use { src ->
                val parsed = MsOneStoreParser.parse(src)
                assertNotNull("Expected valid [MS-ONESTORE] parse result", parsed)
                val texts = parsed!!.paragraphs.map { it.text }
                assertEquals(
                    "Duplicate paragraphs must be preserved in exact FileNode order",
                    listOf("Repeated Paragraph", "Repeated Paragraph"),
                    texts
                )
                assertFalse(
                    "Unreferenced chunks outside the active FileNodeList must never leak into output",
                    texts.any { it.contains("ORPHANED_REVISION") }
                )
            }
        }
    }

    @Test
    fun pdfStructureExtractorFollowsKidsPageOrderAndIsolatesPerFontToUnicodeCmaps() {
        val out = ByteArrayOutputStream()
        val offsets = HashMap<Int, Int>()
        fun writeAscii(s: String) = out.write(s.toByteArray(StandardCharsets.ISO_8859_1))
        fun writeObj(objNum: Int, body: String) {
            offsets[objNum] = out.size()
            writeAscii("$objNum 0 obj\n$body\nendobj\n")
        }
        fun writeStreamObj(objNum: Int, dictExtra: String, content: String) {
            val streamBytes = content.toByteArray(StandardCharsets.ISO_8859_1)
            offsets[objNum] = out.size()
            writeAscii("$objNum 0 obj\n<< /Length ${streamBytes.size} $dictExtra >>\nstream\n")
            out.write(streamBytes)
            writeAscii("\nendstream\nendobj\n")
        }

        writeAscii("%PDF-1.7\n")
        /* Object 9: unreferenced / non-page stream placed FIRST in file to defeat sequential stream scraping */
        writeStreamObj(9, "/Type /Metadata", "BT (FAKE_NON_PAGE_STREAM) Tj ET")

        /* Subset font CMaps: BOTH /F1 and /F2 map glyph <0001> to DIFFERENT Unicode codepoints! */
        val cmapF1 = """
            /CIDInit /ProcSet findresource begin
            12 dict begin
            begincmap
            1 begincodespacerange
            <0000> <FFFF>
            endcodespacerange
            1 beginbfchar
            <0001> <0041>
            endbfchar
            endcmap
        """.trimIndent()
        val cmapF2 = """
            /CIDInit /ProcSet findresource begin
            12 dict begin
            begincmap
            1 begincodespacerange
            <0000> <FFFF>
            endcodespacerange
            1 beginbfchar
            <0001> <042F>
            endbfchar
            endcmap
        """.trimIndent()
        writeStreamObj(7, "", cmapF1)
        writeStreamObj(8, "", cmapF2)
        writeObj(10, "<< /Type /Font /Subtype /Type0 /BaseFont /SubA /ToUnicode 7 0 R >>")
        writeObj(11, "<< /Type /Font /Subtype /Type0 /BaseFont /SubB /ToUnicode 8 0 R >>")

        /* Store Page 2 content stream (obj 6) BEFORE Page 1 content stream (obj 5) in physical byte order! */
        writeStreamObj(6, "", "BT /F2 12 Tf <0001> Tj /F1 12 Tf <0001> Tj ET")
        writeStreamObj(5, "", "BT /F1 12 Tf <0001> Tj /F2 12 Tf <0001> Tj ET")

        writeObj(1, "<< /Type /Catalog /Pages 2 0 R >>")
        writeObj(
            2,
            "<< /Type /Pages /Count 2 /Kids [ 3 0 R 4 0 R ] /Resources << /Font << /F1 10 0 R /F2 11 0 R >> >> >>"
        )
        writeObj(3, "<< /Type /Page /Parent 2 0 R /Contents 5 0 R >>")
        writeObj(4, "<< /Type /Page /Parent 2 0 R /Contents 6 0 R >>")

        val xrefOffset = out.size()
        val maxObj = 11
        writeAscii("xref\n0 ${maxObj + 1}\n")
        writeAscii("0000000000 65535 f \n")
        for (id in 1..maxObj) {
            val off = offsets[id] ?: 0
            writeAscii(String.format(java.util.Locale.US, "%010d 00000 n \n", off))
        }
        writeAscii("trailer\n<< /Size ${maxObj + 1} /Root 1 0 R >>\nstartxref\n$xrefOffset\n%%EOF\n")

        val pdfFile = tempFolder.newFile("subset_fonts_out_of_order.pdf")
        pdfFile.writeBytes(out.toByteArray())

        ParcelFileDescriptor.open(pdfFile, ParcelFileDescriptor.MODE_READ_ONLY).use { pfd ->
            ZeroCacheReadableSource(pfd.fileDescriptor).use { src ->
                val extractor = PdfStructureTextExtractor(src)
                assertEquals(2, extractor.pageCountOrZero())
                val page0 = extractor.extractPageText(0)
                val page1 = extractor.extractPageText(1)
                assertEquals("Page 1 must follow /Kids[0] and isolate /F1='A', /F2='Я'", "AЯ", page0)
                assertEquals("Page 2 must follow /Kids[1] and isolate /F2='Я', /F1='A'", "ЯA", page1)
                assertFalse(page0.contains("FAKE_NON_PAGE_STREAM"))
                assertTrue(page0.isNotEmpty() && page1.isNotEmpty())
            }
        }
    }

    @Test
    fun pdfStructureExtractorResolvesIndirectStreamLengthAndSkipsUnmappedTwoByteCidGlyphs() {
        val out = ByteArrayOutputStream()
        val offsets = HashMap<Int, Int>()
        fun writeAscii(s: String) = out.write(s.toByteArray(StandardCharsets.ISO_8859_1))
        fun writeObj(objNum: Int, body: String) {
            offsets[objNum] = out.size()
            writeAscii("$objNum 0 obj\n$body\nendobj\n")
        }

        writeAscii("%PDF-1.7\n")
        val cmapText = """
            /CIDInit /ProcSet findresource begin
            12 dict begin
            begincmap
            1 begincodespacerange
            <0000> <FFFF>
            endcodespacerange
            1 beginbfchar
            <0001> <0416>
            endbfchar
            endcmap
        """.trimIndent()
        val cmapBytes = cmapText.toByteArray(StandardCharsets.ISO_8859_1)
        writeObj(6, "${cmapBytes.size}")
        offsets[5] = out.size()
        writeAscii("5 0 obj\n<< /Length 6 0 R >>\nstream\n")
        out.write(cmapBytes)
        writeAscii("\nendstream\nendobj\n")

        /* Glyph <0001> is mapped to 'Ж' (U+0416); <0042> is unmapped and must NOT become ASCII 'B' */
        val contentBytes = "BT /F1 12 Tf <00010042> Tj ET".toByteArray(StandardCharsets.ISO_8859_1)
        writeObj(8, "${contentBytes.size}")
        offsets[7] = out.size()
        writeAscii("7 0 obj\n<< /Length 8 0 R >>\nstream\n")
        out.write(contentBytes)
        writeAscii("\nendstream\nendobj\n")

        writeObj(4, "<< /Type /Font /Subtype /Type0 /BaseFont /CustomIdentity /Encoding /Identity-H /ToUnicode 5 0 R >>")
        writeObj(1, "<< /Type /Catalog /Pages 2 0 R >>")
        writeObj(2, "<< /Type /Pages /Count 1 /Kids [ 3 0 R ] /Resources << /Font << /F1 4 0 R >> >> >>")
        writeObj(3, "<< /Type /Page /Parent 2 0 R /Contents 7 0 R >>")

        val xrefOffset = out.size()
        val maxObj = 8
        writeAscii("xref\n0 ${maxObj + 1}\n")
        writeAscii("0000000000 65535 f \n")
        for (id in 1..maxObj) {
            val off = offsets[id] ?: 0
            writeAscii(String.format(java.util.Locale.US, "%010d 00000 n \n", off))
        }
        writeAscii("trailer\n<< /Size ${maxObj + 1} /Root 1 0 R >>\nstartxref\n$xrefOffset\n%%EOF\n")

        val pdfFile = tempFolder.newFile("indirect_length_cid.pdf")
        pdfFile.writeBytes(out.toByteArray())
        ParcelFileDescriptor.open(pdfFile, ParcelFileDescriptor.MODE_READ_ONLY).use { pfd ->
            ZeroCacheReadableSource(pfd.fileDescriptor).use { src ->
                val extractor = PdfStructureTextExtractor(src)
                assertEquals(1, extractor.pageCountOrZero())
                val text = extractor.extractPageText(0)
                assertEquals("Ж", text)
                assertFalse("Unmapped 2-byte CID <0042> must never be cast directly to 'B'", text.contains("B"))
            }
        }
    }
}
