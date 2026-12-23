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

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.util.Locale

class SubtitleCue(
    val startMs: Long,
    val endMs: Long,
    val text: String,
    val bitmapPng: ByteArray? = null,
    val canvasWidth: Int = 0,
    val canvasHeight: Int = 0,
    val rectX: Int = 0,
    val rectY: Int = 0,
    val rectW: Int = 0,
    val rectH: Int = 0
) {
    val isGraphical: Boolean get() = bitmapPng != null && bitmapPng.isNotEmpty()
}

class SubtitleTrack(rawCues: List<SubtitleCue>) {
    val cues: List<SubtitleCue> = run {
        var sorted = true
        for (i in 1 until rawCues.size) {
            if (rawCues[i].startMs < rawCues[i - 1].startMs) {
                sorted = false
                break
            }
        }
        if (sorted) rawCues else rawCues.sortedBy { it.startMs }
    }
    private val starts = LongArray(cues.size) { cues[it].startMs }
    private val prefixMaxEnd = LongArray(cues.size).also { arr ->
        var maxEnd = Long.MIN_VALUE
        for (i in cues.indices) {
            if (cues[i].endMs > maxEnd) maxEnd = cues[i].endMs
            arr[i] = maxEnd
        }
    }

    fun activeCuesAt(positionMs: Long): List<SubtitleCue> {
        var lo = 0
        var hi = starts.size - 1
        var idx = -1
        while (lo <= hi) {
            val mid = (lo + hi) ushr 1
            if (starts[mid] <= positionMs) {
                idx = mid
                lo = mid + 1
            } else {
                hi = mid - 1
            }
        }
        if (idx < 0) return emptyList()
        val active = ArrayList<SubtitleCue>()
        var k = idx
        while (k >= 0 && prefixMaxEnd[k] > positionMs) {
            val c = cues[k]
            if (c.startMs <= positionMs && positionMs < c.endMs) {
                active.add(c)
            }
            k--
        }
        if (active.size > 1) active.reverse()
        return active
    }

    fun textAt(positionMs: Long): String? {
        val active = activeCuesAt(positionMs)
        if (active.isEmpty()) return null
        val sb = StringBuilder()
        for (c in active) {
            if (c.text.isNotEmpty()) {
                if (sb.isNotEmpty()) sb.append('\n')
                sb.append(c.text)
            }
        }
        return if (sb.isEmpty()) null else sb.toString()
    }
}

class EmbeddedSubtitle(
    val label: String,
    val language: String?,
    val track: SubtitleTrack,
    val isDefault: Boolean = false,
    val isForced: Boolean = false
)

/**
 * Binary serializer for transferring parsed [EmbeddedSubtitle] tracks from isolated `:render`
 * over sealed `PROT_READ` `SharedMemory` to `:app`.
 */
object SubtitleTrackCodec {
    private const val MAGIC = 0x46535542 // "FSUB"
    private const val VERSION_V1 = 1
    private const val VERSION_V2 = 2
    private const val MAX_TRACKS = 128
    private const val MAX_CUES_PER_TRACK = 50_000
    private const val MAX_PAYLOAD_BYTES = 48 * 1024 * 1024

    fun encode(tracks: List<EmbeddedSubtitle>): ByteArray {
        val bos = ByteArrayOutputStream(4096)
        val out = DataOutputStream(bos)
        out.writeInt(MAGIC)
        out.writeInt(VERSION_V2)
        val safeTracks = tracks.take(MAX_TRACKS)
        // Enforce a global byte budget strictly below MAX_PAYLOAD_BYTES so multi-track PGS MKVs never lose text tracks.
        val maxEncodeBytes = MAX_PAYLOAD_BYTES - 1024
        val includedTracks = ArrayList<EmbeddedSubtitle>(safeTracks.size)
        var estBytes = 12L
        // First pass: include all non-graphical (text) tracks.
        for (sub in safeTracks) {
            val hasGraphics = sub.track.cues.any { it.isGraphical }
            if (!hasGraphics) {
                val cues = sub.track.cues.take(MAX_CUES_PER_TRACK)
                var trackEst = 13L + sub.label.toByteArray(Charsets.UTF_8).size + (sub.language?.toByteArray(Charsets.UTF_8)?.size ?: 0)
                for (c in cues) trackEst += 24L + c.text.toByteArray(Charsets.UTF_8).size
                if (estBytes + trackEst <= maxEncodeBytes) {
                    includedTracks.add(sub)
                    estBytes += trackEst
                }
            }
        }
        // Second pass: add graphical tracks while budget allows.
        for (sub in safeTracks) {
            val hasGraphics = sub.track.cues.any { it.isGraphical }
            if (hasGraphics) {
                val cues = sub.track.cues.take(MAX_CUES_PER_TRACK)
                var trackEst = 13L + sub.label.toByteArray(Charsets.UTF_8).size + (sub.language?.toByteArray(Charsets.UTF_8)?.size ?: 0)
                for (c in cues) {
                    trackEst += 24L + c.text.toByteArray(Charsets.UTF_8).size + (c.bitmapPng?.let { it.size + 24L } ?: 0L)
                }
                if (estBytes + trackEst <= maxEncodeBytes) {
                    includedTracks.add(sub)
                    estBytes += trackEst
                }
            }
        }
        out.writeInt(includedTracks.size)
        for (sub in includedTracks) {
            writeStr(out, sub.label)
            writeStr(out, sub.language ?: "")
            val flags = (if (sub.isDefault) 1 else 0) or (if (sub.isForced) 2 else 0)
            out.writeByte(flags)
            val cues = sub.track.cues.take(MAX_CUES_PER_TRACK)
            out.writeInt(cues.size)
            for (c in cues) {
                out.writeLong(c.startMs)
                out.writeLong(c.endMs)
                writeStr(out, c.text)
                val png = c.bitmapPng
                if (png != null && png.isNotEmpty()) {
                    out.writeInt(png.size)
                    out.write(png)
                    out.writeInt(c.canvasWidth)
                    out.writeInt(c.canvasHeight)
                    out.writeInt(c.rectX)
                    out.writeInt(c.rectY)
                    out.writeInt(c.rectW)
                    out.writeInt(c.rectH)
                } else {
                    out.writeInt(0)
                }
            }
        }
        out.flush()
        return bos.toByteArray()
    }

    fun decode(bytes: ByteArray): List<EmbeddedSubtitle> {
        if (bytes.size < 12 || bytes.size > MAX_PAYLOAD_BYTES) return emptyList()
        return try {
            val inp = DataInputStream(ByteArrayInputStream(bytes))
            if (inp.readInt() != MAGIC) return emptyList()
            val version = inp.readInt()
            if (version != VERSION_V1 && version != VERSION_V2) return emptyList()
            val trackCount = inp.readInt()
            if (trackCount !in 0..MAX_TRACKS) return emptyList()
            val out = ArrayList<EmbeddedSubtitle>(trackCount)
            repeat(trackCount) {
                val label = readStr(inp) ?: return out
                val lang = readStr(inp)?.takeIf { it.isNotEmpty() }
                val flags = if (version >= VERSION_V2) inp.readUnsignedByte() else 0
                val isDefault = (flags and 1) != 0
                val isForced = (flags and 2) != 0
                val cueCount = inp.readInt()
                if (cueCount !in 0..MAX_CUES_PER_TRACK) return out
                val cues = ArrayList<SubtitleCue>(cueCount)
                repeat(cueCount) {
                    val startMs = inp.readLong()
                    val endMs = inp.readLong()
                    val text = readStr(inp) ?: return out
                    val pngLen = inp.readInt()
                    if (pngLen < 0 || pngLen > 16 * 1024 * 1024) return out
                    if (pngLen > 0) {
                        val png = ByteArray(pngLen)
                        inp.readFully(png)
                        val cw = inp.readInt()
                        val ch = inp.readInt()
                        val rx = inp.readInt()
                        val ry = inp.readInt()
                        val rw = inp.readInt()
                        val rh = inp.readInt()
                        cues.add(SubtitleCue(startMs, endMs, text, png, cw, ch, rx, ry, rw, rh))
                    } else {
                        cues.add(SubtitleCue(startMs, endMs, text))
                    }
                }
                if (cues.isNotEmpty()) {
                    out.add(EmbeddedSubtitle(label, lang, SubtitleTrack(cues), isDefault = isDefault, isForced = isForced))
                }
            }
            out
        } catch (_: Throwable) {
            emptyList()
        }
    }

    private fun writeStr(out: DataOutputStream, value: String) {
        val b = value.toByteArray(Charsets.UTF_8)
        out.writeInt(b.size)
        if (b.isNotEmpty()) out.write(b)
    }

    private fun readStr(inp: DataInputStream): String? {
        val len = inp.readInt()
        if (len < 0 || len > 4 * 1024 * 1024) return null
        if (len == 0) return ""
        val b = ByteArray(len)
        inp.readFully(b)
        return String(b, Charsets.UTF_8)
    }
}

object SubtitleTrackParser {
    private const val MAX_CUES = 50_000

    private val ARROW = Regex("""^\s*(\S+)\s*-->\s*(\S+)""")
    private val BR_TAG_REGEX = Regex("""<br\s*/?>""", RegexOption.IGNORE_CASE)
    private val HTML_TAG_REGEX = Regex(
        """</?(?:i|b|u|s|em|strong|font|span|div|p|ruby|rt|rp|lang|c|v)(?:\.[^>\s]*)?(?:\s[^>]*)?/?>|<\d{1,2}:\d{2}(?::\d{2})?[.,]\d{1,3}>""",
        RegexOption.IGNORE_CASE
    )
    private val ASS_OVERRIDE_REGEX = Regex("""\{[^}]*\}""")
    private val INLINE_ASS_TAG_REGEX = Regex("""\{\\[^}]*\}""")
    private val ASS_DRAWING_TAG_REGEX = Regex("""\\p(\d+)(?![a-zA-Z])""")
    private val MICRODVD_HEAD_REGEX = Regex("""(?m)^\{\d+\}\{\d*\}""")
    private val MICRODVD_LINE_REGEX = Regex("""^\{(\d+)\}\{(\d*)\}(.*)$""")
    private val SBV_HEAD_REGEX = Regex("""(?m)^\d+:\d{2}:\d{2}\.\d{3},\d+:\d{2}:\d{2}\.\d{3}\s*$""")
    private val SBV_LINE_REGEX = Regex("""^(\d+:\d{2}:\d{2}\.\d{3}),(\d+:\d{2}:\d{2}\.\d{3})\s*$""")
    private val LRC_HEAD_REGEX = Regex("""(?m)^\[\d{1,3}:\d{2}(?:[.:]\d{1,3})?]""")
    private val LRC_TAG_REGEX = Regex("""\[(\d{1,3}):(\d{2})(?:[.:](\d{1,3}))?]""")
    private val LRC_OFFSET_REGEX = Regex("""^\[offset:\s*([+-]?\d+)]""", RegexOption.IGNORE_CASE)
    private val LRC_INLINE_TIME_REGEX = Regex("""<\d{1,3}:\d{2}(?:[.:]\d{1,3})?>""")

    fun fromSamples(mime: String, samples: List<Pair<Long, ByteArray>>, durationMs: Long = 0L): SubtitleTrack? =
        fromTimedSamples(mime, samples.map { Triple(it.first, -1L, it.second) }, durationMs)

    fun fromTimedSamples(mime: String, samples: List<Triple<Long, Long, ByteArray>>, durationMs: Long = 0L): SubtitleTrack? {
        val m = mime.lowercase(Locale.ROOT)
        if (m.contains("pgs") || m.contains("vobsub") || m.contains("dvbsub")) {
            return GraphicalSubtitleDecoder.decodeTrack(m, samples, null)
        }
        val tx3g = m.contains("3gpp")
        val sorted = samples.sortedBy { it.first }
        val texts = sorted.map { (us, _, data) -> (us / 1000L) to sampleText(m, data) }
        // O(N) backward pass to precompute next strictly-greater timestamp (eliminates O(N^2) hang on duplicate PTS)
        val nextDistinctMs = LongArray(texts.size) { -1L }
        var nextDiffTs = -1L
        for (i in texts.lastIndex downTo 0) {
            val ts = texts[i].first
            if (i < texts.lastIndex && texts[i + 1].first > ts) {
                nextDiffTs = texts[i + 1].first
            }
            nextDistinctMs[i] = nextDiffTs
        }
        val out = ArrayList<SubtitleCue>()
        for ((i, e) in texts.withIndex()) {
            val text = e.second ?: continue
            if (text.isEmpty()) continue
            val start = e.first
            val nextDistinct: Long? = nextDistinctMs[i].takeIf { it > start }
            val estimate = (1200L + 70L * text.length).coerceIn(2000L, 8000L)
            val known = sorted[i].second
            val end = when {
                known > 0L -> start + known / 1000L
                tx3g && nextDistinct != null -> nextDistinct
                tx3g -> if (durationMs > start) minOf(durationMs, start + 10_000L) else start + estimate
                nextDistinct != null -> minOf(nextDistinct, start + estimate)
                else -> start + estimate
            }
            if (end > start) out.add(SubtitleCue(start, end, text))
            if (out.size >= MAX_CUES) break
        }
        return if (out.isEmpty()) null else SubtitleTrack(out)
    }

    private fun sampleText(mime: String, data: ByteArray): String? {
        if (data.isEmpty()) return ""
        return when {
            mime.contains("3gpp") -> {
                if (data.size < 2) return ""
                val len = ((data[0].toInt() and 0xFF) shl 8 or (data[1].toInt() and 0xFF)).coerceAtMost(data.size - 2)
                if (len <= 0) return ""
                val utf16 = len >= 2 && (data[2].toInt() and 0xFF) == 0xFE && (data[3].toInt() and 0xFF) == 0xFF
                val raw = if (utf16) String(data, 4, len - 2, Charsets.UTF_16BE) else String(data, 2, len, Charsets.UTF_8)
                clean(raw)
            }
            mime.contains("vtt") && isVttBox(data) -> {
                val sb = StringBuilder()
                walkBoxes(data, 0, data.size) { type, off, size ->
                    if (type == "vttc") walkBoxes(data, off, off + size) { t2, o2, s2 ->
                        if (t2 == "payl") {
                            if (sb.isNotEmpty()) sb.append('\n')
                            sb.append(String(data, o2, s2, Charsets.UTF_8))
                        }
                    }
                }
                clean(sb.toString())
            }
            mime.contains("ssa") || mime.contains("ass") -> {
                val raw = String(data, Charsets.UTF_8)
                val parts = raw.split(',', limit = 9)
                val body = if (parts.size == 9 && parts[0].trim().all { it.isDigit() }) parts[8] else raw
                clean(stripAssTagsAndDrawings(body))
            }
            else -> clean(decode(data))
        }
    }

    private fun isVttBox(d: ByteArray): Boolean {
        if (d.size < 8) return false
        val t = String(d, 4, 4, Charsets.ISO_8859_1)
        return t == "vttc" || t == "vtte" || t == "vtta"
    }

    private fun walkBoxes(d: ByteArray, from: Int, to: Int, visit: (String, Int, Int) -> Unit) {
        var p = from
        while (p >= 0 && p <= to - 8) {
            val size = ((d[p].toInt() and 0xFF) shl 24) or ((d[p + 1].toInt() and 0xFF) shl 16) or ((d[p + 2].toInt() and 0xFF) shl 8) or (d[p + 3].toInt() and 0xFF)
            if (size < 8 || size > to - p) return
            visit(String(d, p + 4, 4, Charsets.ISO_8859_1), p + 8, size - 8)
            p += size
        }
    }

    fun decode(bytes: ByteArray): String {
        val (cs, skip) = try {
            me.hlebkukleuski.fullfilestudio.core.security.TextEncodingDetector.detectCharsetAndValidateText(bytes, minOf(bytes.size, 65536))
        } catch (_: Throwable) {
            Charsets.UTF_8 to 0
        }
        return String(bytes, skip, (bytes.size - skip).coerceAtLeast(0), cs)
    }

    fun parse(bytes: ByteArray, nameHint: String? = null): SubtitleTrack? {
        val text = decode(bytes).replace("\r\n", "\n").replace('\r', '\n')
        val ext = nameHint?.substringAfterLast('.', "")?.lowercase(Locale.ROOT).orEmpty()
        val head = text.trimStart('\uFEFF', ' ', '\n').take(4096)
        val cues = when {
            head.startsWith("WEBVTT") || ext == "vtt" -> parseTimed(text)
            head.contains("[Script Info]", ignoreCase = true) || head.contains("[Events]", ignoreCase = true) || ext == "ass" || ext == "ssa" -> parseAss(text)
            MICRODVD_HEAD_REGEX.containsMatchIn(head) || ext == "sub" && head.startsWith("{") -> parseMicroDvd(text)
            SBV_HEAD_REGEX.containsMatchIn(head) || ext == "sbv" -> parseSbv(text)
            LRC_HEAD_REGEX.containsMatchIn(head) || ext == "lrc" -> parseLrc(text)
            else -> parseTimed(text)
        }
        if (cues.isEmpty()) return null
        return SubtitleTrack(cues.sortedBy { it.startMs })
    }

    private fun timeMs(s: String): Long? {
        val t = s.trim().replace(',', '.')
        val parts = t.split(':')
        if (parts.size !in 2..3) return null
        val h = if (parts.size == 3) parts[0].toLongOrNull() ?: return null else 0L
        val m = parts[parts.size - 2].toLongOrNull() ?: return null
        val secParts = parts.last().split('.')
        val sec = secParts[0].toLongOrNull() ?: return null
        val frac = secParts.getOrNull(1)?.let { f -> (f + "000").take(3).toLongOrNull() } ?: 0L
        return ((h * 60 + m) * 60 + sec) * 1000 + frac
    }

    private fun stripAssTagsAndDrawings(raw: String): String {
        val sb = StringBuilder(raw.length)
        var inDrawing = false
        var pos = 0
        while (pos < raw.length) {
            val open = raw.indexOf('{', pos)
            if (open < 0) {
                if (!inDrawing) sb.append(raw, pos, raw.length)
                break
            }
            if (!inDrawing && open > pos) {
                sb.append(raw, pos, open)
            }
            val close = raw.indexOf('}', open + 1)
            if (close < 0) {
                if (!inDrawing) sb.append(raw, open, raw.length)
                break
            }
            val tagBody = raw.substring(open + 1, close)
            var lastDrawingLevel: Int? = null
            for (m in ASS_DRAWING_TAG_REGEX.findAll(tagBody)) {
                lastDrawingLevel = m.groupValues[1].toIntOrNull()
            }
            if (lastDrawingLevel != null) {
                inDrawing = lastDrawingLevel > 0
            }
            pos = close + 1
        }
        return sb.toString().replace("\\N", "\n").replace("\\n", "\n").replace("\\h", " ")
    }

    private fun clean(s: String): String = s
        .replace(BR_TAG_REGEX, "\n")
        .replace(INLINE_ASS_TAG_REGEX, "")
        .replace(HTML_TAG_REGEX, "")
        .replace("&lt;", "<").replace("&gt;", ">").replace("&amp;", "&").replace("&nbsp;", " ")
        .lines().joinToString("\n") { it.trim() }
        .trim()

    private fun parseTimed(text: String): List<SubtitleCue> {
        val out = ArrayList<SubtitleCue>()
        val lines = text.split('\n')
        var i = 0
        while (i < lines.size && out.size < MAX_CUES) {
            val trimmed = lines[i].trim()
            if (trimmed == "NOTE" || trimmed.startsWith("NOTE ") || trimmed.startsWith("NOTE\t") ||
                trimmed == "STYLE" || trimmed.startsWith("STYLE ") ||
                trimmed == "REGION" || trimmed.startsWith("REGION ")
            ) {
                i++
                while (i < lines.size && lines[i].isNotBlank()) i++
                continue
            }
            val m = ARROW.find(lines[i])
            if (m == null) { i++; continue }
            val start = timeMs(m.groupValues[1])
            val end = timeMs(m.groupValues[2])
            i++
            val sb = StringBuilder()
            while (i < lines.size && lines[i].isNotBlank()) {
                if (ARROW.containsMatchIn(lines[i])) break
                val nextTrim = lines[i].trim()
                if (nextTrim.isNotEmpty() && nextTrim.all { it.isDigit() } &&
                    i + 1 < lines.size && ARROW.containsMatchIn(lines[i + 1])
                ) {
                    break
                }
                if (sb.isNotEmpty()) sb.append('\n')
                sb.append(lines[i])
                i++
            }
            if (start != null && end != null && end > start) {
                val t = clean(sb.toString())
                if (t.isNotEmpty()) out.add(SubtitleCue(start, end, t))
            }
        }
        return out
    }

    private fun parseAss(text: String): List<SubtitleCue> {
        val out = ArrayList<SubtitleCue>()
        var format = listOf("layer", "start", "end", "style", "name", "marginl", "marginr", "marginv", "effect", "text")
        var inEvents = false
        for (raw in text.split('\n')) {
            val line = raw.trim()
            if (line.startsWith("[")) { inEvents = line.equals("[Events]", true); continue }
            if (!inEvents) continue
            if (line.startsWith("Format:", true)) {
                format = line.substringAfter(':').split(',').map { it.trim().lowercase(Locale.ROOT) }
                continue
            }
            if (!line.startsWith("Dialogue:", true)) continue
            val fields = line.substringAfter(':').split(',', limit = format.size)
            if (fields.size < format.size) continue
            val start = timeMs(fields[format.indexOf("start").coerceAtLeast(0)]) ?: continue
            val end = timeMs(fields[format.indexOf("end").coerceAtLeast(0)]) ?: continue
            val body = stripAssTagsAndDrawings(fields[format.indexOf("text").let { if (it < 0) fields.size - 1 else it }])
            val t = clean(body)
            if (t.isNotEmpty() && end > start) out.add(SubtitleCue(start, end, t))
            if (out.size >= MAX_CUES) break
        }
        return out
    }

    private fun parseSbv(text: String): List<SubtitleCue> {
        val out = ArrayList<SubtitleCue>()
        val lines = text.split('\n')
        var i = 0
        while (i < lines.size && out.size < MAX_CUES) {
            val m = SBV_LINE_REGEX.find(lines[i].trim())
            if (m == null) { i++; continue }
            i++
            val sb = StringBuilder()
            while (i < lines.size && lines[i].isNotBlank()) {
                if (sb.isNotEmpty()) sb.append('\n')
                sb.append(lines[i]); i++
            }
            val s = timeMs(m.groupValues[1]); val e = timeMs(m.groupValues[2])
            if (s != null && e != null && e > s && sb.isNotBlank()) out.add(SubtitleCue(s, e, clean(sb.toString())))
        }
        return out
    }

    private fun parseMicroDvd(text: String): List<SubtitleCue> {
        val out = ArrayList<SubtitleCue>()
        var fps = 23.976
        for ((n, raw) in text.split('\n').withIndex()) {
            val m = MICRODVD_LINE_REGEX.find(raw.trim()) ?: continue
            val a = m.groupValues[1].toLongOrNull() ?: continue
            val b = m.groupValues[2].toLongOrNull()
            val body = m.groupValues[3]
            if (n < 3 && a <= 1 && (b ?: 0) <= 1) {
                val f = body.trim().replace(',', '.').toDoubleOrNull()
                if (f != null && f in 5.0..120.0) { fps = f; continue }
            }
            val start = (a * 1000.0 / fps).toLong()
            val end = ((b ?: (a + (fps * 3).toLong())) * 1000.0 / fps).toLong()
            val t = clean(body.replace(ASS_OVERRIDE_REGEX, "").replace('|', '\n'))
            if (t.isNotEmpty() && end > start) out.add(SubtitleCue(start, end, t))
            if (out.size >= MAX_CUES) break
        }
        return out
    }

    private fun parseLrc(text: String): List<SubtitleCue> {
        val stamps = ArrayList<Pair<Long, String>>()
        var offset = 0L
        for (raw in text.split('\n')) {
            val line = raw.trim()
            LRC_OFFSET_REGEX.find(line)?.let { match ->
                match.groupValues[1].toLongOrNull()?.let { offset = it.coerceIn(-3_600_000L, 3_600_000L) }
            }
            val times = LRC_TAG_REGEX.findAll(line).toList()
            if (times.isEmpty()) continue
            val body = clean(line.substring(times.last().range.last + 1).replace(LRC_INLINE_TIME_REGEX, ""))
            for (m in times) {
                val minVal = m.groupValues[1].toLongOrNull() ?: continue
                val secVal = m.groupValues[2].toLongOrNull() ?: continue
                val frac = m.groupValues[3].let { if (it.isEmpty()) 0L else (it + "00").take(3).toLongOrNull() ?: 0L }
                val ms = (minVal * 60L + secVal) * 1000L + frac - offset
                stamps.add(ms.coerceAtLeast(0L) to body)
            }
            if (stamps.size >= MAX_CUES) break
        }
        stamps.sortBy { it.first }
        // O(N) backward pass for next strictly-greater timestamp
        val nextDistinctMs = LongArray(stamps.size) { -1L }
        var nextDiff = -1L
        for (i in stamps.lastIndex downTo 0) {
            if (i < stamps.lastIndex && stamps[i + 1].first > stamps[i].first) {
                nextDiff = stamps[i + 1].first
            }
            nextDistinctMs[i] = nextDiff
        }
        val out = ArrayList<SubtitleCue>()
        for ((i, s) in stamps.withIndex()) {
            val nextDistinct = nextDistinctMs[i].takeIf { it > s.first }
            val end = nextDistinct ?: (s.first + 10_000L)
            if (s.second.isNotEmpty() && end > s.first) out.add(SubtitleCue(s.first, end, s.second))
        }
        return out
    }
}
