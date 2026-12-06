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

import java.io.ByteArrayOutputStream
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.charset.StandardCharsets
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class JsonlAndBsonWindowedTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun jsonLinesWindowedReaderSupportsRandomAccessAndWindowEvictionAcrossHundredsOfRows() {
        val jsonlFile = tempFolder.newFile("events.jsonl")
        jsonlFile.bufferedWriter(StandardCharsets.UTF_8).use { writer ->
            for (i in 0 until 320) {
                writer.write("""{"id":$i,"name":"row_$i","flag":${i % 2 == 0}}""")
                writer.newLine()
            }
        }

        val engine = DatabaseInspectorEngineImpl()
        assertTrue(engine.canHandle(ByteArray(0), "jsonl"))

        RandomAccessFile(jsonlFile, "r").use { raf ->
            val session = engine.openSafeDatabase(raf.fd, tempFolder.root, "jsonl")
            try {
                assertFalse("trusted_schema must remain false", session.isSchemaTrustedStatus)
                val headRows = session.fetchVisibleRows(0L, 3)
                assertEquals(3, headRows.size)
                assertTrue(headRows[0].joinToString("|").contains("row_0"))

                // Jump across multiple internal row windows and back again to trigger window reload/eviction
                val farRows = session.fetchVisibleRows(265L, 4)
                assertEquals(4, farRows.size)
                assertTrue(farRows[0].joinToString("|").contains("row_265"))
                assertTrue(farRows[3].joinToString("|").contains("row_268"))

                val revisitedHead = session.fetchVisibleRows(5L, 2)
                assertEquals(2, revisitedHead.size)
                assertTrue(revisitedHead[0].joinToString("|").contains("row_5"))

                val tailRows = session.fetchVisibleRows(318L, 10)
                assertEquals(2, tailRows.size)
                assertTrue(tailRows[1].joinToString("|").contains("row_319"))
            } finally {
                session.close()
            }
        }
    }

    @Test
    fun bsonWindowedReaderDecodesBson11TypesIncludingDecimal128RegexMinMaxKeyAndNestedDocs() {
        val bsonFile = tempFolder.newFile("records.bson")
        bsonFile.writeBytes(buildBsonDocWithModernTypes() + buildSimpleBsonDoc("second_record"))

        val engine = DatabaseInspectorEngineImpl()
        assertTrue(engine.canHandle(ByteArray(0), "bson"))

        RandomAccessFile(bsonFile, "r").use { raf ->
            val session = engine.openSafeDatabase(raf.fd, tempFolder.root, "bson")
            try {
                assertFalse(session.isSchemaTrustedStatus)
                val rows = session.fetchVisibleRows(0L, 10)
                assertEquals(2, rows.size)
                val row0 = rows[0].joinToString(" | ")
                assertTrue("Expected UTF-8 string in BSON row: $row0", row0.contains("alpha"))
                assertTrue("Expected Regex pattern in BSON row: $row0", row0.contains("/^ab+/i"))
                assertTrue("Expected Decimal128 value in BSON row: $row0", row0.contains("Decimal128") || row0.contains("123"))
                assertTrue("Expected MinKey in BSON row: $row0", row0.contains("MinKey"))
                assertTrue("Expected MaxKey in BSON row: $row0", row0.contains("MaxKey"))
                assertTrue("Expected nested doc in BSON row: $row0", row0.contains("{Object}"))
                assertTrue("Expected array items in BSON row: $row0", row0.contains("[Array]"))

                val row1 = rows[1].joinToString(" | ")
                assertTrue(row1.contains("second_record"))
            } finally {
                session.close()
            }
        }
    }

    private fun buildSimpleBsonDoc(label: String): ByteArray {
        val body = ByteArrayOutputStream()
        writeUtf8Field(body, "label", label)
        body.write(0x00)
        val content = body.toByteArray()
        val total = 4 + content.size
        return ByteBuffer.allocate(total).order(ByteOrder.LITTLE_ENDIAN)
            .putInt(total)
            .put(content)
            .array()
    }

    private fun buildBsonDocWithModernTypes(): ByteArray {
        val body = ByteArrayOutputStream()
        writeUtf8Field(body, "title", "alpha")

        // Nested document (0x03)
        val innerDoc = buildSimpleBsonDoc("inner")
        body.write(0x03)
        writeCString(body, "nested")
        body.write(innerDoc)

        // Array (0x04)
        val arrBody = ByteArrayOutputStream()
        writeUtf8Field(arrBody, "0", "elem0")
        arrBody.write(0x00)
        val arrBytes = arrBody.toByteArray()
        body.write(0x04)
        writeCString(body, "items")
        body.write(ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putInt(4 + arrBytes.size).array())
        body.write(arrBytes)

        // Regex (0x0B)
        body.write(0x0B)
        writeCString(body, "pat")
        writeCString(body, "^ab+")
        writeCString(body, "i")

        // Decimal128 (0x13) - IEEE 754 BID encoding of 123 (low=123, high=0x3040000000000000)
        body.write(0x13)
        writeCString(body, "dec")
        val decBuf = ByteBuffer.allocate(16).order(ByteOrder.LITTLE_ENDIAN)
            .putLong(123L)
            .putLong(0x3040000000000000L)
        body.write(decBuf.array())

        // MinKey (0xFF) & MaxKey (0x7F)
        body.write(0xFF)
        writeCString(body, "minK")
        body.write(0x7F)
        writeCString(body, "maxK")

        body.write(0x00)
        val content = body.toByteArray()
        val total = 4 + content.size
        return ByteBuffer.allocate(total).order(ByteOrder.LITTLE_ENDIAN)
            .putInt(total)
            .put(content)
            .array()
    }

    private fun writeCString(out: ByteArrayOutputStream, s: String) {
        out.write(s.toByteArray(StandardCharsets.UTF_8))
        out.write(0)
    }

    private fun writeUtf8Field(out: ByteArrayOutputStream, key: String, value: String) {
        out.write(0x02)
        writeCString(out, key)
        val utf8 = value.toByteArray(StandardCharsets.UTF_8)
        out.write(ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putInt(utf8.size + 1).array())
        out.write(utf8)
        out.write(0)
    }
}
