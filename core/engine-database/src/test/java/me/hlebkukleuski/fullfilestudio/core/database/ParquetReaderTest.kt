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

package me.hlebkukleuski.fullfilestudio.core.database

import java.io.File
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class ParquetReaderTest {

    private val dir = File(javaClass.classLoader!!.getResource("parquet/expected.json")!!.toURI()).parentFile!!

    private fun open(name: String): ParquetReader {
        val bytes = File(dir, "$name.parquet").readBytes()
        return ParquetReader(ParquetByteSource { offset, length ->
            bytes.copyOfRange(offset.toInt(), offset.toInt() + length)
        }, bytes.size.toLong())
    }

    private fun expected(file: String): Pair<List<String>, List<List<String>>> {
        val json = JSONObject(File(dir, file).readText())
        val cols = json.getJSONArray("columns").let { a -> List(a.length()) { a.getString(it) } }
        val rows = json.getJSONArray("rows").let { a ->
            List(a.length()) { r -> a.getJSONArray(r).let { row -> List(row.length()) { row.getString(it) } } }
        }
        return cols to rows
    }

    private fun check(name: String, expectedFile: String = "expected.json") {
        val (cols, rows) = expected(expectedFile)
        val reader = open(name)
        assertEquals(name, cols, reader.leaves.map { it.displayName })
        assertEquals(name, rows.size.toLong(), reader.numRows)
        for (i in rows.indices.reversed()) {
            assertEquals("$name row $i", rows[i], reader.row(i.toLong()))
        }
    }

    @Test fun uncompressed() = check("codec_none")
    @Test fun snappy() = check("codec_snappy")
    @Test fun gzip() = check("codec_gzip")
    @Test fun zstd() = check("codec_zstd")
    @Test fun brotli() = check("codec_brotli")
    @Test fun lz4() = check("codec_lz4")
    @Test fun dataPageV2() = check("v2_pages")
    @Test fun dataPageV2Uncompressed() = check("v2_uncompressed")
    @Test fun plainWithoutDictionary() = check("no_dictionary")
    @Test fun manySmallPagesAndRowGroups() = check("small_pages")
    @Test fun byteStreamSplit() = check("byte_stream_split")
    @Test fun deltaEncodings() = check("delta_encodings")
    @Test fun legacyInt96Timestamps() = check("int96", "expected_int96.json")

    @Test
    fun rejectsOversizedFooterAndDeeplyNestedSchemaWithoutStackOverflow() {
        // 1. Oversized footer (> 32 MB) must be rejected before allocating footer buffer
        val hugeFileSize = 64L * 1024L * 1024L
        val head = "PAR1".toByteArray(Charsets.US_ASCII)
        val tail = java.nio.ByteBuffer.allocate(8).order(java.nio.ByteOrder.LITTLE_ENDIAN)
            .putInt(40 * 1024 * 1024)
            .put("PAR1".toByteArray(Charsets.US_ASCII))
            .array()
        var rejectedFooter = false
        try {
            ParquetReader(ParquetByteSource { off, len ->
                if (off == 0L && len == 4) head else tail
            }, hugeFileSize)
        } catch (_: IllegalArgumentException) {
            rejectedFooter = true
        }
        org.junit.Assert.assertTrue("Oversized Parquet footer must be rejected", rejectedFooter)

        // 2. Deeply nested schema chain (500 elements with numChildren=1) must fail cleanly, not StackOverflowError
        val footerBytes = java.io.ByteArrayOutputStream().apply {
            // Thrift Compact FileMetaData struct: field 2 = list<Struct> of 500 SchemaElements
            write((2 shl 4) or 9) // field delta +2, type LIST (9)
            write((15 shl 4) or 12) // size=15 -> varint follows, elemType=STRUCT (12)
            // varint(500) = 0xF4 0x03
            write(0xF4); write(0x03)
            repeat(500) { idx ->
                // field 4: name string "n"
                write((4 shl 4) or 8); write(1); write('n'.code)
                // field 5: num_children = 1 (zigzag(1)=2) for all except last
                if (idx < 499) {
                    write((1 shl 4) or 5); write(2)
                }
                write(0) // end struct
            }
            write(0) // end FileMetaData
        }.toByteArray()
        val full = ByteArray(4 + footerBytes.size + 8)
        System.arraycopy(head, 0, full, 0, 4)
        System.arraycopy(footerBytes, 0, full, 4, footerBytes.size)
        java.nio.ByteBuffer.wrap(full, 4 + footerBytes.size, 4).order(java.nio.ByteOrder.LITTLE_ENDIAN).putInt(footerBytes.size)
        System.arraycopy(head, 0, full, 4 + footerBytes.size + 4, 4)
        var rejectedDepth = false
        try {
            ParquetReader(ParquetByteSource { off, len ->
                full.copyOfRange(off.toInt(), off.toInt() + len)
            }, full.size.toLong())
        } catch (_: IllegalArgumentException) {
            rejectedDepth = true
        }
        org.junit.Assert.assertTrue("Deep Parquet schema nesting must throw IllegalArgumentException", rejectedDepth)
    }
}
