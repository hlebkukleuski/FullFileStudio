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
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.Stable
import kotlinx.coroutines.flow.StateFlow

enum class SupporterTier { NONE, RATED, DONATED }

enum class DonationChannel { EXTERNAL_LINKS, WEBSITE_MENTION }

enum class SupportFailure { NETWORK, REJECTED, NOT_CONFIGURED, UNAVAILABLE }

sealed interface RatingSubmitResult {
    data object Submitted : RatingSubmitResult
    data object HandedOffToStore : RatingSubmitResult
    data class Failed(val reason: SupportFailure) : RatingSubmitResult
}

enum class DonationOptionKind { GITHUB_SPONSORS, BUY_ME_A_COFFEE, CRYPTO_WALLET }

@Immutable
data class DonationOption(
    val id: String,
    val kind: DonationOptionKind,
    val label: String,
    val detail: String,
    val target: String
)

enum class DonationError { NO_HANDLER_APP }

@Immutable
data class DonationUiState(
    val options: List<DonationOption> = emptyList(),
    val error: DonationError? = null
)

@Stable
interface AppSupportGateway {
    val donationChannel: DonationChannel
    val sponsorWallChannel: SponsorWallChannel
    val donationState: StateFlow<DonationUiState>

    fun refreshDonationOptions()

    suspend fun submitRating(activity: Activity, stars: Int, isChange: Boolean): RatingSubmitResult

    fun launchDonation(activity: Activity, option: DonationOption)

    fun clearDonationError()

    suspend fun publishSponsorName(name: String): SponsorSubmitResult

    suspend fun removeSponsorName(): SponsorSubmitResult
}
