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

package me.hlebkukleuski.fullfilestudio.di

import me.hlebkukleuski.fullfilestudio.data.support.SupportStateRepository
import android.content.Context
import android.net.Uri
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.os.SharedMemory
import androidx.compose.runtime.Stable
import java.io.FileDescriptor
import java.lang.ref.WeakReference
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import me.hlebkukleuski.fullfilestudio.FullFileStudioApp
import me.hlebkukleuski.fullfilestudio.StandaloneUpdateManager
import me.hlebkukleuski.fullfilestudio.bootstrap.FirstLaunchEngineBootstrapper
import me.hlebkukleuski.fullfilestudio.browser.FlavorLinkOpener
import me.hlebkukleuski.fullfilestudio.browser.LinkOpener
import me.hlebkukleuski.fullfilestudio.clipboard.FileClipboardExporter
import me.hlebkukleuski.fullfilestudio.core.database.UniversalHexInspectorImpl
import me.hlebkukleuski.fullfilestudio.core.engine.DetectedFormat
import me.hlebkukleuski.fullfilestudio.core.engine.DocumentSession
import me.hlebkukleuski.fullfilestudio.core.engine.IIsolatedEngineService
import me.hlebkukleuski.fullfilestudio.core.engine.UnwrappableDocumentSession
import me.hlebkukleuski.fullfilestudio.core.media.IsolatedMediaBridge
import me.hlebkukleuski.fullfilestudio.core.media.IsolatedMediaBridgeRegistry
import me.hlebkukleuski.fullfilestudio.core.media.MediaEngineImpl
import me.hlebkukleuski.fullfilestudio.core.media.MediaPlaybackSession
import me.hlebkukleuski.fullfilestudio.data.settings.AppSettingsManager
import me.hlebkukleuski.fullfilestudio.service.MediaPlaybackController
import me.hlebkukleuski.fullfilestudio.support.AppSupportGateway
import me.hlebkukleuski.fullfilestudio.support.FlavorSupportGateway
import me.hlebkukleuski.fullfilestudio.ui.reader.AndroidIsolatedRenderClient
import me.hlebkukleuski.fullfilestudio.ui.reader.DocumentIntentResolver
import me.hlebkukleuski.fullfilestudio.ui.reader.IsolatedRenderClient

@Stable
interface AppContainer {
    val settingsManager: AppSettingsManager
    val bootstrapper: FirstLaunchEngineBootstrapper
    val documentIntentResolver: DocumentIntentResolver
    val standaloneUpdateManager: StandaloneUpdateManager
    val supportState: SupportStateRepository
    val supportGateway: AppSupportGateway
    val fileClipboardExporter: FileClipboardExporter
    val linkOpener: LinkOpener

    fun createIsolatedRenderClient(timeoutMessageProvider: () -> String): IsolatedRenderClient

    fun isHostMediaFormat(
        format: DetectedFormat,
        effectiveExt: String,
        headerSignature: ByteArray
    ): Boolean

    fun createHostMediaSession(
        uri: Uri,
        sourcePfd: ParcelFileDescriptor,
        effectiveExt: String,
        allowMediaReuse: Boolean
    ): DocumentSession

    fun createLocalHexSession(fd: FileDescriptor): DocumentSession
}

class DefaultAppContainer(context: Context) : AppContainer {
    private val appContext: Context = context.applicationContext ?: context
    private val appScope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    private val mediaEngine: MediaEngineImpl = MediaEngineImpl()
    private val hexInspector: UniversalHexInspectorImpl = UniversalHexInspectorImpl()
    private val activeRenderClientRef = AtomicReference<WeakReference<IsolatedRenderClient>?>(null)

    init {
        IsolatedMediaBridgeRegistry.bridge = createIsolatedMediaBridge()
    }

    override val settingsManager: AppSettingsManager = AppSettingsManager(appContext)
    override val bootstrapper: FirstLaunchEngineBootstrapper = FirstLaunchEngineBootstrapper(
        context = appContext,
        settingsManager = settingsManager
    )
    override val fileClipboardExporter: FileClipboardExporter = FileClipboardExporter(appContext)
    override val linkOpener: LinkOpener = FlavorLinkOpener()
    override val documentIntentResolver: DocumentIntentResolver = DocumentIntentResolver(appContext)
    override val standaloneUpdateManager: StandaloneUpdateManager = StandaloneUpdateManager(
        appContext = appContext,
        scope = appScope
    )
    override val supportState: SupportStateRepository = SupportStateRepository(appContext)
    override val supportGateway: AppSupportGateway = FlavorSupportGateway(appContext, supportState)

    override fun createIsolatedRenderClient(timeoutMessageProvider: () -> String): IsolatedRenderClient {
        val client = AndroidIsolatedRenderClient(
            appContext = appContext,
            timeoutMessageProvider = timeoutMessageProvider
        )
        activeRenderClientRef.set(WeakReference(client))
        return client
    }

    private inline fun <T> withMediaBridgeService(block: (IIsolatedEngineService) -> T?): T? {
        val activeClient = activeRenderClientRef.get()?.get()
        if (activeClient != null) {
            val activeSvc = activeClient.peekService() ?: if (Looper.myLooper() != Looper.getMainLooper()) {
                try {
                    activeClient.ensureBound()
                    runBlocking { withTimeoutOrNull(2500L) { activeClient.getService() } }
                } catch (ce: CancellationException) {
                    throw ce
                } catch (_: Exception) {
                    null
                }
            } else {
                null
            }
            if (activeSvc != null) return block(activeSvc)
        }
        if (Looper.myLooper() == Looper.getMainLooper()) return null
        val transientClient = AndroidIsolatedRenderClient(appContext) { "Render service timed out" }
        return try {
            transientClient.ensureBound()
            val svc = runBlocking {
                withTimeoutOrNull(2500L) { transientClient.getService() }
            } ?: return null
            block(svc)
        } catch (ce: CancellationException) {
            throw ce
        } catch (_: Exception) {
            null
        } finally {
            try { transientClient.unbindSafely() } catch (_: Throwable) {}
        }
    }

    private fun readAndCloseSharedMemory(sm: SharedMemory?): ByteArray? {
        if (sm == null) return null
        return try {
            val size = sm.size
            if (size <= 0) null else {
                val buf = sm.mapReadOnly()
                try {
                    val out = ByteArray(size)
                    buf.get(out)
                    if (out.size == 1 && out[0] == 0x00.toByte()) ByteArray(0) else out
                } finally {
                    SharedMemory.unmap(buf)
                }
            }
        } catch (_: Exception) {
            null
        } finally {
            try { sm.close() } catch (_: Exception) {}
        }
    }

    private fun createIsolatedMediaBridge(): IsolatedMediaBridge = object : IsolatedMediaBridge {
        override fun probeMediaFormat(fd: FileDescriptor, extensionHint: String): String? {
            return withMediaBridgeService { svc ->
                val dup = try { ParcelFileDescriptor.dup(fd) } catch (_: Exception) { null } ?: return@withMediaBridgeService null
                try {
                    dup.use { svc.probeMediaFile(it, extensionHint) }
                } catch (_: Exception) {
                    null
                }
            }
        }

        override fun parseAviIndex(fd: FileDescriptor): ByteArray? {
            return withMediaBridgeService { svc ->
                val dup = try { ParcelFileDescriptor.dup(fd) } catch (_: Exception) { null } ?: return@withMediaBridgeService null
                try {
                    dup.use { readAndCloseSharedMemory(svc.parseAviIndexIsolated(it)) }
                } catch (_: Exception) {
                    null
                }
            }
        }

        override fun extractEmbeddedSubtitles(fd: FileDescriptor, extensionHint: String): ByteArray? {
            return withMediaBridgeService { svc ->
                val dup = try { ParcelFileDescriptor.dup(fd) } catch (_: Exception) { null } ?: return@withMediaBridgeService null
                try {
                    dup.use { readAndCloseSharedMemory(svc.extractSubtitlesIsolated(it, extensionHint)) }
                } catch (_: Exception) {
                    null
                }
            }
        }

        override fun parseExternalSubtitles(fd: FileDescriptor, nameHint: String): ByteArray? {
            return withMediaBridgeService { svc ->
                val dup = try { ParcelFileDescriptor.dup(fd) } catch (_: Exception) { null } ?: return@withMediaBridgeService null
                try {
                    dup.use { readAndCloseSharedMemory(svc.parseExternalSubtitlesIsolated(it, nameHint)) }
                } catch (_: Exception) {
                    null
                }
            }
        }
    }

    override fun isHostMediaFormat(
        format: DetectedFormat,
        effectiveExt: String,
        headerSignature: ByteArray
    ): Boolean {
        val isGraphicFormat = format in setOf(
            DetectedFormat.PNG, DetectedFormat.JPEG, DetectedFormat.WEBP,
            DetectedFormat.GIF, DetectedFormat.BMP, DetectedFormat.TIFF,
            DetectedFormat.HEIC, DetectedFormat.AVIF, DetectedFormat.SVG, DetectedFormat.SVGZ
        )
        return !isGraphicFormat && (
            format in setOf(DetectedFormat.MP4, DetectedFormat.MP3) ||
                mediaEngine.canHandle(headerSignature, effectiveExt)
            )
    }

    override fun createHostMediaSession(
        uri: Uri,
        sourcePfd: ParcelFileDescriptor,
        effectiveExt: String,
        allowMediaReuse: Boolean
    ): DocumentSession {
        val reused = if (allowMediaReuse) {
            MediaPlaybackController.sessionForUri(uri.toString())
        } else {
            null
        }
        val underlyingSession = reused ?: mediaEngine.createSession(sourcePfd.fileDescriptor, effectiveExt).also { session ->
            if (allowMediaReuse || uri.scheme == "virtual") {
                (session as? MediaPlaybackSession)?.sourceUri = uri.toString()
            }
        }
        return object : UnwrappableDocumentSession, DocumentSession by underlyingSession {
            override val delegateSession: DocumentSession
                get() = underlyingSession

            override fun close() {
                val media = underlyingSession as? MediaPlaybackSession
                if (media == null || !MediaPlaybackController.releaseFromUi(media)) {
                    underlyingSession.close()
                }
            }
        }
    }

    override fun createLocalHexSession(fd: FileDescriptor): DocumentSession {
        return hexInspector.createSession(fd)
    }
}

private val fallbackContainerLock = Any()
private var fallbackContainerInstance: AppContainer? = null

fun Context.appContainer(): AppContainer {
    val app = applicationContext
    if (app is FullFileStudioApp && app.isContainerInitialized) {
        return app.container
    }
    synchronized(fallbackContainerLock) {
        val existing = fallbackContainerInstance
        if (existing != null) return existing
        val created = DefaultAppContainer(app ?: this)
        fallbackContainerInstance = created
        return created
    }
}
