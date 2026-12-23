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

import android.app.Activity
import android.app.PendingIntent
import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.LabeledIntent
import android.graphics.drawable.Icon
import android.net.Uri
import android.os.Build
import android.os.ParcelFileDescriptor
import android.os.Parcelable
import android.service.chooser.ChooserAction
import android.webkit.MimeTypeMap
import androidx.core.content.FileProvider
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.util.Locale
import java.util.concurrent.atomic.AtomicLong
import me.hlebkukleuski.fullfilestudio.R

class FileClipboardExporter(context: Context) {

    data class ExportedFile(
        val uri: Uri,
        val displayName: String,
        val mimeType: String
    )

    private val appContext: Context = context.applicationContext ?: context
    private val authority: String = "${appContext.packageName}$AUTHORITY_SUFFIX"
    private val exportDir: File get() = File(appContext.cacheDir, EXPORT_DIR_NAME)

    fun copyContentUri(uri: Uri, displayName: String): Boolean {
        if (uri.scheme != "content") return false
        val exported = exportFromStream(ensureExtension(displayName, null, uri), uri) {
            appContext.contentResolver.openInputStream(uri)
        } ?: return false
        return setUriClip(exported.uri, exported.displayName)
    }

    fun copyFileUri(uri: Uri, displayName: String): Boolean =
        copyFromStream(displayName) { appContext.contentResolver.openInputStream(uri) }

    fun copyFromStream(displayName: String, open: () -> InputStream?): Boolean {
        val exported = exportFromStream(displayName, null, open) ?: return false
        return setUriClip(exported.uri, exported.displayName)
    }

    fun copyFromDescriptor(displayName: String, source: ParcelFileDescriptor): Boolean {
        val exported = exportFromDescriptor(displayName, source) ?: return false
        return setUriClip(exported.uri, exported.displayName)
    }

    fun exportFileForShare(
        uri: Uri,
        displayName: String,
        fallbackExtension: String? = null,
        virtualDescriptor: ParcelFileDescriptor? = null
    ): ExportedFile? {
        val name = ensureExtension(displayName, fallbackExtension, uri)
        if (virtualDescriptor != null) {
            return exportFromDescriptor(name, virtualDescriptor, originalUri = uri)
        }
        return when (uri.scheme) {
            "content", "file" -> exportFromStream(name, uri) {
                appContext.contentResolver.openInputStream(uri)
            }
            else -> null
        }
    }

    fun exportLargeText(baseName: String, text: String): ExportedFile? {
        val safe = sanitizeFileName(baseName)
        val name = safe.substringBeforeLast('.', safe) + ".txt"
        val target = prepareTarget(name) ?: return null
        return try {
            target.writeText(text, Charsets.UTF_8)
            buildExportedFile(target, null)
        } catch (_: IOException) {
            cleanupFailedTarget(target)
            null
        } catch (_: RuntimeException) {
            cleanupFailedTarget(target)
            null
        } finally {
            releaseSlot(target)
        }
    }

    fun copyLargeText(baseName: String, text: String): Boolean {
        val exported = exportLargeText(baseName, text) ?: return false
        return setUriClip(exported.uri, exported.displayName)
    }

    fun setUriClip(uri: Uri, displayName: String): Boolean {
        val clip = ClipData.newUri(appContext.contentResolver, displayName, uri)
        return setClip(clip)
    }

    private fun exportFromStream(
        displayName: String,
        originalUri: Uri?,
        open: () -> InputStream?
    ): ExportedFile? {
        val target = prepareTarget(displayName) ?: return null
        return try {
            val input = open() ?: run {
                cleanupFailedTarget(target)
                return null
            }
            input.use { src -> FileOutputStream(target).use { dst -> copyBounded(src, dst) } }
            buildExportedFile(target, originalUri)
        } catch (_: IOException) {
            cleanupFailedTarget(target)
            null
        } catch (_: RuntimeException) {
            cleanupFailedTarget(target)
            null
        } finally {
            releaseSlot(target)
        }
    }

    private fun exportFromDescriptor(
        displayName: String,
        source: ParcelFileDescriptor,
        originalUri: Uri? = null
    ): ExportedFile? {
        val target = prepareTarget(displayName) ?: return null
        return try {
            ParcelFileDescriptor.dup(source.fileDescriptor).use { dup ->
                ParcelFileDescriptor.AutoCloseInputStream(dup).use { input ->
                    FileOutputStream(target).use { dst -> copyPositional(input.channel, dst) }
                }
            }
            buildExportedFile(target, originalUri)
        } catch (_: IOException) {
            cleanupFailedTarget(target)
            null
        } catch (_: RuntimeException) {
            cleanupFailedTarget(target)
            null
        } finally {
            releaseSlot(target)
        }
    }

    private fun buildExportedFile(file: File, originalUri: Uri?): ExportedFile {
        val uri = FileProvider.getUriForFile(appContext, authority, file)
        val mime = resolveMimeType(uri, file.name, originalUri)
        return ExportedFile(uri = uri, displayName = file.name, mimeType = mime)
    }

    private fun ensureExtension(displayName: String, fallbackExtension: String?, originalUri: Uri?): String {
        val sanitized = sanitizeFileName(displayName)
        val dot = sanitized.lastIndexOf('.')
        val existingExt = if (dot > 0 && dot < sanitized.lastIndex) sanitized.substring(dot + 1) else ""
        val looksLikeExt = existingExt.isNotEmpty() && existingExt.length in 1..10 &&
            existingExt.all(Char::isLetterOrDigit) && existingExt.any(Char::isLetter)
        if (looksLikeExt) return sanitized
        val cleanedFallback = fallbackExtension
            ?.trim()
            ?.trimStart('.')
            ?.lowercase(Locale.ROOT)
            ?.takeIf { it.isNotEmpty() && it.length <= 12 && it.all(Char::isLetterOrDigit) }
        val inferred = cleanedFallback ?: originalUri
            ?.takeIf { it.scheme == "content" }
            ?.let { try { appContext.contentResolver.getType(it) } catch (_: Throwable) { null } }
            ?.let { MimeTypeMap.getSingleton().getExtensionFromMimeType(it) }
            ?.lowercase(Locale.ROOT)
            ?.takeIf { it.isNotEmpty() && it.length <= 12 }
        return if (inferred != null) sanitizeFileName("$sanitized.$inferred") else sanitized
    }

    private fun resolveMimeType(exportedUri: Uri, fileName: String, originalUri: Uri?): String {
        val providerType = try {
            appContext.contentResolver.getType(exportedUri)
        } catch (_: Throwable) {
            null
        }
        if (!providerType.isNullOrBlank() && providerType != OCTET_STREAM) return providerType
        val ext = fileName.substringAfterLast('.', "").lowercase(Locale.ROOT)
        if (ext.isNotEmpty() && ext != fileName.lowercase(Locale.ROOT)) {
            MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext)?.takeIf { it.isNotBlank() }?.let { return it }
        }
        if (originalUri != null && originalUri.scheme == "content") {
            val orig = try { appContext.contentResolver.getType(originalUri) } catch (_: Throwable) { null }
            if (!orig.isNullOrBlank() && orig != "*/*") return orig
        }
        return OCTET_STREAM
    }

    private fun setClip(clip: ClipData): Boolean {
        val manager = appContext.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager ?: return false
        return try {
            manager.setPrimaryClip(clip)
            true
        } catch (_: RuntimeException) {
            false
        }
    }

    private fun cleanupFailedTarget(target: File) {
        val parent = target.parentFile
        target.delete()
        if (parent != null && parent != exportDir && parent.name.startsWith("slot_")) {
            parent.deleteRecursively()
        }
    }

    private fun releaseSlot(target: File) {
        val name = target.parentFile?.name ?: return
        synchronized(slotLock) {
            activeSlotNames.remove(name)
        }
    }

    private fun prepareTarget(displayName: String): File? = synchronized(slotLock) {
        val dir = exportDir
        if (!dir.exists() && !dir.mkdirs()) return null
        pruneOldSlotsLocked(dir, keepCount = MAX_CACHED_SLOTS - 1)
        val seq = exportSlotSequence.incrementAndGet()
        val slotDir = File(dir, "slot_${System.currentTimeMillis()}_$seq")
        if (!slotDir.exists() && !slotDir.mkdirs()) return null
        val target = File(slotDir, sanitizeFileName(displayName))
        val isSafe = try {
            target.canonicalPath.startsWith(slotDir.canonicalPath + File.separator)
        } catch (_: IOException) {
            false
        }
        if (!isSafe) {
            slotDir.deleteRecursively()
            return null
        }
        activeSlotNames.add(slotDir.name)
        target
    }

    private fun pruneOldSlotsLocked(dir: File, keepCount: Int) {
        val entries = dir.listFiles() ?: return
        // Clean up any legacy flat files directly inside clipboard_export/
        val slotDirs = ArrayList<File>(entries.size)
        for (entry in entries) {
            if (entry.isDirectory && entry.name.startsWith("slot_")) {
                slotDirs.add(entry)
            } else {
                entry.deleteRecursively()
            }
        }
        if (slotDirs.isEmpty()) return
        // Sort newest-first by wall-clock timestamp segment, then per-process sequence, then lastModified.
        // Sorting by sequence alone would evict newly created slots after process restart when sequence resets.
        slotDirs.sortWith(
            compareByDescending<File> { parseSlotTimestamp(it.name) }
                .thenByDescending { parseSlotSequence(it.name) }
                .thenByDescending { it.lastModified() }
        )
        var retainedBytes = 0L
        var retainedCount = 0
        for (slot in slotDirs) {
            val isInFlight = slot.name in activeSlotNames
            val slotSize = slot.listFiles()?.sumOf { f -> if (f.isFile) f.length() else 0L } ?: 0L
            if (isInFlight) {
                retainedBytes += slotSize
                retainedCount++
                continue
            }
            if (retainedCount >= keepCount || (retainedCount > 0 && retainedBytes + slotSize > MAX_RETAINED_CACHE_BYTES)) {
                slot.deleteRecursively()
            } else {
                retainedBytes += slotSize
                retainedCount++
            }
        }
    }

    private fun copyBounded(src: InputStream, dst: FileOutputStream) {
        val buffer = ByteArray(BUFFER_SIZE)
        var total = 0L
        while (true) {
            val read = src.read(buffer)
            if (read < 0) break
            total += read
            if (total > MAX_EXPORT_BYTES) throw IOException("File too large for export")
            dst.write(buffer, 0, read)
        }
    }

    private fun copyPositional(channel: FileChannel, dst: FileOutputStream) {
        val size = channel.size()
        if (size > MAX_EXPORT_BYTES) throw IOException("File too large for export")
        val buffer = ByteBuffer.allocate(BUFFER_SIZE)
        var position = 0L
        while (position < size) {
            buffer.clear()
            val read = channel.read(buffer, position)
            if (read <= 0) break
            dst.write(buffer.array(), 0, read)
            position += read
        }
    }

    companion object {
        const val AUTHORITY_SUFFIX = ".clipboard"
        const val EXPORT_DIR_NAME = "clipboard_export"
        const val MAX_CACHED_SLOTS = 4
        private const val MAX_RETAINED_CACHE_BYTES = 128L * 1024L * 1024L
        private const val OCTET_STREAM = "application/octet-stream"
        private const val BUFFER_SIZE = 64 * 1024
        private const val MAX_EXPORT_BYTES = 2L * 1024L * 1024L * 1024L
        private const val COPY_ACTION_REQUEST_CODE = 4091
        private val exportSlotSequence = AtomicLong(0L)
        private val slotLock = Any()
        private val activeSlotNames = HashSet<String>()
        private val UNSAFE_CHARS = Regex("[\\\\/:*?\"<>|\\u0000-\\u001f]")

        internal fun parseSlotTimestamp(name: String): Long {
            val firstUnderscore = name.indexOf('_')
            if (firstUnderscore < 0) return 0L
            val secondUnderscore = name.indexOf('_', firstUnderscore + 1)
            if (secondUnderscore <= firstUnderscore + 1) return 0L
            return name.substring(firstUnderscore + 1, secondUnderscore).toLongOrNull() ?: 0L
        }

        internal fun parseSlotSequence(name: String): Long =
            name.substringAfterLast('_', "").toLongOrNull() ?: 0L

        fun sanitizeFileName(raw: String): String {
            val base = raw.substringAfterLast('/').substringAfterLast('\\')
                .replace(UNSAFE_CHARS, "_")
                .trim { it.isWhitespace() || it == '.' }
            val safe = base.ifEmpty { "file" }
            return if (safe.length <= 120) safe else {
                val dot = safe.lastIndexOf('.')
                val rawExt = if (dot > 0 && dot < safe.lastIndex) safe.substring(dot + 1) else ""
                val validExt = if (rawExt.length in 1..10 && rawExt.all(Char::isLetterOrDigit) && rawExt.any(Char::isLetter)) {
                    rawExt.lowercase(Locale.ROOT)
                } else {
                    ""
                }
                if (validExt.isEmpty()) {
                    safe.take(120)
                } else {
                    val stem = safe.substring(0, dot).take((120 - validExt.length - 1).coerceAtLeast(1))
                    "$stem.$validExt"
                }
            }
        }

        fun buildShareChooserIntent(
            context: Context,
            exported: ExportedFile,
            copyActionLabel: String,
            copiedMessage: String,
            copyFailedMessage: String
        ): Intent {
            val sendIntent = Intent(Intent.ACTION_SEND).apply {
                type = exported.mimeType
                putExtra(Intent.EXTRA_STREAM, exported.uri)
                putExtra(Intent.EXTRA_TITLE, exported.displayName)
                clipData = ClipData.newUri(context.contentResolver, exported.displayName, exported.uri)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            val chooser = Intent.createChooser(sendIntent, exported.displayName).apply {
                clipData = ClipData.newUri(context.contentResolver, exported.displayName, exported.uri)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                if (context !is Activity) addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                val copyIntent = Intent(context, ClipboardShareCopyReceiver::class.java).apply {
                    action = ClipboardShareCopyReceiver.ACTION_COPY_SHARED_FILE
                    putExtra(ClipboardShareCopyReceiver.EXTRA_FILE_URI, exported.uri)
                    putExtra(ClipboardShareCopyReceiver.EXTRA_DISPLAY_NAME, exported.displayName)
                    putExtra(ClipboardShareCopyReceiver.EXTRA_COPIED_MESSAGE, copiedMessage)
                    putExtra(ClipboardShareCopyReceiver.EXTRA_FAILED_MESSAGE, copyFailedMessage)
                }
                val pendingIntent = PendingIntent.getBroadcast(
                    context,
                    COPY_ACTION_REQUEST_CODE,
                    copyIntent,
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
                )
                val copyAction = ChooserAction.Builder(
                    Icon.createWithResource(context, R.drawable.ic_share_copy),
                    copyActionLabel,
                    pendingIntent
                ).build()
                chooser.putExtra(Intent.EXTRA_CHOOSER_CUSTOM_ACTIONS, arrayOf(copyAction))
            } else {
                // Android 10–13 fallback: expose a direct "Copy" action inside the system Share Sheet
                val copyActivityIntent = Intent(context, ClipboardShareCopyActivity::class.java).apply {
                    action = ClipboardShareCopyReceiver.ACTION_COPY_SHARED_FILE
                    putExtra(ClipboardShareCopyReceiver.EXTRA_FILE_URI, exported.uri)
                    putExtra(ClipboardShareCopyReceiver.EXTRA_DISPLAY_NAME, exported.displayName)
                    putExtra(ClipboardShareCopyReceiver.EXTRA_COPIED_MESSAGE, copiedMessage)
                    putExtra(ClipboardShareCopyReceiver.EXTRA_FAILED_MESSAGE, copyFailedMessage)
                    putExtra(ClipboardShareCopyActivity.EXTRA_SHARE_TOKEN, ClipboardShareCopyActivity.sessionToken)
                }
                val labeled = LabeledIntent(
                    copyActivityIntent,
                    context.packageName,
                    copyActionLabel,
                    R.drawable.ic_share_copy
                )
                chooser.putExtra(Intent.EXTRA_INITIAL_INTENTS, arrayOf<Parcelable>(labeled))
            }
            return chooser
        }

        fun launchShareChooser(
            context: Context,
            exported: ExportedFile,
            copyActionLabel: String,
            copiedMessage: String,
            copyFailedMessage: String
        ): Boolean {
            val chooser = buildShareChooserIntent(
                context = context,
                exported = exported,
                copyActionLabel = copyActionLabel,
                copiedMessage = copiedMessage,
                copyFailedMessage = copyFailedMessage
            )
            return try {
                context.startActivity(chooser)
                true
            } catch (_: ActivityNotFoundException) {
                false
            } catch (_: SecurityException) {
                false
            }
        }
    }
}
