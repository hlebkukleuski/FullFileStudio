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

import android.graphics.BitmapFactory
import android.graphics.Color
import android.media.MediaFormat
import android.os.ParcelFileDescriptor
import java.io.ByteArrayOutputStream
import me.hlebkukleuski.fullfilestudio.core.security.ZeroCacheReadableSource
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class MediaPipelineRegressionTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private fun le32(v: Int): ByteArray = byteArrayOf(
        (v and 0xFF).toByte(),
        ((v ushr 8) and 0xFF).toByte(),
        ((v ushr 16) and 0xFF).toByte(),
        ((v ushr 24) and 0xFF).toByte()
    )

    private fun le16(v: Int): ByteArray = byteArrayOf(
        (v and 0xFF).toByte(),
        ((v ushr 8) and 0xFF).toByte()
    )

    private fun chunk(id: String, payload: ByteArray): ByteArray {
        val out = ByteArrayOutputStream()
        out.write(id.toByteArray(Charsets.US_ASCII))
        out.write(le32(payload.size))
        out.write(payload)
        if ((payload.size and 1) != 0) out.write(0)
        return out.toByteArray()
    }

    private fun listChunk(listType: String, content: ByteArray): ByteArray {
        return chunk("LIST", listType.toByteArray(Charsets.US_ASCII) + content)
    }

    @Test
    fun aviDemuxerCalculatesAdpcmByteRateMapsM4s2AndMatchesIdx1Offsets() {
        val dummyFile = tempFolder.newFile("dummy.bin").apply { writeBytes(ByteArray(32)) }
        ParcelFileDescriptor.open(dummyFile, ParcelFileDescriptor.MODE_READ_ONLY).use { pfd ->
            val dummyDemux = AviDemuxer(ZeroCacheReadableSource(pfd.fileDescriptor), skipParse = false)
            assertFalse(dummyDemux.isValidAvi)
        }

        val audioStream = AviDemuxer.AudioStream(1).apply {
            formatTag = 0x11 // 4-bit IMA ADPCM
            sampleRate = 44_100
            channels = 2
            bitsPerSample = 4
            byteRate = 0 // Force bytesPerSecond() fallback computation
            chunks.add(0L, 4_410)
            chunks.add(4_410L, 4_410)
        }
        // Expected bytesPerSecond = 44100 * 2 * 4 / 8 = 44100 bytes/sec -> 4410 bytes = 100_000 us
        assertEquals(100_000L, audioStream.chunkStartUs(1))

        val avih = ByteArray(56).apply {
            System.arraycopy(le32(33_333), 0, this, 0, 4)
            System.arraycopy(le32(2), 0, this, 16, 4) // dwTotalFrames
            System.arraycopy(le32(1), 0, this, 24, 4) // dwStreams
            System.arraycopy(le32(16), 0, this, 32, 4) // dwWidth
            System.arraycopy(le32(16), 0, this, 36, 4) // dwHeight
        }
        val strh = ByteArray(56).apply {
            System.arraycopy("vids".toByteArray(Charsets.US_ASCII), 0, this, 0, 4)
            System.arraycopy("M4S2".toByteArray(Charsets.US_ASCII), 0, this, 4, 4)
            System.arraycopy(le32(1), 0, this, 20, 4) // dwScale
            System.arraycopy(le32(30), 0, this, 24, 4) // dwRate
        }
        val strf = ByteArray(40).apply {
            System.arraycopy(le32(40), 0, this, 0, 4)
            System.arraycopy(le32(16), 0, this, 4, 4)
            System.arraycopy(le32(16), 0, this, 8, 4)
            System.arraycopy(le16(1), 0, this, 12, 2)
            System.arraycopy(le16(24), 0, this, 14, 2)
            System.arraycopy("M4S2".toByteArray(Charsets.US_ASCII), 0, this, 16, 4)
        }
        val strl = listChunk("strl", chunk("strh", strh) + chunk("strf", strf))
        val hdrl = listChunk("hdrl", chunk("avih", avih) + strl)
        val c0 = chunk("00dc", byteArrayOf(0x00, 0x00, 0x01, 0xB6.toByte()))
        val c1 = chunk("00dc", byteArrayOf(0x00, 0x00, 0x01, 0xB6.toByte()))
        val movi = listChunk("movi", c0 + c1)
        val idx1 = chunk(
            "idx1",
            // Two equal-sized 4-byte chunks at movi-relative offsets 4 and 16; ONLY chunk 1 is a keyframe (0x10)
            "00dc".toByteArray(Charsets.US_ASCII) + le32(0) + le32(4) + le32(4) +
                "00dc".toByteArray(Charsets.US_ASCII) + le32(0x10) + le32(16) + le32(4)
        )
        val riffPayload = "AVI ".toByteArray(Charsets.US_ASCII) + hdrl + movi + idx1
        val aviBytes = "RIFF".toByteArray(Charsets.US_ASCII) + le32(riffPayload.size) + riffPayload

        val aviFile = tempFolder.newFile("m4s2_idx1.avi").apply { writeBytes(aviBytes) }
        ParcelFileDescriptor.open(aviFile, ParcelFileDescriptor.MODE_READ_ONLY).use { pfd ->
            val demux = AviDemuxer(ZeroCacheReadableSource(pfd.fileDescriptor))
            assertTrue("Expected valid AVI container", demux.isValidAvi)
            assertEquals(MediaFormat.MIMETYPE_VIDEO_MPEG4, demux.videoMimeType)
            assertEquals(2, demux.videoChunks.size)
            assertFalse("First 4-byte chunk without idx1 key flag must not match second chunk's key flag", demux.isKeyFrame(0))
            assertTrue("Second 4-byte chunk with idx1 0x10 key flag must be reported as keyframe", demux.isKeyFrame(1))
        }
    }

    private fun ebmlId(id: Long): ByteArray {
        val bytes = ArrayList<Byte>(4)
        var v = id
        while (v > 0L) {
            bytes.add((v and 0xFF).toByte())
            v = v ushr 8
        }
        return bytes.reversed().toByteArray()
    }

    private fun ebmlSize(size: Long): ByteArray {
        return when {
            size < 0x7F -> byteArrayOf((0x80L or size).toByte())
            size < 0x3FFF -> byteArrayOf((0x40L or (size ushr 8)).toByte(), (size and 0xFF).toByte())
            else -> byteArrayOf(
                (0x20L or (size ushr 16)).toByte(),
                ((size ushr 8) and 0xFF).toByte(),
                (size and 0xFF).toByte()
            )
        }
    }

    private fun ebmlElement(id: Long, payload: ByteArray): ByteArray = ebmlId(id) + ebmlSize(payload.size.toLong()) + payload

    private fun ebmlVintInt(v: Int): ByteArray = ebmlSize(v.toLong())

    @Test
    fun matroskaExtractsPostClusterTracksViaSeekHeadExcludesHdmvTextStAndRespectsCancellation() {
        val ebmlHeader = ebmlElement(
            0x1A45DFA3L,
            ebmlElement(0x4286L, byteArrayOf(1)) + ebmlElement(0x4282L, "matroska".toByteArray())
        )
        val info = ebmlElement(0x1549A966L, ebmlElement(0x2AD7B1L, byteArrayOf(0x0F, 0x42, 0x40))) // 1_000_000 ns
        val utf8Track = ebmlElement(
            0xAEL,
            ebmlElement(0xD7L, byteArrayOf(1)) +
                ebmlElement(0x83L, byteArrayOf(0x11)) +
                ebmlElement(0x86L, "S_TEXT/UTF8".toByteArray()) +
                ebmlElement(0x22B59CL, "eng".toByteArray())
        )
        val textStTrack = ebmlElement(
            0xAEL,
            ebmlElement(0xD7L, byteArrayOf(2)) +
                ebmlElement(0x83L, byteArrayOf(0x11)) +
                ebmlElement(0x86L, "S_HDMV/TEXTST".toByteArray())
        )
        val tracks = ebmlElement(0x1654AE6BL, utf8Track + textStTrack)
        val blk1 = ebmlElement(0xA3L, ebmlVintInt(1) + byteArrayOf(0x03, 0xE8.toByte(), 0x00) + "After-cluster subtitle".toByteArray())
        val blk2 = ebmlElement(0xA3L, ebmlVintInt(2) + byteArrayOf(0x03, 0xE8.toByte(), 0x00) + byteArrayOf(0x01, 0x02, 0x03))
        val cluster = ebmlElement(0x1F43B675L, ebmlElement(0xE7L, byteArrayOf(0)) + blk1 + blk2)

        // Place Tracks AFTER Cluster and reference it from SeekHead
        fun buildSeekHead(tracksRelPos: Int): ByteArray {
            val posBytes = ByteArrayOutputStream().apply {
                if (tracksRelPos > 0xFF) write((tracksRelPos ushr 8) and 0xFF)
                write(tracksRelPos and 0xFF)
            }.toByteArray()
            val seek = ebmlElement(
                0x4DBBL,
                ebmlElement(0x53ABL, ebmlId(0x1654AE6BL)) + ebmlElement(0x53ACL, posBytes)
            )
            return ebmlElement(0x114D9B74L, seek)
        }
        var seekHead = buildSeekHead(0)
        val tracksOffset = seekHead.size + info.size + cluster.size
        seekHead = buildSeekHead(tracksOffset)
        val adjustedTracksOffset = seekHead.size + info.size + cluster.size
        if (adjustedTracksOffset != tracksOffset) {
            seekHead = buildSeekHead(adjustedTracksOffset)
        }
        val segment = ebmlElement(0x18538067L, seekHead + info + cluster + tracks)
        val mkv = ebmlHeader + segment

        val reader = MatroskaSubtitleExtractor.Reader { off, dst, dstOff, len ->
            if (off >= mkv.size) -1 else {
                val n = minOf(len.toLong(), mkv.size - off).toInt()
                System.arraycopy(mkv, off.toInt(), dst, dstOff, n)
                n
            }
        }
        val extracted = MatroskaSubtitleExtractor.read(reader, mkv.size.toLong())
        assertEquals("Only S_TEXT/UTF8 must be extracted; S_HDMV/TEXTST must be excluded", 1, extracted.size)
        assertEquals("After-cluster subtitle", extracted[0].track.textAt(1_500L))

        val cancelled = MatroskaSubtitleExtractor.read(reader, mkv.size.toLong(), isCancelled = { true })
        assertTrue("Cancelled read must return empty immediately", cancelled.isEmpty())
    }

    @Test
    fun graphicalSubtitleDecoderFlushesPgsEndOnEmptyDisplaySetAndUsesDvbObjectCoords() {
        fun pgsSeg(type: Int, payload: ByteArray): ByteArray =
            byteArrayOf(type.toByte(), ((payload.size ushr 8) and 0xFF).toByte(), (payload.size and 0xFF).toByte()) + payload

        val openSet = pgsSeg(
            0x16,
            byteArrayOf(
                0x01, 0x40, 0x00, 0xC8.toByte(), 0x10, 0x00, 0x00, 0x80.toByte(), 0x00, 0x00, 0x01,
                0x00, 0x00, 0x00, 0x00, 0x00, 0x0A, 0x00, 0x0F
            )
        ) + pgsSeg(0x14, byteArrayOf(0x00, 0x00, 0x01, 0xEB.toByte(), 0x80.toByte(), 0x80.toByte(), 0xFF.toByte())) +
            pgsSeg(
                0x15,
                byteArrayOf(
                    0x00, 0x00, 0x00, 0xC0.toByte(), 0x00, 0x00, 0x0B,
                    0x00, 0x02, 0x00, 0x02,
                    0x01, 0x01, 0x00, 0x00,
                    0x01, 0x01, 0x00, 0x00
                )
            ) + pgsSeg(0x80, ByteArray(0))
        // Empty PCS display set at 3.5s should close the previous cue (which started at 1.0s with dur=0)
        val closeSet = pgsSeg(
            0x16,
            byteArrayOf(0x01, 0x40, 0x00, 0xC8.toByte(), 0x10, 0x00, 0x01, 0x00, 0x00, 0x00, 0x00)
        ) + pgsSeg(0x80, ByteArray(0))

        val pgsTrack = GraphicalSubtitleDecoder.decodeTrack(
            "S_HDMV/PGS",
            listOf(Triple(1_000_000L, 0L, openSet), Triple(3_500_000L, 0L, closeSet))
        )
        assertNotNull(pgsTrack)
        assertEquals(1, pgsTrack!!.cues.size)
        assertEquals(1_000L, pgsTrack.cues[0].startMs)
        assertEquals(3_500L, pgsTrack.cues[0].endMs)

        // DVB subtitle with object (objId=7) placed inside 40x20 region at (objX=12, objY=4)
        fun dvbSeg(type: Int, pageId: Int, payload: ByteArray): ByteArray =
            byteArrayOf(
                0x0F,
                type.toByte(),
                ((pageId ushr 8) and 0xFF).toByte(),
                (pageId and 0xFF).toByte(),
                ((payload.size ushr 8) and 0xFF).toByte(),
                (payload.size and 0xFF).toByte()
            ) + payload

        val clutPayload = byteArrayOf(
            0x00, 0x00, // clutId=0
            0x01, 0x01, 81, 240.toByte(), 90, 0 // entry 1: full-range opaque red
        )
        val pcsPayload = byteArrayOf(
            0x01, 0x08, // timeout=1, state=2 (mode change)
            0x00, 0x00, 0x00, 0x64, 0x00, 0x32 // regionId=0 at rx=100, ry=50
        )
        val rcsPayload = byteArrayOf(
            0x00, 0x00, // regionId=0
            0x00, 40, 0x00, 20, // width=40, height=20
            0x04, // depth 2-bit
            0x00, // clutId=0
            0x00, 0x00, // bg
            0x00, 0x07, 0x00, 12, 0x00, 4 // objId=7 at objX=12, objY=4
        )
        // Top field: two 0x10 2-bit strings separated by 0xF0 newline (4 pixels of index 1 on y=4, then y=6)
        val topField = byteArrayOf(
            0x10, 0x55, 0x00, // 4 pixels of color 1 + end-of-string
            0xF0.toByte(), // end of line (y += 2, x = baseX = 12)
            0x10, 0x55, 0x00, // 4 pixels of color 1 + end-of-string
            0xF0.toByte()
        )
        val odsPayload = byteArrayOf(
            0x00, 0x07, // objId=7
            0x00, // codingMethod=0 (pixel)
            0x00, topField.size.toByte(), // topLen
            0x00, 0x00 // botLen
        ) + topField
        val dvbPkt = dvbSeg(0x12, 0, clutPayload) +
            dvbSeg(0x10, 0, pcsPayload) +
            dvbSeg(0x11, 0, rcsPayload) +
            dvbSeg(0x13, 0, odsPayload)

        val dvbTrack = GraphicalSubtitleDecoder.decodeTrack("S_DVBSUB", listOf(Triple(1_000_000L, 1_000_000L, dvbPkt)))
        assertNotNull("DVB subtitle must decode into a graphical cue", dvbTrack)
        val dvbCue = dvbTrack!!.cues.single()
        val dvbPng = dvbCue.bitmapPng!!
        val dvbBmp = BitmapFactory.decodeByteArray(dvbPng, 0, dvbPng.size)!!
        assertEquals("Pixel at (0, 0) must remain transparent", 0, Color.alpha(dvbBmp.getPixel(0, 0)))
        assertTrue("Row at (objX=12, objY=4) must have opaque pixel", Color.alpha(dvbBmp.getPixel(13, 4)) > 200)
        assertTrue("After 0xF0 newline, x must reset to baseX=12 at y=6", Color.alpha(dvbBmp.getPixel(13, 6)) > 200)
        dvbBmp.recycle()
    }

    @Test
    fun mediaEngineCanHandleFiltersHeifAvifRequiresAudioExtensionForRawMpegAndChecksQtAtoms() {
        val engine = MediaEngineImpl()
        fun ftyp(brand: String): ByteArray {
            val b = ByteArray(16)
            b[3] = 16
            System.arraycopy("ftyp".toByteArray(Charsets.US_ASCII), 0, b, 4, 4)
            System.arraycopy(brand.toByteArray(Charsets.US_ASCII), 0, b, 8, 4)
            System.arraycopy(brand.toByteArray(Charsets.US_ASCII), 0, b, 12, 4)
            return b
        }
        assertFalse(engine.canHandle(ftyp("heic"), "bin"))
        assertFalse(engine.canHandle(ftyp("avif"), ""))
        assertFalse(engine.canHandle(ftyp("msf1"), ""))
        assertTrue(engine.canHandle(ftyp("isom"), ""))

        val mp3Frame = byteArrayOf(0xFF.toByte(), 0xFB.toByte(), 0x90.toByte(), 0x00, 0x00, 0x00)
        assertFalse("Raw MPEG frame without audio extension must not claim .bin files", engine.canHandle(mp3Frame, "bin"))
        assertTrue("Raw MPEG frame with .mp3 extension must be accepted", engine.canHandle(mp3Frame, "mp3"))

        val fakeShortMoov = byteArrayOf(0, 0, 0, 4, 'm'.code.toByte(), 'o'.code.toByte(), 'o'.code.toByte(), 'v'.code.toByte(), 0, 0, 0, 0)
        assertFalse("QT atom with size < 8 must be rejected", engine.canHandle(fakeShortMoov, "bin"))

        val validMoov = byteArrayOf(0, 0, 0, 24, 'm'.code.toByte(), 'o'.code.toByte(), 'o'.code.toByte(), 'v'.code.toByte(), 0, 0, 0, 0)
        assertTrue("Valid QT moov atom must be accepted", engine.canHandle(validMoov, "bin"))
    }

    @Test
    fun swClockMaintainsMonotonicMediaTimeAcrossSpeedSwitchesAndWaitingStates() {
        var fakeNs = 1_000_000_000L
        val clock = SwClock(startUs = 500_000L, initialSpeed = 1.0f, nanoTimeProvider = { fakeNs })
        assertEquals(1.0f, clock.currentSpeed(), 0.001f)
        assertEquals(500_000L, clock.nowUs())

        // 200 ms elapsed at 1.0x -> +200_000 us = 700_000 us
        fakeNs += 200_000_000L
        assertEquals(700_000L, clock.nowUs())

        // Switch to 2.0x -> 100 ms elapsed = +200_000 us -> 900_000 us
        clock.updateSpeed(2.0f)
        assertEquals(2.0f, clock.currentSpeed(), 0.001f)
        assertEquals(700_000L, clock.nowUs())
        fakeNs += 100_000_000L
        assertEquals(900_000L, clock.nowUs())

        // Switch to 0.5x -> 200 ms elapsed = +100_000 us -> 1_000_000 us
        clock.updateSpeed(0.5f)
        assertEquals(900_000L, clock.nowUs())
        fakeNs += 200_000_000L
        assertEquals(1_000_000L, clock.nowUs())

        // Freeze while waiting for audio, then resume smoothly
        clock.updateSpeed(1.0f)
        clock.setWaitingForAudio(true)
        fakeNs += 500_000_000L
        assertEquals("Clock must remain frozen while waitingForAudio=true", 1_000_000L, clock.nowUs())
        clock.setWaitingForAudio(false)
        fakeNs += 150_000_000L
        assertEquals(1_150_000L, clock.nowUs())

        // detaching null resets waiting state and preserves monotonic anchor
        clock.detachAudio(null)
        assertEquals(1_150_000L, clock.nowUs())
    }

    @Test
    fun matroskaHeaderProbeExtractsAudioNamesChannelsAndForcedSubtitleFlags() {
        fun ebmlId(id: Long): ByteArray {
            val out = java.io.ByteArrayOutputStream()
            var shift = 24
            while (shift > 0 && ((id ushr shift) and 0xFFL) == 0L) shift -= 8
            while (shift >= 0) { out.write(((id ushr shift) and 0xFFL).toInt()); shift -= 8 }
            return out.toByteArray()
        }
        fun ebmlSize(n: Int): ByteArray = when {
            n < 0x7F -> byteArrayOf((0x80 or n).toByte())
            n < 0x3FFF -> byteArrayOf((0x40 or (n ushr 8)).toByte(), (n and 0xFF).toByte())
            else -> byteArrayOf(
                (0x20 or (n ushr 16)).toByte(),
                ((n ushr 8) and 0xFF).toByte(),
                (n and 0xFF).toByte()
            )
        }
        fun el(id: Long, body: ByteArray): ByteArray = ebmlId(id) + ebmlSize(body.size) + body
        fun uEl(id: Long, v: Int): ByteArray = el(id, byteArrayOf(v.toByte()))
        fun sEl(id: Long, s: String): ByteArray = el(id, s.toByteArray(Charsets.UTF_8))

        val audioTrack1 = el(
            0xAEL,
            uEl(0xD7L, 1) + uEl(0x83L, 2) + sEl(0x86L, "A_AAC") +
                sEl(0x22B59CL, "rus") + sEl(0x536EL, "Дубляж") +
                el(0xE1L, uEl(0x9FL, 6)) + uEl(0x88L, 1)
        )
        val audioTrack2 = el(
            0xAEL,
            uEl(0xD7L, 2) + uEl(0x83L, 2) + sEl(0x86L, "A_AAC") +
                sEl(0x22B59CL, "ger") + sEl(0x536EL, "Original") +
                el(0xE1L, uEl(0x9FL, 2)) + uEl(0x88L, 0)
        )
        val forcedSubTrack = el(
            0xAEL,
            uEl(0xD7L, 3) + uEl(0x83L, 0x11) + sEl(0x86L, "S_TEXT/UTF8") +
                sEl(0x22B59CL, "rus") + sEl(0x536EL, "Надписи") +
                uEl(0x88L, 1) + uEl(0x55AAL, 1)
        )
        val tracks = el(0x1654AE6BL, audioTrack1 + audioTrack2 + forcedSubTrack)
        val info = el(0x1549A966L, el(0x2AD7B1L, byteArrayOf(0x0F, 0x42, 0x40))) // 1_000_000 ns
        val subPayload = "Надпись на стене".toByteArray(Charsets.UTF_8)
        val block = byteArrayOf(0x83.toByte(), 0x00, 0x00, 0x00) + subPayload
        val cluster = el(0x1F43B675L, uEl(0xE7L, 1) + el(0xA0L, el(0xA1L, block) + el(0x9BL, byteArrayOf(0x07, 0xD0.toByte()))))
        val mkv = el(0x1A45DFA3L, byteArrayOf(0x42, 0x86.toByte(), 0x81.toByte(), 0x01)) +
            el(0x18538067L, info + tracks + cluster)

        val reader = MatroskaSubtitleExtractor.Reader { off, dst, dstOff, len ->
            if (off >= mkv.size) -1 else {
                val n = minOf(len.toLong(), mkv.size - off).toInt()
                System.arraycopy(mkv, off.toInt(), dst, dstOff, n)
                n
            }
        }
        val audioMeta = MatroskaSubtitleExtractor.readAudioTrackMetadata(reader, mkv.size.toLong())
        assertEquals(2, audioMeta.size)
        assertEquals("Дубляж", audioMeta[0].name)
        assertEquals("rus", audioMeta[0].language)
        assertEquals(6, audioMeta[0].channels)
        assertTrue(audioMeta[0].isDefault)
        assertEquals("Original", audioMeta[1].name)
        assertEquals("ger", audioMeta[1].language)
        assertEquals(2, audioMeta[1].channels)
        assertFalse(audioMeta[1].isDefault)

        val subs = MatroskaSubtitleExtractor.read(reader, mkv.size.toLong())
        assertEquals(1, subs.size)
        assertTrue("Forced flag (0x55AA) must be preserved on MKV subtitle track", subs[0].isForced)
        assertTrue("Default flag (0x88) must be preserved on MKV subtitle track", subs[0].isDefault)
        assertEquals("Надписи", subs[0].label)
        assertEquals("Надпись на стене", subs[0].track.textAt(500L))
    }

    @Test(timeout = 2000L)
    fun matroskaDepthCapPreventsStackOverflowAndClampsNegativeRelativeTimecodes() {
        // Build 400-level deeply nested ID_AUDIO (0xE1) inside a TrackEntry -> must not StackOverflow
        var nested = ebmlElement(0x9FL, byteArrayOf(2))
        repeat(400) {
            nested = ebmlElement(0xE1L, nested)
        }
        val trackEntry = ebmlElement(
            0xAEL,
            ebmlElement(0xD7L, byteArrayOf(1)) + ebmlElement(0x83L, byteArrayOf(2)) + nested
        )
        val tracks = ebmlElement(0x1654AE6BL, trackEntry)
        val mkvNested = ebmlElement(0x1A45DFA3L, ebmlElement(0x4286L, byteArrayOf(1))) +
            ebmlElement(0x18538067L, tracks)
        val nestedReader = MatroskaSubtitleExtractor.Reader { off, dst, dstOff, len ->
            if (off >= mkvNested.size) -1 else {
                val n = minOf(len.toLong(), mkvNested.size - off).toInt()
                System.arraycopy(mkvNested, off.toInt(), dst, dstOff, n)
                n
            }
        }
        val parsed = MatroskaSubtitleExtractor.readAudioTrackMetadata(nestedReader, mkvNested.size.toLong())
        assertEquals(1, parsed.size)

        // Negative relative block timecode (clusterTc = 0, rel = -500) must clamp to startMs == 0
        val subTrack = ebmlElement(
            0xAEL,
            ebmlElement(0xD7L, byteArrayOf(1)) + ebmlElement(0x83L, byteArrayOf(0x11)) +
                ebmlElement(0x86L, "S_TEXT/UTF8".toByteArray())
        )
        val relNeg500 = (-500).toShort()
        val block = byteArrayOf(
            0x81.toByte(),
            ((relNeg500.toInt() ushr 8) and 0xFF).toByte(),
            (relNeg500.toInt() and 0xFF).toByte(),
            0x00
        ) + "Preroll line".toByteArray(Charsets.UTF_8)
        val cluster = ebmlElement(
            0x1F43B675L,
            ebmlElement(0xE7L, byteArrayOf(0)) + ebmlElement(0xA0L, ebmlElement(0xA1L, block) + ebmlElement(0x9BL, byteArrayOf(0x07, 0xD0.toByte())))
        )
        val mkvNeg = ebmlElement(0x1A45DFA3L, ebmlElement(0x4286L, byteArrayOf(1))) +
            ebmlElement(0x18538067L, ebmlElement(0x1654AE6BL, subTrack) + cluster)
        val negReader = MatroskaSubtitleExtractor.Reader { off, dst, dstOff, len ->
            if (off >= mkvNeg.size) -1 else {
                val n = minOf(len.toLong(), mkvNeg.size - off).toInt()
                System.arraycopy(mkvNeg, off.toInt(), dst, dstOff, n)
                n
            }
        }
        val subs = MatroskaSubtitleExtractor.read(negReader, mkvNeg.size.toLong())
        assertEquals(1, subs.size)
        assertEquals(0L, subs[0].track.cues.single().startMs)
        assertEquals("Preroll line", subs[0].track.textAt(500L))
    }
}
