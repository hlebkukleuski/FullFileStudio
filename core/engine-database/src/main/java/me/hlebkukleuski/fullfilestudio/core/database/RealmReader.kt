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
 *
 * Realm (T-DB) slab allocator and B+Tree array layout informed by Realm Core
 * (https://github.com/realm/realm-core, Copyright 2016-2026 Realm Inc. / MongoDB, Inc., Apache-2.0).
 */

package me.hlebkukleuski.fullfilestudio.core.database

import android.util.LruCache
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.charset.StandardCharsets
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import me.hlebkukleuski.fullfilestudio.core.security.CorruptedDataException
import me.hlebkukleuski.fullfilestudio.core.security.ZeroCacheReadableSource

object RealmReader {
    data class ParsedTable(val name: String, val columns: List<String>, val rows: List<List<String>>)
    data class ParsedRealm(val formatVersion: Int, val activeTopRef: Long, val tables: List<ParsedTable>)

    interface RandomAccessSlice {
        val size: Long
        fun readBytes(offset: Long, length: Int): ByteArray
    }

    private class ByteArraySlice(private val bytes: ByteArray) : RandomAccessSlice {
        override val size: Long get() = bytes.size.toLong()
        override fun readBytes(offset: Long, length: Int): ByteArray {
            if (length == 0) return ByteArray(0)
            if (offset < 0L || length < 0 || offset + length > bytes.size.toLong()) {
                throw CorruptedDataException(
                    "Truncated Realm slab at offset 0x${offset.toString(16)} (+$length > ${bytes.size} bytes)"
                )
            }
            val start = offset.toInt()
            return bytes.copyOfRange(start, start + length)
        }
    }

    private class PreadCachedSlice(private val source: ZeroCacheReadableSource) : RandomAccessSlice {
        override val size: Long = source.size
        private val pageShift = 16 /* 64 KB pages */
        private val pageSize = 1 shl pageShift
        private val pageMask = (pageSize - 1).toLong()
        private val pageCache = object : LruCache<Long, ByteArray>(32) {}

        private fun loadPage(pageIndex: Long): ByteArray {
            synchronized(pageCache) {
                pageCache.get(pageIndex)?.let { return it }
            }
            val fileOff = pageIndex shl pageShift
            val toRead = minOf(pageSize.toLong(), (size - fileOff).coerceAtLeast(0L)).toInt()
            if (toRead <= 0) return ByteArray(0)
            val direct = ByteBuffer.allocateDirect(toRead)
            val got = source.readAt(fileOff, direct)
            if (got <= 0) return ByteArray(0)
            direct.flip()
            val arr = ByteArray(got)
            direct.get(arr)
            synchronized(pageCache) {
                pageCache.put(pageIndex, arr)
            }
            return arr
        }

        override fun readBytes(offset: Long, length: Int): ByteArray {
            if (length == 0) return ByteArray(0)
            if (offset < 0L || length < 0 || offset + length > size) {
                throw CorruptedDataException(
                    "Truncated Realm slab at offset 0x${offset.toString(16)} (+$length > $size bytes)"
                )
            }
            if (length > pageSize * 2) {
                val direct = ByteBuffer.allocateDirect(length)
                var done = 0
                while (done < length) {
                    val r = source.readAt(offset + done, direct)
                    if (r <= 0) break
                    done += r
                }
                if (done < length) {
                    throw CorruptedDataException("Short read on Realm slab at 0x${offset.toString(16)}")
                }
                direct.flip()
                return ByteArray(length).also { direct.get(it) }
            }

            val out = ByteArray(length)
            var remaining = length
            var curOff = offset
            var dstPos = 0
            while (remaining > 0) {
                val pageIdx = curOff ushr pageShift
                val inPageOff = (curOff and pageMask).toInt()
                val page = loadPage(pageIdx)
                val avail = (page.size - inPageOff).coerceAtLeast(0)
                if (avail <= 0) {
                    throw CorruptedDataException("Unreadable Realm page at 0x${curOff.toString(16)}")
                }
                val copyLen = minOf(remaining, avail)
                System.arraycopy(page, inPageOff, out, dstPos, copyLen)
                curOff += copyLen
                dstPos += copyLen
                remaining -= copyLen
            }
            return out
        }
    }

    private class NodeHeader(
        val ref: Long,
        val isInnerBptree: Boolean,
        val hasRefs: Boolean,
        val contextFlag: Boolean,
        val widthType: Int,
        val widthScheme: Int,
        val widthBits: Int,
        val size: Int
    ) {
        val dataOffset: Long get() = ref + 8L
    }

    fun isRealmHeader(bytes: ByteArray): Boolean {
        if (bytes.size >= 24 &&
            bytes[16] == 'T'.code.toByte() && bytes[17] == '-'.code.toByte() &&
            bytes[18] == 'D'.code.toByte() && bytes[19] == 'B'.code.toByte()
        ) return true
        return bytes.size >= 4 &&
            bytes[0] == 'T'.code.toByte() && bytes[1] == '-'.code.toByte() &&
            bytes[2] == 'D'.code.toByte() && bytes[3] == 'B'.code.toByte()
    }

    fun parse(source: ZeroCacheReadableSource): ParsedRealm? {
        if (source.size < 24L) return null
        return parseSlice(PreadCachedSlice(source))
    }

    fun parse(bytes: ByteArray): ParsedRealm? {
        if (bytes.size < 24) return null
        return parseSlice(ByteArraySlice(bytes))
    }

    fun parseSlice(slice: RandomAccessSlice): ParsedRealm? {
        if (slice.size < 24L) return null
        val header = slice.readBytes(0L, 24)
        val hasStdMagic = header[16] == 'T'.code.toByte() && header[17] == '-'.code.toByte() &&
            header[18] == 'D'.code.toByte() && header[19] == 'B'.code.toByte()
        if (!hasStdMagic) return null

        val bb = ByteBuffer.wrap(header).order(ByteOrder.LITTLE_ENDIAN)
        val topRef0 = bb.getLong(0)
        val topRef1 = bb.getLong(8)
        val fmt0 = header[20].toInt() and 0xFF
        val fmt1 = header[21].toInt() and 0xFF
        val flags = header[23].toInt() and 0xFF
        val useSecond = (flags and 1) != 0
        val activeTopRef = if (useSecond) topRef1 else topRef0
        val formatVersion = if (useSecond) fmt1 else fmt0

        if (activeTopRef <= 0L || activeTopRef + 8L > slice.size) {
            throw CorruptedDataException(
                "Realm active top_ref 0x${activeTopRef.toString(16)} exceeds file size (${slice.size} bytes)."
            )
        }

        val outTables = ArrayList<ParsedTable>()
        val schemaSummary = ArrayList<List<String>>()

        val topNode = readHeader(slice, activeTopRef)
        if (topNode != null && topNode.hasRefs && topNode.size >= 2) {
            val tableNamesRef = readRef(slice, topNode, 0)
            val tablesRef = readRef(slice, topNode, 1)
            val tableNames = readStringArray(slice, tableNamesRef)
            val tablesArr = readHeader(slice, tablesRef)
            val count = minOf(tableNames.size, tablesArr?.size ?: 0)
            for (i in 0 until count) {
                val rawName = tableNames[i]
                val tblRef = if (tablesArr != null) readRef(slice, tablesArr, i) else 0L
                val parsed = parseTable(slice, rawName, tblRef, formatVersion)
                if (parsed != null) {
                    outTables.add(parsed)
                    schemaSummary.add(
                        listOf(
                            rawName,
                            parsed.columns.size.toString(),
                            parsed.rows.size.toString(),
                            parsed.columns.joinToString(", ")
                        )
                    )
                }
            }
        }

        val metaRows = ArrayList<List<String>>()
        metaRows.add(listOf("Format Version", formatVersion.toString()))
        metaRows.add(listOf("Active Slot", if (useSecond) "1" else "0"))
        metaRows.add(listOf("Active Top Ref", "0x${activeTopRef.toString(16)}"))
        metaRows.add(listOf("File Size", "${slice.size} bytes"))
        metaRows.add(listOf("Tables Found", outTables.size.toString()))
        for (sr in schemaSummary) {
            metaRows.add(listOf("Table: ${sr[0]}", "${sr[1]} cols, ${sr[2]} rows (${sr[3]})"))
        }
        outTables.add(ParsedTable("_Realm_Metadata", listOf("Property", "Value"), metaRows))
        return ParsedRealm(formatVersion, activeTopRef, outTables)
    }

    private class ClusterLeafDescriptor(
        val startRow: Int,
        val rowCount: Int,
        val nodeRef: Long
    )

    private class LazyRealmClusterRowList(
        private val slice: RandomAccessSlice,
        private val colCount: Int,
        private val leafIndices: IntArray,
        private val types: IntArray,
        private val nullable: BooleanArray,
        private val clusters: List<ClusterLeafDescriptor>,
        totalRows: Int
    ) : AbstractList<List<String>>() {
        override val size: Int = totalRows

        private val clusterCache = object : LinkedHashMap<Int, List<List<String>>>(8, 0.75f, true) {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Int, List<List<String>>>?): Boolean = size > 8
        }

        private fun findCluster(rowIdx: Int): Int {
            var lo = 0
            var hi = clusters.size - 1
            var best = -1
            while (lo <= hi) {
                val mid = (lo + hi) ushr 1
                if (clusters[mid].startRow <= rowIdx) {
                    best = mid
                    lo = mid + 1
                } else {
                    hi = mid - 1
                }
            }
            return best
        }

        override fun get(index: Int): List<String> {
            if (index !in 0 until size) throw IndexOutOfBoundsException("Realm row $index out of 0 until $size")
            val ci = findCluster(index)
            if (ci < 0) return List(colCount) { "NULL" }
            val cluster = clusters[ci]
            val localRow = index - cluster.startRow
            val decoded = synchronized(clusterCache) { clusterCache[ci] } ?: decodeCluster(cluster).also {
                synchronized(clusterCache) { clusterCache[ci] = it }
            }
            return decoded.getOrElse(localRow) { List(colCount) { "NULL" } }
        }

        private fun decodeCluster(cluster: ClusterLeafDescriptor): List<List<String>> {
            val hdr = readHeader(slice, cluster.nodeRef) ?: return List(cluster.rowCount) { List(colCount) { "NULL" } }
            val cols = Array(colCount) { ArrayList<String>(cluster.rowCount) }
            for (c in leafIndices.indices) {
                val slot = leafIndices[c] + 1
                if (slot in 1 until hdr.size) {
                    val leafRef = readRef(slice, hdr, slot)
                    if (leafRef > 0L) {
                        readLeafColumn(slice, leafRef, types[c], nullable[c], cluster.rowCount, cols[c], cluster.rowCount)
                    }
                }
                while (cols[c].size < cluster.rowCount) cols[c].add("NULL")
            }
            return List(cluster.rowCount) { r ->
                List(colCount) { c -> cols[c].getOrElse(r) { "NULL" } }
            }
        }
    }

    private fun parseTable(slice: RandomAccessSlice, tableName: String, tblRef: Long, formatVersion: Int): ParsedTable? {
        val tblNode = readHeader(slice, tblRef) ?: return null
        if (!tblNode.hasRefs || tblNode.size < 2) return null
        val specRef = readRef(slice, tblNode, 0)
        val specNode = readHeader(slice, specRef) ?: return null
        if (!specNode.hasRefs || specNode.size < 2) return null

        val typesRef = readRef(slice, specNode, 0)
        val namesRef = readRef(slice, specNode, 1)
        val attrsRef = if (specNode.size > 2) readRef(slice, specNode, 2) else 0L
        val keysRef = if (specNode.size > 3) readRef(slice, specNode, 3) else 0L

        val colNames = readStringArray(slice, namesRef)
        val colTypes = readIntArray(slice, typesRef)
        val colAttrs = if (attrsRef > 0L) readIntArray(slice, attrsRef) else LongArray(colNames.size)
        val colKeys = if (keysRef > 0L) readIntArray(slice, keysRef) else LongArray(0)
        if (colNames.isEmpty()) return null

        val colCount = colNames.size

        val colStoreRef = readRef(slice, tblNode, 1)
        val clusterRef = if (tblNode.size >= 3) readRef(slice, tblNode, 2) else 0L
        val isClusterTree = formatVersion >= 10 && clusterRef > 0L && readHeader(slice, clusterRef) != null

        if (isClusterTree) {
            val leafIndices = IntArray(colCount) { ci ->
                val ck = colKeys.getOrElse(ci) { 0L }
                if (ck != 0L) (ck and 0xFFFFL).toInt() else ci
            }
            val effTypes = IntArray(colCount) { ci ->
                val ck = colKeys.getOrElse(ci) { 0L }
                if (ck != 0L) ((ck ushr 16) and 0x3FL).toInt() else colTypes.getOrElse(ci) { 0 }.toInt()
            }
            val effNullable = BooleanArray(colCount) { ci ->
                val ck = colKeys.getOrElse(ci) { 0L }
                val attr = if (ck != 0L) ((ck ushr 22) and 0xFFL).toInt() else colAttrs.getOrElse(ci) { 0L }.toInt()
                (attr and 0x02) != 0
            }
            val clusters = ArrayList<ClusterLeafDescriptor>()
            val totalRows = indexClusterLeaves(slice, clusterRef, clusters, 0, 0)
            val lazyRows = LazyRealmClusterRowList(slice, colCount, leafIndices, effTypes, effNullable, clusters, totalRows)
            return ParsedTable(tableName.removePrefix("class_"), colNames, lazyRows)
        }

        val colData = Array(colCount) { ArrayList<String>() }
        if (colStoreRef > 0L) {
            val colsNode = readHeader(slice, colStoreRef)
            if (colsNode != null && colsNode.hasRefs) {
                for (ci in 0 until minOf(colCount, colsNode.size)) {
                    val cRef = readRef(slice, colsNode, ci)
                    val cType = colTypes.getOrElse(ci) { 0 }.toInt()
                    val nullable = (colAttrs.getOrElse(ci) { 0L }.toInt() and 0x02) != 0
                    readColumnValues(slice, cRef, cType, nullable, colData[ci], 0)
                }
            }
        }

        val rowCount = colData.maxOfOrNull { it.size } ?: 0
        val rows = ArrayList<List<String>>(rowCount)
        for (r in 0 until rowCount) {
            rows.add(List(colCount) { ci -> colData[ci].getOrElse(r) { "NULL" } })
        }
        return ParsedTable(tableName.removePrefix("class_"), colNames, rows)
    }

    private fun indexClusterLeaves(
        slice: RandomAccessSlice,
        nodeRef: Long,
        outClusters: ArrayList<ClusterLeafDescriptor>,
        startRow: Int,
        depth: Int
    ): Int {
        if (depth > 16 || nodeRef <= 0L) return startRow
        val hdr = readHeader(slice, nodeRef) ?: return startRow
        if (!hdr.hasRefs || hdr.size == 0) return startRow
        if (hdr.isInnerBptree) {
            val childrenRef = readRef(slice, hdr, 0)
            val childrenNode = readHeader(slice, childrenRef) ?: return startRow
            var cur = startRow
            for (i in 0 until childrenNode.size) {
                val childRef = readRef(slice, childrenNode, i)
                if (childRef > 0L) {
                    cur = indexClusterLeaves(slice, childRef, outClusters, cur, depth + 1)
                }
            }
            return cur
        }
        val keyRef = readRef(slice, hdr, 0)
        val keyCount = if (keyRef > 0L) readHeader(slice, keyRef)?.size ?: 0 else 0
        if (keyCount <= 0) return startRow
        outClusters.add(ClusterLeafDescriptor(startRow, keyCount, nodeRef))
        return (startRow.toLong() + keyCount.toLong()).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
    }

    private fun readColumnValues(
        slice: RandomAccessSlice,
        ref: Long,
        colType: Int,
        nullable: Boolean,
        out: ArrayList<String>,
        depth: Int
    ) {
        if (depth > 16 || ref <= 0L || out.size >= 250_000) return
        val hdr = readHeader(slice, ref) ?: return
        if (hdr.isInnerBptree && hdr.hasRefs) {
            for (i in 0 until hdr.size) {
                val childRef = readRef(slice, hdr, i)
                if (childRef > 0L && i < hdr.size - 1) readColumnValues(slice, childRef, colType, nullable, out, depth + 1)
            }
            return
        }
        readLeafColumn(slice, ref, colType, nullable, hdr.size, out, (250_000 - out.size).coerceAtLeast(0))
    }

    private fun readLeafColumn(
        slice: RandomAccessSlice,
        ref: Long,
        colType: Int,
        nullable: Boolean,
        expectedCount: Int,
        out: ArrayList<String>,
        maxTake: Int
    ) {
        val hdr = readHeader(slice, ref) ?: return
        val remaining = maxTake.coerceAtLeast(0)
        if (remaining == 0) return
        when (colType) {
            0 -> {
                val vals = readIntArray(slice, ref)
                if (nullable && vals.isNotEmpty()) {
                    val nullVal = vals[0]
                    for (i in 1 until minOf(vals.size, 1 + remaining)) {
                        out.add(if (vals[i] == nullVal) "NULL" else vals[i].toString())
                    }
                } else {
                    for (i in 0 until minOf(vals.size, remaining)) out.add(vals[i].toString())
                }
            }
            1 -> {
                val vals = readIntArray(slice, ref)
                if (nullable && vals.isNotEmpty()) {
                    val nullVal = vals[0]
                    for (i in 1 until minOf(vals.size, 1 + remaining)) {
                        out.add(if (vals[i] == nullVal) "NULL" else if (vals[i] != 0L) "true" else "false")
                    }
                } else {
                    for (i in 0 until minOf(vals.size, remaining)) out.add(if (vals[i] != 0L) "true" else "false")
                }
            }
            2 -> {
                val strs = readStringArray(slice, ref)
                for (i in 0 until minOf(strs.size, remaining)) out.add(strs[i])
            }
            4 -> {
                val blobs = readBinarySizes(slice, ref)
                for (i in 0 until minOf(blobs.size, remaining)) out.add(blobs[i])
            }
            8 -> {
                if (hdr.hasRefs && hdr.size >= 2) {
                    val secRef = readRef(slice, hdr, 0)
                    val nsRef = readRef(slice, hdr, 1)
                    val secs = readIntArray(slice, secRef)
                    val nanos = readIntArray(slice, nsRef)
                    val fmt = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).apply {
                        timeZone = TimeZone.getTimeZone("UTC")
                    }
                    val startIdx = if (nullable && secs.isNotEmpty()) 1 else 0
                    val nullVal = if (nullable && secs.isNotEmpty()) secs[0] else Long.MIN_VALUE
                    for (i in startIdx until minOf(secs.size, startIdx + remaining)) {
                        if (nullable && secs[i] == nullVal) out.add("NULL")
                        else out.add(fmt.format(Date(secs[i] * 1000L + (nanos.getOrElse(i) { 0L } / 1_000_000L))))
                    }
                }
            }
            9 -> {
                val count = minOf(hdr.size / 4, remaining)
                if (count > 0) {
                    val raw = slice.readBytes(hdr.dataOffset, count * 4)
                    val bb = ByteBuffer.wrap(raw).order(ByteOrder.LITTLE_ENDIAN)
                    for (i in 0 until count) {
                        val f = bb.getFloat(i * 4)
                        out.add(if (f.isNaN()) "NULL" else f.toString())
                    }
                }
            }
            10 -> {
                val count = minOf(hdr.size / 8, remaining)
                if (count > 0) {
                    val raw = slice.readBytes(hdr.dataOffset, count * 8)
                    val bb = ByteBuffer.wrap(raw).order(ByteOrder.LITTLE_ENDIAN)
                    for (i in 0 until count) {
                        val d = bb.getDouble(i * 8)
                        out.add(if (d.isNaN()) "NULL" else d.toString())
                    }
                }
            }
            12 -> {
                val vals = readIntArray(slice, ref)
                for (i in 0 until minOf(vals.size, remaining)) {
                    out.add(if (vals[i] == 0L) "NULL" else "Link#${vals[i]}")
                }
            }
            else -> {
                val count = minOf(expectedCount, remaining)
                repeat(count) { out.add("[type:$colType]") }
            }
        }
    }

    private fun readHeader(slice: RandomAccessSlice, ref: Long): NodeHeader? {
        if (ref <= 0L || (ref and 7L) != 0L) return null
        if (ref + 8L > slice.size) {
            throw CorruptedDataException(
                "Realm node reference 0x${ref.toString(16)} lies past end of file (${slice.size} bytes)."
            )
        }
        val hdr = slice.readBytes(ref, 8)
        if (hdr[0] != 0x41.toByte() || hdr[1] != 0x41.toByte() || hdr[2] != 0x41.toByte() || hdr[3] != 0x41.toByte()) {
            return null
        }
        val flags = hdr[4].toInt() and 0xFF
        val isInner = (flags and 0x80) != 0
        val hasRefs = (flags and 0x40) != 0
        val ctx = (flags and 0x20) != 0
        val widthType = (flags ushr 3) and 0x03
        val widthScheme = flags and 0x07
        val widthBits = when (widthType) {
            0 -> when (widthScheme) { 0 -> 0; 1 -> 1; 2 -> 2; 3 -> 4; 4 -> 8; 5 -> 16; 6 -> 32; else -> 64 }
            1 -> 8
            else -> 0
        }
        val size = ((hdr[5].toInt() and 0xFF) shl 16) or ((hdr[6].toInt() and 0xFF) shl 8) or (hdr[7].toInt() and 0xFF)
        return NodeHeader(ref, isInner, hasRefs, ctx, widthType, widthScheme, widthBits, size)
    }

    private fun payloadByteLength(hdr: NodeHeader, count: Int): Int {
        if (count <= 0 || hdr.widthBits == 0) return 0
        return ((count.toLong() * hdr.widthBits.toLong() + 7L) ushr 3).toInt()
    }

    private fun decodeElementFromPayload(payload: ByteArray, widthBits: Int, idx: Int): Long {
        return when (widthBits) {
            1 -> {
                val p = idx ushr 3
                if (p >= payload.size) 0L else ((payload[p].toInt() ushr (idx and 7)) and 1).toLong()
            }
            2 -> {
                val p = idx ushr 2
                if (p >= payload.size) 0L else ((payload[p].toInt() ushr ((idx and 3) * 2)) and 3).toLong()
            }
            4 -> {
                val p = idx ushr 1
                if (p >= payload.size) 0L else ((payload[p].toInt() ushr ((idx and 1) * 4)) and 0xF).toLong()
            }
            8 -> if (idx >= payload.size) 0L else payload[idx].toLong()
            16 -> {
                val p = idx * 2
                if (p + 2 > payload.size) 0L else ByteBuffer.wrap(payload, p, 2).order(ByteOrder.LITTLE_ENDIAN).short.toLong()
            }
            32 -> {
                val p = idx * 4
                if (p + 4 > payload.size) 0L else ByteBuffer.wrap(payload, p, 4).order(ByteOrder.LITTLE_ENDIAN).int.toLong()
            }
            64 -> {
                val p = idx * 8
                if (p + 8 > payload.size) 0L else ByteBuffer.wrap(payload, p, 8).order(ByteOrder.LITTLE_ENDIAN).long
            }
            else -> 0L
        }
    }

    private fun readRef(slice: RandomAccessSlice, hdr: NodeHeader, idx: Int): Long {
        if (idx < 0 || idx >= hdr.size || hdr.widthBits == 0) return 0L
        val bitPos = idx.toLong() * hdr.widthBits.toLong()
        val byteOff = hdr.dataOffset + (bitPos ushr 3)
        val byteCount = ((hdr.widthBits + 7) ushr 3).coerceAtLeast(1)
        val raw = slice.readBytes(byteOff, byteCount)
        val v = when (hdr.widthBits) {
            1 -> ((raw[0].toInt() ushr (idx and 7)) and 1).toLong()
            2 -> ((raw[0].toInt() ushr ((idx and 3) * 2)) and 3).toLong()
            4 -> ((raw[0].toInt() ushr ((idx and 1) * 4)) and 0xF).toLong()
            8 -> raw[0].toLong()
            16 -> ByteBuffer.wrap(raw).order(ByteOrder.LITTLE_ENDIAN).short.toLong()
            32 -> ByteBuffer.wrap(raw).order(ByteOrder.LITTLE_ENDIAN).int.toLong()
            64 -> ByteBuffer.wrap(raw).order(ByteOrder.LITTLE_ENDIAN).long
            else -> 0L
        }
        return if (v > 0L && (v and 1L) == 0L) v else 0L
    }

    private fun readIntArray(slice: RandomAccessSlice, ref: Long): LongArray {
        val hdr = readHeader(slice, ref) ?: return LongArray(0)
        val n = minOf(hdr.size, 65536)
        if (n <= 0 || hdr.widthBits == 0) return LongArray(n)
        val payload = slice.readBytes(hdr.dataOffset, payloadByteLength(hdr, n))
        return LongArray(n) { decodeElementFromPayload(payload, hdr.widthBits, it) }
    }

    private fun readStringArray(slice: RandomAccessSlice, ref: Long): List<String> {
        val hdr = readHeader(slice, ref) ?: return emptyList()
        val out = ArrayList<String>()
        if (hdr.hasRefs && hdr.size >= 2) {
            val offsetsRef = readRef(slice, hdr, 0)
            val blobRef = readRef(slice, hdr, 1)
            val offsets = readIntArray(slice, offsetsRef)
            val blobHdr = readHeader(slice, blobRef) ?: return emptyList()
            val blobBase = blobHdr.dataOffset
            var prev = 0L
            for (endOffL in offsets) {
                if (endOffL > prev) {
                    val rawLen = (endOffL - prev).toInt()
                    val sBytes = slice.readBytes(blobBase + prev, rawLen)
                    var sLen = sBytes.size
                    if (sLen > 0 && sBytes[sLen - 1].toInt() == 0) sLen--
                    out.add(String(sBytes, 0, sLen.coerceAtLeast(0), StandardCharsets.UTF_8))
                } else {
                    out.add("")
                }
                prev = endOffL
                if (out.size >= 65536) break
            }
            return out
        }
        if (hdr.widthType == 1 && hdr.size > 0) {
            val width = 1 shl hdr.widthScheme
            val slotWidth = when (hdr.widthScheme) {
                0 -> 0; 1 -> 1; 2 -> 2; 3 -> 4; 4 -> 8; 5 -> 16; 6 -> 32; else -> 64
            }
            val count = if (slotWidth > 0) hdr.size / slotWidth else 0
            val stride = if (count > 0 && hdr.dataOffset + count.toLong() * slotWidth <= slice.size) slotWidth else width
            if (stride > 0 && hdr.size <= 16 * 1024 * 1024) {
                val payload = slice.readBytes(hdr.dataOffset, hdr.size)
                var p = 0
                while (p + stride <= payload.size && out.size < 65536) {
                    val lastByte = payload[p + stride - 1].toInt() and 0xFF
                    if (lastByte == 0) {
                        var len = 0
                        while (len < stride && payload[p + len].toInt() != 0) len++
                        out.add(String(payload, p, len, StandardCharsets.UTF_8))
                    } else if (lastByte in 1..stride) {
                        val len = (stride - 1 - lastByte).coerceAtLeast(0)
                        out.add(String(payload, p, len, StandardCharsets.UTF_8))
                    } else {
                        out.add("NULL")
                    }
                    p += stride
                }
            }
        }
        return out
    }

    private fun readBinarySizes(slice: RandomAccessSlice, ref: Long): List<String> {
        val hdr = readHeader(slice, ref) ?: return emptyList()
        val out = ArrayList<String>()
        if (hdr.hasRefs && hdr.size >= 2) {
            val offsets = readIntArray(slice, readRef(slice, hdr, 0))
            var prev = 0L
            for (endOff in offsets) {
                val len = (endOff - prev).coerceAtLeast(0L)
                out.add("[BLOB $len B]")
                prev = endOff
                if (out.size >= 65536) break
            }
        }
        return out
    }
}
