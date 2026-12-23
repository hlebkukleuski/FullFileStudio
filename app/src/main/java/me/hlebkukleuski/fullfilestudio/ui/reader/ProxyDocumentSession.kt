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

import android.graphics.Bitmap
import android.net.Uri
import android.os.Build
import android.os.DeadObjectException
import android.os.ParcelFileDescriptor
import android.os.RemoteException
import android.os.SharedMemory
import android.os.TransactionTooLargeException
import android.system.Os
import android.system.OsConstants
import android.util.LruCache
import java.io.FileInputStream
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.charset.StandardCharsets
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import me.hlebkukleuski.fullfilestudio.core.document.mesh.MeshScene
import me.hlebkukleuski.fullfilestudio.core.document.mesh.MeshSceneCodec
import me.hlebkukleuski.fullfilestudio.core.document.mesh.MeshSceneRenderer
import me.hlebkukleuski.fullfilestudio.core.engine.DocumentSession
import me.hlebkukleuski.fullfilestudio.core.engine.IIsolatedEngineService
import me.hlebkukleuski.fullfilestudio.core.engine.ISessionStateCallback
import me.hlebkukleuski.fullfilestudio.core.engine.SessionRenderOptions

interface ProxySessionHost {
    fun peekIsolatedService(): IIsolatedEngineService?
    suspend fun getIsolatedService(): IIsolatedEngineService
    fun launchInScope(block: suspend CoroutineScope.() -> Unit)
    fun launchImmediateMain(block: suspend CoroutineScope.() -> Unit)
    fun dupVirtualHexBackupPfd(): ParcelFileDescriptor?
    fun openPfd(uri: Uri): ParcelFileDescriptor?
    fun updateActiveSessionId(newId: Int)
    fun serviceReconnectingMessage(): String
}

/**
 * Proxy session communicating with `IsolatedRenderService` over AIDL using:
 * - Persistent session-scoped, double-buffered 16 KB-aligned [SharedMemory] tile arenas for 2D
 *   overview frames and `512x512` high-DPI region tiles: `:render` pre-maps its writable view
 *   once and seals the kernel descriptor with `OsConstants.PROT_READ` (`F_SEAL_FUTURE_WRITE` /
 *   `ASHMEM_SET_PROT_MASK`) before returning the arena, while `:app` maps `PROT_READ` once per
 *   session and reads alternating double-buffer slots at steady state with zero per-frame
 *   `SharedMemory.create`, `mmap`, `munmap`, or FD churn.
 * - One-shot `PROT_READ`-sealed [SharedMemory] for structured 3D [MeshScene] exports (unmapped
 *   inside `:render` prior to sealing to prevent structural header TOCTOU).
 * - Purely asynchronous reconnection without `runBlocking`.
 */
class ProxyDocumentSession(
    private val controller: ProxySessionHost,
    @Volatile private var sessionId: Int,
    private val uri: Uri,
    val extension: String,
    override val is3dContent: Boolean,
    private var hostPfd: ParcelFileDescriptor? = null,
    private val sessionPassword: String? = null
) : DocumentSession {

    private class ClientTileArena(
        val sessionId: Int,
        val sharedMemory: SharedMemory,
        val roBuffer: java.nio.ByteBuffer,
        val slotStride: Int,
        val ownedByClient: Boolean
    ) {
        fun close() {
            try { SharedMemory.unmap(roBuffer) } catch (_: Throwable) {}
            if (ownedByClient) {
                try { sharedMemory.close() } catch (_: Throwable) {}
            }
        }
    }

    fun getSessionId(): Int = sessionId

    internal fun dupHostPfd(): ParcelFileDescriptor? = try {
        synchronized(meshLock) {
            hostPfd?.let { ParcelFileDescriptor.dup(it.fileDescriptor) }
        }
    } catch (_: Throwable) {
        null
    }

    private fun alignAshmemBytes(requiredBytes: Int): Int =
        (requiredBytes.coerceAtLeast(16_384) + 16_383) and -16_384

    private val lastAppliedVersion = AtomicLong(0L)
    @Volatile private var stateListener: ((Long) -> Unit)? = null
    @Volatile private var isServiceDisconnectedFlag = false
    private val reconnectInFlight = AtomicBoolean(false)
    private val recoveryMutex = Mutex()
    private val meshLock = Any()
    private val textExportLock = Any()
    private val overviewBufferLock = Any()
    private val regionBufferLock = Any()
    private var overviewArena: ClientTileArena? = null
    private var regionArena: ClientTileArena? = null

    @Volatile private var isClosed = false
    @Volatile private var cachedActiveSheetIndex = 0
    @Volatile private var currentRenderOptions = SessionRenderOptions()
    private val filterReplayLock = Any()
    private val appliedSheetFilterLogs = LinkedHashMap<Int, SheetFilterReplayLog>()
    @Volatile private var lastSyncedRenderOptions: SessionRenderOptions? = null

    @Volatile private var cachedPageCount = 1
    @Volatile private var cachedDocWidth = 0f
    @Volatile private var cachedDocHeight = 0f
    @Volatile private var cachedColWidths: FloatArray = FloatArray(0)
    @Volatile private var cachedRowHeights: FloatArray = FloatArray(0)
    @Volatile private var cachedLastError: String? = null
    @Volatile private var lastMetadataPageIndex = -1
    @Volatile private var lastMetadataStateVersion = -1L

    private var hostMeshScene: MeshScene? = null
    private var hostMeshRenderer: MeshSceneRenderer? = null
    private val attachedCompanions = LinkedHashMap<String, ParcelFileDescriptor>()
    @Volatile private var animationTime: Float = -1f
    @Volatile private var animationClip: Int = 0

    private val pageTextCache = object : LruCache<Int, String>(64) {}

    private val callback = object : ISessionStateCallback.Stub() {
        override fun onSessionStateChanged(id: Int, stateVersion: Long) {
            if (isClosed || id != sessionId) return
            synchronized(pageTextCache) { pageTextCache.evictAll() }
            refreshCachedMetadataFromService(controller.peekIsolatedService())
            applyStateVersionIfNewer(stateVersion)
        }
    }

    private fun refreshCachedMetadataFromService(svc: IIsolatedEngineService?) {
        if (isClosed || svc == null) return
        try {
            val activeId = sessionId
            val ver = svc.getStateVersion(activeId)
            if (ver <= 0L) return
            cachedPageCount = svc.getPageCount(activeId).coerceAtLeast(1)
            cachedDocWidth = svc.getDocumentWidth(activeId)
            cachedDocHeight = svc.getDocumentHeight(activeId)
            cachedColWidths = try { svc.getColumnWidths(activeId) ?: FloatArray(0) } catch (_: Throwable) { FloatArray(0) }
            cachedRowHeights = try { svc.getRowHeights(activeId) ?: FloatArray(0) } catch (_: Throwable) { FloatArray(0) }
            cachedLastError = svc.getLastError(activeId)
            val remoteRestricted = try { svc.isCopyRestricted(activeId) } catch (_: Throwable) { cachedCopyRestricted }
            cachedCopyRestricted = if (cachedCopyRestricted == true) true else remoteRestricted
            lastMetadataStateVersion = ver
        } catch (_: Throwable) {}
    }

    private fun applyStateVersionIfNewer(newVersion: Long) {
        while (true) {
            val prev = lastAppliedVersion.get()
            if (newVersion <= prev) return
            if (lastAppliedVersion.compareAndSet(prev, newVersion)) {
                val listener = stateListener ?: return
                controller.launchImmediateMain {
                    if (!isClosed) {
                        listener(newVersion)
                    }
                }
                return
            }
        }
    }

    fun setSessionStateListener(listener: ((Long) -> Unit)?) {
        stateListener = listener
        if (listener != null && !isClosed) {
            controller.launchInScope {
                try {
                    val svc = withTimeoutOrNull(8.seconds) {
                        controller.peekIsolatedService() ?: controller.getIsolatedService()
                    } ?: return@launchInScope
                    val activeId = sessionId
                    svc.registerSessionStateCallback(activeId, callback)
                    refreshCachedMetadataFromService(svc)
                    val ver = svc.getStateVersion(activeId)
                    applyStateVersionIfNewer(ver)
                } catch (_: Exception) {}
            }
        }
    }

    private fun releaseClientArenas() {
        synchronized(overviewBufferLock) {
            overviewArena?.close()
            overviewArena = null
        }
        synchronized(regionBufferLock) {
            regionArena?.close()
            regionArena = null
        }
    }

    fun onServiceDisconnected() {
        isServiceDisconnectedFlag = true
        lastSyncedRenderOptions = null
        releaseClientArenas()
    }

    suspend fun onServiceReconnected(svc: IIsolatedEngineService) {
        if (isClosed) return
        recoveryMutex.withLock {
            if (isClosed) return
            isServiceDisconnectedFlag = false
            ensureRemoteSessionAliveLocked(svc)
        }
    }

    private fun scheduleAsyncRecovery() {
        if (isClosed || !reconnectInFlight.compareAndSet(false, true)) return
        controller.launchInScope {
            try {
                withTimeoutOrNull(6.seconds) {
                    recoveryMutex.withLock {
                        if (isClosed) return@withLock
                        val svc = controller.getIsolatedService()
                        if (ensureRemoteSessionAliveLocked(svc)) {
                            isServiceDisconnectedFlag = false
                        }
                    }
                }
            } catch (_: Throwable) {
            } finally {
                reconnectInFlight.set(false)
            }
        }
    }

    private fun ensureRemoteSessionAliveLocked(svc: IIsolatedEngineService): Boolean {
        return try {
            val ver = try { svc.getStateVersion(sessionId) } catch (_: Exception) { -1L }
            if (ver <= 0L) {
                val sourcePfd: ParcelFileDescriptor? = try {
                    synchronized(meshLock) {
                        hostPfd?.let { ParcelFileDescriptor.dup(it.fileDescriptor) }
                    }
                } catch (_: Throwable) {
                    null
                } ?: if (uri.scheme == "virtual") {
                    controller.dupVirtualHexBackupPfd()
                } else {
                    controller.openPfd(uri)
                }
                sourcePfd?.use { pfd ->
                    val newId = ParcelFileDescriptor.dup(pfd.fileDescriptor).use { detachedDupPfd ->
                        if (!sessionPassword.isNullOrEmpty()) {
                            svc.openSessionWithPassword(detachedDupPfd, extension, sessionPassword)
                        } else {
                            svc.openSession(detachedDupPfd, extension)
                        }
                    }

                    if (newId >= 0) {
                        releaseClientArenas()
                        sessionId = newId
                        lastAppliedVersion.set(0L)
                        lastMetadataPageIndex = -1
                        lastMetadataStateVersion = -1L
                        cachedCopyRestricted = if (cachedCopyRestricted == true) true else null
                        lastSyncedRenderOptions = null
                        synchronized(pageTextCache) { pageTextCache.evictAll() }
                        controller.updateActiveSessionId(newId)
                        try { svc.setActiveSheetIndex(newId, cachedActiveSheetIndex) } catch (_: Exception) {}
                        val filterReplaySnapshot = synchronized(filterReplayLock) {
                            appliedSheetFilterLogs.mapValues { (_, log) -> log.snapshot() }
                        }
                        if (filterReplaySnapshot.isNotEmpty()) {
                            for ((sheetIdx, cmds) in filterReplaySnapshot) {
                                if (cmds.isEmpty()) continue
                                try {
                                    svc.setActiveSheetIndex(newId, sheetIdx)
                                    for (cmd in cmds) {
                                        svc.applySheetFilterCommand(newId, cmd)
                                    }
                                } catch (_: Exception) {}
                            }
                            try { svc.setActiveSheetIndex(newId, cachedActiveSheetIndex) } catch (_: Exception) {}
                        }
                        val companionsSnapshot = synchronized(meshLock) {
                            attachedCompanions.entries.mapNotNull { (resName, resPfd) ->
                                try {
                                    resName to ParcelFileDescriptor.dup(resPfd.fileDescriptor)
                                } catch (_: Throwable) {
                                    null
                                }
                            }
                        }
                        if (companionsSnapshot.isNotEmpty()) {
                            var reattachedAny = false
                            for ((resName, dupResPfd) in companionsSnapshot) {
                                try {
                                    dupResPfd.use {
                                        if (svc.provideResource(newId, resName, it)) {
                                            reattachedAny = true
                                        }
                                    }
                                } catch (_: Exception) {}
                            }
                            if (reattachedAny) {
                                try { svc.applyProvidedResources(newId) } catch (_: Exception) {}
                            }
                        }
                        val newHostDup = try { ParcelFileDescriptor.dup(pfd.fileDescriptor) } catch (_: Throwable) { null }
                        if (newHostDup != null) {
                            synchronized(meshLock) {
                                if (isClosed) {
                                    try { newHostDup.close() } catch (_: Throwable) {}
                                } else {
                                    try { hostPfd?.close() } catch (_: Throwable) {}
                                    hostPfd = newHostDup
                                }
                            }
                        }
                    } else {
                        return false
                    }
                } ?: return false
            }
            val activeId = sessionId
            svc.registerSessionStateCallback(activeId, callback)
            syncRenderOptionsToService(svc, activeId)
            refreshCachedMetadataFromService(svc)
            val latestVer = svc.getStateVersion(activeId).coerceAtLeast(1L)
            val bumpTarget = maxOf(latestVer, lastAppliedVersion.get() + 1L)
            applyStateVersionIfNewer(bumpTarget)
            true
        } catch (_: Exception) {
            false
        }
    }

    init {
        try {
            val svc = controller.peekIsolatedService()
            svc?.registerSessionStateCallback(sessionId, callback)
            refreshCachedMetadataFromService(svc)
            val initialVer = svc?.getStateVersion(sessionId) ?: 1L
            lastAppliedVersion.set(initialVer)
        } catch (_: Exception) {}
    }

    override fun configureRenderOptions(options: SessionRenderOptions) {
        currentRenderOptions = options
        val svc = controller.peekIsolatedService() ?: return
        syncRenderOptionsToService(svc, sessionId)
    }

    private fun syncRenderOptionsToService(svc: IIsolatedEngineService, activeId: Int) {
        val opts = currentRenderOptions
        if (lastSyncedRenderOptions == opts) return
        try {
            svc.configureRenderOptions(
                activeId,
                opts.isLightTheme,
                opts.localeOrdinal,
                opts.slideAnimationStep,
                opts.illustrationOnlyIndex
            )
            lastSyncedRenderOptions = opts
        } catch (_: Throwable) {}
    }

    override val pageCount: Int
        get() {
            if (isClosed) return cachedPageCount
            if (lastMetadataStateVersion < 0L) {
                refreshCachedMetadataFromService(controller.peekIsolatedService())
            }
            return cachedPageCount.coerceAtLeast(1)
        }

    override val isPresentationContent: Boolean
        get() = extension.lowercase(Locale.ROOT) in setOf(
            "pptx", "pptm", "ppsx", "ppsm", "potx", "potm", "ppt", "pps", "pot", "odp", "otp"
        )

    override fun getLastError(): String? {
        if (isClosed) return null
        return try {
            if (isServiceDisconnectedFlag) {
                val svc = controller.peekIsolatedService()
                if (svc == null || !svc.asBinder().isBinderAlive) {
                    scheduleAsyncRecovery()
                    return controller.serviceReconnectingMessage()
                }
                isServiceDisconnectedFlag = false
            }
            if (lastMetadataStateVersion < 0L) {
                refreshCachedMetadataFromService(controller.peekIsolatedService())
            }
            cachedLastError
        } catch (_: DeadObjectException) {
            onServiceDisconnected()
            scheduleAsyncRecovery()
            controller.serviceReconnectingMessage()
        } catch (_: Exception) {
            cachedLastError
        }
    }

    override fun getStateVersion(): Long {
        if (isClosed) return lastAppliedVersion.get()
        return try {
            controller.peekIsolatedService()?.getStateVersion(sessionId) ?: lastAppliedVersion.get()
        } catch (_: Exception) {
            lastAppliedVersion.get()
        }
    }

    @Volatile
    private var cachedCopyRestricted: Boolean? = null

    override val isCopyRestricted: Boolean
        get() {
            cachedCopyRestricted?.let { return it }
            if (isClosed) return true
            val svc = controller.peekIsolatedService() ?: return true
            return try {
                val ver = svc.getStateVersion(sessionId)
                if (ver <= 0L) return true
                val restricted = svc.isCopyRestricted(sessionId)
                cachedCopyRestricted = restricted
                restricted
            } catch (_: Exception) {
                true
            }
        }

    override fun getPageText(pageIndex: Int): String {
        if (isClosed) return ""
        val cacheKey = if (pageIndex == -1) -1 else (pageIndex and 0x000FFFFF)
        synchronized(pageTextCache) {
            pageTextCache.get(cacheKey)?.let { return it }
        }
        val svc = controller.peekIsolatedService() ?: return ""
        val fetched = if (pageIndex == -1) {
            fetchPageTextViaSharedMemory(svc, pageIndex) ?: try {
                svc.getPageText(sessionId, pageIndex) ?: ""
            } catch (_: Exception) {
                ""
            }
        } else {
            var tooLarge = false
            val inline = try {
                svc.getPageText(sessionId, pageIndex) ?: ""
            } catch (_: TransactionTooLargeException) {
                tooLarge = true
                ""
            } catch (_: Exception) {
                ""
            }
            if (tooLarge || inline.length >= BINDER_TEXT_TRUNCATION_THRESHOLD) {
                fetchPageTextViaSharedMemory(svc, pageIndex) ?: inline
            } else {
                inline
            }
        }
        if (fetched.isNotEmpty() && fetched.length <= 512_000) {
            synchronized(pageTextCache) {
                pageTextCache.put(cacheKey, fetched)
            }
        }
        return fetched
    }

    private fun fetchPageTextViaSharedMemory(svc: IIsolatedEngineService, pageIndex: Int): String? =
        synchronized(textExportLock) {
            val activeId = sessionId
            val sm = try {
                svc.exportPageTextSharedMemory(activeId, pageIndex)
            } catch (_: Throwable) {
                null
            } ?: return@synchronized null
            val crossProcess = svc.asBinder() !is android.os.Binder
            try {
                val size = sm.size
                if (size <= 0 || size > MAX_SHARED_TEXT_BYTES) {
                    null
                } else {
                    val mapped = sm.mapReadOnly()
                    try {
                        val bytes = ByteArray(size)
                        mapped.get(bytes)
                        String(bytes, StandardCharsets.UTF_8)
                    } finally {
                        SharedMemory.unmap(mapped)
                    }
                }
            } catch (_: Throwable) {
                null
            } finally {
                if (crossProcess) {
                    try { sm.close() } catch (_: Throwable) {}
                }
                try { svc.releasePageTextSharedMemory(activeId) } catch (_: Throwable) {}
            }
        }

    override fun getDocumentWidth(): Float {
        if (isClosed) return cachedDocWidth
        if (cachedDocWidth <= 0f && lastMetadataStateVersion < 0L) {
            refreshCachedMetadataFromService(controller.peekIsolatedService())
        }
        return cachedDocWidth
    }

    override fun getDocumentHeight(): Float {
        if (isClosed) return cachedDocHeight
        if (cachedDocHeight <= 0f && lastMetadataStateVersion < 0L) {
            refreshCachedMetadataFromService(controller.peekIsolatedService())
        }
        return cachedDocHeight
    }

    override fun getSheetNames(): List<String> {
        if (isClosed) return emptyList()
        return try {
            controller.peekIsolatedService()?.getSheetNames(sessionId)?.toList() ?: emptyList()
        } catch (_: Exception) {
            emptyList()
        }
    }

    override fun getActiveSheetIndex(): Int {
        if (isClosed) return cachedActiveSheetIndex
        return try {
            val idx = controller.peekIsolatedService()?.getActiveSheetIndex(sessionId) ?: cachedActiveSheetIndex
            cachedActiveSheetIndex = idx
            idx
        } catch (_: Exception) {
            cachedActiveSheetIndex
        }
    }

    override fun setActiveSheetIndex(index: Int) {
        if (isClosed) return
        cachedActiveSheetIndex = index
        synchronized(pageTextCache) { pageTextCache.evictAll() }
        try {
            val svc = controller.peekIsolatedService() ?: return
            svc.setActiveSheetIndex(sessionId, index)
            refreshCachedMetadataFromService(svc)
        } catch (_: Exception) {}
    }

    override fun getColumnWidths(): FloatArray {
        if (isClosed) return FloatArray(0)
        if (cachedColWidths.isEmpty() && lastMetadataStateVersion < 0L) {
            refreshCachedMetadataFromService(controller.peekIsolatedService())
        }
        return cachedColWidths
    }

    override fun getRowHeights(): FloatArray {
        if (isClosed) return FloatArray(0)
        if (cachedRowHeights.isEmpty() && lastMetadataStateVersion < 0L) {
            refreshCachedMetadataFromService(controller.peekIsolatedService())
        }
        return cachedRowHeights
    }

    override fun getCellText(row: Int, col: Int): String {
        if (isClosed) return ""
        return try {
            controller.peekIsolatedService()?.getCellText(sessionId, row, col) ?: ""
        } catch (_: Exception) {
            ""
        }
    }

    override fun getSelectedRangeText(startRow: Int, startCol: Int, endRow: Int, endCol: Int): String {
        if (isClosed) return ""
        return try {
            controller.peekIsolatedService()?.getSelectedRangeText(sessionId, startRow, startCol, endRow, endCol) ?: ""
        } catch (_: Exception) {
            ""
        }
    }

    override fun getSheetFilterStateJson(): String {
        if (isClosed) return ""
        return try {
            controller.peekIsolatedService()?.getSheetFilterStateJson(sessionId) ?: ""
        } catch (_: Exception) {
            ""
        }
    }

    override fun getSheetFilterColumnValuesJson(col: Int): String {
        if (isClosed) return ""
        return try {
            controller.peekIsolatedService()?.getSheetFilterColumnValuesJson(sessionId, col) ?: ""
        } catch (_: Exception) {
            ""
        }
    }

    override fun applySheetFilterCommand(commandJson: String): Boolean {
        if (isClosed) return false
        return try {
            val svc = controller.peekIsolatedService() ?: return false
            val changed = svc.applySheetFilterCommand(sessionId, commandJson)
            if (changed) {
                synchronized(pageTextCache) { pageTextCache.evictAll() }
                val op = try { org.json.JSONObject(commandJson).optString("op") } catch (_: Exception) { "" }
                val postStateJson = if (op == "toggleAutoFilter") {
                    try { svc.getSheetFilterStateJson(sessionId) } catch (_: Throwable) { "" }
                } else {
                    ""
                }
                recordFilterCommandForRecovery(cachedActiveSheetIndex, commandJson, postStateJson)
                refreshCachedMetadataFromService(svc)
                applyStateVersionIfNewer(maxOf(lastMetadataStateVersion, lastAppliedVersion.get() + 1L))
            }
            changed
        } catch (_: Exception) {
            false
        }
    }

    private fun recordFilterCommandForRecovery(sheetIdx: Int, commandJson: String, postStateJson: String = "") {
        var postHasFilter: Boolean? = null
        var postFromFile: Boolean? = null
        if (postStateJson.isNotBlank()) {
            try {
                val st = org.json.JSONObject(postStateJson)
                postHasFilter = st.optBoolean("hasFilter", false)
                postFromFile = st.optBoolean("fromFile", false)
            } catch (_: Exception) {}
        }
        synchronized(filterReplayLock) {
            val log = appliedSheetFilterLogs.getOrPut(sheetIdx) { SheetFilterReplayLog() }
            log.record(commandJson, postHasFilter, postFromFile)
        }
    }

    override fun getMissingResources(): List<String> {
        if (isClosed) return emptyList()
        return try {
            controller.peekIsolatedService()?.getMissingResources(sessionId)?.toList() ?: emptyList()
        } catch (_: Exception) {
            emptyList()
        }
    }

    override fun provideResource(name: String, fd: java.io.FileDescriptor): Boolean {
        if (isClosed) return false
        return try {
            val ok = ParcelFileDescriptor.dup(fd).use { dupPfd ->
                controller.peekIsolatedService()?.provideResource(sessionId, name, dupPfd) ?: false
            }
            if (ok) {
                val retained = try { ParcelFileDescriptor.dup(fd) } catch (_: Throwable) { null }
                if (retained != null) {
                    synchronized(meshLock) {
                        if (isClosed) {
                            try { retained.close() } catch (_: Throwable) {}
                        } else {
                            val prev = attachedCompanions.put(name, retained)
                            try { prev?.close() } catch (_: Throwable) {}
                        }
                    }
                }
            }
            ok
        } catch (_: Exception) {
            false
        }
    }

    override fun applyProvidedResources(): Boolean {
        if (isClosed) return false
        return try {
            val svc = controller.peekIsolatedService() ?: return false
            val ok = svc.applyProvidedResources(sessionId)
            if (ok) {
                synchronized(meshLock) { hostMeshScene = null }
                refreshCachedMetadataFromService(svc)
                applyStateVersionIfNewer(maxOf(lastMetadataStateVersion, lastAppliedVersion.get() + 1L))
            }
            ok
        } catch (_: Exception) {
            false
        }
    }

    override fun getAnimationDuration(): Float {
        if (isClosed || !is3dContent) return 0f
        return synchronized(meshLock) {
            loadHostMeshSceneLocked()?.animation?.duration ?: 0f
        }
    }

    override fun setAnimationTime(seconds: Float) {
        animationTime = seconds
    }

    override fun getAnimationClips(): List<String> {
        if (isClosed || !is3dContent) return emptyList()
        return synchronized(meshLock) {
            val a = loadHostMeshSceneLocked()?.animation ?: return@synchronized emptyList()
            List(a.clipCount) { a.clipName(it) }
        }
    }

    override fun setAnimationClip(index: Int) {
        animationClip = index.coerceAtLeast(0)
    }

    private fun loadHostMeshSceneLocked(): MeshScene? {
        hostMeshScene?.let { return it }
        val svc = controller.peekIsolatedService() ?: return null
        val encodedBytes = try { svc.getMeshSceneEncodedSize(sessionId) } catch (_: Exception) { -1 }
        if (encodedBytes !in 1..MAX_ENCODED_MESH_SCENE_BYTES) return null
        val alignedSize = ((encodedBytes + 16383) and -16384)
        return try {
            SharedMemory.create("ffs_mesh_$sessionId", alignedSize).use { sm ->
                if (!svc.exportMeshScene(sessionId, sm)) return null
                val snapshot = sm.mapReadOnly().let { mapped ->
                    try {
                        if (encodedBytes > mapped.remaining()) return null
                        ByteArray(encodedBytes).also { dst ->
                            mapped.get(dst, 0, encodedBytes)
                        }
                    } finally {
                        SharedMemory.unmap(mapped)
                    }
                }
                MeshSceneCodec.decode(ByteBuffer.wrap(snapshot)).also { hostMeshScene = it }
            }
        } catch (_: Throwable) {
            null
        }
    }

    fun getHostMeshScene(): MeshScene? {
        if (isClosed || !is3dContent) return null
        return synchronized(meshLock) {
            if (isClosed) null else loadHostMeshSceneLocked()
        }
    }

    override fun get3dSceneCapabilities(): Int {
        if (isClosed || !is3dContent) return 0
        val cachedScene = synchronized(meshLock) { hostMeshScene }
        if (cachedScene != null) {
            var mask = 0
            val hasPreviewOnly = cachedScene.vertexCount <= 0 &&
                cachedScene.preview?.let { !it.isRecycled } == true
            if (cachedScene.isFlat2dDefault || hasPreviewOnly) mask = mask or 1
            if (cachedScene.supportsModelColorOverride) mask = mask or 2
            return mask
        }
        val svc = controller.peekIsolatedService() ?: return 0
        return try {
            svc.get3dSceneCapabilities(sessionId)
        } catch (_: Throwable) {
            0
        }
    }

    override fun render3dViewport(
        yawDeg: Float,
        pitchDeg: Float,
        zoomPermille: Int,
        isLightTheme: Boolean,
        localeOrdinal: Int,
        bitmap: Bitmap
    ) {
        render3dViewport(yawDeg, pitchDeg, zoomPermille, isLightTheme, localeOrdinal, bitmap, 0f, 0f, false, 0)
    }

    override fun render3dViewport(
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
        if (isClosed) return
        val renderedLocally = synchronized(meshLock) {
            if (isClosed) return@synchronized true
            val scene = loadHostMeshSceneLocked()
            if (scene != null) {
                val renderer = hostMeshRenderer ?: MeshSceneRenderer().also { hostMeshRenderer = it }
                renderer.animationTime = animationTime
                renderer.animationClip = animationClip
                try {
                    renderer.renderOrbit(
                        scene, yawDeg, pitchDeg, zoomPermille, isLightTheme, localeOrdinal, bitmap,
                        panX = panX, panY = panY, ortho = isOrtho2d, modelColorOverride = modelColorOverride
                    )
                } catch (_: Throwable) {}
                true
            } else {
                false
            }
        }
        if (!renderedLocally) {
            configureRenderOptions(SessionRenderOptions(isLightTheme = isLightTheme, localeOrdinal = localeOrdinal))
            renderRemoteTile(
                pageIndex = if (isLightTheme) 1 else 0,
                tileX = yawDeg.toInt(),
                tileY = pitchDeg.toInt(),
                zoomPermille = zoomPermille,
                bitmap = bitmap,
                preRender = { svc, activeId ->
                    try {
                        svc.configure3dCamera(activeId, panX, panY, isOrtho2d, modelColorOverride)
                    } catch (_: Throwable) {}
                }
            )
        }
    }

    override fun renderTile(pageIndex: Int, tileX: Int, tileY: Int, zoomPermille: Int, bitmap: Bitmap) {
        if (isClosed) return
        if (is3dContent) {
            val opts = currentRenderOptions
            render3dViewport(tileX.toFloat(), tileY.toFloat(), zoomPermille, opts.isLightTheme, opts.localeOrdinal, bitmap)
            return
        }
        renderRemoteTile(pageIndex, tileX, tileY, zoomPermille, bitmap)
    }

    private fun renderRemoteTile(
        pageIndex: Int,
        tileX: Int,
        tileY: Int,
        zoomPermille: Int,
        bitmap: Bitmap,
        preRender: ((IIsolatedEngineService, Int) -> Unit)? = null
    ) {
        if (isClosed) return
        val w = bitmap.width
        val h = bitmap.height
        if (w <= 0 || h <= 0) return

        val svc = controller.peekIsolatedService()
        if (svc == null || !svc.asBinder().isBinderAlive) {
            onServiceDisconnected()
            scheduleAsyncRecovery()
            return
        }

        var remoteFailed = false
        synchronized(overviewBufferLock) {
            if (isClosed || bitmap.isRecycled) return
            val requiredBytes = w * h * 4
            val alignedBytes = alignAshmemBytes(requiredBytes)
            val crossProcess = svc.asBinder() !is android.os.Binder
            try {
                val activeId = sessionId
                preRender?.invoke(svc, activeId)
                var arena = overviewArena
                if (arena == null || arena.sessionId != activeId || arena.slotStride < requiredBytes) {
                    arena?.close()
                    overviewArena = null
                    val sm = svc.acquireTileArena(activeId, false, alignedBytes) ?: return
                    val stride = sm.size / 2
                    if (stride < requiredBytes) {
                        if (crossProcess) try { sm.close() } catch (_: Throwable) {}
                        return
                    }
                    val ro = try {
                        sm.mapReadOnly()
                    } catch (t: Throwable) {
                        if (crossProcess) try { sm.close() } catch (_: Throwable) {}
                        throw t
                    }
                    arena = ClientTileArena(activeId, sm, ro, stride, ownedByClient = crossProcess)
                    overviewArena = arena
                }
                syncRenderOptionsToService(svc, activeId)
                val slot = svc.renderTileToArena(activeId, pageIndex, tileX, tileY, zoomPermille, w, h)
                if (slot < 0) {
                    arena.close()
                    overviewArena = null
                    scheduleAsyncRecovery()
                } else if (slot in 0..1 && !isClosed && !bitmap.isRecycled) {
                    val slice = arena.roBuffer.duplicate()
                    val base = slot * arena.slotStride
                    slice.limit(base + requiredBytes)
                    slice.position(base)
                    bitmap.copyPixelsFromBuffer(slice)
                    val cleanPage = pageIndex and 0x000FFFFF
                    if (cleanPage != lastMetadataPageIndex || lastMetadataStateVersion < 0L || cachedDocWidth <= 0f) {
                        lastMetadataPageIndex = cleanPage
                        refreshCachedMetadataFromService(svc)
                    }
                }
            } catch (_: RemoteException) {
                remoteFailed = true
            } catch (_: Throwable) {}
        }
        if (remoteFailed) {
            onServiceDisconnected()
            scheduleAsyncRecovery()
        }
    }

    override fun renderRegionTile(
        pageIndex: Int,
        tileCenterX: Int,
        tileCenterY: Int,
        referenceWidth: Int,
        referenceHeight: Int,
        zoomPermille: Int,
        tileBitmap: Bitmap
    ) {
        if (isClosed || is3dContent) return
        val tw = tileBitmap.width
        val th = tileBitmap.height
        if (tw <= 0 || th <= 0) return

        val svc = controller.peekIsolatedService()
        if (svc == null || !svc.asBinder().isBinderAlive) {
            onServiceDisconnected()
            scheduleAsyncRecovery()
            return
        }

        var remoteFailed = false
        synchronized(regionBufferLock) {
            if (isClosed || tileBitmap.isRecycled) return
            val requiredBytes = tw * th * 4
            val alignedBytes = alignAshmemBytes(requiredBytes)
            val crossProcess = svc.asBinder() !is android.os.Binder
            try {
                val activeId = sessionId
                var arena = regionArena
                if (arena == null || arena.sessionId != activeId || arena.slotStride < requiredBytes) {
                    arena?.close()
                    regionArena = null
                    val sm = svc.acquireTileArena(activeId, true, alignedBytes) ?: return
                    val stride = sm.size / 2
                    if (stride < requiredBytes) {
                        if (crossProcess) try { sm.close() } catch (_: Throwable) {}
                        return
                    }
                    val ro = try {
                        sm.mapReadOnly()
                    } catch (t: Throwable) {
                        if (crossProcess) try { sm.close() } catch (_: Throwable) {}
                        throw t
                    }
                    arena = ClientTileArena(activeId, sm, ro, stride, ownedByClient = crossProcess)
                    regionArena = arena
                }
                syncRenderOptionsToService(svc, activeId)
                val slot = svc.renderRegionTileToArena(
                    activeId,
                    pageIndex,
                    tileCenterX,
                    tileCenterY,
                    referenceWidth,
                    referenceHeight,
                    zoomPermille,
                    tw,
                    th
                )
                if (slot < 0) {
                    arena.close()
                    regionArena = null
                    scheduleAsyncRecovery()
                } else if (slot in 0..1 && !isClosed && !tileBitmap.isRecycled) {
                    val slice = arena.roBuffer.duplicate()
                    val base = slot * arena.slotStride
                    slice.limit(base + requiredBytes)
                    slice.position(base)
                    tileBitmap.copyPixelsFromBuffer(slice)
                }
            } catch (_: RemoteException) {
                remoteFailed = true
            } catch (_: Throwable) {}
        }
        if (remoteFailed) {
            onServiceDisconnected()
            scheduleAsyncRecovery()
        }
    }

    override fun search(query: String, startPage: Int): Long {
        if (isClosed || query.isBlank()) return -1L
        return try { controller.peekIsolatedService()?.search(sessionId, query, startPage) ?: -1L } catch (_: Exception) { -1L }
    }

    /**
     * Decodes untrusted encoded image bytes inside the seccomp-isolated `:render` process and
     * copies back raw ARGB_8888 pixels over read-only [SharedMemory], avoiding native image
     * codec exposure in `:app`.
     */
    fun decodeImageBlobIsolated(rawBytes: ByteArray, maxDimension: Int = 1440): Bitmap? {
        if (isClosed || rawBytes.size <= 32 || rawBytes.size > MAX_ISOLATED_IMAGE_BLOB_BYTES) return null
        val svc = controller.peekIsolatedService() ?: return null
        var inSm: SharedMemory? = null
        var outSm: SharedMemory? = null
        return try {
            val sm = SharedMemory.create("img_enc", rawBytes.size)
            inSm = sm
            val rw = sm.mapReadWrite()
            try {
                rw.put(rawBytes)
            } finally {
                SharedMemory.unmap(rw)
            }
            sm.setProtect(OsConstants.PROT_READ)
            outSm = svc.decodeImageBlobIsolated(sm, maxDimension.coerceIn(16, 2048)) ?: return null
            val outSize = outSm.size
            if (outSize <= 8 || outSize > MAX_ISOLATED_DECODED_IMAGE_BYTES + 8) return null
            val ro = outSm.mapReadOnly()
            try {
                val w = ro.int
                val h = ro.int
                if (w < 16 || h < 16 || w > 4096 || h > 4096) return null
                val expected = w.toLong() * h.toLong() * 4L
                if (expected + 8L != outSize.toLong()) return null
                val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
                try {
                    bmp.copyPixelsFromBuffer(ro.slice())
                    bmp
                } catch (t: Throwable) {
                    if (!bmp.isRecycled) bmp.recycle()
                    throw t
                }
            } finally {
                SharedMemory.unmap(ro)
            }
        } catch (_: Throwable) {
            null
        } finally {
            try { inSm?.close() } catch (_: Throwable) {}
            try { outSm?.close() } catch (_: Throwable) {}
        }
    }

    override fun close() {
        if (isClosed) return
        val idToClose: Int
        val svcToCall: IIsolatedEngineService?
        val pfdToClose: ParcelFileDescriptor?
        synchronized(pageTextCache) { pageTextCache.evictAll() }
        synchronized(meshLock) {
            if (isClosed) return
            isClosed = true
            stateListener = null
            idToClose = sessionId
            svcToCall = controller.peekIsolatedService()
            pfdToClose = hostPfd
            hostPfd = null
            try { hostMeshRenderer?.release() } catch (_: Throwable) {}
            hostMeshRenderer = null
            hostMeshScene?.preview?.let { if (!it.isRecycled) it.recycle() }
            hostMeshScene?.textures?.forEach { if (!it.isRecycled) it.recycle() }
            hostMeshScene = null
            attachedCompanions.values.forEach { companionPfd ->
                try { companionPfd.close() } catch (_: Throwable) {}
            }
            attachedCompanions.clear()
        }
        releaseClientArenas()
        try { pfdToClose?.close() } catch (_: Throwable) {}
        try { svcToCall?.registerSessionStateCallback(idToClose, null) } catch (_: Throwable) {}
        try { svcToCall?.closeSession(idToClose) } catch (_: Throwable) {}
    }

    companion object {
        private const val MAX_ENCODED_MESH_SCENE_BYTES = 128 * 1024 * 1024
        private const val MAX_SHARED_TEXT_BYTES = 48 * 1024 * 1024
        private const val MAX_ISOLATED_IMAGE_BLOB_BYTES = 8 * 1024 * 1024
        private const val MAX_ISOLATED_DECODED_IMAGE_BYTES = 32 * 1024 * 1024
        private const val BINDER_TEXT_TRUNCATION_THRESHOLD = 360_000
    }
}

/**
 * Compact, lossless per-sheet auto-filter command log for `:render` process crash recovery.
 * Keeps `toggleAutoFilter` permanently pinned (never evicted by FIFO cap), collapses repeated
 * edits/sorts on the same column so stale multi-hundred-KB value lists are not retained in RAM,
 * and preserves exact `clearColumn` / `clearAll` semantics on file-defined (`fromFile = true`) sheets.
 */
internal class SheetFilterReplayLog {
    private var autoFilterEnabledManually: Boolean = false
    private var clearedAllAfterOpen: Boolean = false
    private var hadUserFilterEditOnFileSheet: Boolean = false
    private val clearedFileCols = LinkedHashSet<Int>()
    private val clearedColsWithForce = LinkedHashSet<Int>()
    private val columnCommands = LinkedHashMap<Int, String>()
    private var sortCommand: String? = null

    fun record(commandJson: String, postStateHasFilter: Boolean? = null, postStateFromFile: Boolean? = null) {
        val obj = try { org.json.JSONObject(commandJson) } catch (_: Exception) { return }
        when (obj.optString("op")) {
            "toggleAutoFilter" -> {
                if (postStateFromFile == true) {
                    clearedAllAfterOpen = true
                    hadUserFilterEditOnFileSheet = false
                    clearedFileCols.clear()
                    clearedColsWithForce.clear()
                    columnCommands.clear()
                    sortCommand = null
                } else {
                    autoFilterEnabledManually = postStateHasFilter ?: !autoFilterEnabledManually
                    clearedAllAfterOpen = false
                    hadUserFilterEditOnFileSheet = false
                    clearedFileCols.clear()
                    clearedColsWithForce.clear()
                    columnCommands.clear()
                    sortCommand = null
                }
            }
            "clearAll" -> {
                if (!autoFilterEnabledManually) clearedAllAfterOpen = true
                hadUserFilterEditOnFileSheet = false
                clearedFileCols.clear()
                clearedColsWithForce.clear()
                columnCommands.clear()
                sortCommand = null
            }
            "setColumnFilter", "setColumnCustomFilter" -> {
                val col = obj.optInt("col", -1)
                if (col >= 0) {
                    if (!clearedAllAfterOpen && !autoFilterEnabledManually) {
                        hadUserFilterEditOnFileSheet = true
                    }
                    columnCommands.remove(col)
                    columnCommands[col] = commandJson
                }
            }
            "clearColumn" -> {
                val col = obj.optInt("col", -1)
                if (col >= 0) {
                    val currentSortCol = sortCommand?.let {
                        try { org.json.JSONObject(it).optInt("col", -1) } catch (_: Exception) { -1 }
                    } ?: -1
                    if (currentSortCol == col) {
                        // On a file-defined autoFilter sheet that may have started with initialSortCol != col,
                        // clearing the newly-sorted column left the live sheet unsorted (sortCol = -1).
                        // Pin an explicit clear-sort command so recovery does not resurrect initialSortCol.
                        sortCommand = if (!clearedAllAfterOpen && !autoFilterEnabledManually) {
                            """{"op":"sort","col":-1}"""
                        } else {
                            null
                        }
                    }
                    val hadLiveUserFilterOnCol = columnCommands.remove(col) != null
                    if (!clearedAllAfterOpen && !autoFilterEnabledManually) {
                        clearedFileCols.add(col)
                        if (hadLiveUserFilterOnCol || hadUserFilterEditOnFileSheet) {
                            clearedColsWithForce.add(col)
                        }
                    }
                }
            }
            "sort" -> {
                val col = obj.optInt("col", -1)
                val cleared = col < 0 || obj.isNull("asc")
                if (cleared && (clearedAllAfterOpen || autoFilterEnabledManually)) {
                    sortCommand = null
                } else {
                    sortCommand = commandJson
                }
            }
        }
    }

    fun snapshot(): List<String> {
        val out = ArrayList<String>(clearedFileCols.size + columnCommands.size + 3)
        if (autoFilterEnabledManually) out.add("""{"op":"toggleAutoFilter"}""")
        if (clearedAllAfterOpen) out.add("""{"op":"clearAll"}""")
        for (col in clearedFileCols) {
            if (col in clearedColsWithForce) {
                out.add("""{"op":"clearColumn","col":$col,"forceUserModified":true}""")
            } else {
                out.add("""{"op":"clearColumn","col":$col}""")
            }
        }
        out.addAll(columnCommands.values)
        sortCommand?.let { out.add(it) }
        return out
    }
}
