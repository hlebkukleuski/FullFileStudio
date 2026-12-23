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

package me.hlebkukleuski.fullfilestudio.clipboard

import android.content.BroadcastReceiver
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.widget.Toast

class ClipboardShareCopyReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent?) {
        copyOwnedUriToClipboard(context, intent)
    }

    companion object {
        const val ACTION_COPY_SHARED_FILE = "me.hlebkukleuski.fullfilestudio.action.COPY_SHARED_FILE"
        const val EXTRA_FILE_URI = "extra_file_uri"
        const val EXTRA_DISPLAY_NAME = "extra_display_name"
        const val EXTRA_COPIED_MESSAGE = "extra_copied_message"
        const val EXTRA_FAILED_MESSAGE = "extra_failed_message"

        internal fun copyOwnedUriToClipboard(context: Context, intent: Intent?): Boolean {
            if (intent?.action != ACTION_COPY_SHARED_FILE) return false
            val uri: Uri? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                intent.getParcelableExtra(EXTRA_FILE_URI, Uri::class.java)
            } else {
                @Suppress("DEPRECATION")
                intent.getParcelableExtra(EXTRA_FILE_URI)
            }
            val expectedAuthority = "${context.packageName}${FileClipboardExporter.AUTHORITY_SUFFIX}"
            val displayName = intent.getStringExtra(EXTRA_DISPLAY_NAME).orEmpty().ifBlank { "file" }
            val copiedMessage = intent.getStringExtra(EXTRA_COPIED_MESSAGE).orEmpty()
            val failedMessage = intent.getStringExtra(EXTRA_FAILED_MESSAGE).orEmpty()

            val ok = if (uri != null && uri.scheme == "content" && uri.authority == expectedAuthority) {
                val manager = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                try {
                    if (manager != null) {
                        val clip = ClipData.newUri(context.contentResolver, displayName, uri)
                        manager.setPrimaryClip(clip)
                        true
                    } else {
                        false
                    }
                } catch (_: RuntimeException) {
                    false
                }
            } else {
                false
            }

            if (ok) {
                // OEM skins (HyperOS, OneUI) often suppress the system clipboard overlay for generic
                // document/archive content URIs, so always provide explicit confirmation on Share Copy.
                if (copiedMessage.isNotBlank()) {
                    Toast.makeText(context, copiedMessage, Toast.LENGTH_SHORT).show()
                }
            } else if (failedMessage.isNotBlank()) {
                Toast.makeText(context, failedMessage, Toast.LENGTH_SHORT).show()
            }
            return ok
        }
    }
}
