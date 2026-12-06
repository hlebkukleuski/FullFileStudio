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
}
