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

package me.hlebkukleuski.fullfilestudio.ui.browser

import android.view.ViewGroup
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Button
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import me.hlebkukleuski.fullfilestudio.browser.HtmlSandboxSession
import me.hlebkukleuski.fullfilestudio.ui.icons.AppIcons
import me.hlebkukleuski.fullfilestudio.ui.theme.LocalAppPalette
import me.hlebkukleuski.fullfilestudio.ui.theme.LocalAppStrings

@Composable
internal fun HtmlSandboxScreen(
    session: HtmlSandboxSession,
    htmlSource: String,
    documentTitle: String,
    onClose: () -> Unit,
    onViewSource: () -> Unit
) {
    val palette = LocalAppPalette.current
    val strings = LocalAppStrings.current
    val linkOpener = LocalLinkOpener.current
    var menuExpanded by remember { mutableStateOf(false) }
    var findVisible by remember { mutableStateOf(false) }
    var findQuery by remember { mutableStateOf("") }
    var zoomVisible by remember { mutableStateOf(false) }
    val findFocus = remember { FocusRequester() }

    LaunchedEffect(Unit) { session.attach(htmlSource, documentTitle) }
    LaunchedEffect(session.pageFinishVersion, findVisible) {
        if (findVisible && findQuery.isNotBlank()) {
            session.find(findQuery)
        }
    }

    BackHandler {
        when {
            session.fullscreenCustomView != null -> session.exitFullscreenCustomView()
            findVisible -> {
                findVisible = false
                findQuery = ""
                session.clearFind()
            }
            session.canGoBack -> session.goBack()
            else -> onClose()
        }
    }

    val customFullscreenView = session.fullscreenCustomView

    Box(modifier = Modifier.fillMaxSize()) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .background(palette.background)
                .navigationBarsPadding()
                .imePadding()
        ) {
        Surface(color = palette.surface) {
            Column(modifier = Modifier.statusBarsPadding()) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 4.dp, vertical = 4.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    SandboxIconButton(AppIcons.Close, strings.browserCloseAction, onClick = onClose)
                    Column(
                        modifier = Modifier
                            .weight(1f)
                            .padding(horizontal = 4.dp)
                    ) {
                        Text(
                            text = session.title.ifBlank { documentTitle.ifBlank { strings.openHtmlJsSandboxButton } },
                            color = palette.primaryText,
                            fontWeight = FontWeight.SemiBold,
                            fontSize = 15.sp,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            Surface(
                                shape = RoundedCornerShape(6.dp),
                                color = palette.accent.copy(alpha = 0.14f),
                                border = BorderStroke(1.dp, palette.accent.copy(alpha = 0.5f))
                            ) {
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    modifier = Modifier.padding(horizontal = 5.dp, vertical = 1.dp)
                                ) {
                                    Icon(
                                        AppIcons.Lock,
                                        contentDescription = null,
                                        tint = palette.accent,
                                        modifier = Modifier.size(10.dp)
                                    )
                                    Spacer(Modifier.width(3.dp))
                                    Text(
                                        text = strings.htmlSandboxBadgeOffline,
                                        color = palette.accent,
                                        fontSize = 10.sp,
                                        fontWeight = FontWeight.SemiBold,
                                        maxLines = 1
                                    )
                                }
                            }
                            Surface(
                                shape = RoundedCornerShape(6.dp),
                                color = if (session.javascriptEnabled) {
                                    palette.accent.copy(alpha = 0.14f)
                                } else {
                                    palette.surfaceElevated
                                },
                                border = BorderStroke(1.dp, palette.border)
                            ) {
                                Text(
                                    text = if (session.javascriptEnabled) "JS" else "JS Off",
                                    color = if (session.javascriptEnabled) palette.accent else palette.secondaryText,
                                    fontSize = 10.sp,
                                    fontWeight = FontWeight.SemiBold,
                                    modifier = Modifier.padding(horizontal = 5.dp, vertical = 1.dp)
                                )
                            }
                            if (session.blockedRequestsCount > 0) {
                                Text(
                                    text = strings.htmlSandboxBlockedLabel(session.blockedRequestsCount),
                                    color = palette.secondaryText,
                                    fontSize = 11.sp,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                            }
                        }
                    }
                    if (session.canGoBack || session.canGoForward) {
                        SandboxIconButton(AppIcons.ChevronLeft, strings.browserBackAction, enabled = session.canGoBack) { session.goBack() }
                        SandboxIconButton(AppIcons.ChevronRight, strings.browserForwardAction, enabled = session.canGoForward) { session.goForward() }
                    }
                    if (session.isLoading) {
                        SandboxIconButton(AppIcons.Close, strings.browserStopAction) { session.stop() }
                    } else {
                        SandboxIconButton(AppIcons.Refresh, strings.browserReloadAction) { session.reload() }
                    }
                    Box {
                        SandboxIconButton(AppIcons.MoreVert, strings.browserMenuAction) { menuExpanded = true }
                        DropdownMenu(
                            expanded = menuExpanded,
                            onDismissRequest = { menuExpanded = false },
                            modifier = Modifier.background(palette.surfaceElevated)
                        ) {
                            SandboxMenuItem(
                                icon = if (session.javascriptEnabled) AppIcons.Check else AppIcons.Code,
                                label = strings.htmlSandboxJsEnabledAction,
                                enabled = !session.isJavascriptLockedOut
                            ) {
                                menuExpanded = false
                                session.toggleJavascript()
                            }
                            SandboxMenuItem(
                                icon = if (session.forceAppTheme) AppIcons.Check else AppIcons.BrightnessHigh,
                                label = strings.htmlSandboxForceThemeAction
                            ) {
                                menuExpanded = false
                                session.toggleForceAppTheme()
                            }
                            SandboxMenuItem(AppIcons.Search, strings.browserFindOnPageAction) {
                                menuExpanded = false
                                findVisible = true
                            }
                            SandboxMenuItem(AppIcons.Description, strings.browserTextSizeAction) {
                                menuExpanded = false
                                zoomVisible = !zoomVisible
                            }
                            HorizontalDivider(color = palette.border)
                            SandboxMenuItem(AppIcons.Code, strings.viewHtmlSourceButton) {
                                menuExpanded = false
                                onViewSource()
                            }
                        }
                    }
                }

                if (session.isLoading) {
                    LinearProgressIndicator(
                        progress = { session.progress.coerceIn(0.05f, 1f) },
                        modifier = Modifier.fillMaxWidth().height(2.dp),
                        color = palette.accent,
                        trackColor = palette.surface
                    )
                } else {
                    HorizontalDivider(color = palette.border)
                }

                if (session.isRendererUnresponsive) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .background(palette.surfaceElevated)
                            .padding(horizontal = 12.dp, vertical = 6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Text(
                            text = strings.htmlSandboxUnresponsiveMessage,
                            color = palette.primaryText,
                            fontSize = 12.sp,
                            fontWeight = FontWeight.Medium,
                            modifier = Modifier.weight(1f)
                        )
                        TextButton(onClick = { session.dismissUnresponsiveWarning() }) {
                            Text(strings.htmlSandboxWaitAction, fontSize = 12.sp)
                        }
                        Button(onClick = { session.terminateHungRendererAndFallbackStatic() }) {
                            Text(strings.htmlSandboxStopScriptAction, fontSize = 12.sp)
                        }
                    }
                    HorizontalDivider(color = palette.border)
                }

                if (session.isJavascriptLockedOut) {
                    Text(
                        text = strings.htmlSandboxSeccompMissingNote,
                        color = palette.warningBadge,
                        fontSize = 11.sp,
                        fontWeight = FontWeight.Medium,
                        modifier = Modifier
                            .fillMaxWidth()
                            .background(palette.surfaceElevated)
                            .padding(horizontal = 12.dp, vertical = 6.dp)
                    )
                    HorizontalDivider(color = palette.border)
                } else if (session.isWebViewOutdated) {
                    Text(
                        text = strings.htmlSandboxOutdatedWebViewNote,
                        color = palette.secondaryText,
                        fontSize = 11.sp,
                        modifier = Modifier
                            .fillMaxWidth()
                            .background(palette.surfaceElevated)
                            .padding(horizontal = 12.dp, vertical = 6.dp)
                    )
                    HorizontalDivider(color = palette.border)
                }

                if (findVisible) {
                    LaunchedEffect(Unit) { runCatching { findFocus.requestFocus() } }
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 8.dp, vertical = 6.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        OutlinedTextField(
                            value = findQuery,
                            onValueChange = {
                                findQuery = it
                                session.find(it)
                            },
                            placeholder = { Text(strings.browserFindPlaceholder) },
                            singleLine = true,
                            keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                            keyboardActions = KeyboardActions(onSearch = { session.findNext(true) }),
                            modifier = Modifier
                                .weight(1f)
                                .focusRequester(findFocus)
                        )
                        Spacer(Modifier.width(8.dp))
                        Text(
                            text = when {
                                findQuery.isBlank() -> ""
                                session.findMatches == 0 -> strings.browserNoMatches
                                else -> strings.browserMatchLabel(session.findActiveIndex, session.findMatches)
                            },
                            color = palette.secondaryText,
                            fontSize = 12.sp,
                            modifier = Modifier.widthIn(min = 40.dp)
                        )
                        SandboxIconButton(AppIcons.ArrowUpward, strings.browserBackAction) { session.findNext(false) }
                        SandboxIconButton(AppIcons.ArrowDownward, strings.browserForwardAction) { session.findNext(true) }
                        SandboxIconButton(AppIcons.Close, strings.closeBtn) {
                            findVisible = false
                            findQuery = ""
                            session.clearFind()
                        }
                    }
                }

                if (zoomVisible) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 12.dp, vertical = 4.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Text(strings.browserTextSizeAction, color = palette.secondaryText, fontSize = 13.sp, modifier = Modifier.weight(1f))
                        SandboxIconButton(AppIcons.Remove, strings.zoomOutAction) { session.setZoom(session.textZoom - 10) }
                        Text("${session.textZoom}%", color = palette.primaryText, fontWeight = FontWeight.SemiBold)
                        SandboxIconButton(AppIcons.Add, strings.zoomInAction) { session.setZoom(session.textZoom + 10) }
                        SandboxIconButton(AppIcons.Close, strings.closeBtn) { zoomVisible = false }
                    }
                }
            }
        }

        Box(modifier = Modifier.weight(1f).fillMaxWidth()) {
            val activeWebView = session.webView
            if (activeWebView != null) {
                key(activeWebView) {
                    AndroidView(
                        factory = {
                            (activeWebView.parent as? ViewGroup)?.removeView(activeWebView)
                            activeWebView
                        },
                        modifier = Modifier.fillMaxSize()
                    )
                }
            }

            if (session.rendererCrashed) {
                Column(
                    modifier = Modifier
                        .fillMaxSize()
                        .background(palette.background)
                        .padding(24.dp),
                    verticalArrangement = Arrangement.Center,
                    horizontalAlignment = Alignment.CenterHorizontally
                ) {
                    Icon(
                        AppIcons.Lock,
                        contentDescription = null,
                        tint = palette.accent,
                        modifier = Modifier.size(36.dp)
                    )
                    Spacer(Modifier.height(12.dp))
                    Text(
                        text = strings.htmlSandboxRendererCrashedTitle,
                        color = palette.primaryText,
                        fontWeight = FontWeight.Bold,
                        fontSize = 18.sp,
                        textAlign = TextAlign.Center
                    )
                    Spacer(Modifier.height(8.dp))
                    Text(
                        text = strings.htmlSandboxRendererCrashedSubtitle,
                        color = palette.secondaryText,
                        fontSize = 14.sp,
                        textAlign = TextAlign.Center
                    )
                    Spacer(Modifier.height(20.dp))
                    Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                        OutlinedButton(onClick = { session.reload(disableJavascript = true) }) {
                            Text(strings.htmlSandboxOpenStaticAction)
                        }
                        Button(onClick = { session.reload(disableJavascript = false) }) {
                            Text(strings.browserRetryAction)
                        }
                    }
                }
            }
        }
        }

        // Overlay fullscreen custom view on top without detaching the underlying WebView
        if (customFullscreenView != null) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(Color.Black)
            ) {
                key(customFullscreenView) {
                    AndroidView(
                        factory = {
                            (customFullscreenView.parent as? ViewGroup)?.removeView(customFullscreenView)
                            customFullscreenView
                        },
                        modifier = Modifier.fillMaxSize()
                    )
                }
                IconButton(
                    onClick = { session.exitFullscreenCustomView() },
                    modifier = Modifier
                        .align(Alignment.TopEnd)
                        .statusBarsPadding()
                        .padding(12.dp)
                ) {
                    Icon(AppIcons.Close, contentDescription = strings.closeBtn, tint = Color.White)
                }
            }
        }
    }

    session.pendingLink?.let { link ->
        LinkActionSheet(
            url = link,
            linkOpener = linkOpener,
            onDismiss = { session.dismissLink() },
            message = session.pendingLinkMessage
        )
    }
}

@Composable
private fun SandboxIconButton(icon: ImageVector, description: String, enabled: Boolean = true, onClick: () -> Unit) {
    val palette = LocalAppPalette.current
    IconButton(onClick = onClick, enabled = enabled) {
        Icon(
            imageVector = icon,
            contentDescription = description,
            tint = if (enabled) palette.primaryText else palette.secondaryText.copy(alpha = 0.4f),
            modifier = Modifier.size(22.dp)
        )
    }
}

@Composable
private fun SandboxMenuItem(
    icon: ImageVector,
    label: String,
    enabled: Boolean = true,
    onClick: () -> Unit
) {
    val palette = LocalAppPalette.current
    val textColor = if (enabled) palette.primaryText else palette.secondaryText.copy(alpha = 0.45f)
    val iconTint = if (enabled) palette.secondaryText else palette.secondaryText.copy(alpha = 0.45f)
    DropdownMenuItem(
        text = { Text(label, color = textColor) },
        leadingIcon = { Icon(icon, contentDescription = null, tint = iconTint, modifier = Modifier.size(18.dp)) },
        enabled = enabled,
        onClick = onClick
    )
}
