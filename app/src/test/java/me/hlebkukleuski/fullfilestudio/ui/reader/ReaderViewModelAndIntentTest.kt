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

import android.content.Context
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.os.SharedMemory
import android.system.Os
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.test.core.app.ApplicationProvider
import java.io.File
import java.io.FileDescriptor
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import me.hlebkukleuski.fullfilestudio.FullFileStudioApp
import me.hlebkukleuski.fullfilestudio.bootstrap.FirstLaunchEngineBootstrapper
import me.hlebkukleuski.fullfilestudio.core.database.UniversalHexInspectorImpl
import me.hlebkukleuski.fullfilestudio.core.engine.DetectedFormat
import me.hlebkukleuski.fullfilestudio.core.engine.DocumentSession
import me.hlebkukleuski.fullfilestudio.core.engine.IIsolatedEngineService
import me.hlebkukleuski.fullfilestudio.core.engine.ISessionStateCallback
import me.hlebkukleuski.fullfilestudio.data.settings.AppSettingsManager
import me.hlebkukleuski.fullfilestudio.di.AppContainer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Verifies pure UDF [ReaderViewModel] behavior, full [PersistedViewerState] survival across
 * [SavedStateHandle] process death, [AppContainer] DI isolation, and [DocumentIntentResolver]
 * sandbox URI + non-blocking FIFO security boundaries.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class ReaderViewModelAndIntentTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private class FakeIsolatedEngineStub : IIsolatedEngineService.Stub() {
        private val nextId = AtomicInteger(10)
        val activeSheets = HashMap<Int, Int>()
        val archiveSessions = HashSet<Int>()
        val resolvedExtensions = HashMap<Int, String>()

        override fun openSession(pfd: ParcelFileDescriptor?, extension: String?): Int {
            pfd?.close()
            val id = nextId.getAndIncrement()
            activeSheets[id] = 0
            resolvedExtensions[id] = extension ?: ""
            if (extension == "zip") {
                archiveSessions.add(id)
            }
            return id
        }

        override fun openSessionWithPassword(pfd: ParcelFileDescriptor?, extension: String?, password: String?): Int {
            return openSession(pfd, extension)
        }

        override fun acquireTileArena(sessionId: Int, regionChannel: Boolean, minSlotBytes: Int): SharedMemory? = null

        override fun renderTileToArena(
            sessionId: Int,
            pageIndex: Int,
            tileX: Int,
            tileY: Int,
            zoomPermille: Int,
            width: Int,
            height: Int
        ): Int = -1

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
        ): Int = -1

        override fun renderTile(
            sessionId: Int,
            pageIndex: Int,
            tileX: Int,
            tileY: Int,
            zoomPermille: Int,
            width: Int,
            height: Int,
            sharedMemory: SharedMemory?
        ): Boolean = true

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
        ): Boolean = true

        override fun configureRenderOptions(
            sessionId: Int,
            isLightTheme: Boolean,
            localeOrdinal: Int,
            slideAnimationStep: Int,
            illustrationOnlyIndex: Int
        ) {}

        override fun search(sessionId: Int, query: String?, startPage: Int): Long = 0L

        override fun closeSession(sessionId: Int) {
            activeSheets.remove(sessionId)
            archiveSessions.remove(sessionId)
            resolvedExtensions.remove(sessionId)
        }

        override fun getPageCount(sessionId: Int): Int = 12
        override fun is3dSession(sessionId: Int): Boolean = false
        override fun getMeshSceneEncodedSize(sessionId: Int): Int = -1
        override fun exportMeshScene(sessionId: Int, sharedMemory: SharedMemory?): Boolean = false
        override fun getPageText(sessionId: Int, pageIndex: Int): String = "Page ${pageIndex + 1} content"
        override fun getDocumentWidth(sessionId: Int): Float = 1200f
        override fun getDocumentHeight(sessionId: Int): Float = 1600f
        override fun registerSessionStateCallback(sessionId: Int, callback: ISessionStateCallback?) {}
        var missingResourcesToReport: Array<String> = emptyArray()
        val providedResourceNames = ArrayList<String>()

        override fun getStateVersion(sessionId: Int): Long = if (activeSheets.containsKey(sessionId)) 1L else -1L
        override fun getLastError(sessionId: Int): String? = null
        override fun getMissingResources(sessionId: Int): Array<String> =
            missingResourcesToReport.filter { it !in providedResourceNames }.toTypedArray()
        override fun provideResource(sessionId: Int, name: String?, pfd: ParcelFileDescriptor?): Boolean {
            pfd?.close()
            if (name != null) providedResourceNames.add(name)
            return name != null
        }
        override fun applyProvidedResources(sessionId: Int): Boolean = providedResourceNames.isNotEmpty()
        override fun isArchiveSession(sessionId: Int): Boolean = archiveSessions.contains(sessionId)
        override fun getArchiveEntries(sessionId: Int): Array<String> = arrayOf("notes/report.txt (24 B)")
        override fun openVirtualFile(sessionId: Int, entryPath: String?): ParcelFileDescriptor? {
            val f = File.createTempFile("virtual_entry_", ".txt")
            f.deleteOnExit()
            f.writeBytes("Nested report body".toByteArray(StandardCharsets.UTF_8))
            return ParcelFileDescriptor.open(f, ParcelFileDescriptor.MODE_READ_ONLY)
        }
        override fun getSheetNames(sessionId: Int): Array<String> = arrayOf("Summary", "Q1", "Q2")
        override fun getActiveSheetIndex(sessionId: Int): Int = activeSheets[sessionId] ?: 0
        override fun setActiveSheetIndex(sessionId: Int, index: Int) {
            activeSheets[sessionId] = index
        }
        override fun getColumnWidths(sessionId: Int): FloatArray = floatArrayOf(120f, 180f)
        override fun getCellText(sessionId: Int, row: Int, col: Int): String = "R${row}C$col"
        override fun getSelectedRangeText(sessionId: Int, startRow: Int, startCol: Int, endRow: Int, endCol: Int): String = "R0C0"
        override fun getRowHeights(sessionId: Int): FloatArray = floatArrayOf(32f, 32f)
        override fun isCopyRestricted(sessionId: Int): Boolean = false
        override fun getResolvedExtension(sessionId: Int): String = resolvedExtensions[sessionId] ?: ""
        override fun probeMediaFile(pfd: ParcelFileDescriptor?, extensionHint: String?): String? {
            try { pfd?.close() } catch (_: Exception) {}
            return null
        }
        override fun parseAviIndexIsolated(pfd: ParcelFileDescriptor?): SharedMemory? {
            try { pfd?.close() } catch (_: Exception) {}
            return null
        }
        override fun extractSubtitlesIsolated(pfd: ParcelFileDescriptor?, extensionHint: String?): SharedMemory? {
            try { pfd?.close() } catch (_: Exception) {}
            return null
        }
        override fun parseExternalSubtitlesIsolated(pfd: ParcelFileDescriptor?, nameHint: String?): SharedMemory? {
            try { pfd?.close() } catch (_: Exception) {}
            return null
        }
        override fun exportPageTextSharedMemory(sessionId: Int, pageIndex: Int): SharedMemory? = null
        override fun releasePageTextSharedMemory(sessionId: Int) {}
        override fun getSheetFilterStateJson(sessionId: Int): String = ""
        override fun getSheetFilterColumnValuesJson(sessionId: Int, col: Int): String = ""
        override fun applySheetFilterCommand(sessionId: Int, commandJson: String?): Boolean = false
        override fun configure3dCamera(sessionId: Int, panX: Float, panY: Float, isOrtho2d: Boolean, modelColorOverride: Int) {}
        override fun get3dSceneCapabilities(sessionId: Int): Int = 0
        override fun decodeImageBlobIsolated(encodedBytes: SharedMemory?, maxDimension: Int): SharedMemory? {
            try { encodedBytes?.close() } catch (_: Throwable) {}
            return null
        }
    }

    private class FakeAppContainer(
        context: Context,
        private val stub: FakeIsolatedEngineStub
    ) : AppContainer {
        override val settingsManager = AppSettingsManager(context)
        override val bootstrapper = FirstLaunchEngineBootstrapper(context, settingsManager)
        override val documentIntentResolver = DocumentIntentResolver(context)
        override val standaloneUpdateManager = me.hlebkukleuski.fullfilestudio.StandaloneUpdateManager(
            context,
            kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.SupervisorJob())
        )
        override val supportState = me.hlebkukleuski.fullfilestudio.data.support.SupportStateRepository(context)
        override val supportGateway = me.hlebkukleuski.fullfilestudio.support.FlavorSupportGateway(context, supportState)
        override val fileClipboardExporter = me.hlebkukleuski.fullfilestudio.clipboard.FileClipboardExporter(context)
        override val linkOpener = me.hlebkukleuski.fullfilestudio.browser.FlavorLinkOpener()

        override fun createIsolatedRenderClient(timeoutMessageProvider: () -> String): IsolatedRenderClient {
            return object : IsolatedRenderClient {
                override fun setConnectionListener(listener: IsolatedRenderClient.ConnectionListener?) {}
                override fun peekService(): IIsolatedEngineService = stub
                override suspend fun getService(): IIsolatedEngineService = stub
                override fun ensureBound() {}
                override fun unbindSafely() {}
            }
        }

        override fun isHostMediaFormat(
            format: DetectedFormat,
            effectiveExt: String,
            headerSignature: ByteArray
        ): Boolean = false

        override fun createHostMediaSession(
            uri: Uri,
            sourcePfd: ParcelFileDescriptor,
            effectiveExt: String,
            allowMediaReuse: Boolean
        ): DocumentSession {
            throw UnsupportedOperationException("All test formats route through FakeIsolatedEngineStub")
        }

        override fun createLocalHexSession(fd: FileDescriptor): DocumentSession {
            return UniversalHexInspectorImpl().createSession(fd)
        }
    }

    @Test
    fun readerViewModelIsPureViewModelWithoutAndroidViewModelCoupling() {
        assertTrue(ViewModel::class.java.isAssignableFrom(ReaderViewModel::class.java))
        assertFalse(
            "ReaderViewModel must extend pure ViewModel, not AndroidViewModel",
            AndroidViewModel::class.java.isAssignableFrom(ReaderViewModel::class.java)
        )
    }

    @Test
    fun udfActionsAndSavedStateHandleRestoreFullViewerStateAcrossProcessDeath() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val stub = FakeIsolatedEngineStub()
        val container = FakeAppContainer(context, stub)

        val csvFile = tempFolder.newFile("financials.csv")
        csvFile.writeBytes("quarter,revenue\nQ1,125000\nQ2,148000\n".toByteArray(StandardCharsets.UTF_8))
        val fileUri = Uri.fromFile(csvFile)

        val initialHandle = SavedStateHandle()
        val vm1 = ReaderViewModel(
            savedStateHandle = initialHandle,
            container = container,
            ioDispatcher = Dispatchers.Unconfined,
            mainDispatcher = Dispatchers.Unconfined
        )

        vm1.dispatch(ReaderUiAction.OpenUri(fileUri))
        val openedState = withTimeout(5_000L) {
            vm1.uiState.first { it.currentSession != null }
        }
        assertNotNull(openedState.currentSession)
        assertEquals(0, openedState.savedPageIndex)
        assertEquals(0, openedState.savedSheetIndex)

        val richState = PersistedViewerState(
            pageIndex = 7,
            sheetIndex = 2,
            zoomScale = 24.5f,
            panOffsetX = -180f,
            panOffsetY = -95f,
            orbitYaw = 142f,
            orbitPitch = -35f,
            orbitPanX = 0.65f,
            orbitPanY = -0.35f,
            orbitIs2dMode = true,
            modelColorOverride = 0xFF2563EB.toInt(),
            reflowFontScale = 1.45f,
            htmlBrowserMode = false,
            htmlZoomPercent = 130,
            isSearchVisible = true,
            searchQuery = "Q2"
        )
        val stateBeforeSync = vm1.uiState.value
        for (frame in 1..60) {
            vm1.dispatch(
                ReaderUiAction.SyncViewerState(
                    richState.copy(panOffsetX = -frame.toFloat(), panOffsetY = -frame * 0.5f)
                )
            )
        }
        vm1.dispatch(ReaderUiAction.SyncViewerState(richState))
        assertTrue(
            "SyncViewerState while session is open must NEVER re-emit root ReaderUiState (0 root recompositions)",
            vm1.uiState.value === stateBeforeSync
        )
        assertEquals(richState, vm1.currentPersistedViewerState)

        assertEquals(fileUri.toString(), initialHandle.get<String>(ReaderViewModel.KEY_LAST_OPENED_URI))
        assertEquals(7, initialHandle.get<Int>(ReaderViewModel.KEY_SAVED_PAGE_INDEX))
        assertEquals(2, initialHandle.get<Int>(ReaderViewModel.KEY_SAVED_SHEET_INDEX))
        assertEquals(24.5f, initialHandle.get<Float>(ReaderViewModel.KEY_SAVED_ZOOM_SCALE)!!, 0.001f)
        assertEquals(142f, initialHandle.get<Float>(ReaderViewModel.KEY_SAVED_ORBIT_YAW)!!, 0.001f)
        assertEquals(0.65f, initialHandle.get<Float>(ReaderViewModel.KEY_SAVED_ORBIT_PAN_X)!!, 0.001f)
        assertEquals(-0.35f, initialHandle.get<Float>(ReaderViewModel.KEY_SAVED_ORBIT_PAN_Y)!!, 0.001f)
        assertEquals(true, initialHandle.get<Boolean>(ReaderViewModel.KEY_SAVED_ORBIT_IS_2D_MODE))
        assertEquals(0xFF2563EB.toInt(), initialHandle.get<Int>(ReaderViewModel.KEY_SAVED_MODEL_COLOR_OVERRIDE))
        assertEquals("Q2", initialHandle.get<String>(ReaderViewModel.KEY_SAVED_SEARCH_QUERY))
        vm1.releaseAllSessionsAndUnbind()

        val persistedMap = initialHandle.keys().associateWith { key -> initialHandle.get<Any?>(key) }
        val recreatedHandle = SavedStateHandle(persistedMap)
        val vm2 = ReaderViewModel(
            savedStateHandle = recreatedHandle,
            container = container,
            ioDispatcher = Dispatchers.Unconfined,
            mainDispatcher = Dispatchers.Unconfined
        )

        assertEquals(richState, vm2.uiState.value.viewerState)

        vm2.restoreSavedPendingState()
        val restoredState = withTimeout(5_000L) {
            vm2.uiState.first { it.currentSession != null }
        }
        assertEquals(fileUri, restoredState.lastOpenedUri)
        assertEquals(richState, restoredState.viewerState)
        assertEquals(2, restoredState.currentSession!!.getActiveSheetIndex())
        vm2.releaseAllSessionsAndUnbind()
    }

    @Test
    fun navigateBackPopsArchiveHistoryAndClearsSavedUriAtRoot() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val stub = FakeIsolatedEngineStub()
        val container = FakeAppContainer(context, stub)

        val zipFile = tempFolder.newFile("bundle.zip")
        zipFile.writeBytes(byteArrayOf(0x50, 0x4B, 0x05, 0x06) + ByteArray(18))
        val zipUri = Uri.fromFile(zipFile)

        val handle = SavedStateHandle()
        val vm = ReaderViewModel(
            savedStateHandle = handle,
            container = container,
            ioDispatcher = Dispatchers.Unconfined,
            mainDispatcher = Dispatchers.Unconfined
        )

        vm.dispatch(ReaderUiAction.OpenUri(zipUri))
        withTimeout(5_000L) {
            vm.uiState.first { it.currentSession != null && it.isArchiveSession }
        }
        assertTrue(vm.uiState.value.isArchiveSession)
        assertEquals(listOf("notes/report.txt (24 B)"), vm.uiState.value.archiveEntries)

        vm.dispatch(ReaderUiAction.OpenArchiveEntry("notes/report.txt (24 B)"))
        withTimeout(5_000L) {
            vm.uiState.first { !it.isArchiveSession && it.hasSessionHistory }
        }
        assertTrue(vm.uiState.value.hasSessionHistory)

        vm.dispatch(ReaderUiAction.NavigateBack)
        assertTrue(vm.uiState.value.isArchiveSession)
        assertFalse(vm.uiState.value.hasSessionHistory)
        assertEquals("Navigating back from nested archive entry must restore parent archive URI", zipUri, vm.uiState.value.lastOpenedUri)

        vm.dispatch(ReaderUiAction.NavigateBack)
        assertNull(vm.uiState.value.currentSession)
        assertNull(handle.get<String>(ReaderViewModel.KEY_LAST_OPENED_URI))
    }

    @Test
    fun staleSyncViewerStateFromPreviousSessionDoesNotBleedIntoNextFile() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val stub = FakeIsolatedEngineStub()
        val container = FakeAppContainer(context, stub)

        val fileA = tempFolder.newFile("first_doc.pdf").apply {
            writeBytes(byteArrayOf('%'.code.toByte(), 'P'.code.toByte(), 'D'.code.toByte(), 'F'.code.toByte(), '-'.code.toByte()))
        }
        val fileB = tempFolder.newFile("second_doc.pdf").apply {
            writeBytes(byteArrayOf('%'.code.toByte(), 'P'.code.toByte(), 'D'.code.toByte(), 'F'.code.toByte(), '-'.code.toByte()))
        }
        val handle = SavedStateHandle()
        val vm = ReaderViewModel(
            savedStateHandle = handle,
            container = container,
            ioDispatcher = Dispatchers.Unconfined,
            mainDispatcher = Dispatchers.Unconfined
        )

        vm.dispatch(ReaderUiAction.OpenUri(Uri.fromFile(fileA)))
        val sessionA = withTimeout(5_000L) {
            vm.uiState.first { it.currentSession != null }.currentSession!!
        }
        val dirtyStateA = PersistedViewerState(
            pageIndex = 4,
            isSearchVisible = true,
            searchQuery = "BetaReceipt"
        )
        vm.dispatch(ReaderUiAction.SyncViewerState(dirtyStateA, sessionA))
        assertEquals("BetaReceipt", vm.currentPersistedViewerState.searchQuery)

        // Switching to file B resets viewer state; simulated delayed onDispose flush from session A must be ignored.
        vm.dispatch(ReaderUiAction.OpenUri(Uri.fromFile(fileB)))
        val sessionB = withTimeout(5_000L) {
            vm.uiState.first { it.currentSession != null && it.currentSession !== sessionA }.currentSession!!
        }
        assertFalse(vm.currentPersistedViewerState.isSearchVisible)
        assertEquals("", vm.currentPersistedViewerState.searchQuery)

        vm.dispatch(ReaderUiAction.SyncViewerState(dirtyStateA, sourceSession = sessionA))
        assertFalse(
            "Stale SyncViewerState from disposed previous session must not re-enable search on new file",
            vm.currentPersistedViewerState.isSearchVisible
        )
        assertEquals("", vm.currentPersistedViewerState.searchQuery)
        assertEquals(0, vm.currentPersistedViewerState.pageIndex)

        val freshStateB = PersistedViewerState(pageIndex = 2, isSearchVisible = true, searchQuery = "Gamma")
        vm.dispatch(ReaderUiAction.SyncViewerState(freshStateB, sourceSession = sessionB))
        assertEquals("Gamma", vm.currentPersistedViewerState.searchQuery)
        vm.releaseAllSessionsAndUnbind()
    }

    @Test
    fun documentIntentResolverBlocksInternalAppStorageSymlinksAndPrivateFileProvider() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val resolver = DocumentIntentResolver(context)

        val blockedUris = mutableListOf(
            Uri.parse("file:///data/data/${context.packageName}/shared_prefs/fullfilestudio_ui_prefs.xml"),
            Uri.parse("file:///data/user/0/${context.packageName}/databases/secret.db"),
            Uri.parse("file:///proc/self/cmdline"),
            Uri.parse("content://${context.packageName}.fileprovider/updates/fullfilestudio-update.apk"),
            Uri.parse("content://${context.packageName}.clipboard/clipboard_exports/secret.pdf"),
            Uri.parse("content://0@${context.packageName}.fileprovider/updates/fullfilestudio-update.apk"),
            Uri.parse("content://10@${context.packageName}.clipboard/clipboard_exports/secret.pdf")
        )

        // SEC-3: External intents with virtual:// scheme must be rejected by extractIncomingIntentUri
        val virtualIntent = android.content.Intent(android.content.Intent.ACTION_VIEW, Uri.parse("virtual://pwn.hex"))
        assertNull("External virtual:// intent must be dropped", DocumentIntentResolver.extractIncomingIntentUri(virtualIntent))
        val contentIntent = android.content.Intent(android.content.Intent.ACTION_VIEW, Uri.parse("content://com.example.docs/1"))
        assertNotNull("Valid content:// intent must pass", DocumentIntentResolver.extractIncomingIntentUri(contentIntent))

        val secretInternalFile = File(context.applicationInfo.dataDir, "internal_token.txt").apply {
            parentFile?.mkdirs()
            writeText("TOP_SECRET")
        }
        val externalSymlink = File(tempFolder.root, "innocent_readme.txt")
        val symlinkCreated = try {
            Files.createSymbolicLink(externalSymlink.toPath(), secretInternalFile.toPath())
            true
        } catch (_: Throwable) {
            false
        }
        if (symlinkCreated) {
            blockedUris.add(Uri.fromFile(externalSymlink))
        }

        for (uri in blockedUris) {
            var threwSecurity = false
            try {
                resolver.validateUriSecurity(uri)
            } catch (_: SecurityException) {
                threwSecurity = true
            }
            assertTrue("Expected SecurityException for blocked URI: $uri", threwSecurity)
        }

        val stub = FakeIsolatedEngineStub()
        val vm = ReaderViewModel(
            savedStateHandle = SavedStateHandle(),
            container = FakeAppContainer(context, stub),
            ioDispatcher = Dispatchers.Unconfined,
            mainDispatcher = Dispatchers.Unconfined
        )
        vm.dispatch(ReaderUiAction.OpenUri(blockedUris.first()))
        val err = withTimeout(5_000L) {
            vm.uiState.first { it.structuredError != null }.structuredError!!
        }
        assertEquals(UiErrorCategory.ACCESS_OR_SECURITY, err.category)
        assertFalse("Internal storage security errors must never allow HEX fallback", err.allowHexFallback)
    }

    @Test(timeout = 3_000L)
    fun namedPipeFifoFileUriIsRejectedNonBlockingWithoutHangingOpen() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val resolver = DocumentIntentResolver(context)
        val fifoFile = File(tempFolder.root, "trap_pipe.pdf")

        val fifoCreated = try {
            Os.mkfifo(fifoFile.absolutePath, 384 /* 0600 */)
            fifoFile.exists()
        } catch (_: Throwable) {
            try {
                val proc = ProcessBuilder("mkfifo", fifoFile.absolutePath).start()
                proc.waitFor(2, TimeUnit.SECONDS) && proc.exitValue() == 0 && fifoFile.exists()
            } catch (_: Throwable) {
                false
            }
        }
        if (!fifoCreated) return

        var threwSecurity = false
        try {
            val pfd = resolver.openSeekableDescriptor(
                uri = Uri.fromFile(fifoFile),
                virtualDupProvider = { null },
                bufferingErrorPrefix = "Buffer error",
                onBufferingProgress = {}
            )
            pfd?.close()
        } catch (_: SecurityException) {
            threwSecurity = true
        }
        assertTrue("Named pipe (FIFO) without a writer must be rejected via O_NONBLOCK + fstat immediately", threwSecurity)
    }

    @Test
    fun fullFileStudioAppInitializesDiContainerCleanly() {
        val app = ApplicationProvider.getApplicationContext<Context>() as FullFileStudioApp
        assertTrue(app.isContainerInitialized)
        assertNotNull(app.container.settingsManager)
        assertNotNull(app.container.bootstrapper)
        assertNotNull(app.container.documentIntentResolver)
    }

    @Test
    fun companionResourceResolutionDiscoversLocalSidecarsAndSurfacesRemainingMissing() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val stub = FakeIsolatedEngineStub().apply {
            missingResourcesToReport = arrayOf("-wal", "absent.bin")
        }
        val dir = tempFolder.newFolder("db_bundle")
        val dbFile = File(dir, "main.sqlite").apply { writeBytes("SQLite format 3\u0000".toByteArray(StandardCharsets.US_ASCII)) }
        File(dir, "main.sqlite-wal").apply { writeBytes(byteArrayOf(0x37, 0x7F, 0x06, 0x82.toByte())) }

        val vm = ReaderViewModel(
            savedStateHandle = SavedStateHandle(),
            container = FakeAppContainer(context, stub),
            ioDispatcher = Dispatchers.Unconfined,
            mainDispatcher = Dispatchers.Unconfined
        )
        vm.dispatch(ReaderUiAction.OpenUri(Uri.fromFile(dbFile)))
        val state = withTimeout(5_000L) {
            vm.uiState.first { it.currentSession != null }
        }
        assertTrue("Local -wal companion must be resolved and provided", "-wal" in stub.providedResourceNames)
        assertEquals(listOf("absent.bin"), state.missingCompanionResources)
        vm.releaseAllSessionsAndUnbind()
    }
}
