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

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.net.Uri
import android.os.ParcelFileDescriptor
import androidx.core.content.FileProvider
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.util.Locale

class FileClipboardExporter(context: Context) {

    private val appContext: Context = context.applicationContext ?: context
    private val authority: String = "${appContext.packageName}$AUTHORITY_SUFFIX"
    private val exportDir: File get() = File(appContext.cacheDir, EXPORT_DIR_NAME)

    fun copyContentUri(uri: Uri, displayName: String): Boolean {
        if (uri.scheme != "content") return false
        val clip = ClipData.newUri(appContext.contentResolver, sanitizeFileName(displayName), uri)
        return setClip(clip)
    }

    fun copyFileUri(uri: Uri, displayName: String): Boolean =
        copyFromStream(displayName) { appContext.contentResolver.openInputStream(uri) }

    fun copyFromStream(displayName: String, open: () -> InputStream?): Boolean {
        val target = prepareTarget(displayName) ?: return false
        return try {
            val input = open() ?: return false
            input.use { src -> FileOutputStream(target).use { dst -> copyBounded(src, dst) } }
            publish(target)
        } catch (_: IOException) {
            target.delete()
            false
        } catch (_: SecurityException) {
            target.delete()
            false
        }
    }

    fun copyFromDescriptor(displayName: String, source: ParcelFileDescriptor): Boolean {
        val target = prepareTarget(displayName) ?: return false
        return try {
            ParcelFileDescriptor.dup(source.fileDescriptor).use { dup ->
                ParcelFileDescriptor.AutoCloseInputStream(dup).use { input ->
                    FileOutputStream(target).use { dst -> copyPositional(input.channel, dst) }
                }
            }
            publish(target)
        } catch (_: IOException) {
            target.delete()
            false
        }
    }

    fun copyLargeText(baseName: String, text: String): Boolean {
        val name = sanitizeFileName(baseName).substringBeforeLast('.', sanitizeFileName(baseName)) + ".txt"
        val target = prepareTarget(name) ?: return false
        return try {
            target.writeText(text, Charsets.UTF_8)
            publish(target)
        } catch (_: IOException) {
            target.delete()
            false
        }
    }

    private fun publish(file: File): Boolean {
        val uri = FileProvider.getUriForFile(appContext, authority, file)
        val clip = ClipData.newUri(appContext.contentResolver, file.name, uri)
        return setClip(clip)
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

    private fun prepareTarget(displayName: String): File? {
        val dir = exportDir
        if (dir.exists()) dir.listFiles()?.forEach { it.delete() }
        if (!dir.exists() && !dir.mkdirs()) return null
        val target = File(dir, sanitizeFileName(displayName))
        return if (target.canonicalPath.startsWith(dir.canonicalPath + File.separator)) target else null
    }

    private fun copyBounded(src: InputStream, dst: FileOutputStream) {
        val buffer = ByteArray(BUFFER_SIZE)
        var total = 0L
        while (true) {
            val read = src.read(buffer)
            if (read < 0) break
            total += read
            if (total > MAX_EXPORT_BYTES) throw IOException("File too large for clipboard export")
            dst.write(buffer, 0, read)
        }
    }

    private fun copyPositional(channel: FileChannel, dst: FileOutputStream) {
        val size = channel.size()
        if (size > MAX_EXPORT_BYTES) throw IOException("File too large for clipboard export")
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
        private const val BUFFER_SIZE = 64 * 1024
        private const val MAX_EXPORT_BYTES = 2L * 1024L * 1024L * 1024L
        private val UNSAFE_CHARS = Regex("[\\\\/:*?\"<>|\\u0000-\\u001f]")

        fun sanitizeFileName(raw: String): String {
            val base = raw.substringAfterLast('/').substringAfterLast('\\').replace(UNSAFE_CHARS, "_").trim().trim('.')
            val safe = base.ifEmpty { "file" }
            return if (safe.length <= 120) safe else {
                val ext = safe.substringAfterLast('.', "").take(12)
                val stem = safe.take(120 - ext.length - 1)
                if (ext.isEmpty()) stem else "$stem.${ext.lowercase(Locale.ROOT)}"
            }
        }
    }
}
