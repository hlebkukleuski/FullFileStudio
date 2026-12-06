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
import java.nio.ByteBuffer
import me.hlebkukleuski.fullfilestudio.core.security.ZeroCacheReadableSource

internal class SwPacket {
    var size = 0
    var ptsUs = 0L
}

internal interface SwPacketSource {
    fun next(buf: ByteBuffer, out: SwPacket): Boolean
    fun outputPts(outputIndex: Int, decoderPtsUs: Long): Long = decoderPtsUs
    fun close() {}
}

internal class FdMediaDataSource(private val source: ZeroCacheReadableSource) : MediaDataSource() {
    override fun readAt(position: Long, buffer: ByteArray, offset: Int, size: Int): Int {
        if (position >= source.size) return -1
        if (size <= 0) return 0
        val n = source.readAt(position, ByteBuffer.wrap(buffer, offset, size))
        return if (n <= 0) -1 else n
    }

    override fun getSize(): Long = source.size

    override fun close() {}
}

internal class ExtractorPacketSource(source: ZeroCacheReadableSource, track: Int, seekUs: Long) : SwPacketSource {
    private val ex = MediaExtractor()

    init {
        try {
            ex.setDataSource(FdMediaDataSource(source))
            ex.selectTrack(track)
            if (seekUs > 0L) ex.seekTo(seekUs, MediaExtractor.SEEK_TO_PREVIOUS_SYNC)
        } catch (t: Throwable) {
            try { ex.release() } catch (_: Throwable) {}
            throw t
        }
    }

    override fun close() {
        try { ex.release() } catch (_: Throwable) {}
    }

    override fun next(buf: ByteBuffer, out: SwPacket): Boolean {
        while (true) {
            if (ex.sampleTrackIndex < 0) return false
            val n = try { ex.readSampleData(buf, 0) } catch (_: IllegalArgumentException) { -2 }
            val pts = ex.sampleTime
            ex.advance()
            if (n == -2) continue
            if (n < 0) return false
            out.size = n
            out.ptsUs = pts
            return true
        }
    }
}

/**
 * Feeds AVI video chunks in decode order while computing monotonic display-order PTS
 * (handling packed B-frame reordering without decode-order vs display-order timestamp inversion,
 * and accounting for 0-byte drop/N-VOP chunks in bounded memory).
 */
internal class AviVideoPacketSource(
    private val demux: AviDemuxer,
    private val startIndex: Int
) : SwPacketSource {
    private var i = startIndex
    private var nonEmptyFed = 0
    private var accumulatedZeroSlots = 0
    private val zeroGaps = ArrayDeque<Pair<Int, Int>>() // (nonEmptyOrdinal, cumulativeZerosAtOrdinal)
    private var lastValidDecoderPtsUs = -1L

    override fun outputPts(outputIndex: Int, decoderPtsUs: Long): Long {
        var extraZeros = 0
        synchronized(zeroGaps) {
            for ((ord, cumZeros) in zeroGaps) {
                if (ord <= outputIndex) extraZeros = cumZeros else break
            }
            while (zeroGaps.size > 64 && zeroGaps.first().first < outputIndex - 32) {
                zeroGaps.removeFirst()
            }
        }
        val fallbackPtsUs = (startIndex.toLong() + outputIndex.toLong() + extraZeros.toLong()) * demux.frameDurationUs
        val minStartUs = startIndex.toLong() * demux.frameDurationUs
        if (decoderPtsUs >= minStartUs && (outputIndex == 0 || decoderPtsUs > lastValidDecoderPtsUs)) {
            lastValidDecoderPtsUs = decoderPtsUs
            return decoderPtsUs
        }
        return maxOf(fallbackPtsUs, lastValidDecoderPtsUs.coerceAtLeast(0L))
    }

    override fun next(buf: ByteBuffer, out: SwPacket): Boolean {
        while (i < demux.videoChunks.size) {
            val sz = demux.videoChunks.sizeAt(i)
            val pts = i * demux.frameDurationUs
            val chunkBytes = if (sz > 0) demux.readVideoChunkBytes(i) else null
            i++
            if (sz == 0 || chunkBytes == null) {
                accumulatedZeroSlots++
                continue
            }
            val bytes = demux.toAnnexB(chunkBytes)
            if (bytes.size > buf.capacity()) {
                accumulatedZeroSlots++
                continue
            }
            buf.clear()
            buf.put(bytes)
            out.size = bytes.size
            out.ptsUs = pts
            synchronized(zeroGaps) {
                if (accumulatedZeroSlots > 0) {
                    zeroGaps.addLast(nonEmptyFed to accumulatedZeroSlots)
                }
            }
            nonEmptyFed++
            return true
        }
        return false
    }
}

internal class AviAudioPacketSource(
    private val demux: AviDemuxer,
    private val st: AviDemuxer.AudioStream,
    startIndex: Int
) : SwPacketSource {
    private var i = startIndex
    private val mp3 = st.mimeType == MediaFormat.MIMETYPE_AUDIO_MPEG
    private var pending = ByteArray(0)
    private var pendingPtsUs = st.chunkStartUs(startIndex)

    override fun next(buf: ByteBuffer, out: SwPacket): Boolean {
        if (!mp3) {
            while (i < st.chunks.size) {
                val pts = st.chunkStartUs(i)
                val bytes = demux.readAudioChunkBytes(st, i)
                i++
                if (bytes == null) continue
                if (bytes.size > buf.capacity()) continue
                buf.clear()
                buf.put(bytes)
                out.size = bytes.size
                out.ptsUs = pts
                return true
            }
            return false
        }
        while (true) {
            val frame = takeMp3Frame()
            if (frame != null) {
                if (frame.first.size > buf.capacity()) continue
                buf.clear()
                buf.put(frame.first)
                out.size = frame.first.size
                out.ptsUs = pendingPtsUs
                pendingPtsUs += frame.second
                return true
            }
            if (i >= st.chunks.size) return false
            val bytes = demux.readAudioChunkBytes(st, i) ?: ByteArray(0)
            if (pending.isEmpty()) pendingPtsUs = maxOf(pendingPtsUs, st.chunkStartUs(i))
            i++
            pending = if (pending.isEmpty()) bytes else pending + bytes
        }
    }

    private fun mp3FrameInfo(b: ByteArray, p: Int): Pair<Int, Long>? {
        if (p + 4 > b.size) return null
        val h = ((b[p].toInt() and 0xFF) shl 24) or ((b[p + 1].toInt() and 0xFF) shl 16) or ((b[p + 2].toInt() and 0xFF) shl 8) or (b[p + 3].toInt() and 0xFF)
        if ((h ushr 21) and 0x7FF != 0x7FF) return null
        val ver = (h ushr 19) and 3
        val layer = (h ushr 17) and 3
        val brIdx = (h ushr 12) and 0xF
        val srIdx = (h ushr 10) and 3
        val pad = (h ushr 9) and 1
        if (ver == 1 || layer == 0 || brIdx == 0 || brIdx == 15 || srIdx == 3) return null
        val v1 = ver == 3
        val l = 4 - layer
        val tableV1 = arrayOf(
            intArrayOf(0, 32, 64, 96, 128, 160, 192, 224, 256, 288, 320, 352, 384, 416, 448),
            intArrayOf(0, 32, 48, 56, 64, 80, 96, 112, 128, 160, 192, 224, 256, 320, 384),
            intArrayOf(0, 32, 40, 48, 56, 64, 80, 96, 112, 128, 160, 192, 224, 256, 320)
        )
        val tableV2 = arrayOf(
            intArrayOf(0, 32, 48, 56, 64, 80, 96, 112, 128, 144, 160, 176, 192, 224, 256),
            intArrayOf(0, 8, 16, 24, 32, 40, 48, 56, 64, 80, 96, 112, 128, 144, 160),
            intArrayOf(0, 8, 16, 24, 32, 40, 48, 56, 64, 80, 96, 112, 128, 144, 160)
        )
        val br = (if (v1) tableV1 else tableV2)[l - 1][brIdx] * 1000
        val baseSr = intArrayOf(44100, 48000, 32000)[srIdx]
        val sr = when (ver) { 3 -> baseSr; 2 -> baseSr / 2; else -> baseSr / 4 }
        val samples = when {
            l == 1 -> 384
            l == 3 && !v1 -> 576
            else -> 1152
        }
        val len = when (l) {
            1 -> (12 * br / sr + pad) * 4
            else -> samples / 8 * br / sr + pad
        }
        if (len < 4) return null
        return len to samples * 1_000_000L / sr
    }

    private fun takeMp3Frame(): Pair<ByteArray, Long>? {
        var p = 0
        while (p + 4 <= pending.size) {
            val info = mp3FrameInfo(pending, p)
            if (info != null) {
                val end = p + info.first
                if (end > pending.size) {
                    pending = pending.copyOfRange(p, pending.size)
                    return null
                }
                val nextOk = end + 4 > pending.size || mp3FrameInfo(pending, end) != null
                if (nextOk) {
                    val frame = pending.copyOfRange(p, end)
                    pending = pending.copyOfRange(end, pending.size)
                    return frame to info.second
                }
            }
            p++
        }
        pending = if (pending.size > 3) pending.copyOfRange(pending.size - 3, pending.size) else pending
        return null
    }
}
