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

package me.hlebkukleuski.fullfilestudio

import android.Manifest
import android.app.PictureInPictureParams
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.graphics.Rect
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.util.Rational
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.viewModels
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import kotlin.math.abs
import me.hlebkukleuski.fullfilestudio.core.engine.DocumentSession
import me.hlebkukleuski.fullfilestudio.core.engine.ServerEndpoints
import me.hlebkukleuski.fullfilestudio.core.engine.UnwrappableDocumentSession
import me.hlebkukleuski.fullfilestudio.core.media.MediaPlaybackSession
import me.hlebkukleuski.fullfilestudio.data.settings.AppFrameRateMode
import me.hlebkukleuski.fullfilestudio.data.settings.AppThemeMode
import me.hlebkukleuski.fullfilestudio.di.appContainer
import me.hlebkukleuski.fullfilestudio.service.MediaPlaybackController
import me.hlebkukleuski.fullfilestudio.ui.reader.DocumentIntentResolver
import me.hlebkukleuski.fullfilestudio.ui.reader.ReaderUiAction
import me.hlebkukleuski.fullfilestudio.ui.reader.ReaderViewModel
import me.hlebkukleuski.fullfilestudio.ui.screens.ReaderRootScreen
import me.hlebkukleuski.fullfilestudio.ui.theme.FullFileStudioTheme
import me.hlebkukleuski.fullfilestudio.ui.viewer.LocalIsInPictureInPicture

class MainActivity : ComponentActivity() {

    private val viewModel: ReaderViewModel by viewModels {
        ReaderViewModel.factory(appContainer())
    }

    private var consumedIntentUri: String? = null
    private var isInPipMode by mutableStateOf(false)
    private var launchedFromExternalIntent by mutableStateOf(false)

    private fun handleBackFromExternalRoot() {
        launchedFromExternalIntent = false
        var cur: DocumentSession? = viewModel.uiState.value.currentSession
        while (cur is UnwrappableDocumentSession) {
            cur = cur.delegateSession
        }
        if (cur is MediaPlaybackSession || MediaPlaybackController.externalLaunchOwned) {
            MediaPlaybackController.stop()
        }
        viewModel.releaseAllSessionsAndUnbind()
        finish()
    }

    private fun exitApplication() {
        launchedFromExternalIntent = false
        MediaPlaybackController.stop()
        viewModel.releaseAllSessionsAndUnbind()
        finishAndRemoveTask()
    }

    private fun resolveActiveVideoSession(): MediaPlaybackSession? {
        var cur: DocumentSession? = viewModel.uiState.value.currentSession
        while (cur is UnwrappableDocumentSession) {
            cur = cur.delegateSession
        }
        val fromUi = (cur as? MediaPlaybackSession)?.takeIf { !it.isClosed && it.hasVideo }
        if (fromUi != null) return fromUi
        return MediaPlaybackController.session.value?.takeIf { !it.isClosed && it.hasVideo }
    }

    private fun resolvePipAspectRatio(videoSession: MediaPlaybackSession): Rational {
        val rawW = try { videoSession.mediaPlayer.videoWidth } catch (_: Exception) { 0 }
        val rawH = try { videoSession.mediaPlayer.videoHeight } catch (_: Exception) { 0 }
        val (w, h) = videoSession.resolveDisplayVideoSize(rawW, rawH)
        return if (w > 0 && h > 0) {
            val ratio = (w.toFloat() / h.toFloat()).coerceIn(0.42f, 2.39f)
            Rational((ratio * 1000f).toInt(), 1000)
        } else {
            Rational(16, 9)
        }
    }

    private fun syncPictureInPictureParams() {
        val videoSession = resolveActiveVideoSession()
        val isPlayingVideo = videoSession != null && MediaPlaybackController.isPlaying.value
        val builder = PictureInPictureParams.Builder()
        if (videoSession != null) {
            builder.setAspectRatio(resolvePipAspectRatio(videoSession))
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            builder.setAutoEnterEnabled(isPlayingVideo)
            val sourceRect = Rect()
            window?.decorView?.getWindowVisibleDisplayFrame(sourceRect)
            if (!sourceRect.isEmpty) {
                builder.setSourceRectHint(sourceRect)
            }
        }
        try {
            setPictureInPictureParams(builder.build())
        } catch (_: Exception) {}
    }

    private fun syncImmersiveSystemBars() {
        val windowVal = window ?: return
        val decorView = windowVal.decorView
        val controller = WindowCompat.getInsetsController(windowVal, decorView)
        controller.systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        val systemDark = (resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES
        val isDarkTheme = when (viewModel.bootstrapper.settingsManager.themeMode.value) {
            AppThemeMode.DARK -> true
            AppThemeMode.LIGHT -> false
            AppThemeMode.AS_IN_PHONE -> systemDark
        }
        controller.isAppearanceLightStatusBars = !isDarkTheme
        controller.isAppearanceLightNavigationBars = !isDarkTheme

        val isImeVisible = ViewCompat.getRootWindowInsets(decorView)
            ?.isVisible(WindowInsetsCompat.Type.ime()) == true

        val state = viewModel.uiState.value
        val session = state.currentSession
        val hasVideoSession = resolveActiveVideoSession() != null
        if (session != null) {
            if (!state.isArchiveSession && (session.isPresentationContent || hasVideoSession) && !isImeVisible) {
                controller.hide(WindowInsetsCompat.Type.statusBars())
                controller.hide(WindowInsetsCompat.Type.navigationBars())
            } else {
                controller.hide(WindowInsetsCompat.Type.statusBars())
                if (!isImeVisible) {
                    controller.show(WindowInsetsCompat.Type.navigationBars())
                }
            }
        } else {
            controller.show(WindowInsetsCompat.Type.systemBars())
        }
        syncPictureInPictureParams()
    }

    override fun onUserLeaveHint() {
        super.onUserLeaveHint()
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S &&
            !isInPictureInPictureMode
        ) {
            val videoSession = resolveActiveVideoSession()
            if (videoSession != null && MediaPlaybackController.isPlaying.value) {
                syncPictureInPictureParams()
                try {
                    val params = PictureInPictureParams.Builder()
                        .setAspectRatio(resolvePipAspectRatio(videoSession))
                        .build()
                    enterPictureInPictureMode(params)
                } catch (_: Exception) {}
            }
        }
    }

    override fun onPictureInPictureModeChanged(isInPictureInPictureMode: Boolean, newConfig: Configuration) {
        super.onPictureInPictureModeChanged(isInPictureInPictureMode, newConfig)
        isInPipMode = isInPictureInPictureMode
        if (!isInPictureInPictureMode) {
            syncImmersiveSystemBars()
        }
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) {
            syncImmersiveSystemBars()
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        val snap = viewModel.uiState.value
        snap.lastOpenedUri?.toString()?.let { outState.putString(KEY_LAST_OPENED_URI, it) }
        consumedIntentUri?.let { outState.putString(KEY_CONSUMED_INTENT_URI, it) }
        outState.putBoolean(KEY_LAUNCHED_FROM_EXTERNAL_INTENT, launchedFromExternalIntent)
        outState.putBoolean(KEY_LAUNCH_INTENT_CONSUMED, consumedIntentUri != null)
    }

    private fun applyFrameRateMode(mode: AppFrameRateMode) {
        try {
            val display = window.decorView.display ?: return
            val modes = display.supportedModes ?: return
            if (mode == AppFrameRateMode.AUTO) {
                window.attributes = window.attributes.apply { preferredDisplayModeId = 0 }
            } else {
                var bestMode = modes.firstOrNull()
                var minDiff = Float.MAX_VALUE
                for (m in modes) {
                    val diff = abs(m.refreshRate - mode.fps)
                    if (diff < minDiff) {
                        minDiff = diff
                        bestMode = m
                    }
                }
                if (bestMode != null) {
                    window.attributes = window.attributes.apply { preferredDisplayModeId = bestMode.modeId }
                }
            }
        } catch (_: Throwable) {}
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
                ActivityCompat.requestPermissions(this, arrayOf(Manifest.permission.POST_NOTIFICATIONS), 101)
            }
        }

        ServerEndpoints.baseUrl = BuildConfig.SERVER_BASE_URL
        val bootstrapper = viewModel.bootstrapper

        val incomingUri = DocumentIntentResolver.extractIncomingIntentUri(intent)
        val previouslyConsumedUri = savedInstanceState?.getString(KEY_CONSUMED_INTENT_URI)
        val alreadyHandledLaunch = savedInstanceState?.getBoolean(KEY_LAUNCH_INTENT_CONSUMED, false) == true
        if (incomingUri != null && !alreadyHandledLaunch && (savedInstanceState == null || incomingUri.toString() != previouslyConsumedUri)) {
            consumedIntentUri = incomingUri.toString()
            launchedFromExternalIntent = true
            MediaPlaybackController.externalLaunchOwned = true
            bootstrapper.skipFirstLaunch()
            DocumentIntentResolver.clearConsumedIntentPayload(intent)
            viewModel.dispatch(ReaderUiAction.OpenUri(incomingUri))
        } else if (savedInstanceState != null) {
            consumedIntentUri = previouslyConsumedUri
            launchedFromExternalIntent = savedInstanceState.getBoolean(KEY_LAUNCHED_FROM_EXTERNAL_INTENT, false)
            val savedLastUri = savedInstanceState.getString(KEY_LAST_OPENED_URI)?.let(Uri::parse)
            viewModel.restoreSavedPendingState(savedLastUri)
        }

        setContent {
            val activeMedia by MediaPlaybackController.session.collectAsState()
            val mediaPlaying by MediaPlaybackController.isPlaying.collectAsState()
            val mediaPrepared = activeMedia?.isPrepared?.collectAsState()?.value ?: false
            val mediaHasVideo = activeMedia?.hasVideoState?.collectAsState()?.value ?: false
            val mediaRotation = activeMedia?.videoRotationDegrees?.collectAsState()?.value ?: 0
            val currentSessionState by viewModel.uiState.collectAsState()
            val themeMode by bootstrapper.settingsManager.themeMode.collectAsState()
            LaunchedEffect(activeMedia, mediaPlaying, mediaPrepared, mediaHasVideo, mediaRotation, currentSessionState.currentSession, themeMode) {
                syncImmersiveSystemBars()
            }
            FullFileStudioTheme(settingsManager = bootstrapper.settingsManager, supportState = viewModel.container.supportState) {
                CompositionLocalProvider(LocalIsInPictureInPicture provides isInPipMode) {
                    ReaderRootScreen(
                        viewModel = viewModel,
                        onSyncSystemBars = ::syncImmersiveSystemBars,
                        onApplyFrameRateMode = ::applyFrameRateMode,
                        isLaunchedFromExternalIntent = launchedFromExternalIntent,
                        onInAppFilePicked = { launchedFromExternalIntent = false },
                        onExitFromExternalRoot = ::handleBackFromExternalRoot,
                        onExitApp = ::exitApplication
                    )
                }
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        val uri = DocumentIntentResolver.extractIncomingIntentUri(intent)
        DocumentIntentResolver.clearConsumedIntentPayload(intent)
        setIntent(intent)
        if (uri != null) {
            consumedIntentUri = uri.toString()
            launchedFromExternalIntent = true
            MediaPlaybackController.externalLaunchOwned = true
            viewModel.bootstrapper.skipFirstLaunch()
            viewModel.dispatch(ReaderUiAction.OpenUri(uri))
        }
    }

    override fun onStart() {
        super.onStart()
        viewModel.bootstrapper.startMonitoring()
        viewModel.ensureServiceBound()
    }

    override fun onStop() {
        viewModel.bootstrapper.stopMonitoring()
        if (!isInPictureInPictureMode && !isChangingConfigurations) {
            if (resolveActiveVideoSession() != null && MediaPlaybackController.isPlaying.value) {
                MediaPlaybackController.pause()
            }
        }
        super.onStop()
    }

    override fun onDestroy() {
        if (isFinishing) {
            viewModel.releaseAllSessionsAndUnbind()
        }
        super.onDestroy()
    }

    companion object {
        private const val KEY_LAST_OPENED_URI = "last_opened_uri"
        private const val KEY_CONSUMED_INTENT_URI = "consumed_intent_uri"
        private const val KEY_LAUNCHED_FROM_EXTERNAL_INTENT = "launched_from_external_intent"
        private const val KEY_LAUNCH_INTENT_CONSUMED = "launch_intent_consumed"
    }
}
