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

class SubtitleTrack(val cues: List<SubtitleCue>) {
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

class EmbeddedSubtitle(val label: String, val language: String?, val track: SubtitleTrack)

/**
 * Binary serializer for transferring parsed [EmbeddedSubtitle] tracks from isolated `:render`
 * over sealed `PROT_READ` `SharedMemory` to `:app`.
 */
object SubtitleTrackCodec {
    private const val MAGIC = 0x46535542 // "FSUB"
    private const val VERSION = 1
    private const val MAX_TRACKS = 128
    private const val MAX_CUES_PER_TRACK = 50_000
    private const val MAX_PAYLOAD_BYTES = 48 * 1024 * 1024

    fun encode(tracks: List<EmbeddedSubtitle>): ByteArray {
        val bos = ByteArrayOutputStream(4096)
        val out = DataOutputStream(bos)
        out.writeInt(MAGIC)
        out.writeInt(VERSION)
        val safeTracks = tracks.take(MAX_TRACKS)
        out.writeInt(safeTracks.size)
        for (sub in safeTracks) {
            writeStr(out, sub.label)
            writeStr(out, sub.language ?: "")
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
            if (inp.readInt() != MAGIC || inp.readInt() != VERSION) return emptyList()
            val trackCount = inp.readInt()
            if (trackCount !in 0..MAX_TRACKS) return emptyList()
            val out = ArrayList<EmbeddedSubtitle>(trackCount)
            repeat(trackCount) {
                val label = readStr(inp) ?: return out
                val lang = readStr(inp)?.takeIf { it.isNotEmpty() }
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
                    out.add(EmbeddedSubtitle(label, lang, SubtitleTrack(cues)))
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
    private val HTML_TAG_REGEX = Regex("<[^>]{0,200}>")
    private val ASS_OVERRIDE_REGEX = Regex("""\{[^}]*\}""")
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
        val out = ArrayList<SubtitleCue>()
        for ((i, e) in texts.withIndex()) {
            val text = e.second ?: continue
            if (text.isEmpty()) continue
            val start = e.first
            var nextDistinct: Long? = null
            for (j in i + 1 until texts.size) {
                if (texts[j].first > start) {
                    nextDistinct = texts[j].first
                    break
                }
            }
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
                clean(body.replace(ASS_OVERRIDE_REGEX, "").replace("\\N", "\n").replace("\\n", "\n").replace("\\h", " "))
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
        while (p + 8 <= to) {
            val size = ((d[p].toInt() and 0xFF) shl 24) or ((d[p + 1].toInt() and 0xFF) shl 16) or ((d[p + 2].toInt() and 0xFF) shl 8) or (d[p + 3].toInt() and 0xFF)
            if (size < 8 || p + size > to) return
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

    private fun clean(s: String): String = s
        .replace(HTML_TAG_REGEX, "")
        .replace("&lt;", "<").replace("&gt;", ">").replace("&amp;", "&").replace("&nbsp;", " ")
        .lines().joinToString("\n") { it.trim() }
        .trim()

    private fun parseTimed(text: String): List<SubtitleCue> {
        val out = ArrayList<SubtitleCue>()
        val lines = text.split('\n')
        var i = 0
        while (i < lines.size && out.size < MAX_CUES) {
            val m = ARROW.find(lines[i])
            if (m == null) { i++; continue }
            val start = timeMs(m.groupValues[1])
            val end = timeMs(m.groupValues[2])
            i++
            val sb = StringBuilder()
            while (i < lines.size && lines[i].isNotBlank()) {
                if (ARROW.containsMatchIn(lines[i])) break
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
            val body = fields[format.indexOf("text").let { if (it < 0) fields.size - 1 else it }]
                .replace(ASS_OVERRIDE_REGEX, "")
                .replace("\\N", "\n").replace("\\n", "\n").replace("\\h", " ")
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
        val out = ArrayList<SubtitleCue>()
        for ((i, s) in stamps.withIndex()) {
            var nextDistinct: Long? = null
            for (j in i + 1 until stamps.size) {
                if (stamps[j].first > s.first) {
                    nextDistinct = stamps[j].first
                    break
                }
            }
            val end = nextDistinct ?: (s.first + 10_000L)
            if (s.second.isNotEmpty() && end > s.first) out.add(SubtitleCue(s.first, end, s.second))
        }
        return out
    }
}
