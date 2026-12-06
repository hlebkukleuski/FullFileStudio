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

package me.hlebkukleuski.fullfilestudio.browser

import android.content.Context
import androidx.core.net.toUri
import java.util.Locale

interface LinkOpener {
    val opensInIsolatedBrowser: Boolean

    fun open(context: Context, url: String): Boolean
}

object BrowserProcess {
    const val PROCESS_SUFFIX = ":browser"
    const val WEBVIEW_DATA_SUFFIX = "isolated_browser"

    fun isBrowserProcess(processName: String?): Boolean = processName?.endsWith(PROCESS_SUFFIX) == true
}

object WebLinks {
    private const val MAX_URL_LENGTH = 8192

    fun normalizeWebUrl(raw: String?): String? {
        val trimmed = raw?.trim() ?: return null
        if (trimmed.isEmpty() || trimmed.length > MAX_URL_LENGTH) return null
        val uri = try { trimmed.toUri() } catch (_: Throwable) { return null }
        val scheme = uri.scheme?.lowercase(Locale.ROOT) ?: return null
        if (scheme != "http" && scheme != "https") return null
        if (uri.host.isNullOrBlank()) return null
        return trimmed
    }

    fun isWebUrl(raw: String?): Boolean = normalizeWebUrl(raw) != null

    fun displayHost(raw: String?): String {
        val uri = try { (raw ?: return "").toUri() } catch (_: Throwable) { return raw.orEmpty() }
        return uri.host?.removePrefix("www.") ?: raw.orEmpty()
    }
}
