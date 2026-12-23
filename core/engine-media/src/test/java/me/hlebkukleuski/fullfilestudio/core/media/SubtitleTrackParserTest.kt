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
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class SubtitleTrackParserTest {

    @Test
    fun srtInCp1251() {
        val srt = "1\r\n00:00:01,000 --> 00:00:02,500\r\nПривет, <i>мир</i>\r\n\r\n2\r\n00:00:03,000 --> 00:00:04,000\r\nLine one\r\nLine two\r\n"
        val t = SubtitleTrackParser.parse(srt.toByteArray(charset("windows-1251")), "movie.srt")!!
        assertNull(t.textAt(500))
        assertEquals("Привет, мир", t.textAt(1500))
        assertNull(t.textAt(2600))
        assertEquals("Line one\nLine two", t.textAt(3500))
    }

    @Test
    fun webVtt() {
        val vtt = "WEBVTT\n\nintro\n00:01.000 --> 00:02.000 align:start\nHello &amp; <b>bye</b>\n\n00:00:01.500 --> 00:00:03.000\nOverlap\n"
        val t = SubtitleTrackParser.parse(vtt.toByteArray(), "a.vtt")!!
        assertEquals("Hello & bye\nOverlap", t.textAt(1700))
        assertEquals("Overlap", t.textAt(2500))
    }

    @Test
    fun assLrcSbvMicroDvd() {
        val ass = "[Script Info]\nTitle: x\n\n[Events]\nFormat: Layer, Start, End, Style, Name, MarginL, MarginR, MarginV, Effect, Text\nDialogue: 0,0:00:01.00,0:00:02.00,Default,,0,0,0,,{\\b1}Bold, text\\Nnext\n"
        assertEquals("Bold, text\nnext", SubtitleTrackParser.parse(ass.toByteArray(), "a.ass")!!.textAt(1500))
        val lrc = "[ar:Someone]\n[00:01.50]First line\n[00:04.00][00:10.00]Chorus\n"
        val l = SubtitleTrackParser.parse(lrc.toByteArray(), "song.lrc")!!
        assertEquals("First line", l.textAt(2000))
        assertEquals("Chorus", l.textAt(5000))
        assertEquals("Chorus", l.textAt(12000))
        val sbv = "0:00:01.000,0:00:02.000\nSbv text\n"
        assertEquals("Sbv text", SubtitleTrackParser.parse(sbv.toByteArray(), "a.sbv")!!.textAt(1500))
        val sub = "{1}{1}25\n{25}{50}One|Two\n"
        assertEquals("One\nTwo", SubtitleTrackParser.parse(sub.toByteArray(), "a.sub")!!.textAt(1500))
    }

    @Test
    fun overlappingCuesEqualStartLrcGraphicalPgsAndCodecRoundTrip() {
        val manySrt = buildString {
            for (i in 1..20) {
                append(i).append("\r\n00:00:01,000 --> 00:00:10,000\r\nCue_").append(i).append("\r\n\r\n")
            }
        }
        val overlapTrack = SubtitleTrackParser.parse(manySrt.toByteArray(), "dense.srt")!!
        val activeAt5s = overlapTrack.activeCuesAt(5_000L)
        assertEquals("All 20 concurrent overlapping cues must remain active without 16-cue truncation", 20, activeAt5s.size)

        val lrcTies = "[00:02.00]Top line\n[00:02.00]Bottom translation\n"
        val lrcTrack = SubtitleTrackParser.parse(lrcTies.toByteArray(), "duet.lrc")!!
        val mergedAt2500 = lrcTrack.textAt(2_500L)!!
        assertTrue("Equal-timestamp LRC lines must both be preserved", mergedAt2500.contains("Top line") && mergedAt2500.contains("Bottom translation"))

        val pgsPacket = buildMinimalPgsDisplaySet()
        val pgsTrack = GraphicalSubtitleDecoder.decodeTrack("S_HDMV/PGS", listOf(Triple(1_000_000L, 2_000_000L, pgsPacket)))
        assertNotNull("PGS display set must decode into a graphical cue", pgsTrack)
        val graphicCue = pgsTrack!!.cues.single()
        assertTrue(graphicCue.isGraphical)
        assertEquals(2, graphicCue.rectW)
        assertEquals(2, graphicCue.rectH)
        val png = graphicCue.bitmapPng!!
        assertTrue(png.size > 8 && png[0] == 0x89.toByte() && png[1] == 'P'.code.toByte())

        val encoded = SubtitleTrackCodec.encode(
            listOf(
                EmbeddedSubtitle("English", "eng", overlapTrack),
                EmbeddedSubtitle("PGS", "rus", pgsTrack)
            )
        )
        val decoded = SubtitleTrackCodec.decode(encoded)
        assertEquals(2, decoded.size)
        assertEquals(20, decoded[0].track.activeCuesAt(5_000L).size)
        assertTrue(decoded[1].track.cues.single().isGraphical)
        assertEquals(png.size, decoded[1].track.cues.single().bitmapPng?.size)
    }

    private fun buildMinimalPgsDisplaySet(): ByteArray {
        val out = ByteArrayOutputStream()
        fun writeSeg(type: Int, payload: ByteArray) {
            out.write(type)
            out.write((payload.size ushr 8) and 0xFF)
            out.write(payload.size and 0xFF)
            out.write(payload)
        }
        // PCS (0x16): 320x200 canvas, compState=0x80, palId=0, 1 compObj(objId=0, x=10, y=15)
        writeSeg(
            0x16,
            byteArrayOf(
                0x01, 0x40, 0x00, 0xC8.toByte(), 0x10, 0x00, 0x00, 0x80.toByte(), 0x00, 0x00, 0x01,
                0x00, 0x00, 0x00, 0x00, 0x00, 0x0A, 0x00, 0x0F
            )
        )
        // PDS (0x14): palId=0, version=0, entry idx=1 white opaque (Y=235, Cr=128, Cb=128, A=255)
        writeSeg(
            0x14,
            byteArrayOf(0x00, 0x00, 0x01, 0xEB.toByte(), 0x80.toByte(), 0x80.toByte(), 0xFF.toByte())
        )
        // ODS (0x15): objId=0, ver=0, seq=0xC0 (first+last), len3=7, w=2, h=2, rle: 1,1,EOL, 1,1,EOL
        writeSeg(
            0x15,
            byteArrayOf(
                0x00, 0x00, 0x00, 0xC0.toByte(), 0x00, 0x00, 0x0B,
                0x00, 0x02, 0x00, 0x02,
                0x01, 0x01, 0x00, 0x00,
                0x01, 0x01, 0x00, 0x00
            )
        )
        // END (0x80)
        writeSeg(0x80, ByteArray(0))
        return out.toByteArray()
    }

    @Test(timeout = 2000L)
    fun duplicateTimestampSubtitleSamplesRunInLinearTime() {
        val sampleData = "Hello".toByteArray(Charsets.UTF_8)
        val samples = ArrayList<Triple<Long, Long, ByteArray>>(20_000)
        repeat(19_999) { samples.add(Triple(1_000_000L, -1L, sampleData)) }
        samples.add(Triple(2_500_000L, -1L, sampleData))
        val track = SubtitleTrackParser.fromTimedSamples("application/x-subrip", samples, 10_000L)
        org.junit.Assert.assertNotNull(track)
        org.junit.Assert.assertTrue(track!!.cues.isNotEmpty())
        org.junit.Assert.assertEquals(2_500L, track.cues.first().endMs)
    }

    @Test
    fun stripsAssVectorDrawingsPreservesLiteralAngleBracketsAndSkipsWebVttNotes() {
        val ass = """
            [Script Info]
            Title: Test
            [Events]
            Format: Layer, Start, End, Style, Name, MarginL, MarginR, MarginV, Effect, Text
            Dialogue: 0,0:00:01.00,0:00:03.00,Default,,0,0,0,,{\p1}m 0 0 l 100 0 100 100 0 100{\p0}
            Dialogue: 0,0:00:04.00,0:00:06.00,Default,,0,0,0,,Before {\p1}m 0 0 l 50 50{\p0} After
            Dialogue: 0,0:00:07.00,0:00:09.00,Default,,0,0,0,,{\pos(100,200)}Hello\NWorld
        """.trimIndent()
        val assTrack = SubtitleTrackParser.parse(ass.toByteArray(Charsets.UTF_8), "anime.ass")
        org.junit.Assert.assertNotNull(assTrack)
        assertEquals(null, assTrack!!.textAt(2_000L))
        assertEquals("Before  After", assTrack.textAt(5_000L))
        assertEquals("Hello\nWorld", assTrack.textAt(8_000L))

        // Embedded MKV ASS drawing block must also strip coordinates
        val mkvAssSamples = listOf(
            Triple(1_000_000L, 2_000_000L, "0,0,Default,,0,0,0,,{\\p1}m 0 0 l 20 20{\\p0}".toByteArray(Charsets.UTF_8)),
            Triple(4_000_000L, 2_000_000L, "1,0,Default,,0,0,0,,{\\pos(10,20)}Visible".toByteArray(Charsets.UTF_8))
        )
        val mkvTrack = SubtitleTrackParser.fromTimedSamples("text/x-ssa", mkvAssSamples)
        org.junit.Assert.assertNotNull(mkvTrack)
        assertEquals(null, mkvTrack!!.textAt(1_500L))
        assertEquals("Visible", mkvTrack.textAt(4_500L))

        // WebVTT NOTE block containing --> must be skipped; literal <Music> and x < 5 && y > 3 preserved; HTML tags stripped
        val vtt = """
            WEBVTT

            NOTE
            00:00:00.000 --> 00:00:02.000
            Comment line that must not appear

            00:00:03.000 --> 00:00:06.000
            <i><Music></i> x < 5 and y > 3<br/><font color="#ff0">Line 2</font>
        """.trimIndent()
        val vttTrack = SubtitleTrackParser.parse(vtt.toByteArray(Charsets.UTF_8), "test.vtt")
        org.junit.Assert.assertNotNull(vttTrack)
        assertEquals(null, vttTrack!!.textAt(1_000L))
        assertEquals("<Music> x < 5 and y > 3\nLine 2", vttTrack.textAt(4_000L))
    }

    @Test(timeout = 2000L)
    fun duplicateLrcTimestampsRunInLinearTimeAndCodecPreservesForcedDefaultFlagsAndSortsCues() {
        val sb = StringBuilder()
        repeat(15_000) { sb.append("[00:01.00]Dup\n") }
        sb.append("[00:03.00]Next\n")
        val lrcTrack = SubtitleTrackParser.parse(sb.toString().toByteArray(Charsets.UTF_8), "lyrics.lrc")
        org.junit.Assert.assertNotNull(lrcTrack)
        assertEquals(3_000L, lrcTrack!!.cues.first().endMs)

        // Unsorted cues passed to SubtitleTrack must be sorted so binary search finds all cues
        val unsorted = SubtitleTrack(
            listOf(
                SubtitleCue(5_000L, 6_000L, "Later"),
                SubtitleCue(1_000L, 2_000L, "Earlier")
            )
        )
        assertEquals("Earlier", unsorted.textAt(1_500L))
        assertEquals("Later", unsorted.textAt(5_500L))

        val encoded = SubtitleTrackCodec.encode(
            listOf(
                EmbeddedSubtitle("Russian Forced", "rus", unsorted, isDefault = true, isForced = true),
                EmbeddedSubtitle("English", "eng", unsorted, isDefault = false, isForced = false)
            )
        )
        val decoded = SubtitleTrackCodec.decode(encoded)
        assertEquals(2, decoded.size)
        assertTrue(decoded[0].isDefault && decoded[0].isForced)
        org.junit.Assert.assertFalse(decoded[1].isDefault || decoded[1].isForced)
    }

    @Test
    fun stripsAssOverridesInSrtPreservesLiteralBracesAndHandlesMissingBlankLines() {
        val srt = """
            1
            00:00:01,000 --> 00:00:03,000
            {\an8}МОСКВА, 1986 {Stage note}
            2
            00:00:04,000 --> 00:00:06,000
            {\pos(320,50)}{\i1}Whisper{\i0}
        """.trimIndent()
        val track = SubtitleTrackParser.parse(srt.toByteArray(Charsets.UTF_8), "movie.srt")
        assertNotNull(track)
        assertEquals("МОСКВА, 1986 {Stage note}", track!!.textAt(2_000L))
        assertEquals("Whisper", track.textAt(5_000L))
    }

    @Test
    fun xiphLacingSplitsValidFramesAndRejectsOversizedRunWithoutOverflow() {
        // 2 frames: [0x01 = 2 frames, 0x02 = frame0 len 2, 'A', 'B', 'C', 'D', 'E']
        val valid = byteArrayOf(1, 2, 'A'.code.toByte(), 'B'.code.toByte(), 'C'.code.toByte(), 'D'.code.toByte(), 'E'.code.toByte())
        val frames = MatroskaSubtitleExtractor.extractLacedFrames(valid, lacing = 1)
        assertEquals(2, frames.size)
        assertEquals("AB", String(frames[0], Charsets.US_ASCII))
        assertEquals("CDE", String(frames[1], Charsets.US_ASCII))

        // Crafted Xiph run declaring size > raw.size must be rejected cleanly
        val bad = byteArrayOf(1, 255.toByte(), 255.toByte(), 10, 0, 1)
        assertTrue(MatroskaSubtitleExtractor.extractLacedFrames(bad, lacing = 1).isEmpty())
    }
}
