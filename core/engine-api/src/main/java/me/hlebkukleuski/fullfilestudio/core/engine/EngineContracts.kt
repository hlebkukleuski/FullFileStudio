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

import android.graphics.Bitmap
import java.io.FileDescriptor
import java.util.Locale

sealed interface EngineErrorState {
    data class CorruptedOrUnsupported(val reason: String) : EngineErrorState
    data class PasswordRequiredOrEncrypted(val formatName: String, val details: String) : EngineErrorState
    data class ClosedLicenseBlocked(val formatName: String, val legalReason: String) : EngineErrorState
    data class ResourceLimitExceeded(val limitDescription: String) : EngineErrorState
    data class SecurityViolation(val violationMessage: String) : EngineErrorState
    data object OutOfMemory : EngineErrorState
    data class SandboxCrash(val details: String) : EngineErrorState
}

/**
 * Evaluates file formats against cryptographic DRM anti-circumvention statutes
 * (DMCA 17 U.S.C. § 1201 / EU InfoSoc Directive 2001/29/EC) and documents exact open-source
 * license provenance (`GPL-3.0` copyleft modules vs permissive upstream adaptations vs open specs).
 */
object LegalLicensePolicy {

    data class Verdict(
        val isLegallyPermitted: Boolean,
        val licenseCategory: String,
        val explanation: String
    )

    fun evaluate(
        format: DetectedFormat,
        extension: String,
        isDrmEncrypted: Boolean = false
    ): Verdict {
        val cleanExt = extension.lowercase(Locale.ROOT).trim()
        if (format == DetectedFormat.KFX || cleanExt == "kfx") {
            return Verdict(
                isLegallyPermitted = false,
                licenseCategory = "DRM_ANTI_CIRCUMVENTION_RESTRICTION",
                explanation = "Amazon Kindle KFX container is protected by cryptographic DRM. Circumventing technological protection measures (TPM/DRM) is prohibited under DMCA § 1201 and the EU InfoSoc Directive."
            )
        }

        if (format == DetectedFormat.KINDLE_DRM ||
            (isDrmEncrypted && (format == DetectedFormat.AZW3 || format == DetectedFormat.MOBI || cleanExt in setOf("azw3", "azw", "mobi", "prc")))
        ) {
            return Verdict(
                isLegallyPermitted = false,
                licenseCategory = "DRM_ANTI_CIRCUMVENTION_RESTRICTION",
                explanation = "This Kindle e-book (AZW3/MOBI) is encrypted with cryptographic DRM (Encryption Type != 0). Circumventing DRM protection is prohibited by DMCA § 1201 and international copyright law."
            )
        }

        if (format == DetectedFormat.RAR_V5 || format == DetectedFormat.RAR_V4 || cleanExt == "rar") {
            return Verdict(
                isLegallyPermitted = true,
                licenseCategory = "PERMISSIVE_UPSTREAM_ARCHIVE_EXTRACTOR",
                explanation = "Handled by a read-only RAR4/RAR5 extractor derived from libarchive (BSD-2-Clause) and Public Domain PPMd7 without proprietary UnRAR code."
            )
        }

        if (format in setOf(DetectedFormat.DJVU, DetectedFormat.DWG, DetectedFormat.BLEND, DetectedFormat.ACCDB, DetectedFormat.MDB, DetectedFormat.AZW3, DetectedFormat.MOBI) ||
            cleanExt in setOf("djvu", "djv", "dwg", "sat", "sab", "blend", "fbx", "accdb", "mdb", "azw3", "azw", "mobi", "prc")
        ) {
            return Verdict(
                isLegallyPermitted = true,
                licenseCategory = "GPL_3_0_COPYLEFT_MODULE",
                explanation = "Handled by the GPL-3.0-or-later engine module (:features:gpl-engines) derived from upstream GPL/LGPL open-source projects (Blender, DjVuLibre, GNU LibreDWG, Calibre, MDB Tools)."
            )
        }

        if (format == DetectedFormat.ONE || cleanExt == "one") {
            return Verdict(
                isLegallyPermitted = true,
                licenseCategory = "MICROSOFT_OSP_OPEN_SPECIFICATION",
                explanation = "Handled by a first-party read-only parser implementing the open [MS-ONESTORE] and [MS-ONE] specifications under the Microsoft Open Specifications Promise (OSP)."
            )
        }

        if (format in setOf(DetectedFormat.SQLITE, DetectedFormat.DBF, DetectedFormat.PARQUET) ||
            cleanExt in setOf("db", "db3", "s3db", "sl3", "sqlite", "sqlite3", "dbf", "parquet", "duckdb", "realm", "bson", "jsonl", "ndjson")
        ) {
            return Verdict(
                isLegallyPermitted = true,
                licenseCategory = "OPEN_SOURCE_READ_ONLY_DATABASE",
                explanation = "Handled by a read-only database inspector built on open format specifications and permissively licensed upstream designs (Public Domain SQLite, MIT DuckDB, Apache-2.0 Parquet & Realm Core)."
            )
        }

        if (format == DetectedFormat.FONT || cleanExt in setOf("ttf", "otf", "ttc", "woff", "woff2", "dfont")) {
            return Verdict(
                isLegallyPermitted = true,
                licenseCategory = "ISO_IEC_14496_22_OPEN_FONT_FORMAT",
                explanation = "Handled by a read-only OpenType/TrueType (ISO/IEC 14496-22) and W3C WOFF/WOFF2 font specimen inspector."
            )
        }

        if (format in setOf(DetectedFormat.MAX, DetectedFormat.RVT, DetectedFormat.INDD) ||
            cleanExt in setOf("max", "rvt", "indd")
        ) {
            return Verdict(
                isLegallyPermitted = true,
                licenseCategory = "CONTAINER_THUMBNAIL_AND_METADATA",
                explanation = "Extracts standard OLE2/XMP embedded preview thumbnails and document metadata in read-only mode."
            )
        }

        return Verdict(
            isLegallyPermitted = true,
            licenseCategory = "OPEN_SPECIFICATION_AND_PERMISSIVE_OPEN_SOURCE",
            explanation = "Handled by a read-only parser built on open specifications (ISO/ECMA/OSP/W3C/IETF) and permissively licensed open-source components."
        )
    }
}

object ServerEndpoints {
    @Volatile
    var baseUrl: String = "https://fullfile.studio"

    val privacyPolicyWebUrl: String get() = "$baseUrl/privacy.html"
    val termsOfServiceWebUrl: String get() = "$baseUrl/terms.html"
    val openSourceLicensesWebUrl: String get() = "$baseUrl/licenses.html"
}

/**
 * Zero-allocation 64-bit composite cache key packing all four viewport tile coordinates:
 * - [pageIndex]: 20 bits unsigned (`0..1_048_575`, bits `44..63`)
 * - [zoomPermille]: 14 bits unsigned (`1..16_383`, bits `30..43`)
 * - [tileX]: 15 bits signed two's complement (`-16_384..16_383`, bits `15..29`)
 * - [tileY]: 15 bits signed two's complement (`-16_384..16_383`, bits `0..14`)
 */
@JvmInline
value class PackedTileKey(val raw: Long) {
    val packed: Long get() = raw
    val pageIndex: Int get() = ((raw ushr 44) and 0xFFFFFL).toInt()
    val zoomPermille: Int get() = ((raw ushr 30) and 0x3FFFL).toInt()
    val tileX: Int get() = ((raw shl 34) shr 49).toInt()
    val tileY: Int get() = ((raw shl 49) shr 49).toInt()

    val x: Int get() = tileX
    val y: Int get() = tileY
    val zoom: Int get() = zoomPermille

    companion object {
        fun create(
            pageIndex: Int,
            tileX: Int,
            tileY: Int,
            zoomPermille: Int = 1000
        ): PackedTileKey {
            val p = pageIndex.coerceIn(0, 0xFFFFF).toLong()
            val z = zoomPermille.coerceIn(1, 0x3FFF).toLong()
            val tx = tileX.coerceIn(-16384, 16383).toLong() and 0x7FFFL
            val ty = tileY.coerceIn(-16384, 16383).toLong() and 0x7FFFL
            return PackedTileKey((p shl 44) or (z shl 30) or (tx shl 15) or ty)
        }
    }
}

data class SessionRenderOptions(
    val isLightTheme: Boolean = false,
    val localeOrdinal: Int = 0,
    val slideAnimationStep: Int = 0,
    val illustrationOnlyIndex: Int = -1
)

interface FileEngineProvider {
    fun canHandle(signature: ByteArray, extension: String): Boolean
    fun createSession(fd: FileDescriptor): DocumentSession
}

object DocumentPageFlags {
    const val LIGHT_THEME_PAGE_FLAG = 1 shl 30
    const val ILLUSTRATION_ONLY_PAGE_FLAG = 1 shl 29
    const val PAGE_INDEX_MASK = 0x000FFFFF
    const val MIN_VIEWPORT_ZOOM = 0.25f
    const val MAX_VIEWPORT_ZOOM = 8.0f
    const val MAX_VIEWPORT_ZOOM_PERMILLE = 8_000

    fun encodeLegacyPageMask(pageIndex: Int, options: SessionRenderOptions): Int {
        val baseIdx = if (options.illustrationOnlyIndex >= 0) {
            options.illustrationOnlyIndex and PAGE_INDEX_MASK
        } else {
            pageIndex and PAGE_INDEX_MASK
        }
        var encoded = baseIdx
        if (options.isLightTheme) encoded = encoded or LIGHT_THEME_PAGE_FLAG
        if (options.illustrationOnlyIndex >= 0) encoded = encoded or ILLUSTRATION_ONLY_PAGE_FLAG
        if (options.slideAnimationStep > 0) encoded = encoded or ((options.slideAnimationStep and 0xF) shl 20)
        if (options.localeOrdinal > 0) encoded = encoded or ((options.localeOrdinal and 0xF) shl 24)
        return encoded
    }
}

interface DatabaseSessionLocal : DocumentSession, me.hlebkukleuski.fullfilestudio.core.engine.modules.DatabaseSession {
    override val isSchemaTrustedStatus: Boolean
    override fun fetchVisibleRows(offsetIndex: Long, limit: Int): List<List<String>>
}

interface DocumentSession : AutoCloseable {
    val pageCount: Int
    val is3dContent: Boolean get() = false
    val isPresentationContent: Boolean get() = false
    val isCopyRestricted: Boolean get() = false

    fun getDocumentWidth(): Float = 0f
    fun getDocumentHeight(): Float = 0f

    fun getPageText(pageIndex: Int): String = ""

    fun getPageAspectRatio(pageIndex: Int): Float = 0.707f

    fun configureRenderOptions(options: SessionRenderOptions) {}

    fun renderTile(pageIndex: Int, tileX: Int, tileY: Int, zoomPermille: Int, bitmap: Bitmap) {}

    fun renderTile(key: PackedTileKey, bitmap: Bitmap) {
        renderTile(key.pageIndex, key.tileX, key.tileY, key.zoomPermille, bitmap)
    }

    /**
     * Renders a sub-viewport tile (such as a `512x512` high-DPI grid cell) at [zoomPermille]
     * using [referenceWidth] x [referenceHeight] as the unzoomed layout/fit viewport so scale,
     * margins, and text line-wrapping remain 100% identical to the `(referenceWidth x referenceHeight)`
     * overview buffer without mutating session-wide document dimensions.
     */
    fun renderRegionTile(
        pageIndex: Int,
        tileCenterX: Int,
        tileCenterY: Int,
        referenceWidth: Int,
        referenceHeight: Int,
        zoomPermille: Int,
        tileBitmap: Bitmap
    ) {
        val safeRefW = referenceWidth.coerceIn(64, 4096)
        val safeRefH = referenceHeight.coerceIn(64, 4096)
        if (tileBitmap.width == safeRefW && tileBitmap.height == safeRefH) {
            renderTile(pageIndex, tileCenterX, tileCenterY, zoomPermille, tileBitmap)
            return
        }
        val scratch = Bitmap.createBitmap(safeRefW, safeRefH, Bitmap.Config.ARGB_8888)
        try {
            renderTile(pageIndex, tileCenterX, tileCenterY, zoomPermille, scratch)
            tileBitmap.eraseColor(android.graphics.Color.TRANSPARENT)
            val dx = (tileBitmap.width - safeRefW) * 0.5f
            val dy = (tileBitmap.height - safeRefH) * 0.5f
            android.graphics.Canvas(tileBitmap).drawBitmap(scratch, dx, dy, null)
        } finally {
            scratch.recycle()
        }
    }

    fun render3dViewport(
        yawDeg: Float,
        pitchDeg: Float,
        zoomPermille: Int,
        isLightTheme: Boolean,
        localeOrdinal: Int,
        bitmap: Bitmap
    ) {
        val opts = SessionRenderOptions(isLightTheme = isLightTheme, localeOrdinal = localeOrdinal)
        configureRenderOptions(opts)
        val encoded = DocumentPageFlags.encodeLegacyPageMask(if (isLightTheme) 1 else 0, opts)
        renderTile(encoded, yawDeg.toInt(), pitchDeg.toInt(), zoomPermille, bitmap)
    }

    fun render3dViewport(
        yawDeg: Float,
        pitchDeg: Float,
        zoomPermille: Int,
        isLightTheme: Boolean,
        localeOrdinal: Int,
        bitmap: Bitmap,
        panX: Float,
        panY: Float,
        isOrtho2d: Boolean,
        modelColorOverride: Int
    ) {
        configure3dCamera(panX, panY, isOrtho2d, modelColorOverride)
        render3dViewport(yawDeg, pitchDeg, zoomPermille, isLightTheme, localeOrdinal, bitmap)
    }

    fun configure3dCamera(panX: Float, panY: Float, isOrtho2d: Boolean, modelColorOverride: Int) {}

    /**
     * Bitmask of 3D scene capabilities for remote fallback parity:
     * bit 0 (`1`) = flat 2D CAD default mode;
     * bit 1 (`2`) = supports 1-tap solid model color override.
     */
    fun get3dSceneCapabilities(): Int = 0

    fun search(query: String, startPage: Int = 0): Long = -1L

    fun getSheetNames(): List<String> = emptyList()
    fun getActiveSheetIndex(): Int = 0
    fun setActiveSheetIndex(index: Int) {}
    fun getColumnWidths(): FloatArray = FloatArray(0)
    fun getRowHeights(): FloatArray = FloatArray(0)
    fun getCellText(row: Int, col: Int): String = ""
    fun getSelectedRangeText(startRow: Int, startCol: Int, endRow: Int, endCol: Int): String = ""
    fun getSheetFilterStateJson(): String = ""
    fun getSheetFilterColumnValuesJson(col: Int): String = ""
    fun applySheetFilterCommand(commandJson: String): Boolean = false

    fun getLastError(): String? = null

    fun getMissingResources(): List<String> = emptyList()
    fun provideResource(name: String, fd: FileDescriptor): Boolean = false
    fun applyProvidedResources(): Boolean = false
    fun getAnimationDuration(): Float = 0f
    fun setAnimationTime(seconds: Float) {}
    fun getAnimationClips(): List<String> = emptyList()
    fun setAnimationClip(index: Int) {}
    fun getStateVersion(): Long = 1L

    override fun close()
}

/**
 * Typed delegation marker allowing host UI layers to unwrap an underlying session
 * (such as `MediaPlaybackSession`) without reflection.
 */
interface UnwrappableDocumentSession : DocumentSession {
    val delegateSession: DocumentSession
}
