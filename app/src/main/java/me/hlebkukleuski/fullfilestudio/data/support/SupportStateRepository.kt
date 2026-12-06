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

package me.hlebkukleuski.fullfilestudio.data.support

import android.content.Context
import androidx.compose.runtime.Stable
import androidx.core.content.edit
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import me.hlebkukleuski.fullfilestudio.support.SupporterTier

@Stable
class SupportStateRepository(context: Context) {
    private val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    private val _ratingStars = MutableStateFlow(prefs.getInt(KEY_RATING_STARS, 0).coerceIn(0, 5))
    val ratingStars: StateFlow<Int> = _ratingStars.asStateFlow()

    private val _hasDonated = MutableStateFlow(prefs.getBoolean(KEY_HAS_DONATED, false))
    val hasDonated: StateFlow<Boolean> = _hasDonated.asStateFlow()

    private val _supporterTier = MutableStateFlow(resolveSupporterTier(_ratingStars.value, _hasDonated.value))
    val supporterTier: StateFlow<SupporterTier> = _supporterTier.asStateFlow()

    private val _supportButtonsColored = MutableStateFlow(prefs.getBoolean(KEY_SUPPORT_BUTTONS_COLORED, true))
    val supportButtonsColored: StateFlow<Boolean> = _supportButtonsColored.asStateFlow()

    fun setSupportButtonsColored(colored: Boolean) {
        prefs.edit { putBoolean(KEY_SUPPORT_BUTTONS_COLORED, colored) }
        _supportButtonsColored.value = colored
    }

    private val _isOcrGratitudePromptVisible = MutableStateFlow(false)
    val isOcrGratitudePromptVisible: StateFlow<Boolean> = _isOcrGratitudePromptVisible.asStateFlow()

    fun recordRating(stars: Int) {
        require(stars in 1..5) { "Rating must be between 1 and 5" }
        prefs.edit { putInt(KEY_RATING_STARS, stars) }
        _ratingStars.value = stars
        _supporterTier.value = resolveSupporterTier(stars, _hasDonated.value)
    }

    fun recordDonation() {
        prefs.edit { putBoolean(KEY_HAS_DONATED, true) }
        _hasDonated.value = true
        _supporterTier.value = SupporterTier.DONATED
        _isOcrGratitudePromptVisible.value = false
    }

    private val _publishedSponsorName = MutableStateFlow(prefs.getString(KEY_PUBLISHED_SPONSOR_NAME, null))
    val publishedSponsorName: StateFlow<String?> = _publishedSponsorName.asStateFlow()

    fun recordSponsorName(name: String?) {
        prefs.edit {
            if (name == null) remove(KEY_PUBLISHED_SPONSOR_NAME) else putString(KEY_PUBLISHED_SPONSOR_NAME, name)
        }
        _publishedSponsorName.value = name
    }

    fun onLongTextRecognized(recognizedCharCount: Int) {
        if (recognizedCharCount < OCR_GRATITUDE_MIN_CHARS) return
        if (_hasDonated.value || prefs.getBoolean(KEY_OCR_GRATITUDE_SHOWN, false)) return
        prefs.edit { putBoolean(KEY_OCR_GRATITUDE_SHOWN, true) }
        _isOcrGratitudePromptVisible.value = true
    }

    fun dismissOcrGratitudePrompt() {
        _isOcrGratitudePromptVisible.value = false
    }

    companion object {
        const val PREFS_NAME = "fullfilestudio_support_state"
        const val OCR_GRATITUDE_MIN_CHARS = 400
        private const val KEY_RATING_STARS = "support_rating_stars"
        private const val KEY_HAS_DONATED = "support_has_donated"
        private const val KEY_PUBLISHED_SPONSOR_NAME = "support_published_sponsor_name"
        private const val KEY_OCR_GRATITUDE_SHOWN = "support_ocr_gratitude_shown"
        private const val KEY_SUPPORT_BUTTONS_COLORED = "support_buttons_colored"

        fun resolveSupporterTier(ratingStars: Int, hasDonated: Boolean): SupporterTier = when {
            hasDonated -> SupporterTier.DONATED
            ratingStars in 1..5 -> SupporterTier.RATED
            else -> SupporterTier.NONE
        }
    }
}
