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
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import me.hlebkukleuski.fullfilestudio.data.support.SupportStateRepository

class FlavorSupportGateway(
    appContext: Context,
    private val supportState: SupportStateRepository
) : AppSupportGateway {

    private val packageName: String = appContext.packageName

    override val donationChannel: DonationChannel = DonationChannel.WEBSITE_MENTION
    override val sponsorWallChannel: SponsorWallChannel = SponsorWallChannel.WEBSITE_MENTION
    override val donationState: StateFlow<DonationUiState> = MutableStateFlow(DonationUiState()).asStateFlow()

    override fun refreshDonationOptions() = Unit

    override suspend fun submitRating(activity: Activity, stars: Int, isChange: Boolean): RatingSubmitResult {
        require(stars in 1..5) { "Rating must be between 1 and 5" }
        if (!openStoreListing(activity)) return RatingSubmitResult.Failed(SupportFailure.UNAVAILABLE)
        supportState.recordRating(stars)
        return RatingSubmitResult.HandedOffToStore
    }

    override fun launchDonation(activity: Activity, option: DonationOption) = Unit

    override fun clearDonationError() = Unit

    override suspend fun publishSponsorName(name: String): SponsorSubmitResult =
        SponsorSubmitResult.Failed(SupportFailure.UNAVAILABLE)

    override suspend fun removeSponsorName(): SponsorSubmitResult =
        SponsorSubmitResult.Failed(SupportFailure.UNAVAILABLE)

    private fun openStoreListing(activity: Activity): Boolean {
        val marketIntent = Intent(Intent.ACTION_VIEW, "market://details?id=$packageName".toUri())
            .setPackage(PLAY_STORE_PACKAGE)
        val webIntent = Intent(Intent.ACTION_VIEW, "https://play.google.com/store/apps/details?id=$packageName".toUri())
            .addCategory(Intent.CATEGORY_BROWSABLE)
        for (intent in listOf(marketIntent, webIntent)) {
            try {
                activity.startActivity(intent)
                return true
            } catch (_: ActivityNotFoundException) {
            }
        }
        return false
    }

    private companion object {
        const val PLAY_STORE_PACKAGE = "com.android.vending"
    }
}
