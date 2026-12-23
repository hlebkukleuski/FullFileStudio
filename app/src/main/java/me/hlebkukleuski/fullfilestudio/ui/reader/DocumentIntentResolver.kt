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

import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.ParcelFileDescriptor
import android.provider.DocumentsContract
import android.provider.OpenableColumns
import android.system.Os
import android.system.OsConstants
import android.webkit.MimeTypeMap
import java.io.File
import java.nio.file.Files
import java.nio.file.Paths
import java.nio.file.attribute.BasicFileAttributes
import java.util.Locale
import me.hlebkukleuski.fullfilestudio.core.engine.DetectedFormat
import me.hlebkukleuski.fullfilestudio.core.security.StreamingCacheUtils

/**
 * Resolves incoming Android [Intent] and SAF [Uri] targets into seekable read-only file descriptors,
 * enforcing TOCTOU-free descriptor validation (`/proc/self/fd` + `fstat`) against internal app storage,
 * device-protected storage, special device nodes, and private FileProvider authorities.
 */
class DocumentIntentResolver(private val appContext: Context) {

    @SuppressLint("SdCardPath")
    private fun isForbiddenInternalPath(path: String): Boolean {
        val normalized = try { File(path).canonicalPath } catch (_: Throwable) { path }
        val credentialDataDir = try {
            File(appContext.applicationInfo.dataDir).canonicalPath
        } catch (_: Throwable) {
            appContext.applicationInfo.dataDir
        }
        val deviceProtectedDataDir = try {
            appContext.createDeviceProtectedStorageContext().dataDir?.canonicalPath ?: ""
        } catch (_: Throwable) {
            ""
        }
        if (normalized == credentialDataDir || normalized.startsWith("$credentialDataDir/")) return true
        if (deviceProtectedDataDir.isNotEmpty() &&
            (normalized == deviceProtectedDataDir || normalized.startsWith("$deviceProtectedDataDir/"))
        ) {
            return true
        }
        return normalized.startsWith("/data/data/") ||
            normalized.startsWith("/data/user/") ||
            normalized.startsWith("/data/user_de/") ||
            normalized == "/proc" ||
            normalized.startsWith("/proc/")
    }

    fun validateUriSecurity(uri: Uri) {
        if (uri.scheme.equals("content", ignoreCase = true)) {
            val rawAuthority = uri.authority.orEmpty().trim()
            val normalizedAuthority = rawAuthority.substringAfterLast('@').lowercase(Locale.ROOT)
            val pkg = appContext.packageName.lowercase(Locale.ROOT)
            if (normalizedAuthority == pkg ||
                normalizedAuthority == "$pkg.fileprovider" ||
                normalizedAuthority == "$pkg.clipboard" ||
                normalizedAuthority.startsWith("$pkg.")
            ) {
                throw SecurityException("Access to internal application ContentProvider URI is not permitted.")
            }
        }

        if (uri.scheme.equals("file", ignoreCase = true) && !uri.path.isNullOrEmpty()) {
            if (isForbiddenInternalPath(uri.path!!)) {
                throw SecurityException("Access to internal application storage via file:// URI is not permitted.")
            }
        }
    }

    fun validateOpenedDescriptorSecurity(pfd: ParcelFileDescriptor, rejectPipes: Boolean = false) {
        try {
            val st = Os.fstat(pfd.fileDescriptor)
            if (OsConstants.S_ISCHR(st.st_mode) ||
                OsConstants.S_ISBLK(st.st_mode) ||
                OsConstants.S_ISSOCK(st.st_mode) ||
                OsConstants.S_ISDIR(st.st_mode) ||
                (rejectPipes && OsConstants.S_ISFIFO(st.st_mode))
            ) {
                throw SecurityException("Special device, FIFO pipe, directory, or socket descriptors are not permitted.")
            }
        } catch (sec: SecurityException) {
            throw sec
        } catch (_: UnsupportedOperationException) {
            // Host JVM unit-test shadow where fstat is not implemented
        } catch (e: Throwable) {
            throw SecurityException("Unable to verify opened file descriptor attributes.", e)
        }

        val procFdDirExists = try { File("/proc/self/fd").isDirectory } catch (_: Throwable) { false }
        val resolvedFdTarget = try {
            val rawFd = pfd.fd
            if (rawFd >= 0) Os.readlink("/proc/self/fd/$rawFd") else null
        } catch (e: Throwable) {
            if (procFdDirExists) {
                throw SecurityException("Unable to verify opened descriptor target path.", e)
            }
            null
        }
        if (!resolvedFdTarget.isNullOrEmpty() && resolvedFdTarget.startsWith("/")) {
            val cleanTarget = resolvedFdTarget.removeSuffix(" (deleted)")
            if (isForbiddenInternalPath(cleanTarget)) {
                throw SecurityException("Opened descriptor points to protected internal application storage.")
            }
        }
    }

    /**
     * Opens a `file://` path using `O_RDONLY | O_NONBLOCK | O_CLOEXEC` so an attacker-supplied
     * named pipe (`mkfifo`) cannot hang the calling thread inside a blocking `open()` syscall,
     * validates `fstat` (`S_ISREG`) and `/proc/self/fd` symlink target on the opened descriptor,
     * clears `O_NONBLOCK` via `fcntl(F_SETFL)` on that same open file description, and duplicates
     * it into a [ParcelFileDescriptor] without reopening by path.
     */
    private fun openRegularFileNonBlocking(path: String): ParcelFileDescriptor {
        val attrs = try {
            Files.readAttributes(Paths.get(path), BasicFileAttributes::class.java)
        } catch (_: Throwable) {
            null
        }
        if (attrs != null && !attrs.isRegularFile) {
            throw SecurityException("Only regular files may be opened via file:// URIs.")
        }

        val rawFd = Os.open(
            path,
            OsConstants.O_RDONLY or OsConstants.O_NONBLOCK or OsConstants.O_CLOEXEC,
            0
        )
        val pfd = try {
            val st = Os.fstat(rawFd)
            if ((st.st_mode and OsConstants.S_IFMT) != 0 && !OsConstants.S_ISREG(st.st_mode)) {
                throw SecurityException("Only regular files may be opened via file:// URIs.")
            }
            try {
                val flags = Os.fcntlInt(rawFd, OsConstants.F_GETFL, 0)
                if ((flags and OsConstants.O_NONBLOCK) != 0) {
                    Os.fcntlInt(rawFd, OsConstants.F_SETFL, flags and OsConstants.O_NONBLOCK.inv())
                }
            } catch (errno: android.system.ErrnoException) {
                throw errno
            } catch (_: UnsupportedOperationException) {
                /* Host JVM unit-test shadow where fcntlInt is not emulated */
            }
            ParcelFileDescriptor.dup(rawFd)
        } finally {
            try { Os.close(rawFd) } catch (_: Throwable) {}
        }
        try {
            validateOpenedDescriptorSecurity(pfd, rejectPipes = true)
            return pfd
        } catch (t: Throwable) {
            try { pfd.close() } catch (_: Throwable) {}
            throw t
        }
    }

    fun openSeekableDescriptor(
        uri: Uri,
        virtualDupProvider: () -> ParcelFileDescriptor?,
        bufferingErrorPrefix: String,
        onBufferingProgress: (Float) -> Unit
    ): ParcelFileDescriptor? {
        if (uri.scheme == "virtual") {
            return virtualDupProvider()
        }

        validateUriSecurity(uri)

        var pfd: ParcelFileDescriptor? = null
        var effectiveUri: Uri = uri
        var lastError: Exception? = null
        var openedFromFileScheme = false
        val resolver = appContext.contentResolver

        if (uri.scheme.equals("file", ignoreCase = true) && !uri.path.isNullOrEmpty()) {
            val directFile = File(uri.path!!)
            if (directFile.exists() && directFile.canRead()) {
                try {
                    pfd = openRegularFileNonBlocking(directFile.path)
                    openedFromFileScheme = true
                } catch (sec: SecurityException) {
                    throw sec
                } catch (e: Exception) {
                    lastError = e
                }
            }
        }

        if (pfd == null && !uri.scheme.equals("file", ignoreCase = true)) {
            try {
                pfd = resolver.openFileDescriptor(uri, "r")
                effectiveUri = uri
                lastError = null
            } catch (e: Exception) {
                if (lastError == null) lastError = e
            }
        }

        if (pfd == null && !uri.scheme.equals("file", ignoreCase = true)) {
            try {
                pfd = resolver.openAssetFileDescriptor(effectiveUri, "r")?.parcelFileDescriptor
                if (pfd != null) lastError = null
            } catch (e: Exception) {
                if (lastError == null) lastError = e
            }
        }

        if (pfd != null) {
            try {
                validateOpenedDescriptorSecurity(pfd, rejectPipes = openedFromFileScheme)
            } catch (sec: SecurityException) {
                try { pfd.close() } catch (_: Exception) {}
                throw sec
            }
            try {
                return StreamingCacheUtils.ensureSeekableParcelFileDescriptor(
                    contentResolver = resolver,
                    uri = effectiveUri,
                    originalPfd = pfd,
                    cacheDir = appContext.cacheDir,
                    onProgress = onBufferingProgress
                )
            } catch (e: Exception) {
                try { pfd.close() } catch (_: Exception) {}
                throw IllegalStateException("$bufferingErrorPrefix: ${e.localizedMessage ?: ""}", e)
            }
        }

        if (lastError != null) {
            throw lastError
        }

        return null
    }

    fun extractDisplayName(uri: Uri): String {
        if (uri.scheme == "virtual") {
            return Uri.decode(uri.toString().removePrefix("virtual://")).substringAfterLast('/')
        }
        val resolver = appContext.contentResolver
        try {
            resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { cursor ->
                if (cursor.moveToFirst()) {
                    val name = cursor.getString(0)?.trim().orEmpty()
                    if (name.isNotEmpty()) return name
                }
            }
        } catch (_: Exception) {}
        return (uri.lastPathSegment ?: uri.path ?: "").substringAfterLast('/').trim()
    }

    /**
     * Auto-resolves a companion resource from previously persisted SAF trees ONLY when the opened
     * [sourceUri] itself resides inside that exact SAF tree (same provider authority and matching
     * document location), preventing an untrusted file opened from another folder or app from
     * pulling unrelated private files out of previously granted SAF directories.
     */
    fun findPersistedTreeCompanionPfd(
        sourceUri: Uri,
        baseFileName: String,
        missingResourceName: String
    ): ParcelFileDescriptor? {
        if (!sourceUri.scheme.equals("content", ignoreCase = true)) return null
        val sourceAuthority = sourceUri.authority?.substringAfterLast('@') ?: return null
        val sourceDocId = try {
            if (DocumentsContract.isDocumentUri(appContext, sourceUri)) {
                DocumentsContract.getDocumentId(sourceUri)
            } else {
                null
            }
        } catch (_: Throwable) {
            null
        } ?: return null
        if (baseFileName.isBlank()) return null

        val perms = try {
            appContext.contentResolver.persistedUriPermissions.filter { it.isReadPermission }
        } catch (_: Throwable) {
            emptyList()
        }
        for (perm in perms) {
            val treeUri = perm.uri
            if (!DocumentsContract.isTreeUri(treeUri)) continue
            if (!treeUri.authority?.substringAfterLast('@').equals(sourceAuthority, ignoreCase = true)) continue
            val rootDocId = try { DocumentsContract.getTreeDocumentId(treeUri) } catch (_: Throwable) { null } ?: continue
            // Ensure sourceDocId belongs to this persisted tree before searching companions inside it
            val belongsToTree = sourceDocId == rootDocId ||
                sourceDocId.startsWith("$rootDocId/") ||
                (rootDocId.endsWith(":") && sourceDocId.startsWith(rootDocId))
            if (!belongsToTree) continue
            val parentDirDocId = sourceDocId.substringBeforeLast('/', rootDocId).ifEmpty { rootDocId }
            val found = resolveTreeCompanionInParent(treeUri, parentDirDocId, baseFileName, missingResourceName)
            if (found != null) return found
        }
        return null
    }

    private fun resolveTreeCompanionInParent(
        treeUri: Uri,
        parentDocId: String,
        baseFileName: String,
        missingResourceName: String
    ): ParcelFileDescriptor? {
        val normalizedMissing = missingResourceName.trim().replace('\\', '/')
        if (normalizedMissing.split('/').any { it == ".." }) return null
        val targetNames = buildCompanionCandidateNames(baseFileName, normalizedMissing)
        if (targetNames.isEmpty()) return null
        val relativeSegments = normalizedMissing.trimStart('/').split('/').filter { it.isNotEmpty() && it != "." }
        val matchDocId = findDocumentIdInTree(
            treeUri = treeUri,
            parentDocId = parentDocId,
            relativeSegments = relativeSegments,
            candidateExactNames = targetNames,
            maxDepth = relativeSegments.size.coerceIn(0, 2)
        ) ?: return null
        val docUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, matchDocId)
        return try {
            openSeekableDescriptor(
                uri = docUri,
                virtualDupProvider = { null },
                bufferingErrorPrefix = "",
                onBufferingProgress = {}
            )
        } catch (_: Throwable) {
            null
        }
    }

    fun resolveTreeCompanionPfd(
        treeUri: Uri,
        baseFileName: String,
        missingResourceName: String
    ): ParcelFileDescriptor? {
        if (!DocumentsContract.isTreeUri(treeUri)) return null
        val normalizedMissing = missingResourceName.trim().replace('\\', '/')
        if (normalizedMissing.split('/').any { it == ".." }) return null
        val targetNames = buildCompanionCandidateNames(baseFileName, normalizedMissing)
        if (targetNames.isEmpty()) return null
        val rootDocId = try {
            DocumentsContract.getTreeDocumentId(treeUri)
        } catch (_: Throwable) {
            return null
        } ?: return null

        val matchDocId = findDocumentIdInTree(
            treeUri = treeUri,
            parentDocId = rootDocId,
            relativeSegments = normalizedMissing.trimStart('/').split('/').filter { it.isNotEmpty() && it != "." },
            candidateExactNames = targetNames,
            maxDepth = 3
        ) ?: return null

        val docUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, matchDocId)
        return try {
            openSeekableDescriptor(
                uri = docUri,
                virtualDupProvider = { null },
                bufferingErrorPrefix = "",
                onBufferingProgress = {}
            )
        } catch (_: Throwable) {
            null
        }
    }

    private fun buildCompanionCandidateNames(baseFileName: String, missingResourceName: String): List<String> {
        val cleanMissing = missingResourceName.trim().replace('\\', '/')
        return if (cleanMissing == "-wal" || cleanMissing == "-shm") {
            if (baseFileName.isBlank()) emptyList() else listOf("$baseFileName$cleanMissing")
        } else {
            val baseOnly = cleanMissing.substringAfterLast('/')
            if (baseOnly.isBlank()) emptyList() else listOf(baseOnly)
        }
    }

    private fun findDocumentIdInTree(
        treeUri: Uri,
        parentDocId: String,
        relativeSegments: List<String>,
        candidateExactNames: List<String>,
        maxDepth: Int
    ): String? {
        if (maxDepth < 0) return null
        val resolver = appContext.contentResolver
        val childrenUri = DocumentsContract.buildChildDocumentsUriUsingTree(treeUri, parentDocId)
        val projection = arrayOf(
            DocumentsContract.Document.COLUMN_DOCUMENT_ID,
            DocumentsContract.Document.COLUMN_DISPLAY_NAME,
            DocumentsContract.Document.COLUMN_MIME_TYPE
        )
        val subDirs = ArrayList<Pair<String, String>>()
        try {
            resolver.query(childrenUri, projection, null, null, null)?.use { cursor ->
                val idIdx = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_DOCUMENT_ID)
                val nameIdx = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_DISPLAY_NAME)
                val mimeIdx = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_MIME_TYPE)
                if (idIdx < 0 || nameIdx < 0) return null
                while (cursor.moveToNext()) {
                    val docId = cursor.getString(idIdx) ?: continue
                    val dispName = cursor.getString(nameIdx) ?: continue
                    val mime = if (mimeIdx >= 0) cursor.getString(mimeIdx) else null
                    val isDir = mime == DocumentsContract.Document.MIME_TYPE_DIR
                    if (!isDir && candidateExactNames.any { it.equals(dispName, ignoreCase = true) }) {
                        return docId
                    }
                    if (isDir) {
                        subDirs.add(docId to dispName)
                    }
                }
            }
        } catch (_: Throwable) {
            return null
        }

        if (maxDepth == 0 || subDirs.isEmpty()) return null
        val expectedDir = if (relativeSegments.size > 1) relativeSegments.first() else null
        val orderedDirs = if (expectedDir != null) {
            subDirs.sortedByDescending { it.second.equals(expectedDir, ignoreCase = true) }
        } else {
            subDirs
        }
        val nextSegments = if (relativeSegments.size > 1) relativeSegments.drop(1) else relativeSegments
        for ((subId, _) in orderedDirs.take(16)) {
            val found = findDocumentIdInTree(treeUri, subId, nextSegments, candidateExactNames, maxDepth - 1)
            if (found != null) return found
        }
        return null
    }

    fun extractExtension(uri: Uri): String {
        if (uri.scheme == "virtual") {
            val vPath = Uri.decode(uri.toString().removePrefix("virtual://"))
            val fileName = vPath.substringAfterLast('/')
            val vExt = extractExtensionFromFileName(fileName)
            if (vExt.isNotEmpty()) return vExt
        }
        val resolver = appContext.contentResolver
        var displayName = ""
        try {
            resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { cursor ->
                if (cursor.moveToFirst()) displayName = cursor.getString(0) ?: ""
            }
        } catch (_: Exception) {}
        val dispExt = extractExtensionFromFileName(displayName)
        if (dispExt.isNotEmpty()) return dispExt

        val path = uri.lastPathSegment ?: uri.path ?: ""
        val lastName = path.substringAfterLast('/')
        val pathExt = extractExtensionFromFileName(lastName)
        if (pathExt.isNotEmpty()) return pathExt

        return try {
            extensionFromMimeType(resolver.getType(uri))
        } catch (_: Throwable) {
            ""
        }
    }

    fun extractExtensionFromFileName(fileName: String): String {
        val lower = fileName.lowercase(Locale.ROOT).trim()
        if (!lower.contains(".")) return ""
        return when {
            lower.endsWith(".fb2.zip") || lower.endsWith(".fbz") -> "fb2"
            lower.endsWith(".svg.gz") -> "svgz"
            lower.endsWith(".tar.gz") -> "tgz"
            lower.endsWith(".tar.bz2") -> "bz2"
            lower.endsWith(".tar.xz") -> "xz"
            else -> {
                val ext = lower.substringAfterLast(".", "").trim()
                if (ext.isNotEmpty() && ext.length <= 12 && ext.all { it.isLetterOrDigit() }) ext else ""
            }
        }
    }

    fun extensionFromMimeType(mimeType: String?): String {
        val cleanMime = mimeType?.lowercase(Locale.ROOT)?.substringBefore(';')?.trim() ?: return ""
        if (cleanMime.isEmpty() || cleanMime == "*/*" || cleanMime == "application/octet-stream") return ""
        return when (cleanMime) {
            "application/pdf" -> "pdf"
            "application/vnd.openxmlformats-officedocument.wordprocessingml.document" -> "docx"
            "application/vnd.ms-word.document.macroenabled.12" -> "docm"
            "application/vnd.openxmlformats-officedocument.wordprocessingml.template" -> "dotx"
            "application/vnd.ms-word.template.macroenabled.12" -> "dotm"
            "application/msword" -> "doc"
            "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet" -> "xlsx"
            "application/vnd.ms-excel.sheet.macroenabled.12" -> "xlsm"
            "application/vnd.ms-excel.sheet.binary.macroenabled.12" -> "xlsb"
            "application/vnd.openxmlformats-officedocument.spreadsheetml.template" -> "xltx"
            "application/vnd.ms-excel.template.macroenabled.12" -> "xltm"
            "application/vnd.ms-excel" -> "xls"
            "application/vnd.openxmlformats-officedocument.presentationml.presentation" -> "pptx"
            "application/vnd.ms-powerpoint.presentation.macroenabled.12" -> "pptm"
            "application/vnd.openxmlformats-officedocument.presentationml.slideshow" -> "ppsx"
            "application/vnd.ms-powerpoint.slideshow.macroenabled.12" -> "ppsm"
            "application/vnd.openxmlformats-officedocument.presentationml.template" -> "potx"
            "application/vnd.ms-powerpoint.template.macroenabled.12" -> "potm"
            "application/vnd.ms-powerpoint" -> "ppt"
            "application/vnd.oasis.opendocument.text", "application/vnd.oasis.opendocument.text-template" -> "odt"
            "application/vnd.oasis.opendocument.spreadsheet", "application/vnd.oasis.opendocument.spreadsheet-template" -> "ods"
            "application/vnd.oasis.opendocument.presentation", "application/vnd.oasis.opendocument.presentation-template" -> "odp"
            "application/rtf", "text/rtf" -> "rtf"
            "application/onenote", "application/msonenote" -> "one"
            "application/epub+zip" -> "epub"
            "application/x-fictionbook+xml", "application/x-fb2", "application/x-zip-compressed-fb2" -> "fb2"
            "image/vnd.djvu", "image/x-djvu" -> "djvu"
            "font/ttf", "application/x-font-ttf", "application/font-sfnt" -> "ttf"
            "font/otf", "application/x-font-otf", "application/vnd.ms-opentype" -> "otf"
            "font/collection" -> "ttc"
            "font/woff", "application/font-woff" -> "woff"
            "font/woff2" -> "woff2"
            "image/svg+xml" -> "svg"
            "image/svg+xml-compressed" -> "svgz"
            "model/stl", "application/sla", "application/vnd.ms-pki.stl" -> "stl"
            "model/obj", "application/x-tgif" -> "obj"
            "model/gltf+json" -> "gltf"
            "model/gltf-binary" -> "glb"
            "model/vnd.usdz+zip", "model/vnd.pixar.usd" -> "usdz"
            "model/3mf", "application/vnd.ms-package.3dmanufacturing-3dmodel+xml" -> "3mf"
            "model/vnd.collada+xml" -> "dae"
            "application/step", "model/step" -> "step"
            "model/iges", "application/iges" -> "iges"
            "model/ply", "application/x-ply" -> "ply"
            "application/x-blender" -> "blend"
            "image/vnd.dxf", "application/dxf" -> "dxf"
            "image/vnd.dwg", "application/acad", "application/x-acad" -> "dwg"
            "application/vnd.sqlite3", "application/x-sqlite3" -> "sqlite"
            "application/x-msaccess", "application/msaccess" -> "mdb"
            "application/x-dbf", "application/dbf" -> "dbf"
            "application/vnd.apache.parquet", "application/x-parquet" -> "parquet"
            "application/x-7z-compressed" -> "7z"
            "application/vnd.rar", "application/x-rar-compressed" -> "rar"
            "application/x-tar" -> "tar"
            "application/gzip", "application/x-gzip" -> "gz"
            "application/x-bzip2" -> "bz2"
            "application/x-xz" -> "xz"
            "application/x-iso9660-image" -> "iso"
            "application/vnd.android.package-archive" -> "apk"
            "application/zip" -> "zip"
            "text/csv", "text/comma-separated-values" -> "csv"
            "text/tab-separated-values" -> "tsv"
            "text/plain" -> "txt"
            "application/json" -> "json"
            "application/x-ndjson", "application/jsonl" -> "jsonl"
            "text/xml", "application/xml" -> "xml"
            "text/markdown" -> "md"
            "image/tiff" -> "tiff"
            "image/heic", "image/heic-sequence" -> "heic"
            "image/heif", "image/heif-sequence" -> "heif"
            "image/avif", "image/avif-sequence" -> "avif"
            "image/x-icon", "image/vnd.microsoft.icon" -> "ico"
            else -> MimeTypeMap.getSingleton().getExtensionFromMimeType(cleanMime)?.lowercase(Locale.ROOT)?.trim() ?: ""
        }
    }

    fun resolveEffectiveExtension(format: DetectedFormat, rawExt: String): String =
        resolveEffectiveExtensionForFormat(format, rawExt)

    companion object {
        val ARCHIVE_SIZE_SUFFIX_REGEX = Regex(""" \(\d+ B\)$| \(unknown size\)$""", RegexOption.IGNORE_CASE)

        fun resolveEffectiveExtensionForFormat(format: DetectedFormat, rawExt: String): String {
            val cleanExt = rawExt.lowercase(Locale.ROOT).trim()
            return when (format) {
                DetectedFormat.PDF -> "pdf"
                DetectedFormat.DJVU -> "djvu"
                DetectedFormat.FONT -> if (cleanExt in setOf("ttf", "otf", "ttc", "woff", "woff2", "dfont")) cleanExt else "ttf"
                DetectedFormat.DOCX -> "docx"
                DetectedFormat.DOC -> "doc"
                DetectedFormat.XLSX -> if (cleanExt == "xlsb") "xlsb" else "xlsx"
                DetectedFormat.XLS -> "xls"
                DetectedFormat.PPTX -> "pptx"
                DetectedFormat.PPT -> "ppt"
                DetectedFormat.ODT -> "odt"
                DetectedFormat.ODS -> "ods"
                DetectedFormat.ODP -> "odp"
                DetectedFormat.RTF -> "rtf"
                DetectedFormat.EPUB -> "epub"
                DetectedFormat.FB2 -> "fb2"
                DetectedFormat.SVG -> "svg"
                DetectedFormat.SVGZ -> "svgz"
                DetectedFormat.GLTF -> "gltf"
                DetectedFormat.GLB -> "glb"
                DetectedFormat.BLEND -> "blend"
                DetectedFormat.USDZ -> if (cleanExt in setOf("usd", "usda", "usdc")) cleanExt else "usdz"
                DetectedFormat.STL -> if (cleanExt in setOf(
                        "ply", "off", "3ds", "gltf", "glb", "blend", "usdz", "usd", "usda", "usdc",
                        "fbx", "3mf", "dae", "zae", "step", "stp", "iges", "igs"
                    )
                ) cleanExt else "stl"
                DetectedFormat.OBJ -> "obj"
                DetectedFormat.DXF -> "dxf"
                DetectedFormat.DWG -> "dwg"
                DetectedFormat.SQLITE -> "sqlite"
                DetectedFormat.ACCDB -> "accdb"
                DetectedFormat.MDB -> "mdb"
                DetectedFormat.DBF -> "dbf"
                DetectedFormat.PARQUET -> if (cleanExt in setOf("duckdb", "realm", "bson", "jsonl", "ndjson")) cleanExt else "parquet"
                DetectedFormat.MHTML -> if (cleanExt == "mht") "mht" else "mhtml"
                DetectedFormat.ONE -> "one"
                DetectedFormat.AZW3 -> "azw3"
                DetectedFormat.MOBI -> "mobi"
                DetectedFormat.KFX -> "kfx"
                DetectedFormat.MAX -> "max"
                DetectedFormat.RVT -> "rvt"
                DetectedFormat.INDD -> "indd"
                DetectedFormat.PNG -> "png"
                DetectedFormat.JPEG -> if (cleanExt in setOf("jpg", "jpeg", "jpe", "jfif")) cleanExt else "jpg"
                DetectedFormat.WEBP -> "webp"
                DetectedFormat.GIF -> "gif"
                DetectedFormat.BMP -> if (cleanExt in setOf("ico", "cur", "wbmp")) cleanExt else "bmp"
                DetectedFormat.TIFF -> if (cleanExt in setOf("tif", "tiff", "dng", "cr2", "nef", "arw")) cleanExt else "tiff"
                DetectedFormat.HEIC -> if (cleanExt in setOf("heic", "heif", "hif")) cleanExt else "heic"
                DetectedFormat.AVIF -> if (cleanExt in setOf("avif", "avifs")) cleanExt else "avif"
                DetectedFormat.ISO -> "iso"
                DetectedFormat.ZIP -> when (cleanExt) {
                    "docm", "dotx", "dotm" -> "docx"
                    "xlsm", "xltx", "xltm" -> "xlsx"
                    "xlsb" -> "xlsb"
                    "pptm", "ppsx", "ppsm", "potx", "potm" -> "pptx"
                    "ott" -> "odt"
                    "ots" -> "ods"
                    "otp" -> "odp"
                    "fbz" -> "fb2"
                    "usdz" -> "usdz"
                    "3mf" -> "3mf"
                    "zae" -> "zae"
                    "apk", "jar", "docx", "xlsx", "pptx", "odt", "ods", "odp", "epub", "fb2" -> cleanExt
                    else -> "zip"
                }
                DetectedFormat.SEVEN_ZIP -> "7z"
                DetectedFormat.RAR_V4, DetectedFormat.RAR_V5 -> "rar"
                DetectedFormat.TAR -> if (cleanExt == "tgz") "tgz" else "tar"
                DetectedFormat.GZ -> when (cleanExt) {
                    "tgz" -> "tgz"
                    "svgz" -> "svgz"
                    "blend" -> "blend"
                    else -> "gz"
                }
                DetectedFormat.BZ2 -> "bz2"
                DetectedFormat.XZ -> "xz"
                DetectedFormat.APK -> if (cleanExt == "jar") "jar" else "apk"
                DetectedFormat.PLAINTEXT -> cleanExt.ifEmpty { "txt" }
                else -> cleanExt
            }
        }

        fun extractIncomingIntentUri(intent: Intent?): Uri? {
            if (intent == null) return null
            val candidate = intent.data
                ?: intent.clipData?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.uri
                ?: if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    intent.getParcelableExtra(Intent.EXTRA_STREAM, Uri::class.java)
                } else {
                    @Suppress("DEPRECATION")
                    intent.getParcelableExtra(Intent.EXTRA_STREAM) as? Uri
                }
            if (candidate == null) return null
            val scheme = candidate.scheme?.lowercase(Locale.ROOT) ?: return null
            // External Intents may ONLY open `content://` or `file://` documents — never internal `virtual://`
            return if (scheme == "content" || scheme == "file") candidate else null
        }

        fun clearConsumedIntentPayload(intent: Intent?) {
            if (intent == null) return
            intent.data = null
            intent.clipData = null
            intent.removeExtra(Intent.EXTRA_STREAM)
        }
    }
}
