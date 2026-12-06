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

package me.hlebkukleuski.fullfilestudio.core.media

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.media.MediaCodec
import android.media.MediaFormat
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.nio.ByteBuffer
import java.nio.charset.StandardCharsets
import java.util.Locale
import me.hlebkukleuski.fullfilestudio.core.security.ZeroCacheReadableSource

/**
 * Compact Structure-of-Arrays (SoA) chunk table replacing millions of boxed `AviChunkEntry`
 * allocations on multi-hour / OpenDML AVI files.
 */
internal class AviChunkTable(initialCapacity: Int = 256) {
    private var offsets = LongArray(initialCapacity)
    private var sizes = IntArray(initialCapacity)
    var size: Int = 0
        private set
    val lastIndex: Int get() = size - 1
    val isEmpty: Boolean get() = size == 0
    val isNotEmpty: Boolean get() = size > 0

    fun add(offset: Long, chunkSize: Int) {
        if (size == offsets.size) {
            val newCap = offsets.size * 2
            offsets = offsets.copyOf(newCap)
            sizes = sizes.copyOf(newCap)
        }
        offsets[size] = offset
        sizes[size] = chunkSize
        size++
    }

    fun offsetAt(index: Int): Long = offsets[index]
    fun sizeAt(index: Int): Int = sizes[index]

    fun maxSize(): Int {
        var max = 0
        for (i in 0 until size) {
            if (sizes[i] > max) max = sizes[i]
        }
        return max
    }

    fun copyOffsets(): LongArray = offsets.copyOf(size)
    fun copySizes(): IntArray = sizes.copyOf(size)

    fun setAll(newOffsets: LongArray, newSizes: IntArray) {
        val len = minOf(newOffsets.size, newSizes.size)
        offsets = newOffsets.copyOf(len)
        sizes = newSizes.copyOf(len)
        size = len
    }
}

internal class AviDemuxer {
    private val source: ZeroCacheReadableSource
    val isValidAvi: Boolean

    constructor(source: ZeroCacheReadableSource) {
        this.source = source
        this.isValidAvi = parseRiffAviStructure()
    }

    internal constructor(source: ZeroCacheReadableSource, skipParse: Boolean) {
        this.source = source
        this.isValidAvi = skipParse
    }

    class AudioStream(val streamNo: Int) {
        var formatTag = 0
        var mimeType: String? = null
        var sampleRate = 0
        var channels = 0
        var bitsPerSample = 16
        var byteRate = 0
        var blockAlign = 0
        var scale = 0L
        var rate = 0L
        var sampleSize = 0
        var extra: ByteArray? = null
        var name: String? = null
        val chunks = AviChunkTable()
        private var cumulative: LongArray? = null

        val isRawPcm: Boolean get() = formatTag == 1 || formatTag == 3
        val isAdpcm: Boolean get() = formatTag == 2 || formatTag == 0x11
        private val perChunkTiming: Boolean get() = !isRawPcm && !isAdpcm && sampleSize == 0 && scale > 0 && rate > 0

        private fun bytesPerSecond(): Long {
            if (byteRate > 0) return byteRate.toLong()
            return (sampleRate.coerceAtLeast(8000).toLong() * channels.coerceAtLeast(1) * bitsPerSample.coerceAtLeast(1) / 8L).coerceAtLeast(1L)
        }

        private fun cumulativeBytes(): LongArray {
            cumulative?.let { return it }
            val n = chunks.size
            val arr = LongArray(n + 1)
            for (i in 0 until n) arr[i + 1] = arr[i] + chunks.sizeAt(i)
            cumulative = arr
            return arr
        }

        fun chunkStartUs(i: Int): Long {
            val k = i.coerceIn(0, chunks.size)
            if (perChunkTiming) return k.toLong() * scale * 1_000_000L / rate
            return cumulativeBytes()[k] * 1_000_000L / bytesPerSecond()
        }

        val durationUs: Long get() = chunkStartUs(chunks.size)

        fun chunkAt(us: Long): Int {
            var lo = 0
            var hi = chunks.size - 1
            var ans = 0
            while (lo <= hi) {
                val mid = (lo + hi) ushr 1
                if (chunkStartUs(mid) <= us) {
                    ans = mid
                    lo = mid + 1
                } else {
                    hi = mid - 1
                }
            }
            return ans
        }
    }

    class TextStream(val streamNo: Int) {
        var name: String? = null
        val chunks = AviChunkTable()
    }

    var width: Int = 640
        internal set
    var height: Int = 480
        internal set
    var isTopDownDib: Boolean = false
        internal set
    var frameDurationUs: Long = 33_333L
        internal set
    var totalDurationMs: Int = 0
        internal set
    var videoFourCc: String = ""
        internal set
    var videoMimeType: String? = null
        internal set
    var videoCodecExtraData: ByteArray? = null
        internal set

    val videoChunks = AviChunkTable()
    val audioStreams = ArrayList<AudioStream>()
    val textStreams = ArrayList<TextStream>()
    private val audioByNo = HashMap<Int, AudioStream>()
    private val textByNo = HashMap<Int, TextStream>()
    private val streamTypes = HashMap<Int, String>()
    private var videoStreamNo = -1
    private var streamCounter = -1
    private var currentStreamType = ""
    private var videoRateFromHeader = false
    private var moviFourCcOffset = -1L
    private var idx1Offset = -1L
    private var idx1Size = 0L
    internal var keyFlags: BooleanArray? = null
    internal var keyFlagValidCount: Int = 0
    private var entryCount = 0

    private fun mapVideoFourCcToMime(fourCc: String): String? =
        when (fourCc.uppercase(Locale.ROOT).trim()) {
            "H264", "AVC1", "X264", "DAVC", "VSSH" -> MediaFormat.MIMETYPE_VIDEO_AVC
            "FMP4", "DX50", "XVID", "DIVX", "MP4V", "3IV2", "M4S2" -> MediaFormat.MIMETYPE_VIDEO_MPEG4
            "DIV3", "DIV4", "MP43" -> "video/mp43"
            "MP42" -> "video/mp42"
            "HEVC", "H265", "X265", "HVC1" -> MediaFormat.MIMETYPE_VIDEO_HEVC
            "VP80" -> MediaFormat.MIMETYPE_VIDEO_VP8
            "VP90" -> MediaFormat.MIMETYPE_VIDEO_VP9
            "AV01" -> MediaFormat.MIMETYPE_VIDEO_AV1
            "H263", "S263", "U263" -> MediaFormat.MIMETYPE_VIDEO_H263
            "MPG1", "MPG2", "MPEG" -> MediaFormat.MIMETYPE_VIDEO_MPEG2
            "MJPG", "JPEG", "DMB1", "AVRN", "LJPG" -> "video/mjpeg"
            else -> null
        }

    private fun mapAudioTagToMime(formatTag: Int): String? =
        when (formatTag) {
            0x0001, 0x0003 -> MediaFormat.MIMETYPE_AUDIO_RAW
            0x0006 -> MediaFormat.MIMETYPE_AUDIO_G711_ALAW
            0x0007 -> MediaFormat.MIMETYPE_AUDIO_G711_MLAW
            0x0050, 0x0055 -> MediaFormat.MIMETYPE_AUDIO_MPEG
            0x00FF, 0x1600, 0x1601, 0x1610, 0x706D, 0x4143 -> MediaFormat.MIMETYPE_AUDIO_AAC
            0x2000 -> MediaFormat.MIMETYPE_AUDIO_AC3
            0x2001 -> "audio/vnd.dts"
            0x566F -> MediaFormat.MIMETYPE_AUDIO_VORBIS
            0xF1AC -> MediaFormat.MIMETYPE_AUDIO_FLAC
            0x6750 -> MediaFormat.MIMETYPE_AUDIO_OPUS
            else -> null
        }

    private fun readBytes(offset: Long, len: Int): ByteArray? {
        if (len <= 0) return null
        val buf = ByteBuffer.allocate(len)
        val r = source.readAt(offset, buf)
        if (r <= 0) return null
        return if (r == len) buf.array() else buf.array().copyOf(r)
    }

    private fun le16(b: ByteArray, o: Int) = (b[o].toInt() and 0xFF) or ((b[o + 1].toInt() and 0xFF) shl 8)
    private fun le32(b: ByteArray, o: Int) = (b[o].toInt() and 0xFF) or ((b[o + 1].toInt() and 0xFF) shl 8) or
        ((b[o + 2].toInt() and 0xFF) shl 16) or ((b[o + 3].toInt() and 0xFF) shl 24)

    private fun parseRiffAviStructure(): Boolean {
        val fileSize = source.size
        if (fileSize < 32L) return false
        val head = readBytes(0L, 12) ?: return false
        if (head.size < 12 || String(head, 0, 4, StandardCharsets.US_ASCII) != "RIFF" ||
            String(head, 8, 4, StandardCharsets.US_ASCII) != "AVI "
        ) {
            return false
        }
        walkRiffChunks(12L, fileSize, 0)
        audioStreams.removeAll { it.chunks.isEmpty }
        parseIdx1()
        val videoMs = videoChunks.size.toLong() * frameDurationUs / 1000L
        val audioMs = (audioStreams.maxOfOrNull { it.durationUs } ?: 0L) / 1000L
        totalDurationMs = maxOf(videoMs, audioMs).coerceIn(1L, Int.MAX_VALUE.toLong()).toInt()
        return videoChunks.isNotEmpty || audioStreams.isNotEmpty()
    }

    private fun walkRiffChunks(startOffset: Long, limitOffset: Long, depth: Int) {
        if (depth > 6) return
        var pos = startOffset
        while (pos + 8L <= limitOffset && entryCount < 1_500_000) {
            val h = readBytes(pos, 12) ?: break
            if (h.size < 8) break
            val fourCc = String(h, 0, 4, StandardCharsets.US_ASCII)
            val chunkSize = le32(h, 4).toLong() and 0xFFFFFFFFL
            val dataStart = pos + 8L
            val nextPos = dataStart + ((chunkSize + 1L) and -2L)

            if (fourCc == "LIST" || fourCc == "RIFF") {
                if (h.size >= 12) {
                    val listType = String(h, 8, 4, StandardCharsets.US_ASCII)
                    if (listType == "strl") {
                        streamCounter++
                        currentStreamType = ""
                    }
                    if (listType == "movi" && moviFourCcOffset < 0L) {
                        moviFourCcOffset = dataStart
                    }
                    if (listType in setOf("hdrl", "strl", "movi", "rec ", "AVIX", "AVI ")) {
                        walkRiffChunks(dataStart + 4L, minOf(limitOffset, dataStart + chunkSize), depth + 1)
                    }
                }
            } else when (fourCc) {
                "avih" -> {
                    val b = readBytes(dataStart, 40)
                    if (b != null && b.size >= 40) {
                        val usecPerFrame = le32(b, 0).toLong() and 0xFFFFFFFFL
                        if (!videoRateFromHeader && usecPerFrame in 4_000L..2_000_000L) frameDurationUs = usecPerFrame
                        val w = le32(b, 32)
                        val hh = le32(b, 36)
                        if (w in 16..8192 && hh in -8192..8192 && hh != 0) {
                            width = w
                            height = kotlin.math.abs(hh)
                        }
                    }
                }
                "strh" -> {
                    val b = readBytes(dataStart, minOf(chunkSize, 56L).toInt())
                    if (b != null && b.size >= 8) {
                        currentStreamType = String(b, 0, 4, StandardCharsets.US_ASCII)
                        streamTypes[streamCounter] = currentStreamType
                        val handler = String(b, 4, 4, StandardCharsets.US_ASCII).trim { it <= ' ' }
                        val scale = if (b.size >= 24) le32(b, 20).toLong() and 0xFFFFFFFFL else 0L
                        val rate = if (b.size >= 28) le32(b, 24).toLong() and 0xFFFFFFFFL else 0L
                        when (currentStreamType) {
                            "vids" -> if (videoStreamNo < 0) {
                                videoStreamNo = streamCounter
                                if (handler.isNotEmpty()) {
                                    videoFourCc = handler
                                    videoMimeType = mapVideoFourCcToMime(handler)
                                }
                                if (scale > 0L && rate > 0L) {
                                    val us = scale * 1_000_000L / rate
                                    if (us in 4_000L..2_000_000L) {
                                        frameDurationUs = us
                                        videoRateFromHeader = true
                                    }
                                }
                            }
                            "auds" -> {
                                val st = AudioStream(streamCounter)
                                st.scale = scale
                                st.rate = rate
                                if (b.size >= 48) st.sampleSize = le32(b, 44)
                                audioStreams.add(st)
                                audioByNo[streamCounter] = st
                            }
                            "txts" -> {
                                val ts = TextStream(streamCounter)
                                textStreams.add(ts)
                                textByNo[streamCounter] = ts
                            }
                        }
                    }
                }
                "strf" -> parseStrf(dataStart, chunkSize)
                "strn" -> {
                    val b = readBytes(dataStart, minOf(chunkSize, 256L).toInt())
                    if (b != null) {
                        val end = b.indexOf(0).let { if (it < 0) b.size else it }
                        val name = String(b, 0, end, Charsets.UTF_8).trim()
                        if (name.isNotEmpty()) {
                            audioByNo[streamCounter]?.name = name
                            textByNo[streamCounter]?.name = name
                        }
                    }
                }
                "idx1" -> {
                    idx1Offset = dataStart
                    idx1Size = chunkSize
                }
                else -> collectMoviChunk(fourCc, dataStart, chunkSize)
            }

            if (nextPos <= pos) break
            pos = nextPos
        }
    }

    private fun parseStrf(dataStart: Long, chunkSize: Long) {
        if (currentStreamType == "vids" && streamCounter == videoStreamNo && chunkSize >= 40L) {
            val b = readBytes(dataStart, minOf(chunkSize, 8192L).toInt()) ?: return
            if (b.size < 40) return
            val biW = le32(b, 4)
            val biH = le32(b, 8)
            if (biW in 16..8192 && biH in -8192..8192 && biH != 0) {
                width = biW
                height = kotlin.math.abs(biH)
                isTopDownDib = biH < 0
            }
            val comp = String(b, 16, 4, StandardCharsets.US_ASCII).trim { it <= ' ' }
            if (comp.any { it.isLetterOrDigit() }) {
                videoFourCc = comp
                mapVideoFourCcToMime(comp)?.let { videoMimeType = it }
            }
            if (b.size > 40) videoCodecExtraData = b.copyOfRange(40, b.size)
        } else if (currentStreamType == "auds" && chunkSize >= 14L) {
            val st = audioByNo[streamCounter] ?: return
            val b = readBytes(dataStart, minOf(chunkSize, 4096L).toInt()) ?: return
            if (b.size < 14) return
            var tag = le16(b, 0)
            st.channels = le16(b, 2).coerceIn(1, 8)
            st.sampleRate = le32(b, 4).coerceIn(4000, 384000)
            st.byteRate = le32(b, 8).coerceAtLeast(0)
            st.blockAlign = le16(b, 12)
            if (b.size >= 16) {
                val bps = le16(b, 14)
                if (bps in 2..64) st.bitsPerSample = bps
            }
            if (b.size > 18) {
                val cb = le16(b, 16).coerceIn(0, b.size - 18)
                if (cb > 0) st.extra = b.copyOfRange(18, 18 + cb)
            }
            val ex = st.extra
            if (tag == 0xFFFE && ex != null && ex.size >= 8) tag = le16(ex, 6)
            st.formatTag = tag
            st.mimeType = mapAudioTagToMime(tag)
        }
    }

    private fun collectMoviChunk(fourCc: String, dataStart: Long, chunkSize: Long) {
        if (fourCc.length != 4 || !fourCc[0].isDigit() || !fourCc[1].isDigit()) return
        val no = (fourCc[0] - '0') * 10 + (fourCc[1] - '0')
        val suffix = fourCc.substring(2).lowercase(Locale.ROOT)
        val type = streamTypes[no]
        when {
            (type == "vids" && no == videoStreamNo || type == null && videoStreamNo < 0) && (suffix == "dc" || suffix == "db") -> {
                if (chunkSize <= 16L * 1024L * 1024L) {
                    videoChunks.add(dataStart, chunkSize.toInt())
                    entryCount++
                }
            }
            type == "auds" || type == null && suffix == "wb" -> {
                val st = audioByNo[no] ?: if (type == null) audioStreams.firstOrNull() ?: AudioStream(no).also {
                    audioStreams.add(it)
                    audioByNo[no] = it
                } else null
                if (st != null && chunkSize in 1L..(8L * 1024L * 1024L)) {
                    st.chunks.add(dataStart, chunkSize.toInt())
                    entryCount++
                }
            }
            type == "txts" -> {
                if (chunkSize in 1L..(16L * 1024L * 1024L)) textByNo[no]?.chunks?.add(dataStart, chunkSize.toInt())
            }
        }
    }

    private fun findChunkIndexByOffset(candA: Long, candB: Long, candC: Long, hint: Int): Int {
        val total = videoChunks.size
        if (hint in 0 until total) {
            val o = videoChunks.offsetAt(hint)
            if (o == candA || (candB >= 0L && o == candB) || (candC >= 0L && o == candC)) return hint
        }
        val forwardLimit = minOf(total, (hint + 8).coerceAtLeast(0))
        for (idx in maxOf(0, hint) until forwardLimit) {
            val o = videoChunks.offsetAt(idx)
            if (o == candA || (candB >= 0L && o == candB) || (candC >= 0L && o == candC)) return idx
        }
        for (cand in longArrayOf(candB, candA, candC)) {
            if (cand < 0L) continue
            var lo = 0
            var hi = total - 1
            while (lo <= hi) {
                val mid = (lo + hi) ushr 1
                val mo = videoChunks.offsetAt(mid)
                when {
                    mo == cand -> return mid
                    mo < cand -> lo = mid + 1
                    else -> hi = mid - 1
                }
            }
        }
        return -1
    }

    private fun parseIdx1() {
        if (idx1Offset < 0L || idx1Size < 16L || videoChunks.isEmpty || videoStreamNo < 0) return
        val flags = BooleanArray(videoChunks.size)
        var cursor = 0
        var matched = 0
        var off = 0L
        val block = 16 * 4096
        while (off + 16 <= idx1Size) {
            val b = readBytes(idx1Offset + off, minOf(block.toLong(), idx1Size - off).toInt()) ?: break
            var p = 0
            while (p + 16 <= b.size) {
                if (b[p].toInt() in '0'.code..'9'.code && b[p + 1].toInt() in '0'.code..'9'.code) {
                    val no = (b[p] - '0'.code.toByte()) * 10 + (b[p + 1] - '0'.code.toByte())
                    val s2 = b[p + 2].toInt().toChar().lowercaseChar()
                    val s3 = b[p + 3].toInt().toChar().lowercaseChar()
                    if (no == videoStreamNo && s2 == 'd' && (s3 == 'c' || s3 == 'b')) {
                        val isKey = (le32(b, p + 4) and 0x10) != 0
                        val rawOff = le32(b, p + 8).toLong() and 0xFFFFFFFFL
                        val candAbs = rawOff + 8L
                        val candMovi = if (moviFourCcOffset >= 0L) moviFourCcOffset + rawOff + 8L else -1L
                        val candMoviPayload = if (moviFourCcOffset >= 0L) moviFourCcOffset + 12L + rawOff else -1L
                        val idx = findChunkIndexByOffset(candAbs, candMovi, candMoviPayload, cursor)
                        if (idx >= 0) {
                            flags[idx] = isKey
                            matched++
                            cursor = idx + 1
                        }
                    }
                }
                p += 16
            }
            if (b.size < 16) break
            off += b.size - (b.size % 16)
        }
        /* Retain idx1 keyframe table even for OpenDML AVIX where idx1 only covers the first RIFF AVI chunk */
        if (matched > 0 && flags.any { it }) {
            keyFlags = flags
            keyFlagValidCount = flags.size
        }
    }

    fun isKeyFrame(index: Int): Boolean {
        val kf = keyFlags
        if (kf != null && index in 0 until keyFlagValidCount) {
            return kf[index]
        }
        if (index !in 0 until videoChunks.size) return false
        val sz = videoChunks.sizeAt(index)
        if (sz == 0) return false
        val b = readBytes(videoChunks.offsetAt(index), minOf(sz, 8192)) ?: return false
        return when (videoMimeType) {
            MediaFormat.MIMETYPE_VIDEO_AVC -> {
                var key = false
                var nonKey = false
                forEachStartCode(b) { p ->
                    when (b[p].toInt() and 0x1F) {
                        5, 7 -> key = true
                        1 -> nonKey = true
                    }
                }
                key || (!nonKey && b.size >= 5 && (b[4].toInt() and 0x1F).let { it == 5 || it == 7 })
            }
            MediaFormat.MIMETYPE_VIDEO_HEVC -> {
                var key = false
                forEachStartCode(b) { p -> if (((b[p].toInt() shr 1) and 0x3F) in 16..34) key = true }
                key
            }
            MediaFormat.MIMETYPE_VIDEO_MPEG4 -> {
                var key = false
                var found = false
                forEachStartCode(b) { p ->
                    val code = b[p].toInt() and 0xFF
                    if (code in 0x20..0x2F || code == 0xB0) key = true
                    if (code == 0xB6 && !found && p + 1 < b.size) {
                        found = true
                        if ((b[p + 1].toInt() and 0xC0) == 0) key = true
                    }
                }
                key
            }
            MediaFormat.MIMETYPE_VIDEO_VP8 -> (b[0].toInt() and 1) == 0
            else -> true
        }
    }

    private inline fun forEachStartCode(b: ByteArray, visit: (Int) -> Unit) {
        var i = 0
        while (i + 3 < b.size) {
            if (b[i].toInt() == 0 && b[i + 1].toInt() == 0 && b[i + 2].toInt() == 1) {
                visit(i + 3)
                i += 3
            } else {
                i++
            }
        }
    }

    fun keyFrameAtOrBefore(index: Int): Int {
        var i = index.coerceIn(0, (videoChunks.size - 1).coerceAtLeast(0))
        var guard = 0
        while (i > 0 && !isKeyFrame(i) && guard < 3000) {
            i--
            guard++
        }
        return i
    }

    fun loadSubtitles(): List<EmbeddedSubtitle> {
        val out = ArrayList<EmbeddedSubtitle>()
        for ((n, ts) in textStreams.withIndex()) {
            for (ci in 0 until ts.chunks.size) {
                val b = readBytes(ts.chunks.offsetAt(ci), ts.chunks.sizeAt(ci)) ?: continue
                val parsed = parseGab2(b) ?: continue
                val track = SubtitleTrackParser.parse(parsed.second, parsed.first.takeIf { it.contains('.') }) ?: continue
                val label = ts.name?.takeIf { it.isNotBlank() } ?: parsed.first.takeIf { it.isNotBlank() } ?: "#${n + 1}"
                out.add(EmbeddedSubtitle(label, null, track))
                break
            }
        }
        return out
    }

    private fun parseGab2(b: ByteArray): Pair<String, ByteArray>? {
        if (b.size < 17 || String(b, 0, 4, StandardCharsets.US_ASCII) != "GAB2" || b[4].toInt() != 0 || le16(b, 5) != 2) return null
        val nameSize = le32(b, 7)
        if (nameSize < 0 || 11 + nameSize + 6 > b.size) return null
        val name = String(b, 11, nameSize, Charsets.UTF_16LE).trimEnd('\u0000')
        var p = 11 + nameSize
        p += 2
        val dataSize = le32(b, p)
        p += 4
        if (dataSize <= 0 || p + dataSize > b.size) return null
        return name to b.copyOfRange(p, p + dataSize)
    }

    fun readVideoChunkBytes(index: Int): ByteArray? =
        if (index in 0 until videoChunks.size) readBytes(videoChunks.offsetAt(index), videoChunks.sizeAt(index)) else null

    fun readAudioChunkBytes(st: AudioStream, index: Int): ByteArray? =
        if (index in 0 until st.chunks.size) readBytes(st.chunks.offsetAt(index), st.chunks.sizeAt(index)) else null

    private fun lastNonEmptyAtOrBefore(index: Int): Int {
        var i = index.coerceIn(0, videoChunks.lastIndex)
        while (i > 0 && videoChunks.sizeAt(i) == 0) i--
        return i
    }

    fun decodeVideoFrameAt(frameIndex: Int): Bitmap? {
        if (videoChunks.isEmpty) return null
        val idx = lastNonEmptyAtOrBefore(frameIndex)
        val bytes = readVideoChunkBytes(idx) ?: return null

        val mime = videoMimeType
        if (mime == null || mime == "video/mjpeg") {
            val decoded = BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
            if (decoded != null) return decoded
        }

        val pixelCount = width * height
        if ((mime == null || videoFourCc.isEmpty() || videoFourCc == "DIB" || videoFourCc == "RGB") &&
            width in 16..4096 && height in 16..4096 && bytes.size >= pixelCount * 3
        ) {
            val pixels = IntArray(pixelCount)
            val bpp = if (bytes.size >= pixelCount * 4) 4 else 3
            val stride = ((width * bpp + 3) / 4) * 4
            for (y in 0 until height) {
                val srcY = if (isTopDownDib) y else (height - 1 - y)
                val srcRow = srcY * stride
                val dstRow = y * width
                for (x in 0 until width) {
                    val p = srcRow + x * bpp
                    if (p + 2 >= bytes.size) break
                    val b = bytes[p].toInt() and 0xFF
                    val g = bytes[p + 1].toInt() and 0xFF
                    val r = bytes[p + 2].toInt() and 0xFF
                    pixels[dstRow + x] = Color.rgb(r, g, b)
                }
            }
            return Bitmap.createBitmap(pixels, width, height, Bitmap.Config.ARGB_8888)
        }

        if (mime != null && mime != "video/mjpeg") return decodeCompressedFrameViaMediaCodec(mime, frameIndex)
        return null
    }

    fun videoFormat(): MediaFormat? {
        val mime = videoMimeType ?: return null
        if (mime == "video/mjpeg") return null
        val format = MediaFormat.createVideoFormat(mime, width, height)
        val maxChunk = videoChunks.maxSize()
        format.setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, (maxChunk + 4096).coerceAtLeast(64 * 1024))
        val extra = videoCodecExtraData
        val avcc = avcConfig()
        val hvcc = hevcConfig()
        if (avcc != null) {
            format.setByteBuffer("csd-0", ByteBuffer.wrap(avcc.first))
            format.setByteBuffer("csd-1", ByteBuffer.wrap(avcc.second))
        } else if (hvcc != null) {
            format.setByteBuffer("csd-0", ByteBuffer.wrap(hvcc))
        } else if (extra != null && extra.isNotEmpty() && mime != MediaFormat.MIMETYPE_VIDEO_AVC && mime != MediaFormat.MIMETYPE_VIDEO_HEVC) {
            format.setByteBuffer("csd-0", ByteBuffer.wrap(extra))
        } else if (extra != null && extra.size > 4 && extra[0].toInt() == 0 && extra[1].toInt() == 0) {
            format.setByteBuffer("csd-0", ByteBuffer.wrap(extra))
        } else {
            inBandConfig?.let { cfg -> cfg.forEachIndexed { i, b -> format.setByteBuffer("csd-$i", ByteBuffer.wrap(b)) } }
        }
        return format
    }

    private val inBandConfig: List<ByteArray>? by lazy {
        val mime = videoMimeType
        if (mime != MediaFormat.MIMETYPE_VIDEO_AVC && mime != MediaFormat.MIMETYPE_VIDEO_HEVC && mime != MediaFormat.MIMETYPE_VIDEO_MPEG4) return@lazy null
        for (k in 0 until minOf(videoChunks.size, 30)) {
            if (videoChunks.sizeAt(k) == 0) continue
            val b = toAnnexB(readVideoChunkBytes(k) ?: continue)
            val starts = ArrayList<Int>()
            forEachStartCode(b) { starts.add(it) }
            if (starts.isEmpty()) continue
            fun unit(i: Int): ByteArray {
                val from = starts[i]
                var to = if (i + 1 < starts.size) starts[i + 1] - 3 else b.size
                while (to > from && b[to - 1].toInt() == 0) to--
                return byteArrayOf(0, 0, 0, 1) + b.copyOfRange(from, to)
            }
            when (mime) {
                MediaFormat.MIMETYPE_VIDEO_AVC -> {
                    val sps = starts.indices.firstOrNull { (b[starts[it]].toInt() and 0x1F) == 7 } ?: continue
                    val pps = starts.indices.firstOrNull { (b[starts[it]].toInt() and 0x1F) == 8 } ?: continue
                    return@lazy listOf(unit(sps), unit(pps))
                }
                MediaFormat.MIMETYPE_VIDEO_HEVC -> {
                    val parts = starts.indices.filter { ((b[starts[it]].toInt() shr 1) and 0x3F) in 32..34 }
                    if (parts.size < 3) continue
                    return@lazy listOf(parts.fold(ByteArray(0)) { acc, i -> acc + unit(i) })
                }
                else -> {
                    val vop = starts.firstOrNull { (b[it].toInt() and 0xFF) == 0xB6 } ?: continue
                    if (starts.none { (b[it].toInt() and 0xFF) in 0x20..0x2F }) continue
                    val from = starts.first() - 3
                    return@lazy listOf(b.copyOfRange(from.coerceAtLeast(0), vop - 3))
                }
            }
        }
        null
    }

    val nalLengthSize: Int by lazy {
        val e = videoCodecExtraData
        when {
            videoMimeType == MediaFormat.MIMETYPE_VIDEO_AVC && e != null && e.size >= 7 && e[0].toInt() == 1 ->
                (e[4].toInt() and 3) + 1
            videoMimeType == MediaFormat.MIMETYPE_VIDEO_HEVC && e != null && e.size >= 23 && e[0].toInt() == 1 ->
                (e[21].toInt() and 3) + 1
            else -> 0
        }
    }

    private fun avcConfig(): Pair<ByteArray, ByteArray>? {
        if (videoMimeType != MediaFormat.MIMETYPE_VIDEO_AVC || nalLengthSize == 0) return null
        val e = videoCodecExtraData ?: return null
        return try {
            val sps = ByteArrayOutputStream()
            val pps = ByteArrayOutputStream()
            var p = 5
            val nSps = e[p++].toInt() and 0x1F
            repeat(nSps) {
                val len = ((e[p].toInt() and 0xFF) shl 8) or (e[p + 1].toInt() and 0xFF)
                p += 2
                sps.write(byteArrayOf(0, 0, 0, 1))
                sps.write(e, p, len)
                p += len
            }
            val nPps = e[p++].toInt() and 0xFF
            repeat(nPps) {
                val len = ((e[p].toInt() and 0xFF) shl 8) or (e[p + 1].toInt() and 0xFF)
                p += 2
                pps.write(byteArrayOf(0, 0, 0, 1))
                pps.write(e, p, len)
                p += len
            }
            sps.toByteArray() to pps.toByteArray()
        } catch (_: Throwable) {
            null
        }
    }

    private fun hevcConfig(): ByteArray? {
        if (videoMimeType != MediaFormat.MIMETYPE_VIDEO_HEVC || nalLengthSize == 0) return null
        val e = videoCodecExtraData ?: return null
        if (e.size < 23) return null
        return try {
            val out = ByteArrayOutputStream()
            val numArrays = e[22].toInt() and 0xFF
            var p = 23
            repeat(numArrays) {
                if (p + 3 > e.size) return out.toByteArray().takeIf { it.isNotEmpty() }
                p++ // array_completeness + NAL_unit_type
                val numNalus = ((e[p].toInt() and 0xFF) shl 8) or (e[p + 1].toInt() and 0xFF)
                p += 2
                repeat(numNalus) {
                    if (p + 2 > e.size) return out.toByteArray().takeIf { it.isNotEmpty() }
                    val naluLen = ((e[p].toInt() and 0xFF) shl 8) or (e[p + 1].toInt() and 0xFF)
                    p += 2
                    if (naluLen <= 0 || p + naluLen > e.size) return out.toByteArray().takeIf { it.isNotEmpty() }
                    out.write(byteArrayOf(0, 0, 0, 1))
                    out.write(e, p, naluLen)
                    p += naluLen
                }
            }
            out.toByteArray().takeIf { it.isNotEmpty() }
        } catch (_: Throwable) {
            null
        }
    }

    fun toAnnexB(data: ByteArray): ByteArray {
        val n = nalLengthSize
        if (n == 0 || data.size < n) return data
        if (data.size >= 4 && data[0].toInt() == 0 && data[1].toInt() == 0 && (data[2].toInt() == 1 || data[2].toInt() == 0 && data[3].toInt() == 1)) return data
        val out = ByteArrayOutputStream(data.size + 16)
        var p = 0
        while (p + n <= data.size) {
            var len = 0
            for (k in 0 until n) len = (len shl 8) or (data[p + k].toInt() and 0xFF)
            p += n
            if (len <= 0 || p + len > data.size) break
            out.write(byteArrayOf(0, 0, 0, 1))
            out.write(data, p, len)
            p += len
        }
        return out.toByteArray()
    }

    private fun decodeCompressedFrameViaMediaCodec(mime: String, targetFrameIndex: Int): Bitmap? {
        var codec: MediaCodec? = null
        return try {
            val format = videoFormat() ?: return null
            codec = MediaCodec.createDecoderByType(mime)
            codec.configure(format, null, null, 0)
            codec.start()

            val info = MediaCodec.BufferInfo()
            val target = targetFrameIndex.coerceIn(0, videoChunks.lastIndex)
            val targetUs = target * frameDurationUs
            var idx = keyFrameAtOrBefore(target)
            var inputDone = false
            var result: Bitmap? = null
            var spins = 0
            while (result == null && spins < 2000) {
                spins++
                if (!inputDone) {
                    val inIdx = codec.dequeueInputBuffer(10_000L)
                    if (inIdx >= 0) {
                        var queued = false
                        while (idx < videoChunks.size && !queued) {
                            val sz = videoChunks.sizeAt(idx)
                            val pts = idx * frameDurationUs
                            val chunkBytes = if (sz > 0) readVideoChunkBytes(idx) else null
                            idx++
                            if (chunkBytes == null) continue
                            val bytes = toAnnexB(chunkBytes)
                            val inBuf = codec.getInputBuffer(inIdx) ?: break
                            if (bytes.size > inBuf.capacity()) continue
                            inBuf.clear()
                            inBuf.put(bytes)
                            codec.queueInputBuffer(inIdx, 0, bytes.size, pts, 0)
                            queued = true
                        }
                        if (!queued) {
                            codec.queueInputBuffer(inIdx, 0, 0, 0L, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                            inputDone = true
                        }
                    }
                }
                val outIdx = codec.dequeueOutputBuffer(info, 10_000L)
                if (outIdx >= 0) {
                    val eos = (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0
                    if (info.presentationTimeUs >= targetUs - 1000L || eos) {
                        val image = try { codec.getOutputImage(outIdx) } catch (_: Throwable) { null }
                        result = if (image != null) {
                            try { yuv420ImageToBitmap(image) } finally { image.close() }
                        } else null
                    }
                    codec.releaseOutputBuffer(outIdx, false)
                    if (eos) break
                }
            }
            result
        } catch (_: Throwable) {
            null
        } finally {
            try { codec?.stop() } catch (_: Throwable) {}
            try { codec?.release() } catch (_: Throwable) {}
        }
    }

    private fun yuv420ImageToBitmap(image: android.media.Image): Bitmap? {
        val crop = image.cropRect
        val left = crop.left.coerceIn(0, image.width - 1)
        val top = crop.top.coerceIn(0, image.height - 1)
        val w = crop.width().coerceIn(1, image.width - left)
        val h = crop.height().coerceIn(1, image.height - top)
        val planes = image.planes
        if (planes.size < 3) return null
        val yBuf = planes[0].buffer
        val uBuf = planes[1].buffer
        val vBuf = planes[2].buffer
        val yRowStride = planes[0].rowStride
        val yPixelStride = planes[0].pixelStride
        val uRowStride = planes[1].rowStride
        val uPixelStride = planes[1].pixelStride
        val vRowStride = planes[2].rowStride
        val vPixelStride = planes[2].pixelStride

        val pixels = IntArray(w * h)
        for (yy in 0 until h) {
            val imgY = top + yy
            val yRow = imgY * yRowStride
            val uRow = (imgY shr 1) * uRowStride
            val vRow = (imgY shr 1) * vRowStride
            val outRow = yy * w
            for (xx in 0 until w) {
                val imgX = left + xx
                val yVal = (yBuf.get(yRow + imgX * yPixelStride).toInt() and 0xFF)
                val chromaX = imgX shr 1
                val uVal = (uBuf.get(uRow + chromaX * uPixelStride).toInt() and 0xFF) - 128
                val vVal = (vBuf.get(vRow + chromaX * vPixelStride).toInt() and 0xFF) - 128

                val r = (yVal + 1.370705f * vVal).toInt().coerceIn(0, 255)
                val g = (yVal - 0.337633f * uVal - 0.698001f * vVal).toInt().coerceIn(0, 255)
                val b = (yVal + 1.732446f * uVal).toInt().coerceIn(0, 255)
                pixels[outRow + xx] = Color.rgb(r, g, b)
            }
        }
        return Bitmap.createBitmap(pixels, w, h, Bitmap.Config.ARGB_8888)
    }

    internal fun snapshotAudioStreams(): List<AudioStream> = audioStreams
    internal fun snapshotTextStreams(): List<TextStream> = textStreams
}

/**
 * Serializes a parsed [AviDemuxer] chunk index and stream metadata inside isolated `:render`
 * for zero-leak `PROT_READ` `SharedMemory` transfer to `:app`.
 */
object AviIndexCodec {
    private const val MAGIC = 0x46415649 // "FAVI"
    private const val VERSION = 1

    internal fun encode(demux: AviDemuxer): ByteArray {
        val bos = ByteArrayOutputStream(8192)
        val out = DataOutputStream(bos)
        out.writeInt(MAGIC)
        out.writeInt(VERSION)
        out.writeBoolean(demux.isValidAvi)
        out.writeInt(demux.width)
        out.writeInt(demux.height)
        out.writeBoolean(demux.isTopDownDib)
        out.writeLong(demux.frameDurationUs)
        out.writeInt(demux.totalDurationMs)
        writeStr(out, demux.videoFourCc)
        writeStr(out, demux.videoMimeType ?: "")
        writeBytes(out, demux.videoCodecExtraData)

        writeChunkTable(out, demux.videoChunks)
        val kf = demux.keyFlags
        if (kf != null && demux.keyFlagValidCount > 0) {
            out.writeInt(demux.keyFlagValidCount)
            for (i in 0 until demux.keyFlagValidCount) {
                out.writeBoolean(kf[i])
            }
        } else {
            out.writeInt(0)
        }

        val audio = demux.snapshotAudioStreams()
        out.writeInt(audio.size)
        for (st in audio) {
            out.writeInt(st.streamNo)
            out.writeInt(st.formatTag)
            writeStr(out, st.mimeType ?: "")
            out.writeInt(st.sampleRate)
            out.writeInt(st.channels)
            out.writeInt(st.bitsPerSample)
            out.writeInt(st.byteRate)
            out.writeInt(st.blockAlign)
            out.writeLong(st.scale)
            out.writeLong(st.rate)
            out.writeInt(st.sampleSize)
            writeBytes(out, st.extra)
            writeStr(out, st.name ?: "")
            writeChunkTable(out, st.chunks)
        }

        val text = demux.snapshotTextStreams()
        out.writeInt(text.size)
        for (ts in text) {
            out.writeInt(ts.streamNo)
            writeStr(out, ts.name ?: "")
            writeChunkTable(out, ts.chunks)
        }

        out.flush()
        return bos.toByteArray()
    }

    internal fun decode(source: ZeroCacheReadableSource, bytes: ByteArray): AviDemuxer? {
        if (bytes.size < 20) return null
        return try {
            val inp = DataInputStream(ByteArrayInputStream(bytes))
            if (inp.readInt() != MAGIC || inp.readInt() != VERSION) return null
            val valid = inp.readBoolean()
            val d = AviDemuxer(source, skipParse = valid)
            d.width = inp.readInt()
            d.height = inp.readInt()
            d.isTopDownDib = inp.readBoolean()
            d.frameDurationUs = inp.readLong()
            d.totalDurationMs = inp.readInt()
            d.videoFourCc = readStr(inp) ?: return null
            d.videoMimeType = readStr(inp)?.takeIf { it.isNotEmpty() }
            d.videoCodecExtraData = readBytes(inp)

            readChunkTable(inp, d.videoChunks)
            val kfCount = inp.readInt()
            if (kfCount > 0 && kfCount <= d.videoChunks.size) {
                val flags = BooleanArray(kfCount) { inp.readBoolean() }
                d.keyFlags = flags
                d.keyFlagValidCount = kfCount
            }

            val audioCount = inp.readInt().coerceIn(0, 64)
            repeat(audioCount) {
                val st = AviDemuxer.AudioStream(inp.readInt())
                st.formatTag = inp.readInt()
                st.mimeType = readStr(inp)?.takeIf { it.isNotEmpty() }
                st.sampleRate = inp.readInt()
                st.channels = inp.readInt()
                st.bitsPerSample = inp.readInt()
                st.byteRate = inp.readInt()
                st.blockAlign = inp.readInt()
                st.scale = inp.readLong()
                st.rate = inp.readLong()
                st.sampleSize = inp.readInt()
                st.extra = readBytes(inp)
                st.name = readStr(inp)?.takeIf { it.isNotEmpty() }
                readChunkTable(inp, st.chunks)
                d.audioStreams.add(st)
            }

            val textCount = inp.readInt().coerceIn(0, 64)
            repeat(textCount) {
                val ts = AviDemuxer.TextStream(inp.readInt())
                ts.name = readStr(inp)?.takeIf { it.isNotEmpty() }
                readChunkTable(inp, ts.chunks)
                d.textStreams.add(ts)
            }
            d
        } catch (_: Throwable) {
            null
        }
    }

    private fun writeChunkTable(out: DataOutputStream, table: AviChunkTable) {
        val offs = table.copyOffsets()
        val szs = table.copySizes()
        out.writeInt(offs.size)
        for (i in offs.indices) {
            out.writeLong(offs[i])
            out.writeInt(szs[i])
        }
    }

    private fun readChunkTable(inp: DataInputStream, table: AviChunkTable) {
        val count = inp.readInt().coerceIn(0, 1_500_000)
        val offs = LongArray(count)
        val szs = IntArray(count)
        for (i in 0 until count) {
            offs[i] = inp.readLong()
            szs[i] = inp.readInt()
        }
        table.setAll(offs, szs)
    }

    private fun writeStr(out: DataOutputStream, value: String) {
        val b = value.toByteArray(StandardCharsets.UTF_8)
        out.writeInt(b.size)
        if (b.isNotEmpty()) out.write(b)
    }

    private fun readStr(inp: DataInputStream): String? {
        val len = inp.readInt()
        if (len < 0 || len > 1024 * 1024) return null
        if (len == 0) return ""
        val b = ByteArray(len)
        inp.readFully(b)
        return String(b, StandardCharsets.UTF_8)
    }

    private fun writeBytes(out: DataOutputStream, bytes: ByteArray?) {
        if (bytes == null) {
            out.writeInt(-1)
        } else {
            out.writeInt(bytes.size)
            if (bytes.isNotEmpty()) out.write(bytes)
        }
    }

    private fun readBytes(inp: DataInputStream): ByteArray? {
        val len = inp.readInt()
        if (len < 0) return null
        if (len > 4 * 1024 * 1024) return null
        if (len == 0) return ByteArray(0)
        val b = ByteArray(len)
        inp.readFully(b)
        return b
    }
}
