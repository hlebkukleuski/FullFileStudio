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

import android.net.Uri
import android.os.ParcelFileDescriptor
import androidx.core.net.toUri
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.createSavedStateHandle
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import java.io.File
import java.util.Locale
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import me.hlebkukleuski.fullfilestudio.bootstrap.FirstLaunchEngineBootstrapper
import me.hlebkukleuski.fullfilestudio.core.engine.UnwrappableDocumentSession
import me.hlebkukleuski.fullfilestudio.core.media.MediaPlaybackSession
import me.hlebkukleuski.fullfilestudio.core.engine.DetectedFormat
import me.hlebkukleuski.fullfilestudio.core.engine.DocumentSession
import me.hlebkukleuski.fullfilestudio.core.engine.IIsolatedEngineService
import me.hlebkukleuski.fullfilestudio.di.AppContainer
import me.hlebkukleuski.fullfilestudio.service.MediaPlaybackController
import me.hlebkukleuski.fullfilestudio.ui.i18n.AppStrings
import me.hlebkukleuski.fullfilestudio.ui.i18n.stringsForLanguage

/**
 * Pure Unidirectional Data Flow (UDF) [ViewModel] without any `Application` reference.
 * Persists URI, active page, and active spreadsheet sheet across OS process death via [SavedStateHandle],
 * and coordinates isolated IPC rendering through [AppContainer] and [IsolatedRenderClient].
 */
class ReaderViewModel(
    private val savedStateHandle: SavedStateHandle,
    val container: AppContainer,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val mainDispatcher: CoroutineDispatcher = Dispatchers.Main
) : ViewModel(), ProxySessionHost {

    val bootstrapper: FirstLaunchEngineBootstrapper
        get() = container.bootstrapper

    private val intentResolver: DocumentIntentResolver
        get() = container.documentIntentResolver

    private val cleanupScope = CoroutineScope(SupervisorJob() + ioDispatcher)

    @Volatile
    var currentPersistedViewerState: PersistedViewerState = readPersistedViewerState(savedStateHandle)
        private set

    private val _uiState = MutableStateFlow(
        ReaderUiState(
            lastOpenedUri = savedStateHandle.get<String>(KEY_LAST_OPENED_URI)?.let(Uri::parse),
            viewerState = currentPersistedViewerState
        )
    )
    val uiState: StateFlow<ReaderUiState> = _uiState.asStateFlow()

    private val sessionHistoryStack = mutableListOf<SessionStateFrame>()
    private val virtualHexPfdLock = Any()
    private var lastVirtualHexPfd: ParcelFileDescriptor? = null
    private var openJob: Job? = null

    private val renderClient: IsolatedRenderClient = container.createIsolatedRenderClient {
        currentStrings().errorServiceTimeout
    }

    init {
        renderClient.setConnectionListener(
            object : IsolatedRenderClient.ConnectionListener {
                override fun onConnected(service: IIsolatedEngineService) {
                    val activeProxy = _uiState.value.currentSession as? ProxyDocumentSession
                    if (activeProxy != null) {
                        viewModelScope.launch(ioDispatcher) {
                            activeProxy.onServiceReconnected(service)
                        }
                    }
                }

                override fun onDisconnected() {
                    val activeProxy = _uiState.value.currentSession as? ProxyDocumentSession
                    activeProxy?.onServiceDisconnected()
                }
            }
        )
    }

    fun dispatch(action: ReaderUiAction) {
        when (action) {
            is ReaderUiAction.OpenUri -> openUriWithSafeFallback(action.uri, action.password, isRestoring = false)
            is ReaderUiAction.OpenArchiveEntry -> openVirtualFileFromArchive(action.entryName)
            is ReaderUiAction.OpenHexFallback -> openHexFallback(action.uri)
            ReaderUiAction.NavigateBack -> popSessionHistory()
            ReaderUiAction.DismissError -> dismissStructuredError()
            is ReaderUiAction.AttachCompanionTree -> attachCompanionTree(action.treeUri)
            ReaderUiAction.DismissMissingCompanions -> {
                _uiState.update { it.copy(missingCompanionResources = emptyList()) }
            }
            is ReaderUiAction.PageChanged -> updateSavedPageIndex(action.pageIndex)
            is ReaderUiAction.SheetChanged -> updateSavedSheetIndex(action.sheetIndex)
            is ReaderUiAction.SyncViewerState -> updatePersistedViewerState(action.viewerState, action.sourceSession)
        }
    }

    /**
     * Persists settled [PersistedViewerState] deltas into [SavedStateHandle] without emitting
     * a new [ReaderUiState] while an active [DocumentSession] is open — preventing root
     * `ReaderRootScreen` recompositions on viewport pan/zoom/page/search updates.
     */
    private fun updatePersistedViewerState(
        raw: PersistedViewerState,
        sourceSession: DocumentSession? = null
    ) {
        if (sourceSession != null && sourceSession !== _uiState.value.currentSession) {
            return
        }
        val sanitized = raw.copy(
            pageIndex = raw.pageIndex.coerceAtLeast(0),
            sheetIndex = raw.sheetIndex.coerceAtLeast(0),
            zoomScale = raw.zoomScale.coerceIn(0.2f, 40.0f),
            orbitPitch = raw.orbitPitch.coerceIn(-89f, 89f),
            orbitPanX = raw.orbitPanX.coerceIn(-60f, 60f),
            orbitPanY = raw.orbitPanY.coerceIn(-60f, 60f),
            reflowFontScale = raw.reflowFontScale.coerceIn(0.5f, 3.5f),
            htmlZoomPercent = raw.htmlZoomPercent.coerceIn(50, 300)
        )
        val prev = currentPersistedViewerState
        if (sanitized == prev) return
        currentPersistedViewerState = sanitized
        writePersistedViewerStateDiff(savedStateHandle, prev, sanitized)
        if (_uiState.value.currentSession == null) {
            _uiState.update { state ->
                if (state.viewerState == sanitized) state else state.copy(viewerState = sanitized)
            }
        }
    }

    private fun updateSavedPageIndex(pageIndex: Int) {
        val safePage = pageIndex.coerceAtLeast(0)
        updatePersistedViewerState(currentPersistedViewerState.copy(pageIndex = safePage))
    }

    private fun updateSavedSheetIndex(sheetIndex: Int) {
        val safeSheet = sheetIndex.coerceAtLeast(0)
        updatePersistedViewerState(currentPersistedViewerState.copy(sheetIndex = safeSheet))
    }

    internal fun currentStrings(): AppStrings =
        stringsForLanguage(bootstrapper.settingsManager.language.value)

    override fun serviceReconnectingMessage(): String = currentStrings().errorServiceReconnecting

    override fun peekIsolatedService(): IIsolatedEngineService? = renderClient.peekService()

    override suspend fun getIsolatedService(): IIsolatedEngineService = renderClient.getService()

    override fun launchInScope(block: suspend CoroutineScope.() -> Unit) {
        viewModelScope.launch(ioDispatcher, block = block)
    }

    override fun launchImmediateMain(block: suspend CoroutineScope.() -> Unit) {
        viewModelScope.launch(mainDispatcher, block = block)
    }

    override fun dupVirtualHexBackupPfd(): ParcelFileDescriptor? {
        return try {
            synchronized(virtualHexPfdLock) {
                lastVirtualHexPfd?.let { ParcelFileDescriptor.dup(it.fileDescriptor) }
            }
        } catch (_: Throwable) {
            null
        }
    }

    override fun updateActiveSessionId(newId: Int) {
        _uiState.update { it.copy(activeSessionId = newId) }
    }

    fun ensureServiceBound() {
        renderClient.ensureBound()
    }

    fun unbindServiceSafely() {
        renderClient.unbindSafely()
    }

    fun restoreSavedPendingState(fallbackUri: Uri? = null) {
        val candidateUri = savedStateHandle.get<String>(KEY_LAST_OPENED_URI)?.let(Uri::parse) ?: fallbackUri
        if (candidateUri != null &&
            candidateUri.scheme != "virtual" &&
            _uiState.value.currentSession == null &&
            openJob?.isActive != true
        ) {
            openUriWithSafeFallback(candidateUri, password = null, isRestoring = true)
        }
    }

    fun dismissStructuredError() {
        _uiState.update { it.copy(structuredError = null, pendingUri = null) }
    }

    private fun closeSessionAsync(session: DocumentSession?) {
        if (session == null) return
        cleanupScope.launch {
            try { session.close() } catch (_: Throwable) {}
        }
    }

    suspend fun exportCurrentFileForShare(): me.hlebkukleuski.fullfilestudio.clipboard.FileClipboardExporter.ExportedFile? =
        withContext(ioDispatcher) {
            val state = _uiState.value
            val currentMediaUri = if (state.currentSession is UnwrappableDocumentSession) {
                var cur: DocumentSession? = state.currentSession
                while (cur is UnwrappableDocumentSession) cur = cur.delegateSession
                if (cur is MediaPlaybackSession) {
                    MediaPlaybackController.currentQueueItemUri()?.let { it.toUri() }
                } else null
            } else if (state.currentSession is MediaPlaybackSession) {
                MediaPlaybackController.currentQueueItemUri()?.let { it.toUri() }
            } else null
            val uri = currentMediaUri ?: state.lastOpenedUri ?: return@withContext null
            val exporter = container.fileClipboardExporter
            val name = try {
                if (uri.scheme == "virtual") {
                    Uri.decode(uri.toString().removePrefix("virtual://")).substringAfterLast('/').trim()
                } else {
                    intentResolver.extractDisplayName(uri)
                }
            } catch (_: Throwable) { "" }.ifBlank { "file" }
            val proxy = state.currentSession as? ProxyDocumentSession
            val fallbackExt = proxy?.extension?.takeIf { it.isNotBlank() }
            // Always prefer the already-validated open descriptor to avoid TOCTOU URI re-opening
            val ownedDup = proxy?.dupHostPfd()
            if (ownedDup != null) {
                ownedDup.use { pfd ->
                    return@withContext exporter.exportFileForShare(uri, name, fallbackExt, virtualDescriptor = pfd)
                }
            }
            if (uri.scheme == "virtual") {
                val backupDup = dupVirtualHexBackupPfd() ?: return@withContext null
                backupDup.use { pfd ->
                    return@withContext exporter.exportFileForShare(uri, name, fallbackExt, virtualDescriptor = pfd)
                }
            }
            val validatedPfd = try { openPfd(uri) } catch (_: Throwable) { null } ?: return@withContext null
            validatedPfd.use { pfd ->
                exporter.exportFileForShare(uri, name, fallbackExt, virtualDescriptor = pfd)
            }
        }

    fun currentDocumentDisplayName(): String {
        val uri = _uiState.value.lastOpenedUri ?: return ""
        return try {
            if (uri.scheme == "virtual") {
                Uri.decode(uri.toString().removePrefix("virtual://")).substringAfterLast('/').trim()
            } else {
                intentResolver.extractDisplayName(uri).trim()
            }
        } catch (_: Throwable) {
            ""
        }
    }

    suspend fun copyLargeTextToClipboard(text: String): Boolean {
        val exported = withContext(ioDispatcher) {
            val uri = _uiState.value.lastOpenedUri
            val name = uri?.let { try { intentResolver.extractDisplayName(it) } catch (_: Throwable) { "" } }.orEmpty().ifBlank { "document" }
            container.fileClipboardExporter.exportLargeText(name, text)
        } ?: return false
        return withContext(mainDispatcher) {
            container.fileClipboardExporter.setUriClip(exported.uri, exported.displayName)
        }
    }

    private fun replaceVirtualHexPfd(newPfd: ParcelFileDescriptor?) {
        val old = synchronized(virtualHexPfdLock) {
            val prev = lastVirtualHexPfd
            lastVirtualHexPfd = newPfd
            prev
        }
        if (old != null && old != newPfd) {
            try { old.close() } catch (_: Throwable) {}
        }
        _uiState.update { it.copy(hasVirtualHexBackup = newPfd != null) }
    }

    fun popSessionHistory() {
        openJob?.cancel()
        val current = _uiState.value.currentSession
        if (sessionHistoryStack.isNotEmpty()) {
            val lastFrame = sessionHistoryStack.removeAt(sessionHistoryStack.lastIndex)
            if (current != null && current != lastFrame.session) {
                closeSessionAsync(current)
            }
            currentPersistedViewerState = lastFrame.viewerState
            writePersistedViewerState(savedStateHandle, lastFrame.viewerState)
            val restoredUri = lastFrame.lastOpenedUri
            if (restoredUri != null && !restoredUri.scheme.equals("virtual", ignoreCase = true)) {
                savedStateHandle[KEY_LAST_OPENED_URI] = restoredUri.toString()
            }
            _uiState.update {
                it.copy(
                    currentSession = lastFrame.session,
                    isArchiveSession = lastFrame.isArchive,
                    archiveEntries = lastFrame.archiveEntries,
                    activeSessionId = lastFrame.activeSessionId,
                    lastOpenedUri = restoredUri ?: it.lastOpenedUri,
                    hasSessionHistory = sessionHistoryStack.isNotEmpty(),
                    missingCompanionResources = emptyList(),
                    viewerState = lastFrame.viewerState
                )
            }
        } else {
            closeSessionAsync(current)
            savedStateHandle[KEY_LAST_OPENED_URI] = null
            val cleared = PersistedViewerState()
            currentPersistedViewerState = cleared
            writePersistedViewerState(savedStateHandle, cleared)
            _uiState.update {
                it.copy(
                    currentSession = null,
                    isArchiveSession = false,
                    archiveEntries = emptyList(),
                    activeSessionId = -1,
                    hasSessionHistory = false,
                    lastOpenedUri = null,
                    missingCompanionResources = emptyList(),
                    viewerState = cleared
                )
            }
        }
    }

    override fun openPfd(uri: Uri): ParcelFileDescriptor? {
        return intentResolver.openSeekableDescriptor(
            uri = uri,
            virtualDupProvider = ::dupVirtualHexBackupPfd,
            bufferingErrorPrefix = currentStrings().errorBufferingStreamPrefix,
            onBufferingProgress = { progress ->
                val normalizedProgress = if (progress < 0f) 0.5f else progress.coerceIn(0f, 1f)
                viewModelScope.launch(mainDispatcher) {
                    if (progress < 1.0f) {
                        _uiState.update {
                            it.copy(isBufferingFile = true, bufferingProgress = normalizedProgress)
                        }
                    } else {
                        _uiState.update {
                            it.copy(isBufferingFile = false, bufferingProgress = 1.0f)
                        }
                    }
                }
            }
        )
    }

    private fun resolveLocalCompanionResources(uri: Uri, proxy: DocumentSession): List<String> {
        val missing = try { proxy.getMissingResources() } catch (_: Throwable) { emptyList() }
        if (missing.isEmpty()) return emptyList()

        var anyProvided = false
        if (uri.scheme.equals("file", ignoreCase = true)) {
            val basePath = uri.path
            if (!basePath.isNullOrEmpty()) {
                val baseFile = File(basePath)
                val parentDir = baseFile.parentFile
                val canonicalParent = try { parentDir?.canonicalPath } catch (_: Throwable) { null }
                for (ref in missing) {
                    val cleanRef = ref.trim().replace('\\', '/')
                    if (cleanRef.split('/').any { it == ".." }) continue
                    val candidateFile = when {
                        cleanRef == "-wal" || cleanRef == "-shm" -> File("$basePath$cleanRef")
                        parentDir != null -> {
                            val rel = File(parentDir, cleanRef.trimStart('/'))
                            if (rel.isFile) rel else File(parentDir, cleanRef.substringAfterLast('/'))
                        }
                        else -> null
                    } ?: continue
                    val canonicalCandidate = try { candidateFile.canonicalPath } catch (_: Throwable) { continue }
                    if (canonicalParent == null || !canonicalCandidate.startsWith("$canonicalParent/")) continue
                    if (!candidateFile.isFile || !candidateFile.canRead()) continue
                    val compUri = Uri.fromFile(candidateFile)
                    val ok = try {
                        intentResolver.validateUriSecurity(compUri)
                        val compPfd = intentResolver.openSeekableDescriptor(
                            uri = compUri,
                            virtualDupProvider = { null },
                            bufferingErrorPrefix = "",
                            onBufferingProgress = {}
                        )
                        compPfd?.use { proxy.provideResource(ref, it.fileDescriptor) } ?: false
                    } catch (_: Throwable) {
                        false
                    }
                    if (ok) anyProvided = true
                }
            }
        } else if (uri.scheme.equals("content", ignoreCase = true)) {
            val baseDisplayName = intentResolver.extractDisplayName(uri)
            for (ref in missing) {
                val compPfd = try {
                    intentResolver.findPersistedTreeCompanionPfd(uri, baseDisplayName, ref)
                } catch (_: Throwable) {
                    null
                } ?: continue
                val ok = try {
                    compPfd.use { proxy.provideResource(ref, it.fileDescriptor) }
                } catch (_: Throwable) {
                    false
                }
                if (ok) anyProvided = true
            }
        }

        if (anyProvided) {
            try { proxy.applyProvidedResources() } catch (_: Throwable) {}
        }
        return try { proxy.getMissingResources() } catch (_: Throwable) { emptyList() }
    }

    private fun attachCompanionTree(treeUri: Uri) {
        val activeSession = _uiState.value.currentSession ?: return
        val targetUri = _uiState.value.lastOpenedUri ?: return
        viewModelScope.launch(ioDispatcher) {
            val missing = try { activeSession.getMissingResources() } catch (_: Throwable) { emptyList() }
            if (missing.isEmpty()) {
                withContext(mainDispatcher) {
                    _uiState.update { it.copy(missingCompanionResources = emptyList()) }
                }
                return@launch
            }
            val baseDisplayName = intentResolver.extractDisplayName(targetUri)
            var anyProvided = false
            for (ref in missing) {
                val compPfd = try {
                    intentResolver.resolveTreeCompanionPfd(treeUri, baseDisplayName, ref)
                } catch (_: Throwable) {
                    null
                } ?: continue
                val ok = try {
                    compPfd.use { activeSession.provideResource(ref, it.fileDescriptor) }
                } catch (_: Throwable) {
                    false
                }
                if (ok) anyProvided = true
            }
            if (anyProvided) {
                try { activeSession.applyProvidedResources() } catch (_: Throwable) {}
            }
            val remaining = try { activeSession.getMissingResources() } catch (_: Throwable) { emptyList() }
            withContext(mainDispatcher) {
                _uiState.update { it.copy(missingCompanionResources = remaining) }
            }
        }
    }

    fun openUriWithSafeFallback(uri: Uri, password: String? = null, isRestoring: Boolean = false) {
        // Only allow internal `virtual://` URIs when retrying a password on the already-staged pendingUri
        if (uri.scheme.equals("virtual", ignoreCase = true)) {
            val pendingMatches = !password.isNullOrEmpty() && uri == _uiState.value.pendingUri
            if (!pendingMatches) {
                replaceVirtualHexPfd(null)
                val str = currentStrings()
                _uiState.update {
                    it.copy(
                        structuredError = StructuredUiError(
                            category = UiErrorCategory.ACCESS_OR_SECURITY,
                            message = str.errorDescriptorAccess,
                            allowHexFallback = false
                        )
                    )
                }
                return
            }
            val cleanName = Uri.decode(uri.toString().removePrefix("virtual://"))
            if (_uiState.value.isArchiveSession && _uiState.value.activeSessionId >= 0 && cleanName.isNotBlank()) {
                openVirtualFileFromArchive(cleanName, password)
                return
            }
        }
        openJob?.cancel()
        val prevSession = _uiState.value.currentSession
        closeSessionAsync(prevSession)
        sessionHistoryStack.forEach { closeSessionAsync(it.session) }
        sessionHistoryStack.clear()
        if (!uri.scheme.equals("virtual", ignoreCase = true)) {
            replaceVirtualHexPfd(null)
            savedStateHandle[KEY_LAST_OPENED_URI] = uri.toString()
        }
        val targetViewerState = if (isRestoring) currentPersistedViewerState else PersistedViewerState()
        val targetSheet = targetViewerState.sheetIndex
        currentPersistedViewerState = targetViewerState
        if (!isRestoring) {
            writePersistedViewerState(savedStateHandle, targetViewerState)
        }

        _uiState.update {
            it.copy(
                currentSession = null,
                isArchiveSession = false,
                archiveEntries = emptyList(),
                activeSessionId = -1,
                hasSessionHistory = false,
                pendingUri = uri,
                lastOpenedUri = uri,
                structuredError = null,
                missingCompanionResources = emptyList(),
                viewerState = targetViewerState
            )
        }

        openJob = viewModelScope.launch(ioDispatcher) {
            var openedRemoteSessionId = -1
            var createdSession: DocumentSession? = null
            try {
                // Validate URI security BEFORE querying ContentResolver metadata via extractExtension
                if (!uri.scheme.equals("virtual", ignoreCase = true)) {
                    intentResolver.validateUriSecurity(uri)
                }
                val pfd = openPfd(uri)
                val ext = if (pfd != null) intentResolver.extractExtension(uri) else ""
                if (pfd == null) {
                    val str = currentStrings()
                    withContext(mainDispatcher) {
                        _uiState.update {
                            it.copy(
                                isBufferingFile = false,
                                structuredError = StructuredUiError(
                                    category = UiErrorCategory.ACCESS_OR_SECURITY,
                                    message = str.errorDescriptorAccess,
                                    allowHexFallback = false
                                )
                            )
                        }
                    }
                    return@launch
                }

                pfd.use {
                    withContext(mainDispatcher) {
                        _uiState.update { state -> state.copy(isBufferingFile = false) }
                    }

                    val hexBackupDup = try { ParcelFileDescriptor.dup(pfd.fileDescriptor) } catch (_: Throwable) { null }
                    if (hexBackupDup != null) {
                        replaceVirtualHexPfd(hexBackupDup)
                    }

                    val rawExt = ext.lowercase(Locale.ROOT).trim()
                    val (probedFormat, sig) = ReaderHostProbe.probeHostMediaCandidate(pfd.fileDescriptor, rawExt)
                    val hostExt = rawExt.ifEmpty {
                        when (probedFormat) {
                            DetectedFormat.MP4 -> "mp4"
                            DetectedFormat.MP3 -> "mp3"
                            else -> ""
                        }
                    }
                    val isMedia = container.isHostMediaFormat(probedFormat, hostExt, sig)
                    var isRealArchive = false
                    var newEntries: List<String> = emptyList()
                    var remainingCompanions: List<String> = emptyList()

                    val session: DocumentSession? = if (isMedia) {
                        container.createHostMediaSession(
                            uri = uri,
                            sourcePfd = pfd,
                            effectiveExt = hostExt,
                            allowMediaReuse = true
                        )
                    } else {
                        val str = currentStrings()
                        val svc = withTimeoutOrNull(8.seconds) { getIsolatedService() }
                            ?: throw IllegalStateException(str.errorServiceTimeout)

                        val detachedDupPfd = ParcelFileDescriptor.dup(pfd.fileDescriptor)
                        val sessionId = if (!password.isNullOrEmpty()) {
                            svc.openSessionWithPassword(detachedDupPfd, rawExt, password)
                        } else {
                            svc.openSession(detachedDupPfd, rawExt)
                        }

                        if (sessionId >= 0) {
                            try { detachedDupPfd.close() } catch (_: Exception) {}
                            openedRemoteSessionId = sessionId
                            coroutineContext.ensureActive()
                            val resolvedExt = try { svc.getResolvedExtension(sessionId) } catch (_: Exception) { "" }
                                .ifEmpty { rawExt }
                            val is3d = try { svc.is3dSession(sessionId) } catch (_: Exception) { false }
                            val arcRes = try { svc.isArchiveSession(sessionId) } catch (_: Exception) { false }
                            isRealArchive = arcRes

                            newEntries = if (isRealArchive) {
                                try { svc.getArchiveEntries(sessionId).toList() } catch (_: Exception) { emptyList() }
                            } else emptyList()

                            val hostDupPfd = try { ParcelFileDescriptor.dup(pfd.fileDescriptor) } catch (_: Throwable) { null }
                            ProxyDocumentSession(
                                controller = this@ReaderViewModel,
                                sessionId = sessionId,
                                uri = uri,
                                extension = resolvedExt,
                                is3dContent = is3d,
                                hostPfd = hostDupPfd,
                                sessionPassword = password
                            ).also { proxy ->
                                remainingCompanions = resolveLocalCompanionResources(uri, proxy)
                            }
                        } else {
                            try { detachedDupPfd.close() } catch (_: Exception) {}
                            null
                        }
                    }

                    createdSession = session
                    coroutineContext.ensureActive()

                    if (session != null) {
                        if (isRestoring && targetSheet > 0) {
                            try { session.setActiveSheetIndex(targetSheet) } catch (_: Throwable) {}
                        }
                        val immediateError = session.getLastError()
                        withContext(mainDispatcher) {
                            if (immediateError != null && (!isRealArchive || newEntries.isEmpty())) {
                                val classified = ReaderHostProbe.classifyError(immediateError, hasReadableDescriptor = true)
                                if (!classified.allowHexFallback) {
                                    replaceVirtualHexPfd(null)
                                }
                                closeSessionAsync(session)
                                createdSession = null
                                openedRemoteSessionId = -1
                                _uiState.update { state ->
                                    state.copy(
                                        isArchiveSession = false,
                                        archiveEntries = emptyList(),
                                        structuredError = classified
                                    )
                                }
                            } else {
                                if (session.isCopyRestricted) {
                                    replaceVirtualHexPfd(null)
                                }
                                _uiState.update { state ->
                                    state.copy(
                                        activeSessionId = openedRemoteSessionId,
                                        isArchiveSession = isRealArchive,
                                        archiveEntries = newEntries,
                                        pendingUri = null,
                                        missingCompanionResources = remainingCompanions,
                                        currentSession = session
                                    )
                                }
                                createdSession = null
                                openedRemoteSessionId = -1
                            }
                        }
                    } else {
                        val str = currentStrings()
                        withContext(mainDispatcher) {
                            _uiState.update { state ->
                                state.copy(
                                    structuredError = StructuredUiError(
                                        category = UiErrorCategory.FORMAT_STRUCTURE,
                                        message = str.errorCorruptedOrUnsupported,
                                        allowHexFallback = true
                                    )
                                )
                            }
                        }
                    }
                }
            } catch (e: CancellationException) {
                withContext(mainDispatcher) {
                    _uiState.update { state -> state.copy(isBufferingFile = false) }
                }
                createdSession?.let { closeSessionAsync(it) }
                if (createdSession == null && openedRemoteSessionId >= 0) {
                    cleanupScope.launch {
                        try { renderClient.peekService()?.closeSession(openedRemoteSessionId) } catch (_: Throwable) {}
                    }
                }
                throw e
            } catch (e: Exception) {
                withContext(mainDispatcher) {
                    _uiState.update { state -> state.copy(isBufferingFile = false) }
                }
                createdSession?.let { closeSessionAsync(it) }
                if (createdSession == null && openedRemoteSessionId >= 0) {
                    cleanupScope.launch {
                        try { renderClient.peekService()?.closeSession(openedRemoteSessionId) } catch (_: Throwable) {}
                    }
                }
                val str = currentStrings()
                val rawErr = e.message ?: e.localizedMessage ?: ""
                val isStructuredErr = rawErr.startsWith("DRM_PROTECTED") ||
                    rawErr.startsWith("SECURITY_EXECUTABLE") ||
                    rawErr.startsWith("SECURITY_THREAT") ||
                    rawErr.startsWith("UNSUPPORTED_ENCRYPTION") ||
                    rawErr.startsWith("PASSWORD_REQUIRED") ||
                    rawErr.startsWith("CORRUPTED_PDF")
                val hasBackupPfd = lastVirtualHexPfd != null && e !is SecurityException
                val classified = ReaderHostProbe.classifyError(
                    rawMessage = if (isStructuredErr) rawErr else "${str.errorFileReadPrefix}: ${rawErr.ifBlank { str.errorCorruptedOrUnsupported }}",
                    hasReadableDescriptor = hasBackupPfd
                )
                if (e is SecurityException || !classified.allowHexFallback) {
                    replaceVirtualHexPfd(null)
                }
                withContext(mainDispatcher) {
                    _uiState.update { state ->
                        state.copy(structuredError = classified)
                    }
                }
            }
        }
    }

    private fun extractCleanArchiveEntryName(entryName: String): String {
        return entryName.replace(DocumentIntentResolver.ARCHIVE_SIZE_SUFFIX_REGEX, "").trim()
    }

    private fun resolveArchiveCompanions(svc: IIsolatedEngineService, archiveId: Int, entry: String, proxy: DocumentSession) {
        val entries = try { svc.getArchiveEntries(archiveId)?.map { extractCleanArchiveEntryName(it) } } catch (_: Throwable) { null } ?: return
        val byPath = entries.associateBy { it.trimStart('/').lowercase(Locale.ROOT) }
        val byBase = entries.groupBy { it.substringAfterLast('/').lowercase(Locale.ROOT) }
        val dir = entry.substringBeforeLast('/', "")
        fun join(ref: String): String {
            val parts = ArrayList<String>()
            val combined = if (ref.startsWith("/")) ref else if (dir.isEmpty()) ref else "$dir/$ref"
            for (seg in combined.replace('\\', '/').split('/')) {
                when (seg) {
                    "", "." -> {}
                    ".." -> if (parts.isNotEmpty()) parts.removeAt(parts.size - 1)
                    else -> parts.add(seg)
                }
            }
            return parts.joinToString("/").lowercase(Locale.ROOT)
        }
        val tried = HashSet<String>()
        val cleanLowerEntry = entry.trimStart('/').lowercase(Locale.ROOT)
        repeat(8) {
            val missing = try { proxy.getMissingResources() } catch (_: Throwable) { emptyList() }
            var provided = false
            for (ref in missing) {
                if (!tried.add(ref)) continue
                val hit = if (ref == "-wal") {
                    byPath["$cleanLowerEntry-wal"] ?: byBase["${entry.substringAfterLast('/').lowercase(Locale.ROOT)}-wal"]?.firstOrNull()
                } else {
                    byPath[join(ref)] ?: byBase[ref.substringAfterLast('/').lowercase(Locale.ROOT)]?.firstOrNull()
                } ?: continue
                val vfd = try { svc.openVirtualFile(archiveId, hit) } catch (_: Throwable) { null } ?: continue
                vfd.use { if (proxy.provideResource(ref, it.fileDescriptor)) provided = true }
            }
            if (!provided) return
            proxy.applyProvidedResources()
        }
    }

    fun openVirtualFileFromArchive(entryName: String, password: String? = null) {
        val parentSessionId = _uiState.value.activeSessionId
        if (parentSessionId < 0) return
        openJob?.cancel()
        openJob = viewModelScope.launch(ioDispatcher) {
            var openedRemoteSessionId = -1
            var createdSession: DocumentSession? = null
            try {
                val str = currentStrings()
                val svc = withTimeoutOrNull(8.seconds) { getIsolatedService() }
                    ?: throw IllegalStateException(str.errorServiceTimeout)
                val cleanName = extractCleanArchiveEntryName(entryName)
                val vFd = svc.openVirtualFile(parentSessionId, cleanName)

                if (vFd == null) {
                    val parentErr = try { svc.getLastError(parentSessionId) } catch (_: Throwable) { null }
                    val classified = if (!parentErr.isNullOrBlank()) {
                        ReaderHostProbe.classifyError(parentErr, hasReadableDescriptor = false)
                    } else {
                        StructuredUiError(
                            category = UiErrorCategory.FORMAT_STRUCTURE,
                            message = "${str.errorArchiveExtractFailed}: «$cleanName».",
                            allowHexFallback = false
                        )
                    }
                    withContext(mainDispatcher) {
                        _uiState.update { state -> state.copy(structuredError = classified) }
                    }
                    return@launch
                }

                vFd.use { pfd ->
                    val hexBackupPfd = try { ParcelFileDescriptor.dup(pfd.fileDescriptor) } catch (_: Throwable) { null }
                    replaceVirtualHexPfd(hexBackupPfd)
                    val virtualUri = "virtual://${Uri.encode(cleanName)}".toUri()

                    val fileNameOnly = cleanName.substringAfterLast('/')
                    val rawExt = intentResolver.extractExtensionFromFileName(fileNameOnly).lowercase(Locale.ROOT).trim()
                    val (probedFormat, sig) = ReaderHostProbe.probeHostMediaCandidate(pfd.fileDescriptor, rawExt)
                    val hostExt = rawExt.ifEmpty {
                        when (probedFormat) {
                            DetectedFormat.MP4 -> "mp4"
                            DetectedFormat.MP3 -> "mp3"
                            else -> ""
                        }
                    }
                    val isMedia = container.isHostMediaFormat(probedFormat, hostExt, sig)

                    if (isMedia) {
                        val queueDup = try { ParcelFileDescriptor.dup(pfd.fileDescriptor) } catch (_: Throwable) { null }
                        MediaPlaybackController.registerArchiveQueueItem(
                            uri = virtualUri.toString(),
                            title = fileNameOnly,
                            pfd = queueDup,
                            extensionHint = hostExt
                        )
                        val mediaSession = container.createHostMediaSession(
                            uri = virtualUri,
                            sourcePfd = pfd,
                            effectiveExt = hostExt,
                            allowMediaReuse = false
                        )
                        createdSession = mediaSession
                        val mediaErr = mediaSession.getLastError()
                        coroutineContext.ensureActive()
                        withContext(mainDispatcher) {
                            if (!mediaErr.isNullOrBlank()) {
                                val classified = ReaderHostProbe.classifyError(mediaErr, hasReadableDescriptor = hexBackupPfd != null)
                                if (!classified.allowHexFallback) {
                                    replaceVirtualHexPfd(null)
                                }
                                closeSessionAsync(mediaSession)
                                createdSession = null
                                _uiState.update { state ->
                                    state.copy(
                                        pendingUri = virtualUri,
                                        structuredError = classified
                                    )
                                }
                            } else {
                                val snap = _uiState.value
                                val curr = snap.currentSession
                                if (curr != null) {
                                    sessionHistoryStack.add(
                                        SessionStateFrame(
                                            session = curr,
                                            isArchive = snap.isArchiveSession,
                                            archiveEntries = snap.archiveEntries,
                                            activeSessionId = parentSessionId,
                                            viewerState = currentPersistedViewerState,
                                            lastOpenedUri = snap.lastOpenedUri
                                        )
                                    )
                                }
                                val resetViewer = PersistedViewerState()
                                currentPersistedViewerState = resetViewer
                                writePersistedViewerState(savedStateHandle, resetViewer)
                                _uiState.update { state ->
                                    state.copy(
                                        lastOpenedUri = virtualUri,
                                        pendingUri = null,
                                        isArchiveSession = false,
                                        archiveEntries = emptyList(),
                                        activeSessionId = -1,
                                        currentSession = mediaSession,
                                        hasSessionHistory = sessionHistoryStack.isNotEmpty(),
                                        viewerState = resetViewer
                                    )
                                }
                                createdSession = null
                            }
                        }
                    } else {
                        val newSessionId = ParcelFileDescriptor.dup(pfd.fileDescriptor).use { detachedDupPfd ->
                            if (!password.isNullOrEmpty()) {
                                svc.openSessionWithPassword(detachedDupPfd, rawExt, password)
                            } else {
                                svc.openSession(detachedDupPfd, rawExt)
                            }
                        }

                        if (newSessionId >= 0) {
                            openedRemoteSessionId = newSessionId
                            coroutineContext.ensureActive()
                            val resolvedExt = try { svc.getResolvedExtension(newSessionId) } catch (_: Exception) { "" }
                                .ifEmpty { rawExt }
                            val is3d = try { svc.is3dSession(newSessionId) } catch (_: Exception) { false }
                            val arcRes = try { svc.isArchiveSession(newSessionId) } catch (_: Exception) { false }
                            val newEntries = if (arcRes) {
                                try { svc.getArchiveEntries(newSessionId).toList() } catch (_: Exception) { emptyList() }
                            } else emptyList()

                            val hostDupPfd = try { ParcelFileDescriptor.dup(pfd.fileDescriptor) } catch (_: Throwable) { null }
                            val proxy = ProxyDocumentSession(
                                controller = this@ReaderViewModel,
                                sessionId = newSessionId,
                                uri = virtualUri,
                                extension = resolvedExt,
                                is3dContent = is3d,
                                hostPfd = hostDupPfd,
                                sessionPassword = password
                            )
                            createdSession = proxy
                            if (is3d || resolvedExt in SQLITE_COMPANION_EXTENSIONS) {
                                resolveArchiveCompanions(svc, parentSessionId, cleanName, proxy)
                            }
                            val err = proxy.getLastError()
                            coroutineContext.ensureActive()

                            withContext(mainDispatcher) {
                                if (err != null && (!arcRes || newEntries.isEmpty())) {
                                    val classified = ReaderHostProbe.classifyError(err, hasReadableDescriptor = hexBackupPfd != null)
                                    if (!classified.allowHexFallback && classified.category != UiErrorCategory.PASSWORD_REQUIRED) {
                                        replaceVirtualHexPfd(null)
                                    }
                                    closeSessionAsync(proxy)
                                    createdSession = null
                                    openedRemoteSessionId = -1
                                    _uiState.update { state ->
                                        state.copy(
                                            pendingUri = virtualUri,
                                            structuredError = classified
                                        )
                                    }
                                } else {
                                    if (proxy.isCopyRestricted) {
                                        replaceVirtualHexPfd(null)
                                    }
                                    val snap = _uiState.value
                                    val curr = snap.currentSession
                                    if (curr != null) {
                                        sessionHistoryStack.add(
                                            SessionStateFrame(
                                                session = curr,
                                                isArchive = snap.isArchiveSession,
                                                archiveEntries = snap.archiveEntries,
                                                activeSessionId = parentSessionId,
                                                viewerState = currentPersistedViewerState,
                                                lastOpenedUri = snap.lastOpenedUri
                                            )
                                        )
                                    }
                                    val resetViewer = PersistedViewerState()
                                    currentPersistedViewerState = resetViewer
                                    writePersistedViewerState(savedStateHandle, resetViewer)
                                    _uiState.update { state ->
                                        state.copy(
                                            lastOpenedUri = virtualUri,
                                            pendingUri = null,
                                            isArchiveSession = arcRes,
                                            archiveEntries = newEntries,
                                            activeSessionId = newSessionId,
                                            currentSession = proxy,
                                            hasSessionHistory = sessionHistoryStack.isNotEmpty(),
                                            viewerState = resetViewer
                                        )
                                    }
                                    createdSession = null
                                    openedRemoteSessionId = -1
                                }
                            }
                        } else {
                            withContext(mainDispatcher) {
                                _uiState.update { state ->
                                    state.copy(
                                        pendingUri = virtualUri,
                                        structuredError = StructuredUiError(
                                            category = UiErrorCategory.FORMAT_STRUCTURE,
                                            message = "${str.errorNestedFileOpenFailed}: «$cleanName».",
                                            allowHexFallback = hexBackupPfd != null
                                        )
                                    )
                                }
                            }
                        }
                    }
                }
            } catch (e: CancellationException) {
                createdSession?.let { closeSessionAsync(it) }
                if (createdSession == null && openedRemoteSessionId >= 0) {
                    cleanupScope.launch {
                        try { renderClient.peekService()?.closeSession(openedRemoteSessionId) } catch (_: Throwable) {}
                    }
                }
                throw e
            } catch (e: Exception) {
                createdSession?.let { closeSessionAsync(it) }
                if (createdSession == null && openedRemoteSessionId >= 0) {
                    cleanupScope.launch {
                        try { renderClient.peekService()?.closeSession(openedRemoteSessionId) } catch (_: Throwable) {}
                    }
                }
                val str = currentStrings()
                val rawErr = e.message ?: e.localizedMessage ?: ""
                val classified = if (rawErr.startsWith("DRM_PROTECTED") ||
                    rawErr.startsWith("SECURITY_EXECUTABLE") ||
                    rawErr.startsWith("UNSUPPORTED_ENCRYPTION") ||
                    rawErr.startsWith("PASSWORD_REQUIRED")
                ) {
                    replaceVirtualHexPfd(null)
                    ReaderHostProbe.classifyError(rawErr, hasReadableDescriptor = false)
                } else {
                    ReaderHostProbe.classifyError("${str.errorArchiveReadPrefix}: $rawErr", hasReadableDescriptor = lastVirtualHexPfd != null)
                }
                withContext(mainDispatcher) {
                    _uiState.update { state -> state.copy(structuredError = classified) }
                }
            }
        }
    }

    fun openHexFallback(uri: Uri) {
        openJob?.cancel()
        openJob = viewModelScope.launch(ioDispatcher) {
            var openedRemoteSessionId = -1
            var hexSession: DocumentSession? = null
            try {
                val sourcePfd: ParcelFileDescriptor? = dupVirtualHexBackupPfd() ?: if (uri.scheme != "virtual") {
                    try { openPfd(uri) } catch (_: Throwable) { null }
                } else null

                if (sourcePfd == null) {
                    val str = currentStrings()
                    withContext(mainDispatcher) {
                        _uiState.update { state ->
                            state.copy(
                                structuredError = StructuredUiError(
                                    category = UiErrorCategory.ACCESS_OR_SECURITY,
                                    message = str.errorHexOpenFailed,
                                    allowHexFallback = false
                                )
                            )
                        }
                    }
                    return@launch
                }

                sourcePfd.use { pfd ->
                    val svc = withTimeoutOrNull(8.seconds) { getIsolatedService() }
                    if (svc != null) {
                        val ipcDup = ParcelFileDescriptor.dup(pfd.fileDescriptor)
                        val sessionId = svc.openSession(ipcDup, "hex")
                        if (sessionId >= 0) {
                            try { ipcDup.close() } catch (_: Exception) {}
                            openedRemoteSessionId = sessionId
                            val hostDup = try { ParcelFileDescriptor.dup(pfd.fileDescriptor) } catch (_: Throwable) { null }
                            hexSession = ProxyDocumentSession(
                                controller = this@ReaderViewModel,
                                sessionId = sessionId,
                                uri = uri,
                                extension = "hex",
                                is3dContent = false,
                                hostPfd = hostDup
                            )
                        } else {
                            try { ipcDup.close() } catch (_: Exception) {}
                        }
                    }

                    if (hexSession == null) {
                        val str = currentStrings()
                        withContext(mainDispatcher) {
                            _uiState.update { state ->
                                state.copy(
                                    structuredError = StructuredUiError(
                                        category = UiErrorCategory.ACCESS_OR_SECURITY,
                                        message = str.errorHexOpenFailed,
                                        allowHexFallback = false
                                    )
                                )
                            }
                        }
                        return@launch
                    }

                    val immediateHexErr = hexSession.getLastError()
                    if (!immediateHexErr.isNullOrBlank()) {
                        val classified = ReaderHostProbe.classifyError(immediateHexErr, hasReadableDescriptor = false)
                        closeSessionAsync(hexSession)
                        hexSession = null
                        openedRemoteSessionId = -1
                        replaceVirtualHexPfd(null)
                        withContext(mainDispatcher) {
                            _uiState.update { state -> state.copy(structuredError = classified) }
                        }
                        return@launch
                    }

                    coroutineContext.ensureActive()
                    withContext(mainDispatcher) {
                        val snap = _uiState.value
                        if (snap.isArchiveSession && snap.currentSession != null) {
                            sessionHistoryStack.add(
                                SessionStateFrame(
                                    session = snap.currentSession,
                                    isArchive = snap.isArchiveSession,
                                    archiveEntries = snap.archiveEntries,
                                    activeSessionId = snap.activeSessionId,
                                    viewerState = currentPersistedViewerState,
                                    lastOpenedUri = snap.lastOpenedUri
                                )
                            )
                        } else {
                            closeSessionAsync(snap.currentSession)
                        }
                        val resetViewer = PersistedViewerState()
                        currentPersistedViewerState = resetViewer
                        writePersistedViewerState(savedStateHandle, resetViewer)
                        _uiState.update { state ->
                            state.copy(
                                lastOpenedUri = uri,
                                pendingUri = null,
                                activeSessionId = if (openedRemoteSessionId >= 0) openedRemoteSessionId else state.activeSessionId,
                                isArchiveSession = false,
                                archiveEntries = emptyList(),
                                currentSession = hexSession,
                                hasSessionHistory = sessionHistoryStack.isNotEmpty(),
                                viewerState = resetViewer
                            )
                        }
                        hexSession = null
                        openedRemoteSessionId = -1
                    }
                }
            } catch (e: CancellationException) {
                hexSession?.let { closeSessionAsync(it) }
                if (hexSession == null && openedRemoteSessionId >= 0) {
                    cleanupScope.launch {
                        try { renderClient.peekService()?.closeSession(openedRemoteSessionId) } catch (_: Throwable) {}
                    }
                }
                throw e
            } catch (_: Exception) {
                hexSession?.let { closeSessionAsync(it) }
                if (hexSession == null && openedRemoteSessionId >= 0) {
                    cleanupScope.launch {
                        try { renderClient.peekService()?.closeSession(openedRemoteSessionId) } catch (_: Throwable) {}
                    }
                }
                val str = currentStrings()
                withContext(mainDispatcher) {
                    _uiState.update { state ->
                        state.copy(
                            structuredError = StructuredUiError(
                                category = UiErrorCategory.ACCESS_OR_SECURITY,
                                message = str.errorHexOpenFailed,
                                allowHexFallback = false
                            )
                        )
                    }
                }
            }
        }
    }

    fun releaseAllSessionsAndUnbind() {
        openJob?.cancel()
        val activeProxy = _uiState.value.currentSession as? ProxyDocumentSession
        activeProxy?.setSessionStateListener(null)

        closeSessionAsync(_uiState.value.currentSession)
        sessionHistoryStack.forEach { closeSessionAsync(it.session) }
        sessionHistoryStack.clear()
        replaceVirtualHexPfd(null)
        _uiState.update {
            it.copy(
                currentSession = null,
                isArchiveSession = false,
                archiveEntries = emptyList(),
                activeSessionId = -1,
                hasSessionHistory = false,
                missingCompanionResources = emptyList()
            )
        }
        unbindServiceSafely()
    }

    override fun onCleared() {
        renderClient.setConnectionListener(null)
        releaseAllSessionsAndUnbind()
    }

    companion object {
        private val SQLITE_COMPANION_EXTENSIONS = setOf("db", "db3", "s3db", "sl3", "sqlite", "sqlite3")
        const val KEY_LAST_OPENED_URI = "last_opened_uri"
        const val KEY_SAVED_PAGE_INDEX = "saved_page_index"
        const val KEY_SAVED_SHEET_INDEX = "saved_sheet_index"
        const val KEY_SAVED_ZOOM_SCALE = "saved_zoom_scale"
        const val KEY_SAVED_PAN_OFFSET_X = "saved_pan_offset_x"
        const val KEY_SAVED_PAN_OFFSET_Y = "saved_pan_offset_y"
        const val KEY_SAVED_ORBIT_YAW = "saved_orbit_yaw"
        const val KEY_SAVED_ORBIT_PITCH = "saved_orbit_pitch"
        const val KEY_SAVED_ORBIT_PAN_X = "saved_orbit_pan_x"
        const val KEY_SAVED_ORBIT_PAN_Y = "saved_orbit_pan_y"
        const val KEY_SAVED_ORBIT_IS_2D_MODE = "saved_orbit_is_2d_mode"
        const val KEY_SAVED_MODEL_COLOR_OVERRIDE = "saved_model_color_override"
        const val KEY_SAVED_REFLOW_FONT_SCALE = "saved_reflow_font_scale"
        const val KEY_SAVED_HTML_BROWSER_MODE = "saved_html_browser_mode"
        const val KEY_SAVED_HTML_ZOOM_PERCENT = "saved_html_zoom_percent"
        const val KEY_SAVED_SEARCH_VISIBLE = "saved_search_visible"
        const val KEY_SAVED_SEARCH_QUERY = "saved_search_query"

        private fun readPersistedViewerState(handle: SavedStateHandle): PersistedViewerState {
            return PersistedViewerState(
                pageIndex = (handle.get<Int>(KEY_SAVED_PAGE_INDEX) ?: 0).coerceAtLeast(0),
                sheetIndex = (handle.get<Int>(KEY_SAVED_SHEET_INDEX) ?: 0).coerceAtLeast(0),
                zoomScale = (handle.get<Float>(KEY_SAVED_ZOOM_SCALE) ?: 1f).coerceIn(0.2f, 40.0f),
                panOffsetX = handle.get<Float>(KEY_SAVED_PAN_OFFSET_X) ?: 0f,
                panOffsetY = handle.get<Float>(KEY_SAVED_PAN_OFFSET_Y) ?: 0f,
                orbitYaw = handle.get<Float>(KEY_SAVED_ORBIT_YAW) ?: 25f,
                orbitPitch = (handle.get<Float>(KEY_SAVED_ORBIT_PITCH) ?: -20f).coerceIn(-89f, 89f),
                orbitPanX = (handle.get<Float>(KEY_SAVED_ORBIT_PAN_X) ?: 0f).coerceIn(-60f, 60f),
                orbitPanY = (handle.get<Float>(KEY_SAVED_ORBIT_PAN_Y) ?: 0f).coerceIn(-60f, 60f),
                orbitIs2dMode = handle.get<Boolean>(KEY_SAVED_ORBIT_IS_2D_MODE),
                modelColorOverride = handle.get<Int>(KEY_SAVED_MODEL_COLOR_OVERRIDE) ?: 0,
                reflowFontScale = (handle.get<Float>(KEY_SAVED_REFLOW_FONT_SCALE) ?: 1f).coerceIn(0.5f, 3.5f),
                htmlBrowserMode = handle.get<Boolean>(KEY_SAVED_HTML_BROWSER_MODE),
                htmlZoomPercent = (handle.get<Int>(KEY_SAVED_HTML_ZOOM_PERCENT) ?: 100).coerceIn(50, 300),
                isSearchVisible = handle.get<Boolean>(KEY_SAVED_SEARCH_VISIBLE) ?: false,
                searchQuery = handle.get<String>(KEY_SAVED_SEARCH_QUERY) ?: ""
            )
        }

        private fun writePersistedViewerState(handle: SavedStateHandle, state: PersistedViewerState) {
            handle[KEY_SAVED_PAGE_INDEX] = state.pageIndex
            handle[KEY_SAVED_SHEET_INDEX] = state.sheetIndex
            handle[KEY_SAVED_ZOOM_SCALE] = state.zoomScale
            handle[KEY_SAVED_PAN_OFFSET_X] = state.panOffsetX
            handle[KEY_SAVED_PAN_OFFSET_Y] = state.panOffsetY
            handle[KEY_SAVED_ORBIT_YAW] = state.orbitYaw
            handle[KEY_SAVED_ORBIT_PITCH] = state.orbitPitch
            handle[KEY_SAVED_ORBIT_PAN_X] = state.orbitPanX
            handle[KEY_SAVED_ORBIT_PAN_Y] = state.orbitPanY
            handle[KEY_SAVED_ORBIT_IS_2D_MODE] = state.orbitIs2dMode
            handle[KEY_SAVED_MODEL_COLOR_OVERRIDE] = state.modelColorOverride
            handle[KEY_SAVED_REFLOW_FONT_SCALE] = state.reflowFontScale
            handle[KEY_SAVED_HTML_BROWSER_MODE] = state.htmlBrowserMode
            handle[KEY_SAVED_HTML_ZOOM_PERCENT] = state.htmlZoomPercent
            handle[KEY_SAVED_SEARCH_VISIBLE] = state.isSearchVisible
            handle[KEY_SAVED_SEARCH_QUERY] = state.searchQuery
        }

        private fun writePersistedViewerStateDiff(
            handle: SavedStateHandle,
            prev: PersistedViewerState,
            next: PersistedViewerState
        ) {
            if (prev.pageIndex != next.pageIndex) handle[KEY_SAVED_PAGE_INDEX] = next.pageIndex
            if (prev.sheetIndex != next.sheetIndex) handle[KEY_SAVED_SHEET_INDEX] = next.sheetIndex
            if (prev.zoomScale != next.zoomScale) handle[KEY_SAVED_ZOOM_SCALE] = next.zoomScale
            if (prev.panOffsetX != next.panOffsetX) handle[KEY_SAVED_PAN_OFFSET_X] = next.panOffsetX
            if (prev.panOffsetY != next.panOffsetY) handle[KEY_SAVED_PAN_OFFSET_Y] = next.panOffsetY
            if (prev.orbitYaw != next.orbitYaw) handle[KEY_SAVED_ORBIT_YAW] = next.orbitYaw
            if (prev.orbitPitch != next.orbitPitch) handle[KEY_SAVED_ORBIT_PITCH] = next.orbitPitch
            if (prev.orbitPanX != next.orbitPanX) handle[KEY_SAVED_ORBIT_PAN_X] = next.orbitPanX
            if (prev.orbitPanY != next.orbitPanY) handle[KEY_SAVED_ORBIT_PAN_Y] = next.orbitPanY
            if (prev.orbitIs2dMode != next.orbitIs2dMode) handle[KEY_SAVED_ORBIT_IS_2D_MODE] = next.orbitIs2dMode
            if (prev.modelColorOverride != next.modelColorOverride) handle[KEY_SAVED_MODEL_COLOR_OVERRIDE] = next.modelColorOverride
            if (prev.reflowFontScale != next.reflowFontScale) handle[KEY_SAVED_REFLOW_FONT_SCALE] = next.reflowFontScale
            if (prev.htmlBrowserMode != next.htmlBrowserMode) handle[KEY_SAVED_HTML_BROWSER_MODE] = next.htmlBrowserMode
            if (prev.htmlZoomPercent != next.htmlZoomPercent) handle[KEY_SAVED_HTML_ZOOM_PERCENT] = next.htmlZoomPercent
            if (prev.isSearchVisible != next.isSearchVisible) handle[KEY_SAVED_SEARCH_VISIBLE] = next.isSearchVisible
            if (prev.searchQuery != next.searchQuery) handle[KEY_SAVED_SEARCH_QUERY] = next.searchQuery
        }

        fun factory(container: AppContainer): ViewModelProvider.Factory = viewModelFactory {
            initializer {
                ReaderViewModel(
                    savedStateHandle = createSavedStateHandle(),
                    container = container
                )
            }
        }
    }
}
