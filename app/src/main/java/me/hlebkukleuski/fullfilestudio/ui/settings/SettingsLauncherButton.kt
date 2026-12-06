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

package me.hlebkukleuski.fullfilestudio.ui.settings

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.sizeIn
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.OutlinedButton
import me.hlebkukleuski.fullfilestudio.ui.components.AdaptiveButtonLabel
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import me.hlebkukleuski.fullfilestudio.support.SupporterTier
import me.hlebkukleuski.fullfilestudio.ui.icons.AppIcons
import me.hlebkukleuski.fullfilestudio.ui.theme.LocalAppPalette
import me.hlebkukleuski.fullfilestudio.ui.theme.LocalAppStrings
import me.hlebkukleuski.fullfilestudio.ui.theme.LocalSupporterTier
import me.hlebkukleuski.fullfilestudio.ui.theme.settingsButtonColorsFor

@Composable
fun SettingsLauncherButton(
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    shape: Shape = RoundedCornerShape(12.dp),
    contentPadding: PaddingValues = ButtonDefaults.ContentPadding,
    iconSize: Dp = 18.dp,
    showLabel: Boolean = false,
    outlinedWhenPlain: Boolean = true
) {
    val palette = LocalAppPalette.current
    val strings = LocalAppStrings.current
    val tier = LocalSupporterTier.current
    val colors = settingsButtonColorsFor(tier, palette)
    val borderColor = if (tier == SupporterTier.NONE && !outlinedWhenPlain) Color.Transparent else colors.border
    OutlinedButton(
        onClick = onClick,
        modifier = modifier.sizeIn(minWidth = 48.dp, minHeight = 48.dp),
        shape = shape,
        contentPadding = contentPadding,
        border = BorderStroke(1.dp, borderColor),
        colors = ButtonDefaults.outlinedButtonColors(
            containerColor = colors.container,
            contentColor = colors.content
        )
    ) {
        Icon(
            imageVector = AppIcons.Settings,
            contentDescription = strings.settingsMenuTitle,
            tint = colors.content,
            modifier = Modifier.size(iconSize)
        )
        if (showLabel) {
            Spacer(Modifier.width(6.dp))
            AdaptiveButtonLabel(
                text = strings.settingsMenuTitle,
                color = colors.content,
                modifier = Modifier.weight(1f, fill = false)
            )
        }
    }
}
