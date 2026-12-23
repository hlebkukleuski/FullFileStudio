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

package me.hlebkukleuski.fullfilestudio

import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.charset.StandardCharsets
import me.hlebkukleuski.fullfilestudio.data.settings.AppAudioQualityMode
import me.hlebkukleuski.fullfilestudio.data.settings.AppLanguage
import me.hlebkukleuski.fullfilestudio.ui.i18n.localizeEngineMessage
import me.hlebkukleuski.fullfilestudio.ui.i18n.stringsForLanguage
import me.hlebkukleuski.fullfilestudio.ui.settings.ActiveAudioDeviceCapabilities
import me.hlebkukleuski.fullfilestudio.ui.settings.AudioDeviceCategory
import me.hlebkukleuski.fullfilestudio.ui.viewer.injectSandboxCspHeader
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AppSecurityAndLocaleTest {

    @Test
    fun allSupportedLocalesProvideCompleteNonBlankTranslations() {
        assertEquals("Українська", AppLanguage.UK.nativeName)
        for (lang in AppLanguage.entries) {
            val strings = stringsForLanguage(lang)
            assertTrue("appName blank for $lang", strings.appName.isNotBlank())
            assertTrue("continueButton blank for $lang", strings.continueButton.isNotBlank())
            assertTrue("openFileSaf blank for $lang", strings.openFileSaf.isNotBlank())
            assertTrue("settingsMenuTitle blank for $lang", strings.settingsMenuTitle.isNotBlank())
            assertTrue("securityBadge blank for $lang", strings.securityBadge.isNotBlank())
            assertTrue("exitAppButton blank for $lang", strings.exitAppButton.isNotBlank())
            assertTrue(
                "moreInfoWebsiteNotice must mention fullfile.studio for $lang",
                strings.moreInfoWebsiteNotice.contains("fullfile.studio")
            )
        }
        assertEquals(
            "Every supported language must have a distinct localized website notice",
            AppLanguage.entries.size,
            AppLanguage.entries.map { stringsForLanguage(it).moreInfoWebsiteNotice }.toSet().size
        )
        val uk = stringsForLanguage(AppLanguage.UK)
        assertEquals("Продовжити", uk.continueButton)
        assertEquals("Відкрити файл", uk.openFileSaf)
    }

    @Test
    fun filePathsXmlExistsOnlyInStandaloneAndExposesOnlyUpdatesCacheSubdirectory() {
        val mainCandidates = listOf(
            File("src/main/res/xml/file_paths.xml"),
            File("app/src/main/res/xml/file_paths.xml")
        )
        assertTrue("file_paths.xml must not exist in shared/googlePlay main res", mainCandidates.none { it.exists() })

        val standaloneCandidates = listOf(
            File("src/standalone/res/xml/file_paths.xml"),
            File("app/src/standalone/res/xml/file_paths.xml")
        )
        val xmlFile = standaloneCandidates.firstOrNull { it.exists() }
        assertTrue("standalone file_paths.xml must exist", xmlFile != null)
        val text = xmlFile!!.readText()
        assertFalse("file_paths.xml must not expose path=\".\"", text.contains("path=\".\""))
        assertFalse("file_paths.xml must not expose files-path", text.contains("<files-path"))
        assertFalse("file_paths.xml must not expose external-path", text.contains("<external-path"))
        assertTrue("file_paths.xml must expose updates/ cache path", text.contains("path=\"updates/\""))
    }

    @Test
    fun audioQualityModesMapToExactSampleRatesAndBitDepths() {
        assertEquals(AppAudioQualityMode.STUDIO_96, AppAudioQualityMode.fromId("96_24"))
        assertEquals(96_000, AppAudioQualityMode.STUDIO_96.sampleRateHz)
        assertEquals(24, AppAudioQualityMode.STUDIO_96.bitDepth)
        assertEquals(AppAudioQualityMode.HIGH_48, AppAudioQualityMode.fromId("48_16"))
        assertEquals(48_000, AppAudioQualityMode.HIGH_48.sampleRateHz)
        assertEquals(16, AppAudioQualityMode.HIGH_48.bitDepth)
        assertEquals(AppAudioQualityMode.STANDARD_44, AppAudioQualityMode.fromId("44_16"))
        assertEquals(44_100, AppAudioQualityMode.STANDARD_44.sampleRateHz)
        assertEquals(16, AppAudioQualityMode.STANDARD_44.bitDepth)
        assertEquals(AppAudioQualityMode.AUTO, AppAudioQualityMode.fromId("unknown"))
    }

    @Test
    fun cspHeaderInjectorIgnoresHtmlCommentsContainingFakeHeadTag() {
        val cspMeta = "<meta http-equiv=\"Content-Security-Policy\" content=\"default-src 'none';\">"
        val commentedHeadHtml = "<!-- <head> --><head><title>Untrusted</title></head><body>Payload</body>"
        val injected = injectSandboxCspHeader(commentedHeadHtml, cspMeta)
        assertTrue(
            "Comment must remain intact before the real <head>",
            injected.startsWith("<!-- <head> --><head>\n$cspMeta<title>Untrusted</title>")
        )

        val doctypeNoHead = "<!DOCTYPE html><html><body>Plain</body></html>"
        val injectedNoHead = injectSandboxCspHeader(doctypeNoHead, cspMeta)
        assertTrue(injectedNoHead.contains("<html><head>$cspMeta</head><body>Plain</body></html>"))
    }

    @Test
    fun baselineProfileHasValidArtSyntaxAndCoversComposeFrameworkAndFirstPartyClasses() {
        val profFile = listOf(
            File("src/main/baseline-prof.txt"),
            File("app/src/main/baseline-prof.txt")
        ).firstOrNull { it.exists() }
        assertNotNull("baseline-prof.txt must exist", profFile)

        val rules = profFile!!.readLines()
            .map { it.trim() }
            .filter { it.isNotEmpty() && !it.startsWith("#") }
        assertTrue("Expected device-captured ART baseline profile (> 200 rules), got ${rules.size}", rules.size > 200)
        assertTrue("Profile must include Jetpack Compose runtime/UI startup rules", rules.any { it.contains("Landroidx/compose/") })
        assertTrue("Profile must include AndroidX Activity/Lifecycle startup rules", rules.any { it.contains("Landroidx/activity/") || it.contains("Landroidx/lifecycle/") })
        assertTrue("Profile must include Kotlin Coroutines dispatcher/flow rules", rules.any { it.contains("Lkotlinx/coroutines/") })
        assertTrue("Profile must include FullFileStudio startup & render rules", rules.any { it.contains("Lme/hlebkukleuski/fullfilestudio/") })

        val ruleSyntax = Regex("""^[HSPL]*L[A-Za-z0-9_/$*]+;(?:-?>.*)?$""")
        val loader = javaClass.classLoader!!
        val methodsByClass = HashMap<String, Set<String>?>()

        fun loadClassMethodsOrNull(internalName: String): Set<String>? {
            if (methodsByClass.containsKey(internalName)) return methodsByClass[internalName]
            val stream = loader.getResourceAsStream("$internalName.class") ?: run {
                methodsByClass[internalName] = null
                return null
            }
            val raw = stream.use { it.readBytes() }
            val bb = ByteBuffer.wrap(raw).order(ByteOrder.BIG_ENDIAN)
            if (bb.getInt(0) != 0xCAFEBABE.toInt()) return null
            var pos = 8
            val cpCount = bb.getShort(pos).toInt() and 0xFFFF
            pos += 2
            val utf8 = arrayOfNulls<String>(cpCount)
            var idx = 1
            while (idx < cpCount) {
                val tag = raw[pos].toInt() and 0xFF
                pos++
                when (tag) {
                    1 -> {
                        val len = bb.getShort(pos).toInt() and 0xFFFF
                        pos += 2
                        utf8[idx] = String(raw, pos, len, StandardCharsets.UTF_8)
                        pos += len
                    }
                    7, 8, 16, 19, 20 -> pos += 2
                    3, 4, 9, 10, 11, 12, 17, 18 -> pos += 4
                    5, 6 -> {
                        pos += 8
                        idx++
                    }
                    15 -> pos += 3
                }
                idx++
            }
            pos += 6
            val ifCount = bb.getShort(pos).toInt() and 0xFFFF
            pos += 2 + 2 * ifCount
            val fCount = bb.getShort(pos).toInt() and 0xFFFF
            pos += 2
            repeat(fCount) {
                val ac = bb.getShort(pos + 6).toInt() and 0xFFFF
                pos += 8
                repeat(ac) {
                    val al = bb.getInt(pos + 2)
                    pos += 6 + al
                }
            }
            val mCount = bb.getShort(pos).toInt() and 0xFFFF
            pos += 2
            val set = HashSet<String>(mCount * 2)
            repeat(mCount) {
                val nIdx = bb.getShort(pos + 2).toInt() and 0xFFFF
                val dIdx = bb.getShort(pos + 4).toInt() and 0xFFFF
                val ac = bb.getShort(pos + 6).toInt() and 0xFFFF
                pos += 8
                set.add("${utf8[nIdx]}${utf8[dIdx]}")
                repeat(ac) {
                    val al = bb.getInt(pos + 2)
                    pos += 6 + al
                }
            }
            methodsByClass[internalName] = set
            return set
        }

        var verifiedFirstPartyMethods = 0
        for (rule in rules) {
            assertTrue("Invalid ART HRF rule syntax: $rule", ruleSyntax.matches(rule))
            val lPos = rule.indexOf('L')
            val arrowPos = rule.indexOf("->")
            if (arrowPos > lPos) {
                val cls = rule.substring(lPos + 1, arrowPos - 1)
                val sig = rule.substring(arrowPos + 2)
                if (cls.startsWith("me/hlebkukleuski/fullfilestudio/") && !cls.contains('$') && !sig.contains('*')) {
                    val methods = loadClassMethodsOrNull(cls)
                    if (methods != null) {
                        assertTrue("First-party method $sig missing from compiled class $cls", methods.contains(sig))
                        verifiedFirstPartyMethods++
                    }
                }
            }
        }
        assertTrue("Expected verified first-party method descriptors in baseline-prof.txt", verifiedFirstPartyMethods >= 15)
    }

    @Test
    fun allUiActionStringsArePopulatedAcrossAllEightLocalesWithoutGlyphPrefixesAndAudioFormatsDecimalKhz() {
        for (lang in AppLanguage.entries) {
            val s = stringsForLanguage(lang)
            val requiredNonBlank = listOf(
                s.nextPageAction,
                s.prevPageAction,
                s.nextTrackAction,
                s.nextIllustrationAction,
                s.albumArtDescription,
                s.illustrationDescription,
                s.zoomInAction,
                s.zoomOutAction,
                s.resetZoomAction,
                s.brightnessLabel,
                s.volumeLabel,
                s.aspectFit,
                s.aspectCrop,
                s.aspectFill,
                s.moveUpAction,
                s.moveDownAction,
                s.animationStepLabel,
                s.exitAppButton
            )
            for (value in requiredNonBlank) {
                assertTrue("Translation blank for $lang", value.isNotBlank())
            }
            assertFalse("backButton must use vector icon instead of arrow glyph ($lang)", s.backButton.startsWith("←"))
            assertFalse("pauseMedia must use vector icon instead of pause glyph ($lang)", s.pauseMedia.startsWith("❚❚"))
        }
        assertEquals("Exit", stringsForLanguage(AppLanguage.EN).exitAppButton)
        assertEquals("Выйти", stringsForLanguage(AppLanguage.RU).exitAppButton)
        assertEquals("Вийти", stringsForLanguage(AppLanguage.UK).exitAppButton)
        assertEquals("退出", stringsForLanguage(AppLanguage.ZH).exitAppButton)
        val caps441 = ActiveAudioDeviceCapabilities(
            category = AudioDeviceCategory.SPEAKER,
            rawProductName = "",
            deviceTypeIcon = "",
            maxSampleRateHz = 44_100,
            maxBitDepth = 16
        )
        assertEquals("16-bit / 44.1 kHz", caps441.getLocalizedFormatDescription())
        val caps48 = ActiveAudioDeviceCapabilities(
            category = AudioDeviceCategory.USB_DAC,
            rawProductName = "DAC",
            deviceTypeIcon = "",
            maxSampleRateHz = 96_000,
            maxBitDepth = 24
        )
        assertEquals("24-bit / 96 kHz", caps48.getLocalizedFormatDescription())
    }

    @Test
    fun accessAndPermissionErrorsAreNotMisclassifiedAsMicrosoftAccessDatabaseFailures() {
        for (lang in AppLanguage.entries) {
            val localized = localizeEngineMessage(stringsForLanguage(lang).errorDescriptorAccess, lang)
            assertFalse(
                "Descriptor access error must not mention SQLite/Parquet database schema ($lang): $localized",
                localized.contains("SQLite", ignoreCase = true) || localized.contains("Parquet", ignoreCase = true)
            )
            assertEquals(stringsForLanguage(lang).errorDescriptorAccess, localized)
        }
        val internalBlocked = localizeEngineMessage("Access to internal FileProvider URI is not permitted.", AppLanguage.EN)
        assertFalse(internalBlocked.contains("SQLite", ignoreCase = true))

        val realAccessDbErr = localizeEngineMessage("Jet/Ace MS Access database header is truncated.", AppLanguage.EN)
        assertTrue(realAccessDbErr.contains("Unable to read database schema", ignoreCase = true))
    }
}
