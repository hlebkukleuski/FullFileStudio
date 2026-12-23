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

package me.hlebkukleuski.fullfilestudio.service

import android.app.Service
import android.content.ComponentCallbacks2
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.os.IBinder
import android.os.Parcel
import android.os.ParcelFileDescriptor
import android.os.SharedMemory
import android.system.OsConstants
import android.util.Log
import java.io.File
import java.io.FileDescriptor
import java.nio.ByteBuffer
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import me.hlebkukleuski.fullfilestudio.core.database.DatabaseInspectorEngineImpl
import me.hlebkukleuski.fullfilestudio.core.database.SqliteDatabaseSession
import me.hlebkukleuski.fullfilestudio.core.database.UniversalHexInspectorImpl
import me.hlebkukleuski.fullfilestudio.core.document.DocumentRendererEngineImpl
import me.hlebkukleuski.fullfilestudio.core.document.EpubDrmDetector
import me.hlebkukleuski.fullfilestudio.core.document.PdfPermissionParser
import me.hlebkukleuski.fullfilestudio.core.engine.AdaptiveRingBitmapPool
import me.hlebkukleuski.fullfilestudio.core.engine.DetectedFormat
import me.hlebkukleuski.fullfilestudio.core.engine.DocumentPageFlags
import me.hlebkukleuski.fullfilestudio.core.engine.DocumentSession
import me.hlebkukleuski.fullfilestudio.core.engine.DynamicEngineFactory
import me.hlebkukleuski.fullfilestudio.core.engine.FileSignatureDetector
import me.hlebkukleuski.fullfilestudio.core.engine.IIsolatedEngineService
import me.hlebkukleuski.fullfilestudio.core.engine.ISessionStateCallback
import me.hlebkukleuski.fullfilestudio.core.engine.LegalLicensePolicy
import me.hlebkukleuski.fullfilestudio.core.engine.SessionRenderOptions
import me.hlebkukleuski.fullfilestudio.core.engine.modules.ArchiveSession
import me.hlebkukleuski.fullfilestudio.core.media.IsolatedMediaWorker
import me.hlebkukleuski.fullfilestudio.core.security.MaliciousHeaderSanitizer
import me.hlebkukleuski.fullfilestudio.core.security.SecurityArena
import me.hlebkukleuski.fullfilestudio.core.security.ZeroCacheReadableSource
import me.hlebkukleuski.fullfilestudio.feature.archives.ArchiveEngineFactory
import me.hlebkukleuski.fullfilestudio.feature.cadvector.CadVectorEngineFactory
import me.hlebkukleuski.fullfilestudio.feature.office.OfficeEngineFactory

private class ErrorReportingDocumentSession(
    private val errorMessage: String
) : DocumentSession {
    override val pageCount: Int = 1
    override fun getLastError(): String = errorMessage
    override fun renderTile(pageIndex: Int, tileX: Int, tileY: Int, zoomPermille: Int, bitmap: Bitmap) {
        bitmap.eraseColor(Color.rgb(0x14, 0x15, 0x1C))
    }
    override fun close() {}
}

internal fun closeCallerSharedMemoryIfCrossProcess(
    sharedMemory: SharedMemory,
    callingPid: Int = android.os.Binder.getCallingPid(),
    myPid: Int = android.os.Process.myPid()
) {
    if (callingPid != myPid) {
        try { sharedMemory.close() } catch (_: Throwable) {}
    }
}

class IsolatedRenderService : Service() {

    private class SessionTileArena(
        val sharedMemory: SharedMemory,
        val rwBuffer: ByteBuffer,
        val slotStride: Int,
        var nextSlot: Int = 0
    ) {
        fun close(retire: (SharedMemory) -> Unit) {
            try { SharedMemory.unmap(rwBuffer) } catch (_: Throwable) {}
            retire(sharedMemory)
        }
    }

    private val sessionCounter = AtomicInteger(1)
    private val activeSessions = ConcurrentHashMap<Int, DocumentSession>()
    private val sessionRenderLocks = ConcurrentHashMap<Int, Any>()
    private val sessionOverviewArenas = ConcurrentHashMap<Int, SessionTileArena>()
    private val sessionRegionArenas = ConcurrentHashMap<Int, SessionTileArena>()
    private val sessionRenderOptions = ConcurrentHashMap<Int, SessionRenderOptions>()
    private val sessionResolvedExtensions = ConcurrentHashMap<Int, String>()
    private val stateCallbacks = ConcurrentHashMap<Int, ISessionStateCallback>()
    private val sessionTextSharedMemories = ConcurrentHashMap<Int, SharedMemory>()
    private val oneShotSharedMemories = ArrayDeque<SharedMemory>()
    private val retiredSharedMemoryLock = Any()
    private val retiredSharedMemories = ArrayDeque<SharedMemory>()
    private var inFlightShmReplyCount = 0
    private val inBinderOnTransact = ThreadLocal<Boolean>()
    private val replyHoldsShmRef = ThreadLocal<Boolean>()

    /**
     * Pins an outgoing [SharedMemory] until `Stub.onTransact()` finishes `writeToParcel(reply)`,
     * preventing concurrent `closeSession()` / `releasePageTextSharedMemory()` / eviction threads
     * from closing the kernel FD before Binder duplicates it into the reply Parcel.
     * MUST be called BEFORE publishing [sm] to any shared map so no concurrent reader can retire it first.
     */
    private fun pinSharedMemoryForBinderReply(sm: SharedMemory): SharedMemory {
        if (inBinderOnTransact.get() == true && replyHoldsShmRef.get() != true) {
            synchronized(retiredSharedMemoryLock) {
                inFlightShmReplyCount++
            }
            replyHoldsShmRef.set(true)
        }
        return sm
    }

    private fun retireSharedMemory(sm: SharedMemory) {
        val closeNow = synchronized(retiredSharedMemoryLock) {
            if (inFlightShmReplyCount == 0) {
                true
            } else {
                retiredSharedMemories.addLast(sm)
                false
            }
        }
        if (closeNow) {
            try { sm.close() } catch (_: Throwable) {}
        }
    }

    private fun releaseBinderShmReplyRef() {
        val toClose: List<SharedMemory> = synchronized(retiredSharedMemoryLock) {
            inFlightShmReplyCount = (inFlightShmReplyCount - 1).coerceAtLeast(0)
            if (inFlightShmReplyCount == 0 && retiredSharedMemories.isNotEmpty()) {
                val list = ArrayList<SharedMemory>(retiredSharedMemories.size)
                while (retiredSharedMemories.isNotEmpty()) {
                    list.add(retiredSharedMemories.removeFirst())
                }
                list
            } else {
                emptyList()
            }
        }
        for (sm in toClose) {
            try { sm.close() } catch (_: Throwable) {}
        }
    }
    private val cadVectorFactory: DynamicEngineFactory by lazy { CadVectorEngineFactory() }
    private val officeFactory: DynamicEngineFactory by lazy { OfficeEngineFactory() }
    private val archiveFactory: DynamicEngineFactory by lazy { ArchiveEngineFactory() }

    override fun onCreate() {
        super.onCreate()
        if (!android.os.Process.isIsolated()) {
            try {
                cacheDir?.absolutePath?.let { System.setProperty("fullfilestudio.cache.dir", it) }
            } catch (_: Throwable) {}
        }
        try { me.hlebkukleuski.fullfilestudio.core.document.OfficeFonts.install(assets) } catch (_: Throwable) {}
        if (android.os.Process.isIsolated()) {
            val seccompActive = SecurityArena.safeSetupSeccomp()
            android.util.Log.i("IsolatedRenderService", "seccomp deny-list active=$seccompActive")
        }
    }

    private fun normalizeFormatWithExtension(rawFormat: DetectedFormat, cleanExt: String): DetectedFormat {
        if (rawFormat == DetectedFormat.ZIP || rawFormat == DetectedFormat.OFFICE_XML || rawFormat == DetectedFormat.UNKNOWN) {
            when (cleanExt) {
                "docx", "docm", "dotx", "dotm" -> return DetectedFormat.DOCX
                "xlsx", "xlsm", "xlsb", "xltx", "xltm" -> return DetectedFormat.XLSX
                "pptx", "pptm", "ppsx", "ppsm", "potx", "potm" -> return DetectedFormat.PPTX
                "odt", "ott" -> return DetectedFormat.ODT
                "ods", "ots" -> return DetectedFormat.ODS
                "odp", "otp" -> return DetectedFormat.ODP
                "epub" -> return DetectedFormat.EPUB
                "fb2", "fbz" -> return DetectedFormat.FB2
                "usdz" -> return DetectedFormat.USDZ
                "3mf", "zae" -> return DetectedFormat.STL
            }
        }
        if (rawFormat == DetectedFormat.UNKNOWN || rawFormat == DetectedFormat.PLAINTEXT) {
            when (cleanExt) {
                "doc", "dot" -> return DetectedFormat.DOC
                "xls", "xlt" -> return DetectedFormat.XLS
                "ppt", "pps", "pot" -> return DetectedFormat.PPT
                "rtf" -> return DetectedFormat.RTF
                "one" -> return DetectedFormat.ONE
                "azw3", "azw" -> return DetectedFormat.AZW3
                "mobi", "prc" -> return DetectedFormat.MOBI
                "svg" -> return DetectedFormat.SVG
                "svgz" -> return DetectedFormat.SVGZ
                "stl", "ply", "off", "3ds", "fbx", "3mf", "dae", "zae", "step", "stp", "iges", "igs" -> return DetectedFormat.STL
                "obj" -> return DetectedFormat.OBJ
                "dxf" -> return DetectedFormat.DXF
                "dwg" -> return DetectedFormat.DWG
                "gltf" -> return DetectedFormat.GLTF
                "glb" -> return DetectedFormat.GLB
                "blend" -> return DetectedFormat.BLEND
                "usdz", "usd", "usda", "usdc" -> return DetectedFormat.USDZ
            }
        }
        return rawFormat
    }

    private fun writableCacheDirOrNull(): File? =
        if (android.os.Process.isIsolated()) null else try { cacheDir } catch (_: Throwable) { null }

    private fun routeSession(fd: FileDescriptor, ext: String, password: String? = null): Pair<DocumentSession, String> {
        val cleanExt = ext.lowercase(Locale.ROOT).trim()

        val headerSource = ZeroCacheReadableSource(fd)
        val headerBuffer = ByteBuffer.allocateDirect(4096)
        val fileSize = headerSource.size.let { if (it > 0L) it else -1L }

        try {
            headerSource.readAt(0L, headerBuffer)
        } catch (_: Exception) {}
        headerBuffer.flip()

        val rawDetectedFormat = FileSignatureDetector.resolveFormat(fd, headerBuffer, cleanExt, fileSize)
        val format = normalizeFormatWithExtension(rawDetectedFormat, cleanExt)
        val effectiveExt = me.hlebkukleuski.fullfilestudio.ui.reader.DocumentIntentResolver
            .resolveEffectiveExtensionForFormat(format, cleanExt)

        val legalVerdict = LegalLicensePolicy.evaluate(
            format = format,
            extension = effectiveExt.ifEmpty { cleanExt },
            isDrmEncrypted = (format == DetectedFormat.KINDLE_DRM || format == DetectedFormat.KFX)
        )
        if (!legalVerdict.isLegallyPermitted) {
            return ErrorReportingDocumentSession("DRM_PROTECTED: ${legalVerdict.explanation}") to effectiveExt
        }

        if (cleanExt == "hex") {
            if (format == DetectedFormat.ELF || format == DetectedFormat.DEX || format == DetectedFormat.APK ||
                MaliciousHeaderSanitizer.isExecutableBinaryHeader(headerBuffer)
            ) {
                return ErrorReportingDocumentSession(
                    "SECURITY_EXECUTABLE: Executable binary inspection is not permitted via .hex fallback."
                ) to "hex"
            }
            if (format == DetectedFormat.PDF) {
                if (PdfPermissionParser.isDrmProtected(headerSource)) {
                    return ErrorReportingDocumentSession(PdfPermissionParser.PDF_DRM_ERROR) to "hex"
                }
                if (PdfPermissionParser.isCopyRestricted(headerSource)) {
                    return ErrorReportingDocumentSession(
                        "DRM_PROTECTED: Copy-restricted PDF documents cannot be inspected in raw HEX mode."
                    ) to "hex"
                }
            }
            if (isZipDrmProtectedContainer(headerSource, headerBuffer)) {
                return ErrorReportingDocumentSession(EpubDrmDetector.EPUB_DRM_ERROR) to "hex"
            }
            return UniversalHexInspectorImpl().createSession(fd) to "hex"
        }

        if (cleanExt in setOf("bin", "elf", "dex", "so") &&
            format in setOf(
                DetectedFormat.UNKNOWN,
                DetectedFormat.PLAINTEXT,
                DetectedFormat.ELF,
                DetectedFormat.DEX
            )
        ) {
            return UniversalHexInspectorImpl().createSession(fd) to cleanExt
        }

        try {
            val securityReport = MaliciousHeaderSanitizer.inspectDescriptor(fd, headerBuffer, format)
            if (!securityReport.isSafe) {
                val threat = securityReport.threatDescription ?: "Suspicious or malformed container header blocked."
                val isExecutableBinary = format == DetectedFormat.ELF ||
                    format == DetectedFormat.DEX ||
                    format == DetectedFormat.APK ||
                    threat.contains("Executable", ignoreCase = true) ||
                    threat.contains("PE/Mach-O", ignoreCase = true)
                val prefix = if (isExecutableBinary) "SECURITY_EXECUTABLE" else "SECURITY_THREAT"
                return ErrorReportingDocumentSession("$prefix: $threat") to effectiveExt
            }

            if (format in setOf(
                    DetectedFormat.SQLITE,
                    DetectedFormat.ACCDB,
                    DetectedFormat.MDB,
                    DetectedFormat.DBF,
                    DetectedFormat.PARQUET
                ) || cleanExt in setOf(
                    "db", "db3", "s3db", "sl3", "sqlite", "sqlite3",
                    "accdb", "mdb", "dbf", "parquet", "duckdb", "realm", "bson", "jsonl", "ndjson"
                )
            ) {
                val dbSession = try {
                    DatabaseInspectorEngineImpl().createSessionWithCacheDir(fd, writableCacheDirOrNull(), effectiveExt.ifEmpty { cleanExt }, password)
                } catch (e: Throwable) {
                    ErrorReportingDocumentSession(
                        e.message ?: "Unable to read database schema or table records."
                    )
                }
                return dbSession to effectiveExt
            }

            val cadExtensions = setOf(
                "svg", "svgz", "stl", "obj", "dxf", "dwg", "ply", "off",
                "3ds", "gltf", "glb", "blend", "usdz", "usd", "usda", "usdc", "fbx",
                "3mf", "dae", "zae", "step", "stp", "iges", "igs"
            )
            if (format in setOf(
                    DetectedFormat.SVG, DetectedFormat.SVGZ,
                    DetectedFormat.STL, DetectedFormat.OBJ,
                    DetectedFormat.DXF, DetectedFormat.DWG,
                    DetectedFormat.GLTF, DetectedFormat.GLB,
                    DetectedFormat.BLEND, DetectedFormat.USDZ
                ) || cleanExt in cadExtensions
            ) {
                val resolvedCadExt = when (format) {
                    DetectedFormat.SVG -> "svg"
                    DetectedFormat.SVGZ -> "svgz"
                    DetectedFormat.GLTF -> "gltf"
                    DetectedFormat.GLB -> "glb"
                    DetectedFormat.BLEND -> "blend"
                    DetectedFormat.USDZ -> if (cleanExt in setOf("usd", "usda", "usdc")) cleanExt else "usdz"
                    DetectedFormat.STL -> if (cleanExt in cadExtensions) cleanExt else "stl"
                    DetectedFormat.OBJ -> "obj"
                    DetectedFormat.DXF -> "dxf"
                    DetectedFormat.DWG -> "dwg"
                    else -> cleanExt
                }
                return cadVectorFactory.createSessionWithPassword(fd, resolvedCadExt, password) to resolvedCadExt
            }

            val officeExtensions = setOf(
                "xlsx", "xlsm", "xlsb", "xltx", "xltm", "xls", "xlt",
                "pptx", "pptm", "ppsx", "ppsm", "potx", "potm", "ppt", "pps", "pot",
                "docx", "docm", "dotx", "dotm", "doc", "dot",
                "ods", "ots", "odt", "ott", "odp", "otp", "rtf", "one", "csv", "tsv",
                "epub", "fb2", "fbz", "azw3", "azw", "mobi", "prc"
            )
            if (format in setOf(
                    DetectedFormat.XLSX, DetectedFormat.XLS,
                    DetectedFormat.PPTX, DetectedFormat.PPT,
                    DetectedFormat.DOCX, DetectedFormat.DOC,
                    DetectedFormat.ODS, DetectedFormat.ODT,
                    DetectedFormat.RTF, DetectedFormat.ONE, DetectedFormat.OFFICE_XML,
                    DetectedFormat.ODP,
                    DetectedFormat.EPUB, DetectedFormat.FB2,
                    DetectedFormat.AZW3, DetectedFormat.MOBI
                ) || cleanExt in officeExtensions
            ) {
                val resolvedOfficeExt = when (format) {
                    DetectedFormat.XLSX -> if (cleanExt == "xlsb") "xlsb" else "xlsx"
                    DetectedFormat.XLS -> "xls"
                    DetectedFormat.PPTX -> "pptx"
                    DetectedFormat.PPT -> "ppt"
                    DetectedFormat.DOCX -> "docx"
                    DetectedFormat.DOC -> "doc"
                    DetectedFormat.ODS -> "ods"
                    DetectedFormat.ODT -> "odt"
                    DetectedFormat.ODP -> "odp"
                    DetectedFormat.RTF -> "rtf"
                    DetectedFormat.ONE -> "one"
                    DetectedFormat.EPUB -> "epub"
                    DetectedFormat.FB2 -> "fb2"
                    DetectedFormat.AZW3 -> "azw3"
                    DetectedFormat.MOBI -> "mobi"
                    else -> cleanExt
                }
                return officeFactory.createSessionWithPassword(fd, resolvedOfficeExt, password) to resolvedOfficeExt
            }

            val isOfficeOrEbookOr3dZipExtension = cleanExt in setOf(
                "docx", "docm", "dotx", "dotm",
                "xlsx", "xlsm", "xlsb", "xltx", "xltm",
                "pptx", "pptm", "ppsx", "ppsm", "potx", "potm",
                "odt", "ott", "ods", "ots", "odp", "otp", "epub", "fb2", "fbz",
                "usdz", "3mf", "zae"
            )
            if ((format in setOf(
                    DetectedFormat.ZIP, DetectedFormat.SEVEN_ZIP, DetectedFormat.RAR_V4, DetectedFormat.RAR_V5,
                    DetectedFormat.TAR, DetectedFormat.GZ, DetectedFormat.BZ2,
                    DetectedFormat.XZ, DetectedFormat.APK, DetectedFormat.ISO
                ) && !(format == DetectedFormat.ZIP && isOfficeOrEbookOr3dZipExtension)) ||
                cleanExt in setOf("7z", "rar", "tar", "zip", "gz", "bz2", "xz", "tgz", "apk", "jar", "iso")
            ) {
                val resolvedArcExt = when (format) {
                    DetectedFormat.SEVEN_ZIP -> "7z"
                    DetectedFormat.RAR_V4, DetectedFormat.RAR_V5 -> "rar"
                    DetectedFormat.TAR -> if (cleanExt == "tgz") "tgz" else "tar"
                    DetectedFormat.GZ -> if (cleanExt == "tgz") "tgz" else "gz"
                    DetectedFormat.BZ2 -> "bz2"
                    DetectedFormat.XZ -> "xz"
                    DetectedFormat.ISO -> "iso"
                    DetectedFormat.APK -> if (cleanExt == "jar") "jar" else "apk"
                    DetectedFormat.ZIP -> if (cleanExt in setOf("apk", "jar")) cleanExt else "zip"
                    else -> cleanExt
                }
                return archiveFactory.createSessionWithPassword(fd, resolvedArcExt, password) to resolvedArcExt
            }

            return DocumentRendererEngineImpl().createSessionForFormat(fd, format, effectiveExt.ifEmpty { cleanExt }, password) to effectiveExt
        } finally {
            MaliciousHeaderSanitizer.clearCachedZipEntries()
        }
    }

    private fun attachSessionListener(sessionId: Int, session: DocumentSession) {
        if (session is SqliteDatabaseSession) {
            val notifyCallback = Runnable {
                val cb = stateCallbacks[sessionId] ?: return@Runnable
                val ver = session.getStateVersion()
                try {
                    cb.onSessionStateChanged(sessionId, ver)
                } catch (_: Throwable) {
                    stateCallbacks.remove(sessionId)
                }
            }
            session.onMetaLoadedListener = notifyCallback
            notifyCallback.run()
        }
    }

    private val binder = object : IIsolatedEngineService.Stub() {
        override fun onTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean {
            val prevIn = inBinderOnTransact.get()
            val prevRef = replyHoldsShmRef.get()
            inBinderOnTransact.set(true)
            replyHoldsShmRef.set(false)
            return try {
                super.onTransact(code, data, reply, flags)
            } finally {
                val held = replyHoldsShmRef.get() == true
                if (prevIn == null) inBinderOnTransact.remove() else inBinderOnTransact.set(prevIn)
                if (prevRef == null) replyHoldsShmRef.remove() else replyHoldsShmRef.set(prevRef)
                if (held) {
                    releaseBinderShmReplyRef()
                }
            }
        }

        override fun openSession(pfd: ParcelFileDescriptor?, extension: String?): Int {
            return openSessionWithPassword(pfd, extension, null)
        }

        override fun openSessionWithPassword(pfd: ParcelFileDescriptor?, extension: String?, password: String?): Int {
            if (pfd == null) return -1
            return try {
                val fd = pfd.fileDescriptor ?: return -1
                val sessionId = sessionCounter.getAndIncrement()
                val rawExt = extension?.lowercase(Locale.ROOT)?.trim() ?: ""
                val (session, resolvedExt) = try {
                    routeSession(fd, rawExt, password)
                } catch (e: Throwable) {
                    Log.e(TAG, "routeSession fallback error", e)
                    ErrorReportingDocumentSession(e.localizedMessage ?: "File structure parse error.") to rawExt
                }
                sessionRenderLocks[sessionId] = Any()
                sessionResolvedExtensions[sessionId] = resolvedExt
                activeSessions[sessionId] = session
                attachSessionListener(sessionId, session)
                sessionId
            } catch (e: Throwable) {
                Log.e(TAG, "openSession error", e)
                -1
            } finally {
                try { pfd.close() } catch (_: Throwable) {}
            }
        }

        override fun registerSessionStateCallback(sessionId: Int, callback: ISessionStateCallback?) {
            val session = activeSessions[sessionId]
            if (callback != null && session != null) {
                stateCallbacks[sessionId] = callback
                attachSessionListener(sessionId, session)
                try {
                    callback.onSessionStateChanged(sessionId, session.getStateVersion())
                } catch (_: Throwable) {
                    stateCallbacks.remove(sessionId)
                }
            } else {
                stateCallbacks.remove(sessionId)
            }
        }

        override fun getStateVersion(sessionId: Int): Long {
            val session = activeSessions[sessionId] ?: return -1L
            return session.getStateVersion().coerceAtLeast(1L)
        }

        override fun getLastError(sessionId: Int): String? {
            return activeSessions[sessionId]?.getLastError()
        }

        override fun getMissingResources(sessionId: Int): Array<String> {
            return try { activeSessions[sessionId]?.getMissingResources()?.toTypedArray() } catch (_: Throwable) { null } ?: emptyArray()
        }

        override fun provideResource(sessionId: Int, name: String?, pfd: ParcelFileDescriptor?): Boolean {
            if (pfd == null) return false
            return try {
                pfd.use { descriptor ->
                    val session = activeSessions[sessionId] ?: return@use false
                    if (name.isNullOrBlank()) return@use false
                    session.provideResource(name, descriptor.fileDescriptor)
                }
            } catch (_: Throwable) {
                false
            }
        }

        override fun applyProvidedResources(sessionId: Int): Boolean {
            val renderLock = sessionRenderLocks[sessionId] ?: return false
            val session = activeSessions[sessionId] ?: return false
            val applied = synchronized(renderLock) {
                if (!activeSessions.containsKey(sessionId)) return@synchronized false
                try { session.applyProvidedResources() } catch (_: Throwable) { false }
            }
            if (applied) {
                val cb = stateCallbacks[sessionId]
                if (cb != null) {
                    try {
                        cb.onSessionStateChanged(sessionId, session.getStateVersion())
                    } catch (_: Throwable) {
                        stateCallbacks.remove(sessionId)
                    }
                }
            }
            return applied
        }

        override fun getPageCount(sessionId: Int): Int = activeSessions[sessionId]?.pageCount ?: 1
        override fun is3dSession(sessionId: Int): Boolean = activeSessions[sessionId]?.is3dContent ?: false

        private fun resolveEffectivePageMask(sessionId: Int, pageIndex: Int): Int {
            val opts = sessionRenderOptions[sessionId] ?: SessionRenderOptions()
            return if ((pageIndex and (DocumentPageFlags.LIGHT_THEME_PAGE_FLAG or DocumentPageFlags.ILLUSTRATION_ONLY_PAGE_FLAG)) != 0) {
                pageIndex
            } else {
                DocumentPageFlags.encodeLegacyPageMask(pageIndex, opts)
            }
        }

        override fun getMeshSceneEncodedSize(sessionId: Int): Int {
            val renderLock = sessionRenderLocks[sessionId] ?: return -1
            val session = activeSessions[sessionId] as? me.hlebkukleuski.fullfilestudio.core.document.mesh.MeshSceneSource ?: return -1
            synchronized(renderLock) {
                if (!activeSessions.containsKey(sessionId)) return -1
                val scene = session.exportMeshScene() ?: return -1
                return try {
                    me.hlebkukleuski.fullfilestudio.core.document.mesh.MeshSceneCodec.encodedSize(scene)
                } catch (e: Throwable) {
                    Log.e(TAG, "getMeshSceneEncodedSize overflow", e)
                    -1
                }
            }
        }

        override fun exportMeshScene(sessionId: Int, sharedMemory: SharedMemory?): Boolean {
            if (sharedMemory == null) return false
            try {
                val renderLock = sessionRenderLocks[sessionId] ?: return false
                val session = activeSessions[sessionId] as? me.hlebkukleuski.fullfilestudio.core.document.mesh.MeshSceneSource ?: return false
                synchronized(renderLock) {
                    if (!activeSessions.containsKey(sessionId)) return false
                    val scene = session.exportMeshScene() ?: return false
                    val rawSize = me.hlebkukleuski.fullfilestudio.core.document.mesh.MeshSceneCodec.encodedSize(scene)
                    if (sharedMemory.size < rawSize) return false
                    val mapped = sharedMemory.mapReadWrite()
                    try {
                        me.hlebkukleuski.fullfilestudio.core.document.mesh.MeshSceneCodec.encode(scene, mapped)
                    } finally {
                        SharedMemory.unmap(mapped)
                    }
                    sharedMemory.setProtect(android.system.OsConstants.PROT_READ)
                    return true
                }
            } catch (e: Throwable) {
                Log.e(TAG, "exportMeshScene error", e)
                return false
            } finally {
                closeCallerSharedMemoryIfCrossProcess(sharedMemory)
            }
        }

        override fun configureRenderOptions(
            sessionId: Int,
            isLightTheme: Boolean,
            localeOrdinal: Int,
            slideAnimationStep: Int,
            illustrationOnlyIndex: Int
        ) {
            val opts = SessionRenderOptions(
                isLightTheme = isLightTheme,
                localeOrdinal = localeOrdinal,
                slideAnimationStep = slideAnimationStep,
                illustrationOnlyIndex = illustrationOnlyIndex
            )
            sessionRenderOptions[sessionId] = opts
            try {
                activeSessions[sessionId]?.configureRenderOptions(opts)
            } catch (_: Throwable) {}
        }

        override fun acquireTileArena(sessionId: Int, regionChannel: Boolean, minSlotBytes: Int): SharedMemory? {
            if (!activeSessions.containsKey(sessionId)) return null
            if (minSlotBytes <= 0 || minSlotBytes > MAX_ARENA_SLOT_BYTES) return null
            val slotStride = (minSlotBytes.coerceAtLeast(16_384) + 16_383) and -16_384
            val totalArenaBytes = slotStride.toLong() * 2L
            if (totalArenaBytes > MAX_ARENA_SLOT_BYTES.toLong() * 2L) return null

            val renderLock = sessionRenderLocks[sessionId] ?: return null
            synchronized(renderLock) {
                if (!activeSessions.containsKey(sessionId)) return null
                val map = if (regionChannel) sessionRegionArenas else sessionOverviewArenas
                val existing = map[sessionId]
                if (existing != null && existing.slotStride >= slotStride) {
                    return pinSharedMemoryForBinderReply(existing.sharedMemory)
                }
                existing?.close(::retireSharedMemory)
                map.remove(sessionId)
                var createdSm: SharedMemory? = null
                var rwMap: ByteBuffer? = null
                return try {
                    val sm = SharedMemory.create(
                        "ffs_ring_${sessionId}_${if (regionChannel) 1 else 0}",
                        totalArenaBytes.toInt()
                    )
                    createdSm = sm
                    val rw = sm.mapReadWrite()
                    rwMap = rw
                    /* Seal future mmap() calls on this kernel FD to PROT_READ (F_SEAL_FUTURE_WRITE /
                     * ASHMEM_SET_PROT_MASK): :render keeps its pre-mapped writable VMA across frames
                     * while :app and any receiver over Binder can map PROT_READ only, with zero per-frame
                     * ashmem/mmap/munmap churn. */
                    sm.setProtect(android.system.OsConstants.PROT_READ)
                    pinSharedMemoryForBinderReply(sm)
                    map[sessionId] = SessionTileArena(sm, rw, slotStride, nextSlot = 0)
                    sm
                } catch (e: Throwable) {
                    Log.e(TAG, "acquireTileArena error", e)
                    if (rwMap != null) {
                        try { SharedMemory.unmap(rwMap) } catch (_: Throwable) {}
                    }
                    try { createdSm?.close() } catch (_: Throwable) {}
                    null
                }
            }
        }

        override fun renderTileToArena(
            sessionId: Int,
            pageIndex: Int,
            tileX: Int,
            tileY: Int,
            zoomPermille: Int,
            width: Int,
            height: Int
        ): Int {
            if (width !in 1..4096 || height !in 1..4096) return -1
            val requiredBytes = width.toLong() * height.toLong() * 4L
            val renderLock = sessionRenderLocks[sessionId] ?: return -1
            synchronized(renderLock) {
                val session = activeSessions[sessionId] ?: return -1
                val arena = sessionOverviewArenas[sessionId] ?: return -1
                if (arena.slotStride.toLong() < requiredBytes) return -1
                val slot = arena.nextSlot
                arena.nextSlot = slot xor 1
                val effectivePage = resolveEffectivePageMask(sessionId, pageIndex)
                val bitmap = AdaptiveRingBitmapPool.obtain(width, height, Bitmap.Config.ARGB_8888)
                return try {
                    bitmap.eraseColor(Color.TRANSPARENT)
                    session.renderTile(effectivePage, tileX, tileY, zoomPermille, bitmap)
                    val dst = arena.rwBuffer.duplicate()
                    val base = slot * arena.slotStride
                    dst.limit(base + requiredBytes.toInt())
                    dst.position(base)
                    bitmap.copyPixelsToBuffer(dst)
                    slot
                } catch (e: Throwable) {
                    Log.e(TAG, "renderTileToArena error", e)
                    -1
                } finally {
                    AdaptiveRingBitmapPool.recycle(bitmap)
                }
            }
        }

        override fun renderRegionTileToArena(
            sessionId: Int,
            pageIndex: Int,
            tileCenterX: Int,
            tileCenterY: Int,
            referenceWidth: Int,
            referenceHeight: Int,
            zoomPermille: Int,
            tileWidth: Int,
            tileHeight: Int
        ): Int {
            if (tileWidth !in 1..4096 || tileHeight !in 1..4096 ||
                referenceWidth !in 64..4096 || referenceHeight !in 64..4096
            ) {
                return -1
            }
            val requiredBytes = tileWidth.toLong() * tileHeight.toLong() * 4L
            val renderLock = sessionRenderLocks[sessionId] ?: return -1
            synchronized(renderLock) {
                val session = activeSessions[sessionId] ?: return -1
                val arena = sessionRegionArenas[sessionId] ?: return -1
                if (arena.slotStride.toLong() < requiredBytes) return -1
                val slot = arena.nextSlot
                arena.nextSlot = slot xor 1
                val effectivePage = resolveEffectivePageMask(sessionId, pageIndex)
                val bitmap = AdaptiveRingBitmapPool.obtain(tileWidth, tileHeight, Bitmap.Config.ARGB_8888)
                return try {
                    bitmap.eraseColor(Color.TRANSPARENT)
                    session.renderRegionTile(
                        pageIndex = effectivePage,
                        tileCenterX = tileCenterX,
                        tileCenterY = tileCenterY,
                        referenceWidth = referenceWidth,
                        referenceHeight = referenceHeight,
                        zoomPermille = zoomPermille,
                        tileBitmap = bitmap
                    )
                    val dst = arena.rwBuffer.duplicate()
                    val base = slot * arena.slotStride
                    dst.limit(base + requiredBytes.toInt())
                    dst.position(base)
                    bitmap.copyPixelsToBuffer(dst)
                    slot
                } catch (e: Throwable) {
                    Log.e(TAG, "renderRegionTileToArena error", e)
                    -1
                } finally {
                    AdaptiveRingBitmapPool.recycle(bitmap)
                }
            }
        }

        override fun renderRegionTile(
            sessionId: Int,
            pageIndex: Int,
            tileCenterX: Int,
            tileCenterY: Int,
            referenceWidth: Int,
            referenceHeight: Int,
            zoomPermille: Int,
            tileWidth: Int,
            tileHeight: Int,
            sharedMemory: SharedMemory?
        ): Boolean {
            if (sharedMemory == null) return false
            val session = activeSessions[sessionId]
            if (session == null || tileWidth !in 1..4096 || tileHeight !in 1..4096 ||
                referenceWidth !in 64..4096 || referenceHeight !in 64..4096
            ) {
                closeCallerSharedMemoryIfCrossProcess(sharedMemory)
                return false
            }
            val requiredBytes = tileWidth.toLong() * tileHeight.toLong() * 4L
            if (sharedMemory.size.toLong() < requiredBytes) {
                closeCallerSharedMemoryIfCrossProcess(sharedMemory)
                return false
            }

            val renderLock = sessionRenderLocks[sessionId]
            if (renderLock == null) {
                closeCallerSharedMemoryIfCrossProcess(sharedMemory)
                return false
            }
            synchronized(renderLock) {
                if (!activeSessions.containsKey(sessionId)) {
                    closeCallerSharedMemoryIfCrossProcess(sharedMemory)
                    return false
                }
                val effectivePage = resolveEffectivePageMask(sessionId, pageIndex)
                var mappedBuffer: ByteBuffer? = null
                val bitmap = AdaptiveRingBitmapPool.obtain(tileWidth, tileHeight, Bitmap.Config.ARGB_8888)
                return try {
                    bitmap.eraseColor(Color.TRANSPARENT)
                    session.renderRegionTile(
                        pageIndex = effectivePage,
                        tileCenterX = tileCenterX,
                        tileCenterY = tileCenterY,
                        referenceWidth = referenceWidth,
                        referenceHeight = referenceHeight,
                        zoomPermille = zoomPermille,
                        tileBitmap = bitmap
                    )
                    mappedBuffer = sharedMemory.mapReadWrite()
                    mappedBuffer.position(0)
                    bitmap.copyPixelsToBuffer(mappedBuffer)
                    SharedMemory.unmap(mappedBuffer)
                    mappedBuffer = null
                    sharedMemory.setProtect(android.system.OsConstants.PROT_READ)
                    true
                } catch (e: Throwable) {
                    Log.e(TAG, "renderRegionTile error", e)
                    false
                } finally {
                    AdaptiveRingBitmapPool.recycle(bitmap)
                    if (mappedBuffer != null) {
                        try { SharedMemory.unmap(mappedBuffer) } catch (_: Throwable) {}
                    }
                    closeCallerSharedMemoryIfCrossProcess(sharedMemory)
                }
            }
        }

        override fun renderTile(
            sessionId: Int,
            pageIndex: Int,
            tileX: Int,
            tileY: Int,
            zoomPermille: Int,
            width: Int,
            height: Int,
            sharedMemory: SharedMemory?
        ): Boolean {
            if (sharedMemory == null) return false
            val session = activeSessions[sessionId]
            if (session == null || width !in 1..4096 || height !in 1..4096) {
                closeCallerSharedMemoryIfCrossProcess(sharedMemory)
                return false
            }
            val requiredBytes = width.toLong() * height.toLong() * 4L
            if (sharedMemory.size.toLong() < requiredBytes) {
                closeCallerSharedMemoryIfCrossProcess(sharedMemory)
                return false
            }

            val renderLock = sessionRenderLocks[sessionId]
            if (renderLock == null) {
                closeCallerSharedMemoryIfCrossProcess(sharedMemory)
                return false
            }
            synchronized(renderLock) {
                if (!activeSessions.containsKey(sessionId)) {
                    closeCallerSharedMemoryIfCrossProcess(sharedMemory)
                    return false
                }
                val effectivePage = resolveEffectivePageMask(sessionId, pageIndex)
                var mappedBuffer: ByteBuffer? = null
                val bitmap = AdaptiveRingBitmapPool.obtain(width, height, Bitmap.Config.ARGB_8888)
                return try {
                    bitmap.eraseColor(Color.TRANSPARENT)
                    session.renderTile(effectivePage, tileX, tileY, zoomPermille, bitmap)
                    mappedBuffer = sharedMemory.mapReadWrite()
                    mappedBuffer.position(0)
                    bitmap.copyPixelsToBuffer(mappedBuffer)
                    SharedMemory.unmap(mappedBuffer)
                    mappedBuffer = null
                    sharedMemory.setProtect(android.system.OsConstants.PROT_READ)
                    true
                } catch (e: Throwable) {
                    Log.e(TAG, "renderTile error", e)
                    false
                } finally {
                    AdaptiveRingBitmapPool.recycle(bitmap)
                    if (mappedBuffer != null) {
                        try { SharedMemory.unmap(mappedBuffer) } catch (_: Throwable) {}
                    }
                    closeCallerSharedMemoryIfCrossProcess(sharedMemory)
                }
            }
        }

        override fun search(sessionId: Int, query: String?, startPage: Int): Long {
            val renderLock = sessionRenderLocks[sessionId] ?: return -1L
            return synchronized(renderLock) {
                val session = activeSessions[sessionId] ?: return@synchronized -1L
                if (session.isCopyRestricted) return@synchronized -1L
                try { session.search(query ?: "", startPage) } catch (_: Throwable) { -1L }
            }
        }

        override fun getPageText(sessionId: Int, pageIndex: Int): String {
            val renderLock = sessionRenderLocks[sessionId] ?: return ""
            return synchronized(renderLock) {
                val session = activeSessions[sessionId] ?: return@synchronized ""
                if (session.isCopyRestricted) return@synchronized ""
                val raw = try { session.getPageText(pageIndex) } catch (_: Throwable) { "" }
                if (raw.length > MAX_BINDER_TEXT_CHARS) {
                    raw.substring(0, MAX_BINDER_TEXT_CHARS)
                } else {
                    raw
                }
            }
        }

        override fun exportPageTextSharedMemory(sessionId: Int, pageIndex: Int): SharedMemory? {
            val renderLock = sessionRenderLocks[sessionId] ?: return null
            return synchronized(renderLock) {
                val session = activeSessions[sessionId] ?: return@synchronized null
                if (session.isCopyRestricted) return@synchronized null
                val raw = try { session.getPageText(pageIndex) } catch (_: Throwable) { null } ?: return@synchronized null
                if (raw.isEmpty()) return@synchronized null
                val bytes = raw.toByteArray(java.nio.charset.StandardCharsets.UTF_8)
                if (bytes.isEmpty() || bytes.size > MAX_SHARED_TEXT_BYTES) return@synchronized null
                val sm = try {
                    SharedMemory.create("ffs_page_text_$sessionId", bytes.size)
                } catch (_: Throwable) {
                    return@synchronized null
                }
                try {
                    val buf = sm.mapReadWrite()
                    try {
                        buf.put(bytes)
                    } finally {
                        SharedMemory.unmap(buf)
                    }
                    sm.setProtect(OsConstants.PROT_READ)
                    if (!activeSessions.containsKey(sessionId)) {
                        try { sm.close() } catch (_: Throwable) {}
                        return@synchronized null
                    }
                    pinSharedMemoryForBinderReply(sm)
                    val prev = sessionTextSharedMemories.put(sessionId, sm)
                    if (prev != null && prev !== sm) {
                        retireSharedMemory(prev)
                    }
                    sm
                } catch (_: Throwable) {
                    try { sm.close() } catch (_: Throwable) {}
                    null
                }
            }
        }

        override fun releasePageTextSharedMemory(sessionId: Int) {
            val sm = sessionTextSharedMemories.remove(sessionId)
            if (sm != null) {
                retireSharedMemory(sm)
            }
        }

        override fun getDocumentWidth(sessionId: Int): Float {
            val renderLock = sessionRenderLocks[sessionId] ?: return 0f
            return synchronized(renderLock) {
                try { activeSessions[sessionId]?.getDocumentWidth() ?: 0f } catch (_: Throwable) { 0f }
            }
        }

        override fun getDocumentHeight(sessionId: Int): Float {
            val renderLock = sessionRenderLocks[sessionId] ?: return 0f
            return synchronized(renderLock) {
                try { activeSessions[sessionId]?.getDocumentHeight() ?: 0f } catch (_: Throwable) { 0f }
            }
        }

        override fun getSheetNames(sessionId: Int): Array<String> {
            val renderLock = sessionRenderLocks[sessionId] ?: return emptyArray()
            return synchronized(renderLock) {
                try { activeSessions[sessionId]?.getSheetNames()?.toTypedArray() ?: emptyArray() } catch (_: Throwable) { emptyArray() }
            }
        }

        override fun getActiveSheetIndex(sessionId: Int): Int {
            val renderLock = sessionRenderLocks[sessionId] ?: return 0
            return synchronized(renderLock) {
                try { activeSessions[sessionId]?.getActiveSheetIndex() ?: 0 } catch (_: Throwable) { 0 }
            }
        }

        override fun setActiveSheetIndex(sessionId: Int, index: Int) {
            val renderLock = sessionRenderLocks[sessionId] ?: return
            synchronized(renderLock) {
                try { activeSessions[sessionId]?.setActiveSheetIndex(index) } catch (_: Throwable) {}
            }
        }

        override fun getColumnWidths(sessionId: Int): FloatArray {
            val renderLock = sessionRenderLocks[sessionId] ?: return FloatArray(0)
            return synchronized(renderLock) {
                val widths = try { activeSessions[sessionId]?.getColumnWidths() } catch (_: Throwable) { null } ?: return@synchronized FloatArray(0)
                if (widths.size > MAX_BINDER_COLUMNS) widths.copyOf(MAX_BINDER_COLUMNS) else widths
            }
        }

        override fun getRowHeights(sessionId: Int): FloatArray {
            val renderLock = sessionRenderLocks[sessionId] ?: return FloatArray(0)
            return synchronized(renderLock) {
                val heights = try { activeSessions[sessionId]?.getRowHeights() } catch (_: Throwable) { null } ?: return@synchronized FloatArray(0)
                if (heights.size > MAX_BINDER_ROWS) heights.copyOf(MAX_BINDER_ROWS) else heights
            }
        }

        override fun getCellText(sessionId: Int, row: Int, col: Int): String {
            val renderLock = sessionRenderLocks[sessionId] ?: return ""
            return synchronized(renderLock) {
                val session = activeSessions[sessionId] ?: return@synchronized ""
                if (session.isCopyRestricted) return@synchronized ""
                try {
                    session.getCellText(row, col)
                } catch (_: Throwable) {
                    ""
                }
            }
        }

        override fun getSelectedRangeText(sessionId: Int, startRow: Int, startCol: Int, endRow: Int, endCol: Int): String {
            val renderLock = sessionRenderLocks[sessionId] ?: return ""
            return synchronized(renderLock) {
                val session = activeSessions[sessionId] ?: return@synchronized ""
                if (session.isCopyRestricted) return@synchronized ""
                val raw = try {
                    session.getSelectedRangeText(startRow, startCol, endRow, endCol)
                } catch (_: Throwable) {
                    ""
                }
                if (raw.length > MAX_BINDER_TEXT_CHARS) {
                    raw.substring(0, MAX_BINDER_TEXT_CHARS)
                } else {
                    raw
                }
            }
        }

        override fun getSheetFilterStateJson(sessionId: Int): String {
            val renderLock = sessionRenderLocks[sessionId] ?: return ""
            return synchronized(renderLock) {
                val session = activeSessions[sessionId] ?: return@synchronized ""
                try {
                    val raw = session.getSheetFilterStateJson()
                    if (raw.length > MAX_BINDER_TEXT_CHARS) "" else raw
                } catch (_: Throwable) {
                    ""
                }
            }
        }

        override fun getSheetFilterColumnValuesJson(sessionId: Int, col: Int): String {
            val renderLock = sessionRenderLocks[sessionId] ?: return ""
            return synchronized(renderLock) {
                val session = activeSessions[sessionId] ?: return@synchronized ""
                try {
                    val raw = session.getSheetFilterColumnValuesJson(col)
                    if (raw.length > MAX_BINDER_TEXT_CHARS) "" else raw
                } catch (_: Throwable) {
                    ""
                }
            }
        }

        override fun applySheetFilterCommand(sessionId: Int, commandJson: String?): Boolean {
            if (commandJson.isNullOrBlank()) return false
            val renderLock = sessionRenderLocks[sessionId] ?: return false
            var newVersion = -1L
            val changed = synchronized(renderLock) {
                val session = activeSessions[sessionId] ?: return@synchronized false
                try {
                    val ok = session.applySheetFilterCommand(commandJson)
                    if (ok) newVersion = session.getStateVersion()
                    ok
                } catch (_: Throwable) {
                    false
                }
            }
            if (changed) {
                val cb = stateCallbacks[sessionId]
                if (cb != null) {
                    try {
                        cb.onSessionStateChanged(sessionId, newVersion)
                    } catch (_: Throwable) {
                        stateCallbacks.remove(sessionId)
                    }
                }
            }
            return changed
        }

        override fun configure3dCamera(sessionId: Int, panX: Float, panY: Float, isOrtho2d: Boolean, modelColorOverride: Int) {
            val renderLock = sessionRenderLocks[sessionId] ?: return
            synchronized(renderLock) {
                val session = activeSessions[sessionId] ?: return
                try {
                    session.configure3dCamera(panX, panY, isOrtho2d, modelColorOverride)
                } catch (_: Throwable) {}
            }
        }

        override fun get3dSceneCapabilities(sessionId: Int): Int {
            val session = activeSessions[sessionId] ?: return 0
            return try {
                session.get3dSceneCapabilities()
            } catch (_: Throwable) {
                0
            }
        }

        override fun closeSession(sessionId: Int) {
            stateCallbacks.remove(sessionId)
            sessionRenderOptions.remove(sessionId)
            sessionResolvedExtensions.remove(sessionId)
            val renderLock = sessionRenderLocks[sessionId]
            if (renderLock != null) {
                synchronized(renderLock) {
                    sessionTextSharedMemories.remove(sessionId)?.let(::retireSharedMemory)
                    sessionOverviewArenas.remove(sessionId)?.close(::retireSharedMemory)
                    sessionRegionArenas.remove(sessionId)?.close(::retireSharedMemory)
                    val session = activeSessions.remove(sessionId)
                    sessionRenderLocks.remove(sessionId)
                    try {
                        session?.close()
                    } catch (_: Throwable) {}
                }
            } else {
                sessionTextSharedMemories.remove(sessionId)?.let(::retireSharedMemory)
                sessionOverviewArenas.remove(sessionId)?.close(::retireSharedMemory)
                sessionRegionArenas.remove(sessionId)?.close(::retireSharedMemory)
                activeSessions.remove(sessionId)?.let { try { it.close() } catch (_: Throwable) {} }
            }
            if (activeSessions.isEmpty()) {
                AdaptiveRingBitmapPool.trimToZero()
            }
        }

        override fun isArchiveSession(sessionId: Int): Boolean =
            activeSessions[sessionId] is ArchiveSession

        override fun isCopyRestricted(sessionId: Int): Boolean {
            // Fail closed when session is missing (e.g. after :render restart before reopen).
            return activeSessions[sessionId]?.isCopyRestricted ?: true
        }

        override fun getResolvedExtension(sessionId: Int): String {
            return sessionResolvedExtensions[sessionId] ?: ""
        }

        override fun getArchiveEntries(sessionId: Int): Array<String> {
            val renderLock = sessionRenderLocks[sessionId] ?: return emptyArray()
            return synchronized(renderLock) {
                try {
                    (activeSessions[sessionId] as? ArchiveSession)?.sanitizedFileEntries?.toTypedArray() ?: emptyArray()
                } catch (_: Throwable) {
                    emptyArray()
                }
            }
        }

        override fun openVirtualFile(sessionId: Int, entryPath: String?): ParcelFileDescriptor? {
            if (entryPath == null) return null
            val renderLock = sessionRenderLocks[sessionId] ?: return null
            return synchronized(renderLock) {
                try {
                    (activeSessions[sessionId] as? ArchiveSession)?.openVirtualFile(entryPath)
                } catch (_: Throwable) {
                    null
                }
            }
        }

        override fun probeMediaFile(pfd: ParcelFileDescriptor?, extensionHint: String?): String? {
            if (pfd == null) return null
            return try {
                pfd.use {
                    IsolatedMediaWorker.probeMedia(it.fileDescriptor, extensionHint.orEmpty())
                }
            } catch (_: Exception) {
                null
            }
        }

        override fun parseAviIndexIsolated(pfd: ParcelFileDescriptor?): SharedMemory? {
            if (pfd == null) return null
            return try {
                pfd.use {
                    packBytesIntoSharedMemory("avi_idx", IsolatedMediaWorker.parseAviIndex(it.fileDescriptor))
                }
            } catch (_: Exception) {
                null
            }
        }

        override fun extractSubtitlesIsolated(pfd: ParcelFileDescriptor?, extensionHint: String?): SharedMemory? {
            if (pfd == null) return null
            return try {
                pfd.use {
                    packBytesIntoSharedMemory(
                        "emb_sub",
                        IsolatedMediaWorker.extractEmbeddedSubtitles(it.fileDescriptor, extensionHint.orEmpty())
                    )
                }
            } catch (_: Exception) {
                null
            }
        }

        override fun parseExternalSubtitlesIsolated(pfd: ParcelFileDescriptor?, nameHint: String?): SharedMemory? {
            if (pfd == null) return null
            return try {
                pfd.use {
                    packBytesIntoSharedMemory(
                        "ext_sub",
                        IsolatedMediaWorker.parseExternalSubtitles(it.fileDescriptor, nameHint.orEmpty())
                    )
                }
            } catch (_: Exception) {
                null
            }
        }

        override fun decodeImageBlobIsolated(encodedBytes: SharedMemory?, maxDimension: Int): SharedMemory? {
            if (encodedBytes == null) return null
            val raw: ByteArray = try {
                val sz = encodedBytes.size
                if (sz <= 32 || sz > MAX_ISOLATED_IMAGE_BLOB_BYTES) return null
                val ro = encodedBytes.mapReadOnly()
                try {
                    ByteArray(sz).also { ro.get(it) }
                } finally {
                    SharedMemory.unmap(ro)
                }
            } catch (_: Throwable) {
                return null
            } finally {
                try { encodedBytes.close() } catch (_: Throwable) {}
            }
            val safeMaxDim = maxDimension.coerceIn(16, 2048)
            var decoded: Bitmap? = null
            var outSm: SharedMemory? = null
            return try {
                val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                BitmapFactory.decodeByteArray(raw, 0, raw.size, bounds)
                val outW = bounds.outWidth
                val outH = bounds.outHeight
                if (outW <= 0 || outH <= 0 ||
                    outW > MAX_ISOLATED_IMAGE_DIM || outH > MAX_ISOLATED_IMAGE_DIM ||
                    outW.toLong() * outH.toLong() > MAX_ISOLATED_IMAGE_PIXELS
                ) {
                    return null
                }
                var sample = 1
                while (outW / sample > safeMaxDim || outH / sample > safeMaxDim) sample *= 2
                val opts = BitmapFactory.Options().apply {
                    inSampleSize = sample
                    inPreferredConfig = Bitmap.Config.ARGB_8888
                }
                decoded = BitmapFactory.decodeByteArray(raw, 0, raw.size, opts) ?: return null
                val w = decoded.width
                val h = decoded.height
                if (w < 16 || h < 16 || w > safeMaxDim * 2 || h > safeMaxDim * 2) return null
                val argb = if (decoded.config == Bitmap.Config.ARGB_8888) {
                    decoded
                } else {
                    decoded.copy(Bitmap.Config.ARGB_8888, false).also {
                        decoded.recycle()
                        decoded = it
                    } ?: return null
                }
                val pixelBytes = w.toLong() * h.toLong() * 4L
                if (pixelBytes <= 0L || pixelBytes > MAX_ISOLATED_DECODED_BYTES) return null
                val totalSize = 8 + pixelBytes.toInt()
                val sm = SharedMemory.create("img_dec", totalSize)
                outSm = sm
                val buf = sm.mapReadWrite()
                try {
                    buf.putInt(w)
                    buf.putInt(h)
                    val pixelSlice = buf.slice()
                    argb.copyPixelsToBuffer(pixelSlice)
                } finally {
                    SharedMemory.unmap(buf)
                }
                sm.setProtect(OsConstants.PROT_READ)
                outSm = null
                synchronized(oneShotSharedMemories) {
                    pinSharedMemoryForBinderReply(sm)
                    oneShotSharedMemories.addLast(sm)
                    while (oneShotSharedMemories.size > MAX_TRACKED_ONE_SHOT_SHARED_MEMORIES) {
                        val evicted = oneShotSharedMemories.removeFirst()
                        retireSharedMemory(evicted)
                    }
                    sm
                }
            } catch (_: Throwable) {
                try { outSm?.close() } catch (_: Throwable) {}
                null
            } finally {
                decoded?.let { if (!it.isRecycled) it.recycle() }
            }
        }
    }

    private fun isZipDrmProtectedContainer(source: ZeroCacheReadableSource, @Suppress("UNUSED_PARAMETER") headerBuffer: ByteBuffer): Boolean {
        val size = source.size
        if (size < 22L) return false
        return try {
            val tailLen = minOf(size, 65_557L).toInt()
            val tailBuf = ByteBuffer.allocateDirect(tailLen)
            val got = source.readAt(size - tailLen, tailBuf)
            if (got < 22) return false
            tailBuf.flip()
            val tail = ByteArray(got)
            tailBuf.get(tail)
            val tbb = ByteBuffer.wrap(tail).order(java.nio.ByteOrder.LITTLE_ENDIAN)
            var eocdPos = -1
            for (i in (tail.size - 22) downTo 0) {
                if (tail[i] == 0x50.toByte() && tail[i + 1] == 0x4B.toByte() &&
                    tail[i + 2] == 0x05.toByte() && tail[i + 3] == 0x06.toByte()
                ) {
                    val commentLen = tbb.getShort(i + 20).toInt() and 0xFFFF
                    if (i + 22 + commentLen == tail.size) {
                        eocdPos = i
                        break
                    }
                }
            }
            if (eocdPos < 0) return false
            val cdSize = tbb.getInt(eocdPos + 12).toLong() and 0xFFFFFFFFL
            val cdOffset = tbb.getInt(eocdPos + 16).toLong() and 0xFFFFFFFFL
            if (cdSize < 46L || cdSize > 16L * 1024L * 1024L || cdOffset < 0L || cdOffset + cdSize > size) return false
            val eocdFileOffset = (size - tailLen) + eocdPos
            val preambleBaseOffset = (eocdFileOffset - (cdOffset + cdSize))
                .takeIf { it > 0L && cdOffset + it + cdSize <= size } ?: 0L
            var effectiveBaseOffset = 0L
            val cdDirect = ByteBuffer.allocateDirect(cdSize.toInt())
            var gotCd = source.readAt(cdOffset, cdDirect)
            if (gotCd < 46) return false
            cdDirect.flip()
            var cdBytes = ByteArray(gotCd)
            cdDirect.get(cdBytes)
            var cbb = ByteBuffer.wrap(cdBytes).order(java.nio.ByteOrder.LITTLE_ENDIAN)
            if (cbb.getInt(0) != 0x02014B50 && preambleBaseOffset > 0L) {
                cdDirect.clear()
                gotCd = source.readAt(cdOffset + preambleBaseOffset, cdDirect)
                if (gotCd >= 46) {
                    cdDirect.flip()
                    cdBytes = ByteArray(gotCd)
                    cdDirect.get(cdBytes)
                    cbb = ByteBuffer.wrap(cdBytes).order(java.nio.ByteOrder.LITTLE_ENDIAN)
                    if (cbb.getInt(0) == 0x02014B50) {
                        effectiveBaseOffset = preambleBaseOffset
                    }
                }
            }
            if (cbb.getInt(0) != 0x02014B50) return false
            var pos = 0
            while (pos + 46 <= cdBytes.size) {
                if (cbb.getInt(pos) != 0x02014B50) break
                val gpFlags = cbb.getShort(pos + 8).toInt() and 0xFFFF
                val method = cbb.getShort(pos + 10).toInt() and 0xFFFF
                val compSize = cbb.getInt(pos + 20).toLong() and 0xFFFFFFFFL
                val nameLen = cbb.getShort(pos + 28).toInt() and 0xFFFF
                val extraLen = cbb.getShort(pos + 30).toInt() and 0xFFFF
                val commentLen = cbb.getShort(pos + 32).toInt() and 0xFFFF
                val localHeaderOff = (cbb.getInt(pos + 42).toLong() and 0xFFFFFFFFL) + effectiveBaseOffset
                if (pos + 46 + nameLen > cdBytes.size) break
                val entryName = String(cdBytes, pos + 46, nameLen, java.nio.charset.StandardCharsets.UTF_8)
                    .replace('\\', '/').trimStart('/').lowercase(Locale.ROOT)
                if (entryName == "meta-inf/rights.xml" ||
                    entryName == "meta-inf/license.lcpl" ||
                    entryName == "meta-inf/sinf.xml"
                ) {
                    return true
                }
                if (entryName == "meta-inf/encryption.xml") {
                    if ((gpFlags and 0x01) != 0) return true
                    val encBytes = extractSmallZipEntryBytes(source, size, localHeaderOff, method, compSize, maxUncompressedBytes = 2 * 1024 * 1024)
                        ?: return true // Fail closed if encryption.xml cannot be safely parsed
                    if (EpubDrmDetector.isDrmProtected(mapOf("META-INF/encryption.xml" to encBytes))) {
                        return true
                    }
                }
                pos += 46 + nameLen + extraLen + commentLen
            }
            false
        } catch (_: Throwable) {
            false
        }
    }

    private fun extractSmallZipEntryBytes(
        source: ZeroCacheReadableSource,
        fileSize: Long,
        localHeaderOff: Long,
        method: Int,
        cdCompSize: Long,
        maxUncompressedBytes: Int
    ): ByteArray? {
        if (localHeaderOff < 0L || localHeaderOff + 30L > fileSize) return null
        val lfh = ByteBuffer.allocateDirect(30)
        if (source.readAt(localHeaderOff, lfh) != 30) return null
        lfh.flip()
        lfh.order(java.nio.ByteOrder.LITTLE_ENDIAN)
        if (lfh.getInt(0) != 0x04034B50) return null
        val lfhCompSize = lfh.getInt(18).toLong() and 0xFFFFFFFFL
        val lfhNameLen = lfh.getShort(26).toInt() and 0xFFFF
        val lfhExtraLen = lfh.getShort(28).toInt() and 0xFFFF
        val dataOff = localHeaderOff + 30L + lfhNameLen + lfhExtraLen
        val compSize = if (cdCompSize > 0L) cdCompSize else lfhCompSize
        if (dataOff >= fileSize || compSize <= 0L || compSize > maxUncompressedBytes.toLong() * 2L) return null
        val readable = minOf(compSize, fileSize - dataOff).toInt()
        if (readable <= 0) return null
        val compDirect = ByteBuffer.allocateDirect(readable)
        val got = source.readAt(dataOff, compDirect)
        if (got <= 0) return null
        compDirect.flip()
        val compBytes = ByteArray(got)
        compDirect.get(compBytes)
        return when (method) {
            0 -> if (compBytes.size <= maxUncompressedBytes) compBytes else null
            8 -> {
                val inflater = java.util.zip.Inflater(true)
                try {
                    inflater.setInput(compBytes)
                    val out = java.io.ByteArrayOutputStream(minOf(compBytes.size * 2, maxUncompressedBytes))
                    val chunk = ByteArray(8192)
                    while (!inflater.finished()) {
                        val n = inflater.inflate(chunk)
                        if (n > 0) {
                            if (out.size() + n > maxUncompressedBytes) return null
                            out.write(chunk, 0, n)
                        } else if (inflater.needsInput() || inflater.needsDictionary()) {
                            break
                        }
                    }
                    out.toByteArray()
                } catch (_: Throwable) {
                    null
                } finally {
                    inflater.end()
                }
            }
            else -> null
        }
    }

    private fun packBytesIntoSharedMemory(name: String, data: ByteArray?): SharedMemory? {
        if (data == null) return null
        val payload = if (data.isEmpty()) byteArrayOf(0x00) else data
        var createdSm: SharedMemory? = null
        return try {
            val sm = SharedMemory.create(name, payload.size)
            createdSm = sm
            val buf = sm.mapReadWrite()
            try {
                buf.put(payload)
            } finally {
                SharedMemory.unmap(buf)
            }
            sm.setProtect(OsConstants.PROT_READ)
            synchronized(oneShotSharedMemories) {
                pinSharedMemoryForBinderReply(sm)
                oneShotSharedMemories.addLast(sm)
                while (oneShotSharedMemories.size > MAX_TRACKED_ONE_SHOT_SHARED_MEMORIES) {
                    val evicted = oneShotSharedMemories.removeFirst()
                    retireSharedMemory(evicted)
                }
                sm
            }
        } catch (_: Throwable) {
            try { createdSm?.close() } catch (_: Throwable) {}
            null
        }
    }

    override fun onBind(intent: Intent?): IBinder = binder

    override fun onUnbind(intent: Intent?): Boolean {
        closeAllActiveSessions()
        return super.onUnbind(intent)
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        closeAllActiveSessions()
        super.onTaskRemoved(rootIntent)
    }

    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        @Suppress("DEPRECATION")
        val isLowRunning = level >= ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW
        if (isLowRunning || level >= ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN) {
            AdaptiveRingBitmapPool.trimToZero()
        }
    }

    private fun closeAllActiveSessions() {
        stateCallbacks.clear()
        sessionRenderOptions.clear()
        sessionResolvedExtensions.clear()
        val ids = (activeSessions.keys + sessionOverviewArenas.keys + sessionRegionArenas.keys).toSet()
        for (id in ids) {
            val renderLock = sessionRenderLocks[id]
            if (renderLock != null) {
                synchronized(renderLock) {
                    sessionOverviewArenas.remove(id)?.close(::retireSharedMemory)
                    sessionRegionArenas.remove(id)?.close(::retireSharedMemory)
                    val session = activeSessions.remove(id)
                    sessionRenderLocks.remove(id)
                    try { session?.close() } catch (_: Throwable) {}
                }
            } else {
                sessionOverviewArenas.remove(id)?.close(::retireSharedMemory)
                sessionRegionArenas.remove(id)?.close(::retireSharedMemory)
                activeSessions.remove(id)?.let { try { it.close() } catch (_: Throwable) {} }
            }
        }
        sessionRenderLocks.clear()
        val textShmSnapshot = sessionTextSharedMemories.values.toList()
        sessionTextSharedMemories.clear()
        for (sm in textShmSnapshot) {
            retireSharedMemory(sm)
        }
        synchronized(oneShotSharedMemories) {
            while (oneShotSharedMemories.isNotEmpty()) {
                val sm = oneShotSharedMemories.removeFirst()
                retireSharedMemory(sm)
            }
        }
        AdaptiveRingBitmapPool.trimToZero()
    }

    override fun onDestroy() {
        super.onDestroy()
        closeAllActiveSessions()
    }

    companion object {
        private const val TAG = "IsolatedRenderService"
        private const val MAX_ARENA_SLOT_BYTES = 67_108_864 // 64 MB per double-buffer slot (up to 4096x4096 ARGB_8888)
        private const val MAX_BINDER_TEXT_CHARS = 360_000
        private const val MAX_SHARED_TEXT_BYTES = 48 * 1024 * 1024
        private const val MAX_BINDER_COLUMNS = 4096
        private const val MAX_BINDER_ROWS = 65536
        private const val MAX_TRACKED_ONE_SHOT_SHARED_MEMORIES = 4
        private const val MAX_ISOLATED_IMAGE_BLOB_BYTES = 8 * 1024 * 1024
        private const val MAX_ISOLATED_IMAGE_DIM = 16384
        private const val MAX_ISOLATED_IMAGE_PIXELS = 64_000_000L
        private const val MAX_ISOLATED_DECODED_BYTES = 32 * 1024 * 1024
    }
}
