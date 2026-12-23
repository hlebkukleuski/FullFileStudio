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

package me.hlebkukleuski.fullfilestudio.service

import java.util.Locale
import me.hlebkukleuski.fullfilestudio.core.media.MatroskaSubtitleExtractor
import me.hlebkukleuski.fullfilestudio.core.media.SoftwareAudioTrack
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class MediaTrackFormattingTest {

    @Test
    fun iso6392BAndLocaleAwareLanguageFormattingWorksAcrossAppLocales() {
        val en = Locale.ENGLISH
        val ru = Locale.forLanguageTag("ru")
        val uk = Locale.forLanguageTag("uk")

        assertEquals("German", MediaPlaybackController.formatTrackLanguageName("ger", en))
        assertEquals("French", MediaPlaybackController.formatTrackLanguageName("fre", en))
        assertEquals("Chinese", MediaPlaybackController.formatTrackLanguageName("chi", en))
        assertEquals("Dutch", MediaPlaybackController.formatTrackLanguageName("dut", en))
        assertEquals("Czech", MediaPlaybackController.formatTrackLanguageName("cze", en))
        assertEquals("Russian", MediaPlaybackController.formatTrackLanguageName("rus", en))
        assertEquals("Ukrainian", MediaPlaybackController.formatTrackLanguageName("ukr", en))
        assertEquals("Japanese", MediaPlaybackController.formatTrackLanguageName("jpn", en))

        val ruGerman = MediaPlaybackController.formatTrackLanguageName("ger", ru)
        assertFalse("ISO 639-2/B 'ger' must not stay raw 'ger' in Russian locale", ruGerman.equals("ger", ignoreCase = true))
        assertTrue("Expected Russian display name for 'ger', got '$ruGerman'", ruGerman.lowercase(ru).contains("немец"))

        val ukFrench = MediaPlaybackController.formatTrackLanguageName("fre", uk)
        assertFalse("ISO 639-2/B 'fre' must not stay raw 'fre' in Ukrainian locale", ukFrench.equals("fre", ignoreCase = true))
    }

    @Test
    fun audioTrackLabelsCombineMkvNamesChannelsAndDisambiguateDuplicates() {
        val ru = Locale.forLanguageTag("ru")
        val named = MediaPlaybackController.buildAudioTrackLabel(
            ordinal = 1,
            languageCode = "rus",
            trackName = "Дубляж",
            channels = 6,
            locale = ru
        )
        assertTrue("Expected language + MKV name + 5.1, got '$named'", named.contains("Дубляж") && named.contains("5.1"))

        val rawOpts = listOf(
            MediaPlaybackController.TrackOption(1, "Русский (2.0)"),
            MediaPlaybackController.TrackOption(2, "Русский (2.0)"),
            MediaPlaybackController.TrackOption(3, "Английский (5.1)")
        )
        val disambiguated = MediaPlaybackController.disambiguateTrackOptions(rawOpts)
        assertEquals("Русский (2.0) #1", disambiguated[0].label)
        assertEquals("Русский (2.0) #2", disambiguated[1].label)
        assertEquals("Английский (5.1)", disambiguated[2].label)
    }

    @Test
    fun stopClearsSelectedTrackStatesAndTrackLists() {
        MediaPlaybackController.stop()
        assertEquals(-1, MediaPlaybackController.selectedAudio.value)
        assertEquals(-1, MediaPlaybackController.selectedText.value)
        assertTrue(MediaPlaybackController.audioTracks.value.isEmpty())
        assertTrue(MediaPlaybackController.textTracks.value.isEmpty())
    }

    @Test
    fun mkvAudioMatchingAvoidsOffByOneShiftWhenUnsupportedDtsTrackIsSkipped() {
        val mkvMeta = listOf(
            MatroskaSubtitleExtractor.AudioTrackMeta(1L, "Дубляж DTS", "rus", 6, true),
            MatroskaSubtitleExtractor.AudioTrackMeta(2L, "Дубляж AAC", "rus", 2, false),
            MatroskaSubtitleExtractor.AudioTrackMeta(3L, "Original", "eng", 2, false)
        )

        // Software mode skipped track #0 (DTS) -> remaining playable tracks have containerAudioOrdinal = 1, 2
        val swTracks = listOf(
            SoftwareAudioTrack(id = 2, label = null, language = "rus", channelCount = 2, containerAudioOrdinal = 1),
            SoftwareAudioTrack(id = 3, label = null, language = "eng", channelCount = 2, containerAudioOrdinal = 2)
        )
        val swMatched = MediaPlaybackController.matchSoftwareMkvAudio(swTracks, mkvMeta)
        assertEquals("Дубляж AAC", swMatched[0]?.name)
        assertEquals("Original", swMatched[1]?.name)

        // Native mode also skipped DTS track (6ch), reporting [("rus", 2), ("eng", 2)]
        val nativeMatched = MediaPlaybackController.matchNativeMkvAudio(
            listOf("rus" to 2, "eng" to 2),
            mkvMeta
        )
        assertEquals("Дубляж AAC", nativeMatched[0]?.name)
        assertEquals("Original", nativeMatched[1]?.name)

        // Language mismatch on 1-to-1 zip must NOT attach wrong MKV track name
        val mismatched = MediaPlaybackController.matchNativeMkvAudio(
            listOf("eng" to 2),
            listOf(MatroskaSubtitleExtractor.AudioTrackMeta(1L, "Только русский", "rus", 2, true))
        )
        assertNull("Mismatched language must not borrow foreign MKV track name", mismatched[0])

        val uk = Locale.forLanguageTag("uk")
        MediaPlaybackController.setDisplayLocale(uk)
        assertEquals("uk", MediaPlaybackController.currentDisplayLocale().language)
    }
}
