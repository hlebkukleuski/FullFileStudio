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

package me.hlebkukleuski.fullfilestudio.ui.viewer

import me.hlebkukleuski.fullfilestudio.ui.components.AdaptiveButtonLabel
import androidx.compose.material3.LocalContentColor
import androidx.compose.foundation.layout.Box
import androidx.compose.runtime.mutableStateOf
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.DropdownMenu
import me.hlebkukleuski.fullfilestudio.ui.settings.SettingsLauncherButton
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.sizeIn
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.systemGestureExclusion
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.zIndex
import kotlin.math.roundToInt
import me.hlebkukleuski.fullfilestudio.core.engine.DocumentSession
import me.hlebkukleuski.fullfilestudio.ui.icons.AppIcons
import me.hlebkukleuski.fullfilestudio.ui.theme.LocalAppPalette
import me.hlebkukleuski.fullfilestudio.ui.theme.LocalAppStrings

private val TOOLBAR_BUTTON_HEIGHT = 48.dp
private val TOOLBAR_BUTTON_PADDING = PaddingValues(horizontal = 8.dp, vertical = 4.dp)

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun ViewerTopToolbar(
    session: DocumentSession,
    is3D: Boolean,
    isSearchSupported: Boolean,
    isSearchVisible: Boolean,
    canShowQuickCopy: Boolean,
    searchQuery: String,
    onSearchQueryChange: (String) -> Unit,
    hasExecutedSearch: Boolean,
    searchResultCount: Int,
    isSearchDropdownExpanded: Boolean,
    onToggleSearchVisible: () -> Unit,
    onToggleSearchDropdown: () -> Unit,
    onTriggerSearch: () -> Unit,
    searchFocusRequester: FocusRequester,
    onQuickCopyOrSelectAll: () -> Unit,
    canCopyAllText: Boolean,
    onCopyAllText: () -> Unit,
    onCopyFile: (() -> Unit)?,
    onReset3dCamera: () -> Unit,
    onOpenSettingsRequest: () -> Unit,
    onOpenFileRequest: () -> Unit,
    stateChangeTrigger: Int,
    onResourcesProvided: () -> Unit,
    onAttachCompanionFolder: (() -> Unit)? = null,
    animDuration: Float,
    animTime: Float,
    animPlaying: Boolean,
    animClips: List<String>,
    animClip: Int,
    onSelectAnimClip: (Int) -> Unit,
    onToggleAnimPlay: () -> Unit,
    onSeekAnim: (Float) -> Unit
) {
    val palette = LocalAppPalette.current
    val strings = LocalAppStrings.current

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .zIndex(10f)
            .background(palette.surface)
            .padding(horizontal = 16.dp, vertical = 8.dp)
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            SettingsLauncherButton(
                onClick = onOpenSettingsRequest,
                modifier = Modifier.height(TOOLBAR_BUTTON_HEIGHT),
                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 4.dp)
            )

            if (is3D) {
                Button(
                    onClick = onReset3dCamera,
                    modifier = Modifier.weight(1f).height(TOOLBAR_BUTTON_HEIGHT),
                    contentPadding = TOOLBAR_BUTTON_PADDING
                ) {
                    AdaptiveButtonLabel(strings.reset3dButton, color = LocalContentColor.current)
                }
            } else if (isSearchSupported) {
                Button(
                    onClick = onToggleSearchVisible,
                    modifier = Modifier.weight(1f).height(TOOLBAR_BUTTON_HEIGHT),
                    contentPadding = TOOLBAR_BUTTON_PADDING
                ) {
                    Icon(
                        imageVector = if (isSearchVisible) AppIcons.Close else AppIcons.Search,
                        contentDescription = null,
                        modifier = Modifier.size(16.dp)
                    )
                    Spacer(Modifier.width(4.dp))
                    AdaptiveButtonLabel(
                        text = if (isSearchVisible) strings.closeSearchButton else strings.searchButton,
                        color = LocalContentColor.current,
                        modifier = Modifier.weight(1f, fill = false)
                    )
                }
            }

            if (canShowQuickCopy || canCopyAllText || onCopyFile != null) {
                ViewerCopyMenuButton(
                    canCopyPageText = canShowQuickCopy,
                    onCopyPageText = onQuickCopyOrSelectAll,
                    canCopyAllText = canCopyAllText,
                    onCopyAllText = onCopyAllText,
                    onCopyFile = onCopyFile,
                    modifier = Modifier.weight(1f)
                )
            }

            Button(
                onClick = onOpenFileRequest,
                modifier = Modifier.weight(1f).height(TOOLBAR_BUTTON_HEIGHT),
                contentPadding = TOOLBAR_BUTTON_PADDING
            ) {
                AdaptiveButtonLabel(strings.changeFileButton, color = LocalContentColor.current)
            }
        }

        ViewerExpandableSearchBar(
            visible = isSearchVisible && isSearchSupported,
            searchQuery = searchQuery,
            onQueryChange = onSearchQueryChange,
            hasExecutedSearch = hasExecutedSearch,
            resultCount = searchResultCount,
            isDropdownExpanded = isSearchDropdownExpanded,
            onToggleDropdown = onToggleSearchDropdown,
            onTriggerSearch = onTriggerSearch,
            focusRequester = searchFocusRequester
        )

        MissingResourcesBanner(
            session = session,
            trigger = stateChangeTrigger,
            onApplied = onResourcesProvided,
            onOpenFolderPicker = onAttachCompanionFolder
        )
        if (is3D && animDuration > 0f) {
            AnimationPlaybackBar(
                duration = animDuration,
                time = animTime,
                playing = animPlaying,
                clips = animClips,
                clip = animClip,
                onClip = onSelectAnimClip,
                onToggle = onToggleAnimPlay,
                onSeek = onSeekAnim
            )
        }
    }
    HorizontalDivider(color = palette.border)
}

@Composable
fun PresentationFloatingControlRail(
    currentPage: Int,
    totalPages: Int,
    scale: Float,
    isSearchVisible: Boolean,
    hasSpeakerNotes: Boolean,
    activeSlideTotalAnimSteps: Int,
    currentSlideAnimStep: Int,
    onOpenSettingsRequest: () -> Unit,
    onOpenFileRequest: () -> Unit,
    onToggleSearch: () -> Unit,
    onOpenSpeakerNotes: () -> Unit,
    onAdvanceAnimStep: () -> Unit,
    onPrevSlideOrStep: () -> Unit,
    onNextSlideOrStep: () -> Unit,
    onZoomDelta: (Float) -> Unit,
    onResetZoom: () -> Unit,
    modifier: Modifier = Modifier
) {
    val palette = LocalAppPalette.current
    val strings = LocalAppStrings.current

    Column(
        modifier = modifier
            .padding(end = 8.dp, top = 8.dp, bottom = 8.dp)
            .systemGestureExclusion()
            .background(palette.surface.copy(alpha = 0.92f), RoundedCornerShape(16.dp))
            .border(1.dp, palette.border, RoundedCornerShape(16.dp))
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 6.dp, vertical = 8.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(5.dp)
    ) {
        Row(horizontalArrangement = Arrangement.spacedBy(5.dp)) {
            SettingsLauncherButton(
                onClick = onOpenSettingsRequest,
                shape = CircleShape,
                modifier = Modifier.size(48.dp),
                contentPadding = PaddingValues(0.dp)
            )

            Button(
                onClick = onOpenFileRequest,
                shape = CircleShape,
                modifier = Modifier.size(48.dp),
                contentPadding = PaddingValues(0.dp)
            ) {
                Icon(
                    imageVector = AppIcons.FolderOpen,
                    contentDescription = strings.changeFileButton,
                    modifier = Modifier.size(18.dp)
                )
            }
        }

        Row(horizontalArrangement = Arrangement.spacedBy(5.dp)) {
            Button(
                onClick = onToggleSearch,
                shape = CircleShape,
                modifier = Modifier.size(48.dp),
                contentPadding = PaddingValues(0.dp)
            ) {
                Icon(
                    imageVector = if (isSearchVisible) AppIcons.Close else AppIcons.Search,
                    contentDescription = if (isSearchVisible) strings.closeSearchButton else strings.searchButton,
                    modifier = Modifier.size(18.dp)
                )
            }

            if (hasSpeakerNotes) {
                OutlinedButton(
                    onClick = onOpenSpeakerNotes,
                    shape = CircleShape,
                    modifier = Modifier.size(48.dp),
                    contentPadding = PaddingValues(0.dp)
                ) {
                    Icon(
                        imageVector = AppIcons.Description,
                        contentDescription = strings.slideNotesButton,
                        tint = palette.primaryText,
                        modifier = Modifier.size(18.dp)
                    )
                }
            } else if (activeSlideTotalAnimSteps > 0) {
                OutlinedButton(
                    onClick = onAdvanceAnimStep,
                    shape = CircleShape,
                    modifier = Modifier.size(48.dp),
                    contentPadding = PaddingValues(0.dp)
                ) {
                    if (currentSlideAnimStep == 0) {
                        Icon(
                            imageVector = AppIcons.Play,
                            contentDescription = strings.animationStepLabel,
                            tint = palette.accent,
                            modifier = Modifier.size(18.dp)
                        )
                    } else {
                        Text("$currentSlideAnimStep", color = palette.accent, fontSize = 11.sp, fontWeight = FontWeight.Bold)
                    }
                }
            }
        }

        if (hasSpeakerNotes && activeSlideTotalAnimSteps > 0) {
            Row(horizontalArrangement = Arrangement.spacedBy(5.dp)) {
                OutlinedButton(
                    onClick = onAdvanceAnimStep,
                    shape = CircleShape,
                    modifier = Modifier.size(48.dp),
                    contentPadding = PaddingValues(0.dp)
                ) {
                    if (currentSlideAnimStep == 0) {
                        Icon(
                            imageVector = AppIcons.Play,
                            contentDescription = strings.animationStepLabel,
                            tint = palette.accent,
                            modifier = Modifier.size(18.dp)
                        )
                    } else {
                        Text("$currentSlideAnimStep", color = palette.accent, fontSize = 11.sp, fontWeight = FontWeight.Bold)
                    }
                }
            }
        }

        Row(
            horizontalArrangement = Arrangement.spacedBy(5.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Button(
                enabled = currentPage > 0 || currentSlideAnimStep > 1,
                onClick = onPrevSlideOrStep,
                shape = CircleShape,
                modifier = Modifier.size(48.dp),
                contentPadding = PaddingValues(0.dp)
            ) {
                Icon(
                    imageVector = AppIcons.ChevronLeft,
                    contentDescription = strings.backButton,
                    modifier = Modifier.size(18.dp)
                )
            }

            Button(
                enabled = currentPage < totalPages - 1 || (currentSlideAnimStep in 1 until activeSlideTotalAnimSteps),
                onClick = onNextSlideOrStep,
                shape = CircleShape,
                modifier = Modifier.size(48.dp),
                contentPadding = PaddingValues(0.dp)
            ) {
                Icon(
                    imageVector = AppIcons.ChevronRight,
                    contentDescription = strings.nextPageAction,
                    modifier = Modifier.size(18.dp)
                )
            }
        }

        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            Text(
                text = "${currentPage + 1}",
                color = palette.primaryText,
                fontWeight = FontWeight.Bold,
                fontSize = 11.sp,
                lineHeight = 12.sp,
                textAlign = TextAlign.Center
            )
            Text(
                text = "/ $totalPages",
                color = palette.secondaryText,
                fontWeight = FontWeight.Medium,
                fontSize = 10.sp,
                lineHeight = 11.sp,
                textAlign = TextAlign.Center
            )
        }

        Row(
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Button(
                onClick = { onZoomDelta(-0.25f) },
                shape = CircleShape,
                modifier = Modifier.size(48.dp),
                contentPadding = PaddingValues(0.dp)
            ) {
                Icon(
                    imageVector = AppIcons.Remove,
                    contentDescription = strings.zoomOutAction,
                    modifier = Modifier.size(20.dp)
                )
            }

            Button(
                onClick = { onZoomDelta(0.25f) },
                shape = CircleShape,
                modifier = Modifier.size(48.dp),
                contentPadding = PaddingValues(0.dp)
            ) {
                Icon(
                    imageVector = AppIcons.Add,
                    contentDescription = strings.zoomInAction,
                    modifier = Modifier.size(20.dp)
                )
            }
        }

        TextButton(
            onClick = onResetZoom,
            modifier = Modifier.sizeIn(minWidth = 48.dp, minHeight = 48.dp),
            contentPadding = PaddingValues(horizontal = 6.dp, vertical = 4.dp)
        ) {
            Text(
                text = "${(scale * 100).roundToInt()}%",
                color = palette.accent,
                fontSize = 12.sp,
                fontWeight = FontWeight.Bold
            )
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun ViewerBottomControlBar(
    sessionKey: Any,
    is3D: Boolean,
    isHtmlSession: Boolean,
    isHtmlBrowserMode: Boolean,
    currentPage: Int,
    totalPages: Int,
    isDraggingSlider: Boolean,
    zoomPercentDisplay: Int,
    onSliderPageJump: (Int, Boolean) -> Unit,
    onPrevPage: () -> Unit,
    onNextPage: () -> Unit,
    onToggleHtmlBrowserMode: () -> Unit,
    onZoomIn: () -> Unit,
    onZoomOut: () -> Unit,
    onResetZoom: () -> Unit
) {
    val palette = LocalAppPalette.current
    val strings = LocalAppStrings.current

    HorizontalDivider(color = palette.border)
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .background(palette.surface)
            .padding(horizontal = 12.dp, vertical = 8.dp),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        if (!is3D && !isHtmlBrowserMode && totalPages > 1) {
            var sliderValue by remember(sessionKey) { mutableFloatStateOf(currentPage.toFloat()) }
            val maxPageIndexFloat = (totalPages - 1).coerceAtLeast(1).toFloat()

            LaunchedEffect(currentPage, totalPages, isDraggingSlider) {
                if (!isDraggingSlider) {
                    sliderValue = currentPage.coerceIn(0, (totalPages - 1).coerceAtLeast(0)).toFloat()
                }
            }

            Slider(
                value = sliderValue.coerceIn(0f, maxPageIndexFloat),
                onValueChange = { newVal ->
                    sliderValue = newVal
                    val targetPage = newVal.roundToInt().coerceIn(0, totalPages - 1)
                    onSliderPageJump(targetPage, true)
                },
                onValueChangeFinished = {
                    val targetPage = sliderValue.roundToInt().coerceIn(0, totalPages - 1)
                    sliderValue = targetPage.toFloat()
                    onSliderPageJump(targetPage, false)
                },
                valueRange = 0f..maxPageIndexFloat,
                colors = SliderDefaults.colors(
                    thumbColor = palette.accent,
                    activeTrackColor = palette.accent,
                    inactiveTrackColor = palette.border
                ),
                modifier = Modifier
                    .fillMaxWidth(0.94f)
                    .height(28.dp)
            )

            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(bottom = 6.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.Center
            ) {
                Button(
                    enabled = currentPage > 0,
                    onClick = onPrevPage,
                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
                    modifier = Modifier.sizeIn(minWidth = 48.dp, minHeight = 48.dp)
                ) {
                    Icon(
                        imageVector = AppIcons.ArrowDropUp,
                        contentDescription = strings.backButton,
                        modifier = Modifier.size(20.dp)
                    )
                }

                Spacer(Modifier.width(8.dp))

                Column(
                    modifier = Modifier.widthIn(min = 64.dp, max = 148.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.Center
                ) {
                    Text(
                        text = "${strings.pageLabel} ${currentPage + 1}",
                        color = palette.primaryText,
                        fontWeight = FontWeight.SemiBold,
                        fontSize = 13.sp,
                        lineHeight = 15.sp,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        textAlign = TextAlign.Center
                    )
                    Text(
                        text = "/ $totalPages",
                        color = palette.secondaryText,
                        fontWeight = FontWeight.Medium,
                        fontSize = 11.sp,
                        lineHeight = 13.sp,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        textAlign = TextAlign.Center
                    )
                }

                Spacer(Modifier.width(8.dp))

                Button(
                    enabled = currentPage < totalPages - 1,
                    onClick = onNextPage,
                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
                    modifier = Modifier.sizeIn(minWidth = 48.dp, minHeight = 48.dp)
                ) {
                    Icon(
                        imageVector = AppIcons.ArrowDropDown,
                        contentDescription = strings.nextPageAction,
                        modifier = Modifier.size(20.dp)
                    )
                }
            }
        }

        FlowRow(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(6.dp, Alignment.CenterHorizontally),
            verticalArrangement = Arrangement.spacedBy(4.dp, Alignment.CenterVertically),
            itemVerticalAlignment = Alignment.CenterVertically
        ) {
            if (isHtmlSession) {
                OutlinedButton(
                    onClick = onToggleHtmlBrowserMode,
                    shape = RoundedCornerShape(12.dp),
                    contentPadding = PaddingValues(horizontal = 10.dp, vertical = 6.dp),
                    modifier = Modifier
                        .widthIn(min = 48.dp, max = 180.dp)
                        .height(48.dp)
                ) {
                    Icon(
                        imageVector = AppIcons.Code,
                        contentDescription = null,
                        tint = palette.accent,
                        modifier = Modifier.size(16.dp)
                    )
                    Spacer(Modifier.width(4.dp))
                    AdaptiveButtonLabel(
                        text = if (isHtmlBrowserMode) strings.viewHtmlSourceButton else strings.openAsInBrowserButton,
                        color = palette.accent,
                        fontWeight = FontWeight.SemiBold,
                        maxFontSize = 12.sp,
                        modifier = Modifier.weight(1f, fill = false)
                    )
                }
            }

            Button(
                onClick = onZoomIn,
                shape = CircleShape,
                modifier = Modifier.size(48.dp),
                contentPadding = PaddingValues(0.dp)
            ) {
                Icon(
                    imageVector = AppIcons.Add,
                    contentDescription = strings.zoomInAction,
                    modifier = Modifier.size(20.dp)
                )
            }

            TextButton(
                onClick = onResetZoom,
                contentPadding = PaddingValues(horizontal = 6.dp, vertical = 0.dp),
                modifier = Modifier.sizeIn(minWidth = 48.dp, minHeight = 48.dp)
            ) {
                Text(
                    text = "${zoomPercentDisplay}%",
                    color = palette.accent,
                    fontSize = 13.sp,
                    fontWeight = FontWeight.Bold,
                    maxLines = 1
                )
            }

            Button(
                onClick = onZoomOut,
                shape = CircleShape,
                modifier = Modifier.size(48.dp),
                contentPadding = PaddingValues(0.dp)
            ) {
                Icon(
                    imageVector = AppIcons.Remove,
                    contentDescription = strings.zoomOutAction,
                    modifier = Modifier.size(20.dp)
                )
            }
        }
    }
}

@Composable
private fun ViewerCopyMenuButton(
    canCopyPageText: Boolean,
    onCopyPageText: () -> Unit,
    canCopyAllText: Boolean,
    onCopyAllText: () -> Unit,
    onCopyFile: (() -> Unit)?,
    modifier: Modifier = Modifier
) {
    val palette = LocalAppPalette.current
    val strings = LocalAppStrings.current
    var expanded by remember { mutableStateOf(false) }
    Box(modifier = modifier) {
        OutlinedButton(
            onClick = { expanded = true },
            shape = RoundedCornerShape(12.dp),
            contentPadding = TOOLBAR_BUTTON_PADDING,
            modifier = Modifier.fillMaxWidth().height(TOOLBAR_BUTTON_HEIGHT)
        ) {
            Icon(
                imageVector = AppIcons.ContentCopy,
                contentDescription = null,
                tint = palette.accent,
                modifier = Modifier.size(16.dp)
            )
            Spacer(Modifier.width(4.dp))
            AdaptiveButtonLabel(
                text = strings.copyActionButton,
                color = palette.accent,
                fontWeight = FontWeight.SemiBold,
                modifier = Modifier.weight(1f, fill = false)
            )
        }
        DropdownMenu(
            expanded = expanded,
            onDismissRequest = { expanded = false },
            modifier = Modifier.background(palette.surfaceElevated)
        ) {
            if (canCopyPageText) {
                DropdownMenuItem(
                    text = { Text(strings.copyPageTextAction, color = palette.primaryText) },
                    leadingIcon = { Icon(AppIcons.Description, contentDescription = null, tint = palette.secondaryText, modifier = Modifier.size(18.dp)) },
                    onClick = {
                        expanded = false
                        onCopyPageText()
                    }
                )
            }
            if (canCopyAllText) {
                DropdownMenuItem(
                    text = { Text(strings.copyAllTextAction, color = palette.primaryText) },
                    leadingIcon = { Icon(AppIcons.TextSnippet, contentDescription = null, tint = palette.secondaryText, modifier = Modifier.size(18.dp)) },
                    onClick = {
                        expanded = false
                        onCopyAllText()
                    }
                )
            }
            if (onCopyFile != null) {
                DropdownMenuItem(
                    text = { Text(strings.copyFileAction, color = palette.primaryText) },
                    leadingIcon = { Icon(AppIcons.FolderOpen, contentDescription = null, tint = palette.secondaryText, modifier = Modifier.size(18.dp)) },
                    onClick = {
                        expanded = false
                        onCopyFile()
                    }
                )
            }
        }
    }
}
