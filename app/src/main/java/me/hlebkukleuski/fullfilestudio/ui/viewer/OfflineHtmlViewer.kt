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

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color as AndroidColor
import android.graphics.Rect
import android.os.Handler
import android.os.Looper
import android.util.Base64
import android.view.PixelCopy
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.graphics.createBitmap
import androidx.core.graphics.scale
import java.io.ByteArrayInputStream
import java.util.Locale
import kotlin.coroutines.resume
import kotlin.math.roundToInt
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import me.hlebkukleuski.fullfilestudio.ui.browser.LinkActionSheet
import me.hlebkukleuski.fullfilestudio.ui.browser.LocalLinkOpener
import me.hlebkukleuski.fullfilestudio.ui.theme.LocalAppPalette
import me.hlebkukleuski.fullfilestudio.ui.theme.LocalAppStrings

@Stable
internal class HtmlViewerController {
    private var attachedWebView: WebView? = null
    private var activeFindQuery: String? = null
    @Volatile var lastDomMatchCount: Int = -1
        private set

    internal fun attach(webView: WebView?) {
        attachedWebView = webView
        activeFindQuery = null
        webView?.setFindListener { _, numberOfMatches, isDoneCounting ->
            if (isDoneCounting) {
                lastDomMatchCount = numberOfMatches
            }
        }
    }

    internal fun syncLiveQuery(query: String) {
        val wv = attachedWebView ?: return
        val normalized = query.trim()
        if (normalized.isEmpty()) {
            clearMatches()
            return
        }
        if (activeFindQuery != normalized) {
            activeFindQuery = normalized
            lastDomMatchCount = -1
            wv.findAllAsync(normalized)
        }
    }

    fun findAndAdvance(query: String) {
        val wv = attachedWebView ?: return
        val normalized = query.trim()
        if (normalized.isEmpty()) return
        if (activeFindQuery == normalized) {
            wv.findNext(true)
        } else {
            activeFindQuery = normalized
            lastDomMatchCount = -1
            wv.findAllAsync(normalized)
        }
    }

    fun clearMatches() {
        activeFindQuery = null
        lastDomMatchCount = -1
        attachedWebView?.clearMatches()
    }

    suspend fun captureRenderedSnapshot(maxDim: Int = 1440): Bitmap? = withContext(Dispatchers.Main.immediate) {
        val wv = attachedWebView ?: return@withContext null
        val w = wv.width
        val h = wv.height
        if (w <= 0 || h <= 0) return@withContext null
        val scale = minOf(1f, maxDim.toFloat() / maxOf(w, h).coerceAtLeast(1))
        val targetW = (w * scale).roundToInt().coerceIn(16, maxDim)
        val targetH = (h * scale).roundToInt().coerceIn(16, maxDim)
        copyFromWindow(wv, w, h, targetW, targetH)?.let { return@withContext it }
        val bmp = try {
            createBitmap(targetW, targetH)
        } catch (_: Throwable) {
            return@withContext null
        }
        try {
            val canvas = Canvas(bmp)
            canvas.drawColor(AndroidColor.WHITE)
            canvas.scale(scale, scale)
            canvas.translate(-wv.scrollX.toFloat(), -wv.scrollY.toFloat())
            wv.draw(canvas)
            bmp
        } catch (_: Throwable) {
            if (!bmp.isRecycled) bmp.recycle()
            null
        }
    }

    /**
     * A hardware-accelerated Chromium WebView paints a blank frame when `View.draw` targets a software
     * bitmap canvas, so a fully visible attached WebView is read back from the compositor with PixelCopy.
     * Returns null when the view is detached, clipped by the window, or the copy fails, so the caller
     * can fall back to the software draw path.
     */
    private suspend fun copyFromWindow(wv: WebView, w: Int, h: Int, targetW: Int, targetH: Int): Bitmap? {
        if (!wv.isAttachedToWindow || !wv.isShown) return null
        val window = wv.context.findActivity()?.window ?: return null
        val decor = window.decorView
        val location = IntArray(2)
        wv.getLocationInWindow(location)
        val src = Rect(location[0], location[1], location[0] + w, location[1] + h)
        if (src.left < 0 || src.top < 0 || src.right > decor.width || src.bottom > decor.height) return null
        val full = try {
            createBitmap(w, h)
        } catch (_: Throwable) {
            return null
        }
        val copied = suspendCancellableCoroutine { cont ->
            try {
                PixelCopy.request(
                    window,
                    src,
                    full,
                    PixelCopy.OnPixelCopyFinishedListener { result ->
                        if (cont.isActive) cont.resume(result == PixelCopy.SUCCESS)
                    },
                    Handler(Looper.getMainLooper())
                )
            } catch (_: Throwable) {
                if (cont.isActive) cont.resume(false)
            }
        }
        if (!copied) {
            full.recycle()
            return null
        }
        if (targetW == w && targetH == h) return full
        val scaled = full.scale(targetW, targetH)
        if (scaled !== full) full.recycle()
        return scaled
    }
}

private fun Context.findActivity(): Activity? {
    var current: Context = this
    while (current is ContextWrapper) {
        if (current is Activity) return current
        current = current.baseContext
    }
    return null
}

private val DATA_IMAGE_REGEX = Regex(
    """data:image/(?:png|jpe?g|webp|gif|bmp)(?:;[a-zA-Z0-9=+/_-]+)*;base64,([A-Za-z0-9+/=\r\n]+)""",
    RegexOption.IGNORE_CASE
)

internal fun extractHtmlEmbeddedDataImages(htmlSource: String, maxImages: Int = 12): List<Bitmap> {
    if (htmlSource.isEmpty()) return emptyList()
    val out = ArrayList<Bitmap>()
    for (match in DATA_IMAGE_REGEX.findAll(htmlSource)) {
        if (out.size >= maxImages) break
        val b64 = match.groupValues[1].replace("\r", "").replace("\n", "")
        if (b64.isEmpty() || b64.length > 8 * 1024 * 1024) continue
        try {
            val raw = Base64.decode(b64, Base64.DEFAULT)
            if (raw.size <= 32) continue
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeByteArray(raw, 0, raw.size, bounds)
            var sample = 1
            while (bounds.outWidth / sample > 1440 || bounds.outHeight / sample > 1440) sample *= 2
            val opts = BitmapFactory.Options().apply {
                inSampleSize = sample
                inPreferredConfig = Bitmap.Config.ARGB_8888
            }
            val bmp = BitmapFactory.decodeByteArray(raw, 0, raw.size, opts)
            if (bmp != null && bmp.width >= 16 && bmp.height >= 16) {
                out.add(bmp)
            } else {
                bmp?.recycle()
            }
        } catch (_: Throwable) {}
    }
    return out
}

/**
 * Comment-aware HTML `<head>` injector that skips `<!-- ... -->` HTML comments and `<!DOCTYPE ...>`
 * declarations before locating an opening `<head>` tag, preventing `<!-- <head> --><head>` comment
 * smuggling from neutralizing the injected Content-Security-Policy `<meta>` tag.
 */
internal fun injectSandboxCspHeader(htmlSource: String, cspAndThemeHeader: String): String {
    var i = 0
    val len = htmlSource.length
    var htmlOpenTagEnd = -1
    var doctypeEnd = -1

    while (i < len) {
        val lt = htmlSource.indexOf('<', i)
        if (lt < 0) break
        if (lt + 4 <= len && htmlSource.startsWith("<!--", lt)) {
            val closeComment = htmlSource.indexOf("-->", lt + 4)
            if (closeComment < 0) break
            i = closeComment + 3
            continue
        }
        if (lt + 9 <= len && htmlSource.regionMatches(lt, "<!doctype", 0, 9, ignoreCase = true)) {
            val gt = htmlSource.indexOf('>', lt + 9)
            if (gt < 0) break
            doctypeEnd = gt + 1
            i = gt + 1
            continue
        }
        if (lt + 5 <= len && htmlSource.regionMatches(lt, "<head", 0, 5, ignoreCase = true) &&
            (lt + 5 == len || htmlSource[lt + 5].isWhitespace() || htmlSource[lt + 5] == '>' || htmlSource[lt + 5] == '/')
        ) {
            val gt = findTagCloseOutsideQuotes(htmlSource, lt + 5)
            if (gt >= 0) {
                return buildString(len + cspAndThemeHeader.length + 16) {
                    append(htmlSource, 0, gt + 1)
                    append('\n')
                    append(cspAndThemeHeader)
                    append(htmlSource, gt + 1, len)
                }
            }
            break
        }
        if (htmlOpenTagEnd < 0 && lt + 5 <= len && htmlSource.regionMatches(lt, "<html", 0, 5, ignoreCase = true) &&
            (lt + 5 == len || htmlSource[lt + 5].isWhitespace() || htmlSource[lt + 5] == '>')
        ) {
            val gt = findTagCloseOutsideQuotes(htmlSource, lt + 5)
            if (gt >= 0) {
                htmlOpenTagEnd = gt + 1
                i = gt + 1
                continue
            }
        }
        val nextGt = findTagCloseOutsideQuotes(htmlSource, lt + 1)
        i = if (nextGt >= 0) nextGt + 1 else lt + 1
    }

    if (htmlOpenTagEnd >= 0) {
        return buildString(len + cspAndThemeHeader.length + 32) {
            append(htmlSource, 0, htmlOpenTagEnd)
            append("<head>")
            append(cspAndThemeHeader)
            append("</head>")
            append(htmlSource, htmlOpenTagEnd, len)
        }
    }
    if (doctypeEnd >= 0) {
        return buildString(len + cspAndThemeHeader.length + 48) {
            append(htmlSource, 0, doctypeEnd)
            append("<html><head>")
            append(cspAndThemeHeader)
            append("</head><body>")
            append(htmlSource, doctypeEnd, len)
            append("</body></html>")
        }
    }
    return "<!DOCTYPE html><html><head>$cspAndThemeHeader</head><body>$htmlSource</body></html>"
}

private fun findTagCloseOutsideQuotes(src: String, startIdx: Int): Int {
    var quote: Char = '\u0000'
    var idx = startIdx
    while (idx < src.length) {
        val ch = src[idx]
        if (quote != '\u0000') {
            if (ch == quote) quote = '\u0000'
        } else {
            if (ch == '"' || ch == '\'') quote = ch
            else if (ch == '>') return idx
        }
        idx++
    }
    return -1
}

@Composable
internal fun OfflineHtmlViewer(
    htmlSource: String,
    htmlBrowserZoomPercent: Int,
    searchQuery: String,
    isSearchVisible: Boolean,
    controller: HtmlViewerController,
    blockedExternalUrlPrompt: String?,
    onBlockedUrlChanged: (String?) -> Unit,
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current
    val linkOpener = LocalLinkOpener.current
    val palette = LocalAppPalette.current
    val strings = LocalAppStrings.current

    val bgHex = remember(palette.canvasBackground) {
        String.format(
            Locale.US,
            "#%02X%02X%02X",
            (palette.canvasBackground.red * 255).roundToInt().coerceIn(0, 255),
            (palette.canvasBackground.green * 255).roundToInt().coerceIn(0, 255),
            (palette.canvasBackground.blue * 255).roundToInt().coerceIn(0, 255)
        )
    }
    val fgHex = remember(palette.primaryText) {
        String.format(
            Locale.US,
            "#%02X%02X%02X",
            (palette.primaryText.red * 255).roundToInt().coerceIn(0, 255),
            (palette.primaryText.green * 255).roundToInt().coerceIn(0, 255),
            (palette.primaryText.blue * 255).roundToInt().coerceIn(0, 255)
        )
    }
    val accentHex = remember(palette.accent) {
        String.format(
            Locale.US,
            "#%02X%02X%02X",
            (palette.accent.red * 255).roundToInt().coerceIn(0, 255),
            (palette.accent.green * 255).roundToInt().coerceIn(0, 255),
            (palette.accent.blue * 255).roundToInt().coerceIn(0, 255)
        )
    }

    val sandboxedHtml = remember(htmlSource, bgHex, fgHex, accentHex, palette.isDark) {
        val cspAndThemeHeader = """
            <meta charset="UTF-8">
            <meta name="viewport" content="width=device-width, initial-scale=1.0">
            <meta http-equiv="Content-Security-Policy" content="default-src 'none'; script-src 'none'; object-src 'none'; style-src 'unsafe-inline' data:; img-src data: blob: about:; font-src data:; media-src data: blob:; connect-src 'none'; form-action 'none';">
            <style id="ffs-theme-defaults">
                :root { color-scheme: ${if (palette.isDark) "dark" else "light"}; }
                html, body {
                    background-color: $bgHex !important;
                    color: $fgHex !important;
                    font-family: sans-serif;
                    line-height: 1.5;
                    margin: 12px;
                    word-wrap: break-word;
                }
                a { color: $accentHex !important; }
                img, svg, video, canvas, table { max-width: 100%; height: auto; }
                pre, code { overflow-x: auto; max-width: 100%; }
            </style>
        """.trimIndent()
        injectSandboxCspHeader(htmlSource, cspAndThemeHeader)
    }

    val webView = remember(context) {
        WebView(context).apply {
            settings.apply {
                javaScriptEnabled = false
                blockNetworkLoads = true
                blockNetworkImage = true
                allowFileAccess = false
                allowContentAccess = false
                @Suppress("DEPRECATION")
                allowFileAccessFromFileURLs = false
                @Suppress("DEPRECATION")
                allowUniversalAccessFromFileURLs = false
                domStorageEnabled = false
                @Suppress("DEPRECATION")
                databaseEnabled = false
                setGeolocationEnabled(false)
                mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
                builtInZoomControls = true
                displayZoomControls = false
                useWideViewPort = true
                loadWithOverviewMode = true
                defaultTextEncodingName = "UTF-8"
            }
        }
    }

    DisposableEffect(webView, controller) {
        controller.attach(webView)
        onDispose {
            controller.attach(null)
            try {
                webView.stopLoading()
                webView.loadUrl("about:blank")
                webView.clearHistory()
                webView.removeAllViews()
                webView.destroy()
            } catch (_: Throwable) {}
        }
    }

    LaunchedEffect(searchQuery, isSearchVisible, webView) {
        if (isSearchVisible && searchQuery.trim().isNotEmpty()) {
            controller.syncLiveQuery(searchQuery)
        } else {
            controller.clearMatches()
        }
    }

    if (blockedExternalUrlPrompt != null) {
        LinkActionSheet(
            url = blockedExternalUrlPrompt,
            linkOpener = linkOpener,
            onDismiss = { onBlockedUrlChanged(null) }
        )
    }

    AndroidView(
        factory = {
            webView.apply {
                webViewClient = object : WebViewClient() {
                    override fun shouldInterceptRequest(
                        view: WebView?,
                        request: WebResourceRequest?
                    ): WebResourceResponse? {
                        val scheme = request?.url?.scheme?.lowercase(Locale.ROOT) ?: ""
                        if (scheme in setOf("about", "data")) {
                            return super.shouldInterceptRequest(view, request)
                        }
                        return WebResourceResponse(
                            "text/plain",
                            "UTF-8",
                            403,
                            "Blocked by FullFileStudio Offline Sandbox",
                            emptyMap(),
                            ByteArrayInputStream(ByteArray(0))
                        )
                    }

                    override fun shouldOverrideUrlLoading(
                        view: WebView?,
                        request: WebResourceRequest?
                    ): Boolean {
                        val targetUrl = request?.url?.toString() ?: return true
                        if (targetUrl.startsWith("about:blank#")) {
                            return false
                        }
                        onBlockedUrlChanged(targetUrl)
                        return true
                    }
                }
            }
        },
        update = { view ->
            view.setBackgroundColor(
                AndroidColor.rgb(
                    (palette.canvasBackground.red * 255).roundToInt(),
                    (palette.canvasBackground.green * 255).roundToInt(),
                    (palette.canvasBackground.blue * 255).roundToInt()
                )
            )
            if (view.settings.textZoom != htmlBrowserZoomPercent) {
                view.settings.textZoom = htmlBrowserZoomPercent
            }
            val contentHash = sandboxedHtml.hashCode()
            if (view.tag != contentHash) {
                view.tag = contentHash
                view.loadDataWithBaseURL(
                    "about:blank",
                    sandboxedHtml,
                    "text/html",
                    "UTF-8",
                    null
                )
            }
        },
        modifier = modifier.fillMaxSize()
    )
}
