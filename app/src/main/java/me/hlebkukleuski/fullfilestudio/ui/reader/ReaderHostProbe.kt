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

package me.hlebkukleuski.fullfilestudio.ui.reader

import android.system.Os
import java.io.FileDescriptor
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.charset.StandardCharsets
import java.util.Locale
import kotlin.math.min
import me.hlebkukleuski.fullfilestudio.core.engine.DetectedFormat

internal object ReaderHostProbe {

    fun classifyError(rawMessage: String, hasReadableDescriptor: Boolean = true): StructuredUiError {
        return when {
            rawMessage.startsWith("DRM_PROTECTED") -> StructuredUiError(
                category = UiErrorCategory.CLOSED_LICENSE,
                message = rawMessage.removePrefix("DRM_PROTECTED:").trim(),
                allowHexFallback = false
            )
            rawMessage.startsWith("SECURITY_EXECUTABLE") -> StructuredUiError(
                category = UiErrorCategory.ACCESS_OR_SECURITY,
                message = rawMessage.removePrefix("SECURITY_EXECUTABLE:").trim(),
                allowHexFallback = false
            )
            rawMessage.startsWith("SECURITY_THREAT") -> StructuredUiError(
                category = UiErrorCategory.ACCESS_OR_SECURITY,
                message = rawMessage.removePrefix("SECURITY_THREAT:").trim(),
                allowHexFallback = hasReadableDescriptor
            )
            rawMessage.startsWith("UNSUPPORTED_ENCRYPTION") -> StructuredUiError(
                category = UiErrorCategory.ACCESS_OR_SECURITY,
                message = rawMessage.removePrefix("UNSUPPORTED_ENCRYPTION:").trim(),
                allowHexFallback = false
            )
            rawMessage.startsWith("PASSWORD_REQUIRED") -> StructuredUiError(
                category = UiErrorCategory.PASSWORD_REQUIRED,
                message = rawMessage.removePrefix("PASSWORD_REQUIRED:").trim(),
                allowHexFallback = false
            )
            rawMessage.contains("права", ignoreCase = true) ||
                rawMessage.contains("permission", ignoreCase = true) ||
                rawMessage.contains("EACCES", ignoreCase = true) ||
                rawMessage.contains("not permitted", ignoreCase = true) -> StructuredUiError(
                category = UiErrorCategory.ACCESS_OR_SECURITY,
                message = rawMessage,
                allowHexFallback = hasReadableDescriptor
            )
            else -> StructuredUiError(
                category = UiErrorCategory.FORMAT_STRUCTURE,
                message = rawMessage.removePrefix("CORRUPTED_PDF:").trim(),
                allowHexFallback = hasReadableDescriptor
            )
        }
    }

    /**
     * Performs a constant-space `pread` magic check in `:app` solely to distinguish
     * native host-played audio/video streams from formats routed into `:render`.
     * All container structure parsing, ZIP Central Directory inspection, decompression, and
     * XML/header sanitization execute strictly inside the isolated `:render` sandbox.
     */
    fun isValidMpegAudioSync(b0: Int, b1: Int, b2: Int): Boolean {
        if (b0 != 0xFF || (b1 and 0xE0) != 0xE0) return false
        if (b1 == 0xFE) return false // Reject UTF-16LE BOM (0xFF 0xFE)
        val versionBits = (b1 ushr 3) and 0x03
        val layerBits = (b1 ushr 1) and 0x03
        val bitrateIdx = (b2 ushr 4) and 0x0F
        val sampleRateIdx = (b2 ushr 2) and 0x03
        return versionBits != 1 && layerBits != 0 && bitrateIdx != 0x0F && sampleRateIdx != 3
    }

    fun isVerifiedMpegTs(sig: ByteArray): Boolean {
        if (sig.size >= 380 &&
            sig[0] == 0x47.toByte() &&
            sig[188] == 0x47.toByte() &&
            sig[376] == 0x47.toByte()
        ) {
            return true
        }
        return sig.size >= 392 &&
            sig[4] == 0x47.toByte() &&
            sig[196] == 0x47.toByte() &&
            sig[388] == 0x47.toByte()
    }

    fun probeHostMediaCandidate(fd: FileDescriptor, extensionHint: String = ""): Pair<DetectedFormat, ByteArray> {
        val buf = ByteArray(576)
        val n = try {
            Os.pread(fd, buf, 0, buf.size, 0L).coerceAtLeast(0)
        } catch (_: Throwable) {
            0
        }
        val sig = if (n == buf.size) buf else buf.copyOf(n)
        if (sig.size < 4) return DetectedFormat.UNKNOWN to sig

        val b0 = sig[0].toInt() and 0xFF
        val b1 = sig[1].toInt() and 0xFF
        val b2 = sig[2].toInt() and 0xFF
        val b3 = sig[3].toInt() and 0xFF

        /* Immediately reject non-media containers/documents/images/executables even if renamed to .mp3/.mp4 */
        val isNonMediaMagic =
            (b0 == 0xFF && b1 == 0xFE) || // UTF-16LE BOM
                (b0 == 0xFE && b1 == 0xFF) || // UTF-16BE BOM
                (b0 == 0x50 && b1 == 0x4B && (b2 == 0x03 || b2 == 0x05 || b2 == 0x07)) || // ZIP / OOXML / APK
                (b0 == 0x25 && b1 == 0x50 && b2 == 0x44 && b3 == 0x46) || // %PDF
                (b0 == 0x7F && b1 == 0x45 && b2 == 0x4C && b3 == 0x46) || // ELF
                (b0 == 0x64 && b1 == 0x65 && b2 == 0x78 && b3 == 0x0A) || // DEX
                (b0 == 0x4D && b1 == 0x5A) || // PE/MZ
                (b0 == 0xCA && b1 == 0xFE && b2 == 0xBA && b3 == 0xBE) || // Mach-O / Class
                (b0 == 0xFE && b1 == 0xED && b2 == 0xFA) ||
                (b0 == 0xCF && b1 == 0xFA && b2 == 0xED && b3 == 0xFE) ||
                (b0 == 0x89 && b1 == 0x50 && b2 == 0x4E && b3 == 0x47) || // PNG
                (b0 == 0xFF && b1 == 0xD8 && b2 == 0xFF) || // JPEG
                (b0 == 0x47 && b1 == 0x49 && b2 == 0x46 && b3 == 0x38) || // GIF
                (b0 == 0x42 && b1 == 0x4D) || // BMP
                (b0 == 0x49 && b1 == 0x49 && b2 == 0x2A && b3 == 0x00) || // TIFF LE
                (b0 == 0x4D && b1 == 0x4D && b2 == 0x00 && b3 == 0x2A) || // TIFF BE
                (b0 == 0xD0 && b1 == 0xCF && b2 == 0x11 && b3 == 0xE0) || // OLE2
                (b0 == 0x53 && b1 == 0x51 && b2 == 0x4C && b3 == 0x69) || // SQLite
                (b0 == 0x52 && b1 == 0x61 && b2 == 0x72 && b3 == 0x21) || // RAR
                (b0 == 0x37 && b1 == 0x7A && b2 == 0xBC && b3 == 0xAF) || // 7z
                (b0 == 0x1F && b1 == 0x8B) || // GZIP
                (b0 == 0x42 && b1 == 0x5A && b2 == 0x68) || // BZip2
                (b0 == 0xFD && b1 == 0x37 && b2 == 0x7A && b3 == 0x58) || // XZ
                (b0 == 0xEA && b1 == 0x44 && b2 == 0x52 && b3 == 0x4D) || // KFX DRM
                (b0 == 0x50 && b1 == 0x41 && b2 == 0x52 && b3 == 0x31) || // Parquet
                (b0 == 0x41 && b1 == 0x54 && b2 == 0x26 && b3 == 0x54) || // DjVu
                (b0 == 0x42 && b1 == 0x4C && b2 == 0x45 && b3 == 0x4E) || // Blender
                (b0 == 0x67 && b1 == 0x6C && b2 == 0x54 && b3 == 0x46) || // glTF binary
                b0 == '<'.code || b0 == '{'.code
        if (isNonMediaMagic) {
            return DetectedFormat.SVG to sig
        }

        if (sig.size >= 16 &&
            b0 == 0x30 && b1 == 0x26 && b2 == 0xB2 && b3 == 0x75 &&
            (sig[4].toInt() and 0xFF) == 0x8E && (sig[5].toInt() and 0xFF) == 0x66 &&
            (sig[6].toInt() and 0xFF) == 0xCF && (sig[7].toInt() and 0xFF) == 0x11
        ) {
            return DetectedFormat.MP4 to sig
        }
        if (b0 == 0x46 && b1 == 0x4C && b2 == 0x56 && b3 == 0x01) return DetectedFormat.MP4 to sig
        if (b0 == 0x00 && b1 == 0x00 && b2 == 0x01 && (b3 == 0xBA || b3 == 0xB3)) return DetectedFormat.MP4 to sig
        if (isVerifiedMpegTs(sig)) return DetectedFormat.MP4 to sig
        if (b0 == 0x4D && b1 == 0x54 && b2 == 0x68 && b3 == 0x64) return DetectedFormat.MP3 to sig
        if (sig.size >= 5 && b0 == 0x23 && b1 == 0x21 && b2 == 0x41 && b3 == 0x4D && sig[4] == 0x52.toByte()) {
            return DetectedFormat.MP3 to sig
        }

        if (sig.size >= 12) {
            if (b0 == 0x52 && b1 == 0x49 && b2 == 0x46 && b3 == 0x46) {
                val subType = String(sig, 8, 4, StandardCharsets.US_ASCII)
                return when (subType) {
                    "WAVE" -> DetectedFormat.MP3 to sig
                    "AVI " -> DetectedFormat.MP4 to sig
                    "WEBP" -> DetectedFormat.WEBP to sig
                    else -> DetectedFormat.SVG to sig
                }
            }
            if (b0 == 0x46 && b1 == 0x4F && b2 == 0x52 && b3 == 0x4D) {
                val subType = String(sig, 8, 4, StandardCharsets.US_ASCII)
                if (subType == "AIFF" || subType == "AIFC") return DetectedFormat.MP3 to sig
            }
            if (b0 == 0x66 && b1 == 0x4C && b2 == 0x61 && b3 == 0x43) return DetectedFormat.MP3 to sig
            if (b0 == 0x4F && b1 == 0x67 && b2 == 0x67 && b3 == 0x53) return DetectedFormat.MP3 to sig
            if (b0 == 0x1A && b1 == 0x45 && b2 == 0xDF && b3 == 0xA3) return DetectedFormat.MP4 to sig
            if (sig[4] == 'f'.code.toByte() &&
                sig[5] == 't'.code.toByte() &&
                sig[6] == 'y'.code.toByte() &&
                sig[7] == 'p'.code.toByte()
            ) {
                val rawBox = ByteBuffer.wrap(sig, 0, 4).order(ByteOrder.BIG_ENDIAN).int.toLong() and 0xFFFFFFFFL
                val payloadOff = if (rawBox == 1L && sig.size >= 20) 16 else 8
                val boxEnd = if (rawBox == 1L || rawBox == 0L) min(sig.size, 128) else rawBox.toInt().coerceIn(payloadOff + 4, min(sig.size, 128))
                val major = String(sig, payloadOff, 4, StandardCharsets.US_ASCII).lowercase(Locale.ROOT)
                val compatBrands = LinkedHashSet<String>()
                var p = payloadOff + 8
                while (p + 4 <= boxEnd) {
                    compatBrands.add(String(sig, p, 4, StandardCharsets.US_ASCII).lowercase(Locale.ROOT))
                    p += 4
                }
                val avifBrands = setOf("avif", "avis", "avio", "ma1b", "ma1a")
                val heicBrands = setOf(
                    "heic", "heix", "hevc", "hevx", "heim", "heis", "hevm", "hevs",
                    "mif1", "msf1", "miaf", "mihe", "mihb", "heif", "hif "
                )
                return if (major in avifBrands || compatBrands.any { it in avifBrands }) {
                    DetectedFormat.AVIF to sig
                } else if (major in heicBrands || compatBrands.any { it in heicBrands }) {
                    DetectedFormat.HEIC to sig
                } else if (major in setOf("m4a ", "m4b ", "m4p ", "aac ", "f4a ", "f4b ")) {
                    DetectedFormat.MP3 to sig
                } else {
                    DetectedFormat.MP4 to sig
                }
            }
            val atomSize = ((sig[0].toLong() and 0xFF) shl 24) or
                ((sig[1].toLong() and 0xFF) shl 16) or
                ((sig[2].toLong() and 0xFF) shl 8) or
                (sig[3].toLong() and 0xFF)
            val atomType = String(sig, 4, 4, StandardCharsets.US_ASCII)
            if ((atomSize >= 8L || (atomSize == 1L && sig.size >= 16)) &&
                atomType in setOf("moov", "mdat", "wide", "free", "skip")
            ) {
                return DetectedFormat.MP4 to sig
            }
        }
        val cleanExt = extensionHint.lowercase(Locale.ROOT).trim()
        if ((b0 == 0x49 && b1 == 0x44 && b2 == 0x33) ||
            (cleanExt in setOf("mp3", "aac", "mp2", "mpa") && isValidMpegAudioSync(b0, b1, b2))
        ) {
            return DetectedFormat.MP3 to sig
        }
        return DetectedFormat.UNKNOWN to sig
    }
}
