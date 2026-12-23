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
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.util.Base64
import android.view.PixelCopy
import android.view.View
import android.view.ViewGroup
import android.webkit.CookieManager
import android.webkit.GeolocationPermissions
import android.webkit.JsPromptResult
import android.webkit.JsResult
import android.webkit.PermissionRequest
import android.webkit.RenderProcessGoneDetail
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.graphics.createBitmap
import androidx.core.graphics.scale
import java.nio.charset.StandardCharsets
import java.util.Locale
import java.util.concurrent.atomic.AtomicReference
import kotlin.coroutines.resume
import kotlin.math.roundToInt
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import me.hlebkukleuski.fullfilestudio.browser.OfflineHtmlSandboxDocument
import me.hlebkukleuski.fullfilestudio.ui.browser.LinkActionSheet
import me.hlebkukleuski.fullfilestudio.ui.browser.LocalLinkOpener
import me.hlebkukleuski.fullfilestudio.ui.icons.AppIcons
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
                        if (cont.isActive) {
                            cont.resume(result == PixelCopy.SUCCESS)
                        } else if (!full.isRecycled) {
                            full.recycle()
                        }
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

internal fun extractHtmlEmbeddedDataImages(
    htmlSource: String,
    maxImages: Int = 12,
    isolatedDecoder: ((ByteArray, Int) -> Bitmap?)? = null
): List<Bitmap> {
    if (htmlSource.isEmpty()) return emptyList()
    val out = ArrayList<Bitmap>()
    for (match in DATA_IMAGE_REGEX.findAll(htmlSource)) {
        if (out.size >= maxImages) break
        val b64 = match.groupValues[1].replace("\r", "").replace("\n", "")
        if (b64.isEmpty() || b64.length > 8 * 1024 * 1024) continue
        try {
            val raw = Base64.decode(b64, Base64.DEFAULT)
            if (raw.size <= 32 || raw.size > 6 * 1024 * 1024) continue
            val bmp = if (isolatedDecoder != null) {
                isolatedDecoder(raw, 1440)
            } else {
                val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                BitmapFactory.decodeByteArray(raw, 0, raw.size, bounds)
                val outW = bounds.outWidth
                val outH = bounds.outHeight
                if (outW <= 0 || outH <= 0 ||
                    outW > 16384 || outH > 16384 ||
                    outW.toLong() * outH.toLong() > 64_000_000L
                ) {
                    continue
                }
                var sample = 1
                while (outW / sample > 1440 || outH / sample > 1440) sample *= 2
                val opts = BitmapFactory.Options().apply {
                    inSampleSize = sample
                    inPreferredConfig = Bitmap.Config.ARGB_8888
                }
                BitmapFactory.decodeByteArray(raw, 0, raw.size, opts)
            }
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
internal fun injectSandboxCspHeader(htmlSource: String, cspAndThemeHeader: String): String =
    OfflineHtmlSandboxDocument.injectHeadContentCommentSafe(htmlSource, cspAndThemeHeader)

@Composable
internal fun OfflineHtmlViewer(
    htmlSource: String,
    htmlBrowserZoomPercent: Int,
    searchQuery: String,
    isSearchVisible: Boolean,
    controller: HtmlViewerController,
    blockedExternalUrlPrompt: String?,
    onBlockedUrlChanged: (String?) -> Unit,
    modifier: Modifier = Modifier,
    onOpenInJsSandbox: (() -> Unit)? = null
) {
    val context = LocalContext.current
    val linkOpener = LocalLinkOpener.current
    val palette = LocalAppPalette.current
    val strings = LocalAppStrings.current

    val hasScripts = remember(htmlSource) {
        OfflineHtmlSandboxDocument.containsExecutableScripts(htmlSource)
    }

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
        OfflineHtmlSandboxDocument.prepareDocumentHtml(
            rawHtml = htmlSource,
            javascriptEnabled = false,
            isDarkTheme = palette.isDark,
            bgHex = bgHex,
            fgHex = fgHex,
            accentHex = accentHex,
            forceAppTheme = false
        )
    }
    val documentBytes = remember(sandboxedHtml) {
        sandboxedHtml.toByteArray(StandardCharsets.UTF_8)
    }
    val documentBytesRef = remember { AtomicReference(documentBytes) }
    documentBytesRef.set(documentBytes)

    var rendererCrashed by remember { mutableStateOf(false) }
    var webViewGeneration by remember { mutableIntStateOf(0) }
    val currentOnBlockedUrlChanged by androidx.compose.runtime.rememberUpdatedState(onBlockedUrlChanged)

    val webView = remember(context, webViewGeneration) {
        WebView(context).apply {
            importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO_EXCLUDE_DESCENDANTS
            setRendererPriorityPolicy(WebView.RENDERER_PRIORITY_IMPORTANT, true)
            settings.apply {
                javaScriptEnabled = false
                javaScriptCanOpenWindowsAutomatically = false
                setSupportMultipleWindows(false)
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
                safeBrowsingEnabled = false
                cacheMode = WebSettings.LOAD_NO_CACHE
                builtInZoomControls = true
                displayZoomControls = false
                useWideViewPort = true
                loadWithOverviewMode = true
                defaultTextEncodingName = "UTF-8"
            }
            try {
                CookieManager.getInstance().setAcceptCookie(false)
                CookieManager.getInstance().setAcceptThirdPartyCookies(this, false)
            } catch (_: Throwable) {}
            webViewClient = object : WebViewClient() {
                override fun shouldInterceptRequest(
                    view: WebView?,
                    request: WebResourceRequest?
                ): WebResourceResponse? = OfflineHtmlSandboxDocument.interceptRequest(
                    url = request?.url,
                    documentBytes = documentBytesRef.get(),
                    javascriptEnabled = false,
                    isForMainFrame = request?.isForMainFrame ?: false
                )

                override fun shouldOverrideUrlLoading(
                    view: WebView?,
                    request: WebResourceRequest?
                ): Boolean {
                    val targetUrl = request?.url?.toString() ?: return true
                    if (OfflineHtmlSandboxDocument.isInDocumentNavigation(targetUrl)) {
                        return false
                    }
                    if (OfflineHtmlSandboxDocument.isVirtualOriginUrl(targetUrl)) {
                        return true
                    }
                    if (request.isForMainFrame && request.hasGesture()) {
                        val lower = targetUrl.trim().lowercase(Locale.ROOT)
                        if (targetUrl.length <= 4096 &&
                            !lower.startsWith("data:") &&
                            !lower.startsWith("blob:") &&
                            !lower.startsWith("javascript:")
                        ) {
                            currentOnBlockedUrlChanged(targetUrl)
                        }
                    }
                    return true
                }

                override fun onRenderProcessGone(view: WebView, detail: RenderProcessGoneDetail): Boolean {
                    controller.attach(null)
                    rendererCrashed = true
                    try {
                        (view.parent as? ViewGroup)?.removeView(view)
                        view.destroy()
                    } catch (_: Throwable) {}
                    return true
                }
            }
            webChromeClient = object : WebChromeClient() {
                override fun onPermissionRequest(request: PermissionRequest) {
                    request.deny()
                }

                override fun onGeolocationPermissionsShowPrompt(origin: String?, callback: GeolocationPermissions.Callback) {
                    callback.invoke(origin, false, false)
                }

                override fun onShowFileChooser(
                    webView: WebView,
                    filePathCallback: ValueCallback<Array<Uri>>,
                    fileChooserParams: FileChooserParams
                ): Boolean {
                    filePathCallback.onReceiveValue(null)
                    return true
                }

                override fun onCreateWindow(
                    view: WebView,
                    isDialog: Boolean,
                    isUserGesture: Boolean,
                    resultMsg: android.os.Message?
                ): Boolean = false

                override fun onJsAlert(view: WebView?, url: String?, message: String?, result: JsResult?): Boolean {
                    result?.cancel()
                    return true
                }

                override fun onJsConfirm(view: WebView?, url: String?, message: String?, result: JsResult?): Boolean {
                    result?.cancel()
                    return true
                }

                override fun onJsPrompt(
                    view: WebView?,
                    url: String?,
                    message: String?,
                    defaultValue: String?,
                    result: JsPromptResult?
                ): Boolean {
                    result?.cancel()
                    return true
                }

                override fun onJsBeforeUnload(view: WebView?, url: String?, message: String?, result: JsResult?): Boolean {
                    result?.confirm()
                    return true
                }
            }
        }
    }

    DisposableEffect(webView, controller) {
        if (!rendererCrashed) {
            controller.attach(webView)
        }
        onDispose {
            controller.attach(null)
            try {
                webView.stopLoading()
                webView.loadUrl("about:blank")
                webView.clearHistory()
                webView.clearCache(true)
                (webView.parent as? ViewGroup)?.removeView(webView)
                webView.removeAllViews()
                webView.destroy()
            } catch (_: Throwable) {}
        }
    }

    LaunchedEffect(searchQuery, isSearchVisible, webView, rendererCrashed) {
        if (!rendererCrashed && isSearchVisible && searchQuery.trim().isNotEmpty()) {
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

    Column(modifier = modifier.fillMaxSize()) {
        if (hasScripts && onOpenInJsSandbox != null) {
            Surface(color = palette.surfaceElevated) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 12.dp, vertical = 6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Icon(
                        imageVector = AppIcons.Lock,
                        contentDescription = null,
                        tint = palette.accent,
                        modifier = Modifier.size(16.dp)
                    )
                    Text(
                        text = strings.htmlSandboxScriptHint,
                        color = palette.secondaryText,
                        fontSize = 12.sp,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f)
                    )
                    OutlinedButton(
                        onClick = onOpenInJsSandbox,
                        shape = RoundedCornerShape(10.dp),
                        border = BorderStroke(1.dp, palette.accent.copy(alpha = 0.6f)),
                        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
                        modifier = Modifier.height(34.dp)
                    ) {
                        Icon(
                            imageVector = AppIcons.Play,
                            contentDescription = null,
                            tint = palette.accent,
                            modifier = Modifier.size(14.dp)
                        )
                        Spacer(Modifier.width(4.dp))
                        Text(
                            text = strings.openHtmlJsSandboxButton,
                            color = palette.accent,
                            fontSize = 12.sp,
                            fontWeight = FontWeight.SemiBold,
                            maxLines = 1
                        )
                    }
                }
            }
            HorizontalDivider(color = palette.border)
        }

        Box(modifier = Modifier.weight(1f).fillMaxWidth()) {
            if (!rendererCrashed) {
                key(webView) {
                    AndroidView(
                        factory = { webView },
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
                            if (view.tag !== sandboxedHtml) {
                                view.tag = sandboxedHtml
                                view.loadUrl(OfflineHtmlSandboxDocument.ENTRY_URL)
                            }
                        },
                        modifier = Modifier.fillMaxSize()
                    )
                }
            } else {
                Column(
                    modifier = Modifier
                        .fillMaxSize()
                        .background(palette.background)
                        .padding(24.dp),
                    verticalArrangement = Arrangement.Center,
                    horizontalAlignment = Alignment.CenterHorizontally
                ) {
                    Icon(
                        AppIcons.Lock,
                        contentDescription = null,
                        tint = palette.accent,
                        modifier = Modifier.size(36.dp)
                    )
                    Spacer(Modifier.height(12.dp))
                    Text(
                        text = strings.htmlSandboxRendererCrashedTitle,
                        color = palette.primaryText,
                        fontWeight = FontWeight.Bold,
                        fontSize = 18.sp,
                        textAlign = TextAlign.Center
                    )
                    Spacer(Modifier.height(8.dp))
                    Text(
                        text = strings.htmlSandboxRendererCrashedSubtitle,
                        color = palette.secondaryText,
                        fontSize = 14.sp,
                        textAlign = TextAlign.Center
                    )
                    Spacer(Modifier.height(16.dp))
                    Button(
                        onClick = {
                            rendererCrashed = false
                            webViewGeneration++
                        }
                    ) {
                        Text(strings.browserRetryAction)
                    }
                }
            }
        }
    }
}
