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

package me.hlebkukleuski.fullfilestudio.ui.viewer

import android.graphics.RectF
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import kotlinx.coroutines.runBlocking
import me.hlebkukleuski.fullfilestudio.core.engine.DocumentSession
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class TextSelectionAndExportTest {

    private fun lineOf(text: String, lineIndex: Int, top: Float, height: Float = 30f, charWidth: Float = 20f, startX: Float = 0f): List<RecognizedCharUi> =
        text.mapIndexed { i, c ->
            val left = startX + i * charWidth
            val rect = RectF(left, top, left + charWidth - 2f, top + height)
            RecognizedCharUi(c.toString(), lineIndex, rect, RectF(rect.left / 1000f, rect.top / 1000f, rect.right / 1000f, rect.bottom / 1000f))
        }

    @Test
    fun hitTestPrefersVerticallyNearestLineWhenLinesAreTight() {
        val chars = lineOf("first line", 0, top = 100f) + lineOf("second", 1, top = 133f)
        val idx = findCharIndexAt(targetX = 30f, targetY = 150f, chars = chars)
        assertEquals(1, chars[idx].lineIndex)
        assertEquals("e", chars[idx].text)
        val upper = findCharIndexAt(targetX = 30f, targetY = 110f, chars = chars)
        assertEquals(0, chars[upper].lineIndex)
    }

    @Test
    fun ocrSelectionTextKeepsWordGapsAndLineBreaks() {
        val first = lineOf("ab", 0, top = 0f) + lineOf("cd", 0, top = 0f, startX = 100f)
        val second = lineOf("ef", 1, top = 50f)
        val chars = first + second
        assertEquals("ab cd\nef", buildOcrSelectionText(chars, 0, chars.lastIndex))
        assertEquals("cd", buildOcrSelectionText(chars, 2, 3))
        assertEquals("", buildOcrSelectionText(chars, -1, 3))
    }

    @Test
    fun frameSelectionProjectsNormalizedBoxesAndExtendsFromAnchorBothWays() {
        val state = FrameTextSelectionState()
        val normalized = "hello world".mapIndexed { i, c ->
            val n = RectF(0.1f + i * 0.05f, 0.5f, 0.1f + i * 0.05f + 0.045f, 0.55f)
            RecognizedCharUi(c.toString(), 0, RectF(n), n)
        }
        state.updatePlacement(Rect(0f, 100f, 1000f, 700f))
        state.replaceChars(normalized)
        assertEquals(100f + 0.5f * 600f, state.chars[0].rect.top, 0.01f)
        assertEquals(1000f * 0.1f, state.chars[0].rect.left, 0.01f)

        assertTrue(state.beginAt(Offset(state.chars[7].rect.centerX(), state.chars[7].rect.centerY()), 50f))
        assertEquals(6, state.selectionStart)
        assertEquals(10, state.selectionEnd)
        assertEquals("world", state.selectedText())

        state.extendTo(Offset(state.chars[1].rect.centerX(), state.chars[1].rect.centerY()))
        assertEquals(1, state.selectionStart)
        assertEquals(10, state.selectionEnd)

        val bounds = state.selectionBounds()!!
        assertEquals(state.chars[1].rect.left, bounds.left, 0.01f)

        state.updatePlacement(Rect(0f, 0f, 500f, 300f))
        assertEquals(0.5f * 300f, state.chars[0].rect.top, 0.01f)

        val handle = state.handleAt(Offset(state.chars[10].rect.right, state.chars[10].rect.bottom), 30f)
        assertEquals(FrameTextSelectionState.HANDLE_END, handle)

        state.selectAll()
        assertEquals("hello world", state.selectedText())
        state.clear()
        assertFalse(state.hasSelection)
        assertTrue(state.chars.isEmpty())
    }

    @Test
    fun collectDocumentTextUsesNativeTextAndOcrOnlyForRasterPages() {
        val session = object : DocumentSession {
            override val pageCount: Int = 3
            override fun getPageText(pageIndex: Int): String = when (pageIndex) {
                0 -> "Native page one"
                1 -> ""
                else -> "Native page three"
            }
            override fun close() {}
        }
        val progress = mutableListOf<Pair<Int, Int>>()
        val ocrPages = mutableListOf<Int>()
        val result = runBlocking {
            collectDocumentText(
                session = session,
                useReflowLayout = false,
                fullReflowText = "",
                totalPages = 3,
                allowRasterOcr = true,
                recognizePage = { page -> ocrPages += page; "Scanned page two" },
                onProgress = { page, total -> progress += page to total }
            )
        }
        assertEquals("Native page one\n\nScanned page two\n\nNative page three", result.text)
        assertTrue(result.usedOcr)
        assertFalse(result.isTruncated)
        assertEquals(listOf(1), ocrPages)
        assertEquals(listOf(1 to 3, 2 to 3, 3 to 3), progress)

        val noOcr = runBlocking {
            collectDocumentText(session, false, "", 3, allowRasterOcr = false, recognizePage = { error("must not OCR") }, onProgress = { _, _ -> })
        }
        assertEquals("Native page one\n\nNative page three", noOcr.text)
        assertFalse(noOcr.usedOcr)

        val reflow = runBlocking {
            collectDocumentText(session, true, "Whole reflowed book", 3, allowRasterOcr = true, recognizePage = { error("unused") }, onProgress = { _, _ -> })
        }
        assertEquals("Whole reflowed book", reflow.text)
    }
}
