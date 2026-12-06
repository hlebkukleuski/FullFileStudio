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

package me.hlebkukleuski.fullfilestudio.clipboard

import android.content.ClipboardManager
import android.content.Context
import android.os.ParcelFileDescriptor
import androidx.test.core.app.ApplicationProvider
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class FileClipboardExporterTest {

    @Test
    fun fileNamesAreSanitizedAgainstTraversalAndControlCharacters() {
        assertEquals("passwd", FileClipboardExporter.sanitizeFileName("../../etc/passwd"))
        assertEquals("evil.txt", FileClipboardExporter.sanitizeFileName("..\\..\\evil.txt"))
        assertEquals("a_b_c.pdf", FileClipboardExporter.sanitizeFileName("a:b*c.pdf"))
        assertEquals("file", FileClipboardExporter.sanitizeFileName("..."))
        assertEquals("file", FileClipboardExporter.sanitizeFileName(""))
        val long = FileClipboardExporter.sanitizeFileName("x".repeat(300) + ".PDF")
        assertTrue(long.length <= 120)
        assertTrue(long.endsWith(".pdf"))
    }

    @Test
    fun descriptorExportCopiesBytesIntoPrivateCacheAndSetsUriClip() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val source = File(context.cacheDir, "source.bin").apply { writeBytes(ByteArray(200_000) { (it % 251).toByte() }) }
        val exporter = FileClipboardExporter(context)
        val ok = ParcelFileDescriptor.open(source, ParcelFileDescriptor.MODE_READ_ONLY).use { pfd ->
            exporter.copyFromDescriptor("../inner/report.pdf", pfd)
        }
        assertTrue(ok)
        val exported = File(File(context.cacheDir, FileClipboardExporter.EXPORT_DIR_NAME), "report.pdf")
        assertTrue(exported.isFile)
        assertTrue(exported.readBytes().contentEquals(source.readBytes()))
        val clip = (context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager).primaryClip!!
        val uri = clip.getItemAt(0).uri
        assertEquals("content", uri.scheme)
        assertEquals("${context.packageName}${FileClipboardExporter.AUTHORITY_SUFFIX}", uri.authority)

        assertTrue(exporter.copyLargeText("Book.epub", "large text body"))
        assertFalse(exported.exists())
        assertEquals("large text body", File(File(context.cacheDir, FileClipboardExporter.EXPORT_DIR_NAME), "Book.txt").readText())
    }
}
