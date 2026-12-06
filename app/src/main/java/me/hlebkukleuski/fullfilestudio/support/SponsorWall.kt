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

import java.text.Normalizer
import java.util.Locale

enum class SponsorWallChannel { IN_APP, WEBSITE_MENTION }

object SponsorNames {
    const val MIN_LENGTH = 2
    const val MAX_LENGTH = 32

    private val separators = setOf(' ', '-', '_', '\'')
    private val forbiddenFragments = listOf("http", "www")

    private enum class Script { LATIN, CYRILLIC, HAN }

    fun normalize(raw: String): String? {
        val name = Normalizer.normalize(raw, Normalizer.Form.NFC).replace(Regex("[\\s\\p{Z}]+"), " ").trim(' ')
        if (name.length < MIN_LENGTH || name.length > MAX_LENGTH) return null
        var script: Script? = null
        var letters = 0
        for (ch in name) {
            if (ch in '0'..'9' || ch in separators) continue
            val charScript = scriptOf(ch) ?: return null
            if (script != null && script != charScript) return null
            script = charScript
            letters++
        }
        if (letters == 0) return null
        val lower = name.lowercase(Locale.ROOT)
        if (forbiddenFragments.any { it in lower }) return null
        return name
    }

    private fun scriptOf(ch: Char): Script? = when (ch) {
        in 'A'..'Z', in 'a'..'z', in '\u00C0'..'\u00D6', in '\u00D8'..'\u00F6', in '\u00F8'..'\u017F' -> Script.LATIN
        in '\u0400'..'\u0481', in '\u048A'..'\u04FF' -> Script.CYRILLIC
        in '\u4E00'..'\u9FFF' -> Script.HAN
        else -> null
    }
}

sealed interface SponsorSubmitResult {
    data object Submitted : SponsorSubmitResult
    data class Failed(val reason: SupportFailure) : SponsorSubmitResult
}
