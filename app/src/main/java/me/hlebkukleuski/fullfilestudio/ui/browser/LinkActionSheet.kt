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

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.widget.Toast
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import me.hlebkukleuski.fullfilestudio.browser.LinkOpener
import me.hlebkukleuski.fullfilestudio.browser.WebLinks
import me.hlebkukleuski.fullfilestudio.ui.icons.AppIcons
import me.hlebkukleuski.fullfilestudio.ui.theme.LocalAppPalette
import me.hlebkukleuski.fullfilestudio.ui.theme.LocalAppStrings

val LocalLinkOpener = staticCompositionLocalOf<LinkOpener?> { null }

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun LinkActionSheet(
    url: String,
    linkOpener: LinkOpener?,
    onDismiss: () -> Unit,
    onOpenInCurrentBrowser: ((String) -> Unit)? = null,
    message: String? = null
) {
    val palette = LocalAppPalette.current
    val strings = LocalAppStrings.current
    val context = LocalContext.current
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    val clipboard = remember(context) { context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager }
    val isWeb = WebLinks.isWebUrl(url)
    val host = remember(url) { WebLinks.displayHost(url) }

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        containerColor = palette.surface,
        contentColor = palette.primaryText
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .navigationBarsPadding()
                .padding(horizontal = 20.dp)
                .padding(bottom = 16.dp)
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(AppIcons.Link, contentDescription = null, tint = palette.accent, modifier = Modifier.size(20.dp))
                Spacer(Modifier.width(10.dp))
                Column {
                    Text(
                        text = if (isWeb && host.isNotBlank()) host else strings.linkSheetTitle,
                        color = palette.primaryText,
                        fontWeight = FontWeight.Bold,
                        fontSize = 16.sp,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    Text(
                        text = url.take(4096),
                        color = palette.secondaryText,
                        fontFamily = FontFamily.Monospace,
                        fontSize = 11.sp,
                        maxLines = 3,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            }
            val note = message ?: when {
                !isWeb -> strings.linkNotOpenableMessage
                linkOpener?.opensInIsolatedBrowser == true && onOpenInCurrentBrowser == null -> strings.linkIsolationNote
                else -> null
            }
            if (note != null) {
                Spacer(Modifier.height(10.dp))
                Text(note, color = palette.secondaryText, fontSize = 12.sp, lineHeight = 16.sp)
            }
            Spacer(Modifier.height(12.dp))
            LinkSheetRow(AppIcons.ContentCopy, strings.copyLinkAction) {
                val boundedUrl = url.take(4096)
                try {
                    clipboard?.setPrimaryClip(ClipData.newPlainText("URL", boundedUrl))
                    Toast.makeText(context, strings.linkCopiedMessage, Toast.LENGTH_SHORT).show()
                } catch (_: RuntimeException) {
                }
                onDismiss()
            }
            if (isWeb && onOpenInCurrentBrowser != null) {
                LinkSheetRow(AppIcons.ArrowForward, strings.openLinkHereAction) {
                    onOpenInCurrentBrowser(url)
                    onDismiss()
                }
            }
            if (isWeb && linkOpener != null) {
                val label = if (linkOpener.opensInIsolatedBrowser && onOpenInCurrentBrowser == null) {
                    strings.openLinkIsolatedAction
                } else {
                    strings.openLinkExternalAction
                }
                LinkSheetRow(AppIcons.OpenInNew, label) {
                    if (!linkOpener.open(context, url)) {
                        Toast.makeText(context, strings.linkNotOpenableMessage, Toast.LENGTH_SHORT).show()
                    }
                    onDismiss()
                }
            }
            LinkSheetRow(AppIcons.Share, strings.shareLinkAction) {
                val boundedUrl = url.take(4096)
                val send = Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, boundedUrl)
                try {
                    context.startActivity(Intent.createChooser(send, null))
                } catch (_: RuntimeException) {
                }
                onDismiss()
            }
        }
    }
}

@Composable
private fun LinkSheetRow(icon: ImageVector, label: String, onClick: () -> Unit) {
    val palette = LocalAppPalette.current
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 52.dp)
            .clip(RoundedCornerShape(12.dp))
            .clickable(onClick = onClick)
            .padding(horizontal = 8.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Icon(icon, contentDescription = null, tint = palette.primaryText, modifier = Modifier.size(20.dp))
        Spacer(Modifier.width(16.dp))
        Text(label, color = palette.primaryText, fontSize = 15.sp)
    }
}
