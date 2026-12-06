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

import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.charset.StandardCharsets
import java.util.TreeMap
import me.hlebkukleuski.fullfilestudio.core.security.CorruptedDataException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class RealmLargeOffsetAndTruncationTest {

    private class SparseRealmSlice(override val size: Long) : RealmReader.RandomAccessSlice {
        private val chunks = TreeMap<Long, ByteArray>()

        fun put(offset: Long, data: ByteArray) {
            chunks[offset] = data
        }

        override fun readBytes(offset: Long, length: Int): ByteArray {
            if (length == 0) return ByteArray(0)
            if (offset < 0L || length < 0 || offset + length > size) {
                throw CorruptedDataException("Truncated Realm read at 0x${offset.toString(16)} (size=$size)")
            }
            val out = ByteArray(length)
            for ((chunkOff, data) in chunks) {
                val cStart = maxOf(offset, chunkOff)
                val cEnd = minOf(offset + length, chunkOff + data.size)
                if (cStart < cEnd) {
                    System.arraycopy(
                        data,
                        (cStart - chunkOff).toInt(),
                        out,
                        (cStart - offset).toInt(),
                        (cEnd - cStart).toInt()
                    )
                }
            }
            return out
        }
    }

    private fun realmNode64(hasRefs: Boolean, values: List<Long>): ByteArray {
        val out = ByteArray(8 + values.size * 8)
        out[0] = 0x41; out[1] = 0x41; out[2] = 0x41; out[3] = 0x41
        out[4] = ((if (hasRefs) 0x40 else 0x00) or 0x07).toByte() /* widthType=0, widthScheme=7 (64-bit) */
        out[5] = ((values.size ushr 16) and 0xFF).toByte()
        out[6] = ((values.size ushr 8) and 0xFF).toByte()
        out[7] = (values.size and 0xFF).toByte()
        val bb = ByteBuffer.wrap(out).order(ByteOrder.LITTLE_ENDIAN)
        for (i in values.indices) {
            bb.putLong(8 + i * 8, values[i])
        }
        return out
    }

    private fun realmByteBlobNode(raw: ByteArray): ByteArray {
        val out = ByteArray(8 + raw.size)
        out[0] = 0x41; out[1] = 0x41; out[2] = 0x41; out[3] = 0x41
        out[4] = 0x04 /* widthType=0, widthScheme=4 (8-bit) */
        out[5] = ((raw.size ushr 16) and 0xFF).toByte()
        out[6] = ((raw.size ushr 8) and 0xFF).toByte()
        out[7] = (raw.size and 0xFF).toByte()
        System.arraycopy(raw, 0, out, 8, raw.size)
        return out
    }

    private fun populateAt40Mb(slice: SparseRealmSlice): Long {
        val base = 40L * 1024L * 1024L /* 40 MB > 32 MB legacy cap */
        var cursor = base
        fun alloc(bytes: ByteArray): Long {
            val aligned = (cursor + 7L) and -8L
            slice.put(aligned, bytes)
            cursor = aligned + bytes.size
            return aligned
        }

        fun allocStringArray(strings: List<String>): Long {
            val encoded = ArrayList<Byte>()
            val endOffsets = ArrayList<Long>(strings.size)
            for (s in strings) {
                for (b in s.toByteArray(StandardCharsets.UTF_8)) encoded.add(b)
                encoded.add(0)
                endOffsets.add(encoded.size.toLong())
            }
            val offsetsRef = alloc(realmNode64(hasRefs = false, values = endOffsets))
            val blobRef = alloc(realmByteBlobNode(encoded.toByteArray()))
            return alloc(realmNode64(hasRefs = true, values = listOf(offsetsRef, blobRef)))
        }

        val tableNamesRef = allocStringArray(listOf("class_AuditRecords"))
        val colTypesRef = alloc(realmNode64(hasRefs = false, values = listOf(2L))) /* colType 2 = String */
        val colNamesRef = allocStringArray(listOf("payload"))
        val colAttrsRef = alloc(realmNode64(hasRefs = false, values = listOf(0L)))
        val specRef = alloc(realmNode64(hasRefs = true, values = listOf(colTypesRef, colNamesRef, colAttrsRef)))

        val strLeafRef = allocStringArray(listOf("AlphaBeyond32MB", "BetaBeyond32MB"))
        val colStoreRef = alloc(realmNode64(hasRefs = true, values = listOf(strLeafRef)))
        val tableRef = alloc(realmNode64(hasRefs = true, values = listOf(specRef, colStoreRef)))
        val tablesRef = alloc(realmNode64(hasRefs = true, values = listOf(tableRef)))
        val topRef = alloc(realmNode64(hasRefs = true, values = listOf(tableNamesRef, tablesRef)))

        val header = ByteArray(24)
        ByteBuffer.wrap(header).order(ByteOrder.LITTLE_ENDIAN).apply {
            putLong(0, topRef)
            putLong(8, 0L)
        }
        header[16] = 'T'.code.toByte()
        header[17] = '-'.code.toByte()
        header[18] = 'D'.code.toByte()
        header[19] = 'B'.code.toByte()
        header[20] = 9 /* formatVersion 9 */
        header[23] = 0 /* slot 0 active */
        slice.put(0L, header)
        return topRef
    }

    @Test
    fun realmReaderReadsTablesAndStringSlabsLocatedBeyond32MbWithoutSilentTruncation() {
        val full50MbSlice = SparseRealmSlice(size = 50L * 1024L * 1024L)
        populateAt40Mb(full50MbSlice)

        val parsed = RealmReader.parseSlice(full50MbSlice)
        assertNotNull("Expected valid ParsedRealm for 50 MB Realm file", parsed)
        val table = parsed!!.tables.firstOrNull { it.name == "AuditRecords" }
        assertNotNull("Expected AuditRecords table at 40 MB offset", table)
        assertEquals(listOf("payload"), table!!.columns)
        assertEquals(
            listOf(listOf("AlphaBeyond32MB"), listOf("BetaBeyond32MB")),
            table.rows
        )
    }

    @Test
    fun realmReaderThrowsCorruptedDataExceptionInsteadOfSilentEmptyStringsWhenTruncatedAt32Mb() {
        val truncated32MbSlice = SparseRealmSlice(size = 32L * 1024L * 1024L)
        val header = ByteArray(24)
        ByteBuffer.wrap(header).order(ByteOrder.LITTLE_ENDIAN).putLong(0, 40L * 1024L * 1024L)
        header[16] = 'T'.code.toByte()
        header[17] = '-'.code.toByte()
        header[18] = 'D'.code.toByte()
        header[19] = 'B'.code.toByte()
        header[20] = 9
        truncated32MbSlice.put(0L, header)

        try {
            RealmReader.parseSlice(truncated32MbSlice)
            fail("Expected CorruptedDataException when Realm top_ref points past truncated 32 MB boundary")
        } catch (expected: CorruptedDataException) {
            assertTrue(expected.message!!.contains("exceeds file size") || expected.message!!.contains("Truncated"))
        }
    }
}
