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

import android.media.MediaDataSource
import android.media.MediaExtractor
import android.media.MediaFormat
import java.io.FileDescriptor
import java.nio.ByteBuffer
import java.util.Locale
import kotlinx.coroutines.CancellationException
import me.hlebkukleuski.fullfilestudio.core.engine.FileSignatureDetector
import me.hlebkukleuski.fullfilestudio.core.security.ZeroCacheReadableSource

/**
 * Stateless entry points executed inside `:render` (`isolatedProcess`) for probing untrusted media
 * containers, parsing AVI chunk tables, and extracting embedded or external subtitle tracks.
 */
object IsolatedMediaWorker {

    private const val MAX_EXTERNAL_SUBTITLE_BYTES = 16 * 1024 * 1024

    fun probeMedia(fd: FileDescriptor, extensionHint: String): String {
        val src = ZeroCacheReadableSource(fd)
        if (src.size == 0L) return "SECURITY_CORRUPTED"
        if (MediaDrmDetector.isDrmProtected(src)) {
            return MediaDrmDetector.MEDIA_DRM_ERROR
        }
        val header = ByteArray(576)
        val read = src.readAt(0L, ByteBuffer.wrap(header)).coerceAtLeast(0)
        val detected = FileSignatureDetector.resolveFormat(
            fd = fd,
            headerBuffer = ByteBuffer.wrap(header, 0, read),
            extensionHint = extensionHint,
            fileSize = src.size
        )
        return "OK:${detected.name}"
    }

    fun parseAviIndex(fd: FileDescriptor): ByteArray? {
        val src = ZeroCacheReadableSource(fd)
        if (src.size <= 12L) return ByteArray(0)
        val demuxer = AviDemuxer(src)
        if (!demuxer.isValidAvi) return ByteArray(0)
        return AviIndexCodec.encode(demuxer)
    }

    @Suppress("UNUSED_PARAMETER")
    fun extractEmbeddedSubtitles(fd: FileDescriptor, extensionHint: String): ByteArray? {
        val src = ZeroCacheReadableSource(fd)
        if (src.size <= 0L) return null
        val tracks = extractEmbeddedSubtitlesFromSource(src)
        if (tracks.isEmpty()) return ByteArray(0)
        return SubtitleTrackCodec.encode(tracks)
    }

    fun parseExternalSubtitles(fd: FileDescriptor, nameHint: String): ByteArray? {
        val src = ZeroCacheReadableSource(fd)
        val totalSize = src.size
        // Return null for non-seekable/unknown-size streams so caller falls back to openInputStream().
        if (totalSize <= 0L) return null
        if (totalSize > MAX_EXTERNAL_SUBTITLE_BYTES) return ByteArray(0)
        val len = totalSize.toInt()
        val buf = ByteArray(len)
        var off = 0
        while (off < len) {
            val read = src.readAt(off.toLong(), ByteBuffer.wrap(buf, off, len - off))
            if (read <= 0) break
            off += read
        }
        if (off <= 0) return ByteArray(0)
        val exact = if (off == len) buf else buf.copyOf(off)
        val track = SubtitleTrackParser.parse(exact, nameHint) ?: return ByteArray(0)
        return SubtitleTrackCodec.encode(listOf(EmbeddedSubtitle(nameHint, null, track)))
    }

    internal fun extractEmbeddedSubtitlesFromSource(
        src: ZeroCacheReadableSource,
        isCancelled: () -> Boolean = { false }
    ): List<EmbeddedSubtitle> {
        val reader = MatroskaSubtitleExtractor.Reader { off, dst, dstOff, len ->
            src.readAt(off, ByteBuffer.wrap(dst, dstOff, len))
        }
        val head = ByteArray(4)
        if (reader.read(0L, head, 0, 4) == 4 && MatroskaSubtitleExtractor.isMatroska(head)) {
            return MatroskaSubtitleExtractor.read(reader, src.size, isCancelled = isCancelled)
        }
        return extractTextTracks(src)
    }

    private fun extractTextTracks(src: ZeroCacheReadableSource): List<EmbeddedSubtitle> {
        val ex = MediaExtractor()
        return try {
            ex.setDataSource(object : MediaDataSource() {
                override fun readAt(position: Long, buffer: ByteArray, offset: Int, size: Int): Int {
                    if (size <= 0) return 0
                    if (position >= src.size) return -1
                    return src.readAt(position, ByteBuffer.wrap(buffer, offset, size))
                }

                override fun getSize(): Long = src.size

                override fun close() {}
            })
            val tracks = ArrayList<Pair<Int, MediaFormat>>()
            var durUs = 0L
            for (i in 0 until ex.trackCount) {
                val f = ex.getTrackFormat(i)
                val mime = f.getString(MediaFormat.KEY_MIME)?.lowercase(Locale.ROOT) ?: continue
                if (f.containsKey(MediaFormat.KEY_DURATION)) durUs = maxOf(durUs, f.getLong(MediaFormat.KEY_DURATION))
                if (mime.startsWith("text/") || mime.contains("subrip") || mime.contains("x-ssa") ||
                    mime.contains("x-ass") || mime.contains("pgs") || mime.contains("vobsub") || mime.contains("dvbsub")
                ) {
                    tracks.add(i to f)
                }
            }
            if (tracks.isEmpty()) return emptyList()
            tracks.forEach { ex.selectTrack(it.first) }
            val samples = HashMap<Int, ArrayList<Pair<Long, ByteArray>>>()
            val buf = ByteBuffer.allocate(512 * 1024)
            var count = 0
            var totalSampleBytes = 0L
            val maxTotalSampleBytes = 32L * 1024L * 1024L
            while (count < 200_000 && totalSampleBytes < maxTotalSampleBytes) {
                val ti = ex.sampleTrackIndex
                if (ti < 0) break
                buf.clear()
                val n = try { ex.readSampleData(buf, 0) } catch (_: Exception) { -1 }
                val pts = ex.sampleTime
                if (n >= 0) {
                    if (totalSampleBytes + n > maxTotalSampleBytes) break
                    val bytes = ByteArray(n)
                    buf.position(0)
                    buf.get(bytes, 0, n)
                    samples.getOrPut(ti) { ArrayList() }.add(pts to bytes)
                    totalSampleBytes += n
                    count++
                }
                if (!ex.advance()) break
            }
            val out = ArrayList<EmbeddedSubtitle>()
            for ((n, t) in tracks.withIndex()) {
                val list = samples[t.first] ?: continue
                val mime = t.second.getString(MediaFormat.KEY_MIME) ?: continue
                val track = SubtitleTrackParser.fromSamples(mime, list, durUs / 1000L) ?: continue
                val lang = t.second.getString(MediaFormat.KEY_LANGUAGE)?.takeIf { it.isNotBlank() && it != "und" }
                val isDef = t.second.containsKey(MediaFormat.KEY_IS_DEFAULT) && t.second.getInteger(MediaFormat.KEY_IS_DEFAULT) != 0
                val isForced = t.second.containsKey(MediaFormat.KEY_IS_FORCED_SUBTITLE) && t.second.getInteger(MediaFormat.KEY_IS_FORCED_SUBTITLE) != 0
                out.add(EmbeddedSubtitle("#${n + 1}", lang, track, isDefault = isDef, isForced = isForced))
            }
            out
        } catch (ce: CancellationException) {
            throw ce
        } catch (_: Exception) {
            emptyList()
        } finally {
            try { ex.release() } catch (_: Exception) {}
        }
    }
}
