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

import android.graphics.Rect
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class OcrWorkloadPolicyTest {

    @Test
    fun tiledDetectionRunsOnlyForSmallOrMissingText() {
        assertTrue(PaddleOcrManager.needsTiledDetection(emptyList(), 1920))
        assertFalse(PaddleOcrManager.needsTiledDetection(listOf(Rect(0, 0, 600, 40), Rect(0, 60, 600, 100)), 1920))
        assertTrue(PaddleOcrManager.needsTiledDetection(listOf(Rect(0, 0, 600, 40), Rect(0, 60, 300, 80)), 1920))
    }
}
