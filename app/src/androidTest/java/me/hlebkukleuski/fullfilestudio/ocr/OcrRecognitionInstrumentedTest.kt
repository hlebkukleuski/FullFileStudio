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

package me.hlebkukleuski.fullfilestudio.ocr

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.BeforeClass
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class OcrRecognitionInstrumentedTest {

    companion object {
        private val ENGLISH = listOf(
            "The quick brown fox jumps over the lazy dog.",
            "Optical character recognition works offline.",
            "Invoice number 4821 total amount 159.40 EUR.",
            "Privacy first open source document reader."
        )
        private val RUSSIAN = listOf(
            "Съешь же ещё этих мягких французских булок.",
            "Распознавание текста работает офлайн.",
            "Счёт 4821 на сумму 159,40 руб.",
            "Приватный читатель документов."
        )

        @BeforeClass
        @JvmStatic
        fun loadModels() = runBlocking {
            PaddleOcrManager.initialize(ApplicationProvider.getApplicationContext())
        }
    }

    private fun page(width: Int, height: Int, lines: List<String>): Bitmap {
        val bmp = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bmp)
        canvas.drawColor(Color.WHITE)
        val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.BLACK; textSize = 34f }
        lines.forEachIndexed { i, line -> canvas.drawText(line, 40f, 80f + i * 52f, paint) }
        return bmp
    }

    private fun recognizeLines(lines: List<String>, languageCode: String, width: Int = 1014, height: Int = 1920): List<String> {
        val bmp = page(width, height, lines)
        return try {
            runBlocking {
                PaddleOcrManager.recognize(bmp, "", 1000, 0, 0, width.toFloat(), height.toFloat(), languageCode)
            }.lines.map { it.text }
        } finally {
            bmp.recycle()
        }
    }

    @Test
    fun englishPageIsRecognizedExactly() {
        assertEquals(ENGLISH, recognizeLines(ENGLISH, "en"))
        assertEquals(ENGLISH, recognizeLines(ENGLISH, "en", width = 960, height = 1280))
    }

    @Test
    fun russianPageIsRecognizedExactlyWithRussianInterface() {
        assertEquals(RUSSIAN, recognizeLines(RUSSIAN, "ru"))
    }

    @Test
    fun russianPageIsRecognizedExactlyWithEnglishInterface() {
        assertEquals(RUSSIAN, recognizeLines(RUSSIAN, "en"))
    }
}
