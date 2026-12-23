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

import java.io.ByteArrayOutputStream
import java.util.zip.Inflater

object MatroskaSubtitleExtractor {
    private const val ID_EBML = 0x1A45DFA3L
    private const val ID_SEGMENT = 0x18538067L
    private const val ID_SEEK_HEAD = 0x114D9B74L
    private const val ID_SEEK = 0x4DBBL
    private const val ID_SEEK_ID = 0x53ABL
    private const val ID_SEEK_POSITION = 0x53ACL
    private const val ID_INFO = 0x1549A966L
    private const val ID_TIMECODE_SCALE = 0x2AD7B1L
    private const val ID_TRACKS = 0x1654AE6BL
    private const val ID_TRACK_ENTRY = 0xAEL
    private const val ID_TRACK_NUMBER = 0xD7L
    private const val ID_TRACK_TYPE = 0x83L
    private const val ID_CODEC_ID = 0x86L
    private const val ID_CODEC_PRIVATE = 0x63A2L
    private const val ID_LANGUAGE = 0x22B59CL
    private const val ID_LANGUAGE_BCP47 = 0x22B59DL
    private const val ID_NAME = 0x536EL
    private const val ID_FLAG_DEFAULT = 0x88L
    private const val ID_FLAG_FORCED = 0x55AAL
    private const val ID_AUDIO = 0xE1L
    private const val ID_CHANNELS = 0x9FL
    private const val ID_CONTENT_ENCODINGS = 0x6D80L
    private const val ID_CONTENT_ENCODING = 0x6240L
    private const val ID_CONTENT_COMPRESSION = 0x5034L
    private const val ID_COMP_ALGO = 0x4254L
    private const val ID_COMP_SETTINGS = 0x4255L
    private const val ID_CLUSTER = 0x1F43B675L
    private const val ID_CLUSTER_TIMECODE = 0xE7L
    private const val ID_SIMPLE_BLOCK = 0xA3L
    private const val ID_BLOCK_GROUP = 0xA0L
    private const val ID_BLOCK = 0xA1L
    private const val ID_BLOCK_DURATION = 0x9BL

    private const val MAX_SINGLE_BLOCK_BYTES = 4 * 1024 * 1024
    private const val MAX_TOTAL_SAMPLE_BYTES = 32 * 1024 * 1024
    private const val MAX_CODEC_PRIVATE_BYTES = 1 * 1024 * 1024
    private const val MAX_TRACK_ENTRIES = 512
    private const val MAX_TRACK_ELEMENTS = 8_192
    private const val MAX_TRACK_WALK_DEPTH = 6
    private const val MAX_TRACKS_SCAN_BYTES = 4L * 1024L * 1024L

    fun interface Reader {
        fun read(offset: Long, dst: ByteArray, dstOffset: Int, len: Int): Int
    }

    data class AudioTrackMeta(
        val trackNumber: Long,
        val name: String?,
        val language: String?,
        val channels: Int,
        val isDefault: Boolean
    )

    private class Track(val number: Long) {
        var trackType = -1L
        var codec = ""
        var codecPrivate: ByteArray? = null
        var language: String? = "eng"
        var name: String? = null
        var channels = 0
        var flagDefault = true
        var flagForced = false
        var compAlgo = -1
        var compSettings: ByteArray? = null
        var isSubtitle = false
        val samples = ArrayList<Triple<Long, Long, ByteArray>>()
    }

    fun isMatroska(head: ByteArray): Boolean =
        head.size >= 4 && (head[0].toInt() and 0xFF) == 0x1A && (head[1].toInt() and 0xFF) == 0x45 &&
            (head[2].toInt() and 0xFF) == 0xDF && (head[3].toInt() and 0xFF) == 0xA3

    private class Cursor(private val reader: Reader, val size: Long) {
        private val buf = ByteArray(12)
        private val cache = ByteArray(16384)
        private var cacheStart = -1L
        private var cacheLen = 0

        private fun readCachedByte(pos: Long): Int {
            if (pos < 0L || pos >= size) return -1
            if (cacheStart < 0L || pos < cacheStart || pos >= cacheStart + cacheLen) {
                val toRead = minOf(cache.size.toLong(), size - pos).toInt()
                if (toRead <= 0) return -1
                val r = reader.read(pos, cache, 0, toRead)
                if (r <= 0) return -1
                cacheStart = pos
                cacheLen = r
            }
            return cache[(pos - cacheStart).toInt()].toInt() and 0xFF
        }

        private fun readCachedRange(pos: Long, dst: ByteArray, len: Int): Int {
            var done = 0
            while (done < len) {
                val cur = pos + done
                if (cur >= size) break
                if (cacheStart in 0L..cur && cur < cacheStart + cacheLen) {
                    val off = (cur - cacheStart).toInt()
                    val avail = minOf(cacheLen - off, len - done)
                    System.arraycopy(cache, off, dst, done, avail)
                    done += avail
                } else {
                    val firstByte = readCachedByte(cur)
                    if (firstByte < 0) break
                    dst[done++] = firstByte.toByte()
                }
            }
            return done
        }

        fun readId(pos: Long): Pair<Long, Int>? {
            val first = readCachedByte(pos)
            if (first < 0) return null
            val len = Integer.numberOfLeadingZeros(first) - 23
            if (len !in 1..4) return null
            buf[0] = first.toByte()
            if (len > 1) {
                for (i in 1 until len) {
                    val b = readCachedByte(pos + i)
                    if (b < 0) return null
                    buf[i] = b.toByte()
                }
            }
            var v = 0L
            for (i in 0 until len) v = (v shl 8) or (buf[i].toLong() and 0xFF)
            return v to len
        }

        fun readSize(pos: Long): Pair<Long, Int>? {
            val first = readCachedByte(pos)
            if (first <= 0) return null
            val len = Integer.numberOfLeadingZeros(first) - 23
            if (len !in 1..8) return null
            buf[0] = first.toByte()
            if (len > 1) {
                for (i in 1 until len) {
                    val b = readCachedByte(pos + i)
                    if (b < 0) return null
                    buf[i] = b.toByte()
                }
            }
            var v = (first and (0xFF ushr len)).toLong()
            var allOnes = v == (0xFF ushr len).toLong()
            for (i in 1 until len) {
                val b = buf[i].toLong() and 0xFF
                if (b != 0xFFL) allOnes = false
                v = (v shl 8) or b
            }
            return (if (allOnes) -1L else v) to len
        }

        fun bytes(pos: Long, lenLong: Long, maxAllowed: Int = MAX_SINGLE_BLOCK_BYTES): ByteArray? {
            if (lenLong < 0L || lenLong > maxAllowed.toLong() || pos + lenLong > size) return null
            val len = lenLong.toInt()
            val out = ByteArray(len)
            if (len <= cache.size / 2) {
                return if (readCachedRange(pos, out, len) == len) out else null
            }
            var done = 0
            while (done < len) {
                val r = reader.read(pos + done, out, done, len - done)
                if (r <= 0) return null
                done += r
            }
            return out
        }
    }

    private fun uint(b: ByteArray): Long {
        var v = 0L
        for (x in b) v = (v shl 8) or (x.toLong() and 0xFF)
        return v
    }

    /**
     * Fast header-only Matroska track metadata reader (Audio TrackType == 2).
     * Parses only `SeekHead` / `Tracks` and stops immediately before any `Cluster` (zero cluster scan).
     */
    fun readAudioTrackMetadata(reader: Reader, size: Long): List<AudioTrackMeta> {
        val c = Cursor(reader, size)
        val head = c.bytes(0, minOf(4L, size)) ?: return emptyList()
        if (!isMatroska(head)) return emptyList()
        val tracks = HashMap<Long, Track>()
        var tracksParsed = false
        var segmentDataOffset = -1L
        var pos = 0L
        var end = size
        var steps = 0

        fun tryParseTracksAtOffset(targetOffset: Long): Boolean {
            if (targetOffset < 0L || targetOffset >= end) return false
            val (tid, til) = c.readId(targetOffset) ?: return false
            if (tid != ID_TRACKS) return false
            val (tsz, tsl) = c.readSize(targetOffset + til) ?: return false
            val tData = targetOffset + til + tsl
            val tEnd = if (tsz < 0L) end else minOf(end, tData + tsz)
            parseTracks(c, tData, tEnd, tracks) { false }
            tracksParsed = true
            return true
        }

        while (pos < end && !tracksParsed && steps++ < 4096) {
            val (id, idLen) = c.readId(pos) ?: break
            val (sz, szLen) = c.readSize(pos + idLen) ?: break
            val data = pos + idLen + szLen
            val elemEnd = if (sz < 0L) end else minOf(end, data + sz)
            when (id) {
                ID_EBML -> pos = elemEnd
                ID_SEGMENT -> {
                    segmentDataOffset = data
                    end = elemEnd
                    pos = data
                }
                ID_SEEK_HEAD -> {
                    if (segmentDataOffset >= 0L) {
                        var sp = data
                        var seekSteps = 0
                        while (sp < elemEnd && seekSteps++ < 1024) {
                            val (sid, sil) = c.readId(sp) ?: break
                            val (ssz, ssl) = c.readSize(sp + sil) ?: break
                            if (ssz < 0L) break
                            val sData = sp + sil + ssl
                            val sEnd = minOf(elemEnd, sData + ssz)
                            if (sEnd <= sp) break
                            if (sid == ID_SEEK) {
                                var seekId = -1L
                                var seekPos = -1L
                                var ep = sData
                                var entrySteps = 0
                                while (ep < sEnd && entrySteps++ < 64) {
                                    val (eid, eil) = c.readId(ep) ?: break
                                    val (esz, esl) = c.readSize(ep + eil) ?: break
                                    if (esz < 0L) break
                                    val eData = ep + eil + esl
                                    val eNext = eData + esz
                                    if (eNext <= ep) break
                                    when (eid) {
                                        ID_SEEK_ID -> if (esz in 0L..4L) c.bytes(eData, esz)?.let { seekId = uint(it) }
                                        ID_SEEK_POSITION -> if (esz in 0L..8L) c.bytes(eData, esz)?.let { seekPos = uint(it) }
                                    }
                                    ep = eNext
                                }
                                if (seekId == ID_TRACKS && seekPos >= 0L) {
                                    if (tryParseTracksAtOffset(segmentDataOffset + seekPos)) break
                                }
                            }
                            sp = sEnd
                        }
                    }
                    pos = elemEnd
                }
                ID_TRACKS -> {
                    parseTracks(c, data, elemEnd, tracks) { false }
                    tracksParsed = true
                }
                ID_CLUSTER -> break // Never scan video/audio clusters during fast header probe
                else -> {
                    if (sz < 0L) break
                    pos = elemEnd
                }
            }
        }
        return tracks.values
            .filter { it.trackType == 2L }
            .sortedBy { it.number }
            .map { t ->
                AudioTrackMeta(
                    trackNumber = t.number,
                    name = t.name?.takeIf { it.isNotBlank() },
                    language = t.language,
                    channels = t.channels,
                    isDefault = t.flagDefault
                )
            }
    }

    fun read(
        reader: Reader,
        size: Long,
        maxBlocks: Int = 20_000_000,
        isCancelled: () -> Boolean = { false }
    ): List<EmbeddedSubtitle> {
        val c = Cursor(reader, size)
        val head = c.bytes(0, minOf(4L, size)) ?: return emptyList()
        if (!isMatroska(head)) return emptyList()
        var timecodeScale = 1_000_000L
        val tracks = HashMap<Long, Track>()
        var tracksParsed = false
        var segmentDataOffset = -1L
        var clusterTc = 0L
        var pos = 0L
        var end = size
        var blocks = 0
        var subtitleBlocks = 0
        val maxSubtitleBlocks = 500_000
        var iterations = 0
        val totalSampleBytes = IntArray(1)

        fun tryParseTracksAtOffset(targetOffset: Long): Boolean {
            if (targetOffset < 0L || targetOffset >= end) return false
            val (tid, til) = c.readId(targetOffset) ?: return false
            if (tid != ID_TRACKS) return false
            val (tsz, tsl) = c.readSize(targetOffset + til) ?: return false
            val tData = targetOffset + til + tsl
            val tEnd = if (tsz < 0L) end else minOf(end, tData + tsz)
            parseTracks(c, tData, tEnd, tracks, isCancelled)
            tracksParsed = true
            return true
        }

        fun findAndParseTracksBeforeClusters(scanStart: Long): Boolean {
            var p = scanStart
            var steps = 0
            while (p < end && steps < 100_000) {
                if ((steps++ and 0xFF) == 0 && isCancelled()) return false
                val (cid, cil) = c.readId(p) ?: break
                val (csz, csl) = c.readSize(p + cil) ?: break
                val cData = p + cil + csl
                if (cid == ID_TRACKS) {
                    val cEnd = if (csz < 0L) end else minOf(end, cData + csz)
                    parseTracks(c, cData, cEnd, tracks, isCancelled)
                    tracksParsed = true
                    return true
                }
                if (csz < 0L) break
                p = minOf(end, cData + csz)
            }
            tracksParsed = true
            return false
        }

        while (pos < end && blocks < maxBlocks && subtitleBlocks < maxSubtitleBlocks && totalSampleBytes[0] < MAX_TOTAL_SAMPLE_BYTES) {
            if ((iterations++ and 0xFF) == 0 && isCancelled()) return emptyList()
            val (id, idLen) = c.readId(pos) ?: break
            val (sz, szLen) = c.readSize(pos + idLen) ?: break
            val data = pos + idLen + szLen
            val elemEnd = if (sz < 0L) end else minOf(end, data + sz)
            when (id) {
                ID_EBML -> pos = elemEnd
                ID_SEGMENT -> {
                    segmentDataOffset = data
                    end = elemEnd
                    pos = data
                }
                ID_SEEK_HEAD -> {
                    if (!tracksParsed && segmentDataOffset >= 0L) {
                        var sp = data
                        while (sp < elemEnd) {
                            if (isCancelled()) return emptyList()
                            val (sid, sil) = c.readId(sp) ?: break
                            val (ssz, ssl) = c.readSize(sp + sil) ?: break
                            if (ssz < 0L) break
                            val sData = sp + sil + ssl
                            val sEnd = minOf(elemEnd, sData + ssz)
                            if (sid == ID_SEEK) {
                                var seekId = -1L
                                var seekPos = -1L
                                var ep = sData
                                while (ep < sEnd) {
                                    val (eid, eil) = c.readId(ep) ?: break
                                    val (esz, esl) = c.readSize(ep + eil) ?: break
                                    if (esz < 0L) break
                                    val eData = ep + eil + esl
                                    when (eid) {
                                        ID_SEEK_ID -> if (esz in 0L..4L) c.bytes(eData, esz)?.let { seekId = uint(it) }
                                        ID_SEEK_POSITION -> if (esz in 0L..8L) c.bytes(eData, esz)?.let { seekPos = uint(it) }
                                    }
                                    ep = eData + esz
                                }
                                if (seekId == ID_TRACKS && seekPos >= 0L) {
                                    if (tryParseTracksAtOffset(segmentDataOffset + seekPos) && tracks.values.none { it.isSubtitle }) {
                                        return emptyList()
                                    }
                                    break
                                }
                            }
                            sp = sEnd
                        }
                    }
                    pos = elemEnd
                }
                ID_INFO -> {
                    var p = data
                    while (p < elemEnd) {
                        val (cid, cl) = c.readId(p) ?: break
                        val (cs, csl) = c.readSize(p + cl) ?: break
                        if (cs < 0L) break
                        if (cid == ID_TIMECODE_SCALE && cs in 1L..8L) {
                            c.bytes(p + cl + csl, cs)?.let {
                                val v = uint(it)
                                if (v in 1L..1_000_000_000L) timecodeScale = v
                            }
                        }
                        p += cl + csl + cs
                    }
                    pos = elemEnd
                }
                ID_TRACKS -> {
                    if (!tracksParsed) {
                        parseTracks(c, data, elemEnd, tracks, isCancelled)
                        tracksParsed = true
                    }
                    if (tracks.values.none { it.isSubtitle }) return emptyList()
                    pos = elemEnd
                }
                ID_CLUSTER -> {
                    if (!tracksParsed) {
                        findAndParseTracksBeforeClusters(pos)
                    }
                    if (tracks.values.none { it.isSubtitle }) return emptyList()
                    pos = data
                }
                ID_CLUSTER_TIMECODE -> {
                    if (sz in 0L..8L) c.bytes(data, sz)?.let { clusterTc = uint(it) }
                    pos = elemEnd
                }
                ID_SIMPLE_BLOCK -> {
                    blocks++
                    if (handleBlock(c, data, sz, clusterTc, -1L, timecodeScale, tracks, totalSampleBytes)) subtitleBlocks++
                    pos = elemEnd
                }
                ID_BLOCK_GROUP -> {
                    blocks++
                    var blockPos = -1L
                    var blockSize = 0L
                    var duration = -1L
                    var p = data
                    while (p < elemEnd) {
                        if (isCancelled()) return emptyList()
                        val (cid, cl) = c.readId(p) ?: break
                        val (cs, csl) = c.readSize(p + cl) ?: break
                        if (cs < 0L) break
                        when (cid) {
                            ID_BLOCK -> {
                                blockPos = p + cl + csl
                                blockSize = cs
                            }
                            ID_BLOCK_DURATION -> if (cs in 1L..8L) c.bytes(p + cl + csl, cs)?.let { duration = uint(it) }
                        }
                        p += cl + csl + cs
                    }
                    if (blockPos >= 0L && handleBlock(c, blockPos, blockSize, clusterTc, duration, timecodeScale, tracks, totalSampleBytes)) {
                        subtitleBlocks++
                    }
                    pos = elemEnd
                }
                else -> {
                    if (sz < 0L) break
                    pos = elemEnd
                }
            }
        }
        val out = ArrayList<EmbeddedSubtitle>()
        var n = 0
        for (t in tracks.values.sortedBy { it.number }) {
            if (!t.isSubtitle) continue
            n++
            val track = when {
                t.codec == "S_HDMV/PGS" || t.codec == "S_VOBSUB" || t.codec == "S_DVBSUB" ->
                    GraphicalSubtitleDecoder.decodeTrack(t.codec, t.samples, t.codecPrivate)
                else -> {
                    val mime = when {
                        t.codec.startsWith("S_TEXT/ASS") || t.codec.startsWith("S_TEXT/SSA") || t.codec == "S_ASS" || t.codec == "S_SSA" -> "text/x-ssa"
                        t.codec.startsWith("S_TEXT/WEBVTT") -> "text/plain"
                        else -> "application/x-subrip"
                    }
                    SubtitleTrackParser.fromTimedSamples(mime, t.samples)
                }
            } ?: continue
            out.add(
                EmbeddedSubtitle(
                    label = t.name?.takeIf { it.isNotBlank() } ?: "#$n",
                    language = t.language,
                    track = track,
                    isDefault = t.flagDefault,
                    isForced = t.flagForced
                )
            )
        }
        return out
    }

    private fun parseTracks(
        c: Cursor,
        start: Long,
        end: Long,
        tracks: HashMap<Long, Track>,
        isCancelled: () -> Boolean
    ) {
        val boundedEnd = minOf(end, start + MAX_TRACKS_SCAN_BYTES)
        var p = start
        var steps = 0
        while (p < boundedEnd && steps++ < MAX_TRACK_ELEMENTS && tracks.size < MAX_TRACK_ENTRIES) {
            if (isCancelled()) return
            val (id, il) = c.readId(p) ?: return
            val (sz, sl) = c.readSize(p + il) ?: return
            if (sz < 0L) return
            val dataStart = p + il + sl
            val nextP = dataStart + sz
            if (nextP <= p) return
            if (id == ID_TRACK_ENTRY) {
                val t = parseTrackEntry(c, dataStart, minOf(boundedEnd, nextP), isCancelled)
                if (t != null) tracks[t.number] = t
            }
            p = nextP
        }
    }

    private fun parseTrackEntry(
        c: Cursor,
        start: Long,
        end: Long,
        isCancelled: () -> Boolean
    ): Track? {
        var number = -1L
        var type = -1L
        var codec = ""
        var codecPrivate: ByteArray? = null
        var lang: String? = "eng"
        var bcp: String? = null
        var name: String? = null
        var channels = 0
        var flagDefault = true
        var flagForced = false
        var algo = -1
        var settings: ByteArray? = null
        var walkSteps = 0
        fun walk(s: Long, e: Long, depth: Int) {
            if (depth > MAX_TRACK_WALK_DEPTH) return
            var p = s
            while (p < e && walkSteps++ < MAX_TRACK_ELEMENTS) {
                if (isCancelled()) return
                val (id, il) = c.readId(p) ?: return
                val (sz, sl) = c.readSize(p + il) ?: return
                if (sz < 0L) return
                val d = p + il + sl
                val nextP = d + sz
                if (nextP <= p) return
                when (id) {
                    ID_TRACK_NUMBER -> if (sz in 1L..8L) c.bytes(d, sz)?.let { number = uint(it) }
                    ID_TRACK_TYPE -> if (sz in 1L..8L) c.bytes(d, sz)?.let { type = uint(it) }
                    ID_CODEC_ID -> if (sz in 1L..256L) c.bytes(d, sz)?.let { codec = String(it, Charsets.US_ASCII).trimEnd('\u0000') }
                    ID_CODEC_PRIVATE -> if (sz in 1L..MAX_CODEC_PRIVATE_BYTES.toLong()) codecPrivate = c.bytes(d, sz, MAX_CODEC_PRIVATE_BYTES)
                    ID_LANGUAGE -> if (sz in 1L..64L) c.bytes(d, sz)?.let { lang = String(it, Charsets.US_ASCII).trimEnd('\u0000') }
                    ID_LANGUAGE_BCP47 -> if (sz in 1L..64L) c.bytes(d, sz)?.let { bcp = String(it, Charsets.US_ASCII).trimEnd('\u0000') }
                    ID_NAME -> if (sz in 1L..1024L) c.bytes(d, sz)?.let { name = String(it, Charsets.UTF_8).trimEnd('\u0000') }
                    ID_FLAG_DEFAULT -> if (sz in 0L..8L) c.bytes(d, sz)?.let { flagDefault = uint(it) != 0L }
                    ID_FLAG_FORCED -> if (sz in 0L..8L) c.bytes(d, sz)?.let { flagForced = uint(it) != 0L }
                    ID_AUDIO -> {
                        if (channels == 0) channels = 1
                        walk(d, minOf(e, nextP), depth + 1)
                    }
                    ID_CHANNELS -> if (sz in 1L..8L) c.bytes(d, sz)?.let { channels = uint(it).toInt().coerceIn(0, 16) }
                    ID_CONTENT_ENCODINGS, ID_CONTENT_ENCODING, ID_CONTENT_COMPRESSION -> {
                        if (id == ID_CONTENT_COMPRESSION && algo < 0) algo = 0
                        walk(d, minOf(e, nextP), depth + 1)
                    }
                    ID_COMP_ALGO -> if (sz in 1L..8L) c.bytes(d, sz)?.let { algo = uint(it).toInt() }
                    ID_COMP_SETTINGS -> if (sz in 1L..4096L) settings = c.bytes(d, sz, 4096)
                }
                p = nextP
            }
        }
        walk(start, end, 0)
        if (number < 0L) return null
        val t = Track(number)
        t.trackType = type
        t.codec = codec
        t.codecPrivate = codecPrivate
        t.isSubtitle = type == 0x11L && (
            codec.startsWith("S_TEXT") ||
                codec == "S_ASS" ||
                codec == "S_SSA" ||
                codec == "S_HDMV/PGS" ||
                codec == "S_VOBSUB" ||
                codec == "S_DVBSUB"
            )
        val effectiveLang = bcp?.takeIf { it.isNotBlank() } ?: lang
        t.language = effectiveLang?.takeIf { it.isNotBlank() && !it.equals("und", ignoreCase = true) }
        t.name = name
        t.channels = channels
        t.flagDefault = flagDefault
        t.flagForced = flagForced
        t.compAlgo = algo
        t.compSettings = settings
        return t
    }

    private fun handleBlock(
        c: Cursor,
        data: Long,
        size: Long,
        clusterTc: Long,
        duration: Long,
        scale: Long,
        tracks: HashMap<Long, Track>,
        totalSampleBytes: IntArray
    ): Boolean {
        if (size < 4L || size > MAX_SINGLE_BLOCK_BYTES.toLong()) return false
        val head = c.bytes(data, minOf(size, 12L)) ?: return false
        val first = head[0].toInt() and 0xFF
        val vlen = Integer.numberOfLeadingZeros(first) - 23
        if (vlen !in 1..8 || vlen + 3 > head.size) return false
        var num = (first and (0xFF ushr vlen)).toLong()
        for (i in 1 until vlen) num = (num shl 8) or (head[i].toLong() and 0xFF)
        val t = tracks[num] ?: return false
        if (!t.isSubtitle) return false
        val rel = ((head[vlen].toInt() shl 8) or (head[vlen + 1].toInt() and 0xFF)).toShort().toLong()
        val flags = head[vlen + 2].toInt() and 0xFF
        val lacing = (flags ushr 1) and 0x03
        val payloadOff = vlen + 3
        val rawBlock = c.bytes(data + payloadOff, size - payloadOff) ?: return false
        val frames = extractLacedFrames(rawBlock, lacing)
        if (frames.isEmpty()) return false
        val rawTicks = clusterTc + rel
        val startUs = if (rawTicks <= 0L || scale <= 0L) {
            0L
        } else if (rawTicks > Long.MAX_VALUE / scale) {
            Long.MAX_VALUE / 1000L
        } else {
            rawTicks * scale / 1000L
        }
        val durUs = if (duration < 0L || scale <= 0L) {
            -1L
        } else if (duration > Long.MAX_VALUE / scale) {
            Long.MAX_VALUE / 1000L
        } else {
            duration * scale / 1000L
        }
        val perFrameDur = if (durUs > 0L && frames.size > 1) durUs / frames.size else durUs
        for (frameIdx in frames.indices) {
            var payload = frames[frameIdx]
            when (t.compAlgo) {
                0 -> payload = inflateBounded(payload) ?: continue
                3 -> t.compSettings?.let { payload = it + payload }
            }
            if (totalSampleBytes[0] + payload.size > MAX_TOTAL_SAMPLE_BYTES) return true
            totalSampleBytes[0] += payload.size
            val frameStartUs = if (perFrameDur > 0L && frameIdx > 0) startUs + frameIdx * perFrameDur else startUs
            t.samples.add(Triple(frameStartUs, perFrameDur, payload))
        }
        return true
    }

    internal fun extractLacedFrames(raw: ByteArray, lacing: Int): List<ByteArray> {
        if (lacing == 0) return listOf(raw)
        if (raw.isEmpty()) return emptyList()
        val frameCount = (raw[0].toInt() and 0xFF) + 1
        if (frameCount <= 0) return emptyList()
        var p = 1
        val sizes = IntArray(frameCount)
        when (lacing) {
            1 -> {
                var sum = 0L
                for (i in 0 until frameCount - 1) {
                    var s = 0L
                    while (p < raw.size) {
                        val b = raw[p++].toInt() and 0xFF
                        s += b.toLong()
                        if (s > raw.size.toLong()) return emptyList()
                        if (b != 255) break
                    }
                    sizes[i] = s.toInt()
                    sum += s
                    if (sum > raw.size.toLong()) return emptyList()
                }
                val last = raw.size.toLong() - p.toLong() - sum
                if (last < 0L) return emptyList()
                sizes[frameCount - 1] = last.toInt()
            }
            2 -> {
                val rem = raw.size - p
                if (rem < 0 || rem % frameCount != 0) return emptyList()
                val each = rem / frameCount
                for (i in 0 until frameCount) sizes[i] = each
            }
            3 -> {
                val firstPair = readVintMem(raw, p, signed = false) ?: return emptyList()
                val firstVal = firstPair.first
                if (firstVal < 0L || firstVal > raw.size.toLong()) return emptyList()
                sizes[0] = firstVal.toInt()
                p += firstPair.second
                var prev = firstVal
                var sum = prev
                for (i in 1 until frameCount - 1) {
                    val deltaPair = readVintMem(raw, p, signed = true) ?: return emptyList()
                    val cur = prev + deltaPair.first
                    if (cur < 0L || cur > raw.size.toLong()) return emptyList()
                    sizes[i] = cur.toInt()
                    prev = cur
                    sum += cur
                    if (sum > raw.size.toLong()) return emptyList()
                    p += deltaPair.second
                }
                val last = raw.size.toLong() - p.toLong() - sum
                if (last < 0L) return emptyList()
                sizes[frameCount - 1] = last.toInt()
            }
        }
        val out = ArrayList<ByteArray>(frameCount)
        for (sz in sizes) {
            if (sz < 0 || sz > raw.size - p) break
            out.add(raw.copyOfRange(p, p + sz))
            p += sz
        }
        return out
    }

    private fun readVintMem(b: ByteArray, pos: Int, signed: Boolean): Pair<Long, Int>? {
        if (pos >= b.size) return null
        val first = b[pos].toInt() and 0xFF
        if (first == 0) return null
        val len = Integer.numberOfLeadingZeros(first) - 23
        if (len !in 1..8 || pos + len > b.size) return null
        var v = (first and (0xFF ushr len)).toLong()
        for (i in 1 until len) v = (v shl 8) or (b[pos + i].toLong() and 0xFF)
        if (signed) {
            val bias = (1L shl (7 * len - 1)) - 1L
            v -= bias
        }
        return v to len
    }

    internal fun inflateBounded(b: ByteArray, maxOutputBytes: Int = MAX_SINGLE_BLOCK_BYTES): ByteArray? {
        val inf = Inflater()
        return try {
            inf.setInput(b)
            val out = ByteArrayOutputStream(minOf(b.size * 3, maxOutputBytes).coerceAtLeast(256))
            val buf = ByteArray(8192)
            var total = 0
            while (!inf.finished()) {
                val n = inf.inflate(buf)
                if (n == 0 && (inf.needsInput() || inf.needsDictionary())) break
                if (n > 0) {
                    total += n
                    if (total > maxOutputBytes) return null
                    out.write(buf, 0, n)
                }
            }
            out.toByteArray()
        } catch (_: Throwable) {
            null
        } finally {
            try { inf.end() } catch (_: Throwable) {}
        }
    }
}
