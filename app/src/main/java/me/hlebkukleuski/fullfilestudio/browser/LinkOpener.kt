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

object HtmlSandboxProcess {
    const val PROCESS_SUFFIX = ":html_sandbox"
    const val WEBVIEW_DATA_SUFFIX = "html_sandbox"

    @Volatile
    var isKernelSeccompActive: Boolean = false
        internal set

    fun isHtmlSandboxProcess(processName: String?): Boolean = processName?.endsWith(PROCESS_SUFFIX) == true
}

object WebLinks {
    private const val MAX_URL_LENGTH = 8192

    /**
     * Extracts the effective host following WHATWG URL special-scheme (`http:`/`https:`) rules,
     * where backslash `\` terminates the authority just like `/` (preventing `android.net.Uri`
     * spoofing via `https://attacker.example\@trusted.example/path`).
     */
    internal fun extractWhatwgAuthorityHost(trimmed: String): String? {
        val schemeSep = trimmed.indexOf("://")
        if (schemeSep <= 0) return null
        val scheme = trimmed.substring(0, schemeSep).lowercase(Locale.ROOT)
        if (scheme != "http" && scheme != "https") return null
        val afterScheme = schemeSep + 3
        if (afterScheme >= trimmed.length) return null
        var authEnd = trimmed.length
        for (i in afterScheme until trimmed.length) {
            val ch = trimmed[i]
            if (ch == '/' || ch == '\\' || ch == '?' || ch == '#') {
                authEnd = i
                break
            }
            if (ch.code <= 0x20 || ch.code == 0x7F) return null
        }
        if (authEnd <= afterScheme) return null
        val authority = trimmed.substring(afterScheme, authEnd)
        val hostPort = authority.substringAfterLast('@')
        if (hostPort.isEmpty()) return null
        val host = if (hostPort.startsWith("[")) {
            val closeBracket = hostPort.indexOf(']')
            if (closeBracket <= 1) return null
            hostPort.substring(0, closeBracket + 1)
        } else {
            hostPort.substringBefore(':')
        }
        if (host.isBlank() || host.any { it.isWhitespace() || it == '\\' || it == '/' || it == '@' }) return null
        return host.lowercase(Locale.ROOT)
    }

    fun normalizeWebUrl(raw: String?): String? {
        val trimmed = raw?.trim() ?: return null
        if (trimmed.isEmpty() || trimmed.length > MAX_URL_LENGTH) return null
        val whatwgHost = extractWhatwgAuthorityHost(trimmed) ?: return null
        val schemeSep = trimmed.indexOf("://")
        val afterScheme = schemeSep + 3
        // Reject backslash-smuggled authority differentials (`https://evil\@good`) before path start
        val firstSlash = trimmed.indexOf('/', afterScheme)
        val firstBackslash = trimmed.indexOf('\\', afterScheme)
        if (firstBackslash >= 0 && (firstSlash < 0 || firstBackslash < firstSlash)) {
            return null
        }
        val uri = try { trimmed.toUri() } catch (_: Throwable) { return null }
        val scheme = uri.scheme?.lowercase(Locale.ROOT) ?: return null
        if (scheme != "http" && scheme != "https") return null
        if (uri.host.isNullOrBlank() || !uri.host.equals(whatwgHost, ignoreCase = true)) return null
        return trimmed
    }

    fun isWebUrl(raw: String?): Boolean = normalizeWebUrl(raw) != null

    fun displayHost(raw: String?): String {
        val trimmed = raw?.trim() ?: return ""
        if (trimmed.isEmpty()) return ""
        extractWhatwgAuthorityHost(trimmed)?.let { return it.removePrefix("www.") }
        val uri = try { trimmed.toUri() } catch (_: Throwable) { return trimmed }
        return uri.host?.removePrefix("www.") ?: trimmed
    }
}
