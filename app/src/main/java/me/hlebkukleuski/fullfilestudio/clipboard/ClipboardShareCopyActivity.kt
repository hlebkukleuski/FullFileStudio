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

import android.app.Activity
import android.os.Bundle
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64

/**
 * Transparent Android 10–13 (API 29–33) Share Sheet target passed via `Intent.EXTRA_INITIAL_INTENTS`
 * so users on pre-Android 14 devices also get a direct "Copy" action inside the system Share Sheet.
 *
 * Exported without any `<intent-filter>` so OEM Share Sheets (Samsung One UI, Xiaomi MIUI/HyperOS,
 * Android 13 IntentResolver) can resolve and launch it without `SecurityException`, while an
 * in-process 128-bit random session token (`EXTRA_SHARE_TOKEN`) prevents external apps from
 * invoking it directly.
 *
 * On Android 14+ (API 34+), [FileClipboardExporter] uses the native `ChooserAction` +
 * non-exported [ClipboardShareCopyReceiver] instead.
 */
class ClipboardShareCopyActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        try {
            // On API 30-32, getStringExtra() eagerly unparcels all extras; guard against untrusted
            // BadParcelableException payloads. On invalid/expired tokens we intentionally fail
            // silently (no caller-supplied toast) to avoid untrusted UI spoofing.
            val token = intent?.getStringExtra(EXTRA_SHARE_TOKEN)
            if (isValidSessionToken(token)) {
                ClipboardShareCopyReceiver.copyOwnedUriToClipboard(this, intent)
            }
        } catch (_: RuntimeException) {
            // Ignore malformed external intents
        } finally {
            finish()
        }
    }

    companion object {
        const val EXTRA_SHARE_TOKEN = "extra_share_token"

        internal val sessionToken: String by lazy {
            val bytes = ByteArray(16)
            SecureRandom().nextBytes(bytes)
            Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)
        }

        internal fun isValidSessionToken(candidate: String?): Boolean {
            if (candidate.isNullOrEmpty()) return false
            return MessageDigest.isEqual(
                candidate.toByteArray(StandardCharsets.UTF_8),
                sessionToken.toByteArray(StandardCharsets.UTF_8)
            )
        }
    }
}
