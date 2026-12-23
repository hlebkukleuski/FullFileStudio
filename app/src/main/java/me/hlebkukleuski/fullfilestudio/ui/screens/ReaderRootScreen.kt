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

package me.hlebkukleuski.fullfilestudio.ui.screens

import me.hlebkukleuski.fullfilestudio.ui.browser.LocalLinkOpener
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.foundation.layout.PaddingValues
import me.hlebkukleuski.fullfilestudio.ui.settings.SettingsLauncherButton
import android.content.Intent
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.displayCutoutPadding
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.sizeIn
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.systemBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.DrawerValue
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalNavigationDrawer
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.rememberDrawerState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.net.toUri
import kotlinx.coroutines.launch
import me.hlebkukleuski.fullfilestudio.BuildConfig
import me.hlebkukleuski.fullfilestudio.clipboard.FileClipboardExporter
import me.hlebkukleuski.fullfilestudio.core.media.AudioQualitySpec
import me.hlebkukleuski.fullfilestudio.data.settings.AppFrameRateMode
import me.hlebkukleuski.fullfilestudio.service.MediaPlaybackController
import me.hlebkukleuski.fullfilestudio.ui.i18n.localizeEngineMessage
import me.hlebkukleuski.fullfilestudio.ui.icons.AppIcons
import me.hlebkukleuski.fullfilestudio.ui.reader.DocumentErrorDialog
import me.hlebkukleuski.fullfilestudio.ui.reader.PasswordUnlockDialog
import me.hlebkukleuski.fullfilestudio.ui.reader.ReaderUiAction
import me.hlebkukleuski.fullfilestudio.ui.reader.ReaderViewModel
import me.hlebkukleuski.fullfilestudio.ui.reader.StandaloneUpdateDialog
import me.hlebkukleuski.fullfilestudio.ui.reader.UiErrorCategory
import me.hlebkukleuski.fullfilestudio.ui.settings.AppSettingsDrawerSheet
import me.hlebkukleuski.fullfilestudio.ui.settings.rememberActiveAudioDeviceCapabilities
import me.hlebkukleuski.fullfilestudio.ui.support.DonationDialog
import me.hlebkukleuski.fullfilestudio.ui.support.OcrGratitudeDialog
import me.hlebkukleuski.fullfilestudio.ui.theme.LocalAppPalette
import me.hlebkukleuski.fullfilestudio.ui.theme.LocalAppStrings

@Composable
fun ReaderRootScreen(
    viewModel: ReaderViewModel,
    onSyncSystemBars: () -> Unit,
    onApplyFrameRateMode: (AppFrameRateMode) -> Unit,
    isLaunchedFromExternalIntent: Boolean,
    onInAppFilePicked: () -> Unit,
    onExitFromExternalRoot: () -> Unit,
    onExitApp: (() -> Unit)?
) {
    val bootstrapper = viewModel.bootstrapper
    val palette = LocalAppPalette.current
    val strings = LocalAppStrings.current
    val currentLang by bootstrapper.settingsManager.language.collectAsState()
    val uiState by viewModel.uiState.collectAsState()
    val drawerState = rememberDrawerState(initialValue = DrawerValue.Closed)
    val drawerScope = rememberCoroutineScope()
    val context = LocalContext.current
    val updateManager = viewModel.container.standaloneUpdateManager
    val updateState by updateManager.state.collectAsState()

    var isBootstrapComplete by rememberSaveable {
        mutableStateOf(
            bootstrapper.isFirstLaunchCompleted() &&
                bootstrapper.settingsManager.isInitialLanguageChosen.value
        )
    }
    val bootstrapState by bootstrapper.state.collectAsState()
    val isOcrGratitudePromptVisible by viewModel.container.supportState.isOcrGratitudePromptVisible.collectAsState()
    var showGratitudeDonationDialog by rememberSaveable { mutableStateOf(false) }

    LaunchedEffect(uiState.currentSession, uiState.isArchiveSession) {
        onSyncSystemBars()
    }

    val frameRateMode by bootstrapper.settingsManager.frameRateMode.collectAsState()
    LaunchedEffect(frameRateMode) {
        onApplyFrameRateMode(frameRateMode)
    }

    val audioQualityMode by bootstrapper.settingsManager.audioQualityMode.collectAsState()
    val activeAudioDevice = rememberActiveAudioDeviceCapabilities()
    LaunchedEffect(audioQualityMode, activeAudioDevice.maxSampleRateHz) {
        MediaPlaybackController.setAudioQualitySpec(
            AudioQualitySpec(
                modeId = audioQualityMode.id,
                targetSampleRateHz = audioQualityMode.sampleRateHz,
                targetBitDepth = audioQualityMode.bitDepth,
                maxDeviceSampleRateHz = activeAudioDevice.maxSampleRateHz
            )
        )
    }

    LaunchedEffect(bootstrapState.isComplete) {
        if (bootstrapState.isComplete) isBootstrapComplete = true
    }

    val launcher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument()
    ) { uri ->
        uri?.let {
            try {
                context.contentResolver.takePersistableUriPermission(
                    it,
                    Intent.FLAG_GRANT_READ_URI_PERMISSION
                )
            } catch (_: Throwable) {}
            onInAppFilePicked()
            viewModel.dispatch(ReaderUiAction.OpenUri(it))
        }
    }

    val companionTreeLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocumentTree()
    ) { treeUri ->
        treeUri?.let {
            try {
                context.contentResolver.takePersistableUriPermission(
                    it,
                    Intent.FLAG_GRANT_READ_URI_PERMISSION
                )
            } catch (_: Throwable) {}
            viewModel.dispatch(ReaderUiAction.AttachCompanionTree(it))
        }
    }

    val handleNavigateBack: () -> Unit = {
        if (isLaunchedFromExternalIntent && !uiState.hasSessionHistory) {
            onExitFromExternalRoot()
        } else {
            viewModel.dispatch(ReaderUiAction.NavigateBack)
            onSyncSystemBars()
        }
    }

    val isBackEnabled = drawerState.isOpen || uiState.currentSession != null || uiState.hasSessionHistory
    BackHandler(enabled = isBackEnabled) {
        if (drawerState.isOpen) {
            drawerScope.launch { drawerState.close() }
        } else {
            handleNavigateBack()
        }
    }

    if (!isBootstrapComplete) {
        FirstLaunchBootstrapScreen(
            bootstrapper = bootstrapper,
            onBootstrapComplete = { isBootstrapComplete = true }
        )
        return
    }

    // Standalone update checks are strictly manual (triggered from Settings) to match the privacy policy.
    CompositionLocalProvider(LocalLinkOpener provides viewModel.container.linkOpener) {
        ModalNavigationDrawer(
            drawerState = drawerState,
            gesturesEnabled = drawerState.isOpen,
            drawerContent = {
                AppSettingsDrawerSheet(
                    settingsManager = bootstrapper.settingsManager,
                    supportGateway = viewModel.container.supportGateway,
                    supportState = viewModel.container.supportState,
                    onCloseDrawer = { drawerScope.launch { drawerState.close() } },
                    onExitApp = onExitApp,
                    onCheckForUpdates = if (BuildConfig.ALLOW_CUSTOM_SERVER_DOWNLOADS) {
                        { updateManager.checkForUpdates(manual = true) }
                    } else null,
                    isCheckingUpdates = updateState.isChecking,
                    isUpToDate = updateState.isUpToDate
                )
            }
        ) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(palette.background)
            ) {
                val activeSession = uiState.currentSession
                if (activeSession != null) {
                    if (uiState.isArchiveSession) {
                        ArchiveView(
                            entries = uiState.archiveEntries,
                            onEntryClick = { entryName ->
                                viewModel.dispatch(ReaderUiAction.OpenArchiveEntry(entryName))
                            },
                            onBackClick = handleNavigateBack,
                            onOpenSettingsClick = { drawerScope.launch { drawerState.open() } }
                        )
                    } else {
                        TiledZoomableCanvas(
                            session = activeSession,
                            initialViewerState = uiState.viewerState,
                            initialViewerStateProvider = viewModel::currentPersistedViewerState,
                            onSyncViewerState = { nextViewerState ->
                                viewModel.dispatch(ReaderUiAction.SyncViewerState(nextViewerState, activeSession))
                            },
                            onOpenFileRequest = { launcher.launch(arrayOf("*/*")) },
                            onOpenSettingsRequest = { drawerScope.launch { drawerState.open() } },
                            onOpenHexFallbackRequest = {
                                val target = uiState.pendingUri
                                    ?: uiState.lastOpenedUri
                                    ?: if (uiState.hasVirtualHexBackup) "virtual://hex_fallback".toUri() else null
                                if (target != null) {
                                    viewModel.dispatch(ReaderUiAction.OpenHexFallback(target))
                                }
                            },
                            onNavigateBack = handleNavigateBack,
                            onAttachCompanionFolder = { companionTreeLauncher.launch(null) },
                            onCopyFileRequest = {
                                val exported = viewModel.exportCurrentFileForShare()
                                if (exported != null) {
                                    FileClipboardExporter.launchShareChooser(
                                        context = context,
                                        exported = exported,
                                        copyActionLabel = strings.copyActionButton,
                                        copiedMessage = strings.copiedFileMessage,
                                        copyFailedMessage = strings.copyFileFailedMessage
                                    )
                                } else {
                                    false
                                }
                            },
                            onCopyLargeTextRequest = { text -> viewModel.copyLargeTextToClipboard(text) },
                            documentTitleProvider = viewModel::currentDocumentDisplayName,
                            isExternalDrawerOpen = drawerState.isOpen,
                            modifier = Modifier.fillMaxSize()
                        )
                    }
                } else {
                    Box(
                        modifier = Modifier
                            .fillMaxSize()
                            .verticalScroll(rememberScrollState())
                            .systemBarsPadding()
                            .displayCutoutPadding()
                            .imePadding()
                            .padding(top = 72.dp, start = 24.dp, end = 24.dp, bottom = 24.dp),
                        contentAlignment = Alignment.Center
                    ) {
                        Column(
                            modifier = Modifier
                                .widthIn(max = 640.dp)
                                .fillMaxWidth(),
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.Center
                        ) {
                            Text(
                                text = strings.appName,
                                style = MaterialTheme.typography.headlineLarge,
                                color = palette.primaryText,
                                fontWeight = FontWeight.Bold,
                                textAlign = TextAlign.Center
                            )
                            Spacer(modifier = Modifier.height(10.dp))
                            Text(
                                text = strings.universalReaderSubtitle,
                                style = MaterialTheme.typography.bodyLarge,
                                color = palette.secondaryText,
                                textAlign = TextAlign.Center
                            )
                            Spacer(modifier = Modifier.height(32.dp))
                            Button(
                                onClick = { launcher.launch(arrayOf("*/*")) },
                                shape = RoundedCornerShape(14.dp),
                                colors = ButtonDefaults.buttonColors(containerColor = palette.accent),
                                modifier = Modifier
                                    .height(52.dp)
                                    .sizeIn(minWidth = 200.dp, minHeight = 48.dp)
                            ) {
                                Icon(
                                    imageVector = AppIcons.FolderOpen,
                                    contentDescription = null,
                                    tint = if (palette.isDark) Color.Black else Color.White,
                                    modifier = Modifier.size(20.dp)
                                )
                                Spacer(modifier = Modifier.width(8.dp))
                                Text(
                                    text = strings.openFileSaf,
                                    fontWeight = FontWeight.Bold,
                                    fontSize = 16.sp,
                                    color = if (palette.isDark) Color.Black else Color.White
                                )
                            }

                            if (onExitApp != null) {
                                Spacer(modifier = Modifier.height(12.dp))
                                OutlinedButton(
                                    onClick = onExitApp,
                                    shape = RoundedCornerShape(14.dp),
                                    border = BorderStroke(1.dp, palette.border),
                                    colors = ButtonDefaults.outlinedButtonColors(
                                        containerColor = palette.surfaceElevated,
                                        contentColor = palette.primaryText
                                    ),
                                    modifier = Modifier
                                        .height(48.dp)
                                        .sizeIn(minWidth = 200.dp, minHeight = 48.dp)
                                ) {
                                    Icon(
                                        imageVector = AppIcons.ExitToApp,
                                        contentDescription = null,
                                        tint = palette.primaryText,
                                        modifier = Modifier.size(18.dp)
                                    )
                                    Spacer(modifier = Modifier.width(8.dp))
                                    Text(
                                        text = strings.exitAppButton,
                                        fontWeight = FontWeight.SemiBold,
                                        fontSize = 15.sp,
                                        color = palette.primaryText
                                    )
                                }
                            }

                            if (uiState.isBufferingFile) {
                                Spacer(modifier = Modifier.height(24.dp))
                                LinearProgressIndicator(
                                    progress = { uiState.bufferingProgress.coerceIn(0f, 1f) },
                                    modifier = Modifier.fillMaxWidth(0.75f),
                                    color = palette.accent
                                )
                                Spacer(modifier = Modifier.height(8.dp))
                                Text(
                                    text = strings.bufferingCloudFile,
                                    color = palette.accent,
                                    style = MaterialTheme.typography.bodySmall
                                )
                            }
                        }
                    }

                    // Placed last inside root Box so touch input & accessibility never sit behind the scroll container.
                    Row(
                        modifier = Modifier
                            .align(Alignment.TopEnd)
                            .statusBarsPadding()
                            .displayCutoutPadding()
                            .padding(16.dp)
                    ) {
                        SettingsLauncherButton(
                            onClick = { drawerScope.launch { drawerState.open() } },
                            showLabel = true,
                            modifier = Modifier.height(48.dp).widthIn(max = 240.dp),
                            contentPadding = PaddingValues(horizontal = 12.dp, vertical = 4.dp)
                        )
                    }
                }

                val donationsEnabled = viewModel.container.supportGateway.donationChannel != me.hlebkukleuski.fullfilestudio.support.DonationChannel.NONE
                if (donationsEnabled && isOcrGratitudePromptVisible) {
                    OcrGratitudeDialog(
                        onAccept = {
                            viewModel.container.supportState.dismissOcrGratitudePrompt()
                            showGratitudeDonationDialog = true
                        },
                        onDismiss = { viewModel.container.supportState.dismissOcrGratitudePrompt() }
                    )
                }
                if (donationsEnabled && showGratitudeDonationDialog) {
                    DonationDialog(
                        gateway = viewModel.container.supportGateway,
                        supportState = viewModel.container.supportState,
                        onDismiss = { showGratitudeDonationDialog = false }
                    )
                }

                if (BuildConfig.ALLOW_CUSTOM_SERVER_DOWNLOADS) {
                    updateState.availableRelease?.let { release ->
                        StandaloneUpdateDialog(
                            release = release,
                            updateState = updateState,
                            onConfirmDownload = { updateManager.downloadAndInstall() },
                            onDismiss = { updateManager.dismissDialog() }
                        )
                    }
                }

                uiState.structuredError?.let { err ->
                    val targetUri = uiState.pendingUri ?: uiState.lastOpenedUri
                    val canOpenHex = err.allowHexFallback && (targetUri != null || uiState.hasVirtualHexBackup)
                    val (badgeText, badgeColor, titleText) = when (err.category) {
                        UiErrorCategory.ACCESS_OR_SECURITY -> Triple(
                            strings.securityBadge,
                            palette.warningBadge,
                            strings.accessRestrictedTitle
                        )
                        UiErrorCategory.CLOSED_LICENSE -> Triple(
                            strings.closedLicenseBadge,
                            palette.warningBadge,
                            strings.closedLicenseTitle
                        )
                        UiErrorCategory.PASSWORD_REQUIRED -> Triple(
                            strings.passwordRequiredBadge,
                            palette.infoBadge,
                            strings.passwordRequiredTitle
                        )
                        UiErrorCategory.FORMAT_STRUCTURE -> Triple(
                            strings.formatErrorBadge,
                            palette.errorBadge,
                            strings.formatReadErrorTitle
                        )
                    }

                    val localizedMessage = localizeEngineMessage(err.message, currentLang)
                    val fullDescription = if (canOpenHex) {
                        "$localizedMessage\n\n${strings.hexFallbackHint}"
                    } else {
                        localizedMessage
                    }

                    if (err.category == UiErrorCategory.PASSWORD_REQUIRED && targetUri != null) {
                        PasswordUnlockDialog(
                            badgeText = badgeText,
                            badgeColor = badgeColor,
                            titleText = titleText,
                            descriptionText = localizedMessage,
                            placeholderText = strings.passwordPlaceholder,
                            unlockButtonText = strings.unlockBtn,
                            hexButtonText = if (canOpenHex) strings.openInHexBtn else null,
                            closeButtonText = strings.closeBtn,
                            onUnlock = { enteredPassword ->
                                viewModel.dispatch(ReaderUiAction.OpenUri(targetUri, enteredPassword))
                                viewModel.dispatch(ReaderUiAction.DismissError)
                            },
                            onHexClick = if (canOpenHex) {
                                {
                                    viewModel.dispatch(ReaderUiAction.DismissError)
                                    viewModel.dispatch(ReaderUiAction.OpenHexFallback(targetUri))
                                }
                            } else null,
                            onDismissRequest = { viewModel.dispatch(ReaderUiAction.DismissError) }
                        )
                    } else {
                        DocumentErrorDialog(
                            badgeText = badgeText,
                            badgeColor = badgeColor,
                            titleText = titleText,
                            descriptionText = fullDescription,
                            primaryButtonText = if (canOpenHex) strings.openInHexBtn else strings.closeBtn,
                            onPrimaryClick = {
                                val uriToHex = targetUri ?: "virtual://hex_fallback".toUri()
                                viewModel.dispatch(ReaderUiAction.DismissError)
                                if (canOpenHex) {
                                    viewModel.dispatch(ReaderUiAction.OpenHexFallback(uriToHex))
                                }
                            },
                            secondaryButtonText = if (canOpenHex) strings.closeBtn else null,
                            onSecondaryClick = { viewModel.dispatch(ReaderUiAction.DismissError) },
                            onDismissRequest = { viewModel.dispatch(ReaderUiAction.DismissError) }
                        )
                    }
                }
            }
        }
    }
}
