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

package me.hlebkukleuski.fullfilestudio.ui.components

import androidx.compose.foundation.text.BasicText
import androidx.compose.foundation.text.TextAutoSize
import androidx.compose.foundation.text.modifiers.TextAutoSizeLayoutScope
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.Hyphens
import androidx.compose.ui.text.style.LineBreak
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.em
import androidx.compose.ui.unit.sp

internal class WordSafeAutoSize(
    private val maxFontSize: TextUnit,
    private val minFontSize: TextUnit,
    private val maxLines: Int,
    private val step: TextUnit = 0.5.sp
) : TextAutoSize {

    override fun TextAutoSizeLayoutScope.getFontSize(constraints: Constraints, text: AnnotatedString): TextUnit {
        val maxPx = maxFontSize.toPx()
        val minPx = minFontSize.toPx()
        val stepPx = step.toPx().coerceAtLeast(0.25f)
        var candidate = maxPx
        while (candidate > minPx) {
            val layout = performLayout(constraints, text, candidate.toSp())
            if (fits(layout, text.text, maxLines)) return candidate.toSp()
            candidate -= stepPx
        }
        return minFontSize
    }

    override fun equals(other: Any?): Boolean =
        other is WordSafeAutoSize && other.maxFontSize == maxFontSize && other.minFontSize == minFontSize &&
            other.maxLines == maxLines && other.step == step

    override fun hashCode(): Int = ((maxFontSize.hashCode() * 31 + minFontSize.hashCode()) * 31 + maxLines) * 31 + step.hashCode()

    companion object {
        fun fits(layout: TextLayoutResult, text: String, maxLines: Int): Boolean {
            if (layout.didOverflowHeight || layout.didOverflowWidth) return false
            if (layout.lineCount > maxLines) return false
            for (line in 0 until layout.lineCount - 1) {
                val end = layout.getLineEnd(line)
                if (end <= 0 || end >= text.length) continue
                val before = text[end - 1]
                val after = text[end]
                if (!isBreakOpportunity(before) && !isBreakOpportunity(after)) return false
            }
            return true
        }

        private fun isBreakOpportunity(ch: Char): Boolean =
            ch.isWhitespace() || ch == '-' || ch == '/' || ch == '·' || ch == '•' || ch == '&' || ch == '—' || ch == '–'
    }
}

@Composable
fun AdaptiveButtonLabel(
    text: String,
    color: Color,
    modifier: Modifier = Modifier,
    maxFontSize: TextUnit = 14.sp,
    minFontSize: TextUnit = 8.sp,
    fontWeight: FontWeight? = FontWeight.Medium,
    maxLines: Int = 2,
    textAlign: TextAlign = TextAlign.Center
) {
    val autoSize = remember(maxFontSize, minFontSize, maxLines) { WordSafeAutoSize(maxFontSize, minFontSize, maxLines) }
    BasicText(
        text = text,
        modifier = modifier,
        style = TextStyle(
            color = color,
            fontWeight = fontWeight,
            textAlign = textAlign,
            lineHeight = 1.15.em,
            lineBreak = LineBreak.Heading,
            hyphens = Hyphens.None
        ),
        maxLines = maxLines,
        overflow = TextOverflow.Ellipsis,
        autoSize = autoSize
    )
}
