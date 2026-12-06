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

import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import androidx.core.net.toUri
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import me.hlebkukleuski.fullfilestudio.BuildConfig
import me.hlebkukleuski.fullfilestudio.data.support.SupportStateRepository

class FlavorSupportGateway(
    private val supportState: SupportStateRepository,
    private val ratingsClient: FirebaseRatingsClient
) : AppSupportGateway {

    constructor(appContext: Context, supportState: SupportStateRepository) : this(
        supportState = supportState,
        ratingsClient = FirebaseRatingsClient(
            databaseUrl = BuildConfig.RATINGS_DATABASE_URL,
            auth = FirebaseAnonymousAuth(BuildConfig.FIREBASE_WEB_API_KEY, FirebaseSessionStore(appContext))
        )
    )

    override val donationChannel: DonationChannel = DonationChannel.EXTERNAL_LINKS
    override val sponsorWallChannel: SponsorWallChannel = SponsorWallChannel.IN_APP

    private val _donationState = MutableStateFlow(DonationUiState(options = buildExternalOptions()))
    override val donationState: StateFlow<DonationUiState> = _donationState.asStateFlow()

    override fun refreshDonationOptions() {
        _donationState.value = DonationUiState(options = buildExternalOptions())
    }

    override suspend fun submitRating(activity: Activity, stars: Int, isChange: Boolean): RatingSubmitResult {
        require(stars in 1..5) { "Rating must be between 1 and 5" }
        val result = withContext(Dispatchers.IO) {
            ratingsClient.submit(stars = stars, appVersion = BuildConfig.VERSION_NAME)
        }
        if (result == RatingSubmitResult.Submitted) {
            supportState.recordRating(stars)
        }
        return result
    }

    override fun launchDonation(activity: Activity, option: DonationOption) {
        val intent = Intent(Intent.ACTION_VIEW, option.target.toUri())
            .addCategory(Intent.CATEGORY_BROWSABLE)
        try {
            activity.startActivity(intent)
        } catch (_: ActivityNotFoundException) {
            _donationState.value = _donationState.value.copy(error = DonationError.NO_HANDLER_APP)
        }
    }

    override suspend fun publishSponsorName(name: String): SponsorSubmitResult {
        val normalized = SponsorNames.normalize(name) ?: return SponsorSubmitResult.Failed(SupportFailure.REJECTED)
        val result = withContext(Dispatchers.IO) { ratingsClient.publishSponsor(normalized) }
        if (result == SponsorSubmitResult.Submitted) supportState.recordSponsorName(normalized)
        return result
    }

    override suspend fun removeSponsorName(): SponsorSubmitResult {
        val result = withContext(Dispatchers.IO) { ratingsClient.removeSponsor() }
        if (result == SponsorSubmitResult.Submitted) supportState.recordSponsorName(null)
        return result
    }

    override fun clearDonationError() {
        _donationState.value = _donationState.value.copy(error = null)
    }

    private fun buildExternalOptions(): List<DonationOption> = buildList {
        val sponsors = BuildConfig.DONATION_GITHUB_SPONSORS_URL.trim()
        if (isHttpsUrl(sponsors)) {
            add(DonationOption("github_sponsors", DonationOptionKind.GITHUB_SPONSORS, "GitHub Sponsors", sponsors.removePrefix("https://"), sponsors))
        }
        val coffee = BuildConfig.DONATION_BUY_ME_A_COFFEE_URL.trim()
        if (isHttpsUrl(coffee)) {
            add(DonationOption("buy_me_a_coffee", DonationOptionKind.BUY_ME_A_COFFEE, "Buy Me a Coffee", coffee.removePrefix("https://"), coffee))
        }
        CryptoDonationWallets.parse(BuildConfig.DONATION_CRYPTO_WALLETS).forEach { wallet ->
            add(
                DonationOption(
                    id = "crypto_${wallet.network.ticker.lowercase()}",
                    kind = DonationOptionKind.CRYPTO_WALLET,
                    label = "${wallet.network.displayName} (${wallet.network.ticker})",
                    detail = wallet.address,
                    target = wallet.paymentUri
                )
            )
        }
    }

    private fun isHttpsUrl(candidate: String): Boolean =
        candidate.startsWith("https://") && candidate.length > "https://".length && candidate.none { it.isWhitespace() }
}
