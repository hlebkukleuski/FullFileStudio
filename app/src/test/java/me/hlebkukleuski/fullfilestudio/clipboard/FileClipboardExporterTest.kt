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
import android.content.Intent
import android.content.pm.LabeledIntent
import android.net.Uri
import android.os.Build
import android.os.ParcelFileDescriptor
import androidx.core.content.FileProvider
import androidx.core.net.toUri
import androidx.test.core.app.ApplicationProvider
import java.io.File
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowToast

@RunWith(RobolectricTestRunner::class)
class FileClipboardExporterTest {

    @Before
    @After
    fun clearFileProviderCache() {
        val field = FileProvider::class.java.getDeclaredField("sCache")
        field.isAccessible = true
        (field.get(null) as? MutableMap<*, *>)?.clear()
    }

    @Test
    fun fileNamesAreSanitizedAgainstTraversalAndControlCharacters() {
        assertEquals("passwd", FileClipboardExporter.sanitizeFileName("../../etc/passwd"))
        assertEquals("evil.txt", FileClipboardExporter.sanitizeFileName("..\\..\\evil.txt"))
        assertEquals("a_b_c.pdf", FileClipboardExporter.sanitizeFileName("a:b*c.pdf"))
        assertEquals("file", FileClipboardExporter.sanitizeFileName("..."))
        assertEquals("file", FileClipboardExporter.sanitizeFileName(". ."))
        assertEquals("file", FileClipboardExporter.sanitizeFileName(" . .. "))
        assertEquals("file", FileClipboardExporter.sanitizeFileName(""))
        val long = FileClipboardExporter.sanitizeFileName("x".repeat(300) + ".PDF")
        assertTrue(long.length <= 120)
        assertTrue(long.endsWith(".pdf"))
    }

    @Test
    fun descriptorExportUsesMultiSlotCacheAndPrunesOldestSlotCleanly() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val exportRoot = File(context.cacheDir, FileClipboardExporter.EXPORT_DIR_NAME)
        exportRoot.deleteRecursively()

        val source = File(context.cacheDir, "source.bin").apply { writeBytes(ByteArray(200_000) { (it % 251).toByte() }) }
        val exporter = FileClipboardExporter(context)
        val ok = ParcelFileDescriptor.open(source, ParcelFileDescriptor.MODE_READ_ONLY).use { pfd ->
            exporter.copyFromDescriptor("../inner/report.pdf", pfd)
        }
        assertTrue(ok)
        val clip = (context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager).primaryClip!!
        val uri1 = clip.getItemAt(0).uri
        assertEquals("content", uri1.scheme)
        assertEquals("${context.packageName}${FileClipboardExporter.AUTHORITY_SUFFIX}", uri1.authority)
        val slot1File = exportRoot.walkTopDown().first { it.isFile && it.name == "report.pdf" }
        assertTrue(slot1File.readBytes().contentEquals(source.readBytes()))

        // Exporting a second file must NOT immediately delete slot 1 (multi-slot cache keeps prior clip valid)
        assertTrue(exporter.copyLargeText("Book.epub", "large text body"))
        assertTrue("Prior exported file must survive next export within multi-slot cap", slot1File.exists())
        val slot2File = exportRoot.walkTopDown().first { it.isFile && it.name == "Book.txt" }
        assertEquals("large text body", slot2File.readText())

        // Exporting beyond MAX_CACHED_SLOTS (4) evicts the oldest slot cleanly
        for (i in 3..6) {
            assertTrue(exporter.copyLargeText("Doc$i.txt", "body $i"))
        }
        assertFalse("Oldest slot must be pruned once MAX_CACHED_SLOTS is exceeded", slot1File.exists())
        val survivingSlots = exportRoot.listFiles()?.filter { it.isDirectory && it.name.startsWith("slot_") }.orEmpty()
        assertEquals(FileClipboardExporter.MAX_CACHED_SLOTS, survivingSlots.size)
    }

    @Test
    fun shareExportStagesFileIntoOwnedProviderWithMimeClipDataAndCopyReceiver() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val source = File(context.cacheDir, "raw_doc").apply { writeText("%PDF-1.7\n") }
        val exporter = FileClipboardExporter(context)
        val exported = ParcelFileDescriptor.open(source, ParcelFileDescriptor.MODE_READ_ONLY).use { pfd ->
            exporter.exportFileForShare(
                uri = "virtual://archive/doc".toUri(),
                displayName = "report",
                fallbackExtension = "pdf",
                virtualDescriptor = pfd
            )
        }
        assertNotNull(exported)
        exported!!
        assertEquals("report.pdf", exported.displayName)
        assertEquals("content", exported.uri.scheme)
        assertEquals("${context.packageName}${FileClipboardExporter.AUTHORITY_SUFFIX}", exported.uri.authority)

        val chooser = FileClipboardExporter.buildShareChooserIntent(
            context = context,
            exported = exported,
            copyActionLabel = "Copy",
            copiedMessage = "Copied",
            copyFailedMessage = "Failed"
        )
        assertEquals(Intent.ACTION_CHOOSER, chooser.action)
        assertTrue((chooser.flags and Intent.FLAG_GRANT_READ_URI_PERMISSION) != 0)
        assertEquals(exported.uri, chooser.clipData?.getItemAt(0)?.uri)

        @Suppress("DEPRECATION")
        val target = chooser.getParcelableExtra<Intent>(Intent.EXTRA_INTENT)
        assertNotNull(target)
        target!!
        assertEquals(Intent.ACTION_SEND, target.action)
        assertEquals(exported.mimeType, target.type)
        assertTrue((target.flags and Intent.FLAG_GRANT_READ_URI_PERMISSION) != 0)
        assertEquals(exported.uri, target.clipData?.getItemAt(0)?.uri)
        @Suppress("DEPRECATION")
        assertEquals(exported.uri, target.getParcelableExtra<Uri>(Intent.EXTRA_STREAM))

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            @Suppress("DEPRECATION")
            val actions = chooser.getParcelableArrayExtra(Intent.EXTRA_CHOOSER_CUSTOM_ACTIONS)
            assertNotNull(actions)
            assertEquals(1, actions!!.size)
        } else {
            @Suppress("DEPRECATION")
            val initial = chooser.getParcelableArrayExtra(Intent.EXTRA_INITIAL_INTENTS)
            assertNotNull("Pre-Android 14 Share Sheet must include Copy via EXTRA_INITIAL_INTENTS", initial)
            assertEquals(1, initial!!.size)
        }

        val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        clipboard.clearPrimaryClip()
        ShadowToast.reset()
        val receiver = ClipboardShareCopyReceiver()

        // Foreign authority URI must be ignored
        receiver.onReceive(
            context,
            Intent(ClipboardShareCopyReceiver.ACTION_COPY_SHARED_FILE).apply {
                putExtra(ClipboardShareCopyReceiver.EXTRA_FILE_URI, "content://com.other.app/secret.pdf".toUri())
                putExtra(ClipboardShareCopyReceiver.EXTRA_DISPLAY_NAME, "secret.pdf")
            }
        )
        assertNull(clipboard.primaryClip)

        // Owned ClipboardFileProvider URI must copy cleanly and show confirmation Toast on all Android versions
        receiver.onReceive(
            context,
            Intent(ClipboardShareCopyReceiver.ACTION_COPY_SHARED_FILE).apply {
                putExtra(ClipboardShareCopyReceiver.EXTRA_FILE_URI, exported.uri)
                putExtra(ClipboardShareCopyReceiver.EXTRA_DISPLAY_NAME, exported.displayName)
                putExtra(ClipboardShareCopyReceiver.EXTRA_COPIED_MESSAGE, "Copied")
            }
        )
        assertEquals(exported.uri, clipboard.primaryClip?.getItemAt(0)?.uri)
        assertEquals("Copied", ShadowToast.getTextOfLatestToast())

        // Images must also receive the custom Copy action on Android 14+ alongside ClipData
        val imageSource = File(context.cacheDir, "photo.png").apply { writeBytes(byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47)) }
        val exportedImage = exporter.exportFileForShare(
            uri = Uri.fromFile(imageSource),
            displayName = "photo.png"
        )
        assertNotNull(exportedImage)
        exportedImage!!
        val imageChooser = FileClipboardExporter.buildShareChooserIntent(
            context = context,
            exported = exportedImage,
            copyActionLabel = "Copy",
            copiedMessage = "Copied",
            copyFailedMessage = "Failed"
        )
        assertEquals(exportedImage.uri, imageChooser.clipData?.getItemAt(0)?.uri)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            @Suppress("DEPRECATION")
            val imageActions = imageChooser.getParcelableArrayExtra(Intent.EXTRA_CHOOSER_CUSTOM_ACTIONS)
            assertNotNull(imageActions)
            assertEquals(1, imageActions!!.size)
        }
    }

    @Test
    @Config(sdk = [33])
    fun preAndroid14ShareChooserUsesTokenGuardedCopyActivity() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val source = File(context.cacheDir, "legacy_doc.pdf").apply { writeText("%PDF-1.7\n") }
        val exporter = FileClipboardExporter(context)
        val exported = exporter.exportFileForShare(
            uri = Uri.fromFile(source),
            displayName = "legacy_doc.pdf"
        )
        assertNotNull(exported)
        exported!!

        val chooser = FileClipboardExporter.buildShareChooserIntent(
            context = context,
            exported = exported,
            copyActionLabel = "Copy",
            copiedMessage = "Copied",
            copyFailedMessage = "Failed"
        )
        @Suppress("DEPRECATION")
        val initial = chooser.getParcelableArrayExtra(Intent.EXTRA_INITIAL_INTENTS)
        assertNotNull(initial)
        assertEquals(1, initial!!.size)
        val labeled = initial[0] as LabeledIntent
        assertEquals("Copy", labeled.nonLocalizedLabel.toString())

        val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        clipboard.clearPrimaryClip()
        ShadowToast.reset()

        // Spoofed external invocation without valid session token must be silently ignored
        val spoofedIntent = Intent(labeled).apply {
            putExtra(ClipboardShareCopyActivity.EXTRA_SHARE_TOKEN, "forged-token")
        }
        val spoofedActivity = Robolectric.buildActivity(ClipboardShareCopyActivity::class.java, spoofedIntent)
            .create()
            .get()
        assertTrue(spoofedActivity.isFinishing)
        assertNull(clipboard.primaryClip)
        assertNull(ShadowToast.getTextOfLatestToast())

        // Genuine Share Sheet launch with valid session token must copy and show confirmation Toast
        val realActivity = Robolectric.buildActivity(ClipboardShareCopyActivity::class.java, labeled)
            .create()
            .get()
        assertTrue(realActivity.isFinishing)
        assertEquals(exported.uri, clipboard.primaryClip?.getItemAt(0)?.uri)
        assertEquals("Copied", ShadowToast.getTextOfLatestToast())
    }

    @Test
    fun slotPruningOrdersByTimestampSoNewProcessSlotsAreNeverEvictedByOldHighSeq() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val exportRoot = File(context.cacheDir, FileClipboardExporter.EXPORT_DIR_NAME)
        exportRoot.deleteRecursively()
        exportRoot.mkdirs()

        // Seed 4 old slots with older timestamps but high sequence numbers (e.g. from a previous process run)
        val oldestDir = File(exportRoot, "slot_1000000000000_90").apply { mkdirs(); File(this, "a.txt").writeText("old0") }
        File(exportRoot, "slot_1000000000001_91").apply { mkdirs(); File(this, "b.txt").writeText("old1") }
        File(exportRoot, "slot_1000000000002_92").apply { mkdirs(); File(this, "c.txt").writeText("old2") }
        File(exportRoot, "slot_1000000000003_93").apply { mkdirs(); File(this, "d.txt").writeText("old3") }

        val exporter = FileClipboardExporter(context)
        assertTrue(exporter.copyLargeText("Fresh.txt", "fresh payload"))

        assertFalse("Oldest timestamp slot must be evicted", oldestDir.exists())
        val freshFile = exportRoot.walkTopDown().firstOrNull { it.isFile && it.name == "Fresh.txt" }
        assertNotNull("Newly exported slot with newer timestamp must survive pruning", freshFile)
        assertEquals("fresh payload", freshFile!!.readText())
    }
}
