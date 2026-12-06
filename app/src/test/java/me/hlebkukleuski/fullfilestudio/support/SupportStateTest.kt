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

package me.hlebkukleuski.fullfilestudio.support

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import me.hlebkukleuski.fullfilestudio.BuildConfig
import me.hlebkukleuski.fullfilestudio.data.settings.AppLanguage
import me.hlebkukleuski.fullfilestudio.data.support.SupportStateRepository
import me.hlebkukleuski.fullfilestudio.ui.i18n.stringsForLanguage
import me.hlebkukleuski.fullfilestudio.ui.theme.AppPalette
import me.hlebkukleuski.fullfilestudio.ui.theme.DonorSupporterSettingsColor
import me.hlebkukleuski.fullfilestudio.ui.theme.RatedSupporterSettingsColor
import me.hlebkukleuski.fullfilestudio.ui.theme.settingsButtonColorsFor
import androidx.compose.ui.graphics.Color
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class SupportStateTest {

    private lateinit var context: Context

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        context.getSharedPreferences(SupportStateRepository.PREFS_NAME, Context.MODE_PRIVATE).edit().clear().commit()
    }

    @Test
    fun supporterTierPersistsAndDonationOutranksRating() {
        val settings = SupportStateRepository(context)
        assertEquals(SupporterTier.NONE, settings.supporterTier.value)
        settings.recordRating(4)
        assertEquals(4, settings.ratingStars.value)
        assertEquals(SupporterTier.RATED, settings.supporterTier.value)
        settings.recordDonation()
        assertEquals(SupporterTier.DONATED, settings.supporterTier.value)
        settings.recordRating(2)
        assertEquals(SupporterTier.DONATED, settings.supporterTier.value)

        val reloaded = SupportStateRepository(context)
        assertEquals(2, reloaded.ratingStars.value)
        assertTrue(reloaded.hasDonated.value)
        assertEquals(SupporterTier.DONATED, reloaded.supporterTier.value)
    }

    @Test(expected = IllegalArgumentException::class)
    fun ratingOutsideOneToFiveIsRejected() {
        SupportStateRepository(context).recordRating(6)
    }

    @Test
    fun publishedSponsorNamePersistsAndClears() {
        val settings = SupportStateRepository(context)
        assertNull(settings.publishedSponsorName.value)
        settings.recordSponsorName("Jane Doe")
        assertEquals("Jane Doe", SupportStateRepository(context).publishedSponsorName.value)
        settings.recordSponsorName(null)
        assertNull(settings.publishedSponsorName.value)
        assertNull(SupportStateRepository(context).publishedSponsorName.value)
    }

    @Test
    fun ocrGratitudePromptShowsOnceForLongTextAndNeverForDonors() {
        val settings = SupportStateRepository(context)
        settings.onLongTextRecognized(SupportStateRepository.OCR_GRATITUDE_MIN_CHARS - 1)
        assertFalse(settings.isOcrGratitudePromptVisible.value)
        settings.onLongTextRecognized(SupportStateRepository.OCR_GRATITUDE_MIN_CHARS)
        assertTrue(settings.isOcrGratitudePromptVisible.value)
        settings.dismissOcrGratitudePrompt()
        settings.onLongTextRecognized(5000)
        assertFalse(settings.isOcrGratitudePromptVisible.value)

        context.getSharedPreferences(SupportStateRepository.PREFS_NAME, Context.MODE_PRIVATE).edit().clear().commit()
        val donor = SupportStateRepository(context)
        donor.recordDonation()
        donor.onLongTextRecognized(5000)
        assertFalse(donor.isOcrGratitudePromptVisible.value)
    }

    @Test
    fun settingsButtonUsesExactSupporterColors() {
        assertEquals(Color(0xFF0000FF), RatedSupporterSettingsColor)
        assertEquals(Color(0xFFCCFF00), DonorSupporterSettingsColor)
        val palette = AppPalette(
            isDark = true, background = Color.Black, surface = Color.DarkGray, surfaceElevated = Color.Gray,
            primaryText = Color.White, secondaryText = Color.LightGray, accent = Color.Cyan, accentSecondary = Color.Magenta,
            border = Color.Gray, errorBadge = Color.Red, warningBadge = Color.Yellow, infoBadge = Color.Blue,
            canvasBackground = Color.Black
        )
        val plain = settingsButtonColorsFor(SupporterTier.NONE, palette)
        assertEquals(Color.Transparent, plain.container)
        assertEquals(Color.White, plain.content)
        val rated = settingsButtonColorsFor(SupporterTier.RATED, palette)
        assertEquals(Color(0xFF0000FF), rated.container)
        assertEquals(Color(0xFF0000FF), rated.border)
        val donor = settingsButtonColorsFor(SupporterTier.DONATED, palette)
        assertEquals(Color(0xFFCCFF00), donor.container)
        assertEquals(Color.Black, donor.content)
    }

    @Test
    fun cryptoWalletEntriesAreValidatedAndBlankEntriesHidden() {
        val wallets = CryptoDonationWallets.parse(
            arrayOf(
                "BTC:bc1qar0srrr7xfkvy5l643lydnw9re59gtzzwf5mdq",
                "ETH:0x52908400098527886E0F7030069857D2E4169EE7",
                "XMR:",
                "SOL:not a real address",
                "DOGE:DH5yaieqoZN36fDVciNyRueRGvGLR3mr7L",
                "TON:EQDtFpEwcFAEcRe5mLVh2N6C0x-_hJEM7W61_JLnSF74p4q2"
            )
        )
        assertEquals(listOf(CryptoNetwork.BTC, CryptoNetwork.ETH, CryptoNetwork.TON), wallets.map { it.network })
        assertEquals("bitcoin:bc1qar0srrr7xfkvy5l643lydnw9re59gtzzwf5mdq", wallets[0].paymentUri)
        assertEquals("ethereum:0x52908400098527886E0F7030069857D2E4169EE7", wallets[1].paymentUri)
        assertTrue(wallets[2].paymentUri.startsWith("ton://transfer/"))
        assertNull(CryptoDonationWallets.parseEntry("BTC:bc1q bad"))
        assertNull(CryptoDonationWallets.parseEntry(":bc1qar0srrr7xfkvy5l643lydnw9re59gtzzwf5mdq"))
    }

    @Test
    fun supportStringsAreLocalizedForEveryLanguage() {
        val english = stringsForLanguage(AppLanguage.EN)
        for (lang in AppLanguage.entries) {
            val s = stringsForLanguage(lang)
            listOf(
                s.rateAppButton, s.changeRatingButton, s.donateButton, s.donateDialogTitle, s.donateDialogBody,
                s.ocrGratitudeBody, s.ratingThanksMessage, s.donateSupporterStatus, s.notNowButton,
                s.sponsorRemoveButton, s.sponsorRemovedMessage,
                s.sponsorWallBody, s.sponsorInvalidInput, s.sponsorSubmittedMessage,
                s.sponsorNetworkError, s.sponsorRejectedError, s.sponsorUnavailableError
            ).forEach { assertTrue("blank support string for $lang", it.isNotBlank()) }
            assertTrue(s.starContentDescription(3).contains("3"))
            assertTrue(s.sponsorListedAs("Jane Doe").contains("Jane Doe"))
            if (lang != AppLanguage.EN) {
                assertNotEquals("rateAppButton untranslated for $lang", english.rateAppButton, s.rateAppButton)
                assertNotEquals("changeRatingButton untranslated for $lang", english.changeRatingButton, s.changeRatingButton)
                assertNotEquals("donateButton untranslated for $lang", english.donateButton, s.donateButton)
            }
        }
        assertEquals("Изменить оценку", stringsForLanguage(AppLanguage.RU).changeRatingButton)
    }

    @Test
    fun supportButtonColorModePersistsAndDefaultsToColored() {
        val settings = SupportStateRepository(context)
        assertTrue(settings.supportButtonsColored.value)
        settings.setSupportButtonsColored(false)
        assertFalse(SupportStateRepository(context).supportButtonsColored.value)
        settings.setSupportButtonsColored(true)
        assertTrue(SupportStateRepository(context).supportButtonsColored.value)
    }

    @Test
    fun flavorSupportGatewayDisablesDonationsOnGooglePlay() {
        val gateway = FlavorSupportGateway(context, SupportStateRepository(context))
        if (BuildConfig.ALLOW_CUSTOM_SERVER_DOWNLOADS) {
            assertEquals(DonationChannel.EXTERNAL_LINKS, gateway.donationChannel)
            assertEquals(SponsorWallChannel.IN_APP, gateway.sponsorWallChannel)
        } else {
            assertEquals(DonationChannel.NONE, gateway.donationChannel)
            assertEquals(SponsorWallChannel.NONE, gateway.sponsorWallChannel)
        }
    }
}
