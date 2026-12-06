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

import android.provider.OpenableColumns
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.sizeIn
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Slider
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import java.util.Locale
import kotlin.math.floor
import kotlin.math.roundToInt
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import me.hlebkukleuski.fullfilestudio.core.engine.DocumentSession
import me.hlebkukleuski.fullfilestudio.di.appContainer
import me.hlebkukleuski.fullfilestudio.ui.icons.AppIcons
import me.hlebkukleuski.fullfilestudio.ui.theme.AppPalette
import me.hlebkukleuski.fullfilestudio.ui.theme.LocalAppPalette
import me.hlebkukleuski.fullfilestudio.ui.theme.LocalAppStrings

@Composable
internal fun AnimationPlaybackBar(
    duration: Float,
    time: Float,
    playing: Boolean,
    clips: List<String>,
    clip: Int,
    onClip: (Int) -> Unit,
    onToggle: () -> Unit,
    onSeek: (Float) -> Unit
) {
    val palette = LocalAppPalette.current
    val strings = LocalAppStrings.current
    fun clock(t: Float): String {
        val tenths = (t.coerceAtLeast(0f) * 10f).roundToInt()
        val minutes = tenths / 600
        val rest = tenths % 600
        return String.format(Locale.ROOT, "%d:%02d.%d", minutes, rest / 10, rest % 10)
    }
    Row(
        modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Button(onClick = onToggle) {
            Icon(
                imageVector = if (playing) AppIcons.Pause else AppIcons.Play,
                contentDescription = if (playing) strings.pauseMedia else strings.playMedia,
                modifier = Modifier.size(18.dp)
            )
        }
        Spacer(Modifier.width(8.dp))
        Slider(
            value = time.coerceIn(0f, duration),
            onValueChange = onSeek,
            valueRange = 0f..duration,
            modifier = Modifier.weight(1f)
        )
        Spacer(Modifier.width(8.dp))
        Text("${clock(time)} / ${clock(duration)}", color = palette.secondaryText, fontSize = 13.sp)
        if (clips.size > 1) {
            Spacer(Modifier.width(6.dp))
            PlayerMenuButton(clips.getOrNull(clip)?.ifBlank { "#${clip + 1}" } ?: "#${clip + 1}", palette) { close ->
                for ((i, name) in clips.withIndex()) {
                    DropdownMenuItem(
                        text = { Text(name.ifBlank { "#${i + 1}" }, maxLines = 1, overflow = TextOverflow.Ellipsis) },
                        leadingIcon = if (i == clip) {
                            { Icon(AppIcons.Check, contentDescription = null, modifier = Modifier.size(16.dp)) }
                        } else null,
                        onClick = { onClip(i); close() }
                    )
                }
            }
        }
    }
}

@Composable
internal fun MissingResourcesBanner(
    session: DocumentSession,
    trigger: Int,
    onApplied: () -> Unit,
    onOpenFolderPicker: (() -> Unit)? = null
) {
    val palette = LocalAppPalette.current
    val strings = LocalAppStrings.current
    val context = LocalContext.current
    val intentResolver = remember(context) { context.applicationContext.appContainer().documentIntentResolver }
    val scope = rememberCoroutineScope()
    var missing by remember(session) { mutableStateOf<List<String>>(emptyList()) }
    var dismissed by remember(session) { mutableStateOf(false) }
    var busy by remember(session) { mutableStateOf(false) }
    LaunchedEffect(session, trigger) {
        missing = withContext(Dispatchers.IO) { try { session.getMissingResources() } catch (_: Throwable) { emptyList() } }
        if (missing.isEmpty()) dismissed = false
    }
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
        if (uris.isEmpty()) return@rememberLauncherForActivityResult
        busy = true
        scope.launch {
            withContext(Dispatchers.IO) {
                var any = false
                for (u in uris) {
                    val safe = try {
                        intentResolver.validateUriSecurity(u)
                        true
                    } catch (_: SecurityException) {
                        false
                    }
                    if (!safe) continue
                    val name = try {
                        context.contentResolver.query(u, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
                            if (c.moveToFirst()) c.getString(0) else null
                        }
                    } catch (_: Throwable) { null } ?: u.lastPathSegment?.substringAfterLast('/') ?: continue
                    try {
                        context.contentResolver.openFileDescriptor(u, "r")?.use { pfd ->
                            if (session.provideResource(name, pfd.fileDescriptor)) any = true
                        }
                    } catch (_: Throwable) {}
                }
                if (any) try { session.applyProvidedResources() } catch (_: Throwable) {}
                missing = try { session.getMissingResources() } catch (_: Throwable) { emptyList() }
                any
            }.let { if (it) onApplied() }
            busy = false
        }
    }
    if (missing.isEmpty() || dismissed) return
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(top = 8.dp)
            .background(palette.background, RoundedCornerShape(10.dp))
            .border(1.dp, palette.border, RoundedCornerShape(10.dp))
            .padding(horizontal = 12.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = strings.missingResourcesTitle,
                color = palette.primaryText,
                fontSize = 13.sp,
                fontWeight = FontWeight.Bold,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
            Text(
                text = missing.take(6).joinToString(", ") { it.substringAfterLast('/') } + if (missing.size > 6) " …" else "",
                color = palette.secondaryText,
                fontSize = 12.sp,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis
            )
        }
        Spacer(Modifier.width(8.dp))
        OutlinedButton(
            enabled = !busy,
            onClick = {
                if (onOpenFolderPicker != null && missing.any { it.contains('/') || it.startsWith("-wal") || it.startsWith("-shm") }) {
                    onOpenFolderPicker()
                } else {
                    picker.launch(arrayOf("*/*"))
                }
            },
            modifier = Modifier.sizeIn(minHeight = 48.dp)
        ) {
            Text(strings.attachResourcesButton, color = palette.primaryText, fontSize = 12.sp, maxLines = 1)
        }
        TextButton(
            onClick = { dismissed = true },
            modifier = Modifier.sizeIn(minWidth = 48.dp, minHeight = 48.dp)
        ) {
            Icon(AppIcons.Close, contentDescription = strings.closeBtn, tint = palette.secondaryText, modifier = Modifier.size(18.dp))
        }
    }
}

@Composable
internal fun SubtitleOverlay(text: String, modifier: Modifier = Modifier, fontSize: TextUnit = 17.sp) {
    Text(
        text = text,
        color = Color.White,
        fontSize = fontSize,
        textAlign = TextAlign.Center,
        modifier = modifier
            .background(Color(0xB3000000), RoundedCornerShape(6.dp))
            .padding(horizontal = 10.dp, vertical = 4.dp)
    )
}

@Composable
internal fun PlayerMenuButton(label: String, palette: AppPalette, content: @Composable (close: () -> Unit) -> Unit) {
    var open by remember { mutableStateOf(false) }
    Box {
        OutlinedButton(
            onClick = { open = true },
            contentPadding = PaddingValues(horizontal = 10.dp, vertical = 6.dp),
            modifier = Modifier
                .widthIn(max = 160.dp)
                .sizeIn(minWidth = 48.dp, minHeight = 48.dp)
        ) {
            Text(
                text = label,
                color = palette.primaryText,
                fontSize = 13.sp,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        }
        DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
            content { open = false }
        }
    }
}

internal fun formatSpeed(v: Float): String =
    if (v == floor(v)) "${v.toInt()}×" else "${String.format(Locale.US, "%.2f", v).trimEnd('0').trimEnd('.')}×"

internal fun formatTime(ms: Int): String {
    val totalSec = (ms / 1000).coerceAtLeast(0)
    val h = totalSec / 3600
    val m = (totalSec % 3600) / 60
    val s = totalSec % 60
    return if (h > 0) {
        String.format(Locale.US, "%d:%02d:%02d", h, m, s)
    } else {
        String.format(Locale.US, "%02d:%02d", m, s)
    }
}

val LocalIsInPictureInPicture = compositionLocalOf { false }

internal enum class VideoAspectMode {
    FIT,
    CROP,
    FILL
}
