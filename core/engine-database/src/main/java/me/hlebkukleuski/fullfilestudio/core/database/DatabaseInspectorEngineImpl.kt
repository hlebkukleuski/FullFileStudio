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

import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteDatabase.OpenParams
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.os.ParcelFileDescriptor
import android.system.Os
import android.text.TextPaint
import android.text.TextUtils
import java.io.BufferedReader
import java.io.File
import java.io.FileDescriptor
import java.io.FileOutputStream
import java.io.InputStreamReader
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.charset.Charset
import java.nio.charset.CodingErrorAction
import java.nio.charset.StandardCharsets
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.concurrent.Executors
import kotlin.math.max
import kotlin.math.min
import me.hlebkukleuski.fullfilestudio.core.engine.DatabaseSessionLocal
import me.hlebkukleuski.fullfilestudio.core.engine.DetectedFormat
import me.hlebkukleuski.fullfilestudio.core.engine.DocumentSession
import me.hlebkukleuski.fullfilestudio.core.engine.FileSignatureDetector
import me.hlebkukleuski.fullfilestudio.core.engine.bridge.GplCoreEngineBridgeLoader
import me.hlebkukleuski.fullfilestudio.core.engine.modules.DatabaseInspectorEngine
import me.hlebkukleuski.fullfilestudio.core.engine.modules.DatabaseSession
import me.hlebkukleuski.fullfilestudio.core.security.CorruptedDataException
import me.hlebkukleuski.fullfilestudio.core.security.ZeroCacheReadableSource
import org.json.JSONArray
import org.json.JSONObject

private const val LIGHT_THEME_PAGE_FLAG = 1 shl 30
private const val MAX_DB_PAGE_TEXT_ROWS = 50_000
private const val MAX_DB_PAGE_TEXT_CHARS = 4_000_000

private val DARK_SHEET_BG_COLOR = Color.rgb(0x12, 0x12, 0x12)
private val DARK_SHEET_CELL_BG_COLOR = Color.rgb(0x1E, 0x1E, 0x2E)
private val DARK_SHEET_HEADER_BG_COLOR = Color.rgb(0x18, 0x18, 0x25)
private val DARK_SHEET_GRID_COLOR = Color.rgb(0x31, 0x32, 0x44)
private val DARK_SHEET_TEXT_COLOR = Color.rgb(0xFF, 0xFF, 0xFF)
private val DARK_SHEET_HEADER_TEXT_COLOR = Color.rgb(0xBA, 0xC2, 0xDE)

private val LIGHT_SHEET_BG_COLOR = Color.rgb(0xF5, 0xF7, 0xFA)
private val LIGHT_SHEET_CELL_BG_COLOR = Color.rgb(0xFF, 0xFF, 0xFF)
private val LIGHT_SHEET_HEADER_BG_COLOR = Color.rgb(0xEE, 0xF1, 0xF6)
private val LIGHT_SHEET_GRID_COLOR = Color.rgb(0xD8, 0xDE, 0xE9)
private val LIGHT_SHEET_TEXT_COLOR = Color.rgb(0x1A, 0x1C, 0x24)
private val LIGHT_SHEET_HEADER_TEXT_COLOR = Color.rgb(0x5A, 0x62, 0x75)

interface DatabaseInspectorEngineLocal {
    fun canHandle(signature: ByteArray, extension: String): Boolean
    fun createSession(fd: FileDescriptor): DocumentSession
    fun createSessionWithCacheDir(fd: FileDescriptor, cacheDir: File?): DocumentSession
    fun createSessionWithCacheDir(fd: FileDescriptor, cacheDir: File?, extension: String): DocumentSession
    fun createSessionWithCacheDir(fd: FileDescriptor, cacheDir: File?, extension: String, password: String?): DocumentSession =
        openSafeDatabase(fd, cacheDir, extension, password)
    fun openSafeDatabase(fd: FileDescriptor, cacheDir: File? = null): DatabaseSessionLocal
    fun openSafeDatabase(fd: FileDescriptor, cacheDir: File? = null, extension: String = ""): DatabaseSessionLocal
    fun openSafeDatabase(fd: FileDescriptor, cacheDir: File? = null, extension: String = "", password: String? = null): DatabaseSessionLocal =
        openSafeDatabase(fd, cacheDir, extension)
}

class DatabaseInspectorEngineImpl : DatabaseInspectorEngineLocal, DatabaseInspectorEngine {
    override fun canHandle(signature: ByteArray, extension: String): Boolean {
        val ext = extension.lowercase(Locale.ROOT).trim()
        if (ext in setOf(
                "db", "db3", "s3db", "sl3", "sqlite", "sqlite3",
                "mdb", "accdb", "dbf", "parquet", "duckdb", "realm", "bson", "jsonl", "ndjson"
            )
        ) {
            return true
        }
        if (signature.size >= 20 &&
            signature[0].toInt() == 0 && signature[1].toInt() == 1 &&
            signature[2].toInt() == 0 && signature[3].toInt() == 0
        ) {
            val magic = String(signature, 4, 15, StandardCharsets.US_ASCII)
            if (magic.startsWith("Standard Jet DB") || magic.startsWith("Standard ACE DB")) {
                return true
            }
        }
        if (signature.size >= 4 &&
            signature[0] == 'P'.code.toByte() &&
            signature[1] == 'A'.code.toByte() &&
            signature[2] == 'R'.code.toByte() &&
            (signature[3] == '1'.code.toByte() || signature[3] == 'E'.code.toByte())
        ) {
            return true
        }
        return false
    }

    override fun createSession(fd: FileDescriptor): DocumentSession {
        return openSafeDatabase(fd, null, "")
    }

    override fun createSessionWithCacheDir(fd: FileDescriptor, cacheDir: File?): DocumentSession {
        return openSafeDatabase(fd, cacheDir, "")
    }

    override fun createSessionWithCacheDir(fd: FileDescriptor, cacheDir: File?, extension: String): DocumentSession {
        return openSafeDatabase(fd, cacheDir, extension, null)
    }

    override fun createSessionWithCacheDir(fd: FileDescriptor, cacheDir: File?, extension: String, password: String?): DocumentSession {
        return openSafeDatabase(fd, cacheDir, extension, password)
    }

    override fun openSafeDatabase(fd: FileDescriptor): DatabaseSessionLocal {
        return openSafeDatabase(fd, null, "", null)
    }

    override fun openSafeDatabase(fd: FileDescriptor, cacheDir: File?): DatabaseSessionLocal {
        return openSafeDatabase(fd, cacheDir, "", null)
    }

    override fun openSafeDatabase(fd: FileDescriptor, cacheDir: File?, extension: String): DatabaseSessionLocal {
        return openSafeDatabase(fd, cacheDir, extension, null)
    }

    override fun openSafeDatabase(fd: FileDescriptor, cacheDir: File?, extension: String, password: String?): DatabaseSessionLocal {
        val cleanExt = extension.lowercase(Locale.ROOT).trim()
        val header = ByteBuffer.allocateDirect(4096)
        val fileSize = try { Os.fstat(fd).st_size } catch (_: Throwable) { -1L }
        val r = try { Os.pread(fd, header, 0L) } catch (_: Throwable) { 0 }
        header.flip()

        if (r >= 20) {
            val arr = ByteArray(r)
            header.get(arr)
            header.position(0)
            if (arr[0].toInt() == 0 && arr[1].toInt() == 1 && arr[2].toInt() == 0 && arr[3].toInt() == 0) {
                val magic = String(arr, 4, 15, StandardCharsets.US_ASCII)
                if (magic.startsWith("Standard Jet DB") || magic.startsWith("Standard ACE DB")) {
                    val dup = ParcelFileDescriptor.dup(fd)
                    return GplCoreEngineBridgeLoader.get()?.createAccessSession(dup, password)
                        ?: UnavailableGplDatabaseSession(dup, "Microsoft Access (.mdb/.accdb)")
                }
            }
            if (r >= 16 && String(arr, 0, 15, StandardCharsets.US_ASCII) == "SQLite format 3") {
                return SqliteDatabaseSession(ParcelFileDescriptor.dup(fd), cacheDir)
            }
            if (arr[0] == 'P'.code.toByte() && arr[1] == 'A'.code.toByte() &&
                arr[2] == 'R'.code.toByte() && (arr[3] == '1'.code.toByte() || arr[3] == 'E'.code.toByte())
            ) {
                return ColumnarAndNoSqlDatabaseSession(ParcelFileDescriptor.dup(fd), "parquet")
            }
            if (DuckDbReader.isDuckDbHeader(arr)) {
                return ColumnarAndNoSqlDatabaseSession(ParcelFileDescriptor.dup(fd), "duckdb")
            }
            if (RealmReader.isRealmHeader(arr)) {
                return ColumnarAndNoSqlDatabaseSession(ParcelFileDescriptor.dup(fd), "realm")
            }
        }

        val format = FileSignatureDetector.resolveFormat(fd, header, cleanExt, fileSize)
        if (format == DetectedFormat.DBF || cleanExt == "dbf") {
            return DbfDatabaseSession(ParcelFileDescriptor.dup(fd))
        }
        if (format == DetectedFormat.PARQUET || cleanExt in setOf("parquet", "duckdb", "realm", "bson", "jsonl", "ndjson")) {
            return ColumnarAndNoSqlDatabaseSession(
                ParcelFileDescriptor.dup(fd),
                cleanExt.ifEmpty { "parquet" }
            )
        }

        val pfd = ParcelFileDescriptor.dup(fd)
        return SqliteDatabaseSession(pfd, cacheDir)
    }
}

/*
 * Shared base class for tabular database sessions (Access, DBF, Parquet, BSON, JSONL, DuckDB, Realm).
 */
abstract class BaseInMemoryTableDatabaseSession(
    protected val pfd: ParcelFileDescriptor
) : DatabaseSessionLocal {

    data class InMemoryTable(
        val name: String,
        val columnNames: List<String>,
        val rows: List<List<String>>
    )

    @Volatile protected var isClosed = false
    @Volatile protected var lastErrorMsg: String? = null
    @Volatile protected var activeTableIdx = 0
    override val isSchemaTrustedStatus: Boolean = false

    protected val tables = mutableListOf<InMemoryTable>()
    protected val source = ZeroCacheReadableSource(pfd.fileDescriptor)

    override val pageCount: Int = 1
    override fun getLastError(): String? = lastErrorMsg
    override fun getSheetNames(): List<String> = if (tables.isEmpty()) listOf("Empty DB") else tables.map { it.name }
    override fun getActiveSheetIndex(): Int = activeTableIdx.coerceIn(0, (tables.size - 1).coerceAtLeast(0))

    override fun setActiveSheetIndex(index: Int) {
        if (index in tables.indices) activeTableIdx = index
    }

    override fun fetchVisibleRows(offsetIndex: Long, limit: Int): List<List<String>> {
        val tbl = tables.getOrNull(getActiveSheetIndex()) ?: return emptyList()
        if (offsetIndex >= tbl.rows.size.toLong() || limit <= 0) return emptyList()
        val start = offsetIndex.coerceAtLeast(0L).toInt()
        val end = minOf(tbl.rows.size.toLong(), start.toLong() + limit.toLong()).toInt()
        return tbl.rows.subList(start, end)
    }

    override fun getCellText(row: Int, col: Int): String {
        val tbl = tables.getOrNull(getActiveSheetIndex()) ?: return ""
        return tbl.rows.getOrNull(row)?.getOrNull(col) ?: ""
    }

    override fun getSelectedRangeText(startRow: Int, startCol: Int, endRow: Int, endCol: Int): String {
        val tbl = tables.getOrNull(getActiveSheetIndex()) ?: return ""
        if (tbl.rows.isEmpty() || tbl.columnNames.isEmpty()) return ""
        val rMin = min(startRow, endRow).coerceAtLeast(0)
        val rMax = max(startRow, endRow).coerceAtMost(tbl.rows.size - 1)
        val cMin = min(startCol, endCol).coerceAtLeast(0)
        val cMax = max(startCol, endCol).coerceAtMost(tbl.columnNames.size - 1)
        if (rMin > rMax || cMin > cMax) return ""

        val sb = StringBuilder()
        for (r in rMin..rMax) {
            val row = tbl.rows[r]
            for (c in cMin..cMax) {
                if (c > cMin) sb.append('\t')
                sb.append(row.getOrNull(c) ?: "")
            }
            if (r < rMax) sb.append('\n')
        }
        return sb.toString()
    }

    override fun getPageText(pageIndex: Int): String {
        val cleanIdx = pageIndex and LIGHT_THEME_PAGE_FLAG.inv()
        val targetIdx = if (cleanIdx in tables.indices) cleanIdx else getActiveSheetIndex()
        val tbl = tables.getOrNull(targetIdx) ?: return ""
        val sb = StringBuilder(tbl.columnNames.joinToString("\t"))
        val cap = minOf(tbl.rows.size, MAX_DB_PAGE_TEXT_ROWS)
        for (i in 0 until cap) {
            if (sb.length >= MAX_DB_PAGE_TEXT_CHARS) break
            sb.append('\n').append(tbl.rows[i].joinToString("\t"))
        }
        return sb.toString()
    }

    override fun search(query: String, startPage: Int): Long {
        if (query.isBlank() || isClosed) return -1L
        for (i in startPage.coerceAtLeast(0) until tables.size) {
            val tbl = tables[i]
            if (tbl.columnNames.any { it.contains(query, ignoreCase = true) }) {
                return i.toLong()
            }
            val scanLimit = minOf(tbl.rows.size, 5000)
            for (r in 0 until scanLimit) {
                if (tbl.rows[r].any { it.contains(query, ignoreCase = true) }) {
                    return i.toLong()
                }
            }
        }
        return -1L
    }

    override fun getDocumentWidth(): Float {
        val tbl = tables.getOrNull(getActiveSheetIndex()) ?: return 0f
        if (tbl.columnNames.isEmpty()) return 0f
        return 84f + tbl.columnNames.size * 170f
    }

    override fun getDocumentHeight(): Float {
        val tbl = tables.getOrNull(getActiveSheetIndex()) ?: return 0f
        if (tbl.rows.isEmpty()) return 56f + 48f
        return 56f + tbl.rows.size * 48f
    }

    @Synchronized
    override fun renderTile(pageIndex: Int, tileX: Int, tileY: Int, zoomPermille: Int, bitmap: Bitmap) {
        if (isClosed) return
        val isLightTheme = (pageIndex and LIGHT_THEME_PAGE_FLAG) != 0
        val canvas = Canvas(bitmap)
        canvas.drawColor(if (isLightTheme) LIGHT_SHEET_BG_COLOR else DARK_SHEET_BG_COLOR)

        val tbl = tables.getOrNull(getActiveSheetIndex()) ?: return
        val cols = tbl.columnNames
        if (cols.isEmpty()) return

        val zoom = (zoomPermille / 1000f).coerceIn(0.5f, 4f)
        val headerHeight = 56f * zoom
        val headerWidth = 84f * zoom
        val cellHeight = 48f * zoom
        val dataColCount = cols.size
        val totalRows = tbl.rows.size

        val unzoomedAvailGridW = (bitmap.width.toFloat() - 84f).coerceAtLeast(170f)
        val baseUnzoomedCellW = max(170f, unzoomedAvailGridW / dataColCount)
        val cellWidth = baseUnzoomedCellW * zoom

        val totalTableW = headerWidth + dataColCount * cellWidth
        val totalTableH = headerHeight + totalRows * cellHeight
        val maxEffX = (totalTableW - bitmap.width.toFloat()).coerceAtLeast(0f)
        val maxEffY = (totalTableH - bitmap.height.toFloat()).coerceAtLeast(0f)
        val effX = tileX.toFloat().coerceIn(0f, maxEffX)
        val effY = tileY.toFloat().coerceIn(0f, maxEffY)

        val paintCellBg = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = if (isLightTheme) LIGHT_SHEET_CELL_BG_COLOR else DARK_SHEET_CELL_BG_COLOR
            style = Paint.Style.FILL
        }
        val paintText = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
            color = if (isLightTheme) LIGHT_SHEET_TEXT_COLOR else DARK_SHEET_TEXT_COLOR
            textSize = 26f * zoom
        }
        val paintHeader = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
            color = if (isLightTheme) LIGHT_SHEET_HEADER_TEXT_COLOR else DARK_SHEET_HEADER_TEXT_COLOR
            textSize = 26f * zoom
            isFakeBoldText = true
        }
        val paintHeaderBg = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = if (isLightTheme) LIGHT_SHEET_HEADER_BG_COLOR else DARK_SHEET_HEADER_BG_COLOR
            style = Paint.Style.FILL
        }
        val paintGrid = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = if (isLightTheme) LIGHT_SHEET_GRID_COLOR else DARK_SHEET_GRID_COLOR
            strokeWidth = 2f
        }

        val startCol = (effX / cellWidth).toInt().coerceAtLeast(0)
        val endCol = (startCol + (bitmap.width / cellWidth).toInt() + 2).coerceAtMost(cols.size - 1)
        val startRow = (effY / cellHeight).toInt().coerceAtLeast(0)
        val endRow = (startRow + (bitmap.height / cellHeight).toInt() + 2).coerceAtMost((totalRows - 1).coerceAtLeast(-1))
        val subY = effY % cellHeight

        val tableRightX = (headerWidth + (endCol + 1) * cellWidth - effX).coerceIn(headerWidth, bitmap.width.toFloat())
        val tableBottomY = if (endRow >= startRow) {
            (headerHeight + (endRow - startRow + 1) * cellHeight - subY).coerceIn(headerHeight, bitmap.height.toFloat())
        } else headerHeight

        if (tableBottomY > headerHeight) {
            canvas.drawRect(headerWidth, headerHeight, tableRightX, tableBottomY, paintCellBg)
        }

        if (endRow >= startRow) {
            for (r in startRow..endRow) {
                val rowY = headerHeight + (r - startRow) * cellHeight - subY
                val rowVals = tbl.rows[r]
                for (c in startCol..endCol) {
                    val colX = headerWidth + c * cellWidth - effX
                    val txt = rowVals.getOrNull(c) ?: ""
                    if (txt.isNotEmpty()) {
                        val clipped = TextUtils.ellipsize(
                            txt, paintText, (cellWidth - 16f * zoom).coerceAtLeast(10f), TextUtils.TruncateAt.END
                        ).toString()
                        canvas.save()
                        canvas.clipRect(
                            maxOf(headerWidth, colX + 2f),
                            maxOf(headerHeight, rowY + 2f),
                            colX + cellWidth - 2f,
                            rowY + cellHeight - 2f
                        )
                        canvas.drawText(clipped, colX + 10f * zoom, rowY + 33f * zoom, paintText)
                        canvas.restore()
                    }
                    canvas.drawLine(colX + cellWidth, maxOf(headerHeight, rowY), colX + cellWidth, rowY + cellHeight, paintGrid)
                }
                canvas.drawLine(headerWidth, rowY + cellHeight, tableRightX, rowY + cellHeight, paintGrid)
            }
        }

        canvas.drawRect(0f, 0f, tableRightX, headerHeight, paintHeaderBg)
        for (c in startCol..endCol) {
            val colX = headerWidth + c * cellWidth - effX
            val clippedCol = TextUtils.ellipsize(
                cols[c], paintHeader, (cellWidth - 16f * zoom).coerceAtLeast(10f), TextUtils.TruncateAt.END
            ).toString()
            canvas.drawText(clippedCol, colX + 10f * zoom, 36f * zoom, paintHeader)
            canvas.drawLine(colX + cellWidth, 0f, colX + cellWidth, headerHeight, paintGrid)
        }
        canvas.drawLine(0f, headerHeight, tableRightX, headerHeight, paintGrid)

        if (endRow >= startRow) {
            for (r in startRow..endRow) {
                val rowY = headerHeight + (r - startRow) * cellHeight - subY
                val clampedTop = maxOf(headerHeight, rowY)
                canvas.drawRect(0f, clampedTop, headerWidth, rowY + cellHeight, paintHeaderBg)
                canvas.drawText("${r + 1}", 14f * zoom, rowY + 33f * zoom, paintHeader)
                canvas.drawLine(0f, rowY + cellHeight, headerWidth, rowY + cellHeight, paintGrid)
            }
        }
        canvas.drawRect(0f, 0f, headerWidth, headerHeight, paintHeaderBg)
        canvas.drawLine(headerWidth, 0f, headerWidth, tableBottomY, paintGrid)
        canvas.drawLine(0f, headerHeight, headerWidth, headerHeight, paintGrid)
    }


    @Synchronized
    override fun close() {
        if (isClosed) return
        isClosed = true
        source.close()
        try { pfd.close() } catch (_: Exception) {}
    }
}

/*
 * Read-only inspector for dBase III / IV / V & Visual FoxPro (.dbf) tables.
 */
class DbfDatabaseSession(
    pfd: ParcelFileDescriptor
) : BaseInMemoryTableDatabaseSession(pfd) {

    private data class DbfFieldDesc(
        val name: String,
        val type: Char,
        val length: Int,
        val decimalCount: Int
    )

    init {
        parseDbfTable()
    }

    private fun resolveDbfCharset(ldid: Int, sampleBytes: ByteArray): Charset {
        return when (ldid) {
            0x26, 0x65 -> try { Charset.forName("CP866") } catch (_: Throwable) { Charset.forName("windows-1251") }
            0x57, 0xC9 -> Charset.forName("windows-1251")
            0x01, 0x02, 0x03 -> StandardCharsets.ISO_8859_1
            else -> {
                val utf8Dec = StandardCharsets.UTF_8.newDecoder()
                    .onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT)
                try {
                    utf8Dec.decode(ByteBuffer.wrap(sampleBytes))
                    StandardCharsets.UTF_8
                } catch (_: Throwable) {
                    Charset.forName("windows-1251")
                }
            }
        }
    }

    private class DbfWindowedRowList(
        private val source: ZeroCacheReadableSource,
        private val headerLen: Long,
        private val recordLen: Int,
        private val fields: List<DbfFieldDesc>,
        private val charset: Charset,
        private val activePhysIndices: IntArray?,
        totalLogicalRows: Int,
        private val decoder: (ByteArray, ByteBuffer, Int, DbfFieldDesc, Charset) -> String
    ) : AbstractList<List<String>>() {
        companion object {
            private const val BLOCK_ROWS = 128
        }

        override val size: Int = totalLogicalRows

        private val blockCache = object : LinkedHashMap<Int, List<List<String>>>(16, 0.75f, true) {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Int, List<List<String>>>?): Boolean = size > 16
        }

        override fun get(index: Int): List<String> {
            if (index !in 0 until size) throw IndexOutOfBoundsException("DBF row $index out of 0 until $size")
            val blockId = index / BLOCK_ROWS
            val block = synchronized(blockCache) { blockCache[blockId] } ?: loadBlock(blockId).also {
                synchronized(blockCache) { blockCache[blockId] = it }
            }
            val inBlock = index - blockId * BLOCK_ROWS
            return block.getOrElse(inBlock) { List(fields.size) { "" } }
        }

        private fun loadBlock(blockId: Int): List<List<String>> {
            val startRow = blockId * BLOCK_ROWS
            val count = minOf(BLOCK_ROWS, size - startRow)
            if (count <= 0) return emptyList()

            if (activePhysIndices == null) {
                val byteLen = count * recordLen
                val direct = ByteBuffer.allocateDirect(byteLen)
                val got = try { source.readAt(headerLen + startRow.toLong() * recordLen.toLong(), direct) } catch (_: Throwable) { 0 }
                if (got <= 0) return List(count) { List(fields.size) { "" } }
                direct.flip()
                val raw = ByteArray(got).also { direct.get(it) }
                val bb = ByteBuffer.wrap(raw).order(ByteOrder.LITTLE_ENDIAN)
                val out = ArrayList<List<String>>(count)
                for (i in 0 until count) {
                    val recPos = i * recordLen
                    if (recPos + recordLen > raw.size) {
                        out.add(List(fields.size) { "" })
                    } else {
                        out.add(decodeSingleRecord(raw, bb, recPos))
                    }
                }
                return out
            }

            val firstPhys = activePhysIndices[startRow]
            val lastPhys = activePhysIndices[startRow + count - 1]
            val spanRecords = (lastPhys - firstPhys + 1).coerceAtLeast(1)
            if (spanRecords <= BLOCK_ROWS * 4 && spanRecords.toLong() * recordLen <= 512 * 1024L) {
                val byteLen = spanRecords * recordLen
                val direct = ByteBuffer.allocateDirect(byteLen)
                val got = try { source.readAt(headerLen + firstPhys.toLong() * recordLen.toLong(), direct) } catch (_: Throwable) { 0 }
                direct.flip()
                val raw = ByteArray(got.coerceAtLeast(0)).also { if (got > 0) direct.get(it) }
                val bb = ByteBuffer.wrap(raw).order(ByteOrder.LITTLE_ENDIAN)
                return List(count) { i ->
                    val recPos = (activePhysIndices[startRow + i] - firstPhys) * recordLen
                    if (recPos >= 0 && recPos + recordLen <= raw.size) decodeSingleRecord(raw, bb, recPos) else List(fields.size) { "" }
                }
            }

            val singleDirect = ByteBuffer.allocateDirect(recordLen)
            val singleRaw = ByteArray(recordLen)
            val singleBb = ByteBuffer.wrap(singleRaw).order(ByteOrder.LITTLE_ENDIAN)
            return List(count) { i ->
                singleDirect.clear()
                val phys = activePhysIndices[startRow + i]
                val got = try { source.readAt(headerLen + phys.toLong() * recordLen.toLong(), singleDirect) } catch (_: Throwable) { 0 }
                if (got < recordLen) {
                    List(fields.size) { "" }
                } else {
                    singleDirect.flip()
                    singleDirect.get(singleRaw, 0, recordLen)
                    decodeSingleRecord(singleRaw, singleBb, 0)
                }
            }
        }

        private fun decodeSingleRecord(raw: ByteArray, bb: ByteBuffer, recPos: Int): List<String> {
            val rowCells = ArrayList<String>(fields.size)
            var fldOffset = recPos + 1
            val recEnd = recPos + recordLen
            for (fld in fields) {
                if (fldOffset + fld.length > recEnd || fldOffset + fld.length > raw.size) {
                    rowCells.add("")
                    break
                }
                rowCells.add(decoder(raw, bb, fldOffset, fld, charset))
                fldOffset += fld.length
            }
            return rowCells
        }
    }

    private fun parseDbfTable() {
        try {
            val totalFileSize = source.size
            if (totalFileSize < 32L) {
                lastErrorMsg = "dBase (.dbf) file is empty or truncated (< 32 bytes)."
                return
            }
            /* DBF header length is an unsigned 16-bit integer (<= 65535); read header + 4 KB charset sample only */
            val probeBytesCount = minOf(totalFileSize, 70_000L).toInt()
            val buf = ByteBuffer.allocateDirect(probeBytesCount).order(ByteOrder.LITTLE_ENDIAN)
            val got = source.readAt(0L, buf)
            if (got < 32) {
                lastErrorMsg = "Unable to read dBase (.dbf) header."
                return
            }
            buf.flip()
            val bytes = ByteArray(got)
            buf.get(bytes)
            val bb = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)

            val declaredRecords = bb.getInt(4).toLong() and 0xFFFFFFFFL
            val headerLen = bb.getShort(8).toInt() and 0xFFFF
            val recordLen = bb.getShort(10).toInt() and 0xFFFF
            val ldid = bytes[29].toInt() and 0xFF

            if (headerLen < 32 || recordLen < 1 || headerLen > got) {
                lastErrorMsg = "Corrupted dBase (.dbf) table header."
                return
            }

            val sampleSlice = bytes.copyOfRange(minOf(headerLen, bytes.size), minOf(bytes.size, headerLen + 4096))
            val charset = resolveDbfCharset(ldid, sampleSlice)

            val fields = ArrayList<DbfFieldDesc>()
            var pos = 32
            while (pos + 32 <= headerLen && pos + 32 <= bytes.size) {
                val term = bytes[pos].toInt() and 0xFF
                if (term == 0x0D || term == 0x00) break
                var nameEnd = pos
                while (nameEnd < pos + 11 && bytes[nameEnd].toInt() != 0) nameEnd++
                val fieldName = String(bytes, pos, nameEnd - pos, charset).trim().ifEmpty { "FIELD_${fields.size + 1}" }
                val fieldType = (bytes[pos + 11].toInt() and 0xFF).toChar()
                val fieldLen = bytes[pos + 16].toInt() and 0xFF
                val decCount = bytes[pos + 17].toInt() and 0xFF
                if (fieldLen > 0) {
                    fields.add(DbfFieldDesc(fieldName, fieldType, fieldLen, decCount))
                }
                pos += 32
            }

            if (fields.isEmpty()) {
                lastErrorMsg = "dBase (.dbf) file contains no valid field descriptors."
                return
            }

            val maxPhysRecords = ((totalFileSize - headerLen.toLong()).coerceAtLeast(0L) / recordLen.toLong())
            val physRecords = minOf(declaredRecords, maxPhysRecords).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()

            var activeIndices: IntArray? = null
            var logicalRows = physRecords
            if (physRecords in 1..500_000 && physRecords.toLong() * recordLen.toLong() <= 64L * 1024L * 1024L) {
                /* Stream deletion marker bytes in 64 KB chunks without materializing row strings */
                val chunkBuf = ByteBuffer.allocateDirect(65536)
                val chunkArr = ByteArray(65536)
                var hasDeleted = false
                var keptCount = 0
                var tempKept: IntArray? = null
                var byteCursor = headerLen.toLong()
                var chunkStartOff = -1L
                var chunkValidLen = 0
                for (r in 0 until physRecords) {
                    if (byteCursor < chunkStartOff || byteCursor >= chunkStartOff + chunkValidLen) {
                        chunkBuf.clear()
                        val rGot = source.readAt(byteCursor, chunkBuf)
                        if (rGot <= 0) break
                        chunkBuf.flip()
                        chunkBuf.get(chunkArr, 0, rGot)
                        chunkStartOff = byteCursor
                        chunkValidLen = rGot
                    }
                    val delFlag = chunkArr[(byteCursor - chunkStartOff).toInt()].toInt() and 0xFF
                    if (delFlag == 0x2A) {
                        if (!hasDeleted) {
                            hasDeleted = true
                            val alloc = IntArray(physRecords)
                            for (prev in 0 until r) alloc[prev] = prev
                            keptCount = r
                            tempKept = alloc
                        }
                    } else if (hasDeleted) {
                        tempKept!![keptCount++] = r
                    } else {
                        keptCount++
                    }
                    byteCursor += recordLen
                }
                if (hasDeleted && tempKept != null) {
                    activeIndices = tempKept.copyOf(keptCount)
                    logicalRows = keptCount
                } else {
                    logicalRows = keptCount
                }
            }

            val lazyRows = DbfWindowedRowList(
                source = source,
                headerLen = headerLen.toLong(),
                recordLen = recordLen,
                fields = fields,
                charset = charset,
                activePhysIndices = activeIndices,
                totalLogicalRows = logicalRows,
                decoder = ::decodeDbfField
            )

            tables.add(
                InMemoryTable(
                    name = "DBF Table (${lazyRows.size} rows)",
                    columnNames = fields.map { "${it.name} (${it.type})" },
                    rows = lazyRows
                )
            )
        } catch (e: Exception) {
            lastErrorMsg = "dBase (.dbf) read error: ${e.localizedMessage}"
        }
    }

    private fun decodeDbfField(
        bytes: ByteArray,
        bb: ByteBuffer,
        offset: Int,
        fld: DbfFieldDesc,
        charset: Charset
    ): String {
        return when (fld.type.uppercaseChar()) {
            'I' -> if (fld.length == 4 && offset + 4 <= bytes.size) bb.getInt(offset).toString() else ""
            'B' -> if (fld.length == 8 && offset + 8 <= bytes.size) bb.getDouble(offset).toString() else ""
            'Y' -> if (fld.length == 8 && offset + 8 <= bytes.size) String.format(Locale.US, "%.4f", bb.getLong(offset) / 10000.0) else ""
            'D' -> {
                val raw = String(bytes, offset, fld.length, StandardCharsets.US_ASCII).trim()
                if (raw.length == 8 && raw.all { it.isDigit() }) {
                    "${raw.substring(0, 4)}-${raw.substring(4, 6)}-${raw.substring(6, 8)}"
                } else raw
            }
            'L' -> {
                val ch = (bytes[offset].toInt() and 0xFF).toChar().uppercaseChar()
                when (ch) {
                    'T', 'Y', '1' -> "TRUE"
                    'F', 'N', '0' -> "FALSE"
                    else -> ""
                }
            }
            else -> String(bytes, offset, fld.length, charset).replace('\u0000', ' ').trim()
        }
    }
}

/*
 * Read-only tabular inspector for Apache Parquet (PAR1), JSON Lines (.jsonl / .ndjson),
 * MongoDB Binary JSON (.bson), DuckDB (DUCK) & Realm (T-DB).
 */
class ColumnarAndNoSqlDatabaseSession(
    pfd: ParcelFileDescriptor,
    private val formatHint: String
) : BaseInMemoryTableDatabaseSession(pfd) {

    init {
        parseContainer()
    }

    private fun parseContainer() {
        try {
            val fileSize = source.size
            if (fileSize <= 0L) {
                lastErrorMsg = "Database file (${formatHint.uppercase(Locale.ROOT)}) is empty (0 bytes)."
                return
            }
            val probeLen = minOf(fileSize, 4096L).toInt()
            val buf = ByteBuffer.allocateDirect(probeLen)
            val got = source.readAt(0L, buf)
            if (got <= 0) {
                lastErrorMsg = "Unable to read database file."
                return
            }
            buf.flip()
            val probeBytes = ByteArray(got)
            buf.get(probeBytes)

            val headMagic = if (got >= 4) String(probeBytes, 0, 4, StandardCharsets.US_ASCII) else ""
            if (headMagic == "PARE") {
                lastErrorMsg = "UNSUPPORTED_ENCRYPTION: Password decryption for encrypted Apache Parquet files is not supported in this version."
                return
            }
            val isParquet = headMagic == "PAR1" || formatHint == "parquet"
            val isDuckDb = DuckDbReader.isDuckDbHeader(probeBytes) || formatHint == "duckdb"
            val isRealm = RealmReader.isRealmHeader(probeBytes) || formatHint == "realm"
            val isBson = formatHint == "bson" || (!isParquet && !isDuckDb && !isRealm && isLikelyBsonProbe(probeBytes, fileSize))

            when {
                isParquet -> parseParquetFile(probeBytes, fileSize)
                isBson -> parseBsonDocumentsStreaming(fileSize)
                isDuckDb -> parseDuckDb(probeBytes)
                isRealm -> parseRealm(probeBytes)
                else -> parseJsonLinesStreaming(fileSize)
            }
        } catch (uoe: UnsupportedOperationException) {
            val msg = uoe.message.orEmpty()
            lastErrorMsg = if (msg.contains("encrypted", ignoreCase = true)) {
                "UNSUPPORTED_ENCRYPTION: Password decryption for encrypted ${formatHint.uppercase(Locale.ROOT)} files is not supported in this version."
            } else {
                "Database parse error (${formatHint.uppercase(Locale.ROOT)}): $msg"
            }
        } catch (e: Exception) {
            lastErrorMsg = "Database parse error (${formatHint.uppercase(Locale.ROOT)}): ${e.localizedMessage ?: e.message}"
        }
    }

    private fun isLikelyBsonProbe(probeBytes: ByteArray, totalFileSize: Long): Boolean {
        if (probeBytes.size < 5) return false
        val firstTrimmed = probeBytes.firstOrNull { it != ' '.code.toByte() && it != '\n'.code.toByte() && it != '\r'.code.toByte() }
        if (firstTrimmed == '{'.code.toByte() || firstTrimmed == '['.code.toByte()) return false
        val bb = ByteBuffer.wrap(probeBytes).order(ByteOrder.LITTLE_ENDIAN)
        val docLen = bb.getInt(0)
        if (docLen < 5 || docLen > 16 * 1024 * 1024 || docLen.toLong() > totalFileSize) return false
        if (docLen <= probeBytes.size) {
            return probeBytes[docLen - 1].toInt() == 0
        }
        val endByte = ByteBuffer.allocateDirect(1)
        return source.readAt(docLen.toLong() - 1L, endByte) == 1 && endByte.get(0).toInt() == 0
    }

    private fun openStreamingSourceInputStream(totalSize: Long): java.io.InputStream {
        return object : java.io.InputStream() {
            private var offset = 0L
            private val oneByte = ByteArray(1)
            private val direct = ByteBuffer.allocateDirect(64 * 1024)

            override fun read(): Int {
                val r = read(oneByte, 0, 1)
                return if (r == 1) (oneByte[0].toInt() and 0xFF) else -1
            }

            override fun read(b: ByteArray, off: Int, len: Int): Int {
                if (len == 0) return 0
                if (offset >= totalSize) return -1
                val chunk = minOf(len.toLong(), totalSize - offset, direct.capacity().toLong()).toInt()
                direct.clear()
                direct.limit(chunk)
                val got = source.readAt(offset, direct)
                if (got <= 0) return -1
                direct.flip()
                direct.get(b, off, got)
                offset += got
                return got
            }
        }
    }

    private class GrowableLongArray(initialCapacity: Int = 256) {
        private var data = LongArray(initialCapacity)
        var size: Int = 0
            private set

        fun add(value: Long) {
            if (size == data.size) {
                data = data.copyOf(data.size * 2)
            }
            data[size++] = value
        }

        fun toArray(): LongArray = data.copyOf(size)
    }

    private class GrowableIntArray(initialCapacity: Int = 256) {
        private var data = IntArray(initialCapacity)
        var size: Int = 0
            private set

        fun add(value: Int) {
            if (size == data.size) {
                data = data.copyOf(data.size * 2)
            }
            data[size++] = value
        }

        fun toArray(): IntArray = data.copyOf(size)
    }

    private class JsonLinesWindowedRowList(
        private val source: ZeroCacheReadableSource,
        private val lineOffsets: LongArray,
        private val lineLengths: IntArray,
        private val colList: List<String>
    ) : AbstractList<List<String>>() {
        companion object {
            private const val BLOCK_ROWS = 128
            private const val MAX_LINE_BYTES = 4 * 1024 * 1024
        }

        override val size: Int = lineOffsets.size

        private val blockCache = object : LinkedHashMap<Int, List<List<String>>>(16, 0.75f, true) {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Int, List<List<String>>>?): Boolean = size > 16
        }

        override fun get(index: Int): List<String> {
            if (index !in 0 until size) throw IndexOutOfBoundsException("JSONL row $index out of 0 until $size")
            val blockId = index / BLOCK_ROWS
            val block = synchronized(blockCache) { blockCache[blockId] } ?: loadBlock(blockId).also {
                synchronized(blockCache) { blockCache[blockId] = it }
            }
            val inBlock = index - blockId * BLOCK_ROWS
            return block.getOrElse(inBlock) { List(colList.size) { "" } }
        }

        private fun loadBlock(blockId: Int): List<List<String>> {
            val startRow = blockId * BLOCK_ROWS
            val count = minOf(BLOCK_ROWS, size - startRow)
            if (count <= 0) return emptyList()
            val out = ArrayList<List<String>>(count)
            val firstOff = lineOffsets[startRow]
            val lastEnd = lineOffsets[startRow + count - 1] + lineLengths[startRow + count - 1].toLong()
            val spanBytes = (lastEnd - firstOff).coerceAtLeast(0L)

            if (spanBytes in 1L..(4L * 1024L * 1024L)) {
                val direct = ByteBuffer.allocateDirect(spanBytes.toInt())
                val got = try { source.readAt(firstOff, direct) } catch (_: Throwable) { 0 }
                if (got > 0) {
                    direct.flip()
                    val chunk = ByteArray(got)
                    direct.get(chunk)
                    for (i in 0 until count) {
                        val rel = (lineOffsets[startRow + i] - firstOff).toInt()
                        val len = lineLengths[startRow + i].coerceAtMost(MAX_LINE_BYTES)
                        if (rel >= 0 && len > 0 && rel + len <= chunk.size) {
                            out.add(decodeJsonLine(String(chunk, rel, len, StandardCharsets.UTF_8)))
                        } else {
                            out.add(List(colList.size) { "" })
                        }
                    }
                    return out
                }
            }

            for (i in 0 until count) {
                val len = lineLengths[startRow + i].coerceIn(0, MAX_LINE_BYTES)
                if (len <= 0) {
                    out.add(List(colList.size) { "" })
                    continue
                }
                val direct = ByteBuffer.allocateDirect(len)
                val got = try { source.readAt(lineOffsets[startRow + i], direct) } catch (_: Throwable) { 0 }
                if (got <= 0) {
                    out.add(List(colList.size) { "" })
                } else {
                    direct.flip()
                    val raw = ByteArray(got)
                    direct.get(raw)
                    out.add(decodeJsonLine(String(raw, StandardCharsets.UTF_8)))
                }
            }
            return out
        }

        private fun decodeJsonLine(rawLine: String): List<String> {
            val trimmed = rawLine.trim()
            if (trimmed.isEmpty()) return List(colList.size) { "" }
            return try {
                if (trimmed.startsWith("{")) {
                    val obj = JSONObject(trimmed)
                    colList.map { col ->
                        val v = obj.opt(col)
                        when {
                            v == null -> ""
                            v === JSONObject.NULL -> "NULL"
                            else -> v.toString()
                        }
                    }
                } else {
                    List(colList.size) { idx -> if (idx == 0 && colList[0] == "_raw") trimmed else "" }
                }
            } catch (_: Throwable) {
                List(colList.size) { "" }
            }
        }
    }

    private fun parseJsonLinesStreaming(totalFileSize: Long) {
        val maxWindowedRows = 2_000_000
        val maxSchemaSampleRows = 2_048
        val maxColumns = 512
        val columnsSet = LinkedHashSet<String>()
        val offsets = GrowableLongArray(1024)
        val lengths = GrowableIntArray(1024)

        val bufSize = 64 * 1024
        val direct = ByteBuffer.allocateDirect(bufSize)
        val chunk = ByteArray(bufSize)
        var filePos = 0L
        var lineStart = 0L
        var lineByteLen = 0
        var hasNonWsOnLine = false
        var firstNonWsByte = -1

        fun acceptLine(startOff: Long, byteLen: Int) {
            if (byteLen <= 0 || offsets.size >= maxWindowedRows) return
            if (offsets.size < maxSchemaSampleRows && byteLen <= 4 * 1024 * 1024) {
                val sampleBuf = ByteBuffer.allocateDirect(byteLen)
                val got = try { source.readAt(startOff, sampleBuf) } catch (_: Throwable) { 0 }
                if (got > 0) {
                    sampleBuf.flip()
                    val raw = ByteArray(got)
                    sampleBuf.get(raw)
                    val trimmed = String(raw, StandardCharsets.UTF_8).trim()
                    if (trimmed.startsWith("{")) {
                        try {
                            val obj = JSONObject(trimmed)
                            val keys = obj.keys()
                            while (keys.hasNext() && columnsSet.size < maxColumns) {
                                columnsSet.add(keys.next())
                            }
                            offsets.add(startOff)
                            lengths.add(byteLen)
                        } catch (_: Throwable) {}
                        return
                    }
                }
            }
            offsets.add(startOff)
            lengths.add(byteLen)
        }

        while (filePos < totalFileSize && offsets.size < maxWindowedRows) {
            direct.clear()
            val toRead = minOf(bufSize.toLong(), totalFileSize - filePos).toInt()
            direct.limit(toRead)
            val got = try { source.readAt(filePos, direct) } catch (_: Throwable) { -1 }
            if (got <= 0) break
            direct.flip()
            direct.get(chunk, 0, got)
            for (i in 0 until got) {
                val b = chunk[i].toInt() and 0xFF
                if (firstNonWsByte < 0 && b != ' '.code && b != '\t'.code && b != '\r'.code && b != '\n'.code) {
                    firstNonWsByte = b
                }
                if (b == '\n'.code) {
                    if (hasNonWsOnLine) {
                        acceptLine(lineStart, lineByteLen)
                        if (offsets.size >= maxWindowedRows) break
                    }
                    lineStart = filePos + i + 1L
                    lineByteLen = 0
                    hasNonWsOnLine = false
                } else {
                    if (b != ' '.code && b != '\t'.code && b != '\r'.code) {
                        hasNonWsOnLine = true
                    }
                    if (lineByteLen < Int.MAX_VALUE - 1) {
                        lineByteLen++
                    }
                }
            }
            filePos += got
        }
        if (hasNonWsOnLine && offsets.size < maxWindowedRows) {
            acceptLine(lineStart, lineByteLen)
        }

        /* Fallback when a .jsonl/.ndjson file actually holds a single top-level JSON array "[{...}, ...]" */
        if (columnsSet.isEmpty() && firstNonWsByte == '['.code && totalFileSize <= 16L * 1024L * 1024L) {
            val arrayRecords = ArrayList<LinkedHashMap<String, String>>()
            BufferedReader(InputStreamReader(openStreamingSourceInputStream(totalFileSize), StandardCharsets.UTF_8), 64 * 1024).use { reader ->
                val text = reader.readText()
                try {
                    val arr = JSONArray(text.trim())
                    for (i in 0 until minOf(arr.length(), 100_000)) {
                        val elem = arr.optJSONObject(i) ?: continue
                        val rowMap = LinkedHashMap<String, String>()
                        val keys = elem.keys()
                        while (keys.hasNext()) {
                            val k = keys.next()
                            if (columnsSet.size < maxColumns || k in columnsSet) {
                                columnsSet.add(k)
                                val v = elem.opt(k)
                                rowMap[k] = if (v == null || v === JSONObject.NULL) "NULL" else v.toString()
                            }
                        }
                        if (rowMap.isNotEmpty()) arrayRecords.add(rowMap)
                    }
                } catch (_: Throwable) {}
            }
            if (columnsSet.isNotEmpty() && arrayRecords.isNotEmpty()) {
                val colList = columnsSet.toList()
                val rows = arrayRecords.map { rec -> colList.map { col -> rec[col] ?: "" } }
                tables.add(InMemoryTable("JSONL Records (${rows.size})", colList, rows))
                return
            }
        }

        if (columnsSet.isEmpty() || offsets.size == 0) {
            lastErrorMsg = "JSONL/NDJSON file contains no valid JSON object records."
            return
        }

        val colList = columnsSet.toList()
        val windowedRows = JsonLinesWindowedRowList(
            source = source,
            lineOffsets = offsets.toArray(),
            lineLengths = lengths.toArray(),
            colList = colList
        )
        tables.add(InMemoryTable("JSONL Records (${windowedRows.size})", colList, windowedRows))
    }

    private class BsonWindowedRowList(
        private val source: ZeroCacheReadableSource,
        private val docOffsets: LongArray,
        private val docLengths: IntArray,
        private val colList: List<String>
    ) : AbstractList<List<String>>() {
        companion object {
            private const val BLOCK_ROWS = 128

            fun decodeBsonDocumentFields(
                bytes: ByteArray,
                bb: ByteBuffer,
                baseOffset: Int,
                docLen: Int,
                isoFmt: SimpleDateFormat,
                columnsOut: LinkedHashSet<String>?,
                maxColumns: Int = 512
            ): Map<String, String> {
                val rowMap = LinkedHashMap<String, String>()
                var pos = baseOffset + 4
                val docEnd = baseOffset + docLen - 1
                if (docEnd >= bytes.size || bytes[docEnd].toInt() != 0) return rowMap

                while (pos < docEnd) {
                    val elemType = bytes[pos++].toInt() and 0xFF
                    if (elemType == 0) break
                    val nameStart = pos
                    while (pos < docEnd && bytes[pos].toInt() != 0) pos++
                    if (pos >= docEnd) break
                    val keyName = String(bytes, nameStart, pos - nameStart, StandardCharsets.UTF_8)
                    pos++

                    val valueStr: String = when (elemType) {
                        0x01 -> {
                            if (pos + 8 > docEnd) break
                            val d = bb.getDouble(pos)
                            pos += 8
                            d.toString()
                        }
                        0x02, 0x0D, 0x0E -> {
                            if (docEnd - pos < 4) break
                            val sLen = bb.getInt(pos)
                            pos += 4
                            if (sLen < 1 || sLen > docEnd - pos) break
                            val s = String(bytes, pos, sLen - 1, StandardCharsets.UTF_8)
                            pos += sLen
                            s
                        }
                        0x03, 0x04 -> {
                            if (docEnd - pos < 4) break
                            val subLen = bb.getInt(pos)
                            if (subLen < 5 || subLen > docEnd - pos) break
                            pos += subLen
                            if (elemType == 0x03) "{Object}" else "[Array]"
                        }
                        0x05 -> {
                            if (docEnd - pos < 5) break
                            val bLen = bb.getInt(pos)
                            if (bLen < 0 || bLen > docEnd - pos - 5) break
                            pos += 5 + bLen
                            "[BLOB $bLen B]"
                        }
                        0x06 -> "undefined"
                        0x07 -> {
                            if (pos + 12 > docEnd) break
                            val hexSb = StringBuilder(24)
                            for (k in 0 until 12) {
                                hexSb.append(String.format(Locale.US, "%02x", bytes[pos + k].toInt() and 0xFF))
                            }
                            pos += 12
                            hexSb.toString()
                        }
                        0x08 -> {
                            if (pos + 1 > docEnd) break
                            val b = bytes[pos++].toInt() != 0
                            if (b) "true" else "false"
                        }
                        0x09 -> {
                            if (pos + 8 > docEnd) break
                            val ms = bb.getLong(pos)
                            pos += 8
                            isoFmt.format(Date(ms))
                        }
                        0x0A -> "NULL"
                        0x0B -> {
                            val patStart = pos
                            while (pos < docEnd && bytes[pos].toInt() != 0) pos++
                            if (pos >= docEnd) break
                            val pattern = String(bytes, patStart, pos - patStart, StandardCharsets.UTF_8)
                            pos++
                            val optStart = pos
                            while (pos < docEnd && bytes[pos].toInt() != 0) pos++
                            if (pos >= docEnd) break
                            val opts = String(bytes, optStart, pos - optStart, StandardCharsets.UTF_8)
                            pos++
                            "/$pattern/$opts"
                        }
                        0x0C -> {
                            if (docEnd - pos < 4) break
                            val sLen = bb.getInt(pos)
                            pos += 4
                            if (sLen < 1 || sLen > docEnd - pos - 12) break
                            val ns = String(bytes, pos, sLen - 1, StandardCharsets.UTF_8)
                            pos += sLen + 12
                            "DBPointer($ns)"
                        }
                        0x0F -> {
                            if (docEnd - pos < 4) break
                            val scopedLen = bb.getInt(pos)
                            if (scopedLen < 14 || scopedLen > docEnd - pos) break
                            val sLen = bb.getInt(pos + 4)
                            val codeStr = if (sLen >= 1 && sLen <= scopedLen - 8) {
                                String(bytes, pos + 8, sLen - 1, StandardCharsets.UTF_8)
                            } else "{Code}"
                            pos += scopedLen
                            codeStr
                        }
                        0x10 -> {
                            if (pos + 4 > docEnd) break
                            val v = bb.getInt(pos)
                            pos += 4
                            v.toString()
                        }
                        0x11 -> {
                            if (pos + 8 > docEnd) break
                            val inc = bb.getInt(pos).toLong() and 0xFFFFFFFFL
                            val sec = bb.getInt(pos + 4).toLong() and 0xFFFFFFFFL
                            pos += 8
                            "Timestamp($sec, $inc)"
                        }
                        0x12 -> {
                            if (pos + 8 > docEnd) break
                            val v = bb.getLong(pos)
                            pos += 8
                            v.toString()
                        }
                        0x13 -> {
                            if (pos + 16 > docEnd) break
                            val lo = bb.getLong(pos)
                            val hi = bb.getLong(pos + 8)
                            pos += 16
                            formatBsonDecimal128(lo, hi)
                        }
                        0xFF -> "MinKey"
                        0x7F -> "MaxKey"
                        else -> break
                    }

                    if (keyName.isNotEmpty()) {
                        if (columnsOut != null && columnsOut.size < maxColumns) {
                            columnsOut.add(keyName)
                        }
                        if (columnsOut == null) {
                            rowMap[keyName] = valueStr
                        }
                    }
                }
                return rowMap
            }

            private fun formatBsonDecimal128(lo: Long, hi: Long): String {
                val sign = (hi ushr 63) != 0L
                val comb = ((hi ushr 58) and 0x1FL).toInt()
                if (comb == 0x1F) return "NaN"
                if (comb == 0x1E) return if (sign) "-Infinity" else "Infinity"
                val isTwoBit = (comb and 0x18) == 0x18
                if (isTwoBit) {
                    return if (sign) "-0" else "0"
                }
                val expBiased = ((hi ushr 49) and 0x3FFFL).toInt()
                val exp = expBiased - 6176
                val sigHi = hi and 0x0001FFFFFFFFFFFFL
                val sig = (java.math.BigInteger.valueOf(sigHi).shiftLeft(64))
                    .or(java.math.BigInteger.valueOf(lo).and(java.math.BigInteger("FFFFFFFFFFFFFFFF", 16)))
                val bd = java.math.BigDecimal(if (sign) sig.negate() else sig, -exp)
                return bd.stripTrailingZeros().toPlainString()
            }
        }

        override val size: Int = docOffsets.size

        private val blockCache = object : LinkedHashMap<Int, List<List<String>>>(16, 0.75f, true) {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Int, List<List<String>>>?): Boolean = size > 16
        }

        override fun get(index: Int): List<String> {
            if (index !in 0 until size) throw IndexOutOfBoundsException("BSON row $index out of 0 until $size")
            val blockId = index / BLOCK_ROWS
            val block = synchronized(blockCache) { blockCache[blockId] } ?: loadBlock(blockId).also {
                synchronized(blockCache) { blockCache[blockId] = it }
            }
            val inBlock = index - blockId * BLOCK_ROWS
            return block.getOrElse(inBlock) { List(colList.size) { "" } }
        }

        private fun loadBlock(blockId: Int): List<List<String>> {
            val startRow = blockId * BLOCK_ROWS
            val count = minOf(BLOCK_ROWS, size - startRow)
            if (count <= 0) return emptyList()
            val isoFmt = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).apply {
                timeZone = TimeZone.getTimeZone("UTC")
            }
            val out = ArrayList<List<String>>(count)
            val firstOff = docOffsets[startRow]
            val lastEnd = docOffsets[startRow + count - 1] + docLengths[startRow + count - 1].toLong()
            val spanBytes = (lastEnd - firstOff).coerceAtLeast(0L)

            if (spanBytes in 5L..(4L * 1024L * 1024L)) {
                val direct = ByteBuffer.allocateDirect(spanBytes.toInt())
                val got = try { source.readAt(firstOff, direct) } catch (_: Throwable) { 0 }
                if (got > 0) {
                    direct.flip()
                    val chunk = ByteArray(got)
                    direct.get(chunk)
                    val bb = ByteBuffer.wrap(chunk).order(ByteOrder.LITTLE_ENDIAN)
                    for (i in 0 until count) {
                        val rel = (docOffsets[startRow + i] - firstOff).toInt()
                        val len = docLengths[startRow + i]
                        if (rel >= 0 && len >= 5 && rel + len <= chunk.size) {
                            val rowMap = decodeBsonDocumentFields(chunk, bb, rel, len, isoFmt, columnsOut = null)
                            out.add(colList.map { c -> rowMap[c] ?: "" })
                        } else {
                            out.add(List(colList.size) { "" })
                        }
                    }
                    return out
                }
            }

            for (i in 0 until count) {
                val len = docLengths[startRow + i]
                if (len < 5 || len > 16 * 1024 * 1024) {
                    out.add(List(colList.size) { "" })
                    continue
                }
                val direct = ByteBuffer.allocateDirect(len)
                val got = try { source.readAt(docOffsets[startRow + i], direct) } catch (_: Throwable) { 0 }
                if (got < len) {
                    out.add(List(colList.size) { "" })
                } else {
                    direct.flip()
                    val bytes = ByteArray(len)
                    direct.get(bytes)
                    val bb = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
                    val rowMap = decodeBsonDocumentFields(bytes, bb, 0, len, isoFmt, columnsOut = null)
                    out.add(colList.map { c -> rowMap[c] ?: "" })
                }
            }
            return out
        }
    }

    private fun parseBsonDocumentsStreaming(totalFileSize: Long) {
        val maxWindowedDocs = 2_000_000
        val maxSchemaSampleDocs = 2_048
        val columnsSet = LinkedHashSet<String>()
        val offsets = GrowableLongArray(1024)
        val lengths = GrowableIntArray(1024)
        val isoFmt = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).apply {
            timeZone = TimeZone.getTimeZone("UTC")
        }
        val lenBuf = ByteBuffer.allocateDirect(4).order(ByteOrder.LITTLE_ENDIAN)
        var scratchDirect: ByteBuffer? = null
        var scratchBytes: ByteArray? = null

        var docOffset = 0L
        while (docOffset + 5L <= totalFileSize && offsets.size < maxWindowedDocs) {
            lenBuf.clear()
            if (source.readAt(docOffset, lenBuf) < 4) break
            lenBuf.flip()
            val docLen = lenBuf.getInt(0)
            if (docLen < 5 || docLen > 16 * 1024 * 1024 || docOffset + docLen.toLong() > totalFileSize) break

            if (offsets.size < maxSchemaSampleDocs) {
                val dBuf = if (scratchDirect != null && scratchDirect.capacity() >= docLen) {
                    scratchDirect.clear()
                    scratchDirect.limit(docLen)
                    scratchDirect
                } else {
                    ByteBuffer.allocateDirect(maxOf(docLen, 64 * 1024)).also {
                        scratchDirect = it
                        it.limit(docLen)
                    }
                }
                val got = source.readAt(docOffset, dBuf)
                if (got < docLen) break
                dBuf.flip()
                val arr = if (scratchBytes != null && scratchBytes.size >= docLen) {
                    scratchBytes
                } else {
                    ByteArray(maxOf(docLen, 64 * 1024)).also { scratchBytes = it }
                }
                dBuf.get(arr, 0, docLen)
                if (arr[docLen - 1].toInt() != 0) break
                val bb = ByteBuffer.wrap(arr, 0, docLen).order(ByteOrder.LITTLE_ENDIAN)
                BsonWindowedRowList.decodeBsonDocumentFields(arr, bb, 0, docLen, isoFmt, columnsOut = columnsSet)
            }
            offsets.add(docOffset)
            lengths.add(docLen)
            docOffset += docLen.toLong()
        }

        if (columnsSet.isEmpty() || offsets.size == 0) {
            lastErrorMsg = "BSON file is empty or contains no valid BSON documents."
            return
        }

        val colList = columnsSet.toList()
        val windowedRows = BsonWindowedRowList(
            source = source,
            docOffsets = offsets.toArray(),
            docLengths = lengths.toArray(),
            colList = colList
        )
        tables.add(InMemoryTable("BSON Collection (${windowedRows.size})", colList, windowedRows))
    }

    private class ParquetRowList(private val reader: ParquetReader) : AbstractList<List<String>>() {
        override val size: Int = reader.numRows.coerceIn(0L, Int.MAX_VALUE.toLong()).toInt()
        override fun get(index: Int): List<String> {
            if (index < 0 || index >= size) throw IndexOutOfBoundsException("Row $index")
            return try {
                reader.row(index.toLong())
            } catch (e: Exception) {
                reader.leaves.map { "⚠ ${e.message ?: "decode error"}" }
            }
        }
    }

    private fun parseParquetFile(@Suppress("UNUSED_PARAMETER") headBytes: ByteArray, totalFileSize: Long) {
        val reader = ParquetReader(ParquetByteSource { offset, length ->
            if (length < 0 || offset < 0 || offset + length > totalFileSize) throw CorruptedDataException("Read beyond end of Parquet file")
            val buf = ByteBuffer.allocateDirect(length)
            var done = 0
            while (done < length) {
                val r = source.readAt(offset + done, buf)
                if (r <= 0) break
                done += r
            }
            if (done != length) throw CorruptedDataException("Unexpected end of Parquet file")
            buf.flip()
            ByteArray(length).also { buf.get(it) }
        }, totalFileSize)
        parquetReader = reader
        val columnNames = reader.leaves.map { it.displayName }
        tables.add(InMemoryTable("Parquet Data (${reader.numRows} rows)", columnNames, ParquetRowList(reader)))
        val schemaRows = reader.leaves.mapIndexed { idx, leaf ->
            listOf((idx + 1).toString(), leaf.path.joinToString("."), reader.physicalTypeName(leaf), "def ${leaf.maxDefinition} / rep ${leaf.maxRepetition}")
        }
        tables.add(
            InMemoryTable(
                name = "Parquet Schema (${columnNames.size} cols, ${reader.rowGroups.size} row groups)",
                columnNames = listOf("#", "Column", "Type", "Levels"),
                rows = schemaRows
            )
        )
    }

    private var parquetReader: ParquetReader? = null

    override fun getPageText(pageIndex: Int): String {
        if (parquetReader == null) return super.getPageText(pageIndex)
        val cleanIdx = pageIndex and LIGHT_THEME_PAGE_FLAG.inv()
        val targetIdx = if (cleanIdx in tables.indices) cleanIdx else getActiveSheetIndex()
        val tbl = tables.getOrNull(targetIdx) ?: return ""
        val sb = StringBuilder(tbl.columnNames.joinToString("\t"))
        val cap = minOf(tbl.rows.size, MAX_DB_PAGE_TEXT_ROWS)
        for (i in 0 until cap) {
            if (sb.length >= MAX_DB_PAGE_TEXT_CHARS) break
            sb.append('\n').append(tbl.rows[i].joinToString("\t"))
        }
        return sb.toString()
    }

    private fun parseDuckDb(bytes: ByteArray) {
        if (DuckDbReader.isEncrypted(bytes)) {
            lastErrorMsg = "UNSUPPORTED_ENCRYPTION: Password decryption for encrypted DuckDB databases is not supported in this version."
            return
        }
        val parsed = DuckDbReader.parse(source)
        if (parsed == null || parsed.tables.isEmpty()) {
            lastErrorMsg = "DuckDB database header or catalog is invalid."
            return
        }
        for (t in parsed.tables) {
            tables.add(InMemoryTable(t.name, t.columns, t.rows))
        }
    }

    private fun parseRealm(probeBytes: ByteArray) {
        val parsed = RealmReader.parse(source)
        if (parsed == null || parsed.tables.isEmpty()) {
            lastErrorMsg = if (source.size >= 4096L && !RealmReader.isRealmHeader(probeBytes)) {
                "UNSUPPORTED_ENCRYPTION: Password decryption for encrypted Realm databases is not supported in this version."
            } else {
                "Realm database header or group structure is invalid."
            }
            return
        }
        for (t in parsed.tables) {
            tables.add(InMemoryTable(t.name, t.columns, t.rows))
        }
    }
}

/*
 * Unavailable fallback session when the GPL-isolated Microsoft Access (`.mdb` / `.accdb`) engine is not bundled.
 */
private class UnavailableGplDatabaseSession(
    pfd: ParcelFileDescriptor,
    formatName: String
) : BaseInMemoryTableDatabaseSession(pfd) {
    init {
        lastErrorMsg = "$formatName engine is not included in this build."
    }

    override fun getPageText(pageIndex: Int): String = ""
}

object SqliteFieldType {
    const val NULL = 0
    const val INTEGER = 1
    const val FLOAT = 2
    const val STRING = 3
    const val BLOB = 4
}

interface SqliteCursor : AutoCloseable {
    fun moveToNext(): Boolean
    fun moveToFirst(): Boolean
    val columnCount: Int
    val columnNames: Array<String>
    fun getColumnIndex(name: String): Int
    fun getType(colIdx: Int): Int
    fun getString(colIdx: Int): String?
    fun getLong(colIdx: Int): Long
    fun getDouble(colIdx: Int): Double
    fun getBlob(colIdx: Int): ByteArray?
}

interface SqliteDbConnection : AutoCloseable {
    fun execSQL(sql: String)
    fun query(sql: String, args: Array<String>? = null): SqliteCursor
    fun queryCancellable(
        sql: String,
        args: Array<String>? = null,
        cancellationSignal: android.os.CancellationSignal? = null
    ): SqliteCursor = query(sql, args)
}

class AndroidSqliteCursor(private val cursor: Cursor) : SqliteCursor {
    override fun moveToNext(): Boolean = cursor.moveToNext()
    override fun moveToFirst(): Boolean = cursor.moveToFirst()
    override val columnCount: Int get() = cursor.columnCount
    override val columnNames: Array<String> get() = cursor.columnNames ?: emptyArray()
    override fun getColumnIndex(name: String): Int = cursor.getColumnIndex(name)
    override fun getType(colIdx: Int): Int = cursor.getType(colIdx)
    override fun getString(colIdx: Int): String? = cursor.getString(colIdx)
    override fun getLong(colIdx: Int): Long = cursor.getLong(colIdx)
    override fun getDouble(colIdx: Int): Double = cursor.getDouble(colIdx)
    override fun getBlob(colIdx: Int): ByteArray? = cursor.getBlob(colIdx)
    override fun close() {
        try { cursor.close() } catch (_: Exception) {}
    }
}

class AndroidSqliteConnection(private val db: SQLiteDatabase) : SqliteDbConnection {
    override fun execSQL(sql: String) {
        db.execSQL(sql)
    }

    override fun query(sql: String, args: Array<String>?): SqliteCursor {
        val cursor = db.rawQuery(sql, args)
        return AndroidSqliteCursor(cursor)
    }

    override fun queryCancellable(
        sql: String,
        args: Array<String>?,
        cancellationSignal: android.os.CancellationSignal?
    ): SqliteCursor {
        val cursor = db.rawQuery(sql, args, cancellationSignal)
        return AndroidSqliteCursor(cursor)
    }

    override fun close() {
        try { db.close() } catch (_: Exception) {}
    }
}

enum class SqliteSessionStatus {
    LOADING_META,
    EMPTY_DB,
    READY,
    ERROR,
    CLOSED
}

internal data class TableMeta(
    val name: String,
    val isView: Boolean,
    val columns: List<String>,
    val rowCount: Long,
    val hasRowId: Boolean = false,
    val contiguousMinRowId: Long? = null
)

internal data class SessionStateSnapshot(
    val status: SqliteSessionStatus,
    val tableIndex: Int,
    val token: Long,
    val stateVersion: Long,
    val meta: TableMeta?,
    val errorMsg: String?,
    val connection: SqliteDbConnection?
)

class SqliteDatabaseSession(
    private val pfd: ParcelFileDescriptor? = null,
    private val cacheDir: File? = null,
    providedConnection: SqliteDbConnection? = null
) : DatabaseSessionLocal {

    @Suppress("PLATFORM_CLASS_MAPPED_TO_KOTLIN")
    private val stateLock = Object()
    @Volatile private var isClosed = false
    private var inFlightOperations = 0
    private var dbConn: SqliteDbConnection? = null
    private var activeTempFile: File? = null

    private val tables = mutableListOf<String>()
    @Volatile private var activeTableIdx = 0
    @Volatile private var activeTableMeta: TableMeta? = null
    @Volatile private var isLoadingMeta = false
    @Volatile private var activeTableToken = 0L
    @Volatile private var stateVersionCounter = 1L

    @Volatile var lastErrorMsg: String? = null
        private set

    @Volatile var onMetaLoadedListener: Runnable? = null

    private val metadataExecutor = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "sqlite-meta-loader").apply { isDaemon = true }
    }
    private val activeSignalsLock = Any()
    private val activeCancellationSignals = HashSet<android.os.CancellationSignal>()

    private fun cancelAllInFlightQueries() {
        val snapshot = synchronized(activeSignalsLock) {
            activeCancellationSignals.toList().also { activeCancellationSignals.clear() }
        }
        for (sig in snapshot) {
            try { sig.cancel() } catch (_: Throwable) {}
        }
    }

    private inline fun <T> withBoundedQuery(
        conn: SqliteDbConnection,
        sql: String,
        args: Array<String>? = null,
        timeoutMs: Long = VIEW_QUERY_TIMEOUT_MS,
        block: (SqliteCursor) -> T
    ): T {
        val signal = android.os.CancellationSignal()
        val alreadyClosed = synchronized(activeSignalsLock) {
            if (isClosed) true else { activeCancellationSignals.add(signal); false }
        }
        if (alreadyClosed) {
            try { signal.cancel() } catch (_: Throwable) {}
            throw IllegalStateException("Database connection is closed")
        }
        val watchdog = queryWatchdog.schedule(
            { try { signal.cancel() } catch (_: Throwable) {} },
            timeoutMs,
            java.util.concurrent.TimeUnit.MILLISECONDS
        )
        return try {
            conn.queryCancellable(sql, args, signal).use(block)
        } finally {
            watchdog.cancel(false)
            synchronized(activeSignalsLock) { activeCancellationSignals.remove(signal) }
        }
    }

    private val rowWindowLock = Any()
    private var cachedWindowToken: Long = -1L
    private var cachedWindowStart: Long = -1L
    private var cachedWindowRows: List<List<String>> = emptyList()
    /* WAL-consistent sparse _rowid_ milestone array (milestone[k] = _rowid_ at rank k * SQL_MILESTONE_STRIDE) */
    private var sqlMilestoneRowIds: LongArray = LongArray(0)
    private var sqlMilestoneCount: Int = 0
    private var sqlMilestoneExhausted: Boolean = false
    private var walHeaderDetected: Boolean = false
    private var providedWalPfd: ParcelFileDescriptor? = null
    private var walApplied: Boolean = false
    private var activeTempWalFile: File? = null

    override val isSchemaTrustedStatus: Boolean = false

    constructor(pfd: ParcelFileDescriptor, cacheDir: File?) : this(pfd, cacheDir, null)

    private fun resolveEffectiveCacheDir(): File? {
        if (cacheDir != null && (cacheDir.exists() || cacheDir.mkdirs())) return cacheDir
        val candidates = listOfNotNull(
            System.getProperty("fullfilestudio.cache.dir")?.let { File(it) },
            System.getProperty("java.io.tmpdir")?.let { File(it) }
        )
        return candidates.firstOrNull { dir ->
            try {
                if (!dir.exists()) dir.mkdirs()
                dir.exists() && dir.canWrite()
            } catch (_: Throwable) {
                false
            }
        }
    }

    private fun applySecurityPragmasAndReadTables(conn: SqliteDbConnection) {
        try {
            conn.execSQL("PRAGMA trusted_schema = OFF;")
            conn.execSQL("PRAGMA cell_size_check = ON;")
        } catch (_: Exception) {}

        tables.clear()
        conn.query(
            "SELECT name FROM sqlite_master WHERE type IN ('table', 'view') AND name NOT GLOB 'sqlite_*' AND name != 'android_metadata' ORDER BY type ASC, name ASC;"
        ).use { c ->
            while (c.moveToNext()) {
                val name = c.getString(0)
                if (!name.isNullOrEmpty()) {
                    tables.add(name)
                }
            }
        }
    }

    init {
        try {
            if (providedConnection != null) {
                try {
                    applySecurityPragmasAndReadTables(providedConnection)
                    dbConn = providedConnection
                } catch (e: Throwable) {
                    try { providedConnection.close() } catch (_: Throwable) {}
                    throw IllegalArgumentException("Failed to read SQLite schema: ${e.message}", e)
                }
            } else if (pfd != null) {
                val hdr24 = ByteArray(24)
                val hdrRead = try { android.system.Os.pread(pfd.fileDescriptor, hdr24, 0, hdr24.size, 0L) } catch (_: Throwable) { 0 }
                if (hdrRead >= 20 && ((hdr24[18].toInt() and 0xFF) == 2 || (hdr24[19].toInt() and 0xFF) == 2)) {
                    walHeaderDetected = true
                }
                var openedConn: SqliteDbConnection? = null
                var directOpenError: Throwable? = null

                try {
                    val fdPath = File("/proc/self/fd/${pfd.fd}")
                    if (fdPath.exists()) {
                        val params = OpenParams.Builder()
                            .setOpenFlags(SQLiteDatabase.OPEN_READONLY or SQLiteDatabase.NO_LOCALIZED_COLLATORS)
                            .build()
                        val rawDb = SQLiteDatabase.openDatabase(fdPath, params)
                        val candidate = AndroidSqliteConnection(rawDb)
                        try {
                            applySecurityPragmasAndReadTables(candidate)
                            openedConn = candidate
                        } catch (schemaErr: Throwable) {
                            candidate.close()
                            throw schemaErr
                        }
                    }
                } catch (e: Throwable) {
                    directOpenError = e
                }

                if (openedConn == null && android.os.Process.isIsolated()) {
                    try {
                        val size = android.system.Os.fstat(pfd.fileDescriptor).st_size
                        val reader = SqliteReader(SqlitePageSource { offset, dst, length ->
                            android.system.Os.pread(pfd.fileDescriptor, dst, 0, length, offset)
                        }, size)
                        val candidate = SqliteConnection(reader)
                        applySecurityPragmasAndReadTables(candidate)
                        openedConn = candidate
                    } catch (e: Throwable) {
                        if (directOpenError != null) e.addSuppressed(directOpenError)
                        directOpenError = e
                    }
                }

                if (openedConn == null) {
                    if (android.os.Process.isIsolated()) {
                        throw IllegalArgumentException(
                            "Failed to open SQLite database in isolated sandbox: ${directOpenError?.message ?: "Invalid SQLite file"}",
                            directOpenError
                        )
                    }
                    var tempFile: File? = null
                    try {
                        tempFile = me.hlebkukleuski.fullfilestudio.core.engine.ScratchFiles.createTempFile("sqlite_inspect_", ".db", resolveEffectiveCacheDir())
                        copyDescriptorViaPread(pfd.fileDescriptor, tempFile)

                        val params = OpenParams.Builder()
                            .setOpenFlags(SQLiteDatabase.OPEN_READONLY or SQLiteDatabase.NO_LOCALIZED_COLLATORS)
                            .build()
                        val rawDb = SQLiteDatabase.openDatabase(tempFile, params)
                        val candidate = AndroidSqliteConnection(rawDb)
                        try {
                            applySecurityPragmasAndReadTables(candidate)
                            openedConn = candidate
                            activeTempFile = tempFile
                        } catch (schemaErr: Throwable) {
                            candidate.close()
                            throw schemaErr
                        }
                    } catch (fallbackErr: Throwable) {
                        me.hlebkukleuski.fullfilestudio.core.engine.ScratchFiles.delete(tempFile)
                        if (directOpenError != null) {
                            fallbackErr.addSuppressed(directOpenError)
                        }
                        throw IllegalArgumentException("Failed to open SQLite database: ${fallbackErr.message}", fallbackErr)
                    }
                }

                dbConn = openedConn
            } else {
                throw IllegalArgumentException("Failed to open SQLite database: Neither connection nor PFD was provided.")
            }

            if (tables.isNotEmpty()) {
                scheduleTableMetaLoad(0)
            } else {
                synchronized(stateLock) {
                    isLoadingMeta = false
                    stateVersionCounter++
                    stateLock.notifyAll()
                }
            }
        } catch (t: Throwable) {
            val initError = if (t is IllegalArgumentException) t else IllegalArgumentException("Failed to open SQLite database: ${t.message}", t)
            synchronized(stateLock) {
                isClosed = true
                stateLock.notifyAll()
            }
            try { dbConn?.close() } catch (s: Throwable) { initError.addSuppressed(s) }
            dbConn = null
            me.hlebkukleuski.fullfilestudio.core.engine.ScratchFiles.delete(activeTempFile)
            activeTempFile = null
            try { pfd?.close() } catch (s: Throwable) { initError.addSuppressed(s) }
            try { metadataExecutor.shutdownNow() } catch (_: Throwable) {}
            throw initError
        }
    }

    private fun copyDescriptorViaPread(fd: FileDescriptor, destFile: File) {
        val source = ZeroCacheReadableSource(fd)
        val directBuf = ByteBuffer.allocateDirect(64 * 1024)
        val byteArr = ByteArray(64 * 1024)
        var offset = 0L
        FileOutputStream(destFile).use { fos ->
            while (true) {
                directBuf.clear()
                val read = try {
                    source.readAt(offset, directBuf)
                } catch (e: Exception) {
                    throw IllegalArgumentException("Error reading source descriptor at offset $offset: ${e.message}", e)
                }
                if (read <= 0) break
                directBuf.flip()
                directBuf.get(byteArr, 0, read)
                fos.write(byteArr, 0, read)
                offset += read
            }
            fos.flush()
        }
        if (offset == 0L) {
            throw IllegalArgumentException("SQLite source file is empty (0 bytes).")
        }
    }

    companion object {
        private const val CELL_CACHE_WINDOW_ROWS = 128
        private const val SQL_MILESTONE_STRIDE = 4096L
        private const val MAX_VIEW_COUNT_PROBE = 100_000
        private const val VIEW_QUERY_TIMEOUT_MS = 3_000L
        private const val SEARCH_TOTAL_TIMEOUT_MS = 10_000L
        private val queryWatchdog = java.util.concurrent.Executors.newSingleThreadScheduledExecutor { runnable ->
            Thread(runnable, "sqlite-query-watchdog").apply { isDaemon = true }
        }
        fun escapeIdentifier(name: String): String = "\"" + name.replace("\"", "\"\"") + "\""
    }

    override fun getLastError(): String? = synchronized(stateLock) { lastErrorMsg }

    override fun getStateVersion(): Long = synchronized(stateLock) { stateVersionCounter }

    private fun captureSnapshot(): SessionStateSnapshot = synchronized(stateLock) {
        val status = when {
            isClosed || dbConn == null -> SqliteSessionStatus.CLOSED
            lastErrorMsg != null -> SqliteSessionStatus.ERROR
            tables.isEmpty() -> SqliteSessionStatus.EMPTY_DB
            isLoadingMeta || activeTableMeta == null -> SqliteSessionStatus.LOADING_META
            else -> SqliteSessionStatus.READY
        }
        SessionStateSnapshot(
            status = status,
            tableIndex = activeTableIdx,
            token = activeTableToken,
            stateVersion = stateVersionCounter,
            meta = activeTableMeta,
            errorMsg = lastErrorMsg,
            connection = dbConn
        )
    }

    private inline fun <T> withActiveConnection(
        expectedToken: Long,
        expectedTableIdx: Int,
        block: (SqliteDbConnection) -> T
    ): T {
        val conn: SqliteDbConnection
        synchronized(stateLock) {
            if (isClosed || dbConn == null) {
                throw IllegalStateException("SQLite session is closed")
            }
            if (activeTableToken != expectedToken || activeTableIdx != expectedTableIdx) {
                throw StaleTableOperationException()
            }
            inFlightOperations++
            conn = dbConn!!
        }
        try {
            return block(conn)
        } finally {
            synchronized(stateLock) {
                inFlightOperations = (inFlightOperations - 1).coerceAtLeast(0)
                if (inFlightOperations == 0) {
                    stateLock.notifyAll()
                }
            }
        }
    }

    private class StaleTableOperationException : RuntimeException()

    private fun publishQueryErrorIfCurrent(expectedToken: Long, expectedTableIdx: Int, message: String): Boolean {
        val listenerToNotify: Runnable?
        val published = synchronized(stateLock) {
            if (!isClosed && activeTableToken == expectedToken && activeTableIdx == expectedTableIdx) {
                lastErrorMsg = message
                stateVersionCounter++
                stateLock.notifyAll()
                listenerToNotify = onMetaLoadedListener
                true
            } else {
                listenerToNotify = null
                false
            }
        }
        if (published) {
            listenerToNotify?.run()
        }
        return published
    }

    private fun appendSqlMilestoneLocked(rowid: Long) {
        if (sqlMilestoneCount == sqlMilestoneRowIds.size) {
            val nextCap = if (sqlMilestoneRowIds.isEmpty()) 64 else sqlMilestoneRowIds.size * 2
            sqlMilestoneRowIds = sqlMilestoneRowIds.copyOf(nextCap)
        }
        sqlMilestoneRowIds[sqlMilestoneCount++] = rowid
    }

    private fun resolveWalConsistentMilestone(
        conn: SqliteDbConnection,
        escapedTable: String,
        targetSlot: Int
    ): Pair<Long, Long>? {
        val startCount: Int
        val lastKnownRowId: Long
        synchronized(rowWindowLock) {
            if (sqlMilestoneCount == 0) return null
            if (targetSlot < sqlMilestoneCount) {
                return (targetSlot.toLong() * SQL_MILESTONE_STRIDE) to sqlMilestoneRowIds[targetSlot]
            }
            if (sqlMilestoneExhausted) {
                val last = sqlMilestoneCount - 1
                return (last.toLong() * SQL_MILESTONE_STRIDE) to sqlMilestoneRowIds[last]
            }
            startCount = sqlMilestoneCount
            lastKnownRowId = sqlMilestoneRowIds[startCount - 1]
        }

        /* Advance WAL-consistent key-only cursor via C-engine index hops (1 JNI row per 4,096 keys) */
        val newlyDiscovered = ArrayList<Long>()
        var needed = targetSlot - startCount + 1
        var curRowId = lastKnownRowId
        var hitEnd = false
        while (needed > 0) {
            var nextMilestone: Long? = null
            conn.query(
                "SELECT _rowid_ FROM $escapedTable WHERE _rowid_ > $curRowId ORDER BY _rowid_ ASC LIMIT 1 OFFSET ${SQL_MILESTONE_STRIDE - 1L};"
            ).use { kc ->
                if (kc.moveToFirst()) {
                    nextMilestone = kc.getLong(0)
                }
            }
            val found = nextMilestone
            if (found == null) {
                hitEnd = true
                break
            }
            newlyDiscovered.add(found)
            curRowId = found
            needed--
        }

        synchronized(rowWindowLock) {
            if (sqlMilestoneCount == startCount) {
                for (id in newlyDiscovered) {
                    appendSqlMilestoneLocked(id)
                }
                if (hitEnd) {
                    sqlMilestoneExhausted = true
                }
            }
            if (sqlMilestoneCount == 0) return null
            val chosen = minOf(targetSlot, sqlMilestoneCount - 1)
            return (chosen.toLong() * SQL_MILESTONE_STRIDE) to sqlMilestoneRowIds[chosen]
        }
    }

    private fun openRangeCursor(
        conn: SqliteDbConnection,
        meta: TableMeta,
        offsetRow: Long,
        limitCount: Int
    ): SqliteCursor {
        val escaped = escapeIdentifier(meta.name)
        val safeOffset = offsetRow.coerceAtLeast(0L)
        if (meta.contiguousMinRowId != null) {
            val targetRowId = meta.contiguousMinRowId + safeOffset
            return conn.query("SELECT * FROM $escaped WHERE _rowid_ >= $targetRowId LIMIT $limitCount;")
        }
        /* In isolated :render (SqliteConnection), LIMIT/OFFSET delegates to SqliteReader's sparse
         * LeafMilestoneIndex (O(P_leaf / 64) memory, <= 64 leaf-header hops per seek). */
        if (conn is SqliteConnection) {
            return conn.query("SELECT * FROM $escaped LIMIT $limitCount OFFSET $safeOffset;")
        }
        if (meta.hasRowId) {
            val targetSlot = (safeOffset / SQL_MILESTONE_STRIDE).toInt().coerceAtLeast(0)
            val milestone = resolveWalConsistentMilestone(conn, escaped, targetSlot)
            if (milestone != null) {
                val deltaOffset = (safeOffset - milestone.first).coerceAtLeast(0L)
                return if (deltaOffset == 0L) {
                    conn.query("SELECT * FROM $escaped WHERE _rowid_ >= ${milestone.second} ORDER BY _rowid_ ASC LIMIT $limitCount;")
                } else {
                    conn.query("SELECT * FROM $escaped WHERE _rowid_ >= ${milestone.second} ORDER BY _rowid_ ASC LIMIT $limitCount OFFSET $deltaOffset;")
                }
            }
        }
        if (meta.isView) {
            val signal = android.os.CancellationSignal()
            synchronized(activeSignalsLock) { if (!isClosed) activeCancellationSignals.add(signal) else signal.cancel() }
            val watchdog = queryWatchdog.schedule(
                { try { signal.cancel() } catch (_: Throwable) {} },
                VIEW_QUERY_TIMEOUT_MS,
                java.util.concurrent.TimeUnit.MILLISECONDS
            )
            val raw = try {
                conn.queryCancellable("SELECT * FROM $escaped LIMIT $limitCount OFFSET $safeOffset;", null, signal)
            } catch (t: Throwable) {
                watchdog.cancel(false)
                synchronized(activeSignalsLock) { activeCancellationSignals.remove(signal) }
                throw t
            }
            return object : SqliteCursor by raw {
                override fun close() {
                    watchdog.cancel(false)
                    synchronized(activeSignalsLock) { activeCancellationSignals.remove(signal) }
                    raw.close()
                }
            }
        }
        return conn.query("SELECT * FROM $escaped LIMIT $limitCount OFFSET $safeOffset;")
    }

    private fun scheduleTableMetaLoad(targetIndex: Int) {
        cancelAllInFlightQueries()
        val tokenToLoad: Long
        val listenerToNotify: Runnable?
        synchronized(rowWindowLock) {
            cachedWindowToken = -1L
            cachedWindowStart = -1L
            cachedWindowRows = emptyList()
            sqlMilestoneRowIds = LongArray(0)
            sqlMilestoneCount = 0
            sqlMilestoneExhausted = false
        }
        synchronized(stateLock) {
            if (isClosed || targetIndex !in tables.indices) return
            activeTableIdx = targetIndex
            activeTableMeta = null
            lastErrorMsg = null
            isLoadingMeta = true
            activeTableToken++
            stateVersionCounter++
            tokenToLoad = activeTableToken
            listenerToNotify = onMetaLoadedListener
            stateLock.notifyAll()
        }
        listenerToNotify?.run()
        try {
            metadataExecutor.execute {
                loadActiveTableMetaInBackground(targetIndex, tokenToLoad)
            }
        } catch (_: Throwable) {}
    }

    private fun loadActiveTableMetaInBackground(targetIndex: Int, token: Long) {
        val tableName = synchronized(stateLock) {
            if (isClosed || activeTableToken != token || activeTableIdx != targetIndex) {
                return
            }
            tables.getOrNull(targetIndex)
        } ?: return

        var isView = false
        var count = 0L
        var hasRowId = false
        var contiguousMinRowId: Long? = null
        val cols = mutableListOf<String>()
        var errorOccurred = false
        var errorText: String? = null

        try {
            withActiveConnection(token, targetIndex) { conn ->
                conn.query(
                    "SELECT type FROM sqlite_master WHERE name = ? AND type IN ('table', 'view');",
                    arrayOf(tableName)
                ).use { c ->
                    if (c.moveToFirst()) {
                        isView = (c.getString(0) == "view")
                    } else {
                        throw IllegalStateException("Object '$tableName' not found in sqlite_master")
                    }
                }

                try {
                    conn.query("PRAGMA table_info(${escapeIdentifier(tableName)});").use { c ->
                        val nameIdx = c.getColumnIndex("name")
                        while (c.moveToNext()) {
                            if (nameIdx >= 0) {
                                c.getString(nameIdx)?.let { cols.add(it) }
                            }
                        }
                    }
                } catch (_: Exception) {}

                if (cols.isEmpty()) {
                    if (isView) {
                        withBoundedQuery(conn, "SELECT * FROM ${escapeIdentifier(tableName)} LIMIT 1;") { c ->
                            cols.addAll(c.columnNames)
                        }
                    } else {
                        conn.query("SELECT * FROM ${escapeIdentifier(tableName)} LIMIT 1;").use { c ->
                            cols.addAll(c.columnNames)
                        }
                    }
                }

                if (cols.isEmpty()) {
                    throw IllegalStateException("Failed to read schema for table \"$tableName\"")
                }

                val escaped = escapeIdentifier(tableName)
                if (isView) {
                    // Bound VIEW row counting & enforce sqlite3_interrupt timeout so recursive CTE views cannot hang :render
                    withBoundedQuery(
                        conn,
                        "SELECT COUNT(*) FROM (SELECT 1 FROM $escaped LIMIT ${MAX_VIEW_COUNT_PROBE + 1});"
                    ) { c ->
                        if (c.moveToFirst()) {
                            count = c.getLong(0).coerceAtMost(MAX_VIEW_COUNT_PROBE.toLong())
                        } else {
                            throw IllegalStateException("Failed to count rows in view \"$tableName\"")
                        }
                    }
                } else {
                    conn.query("SELECT COUNT(*) FROM $escaped;").use { c ->
                        if (c.moveToFirst()) {
                            count = c.getLong(0)
                        } else {
                            throw IllegalStateException("Failed to count rows in table \"$tableName\"")
                        }
                    }
                }

                if (!isView && count > 0L && cols.none { it.equals("_rowid_", ignoreCase = true) }) {
                    try {
                        conn.query("SELECT MIN(_rowid_), MAX(_rowid_) FROM $escaped;").use { c ->
                            if (c.moveToFirst() && c.getType(0) == SqliteFieldType.INTEGER && c.getType(1) == SqliteFieldType.INTEGER) {
                                val minId = c.getLong(0)
                                val maxId = c.getLong(1)
                                hasRowId = true
                                if (maxId >= minId && (maxId - minId + 1L) == count) {
                                    contiguousMinRowId = minId
                                } else {
                                    synchronized(rowWindowLock) {
                                        sqlMilestoneRowIds = LongArray(64)
                                        sqlMilestoneRowIds[0] = minId
                                        sqlMilestoneCount = 1
                                        sqlMilestoneExhausted = count <= SQL_MILESTONE_STRIDE
                                    }
                                }
                            }
                        }
                    } catch (_: Exception) {}
                }
            }
        } catch (_: StaleTableOperationException) {
            return
        } catch (e: Exception) {
            errorOccurred = true
            errorText = "Failed to read schema for table \"$tableName\": ${e.message}"
        }

        val meta = if (!errorOccurred) {
            TableMeta(tableName, isView, cols, count, hasRowId, contiguousMinRowId)
        } else {
            null
        }

        val listenerToNotify: Runnable?
        val shouldNotify = synchronized(stateLock) {
            if (!isClosed && activeTableToken == token && activeTableIdx == targetIndex) {
                if (errorOccurred) {
                    lastErrorMsg = errorText
                    activeTableMeta = null
                } else {
                    lastErrorMsg = null
                    activeTableMeta = meta
                }
                isLoadingMeta = false
                stateVersionCounter++
                stateLock.notifyAll()
                listenerToNotify = onMetaLoadedListener
                true
            } else {
                listenerToNotify = null
                false
            }
        }

        if (shouldNotify) {
            listenerToNotify?.run()
        }
    }

    fun waitForMetaForTesting(timeoutMs: Long = 5000L) {
        val deadline = System.currentTimeMillis() + timeoutMs
        synchronized(stateLock) {
            while (!isClosed && isLoadingMeta) {
                val remaining = deadline - System.currentTimeMillis()
                if (remaining <= 0L) break
                try {
                    stateLock.wait(remaining)
                } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                    break
                }
            }
        }
    }

    override fun getSheetNames(): List<String> = synchronized(stateLock) {
        if (tables.isEmpty()) listOf("Empty DB") else tables.toList()
    }

    override fun getActiveSheetIndex(): Int = synchronized(stateLock) { activeTableIdx }

    override fun setActiveSheetIndex(index: Int) {
        val shouldSchedule = synchronized(stateLock) {
            !isClosed && index in tables.indices && index != activeTableIdx
        }
        if (shouldSchedule) {
            scheduleTableMetaLoad(index)
        }
    }

    private fun formatCursorValue(cursor: SqliteCursor, columnIndex: Int): String {
        return when (val type = cursor.getType(columnIndex)) {
            SqliteFieldType.NULL -> "NULL"
            SqliteFieldType.INTEGER -> cursor.getLong(columnIndex).toString()
            SqliteFieldType.FLOAT -> cursor.getDouble(columnIndex).toString()
            SqliteFieldType.STRING -> cursor.getString(columnIndex)
                ?: throw IllegalStateException("Inconsistent NULL string value at column $columnIndex")
            SqliteFieldType.BLOB -> "[BLOB]"
            else -> throw IllegalStateException("Unknown SQLite field type: $type")
        }
    }

    override fun getPageText(pageIndex: Int): String = getPageTextWithTimeout(pageIndex, VIEW_QUERY_TIMEOUT_MS)

    private fun getPageTextWithTimeout(pageIndex: Int, timeoutMs: Long): String {
        val cleanIdx = pageIndex and LIGHT_THEME_PAGE_FLAG.inv()
        val conn: SqliteDbConnection
        val tableName: String
        synchronized(stateLock) {
            if (isClosed || dbConn == null || tables.isEmpty()) return ""
            val targetIdx = if (cleanIdx in tables.indices) cleanIdx else activeTableIdx
            tableName = tables.getOrNull(targetIdx) ?: return ""
            inFlightOperations++
            conn = dbConn!!
        }
        return try {
            val sb = StringBuilder()
            withBoundedQuery(
                conn = conn,
                sql = "SELECT * FROM ${escapeIdentifier(tableName)} LIMIT $MAX_DB_PAGE_TEXT_ROWS;",
                timeoutMs = timeoutMs
            ) { c ->
                val colCount = c.columnCount
                var firstRow = true
                while (c.moveToNext()) {
                    if (synchronized(stateLock) { isClosed }) break
                    if (sb.length >= MAX_DB_PAGE_TEXT_CHARS) break
                    if (!firstRow) sb.append('\n')
                    firstRow = false
                    for (col in 0 until colCount) {
                        if (col > 0) sb.append('\t')
                        val cellStr = try {
                            formatCursorValue(c, col)
                        } catch (_: Exception) {
                            ""
                        }
                        sb.append(cellStr.replace('\t', ' ').replace('\n', ' ').replace('\r', ' '))
                    }
                }
            }
            if (synchronized(stateLock) { isClosed }) "" else sb.toString()
        } catch (_: Exception) {
            ""
        } finally {
            synchronized(stateLock) {
                inFlightOperations = (inFlightOperations - 1).coerceAtLeast(0)
                if (inFlightOperations == 0) {
                    stateLock.notifyAll()
                }
            }
        }
    }

    override fun search(query: String, startPage: Int): Long {
        return searchWithBudget(query, startPage, SEARCH_TOTAL_TIMEOUT_MS)
    }

    internal fun searchWithBudget(query: String, startPage: Int, totalBudgetMs: Long): Long {
        if (query.isBlank()) return -1L
        val tableCount = synchronized(stateLock) { tables.size }
        val deadlineNanos = System.nanoTime() + totalBudgetMs.coerceAtLeast(1L) * 1_000_000L
        for (i in startPage.coerceAtLeast(0) until tableCount) {
            if (synchronized(stateLock) { isClosed }) return -1L
            val remainingMs = (deadlineNanos - System.nanoTime()) / 1_000_000L
            if (remainingMs <= 0L) return -1L
            val perTableTimeoutMs = minOf(VIEW_QUERY_TIMEOUT_MS, remainingMs)
            if (getPageTextWithTimeout(i, perTableTimeoutMs).contains(query, ignoreCase = true)) {
                return i.toLong()
            }
        }
        return -1L
    }

    override fun getCellText(row: Int, col: Int): String {
        val snap = captureSnapshot()
        when (snap.status) {
            SqliteSessionStatus.CLOSED -> throw IllegalStateException("Database connection is closed")
            SqliteSessionStatus.ERROR -> throw IllegalArgumentException(snap.errorMsg ?: "Table read error")
            SqliteSessionStatus.LOADING_META -> throw IllegalStateException("Table metadata is still loading")
            SqliteSessionStatus.EMPTY_DB -> return ""
            SqliteSessionStatus.READY -> {}
        }
        val meta = snap.meta ?: throw IllegalStateException("Table metadata is unavailable")
        if (row < 0 || row >= meta.rowCount || col < 0 || col >= meta.columns.size) return ""

        synchronized(rowWindowLock) {
            if (cachedWindowToken == snap.token &&
                row.toLong() >= cachedWindowStart &&
                row.toLong() < cachedWindowStart + cachedWindowRows.size
            ) {
                val cachedRow = cachedWindowRows[(row.toLong() - cachedWindowStart).toInt()]
                if (col < cachedRow.size) return cachedRow[col]
            }
        }

        val blockStart = (row.toLong() / CELL_CACHE_WINDOW_ROWS) * CELL_CACHE_WINDOW_ROWS
        val blockLimit = minOf(CELL_CACHE_WINDOW_ROWS.toLong(), meta.rowCount - blockStart).toInt().coerceAtLeast(1)
        val tableName = meta.name
        return try {
            val fetchedRows = withActiveConnection(snap.token, snap.tableIndex) { conn ->
                val out = ArrayList<List<String>>(blockLimit)
                openRangeCursor(conn, meta, blockStart, blockLimit).use { c ->
                    while (c.moveToNext()) {
                        if (synchronized(stateLock) { activeTableToken != snap.token || activeTableIdx != snap.tableIndex || isClosed }) {
                            return ""
                        }
                        val rowVals = ArrayList<String>(c.columnCount)
                        for (cIdx in 0 until c.columnCount) {
                            rowVals.add(formatCursorValue(c, cIdx))
                        }
                        out.add(rowVals)
                    }
                }
                out
            }
            if (synchronized(stateLock) { activeTableToken != snap.token || activeTableIdx != snap.tableIndex || isClosed }) {
                return ""
            }
            val relIdx = (row.toLong() - blockStart).toInt()
            if (relIdx !in fetchedRows.indices || col >= fetchedRows[relIdx].size) {
                throw IllegalStateException("Row $row is missing from cursor of table \"$tableName\"")
            }
            synchronized(rowWindowLock) {
                cachedWindowToken = snap.token
                cachedWindowStart = blockStart
                cachedWindowRows = fetchedRows
            }
            fetchedRows[relIdx][col]
        } catch (_: StaleTableOperationException) {
            ""
        } catch (e: Exception) {
            val errorMsg = "Failed to read cell [$row, $col] in table \"$tableName\": ${e.message}"
            val isCurrent = publishQueryErrorIfCurrent(snap.token, snap.tableIndex, errorMsg)
            if (!isCurrent) return ""
            throw IllegalArgumentException(errorMsg, e)
        }
    }

    override fun getSelectedRangeText(startRow: Int, startCol: Int, endRow: Int, endCol: Int): String {
        val snap = captureSnapshot()
        when (snap.status) {
            SqliteSessionStatus.CLOSED -> throw IllegalStateException("Database connection is closed")
            SqliteSessionStatus.ERROR -> throw IllegalArgumentException(snap.errorMsg ?: "Table read error")
            SqliteSessionStatus.LOADING_META -> throw IllegalStateException("Table metadata is still loading")
            SqliteSessionStatus.EMPTY_DB -> return ""
            SqliteSessionStatus.READY -> {}
        }
        val meta = snap.meta ?: return ""

        val requestedStart = minOf(startRow, endRow).toLong().coerceAtLeast(0L)
        val requestedEnd = maxOf(startRow, endRow).toLong()
        val lastExistingRow = (meta.rowCount - 1L).coerceAtLeast(-1L)
        val endR = minOf(requestedEnd, lastExistingRow)
        val minC = minOf(startCol, endCol).coerceAtLeast(0)
        val maxC = maxOf(startCol, endCol).coerceAtMost(meta.columns.size - 1)

        if (requestedStart > endR || minC > maxC) return ""

        val limitR = (endR - requestedStart + 1L).coerceAtMost(10_000L).toInt()
        val tableName = meta.name
        val rowsBuffer = mutableListOf<String>()

        return try {
            withActiveConnection(snap.token, snap.tableIndex) { conn ->
                openRangeCursor(conn, meta, requestedStart, limitR).use { c ->
                    while (c.moveToNext()) {
                        if (synchronized(stateLock) { activeTableToken != snap.token || activeTableIdx != snap.tableIndex || isClosed }) {
                            return ""
                        }
                        val lineSb = StringBuilder()
                        for (colIdx in minC..maxC) {
                            if (colIdx < c.columnCount) {
                                lineSb.append(formatCursorValue(c, colIdx))
                            }
                            if (colIdx < maxC) lineSb.append('\t')
                        }
                        rowsBuffer.add(lineSb.toString())
                    }
                }
            }
            if (synchronized(stateLock) { activeTableToken != snap.token || activeTableIdx != snap.tableIndex || isClosed }) {
                ""
            } else {
                rowsBuffer.joinToString("\n")
            }
        } catch (_: StaleTableOperationException) {
            ""
        } catch (e: Exception) {
            val errorMsg = "Failed to read cell range in table \"$tableName\": ${e.message}"
            val isCurrent = publishQueryErrorIfCurrent(snap.token, snap.tableIndex, errorMsg)
            if (!isCurrent) return ""
            throw IllegalArgumentException(errorMsg, e)
        }
    }

    override val pageCount: Int get() = 1

    override fun fetchVisibleRows(offsetIndex: Long, limit: Int): List<List<String>> {
        if (limit <= 0) return emptyList()
        val safeOffset = offsetIndex.coerceAtLeast(0L)
        val safeLimit = limit.coerceIn(1, 1000)

        val snap = captureSnapshot()
        when (snap.status) {
            SqliteSessionStatus.CLOSED -> throw IllegalStateException("Database connection is closed")
            SqliteSessionStatus.ERROR -> throw IllegalArgumentException(snap.errorMsg ?: "Table read error")
            SqliteSessionStatus.LOADING_META -> throw IllegalStateException("Table metadata is still loading")
            SqliteSessionStatus.EMPTY_DB -> return emptyList()
            SqliteSessionStatus.READY -> {}
        }
        val meta = snap.meta ?: return emptyList()
        if (meta.rowCount <= 0L || safeOffset >= meta.rowCount) return emptyList()

        val tableName = meta.name
        val result = mutableListOf<List<String>>()
        return try {
            withActiveConnection(snap.token, snap.tableIndex) { conn ->
                openRangeCursor(conn, meta, safeOffset, safeLimit).use { c ->
                    while (c.moveToNext()) {
                        if (synchronized(stateLock) { activeTableToken != snap.token || activeTableIdx != snap.tableIndex || isClosed }) {
                            return emptyList()
                        }
                        val row = ArrayList<String>(c.columnCount)
                        for (i in 0 until c.columnCount) {
                            row.add(formatCursorValue(c, i))
                        }
                        result.add(row)
                    }
                }
            }
            if (synchronized(stateLock) { activeTableToken != snap.token || activeTableIdx != snap.tableIndex || isClosed }) {
                emptyList()
            } else {
                synchronized(rowWindowLock) {
                    cachedWindowToken = snap.token
                    cachedWindowStart = safeOffset
                    cachedWindowRows = result
                }
                result
            }
        } catch (_: StaleTableOperationException) {
            emptyList()
        } catch (e: Exception) {
            val errorMsg = "Failed to fetch rows from table \"$tableName\": ${e.message}"
            val isCurrent = publishQueryErrorIfCurrent(snap.token, snap.tableIndex, errorMsg)
            if (!isCurrent) return emptyList()
            throw IllegalArgumentException(errorMsg, e)
        }
    }

    override fun getDocumentWidth(): Float {
        val meta = synchronized(stateLock) { activeTableMeta } ?: return 0f
        if (meta.columns.isEmpty()) return 0f
        return 84f + meta.columns.size * 170f
    }

    override fun getDocumentHeight(): Float {
        val meta = synchronized(stateLock) { activeTableMeta } ?: return 0f
        val rowCount = meta.rowCount
        if (rowCount <= 0L) return 0f
        val renderableRows = rowCount.coerceAtMost(Int.MAX_VALUE.toLong())
        return 56f + renderableRows * 48f
    }

    override fun renderTile(pageIndex: Int, tileX: Int, tileY: Int, zoomPermille: Int, bitmap: Bitmap) {
        val snap = captureSnapshot()
        if (snap.status == SqliteSessionStatus.CLOSED) return
        val isLightTheme = (pageIndex and LIGHT_THEME_PAGE_FLAG) != 0

        val zoom = (zoomPermille / 1000f).coerceIn(0.5f, 4f)
        val headerHeight = 56f * zoom
        val headerWidth = 84f * zoom
        val cellHeight = 48f * zoom

        val paintCellBg = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = if (isLightTheme) LIGHT_SHEET_CELL_BG_COLOR else DARK_SHEET_CELL_BG_COLOR
            style = Paint.Style.FILL
        }
        val paintText = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
            color = if (isLightTheme) LIGHT_SHEET_TEXT_COLOR else DARK_SHEET_TEXT_COLOR
            textSize = 26f * zoom
            typeface = android.graphics.Typeface.SANS_SERIF
        }
        val paintHeader = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
            color = if (isLightTheme) LIGHT_SHEET_HEADER_TEXT_COLOR else DARK_SHEET_HEADER_TEXT_COLOR
            textSize = 26f * zoom
            typeface = android.graphics.Typeface.SANS_SERIF
            isFakeBoldText = true
        }
        val paintHeaderBg = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = if (isLightTheme) LIGHT_SHEET_HEADER_BG_COLOR else DARK_SHEET_HEADER_BG_COLOR
            style = Paint.Style.FILL
        }
        val paintGrid = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = if (isLightTheme) LIGHT_SHEET_GRID_COLOR else DARK_SHEET_GRID_COLOR
            strokeWidth = 2f
        }

        if (snap.status != SqliteSessionStatus.READY || snap.meta == null) {
            val canvas = Canvas(bitmap)
            canvas.drawColor(if (isLightTheme) LIGHT_SHEET_BG_COLOR else DARK_SHEET_BG_COLOR)
            canvas.drawRect(0f, 0f, bitmap.width.toFloat(), headerHeight, paintHeaderBg)
            canvas.drawLine(0f, headerHeight, bitmap.width.toFloat(), headerHeight, paintGrid)
            val statusLabel = when (snap.status) {
                SqliteSessionStatus.LOADING_META -> "SQLite..."
                SqliteSessionStatus.EMPTY_DB -> "0 tables"
                SqliteSessionStatus.ERROR -> "SQLite Error"
                else -> ""
            }
            if (statusLabel.isNotEmpty()) {
                canvas.drawText(statusLabel, 24f * zoom, 36f * zoom, paintHeader)
            }
            return
        }

        val metaSnap = snap.meta
        val cols = metaSnap.columns
        val totalRows = metaSnap.rowCount
        if (cols.isEmpty()) {
            val canvas = Canvas(bitmap)
            canvas.drawColor(if (isLightTheme) LIGHT_SHEET_BG_COLOR else DARK_SHEET_BG_COLOR)
            return
        }

        val dataColCount = cols.size
        val unzoomedAvailGridW = (bitmap.width.toFloat() - 84f).coerceAtLeast(170f)
        val baseUnzoomedCellW = max(170f, unzoomedAvailGridW / dataColCount)
        val cellWidth = baseUnzoomedCellW * zoom

        val renderableTotalRows = totalRows.coerceIn(0L, Int.MAX_VALUE.toLong())
        val totalTableW = headerWidth + dataColCount * cellWidth
        val totalTableH = headerHeight + renderableTotalRows * cellHeight
        val maxEffX = (totalTableW - bitmap.width.toFloat()).coerceAtLeast(0f)
        val maxEffY = (totalTableH - bitmap.height.toFloat()).coerceAtLeast(0f)

        val effectiveTileX = tileX.toFloat().coerceIn(0f, maxEffX)
        val effectiveTileY = tileY.toFloat().coerceIn(0f, maxEffY)

        val maxColIndex = cols.size - 1
        val startCol = (effectiveTileX / cellWidth).toInt().coerceAtLeast(0)
        val endCol = (startCol + (bitmap.width / cellWidth).toInt() + 2).coerceAtMost(maxColIndex)

        val maxRowIndex = (totalRows - 1L).coerceAtLeast(-1L).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
        val startRow = (effectiveTileY / cellHeight).toInt().coerceAtLeast(0)
        val endRow = if (maxRowIndex >= 0) {
            (startRow + (bitmap.height / cellHeight).toInt() + 2).coerceAtMost(maxRowIndex)
        } else {
            -1
        }
        val subTileY = effectiveTileY % cellHeight

        val localRows = ArrayList<List<String>>()
        if (totalRows > 0L && startRow <= endRow && startCol <= endCol) {
            val fetchCount = (endRow - startRow + 1).coerceIn(1, 500)
            try {
                withActiveConnection(snap.token, snap.tableIndex) { conn ->
                    openRangeCursor(conn, metaSnap, startRow.toLong(), fetchCount).use { c ->
                        while (c.moveToNext()) {
                            if (synchronized(stateLock) { activeTableToken != snap.token || activeTableIdx != snap.tableIndex || isClosed }) {
                                return
                            }
                            val rowVals = ArrayList<String>(endCol - startCol + 1)
                            for (colIdx in startCol..endCol) {
                                if (colIdx in 0 until c.columnCount) {
                                    rowVals.add(formatCursorValue(c, colIdx))
                                } else {
                                    rowVals.add("")
                                }
                            }
                            localRows.add(rowVals)
                        }
                    }
                }
            } catch (_: StaleTableOperationException) {
                return
            } catch (e: Exception) {
                val errorMsg = "Failed to render rows from table \"${metaSnap.name}\": ${e.message}"
                publishQueryErrorIfCurrent(snap.token, snap.tableIndex, errorMsg)
                val canvas = Canvas(bitmap)
                canvas.drawColor(if (isLightTheme) LIGHT_SHEET_BG_COLOR else DARK_SHEET_BG_COLOR)
                canvas.drawRect(0f, 0f, bitmap.width.toFloat(), headerHeight, paintHeaderBg)
                return
            }
        }

        if (synchronized(stateLock) { activeTableToken != snap.token || activeTableIdx != snap.tableIndex || isClosed }) {
            return
        }

        val canvas = Canvas(bitmap)
        canvas.drawColor(if (isLightTheme) LIGHT_SHEET_BG_COLOR else DARK_SHEET_BG_COLOR)

        if (startCol > endCol) return

        val tableRightX = (headerWidth + (endCol + 1) * cellWidth - effectiveTileX).coerceIn(headerWidth, bitmap.width.toFloat())
        val tableBottomY = if (localRows.isNotEmpty()) {
            (headerHeight + localRows.size * cellHeight - subTileY).coerceIn(headerHeight, bitmap.height.toFloat())
        } else {
            headerHeight
        }

        if (tableBottomY > headerHeight) {
            canvas.drawRect(headerWidth, headerHeight, tableRightX, tableBottomY, paintCellBg)
        }

        for (i in localRows.indices) {
            val rowY = headerHeight + i * cellHeight - subTileY
            if (rowY + cellHeight >= headerHeight && rowY <= bitmap.height) {
                val rowValues = localRows[i]
                for (colOffset in rowValues.indices) {
                    val colIdx = startCol + colOffset
                    val colX = headerWidth + colIdx * cellWidth - effectiveTileX
                    if (colX + cellWidth >= headerWidth && colX <= bitmap.width) {
                        val text = rowValues[colOffset]
                        if (text.isNotEmpty()) {
                            val clippedText = TextUtils.ellipsize(
                                text,
                                paintText,
                                (cellWidth - 16f * zoom).coerceAtLeast(10f),
                                TextUtils.TruncateAt.END
                            ).toString()
                            canvas.save()
                            canvas.clipRect(
                                maxOf(headerWidth, colX + 2f),
                                maxOf(headerHeight, rowY + 2f),
                                colX + cellWidth - 2f,
                                rowY + cellHeight - 2f
                            )
                            canvas.drawText(clippedText, colX + 10f * zoom, rowY + 33f * zoom, paintText)
                            canvas.restore()
                        }
                        canvas.drawLine(colX + cellWidth, maxOf(headerHeight, rowY), colX + cellWidth, rowY + cellHeight, paintGrid)
                    }
                }
                canvas.drawLine(headerWidth, rowY + cellHeight, tableRightX, rowY + cellHeight, paintGrid)
            }
        }

        canvas.drawRect(0f, 0f, tableRightX, headerHeight, paintHeaderBg)
        for (c in startCol..endCol) {
            val colX = headerWidth + c * cellWidth - effectiveTileX
            if (colX + cellWidth >= headerWidth && colX <= bitmap.width && c in cols.indices) {
                canvas.save()
                canvas.clipRect(maxOf(headerWidth, colX), 0f, colX + cellWidth, headerHeight)
                val colName = cols[c]
                val clippedColName = TextUtils.ellipsize(
                    colName,
                    paintHeader,
                    (cellWidth - 16f * zoom).coerceAtLeast(10f),
                    TextUtils.TruncateAt.END
                ).toString()
                canvas.drawText(clippedColName, colX + 10f * zoom, 36f * zoom, paintHeader)
                canvas.drawLine(colX + cellWidth, 0f, colX + cellWidth, headerHeight, paintGrid)
                canvas.restore()
            }
        }
        canvas.drawLine(0f, headerHeight, tableRightX, headerHeight, paintGrid)

        for (i in localRows.indices) {
            val r = startRow + i
            val rowY = headerHeight + i * cellHeight - subTileY
            if (rowY + cellHeight >= headerHeight && rowY <= bitmap.height) {
                val clampedTop = maxOf(headerHeight, rowY)
                canvas.drawRect(0f, clampedTop, headerWidth, rowY + cellHeight, paintHeaderBg)
                canvas.drawText("${r + 1}", 14f * zoom, rowY + 33f * zoom, paintHeader)
                canvas.drawLine(0f, rowY + cellHeight, headerWidth, rowY + cellHeight, paintGrid)
                canvas.drawLine(headerWidth, clampedTop, headerWidth, rowY + cellHeight, paintGrid)
            }
        }

        canvas.drawRect(0f, 0f, headerWidth, headerHeight, paintHeaderBg)
        canvas.drawLine(headerWidth, 0f, headerWidth, tableBottomY, paintGrid)
        canvas.drawLine(0f, headerHeight, headerWidth, headerHeight, paintGrid)
    }


    override fun getMissingResources(): List<String> = synchronized(stateLock) {
        if (!isClosed && pfd != null && walHeaderDetected && !walApplied && (dbConn is SqliteConnection || activeTempFile != null)) {
            listOf("-wal")
        } else {
            emptyList()
        }
    }

    override fun provideResource(name: String, fd: FileDescriptor): Boolean {
        val norm = name.trim().lowercase(Locale.ROOT)
        if (norm != "-wal" && !norm.endsWith("-wal")) return false
        val dup = try { ParcelFileDescriptor.dup(fd) } catch (_: Throwable) { return false }
        synchronized(stateLock) {
            if (isClosed) {
                try { dup.close() } catch (_: Throwable) {}
                return false
            }
            try { providedWalPfd?.close() } catch (_: Throwable) {}
            providedWalPfd = dup
        }
        return true
    }

    override fun applyProvidedResources(): Boolean {
        val mainPfd: ParcelFileDescriptor
        val walDup: ParcelFileDescriptor
        val usePureReader: Boolean
        val tempDbFile: File?
        synchronized(stateLock) {
            if (isClosed || walApplied) return false
            mainPfd = pfd ?: return false
            walDup = providedWalPfd ?: return false
            usePureReader = dbConn is SqliteConnection || (activeTempFile == null && android.os.Process.isIsolated())
            tempDbFile = activeTempFile
        }

        val newConn: SqliteDbConnection
        var createdWalTemp: File? = null
        try {
            if (usePureReader) {
                val mainSize = android.system.Os.fstat(mainPfd.fileDescriptor).st_size
                val walSize = android.system.Os.fstat(walDup.fileDescriptor).st_size
                if (walSize <= 32L) return false
                val reader = SqliteReader(
                    source = SqlitePageSource { offset, dst, length ->
                        android.system.Os.pread(mainPfd.fileDescriptor, dst, 0, length, offset)
                    },
                    fileSize = mainSize,
                    walSource = SqlitePageSource { offset, dst, length ->
                        android.system.Os.pread(walDup.fileDescriptor, dst, 0, length, offset)
                    },
                    walSize = walSize
                )
                newConn = SqliteConnection(reader)
            } else if (tempDbFile != null) {
                val walFile = File("${tempDbFile.absolutePath}-wal")
                copyDescriptorViaPread(walDup.fileDescriptor, walFile)
                createdWalTemp = walFile
                val params = OpenParams.Builder()
                    .setOpenFlags(SQLiteDatabase.OPEN_READONLY or SQLiteDatabase.NO_LOCALIZED_COLLATORS)
                    .build()
                newConn = AndroidSqliteConnection(SQLiteDatabase.openDatabase(tempDbFile, params))
            } else {
                return false
            }
        } catch (_: Throwable) {
            me.hlebkukleuski.fullfilestudio.core.engine.ScratchFiles.delete(createdWalTemp)
            return false
        }

        val oldConn: SqliteDbConnection?
        val targetSheet: Int
        synchronized(stateLock) {
            if (isClosed) {
                try { newConn.close() } catch (_: Throwable) {}
                me.hlebkukleuski.fullfilestudio.core.engine.ScratchFiles.delete(createdWalTemp)
                return false
            }
            val deadline = System.currentTimeMillis() + 2000L
            while (inFlightOperations > 0) {
                val rem = deadline - System.currentTimeMillis()
                if (rem <= 0L) break
                try { stateLock.wait(rem) } catch (_: InterruptedException) { break }
            }
            oldConn = dbConn
            dbConn = newConn
            activeTempWalFile = createdWalTemp
            walApplied = true
            try {
                applySecurityPragmasAndReadTables(newConn)
            } catch (_: Throwable) {}
            targetSheet = activeTableIdx.coerceIn(0, (tables.size - 1).coerceAtLeast(0))
            stateVersionCounter++
            stateLock.notifyAll()
        }
        try { oldConn?.close() } catch (_: Throwable) {}
        if (synchronized(stateLock) { tables.isNotEmpty() }) {
            scheduleTableMetaLoad(targetSheet)
        } else {
            val listener = synchronized(stateLock) {
                isLoadingMeta = false
                activeTableMeta = null
                stateVersionCounter++
                stateLock.notifyAll()
                onMetaLoadedListener
            }
            listener?.run()
        }
        return true
    }

    override fun close() {
        val connToClose: SqliteDbConnection?
        val tempToDelete: File?
        val tempWalToDelete: File?
        val walPfdToClose: ParcelFileDescriptor?
        synchronized(stateLock) {
            if (isClosed) return
            isClosed = true
            onMetaLoadedListener = null
            activeTableToken++
            stateVersionCounter++
            stateLock.notifyAll()
        }
        // Immediately interrupt any in-flight SQLite query (including infinite CTE views) before waiting
        cancelAllInFlightQueries()
        synchronized(stateLock) {
            val deadline = System.currentTimeMillis() + 3000L
            while (inFlightOperations > 0) {
                val rem = deadline - System.currentTimeMillis()
                if (rem <= 0L) break
                try {
                    stateLock.wait(rem)
                } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                    break
                }
            }
            connToClose = dbConn
            dbConn = null
            tempToDelete = activeTempFile
            activeTempFile = null
            tempWalToDelete = activeTempWalFile
            activeTempWalFile = null
            walPfdToClose = providedWalPfd
            providedWalPfd = null
        }

        try {
            metadataExecutor.shutdownNow()
        } catch (_: Throwable) {}

        try {
            connToClose?.close()
        } catch (_: Throwable) {
        } finally {
            try { walPfdToClose?.close() } catch (_: Throwable) {}
            try { pfd?.close() } catch (_: Throwable) {}
            me.hlebkukleuski.fullfilestudio.core.engine.ScratchFiles.delete(tempWalToDelete)
            me.hlebkukleuski.fullfilestudio.core.engine.ScratchFiles.delete(tempToDelete)
        }
    }
}
