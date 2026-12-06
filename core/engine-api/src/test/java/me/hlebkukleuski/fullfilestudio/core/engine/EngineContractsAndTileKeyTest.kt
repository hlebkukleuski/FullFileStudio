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

package me.hlebkukleuski.fullfilestudio.core.engine

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class EngineContractsAndTileKeyTest {

    @Test
    fun packedTileKeyRoundTripsPageZoomTileXAndTileYWithoutCollision() {
        val samples = listOf(
            intArrayOf(0, 0, 0, 1000),
            intArrayOf(7, -512, 1024, 2200),
            intArrayOf(42, 8192, -8192, 6000),
            intArrayOf(1_048_575, -16_384, 16_383, 16_383),
            intArrayOf(512, 16_383, -16_384, 1)
        )
        for ((page, tx, ty, zoom) in samples) {
            val key = PackedTileKey.create(pageIndex = page, tileX = tx, tileY = ty, zoomPermille = zoom)
            assertEquals("pageIndex mismatch", page, key.pageIndex)
            assertEquals("tileX mismatch", tx, key.tileX)
            assertEquals("tileY mismatch", ty, key.tileY)
            assertEquals("zoomPermille mismatch", zoom, key.zoomPermille)
        }

        val kTop = PackedTileKey.create(pageIndex = 3, tileX = 512, tileY = 0, zoomPermille = 2200)
        val kBot = PackedTileKey.create(pageIndex = 3, tileX = 512, tileY = 512, zoomPermille = 2200)
        val kZoom = PackedTileKey.create(pageIndex = 3, tileX = 512, tileY = 0, zoomPermille = 4000)
        assertNotEquals("Vertical tile coordinate tileY must participate in 64-bit key", kTop.raw, kBot.raw)
        assertNotEquals("Zoom permille must participate in 64-bit key", kTop.raw, kZoom.raw)
    }

    @Test
    fun legalLicensePolicyDistinguishesCopyleftPermissiveOpenSpecAndDrm() {
        for ((fmt, ext) in listOf(
            DetectedFormat.DWG to "dwg",
            DetectedFormat.MDB to "mdb",
            DetectedFormat.ACCDB to "accdb",
            DetectedFormat.MOBI to "mobi",
            DetectedFormat.AZW3 to "azw3",
            DetectedFormat.BLEND to "blend",
            DetectedFormat.DJVU to "djvu"
        )) {
            val verdict = LegalLicensePolicy.evaluate(fmt, ext)
            assertTrue(verdict.isLegallyPermitted)
            assertEquals("GPL_3_0_COPYLEFT_MODULE", verdict.licenseCategory)
            assertFalse(verdict.licenseCategory.contains("CLEAN_ROOM"))
        }

        val rarVerdict = LegalLicensePolicy.evaluate(DetectedFormat.RAR_V5, "rar")
        assertTrue(rarVerdict.isLegallyPermitted)
        assertEquals("PERMISSIVE_UPSTREAM_ARCHIVE_EXTRACTOR", rarVerdict.licenseCategory)

        val oneVerdict = LegalLicensePolicy.evaluate(DetectedFormat.ONE, "one")
        assertTrue(oneVerdict.isLegallyPermitted)
        assertEquals("MICROSOFT_OSP_OPEN_SPECIFICATION", oneVerdict.licenseCategory)

        val kfxVerdict = LegalLicensePolicy.evaluate(DetectedFormat.KFX, "kfx")
        assertFalse(kfxVerdict.isLegallyPermitted)
        val drmMobi = LegalLicensePolicy.evaluate(DetectedFormat.MOBI, "mobi", isDrmEncrypted = true)
        assertFalse(drmMobi.isLegallyPermitted)
    }
}
