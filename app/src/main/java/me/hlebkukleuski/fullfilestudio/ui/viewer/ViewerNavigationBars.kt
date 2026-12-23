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
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.runtime.mutableStateOf
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.DropdownMenu
import me.hlebkukleuski.fullfilestudio.ui.settings.SettingsLauncherButton
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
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
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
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
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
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
    is3d2dMode: Boolean = false,
    onToggle3dViewMode: ((Boolean) -> Unit)? = null,
    supportsModelColor: Boolean = false,
    selectedModelColor: Int = 0,
    onSelectModelColor: ((Int) -> Unit)? = null,
    onOpenSettingsRequest: () -> Unit,
    onOpenFileRequest: () -> Unit,
    onNavigateBack: (() -> Unit)? = null,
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
            .padding(horizontal = 12.dp, vertical = 8.dp)
    ) {
        BoxWithConstraints(modifier = Modifier.fillMaxWidth()) {
            val isCompactWidth = maxWidth < 400.dp
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                if (onNavigateBack != null) {
                    OutlinedButton(
                        onClick = onNavigateBack,
                        modifier = Modifier.size(TOOLBAR_BUTTON_HEIGHT),
                        shape = RoundedCornerShape(12.dp),
                        contentPadding = PaddingValues(0.dp),
                        border = BorderStroke(1.dp, palette.border),
                        colors = ButtonDefaults.outlinedButtonColors(
                            containerColor = palette.surfaceElevated,
                            contentColor = palette.primaryText
                        )
                    ) {
                        Icon(
                            imageVector = AppIcons.ArrowBack,
                            contentDescription = strings.backButton,
                            tint = palette.primaryText,
                            modifier = Modifier.size(18.dp)
                        )
                    }
                }

                SettingsLauncherButton(
                    onClick = onOpenSettingsRequest,
                    modifier = Modifier.size(TOOLBAR_BUTTON_HEIGHT),
                    contentPadding = PaddingValues(0.dp)
                )

                if (is3D) {
                    Button(
                        onClick = onReset3dCamera,
                        modifier = Modifier.weight(1f).height(TOOLBAR_BUTTON_HEIGHT),
                        contentPadding = TOOLBAR_BUTTON_PADDING
                    ) {
                        AdaptiveButtonLabel(
                            if (is3d2dMode) strings.reset2dButton else strings.reset3dButton,
                            color = LocalContentColor.current
                        )
                    }
                } else if (isSearchSupported) {
                    if (isCompactWidth) {
                        Button(
                            onClick = onToggleSearchVisible,
                            modifier = Modifier.size(TOOLBAR_BUTTON_HEIGHT),
                            shape = RoundedCornerShape(12.dp),
                            contentPadding = PaddingValues(0.dp)
                        ) {
                            Icon(
                                imageVector = if (isSearchVisible) AppIcons.Close else AppIcons.Search,
                                contentDescription = if (isSearchVisible) strings.closeSearchButton else strings.searchButton,
                                modifier = Modifier.size(18.dp)
                            )
                        }
                    } else {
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
                }

                if (canShowQuickCopy || canCopyAllText || onCopyFile != null) {
                    ViewerCopyMenuButton(
                        canCopyPageText = canShowQuickCopy,
                        onCopyPageText = onQuickCopyOrSelectAll,
                        canCopyAllText = canCopyAllText,
                        onCopyAllText = onCopyAllText,
                        onCopyFile = onCopyFile,
                        iconOnly = isCompactWidth,
                        modifier = if (isCompactWidth) Modifier.size(TOOLBAR_BUTTON_HEIGHT) else Modifier.weight(1f)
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
        if (is3D && (onToggle3dViewMode != null || (supportsModelColor && onSelectModelColor != null))) {
            Cad3dViewportControlBar(
                is2dMode = is3d2dMode,
                onToggle2dMode = onToggle3dViewMode,
                supportsModelColor = supportsModelColor,
                selectedModelColor = selectedModelColor,
                onSelectModelColor = onSelectModelColor
            )
        }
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

private val MODEL_COLOR_SWATCHES = intArrayOf(
    0,
    0xFFF4F6F9.toInt(),
    0xFF475569.toInt(),
    0xFF2563EB.toInt(),
    0xFF10B981.toInt(),
    0xFFF97316.toInt(),
    0xFFEF4444.toInt(),
    0xFFEAB308.toInt(),
    0xFF8B5CF6.toInt(),
    0xFF06B6D4.toInt()
)

@Composable
private fun Cad3dViewportControlBar(
    is2dMode: Boolean,
    onToggle2dMode: ((Boolean) -> Unit)?,
    supportsModelColor: Boolean,
    selectedModelColor: Int,
    onSelectModelColor: ((Int) -> Unit)?
) {
    val palette = LocalAppPalette.current
    val strings = LocalAppStrings.current
    val defaultPreviewColor = if (palette.isDark) Color(0xFFD0D6E0) else Color(0xFFACB4C2)

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(top = 8.dp),
        horizontalArrangement = Arrangement.spacedBy(10.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        if (onToggle2dMode != null) {
            Row(
                modifier = Modifier
                    .clip(RoundedCornerShape(10.dp))
                    .background(palette.surfaceElevated)
                    .border(1.dp, palette.border, RoundedCornerShape(10.dp))
                    .padding(2.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                val modes = listOf(true to strings.viewMode2d, false to strings.viewMode3d)
                for ((mode2d, label) in modes) {
                    val active = is2dMode == mode2d
                    Box(
                        modifier = Modifier
                            .clip(RoundedCornerShape(8.dp))
                            .background(if (active) palette.accent else Color.Transparent)
                            .clickable(role = Role.RadioButton) {
                                if (!active) onToggle2dMode(mode2d)
                            }
                            .semantics { selected = active }
                            .padding(horizontal = 12.dp, vertical = 6.dp),
                        contentAlignment = Alignment.Center
                    ) {
                        Text(
                            text = label,
                            color = if (active) (if (palette.isDark) Color(0xFF121212) else Color.White) else palette.secondaryText,
                            fontSize = 12.sp,
                            fontWeight = FontWeight.Bold,
                            maxLines = 1
                        )
                    }
                }
            }
        }

        if (supportsModelColor && onSelectModelColor != null) {
            Row(
                modifier = Modifier
                    .weight(1f)
                    .horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                for (argb in MODEL_COLOR_SWATCHES) {
                    val isSelected = selectedModelColor == argb
                    val fillColor = if (argb == 0) defaultPreviewColor else Color(argb)
                    val hexLabel = String.format(java.util.Locale.ROOT, "#%06X", argb and 0xFFFFFF)
                    val desc = if (argb == 0) "${strings.modelColorLabel}: ${strings.modelColorDefault}" else "${strings.modelColorLabel} $hexLabel"
                    Box(
                        modifier = Modifier
                            .size(32.dp)
                            .clip(CircleShape)
                            .border(
                                width = if (isSelected) 2.dp else 1.dp,
                                color = if (isSelected) palette.primaryText else palette.border,
                                shape = CircleShape
                            )
                            .padding(3.dp)
                            .clip(CircleShape)
                            .background(fillColor)
                            .border(0.75.dp, palette.border.copy(alpha = 0.65f), CircleShape)
                            .clickable(role = Role.RadioButton) { onSelectModelColor(argb) }
                            .semantics {
                                selected = isSelected
                                contentDescription = desc
                            },
                        contentAlignment = Alignment.Center
                    ) {
                        if (argb == 0) {
                            Box(
                                modifier = Modifier
                                    .size(7.dp)
                                    .clip(CircleShape)
                                    .background(if (palette.isDark) Color(0xFF1E222B) else Color.White)
                            )
                        }
                    }
                }
            }
        }
    }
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
    modifier: Modifier = Modifier,
    onNavigateBack: (() -> Unit)? = null
) {
    val palette = LocalAppPalette.current
    val strings = LocalAppStrings.current

    Column(
        modifier = modifier
            .padding(end = 8.dp, top = 8.dp, bottom = 8.dp)
            .background(palette.surface.copy(alpha = 0.92f), RoundedCornerShape(16.dp))
            .border(1.dp, palette.border, RoundedCornerShape(16.dp))
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 6.dp, vertical = 8.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(5.dp)
    ) {
        if (onNavigateBack != null) {
            Row(horizontalArrangement = Arrangement.spacedBy(5.dp)) {
                OutlinedButton(
                    onClick = onNavigateBack,
                    shape = CircleShape,
                    modifier = Modifier.size(48.dp),
                    contentPadding = PaddingValues(0.dp),
                    border = BorderStroke(1.dp, palette.border),
                    colors = ButtonDefaults.outlinedButtonColors(
                        containerColor = palette.surfaceElevated,
                        contentColor = palette.primaryText
                    )
                ) {
                    Icon(
                        imageVector = AppIcons.ArrowBack,
                        contentDescription = strings.backButton,
                        tint = palette.primaryText,
                        modifier = Modifier.size(18.dp)
                    )
                }

                SettingsLauncherButton(
                    onClick = onOpenSettingsRequest,
                    shape = CircleShape,
                    modifier = Modifier.size(48.dp),
                    contentPadding = PaddingValues(0.dp)
                )
            }

            Row(horizontalArrangement = Arrangement.spacedBy(5.dp)) {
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
            }

            if (hasSpeakerNotes || activeSlideTotalAnimSteps > 0) {
                Row(horizontalArrangement = Arrangement.spacedBy(5.dp)) {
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
                    }
                    if (activeSlideTotalAnimSteps > 0) {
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
            }
        } else {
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
    onOpenHtmlJsSandbox: (() -> Unit)? = null,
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
                val htmlButtonMaxWidth = if (onOpenHtmlJsSandbox != null) 140.dp else 180.dp
                OutlinedButton(
                    onClick = onToggleHtmlBrowserMode,
                    shape = RoundedCornerShape(12.dp),
                    contentPadding = PaddingValues(horizontal = 8.dp, vertical = 6.dp),
                    modifier = Modifier
                        .widthIn(min = 48.dp, max = htmlButtonMaxWidth)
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

                if (onOpenHtmlJsSandbox != null) {
                    OutlinedButton(
                        onClick = onOpenHtmlJsSandbox,
                        shape = RoundedCornerShape(12.dp),
                        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 6.dp),
                        modifier = Modifier
                            .widthIn(min = 48.dp, max = htmlButtonMaxWidth)
                            .height(48.dp)
                    ) {
                        Icon(
                            imageVector = AppIcons.Lock,
                            contentDescription = null,
                            tint = palette.accent,
                            modifier = Modifier.size(16.dp)
                        )
                        Spacer(Modifier.width(4.dp))
                        AdaptiveButtonLabel(
                            text = strings.openHtmlJsSandboxButton,
                            color = palette.accent,
                            fontWeight = FontWeight.SemiBold,
                            maxFontSize = 12.sp,
                            modifier = Modifier.weight(1f, fill = false)
                        )
                    }
                }
            }

            Row(
                horizontalArrangement = Arrangement.spacedBy(4.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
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
}

@Composable
private fun ViewerCopyMenuButton(
    canCopyPageText: Boolean,
    onCopyPageText: () -> Unit,
    canCopyAllText: Boolean,
    onCopyAllText: () -> Unit,
    onCopyFile: (() -> Unit)?,
    modifier: Modifier = Modifier,
    iconOnly: Boolean = false
) {
    val palette = LocalAppPalette.current
    val strings = LocalAppStrings.current
    var expanded by remember { mutableStateOf(false) }
    Box(modifier = modifier) {
        OutlinedButton(
            onClick = { expanded = true },
            shape = RoundedCornerShape(12.dp),
            contentPadding = if (iconOnly) PaddingValues(0.dp) else TOOLBAR_BUTTON_PADDING,
            modifier = Modifier.fillMaxWidth().height(TOOLBAR_BUTTON_HEIGHT)
        ) {
            Icon(
                imageVector = AppIcons.ContentCopy,
                contentDescription = if (iconOnly) strings.copyActionButton else null,
                tint = palette.accent,
                modifier = Modifier.size(if (iconOnly) 18.dp else 16.dp)
            )
            if (!iconOnly) {
                Spacer(Modifier.width(4.dp))
                AdaptiveButtonLabel(
                    text = strings.copyActionButton,
                    color = palette.accent,
                    fontWeight = FontWeight.SemiBold,
                    modifier = Modifier.weight(1f, fill = false)
                )
            }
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
                    leadingIcon = { Icon(AppIcons.Share, contentDescription = null, tint = palette.secondaryText, modifier = Modifier.size(18.dp)) },
                    onClick = {
                        expanded = false
                        onCopyFile()
                    }
                )
            }
        }
    }
}
