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

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Bitmap
import android.net.Uri
import android.net.http.SslError
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.MotionEvent
import android.view.View
import android.webkit.CookieManager
import android.webkit.GeolocationPermissions
import android.webkit.JsPromptResult
import android.webkit.JsResult
import android.webkit.PermissionRequest
import android.webkit.RenderProcessGoneDetail
import android.webkit.ServiceWorkerClient
import android.webkit.ServiceWorkerController
import android.webkit.SslErrorHandler
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebStorage
import android.webkit.WebView
import android.webkit.WebViewClient
import android.webkit.WebViewDatabase
import java.io.ByteArrayInputStream
import java.util.concurrent.atomic.AtomicBoolean
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import androidx.webkit.WebViewRenderProcess
import androidx.webkit.WebViewRenderProcessClient
import java.util.Locale

enum class BrowserLoadError { NETWORK, CERTIFICATE, RENDERER_CRASHED }

@Stable
class IsolatedWebSession(private val context: Context, private val darkMode: Boolean) {
    var url by mutableStateOf("")
        private set
    var title by mutableStateOf("")
        private set
    var progress by mutableFloatStateOf(0f)
        private set
    var isLoading by mutableStateOf(false)
        private set
    var canGoBack by mutableStateOf(false)
        private set
    var canGoForward by mutableStateOf(false)
        private set
    var isSecure by mutableStateOf(false)
        private set
    var loadError by mutableStateOf<BrowserLoadError?>(null)
        private set
    var pendingLink by mutableStateOf<String?>(null)
    var pendingLinkMessage by mutableStateOf<String?>(null)
        private set
    var findMatches by mutableIntStateOf(0)
        private set
    var findActiveIndex by mutableIntStateOf(0)
        private set
    var textZoom by mutableIntStateOf(100)
        private set
    var isDesktopMode by mutableStateOf(false)
        private set
    var webView by mutableStateOf<WebView?>(null)
        private set
    var isRendererUnresponsive by mutableStateOf(false)
        private set
    var fullscreenCustomView by mutableStateOf<View?>(null)
        private set

    private val mainHandler = Handler(Looper.getMainLooper())
    private var defaultUserAgent: String = ""
    private var activeUnresponsiveRenderer: WebViewRenderProcess? = null
    private var customViewCallback: WebChromeClient.CustomViewCallback? = null
    private var lastAutoRecoveredCrashUrl: String? = null
    private var terminatedByUserForUrl: String? = null
    @Volatile
    private var destroyed: Boolean = false
    private var loadGeneration: Int = 0
    private var lastUserTouchUptimeMs: Long = 0L
    var downloadBlockedMessage: String = ""

    fun attach(initialUrl: String) {
        if (destroyed || webView != null || loadGeneration > 0) return
        val targetGen = ++loadGeneration
        url = initialUrl
        isSecure = initialUrl.startsWith("https://", ignoreCase = true)
        installEphemeralServiceWorkerBlocker()
        wipeBrowsingData {
            if (destroyed || targetGen != loadGeneration || webView != null) return@wipeBrowsingData
            webView = createWebView().also { it.loadUrl(initialUrl) }
        }
    }

    fun loadUrl(target: String) {
        if (destroyed) return
        val safe = WebLinks.normalizeWebUrl(target) ?: return
        loadError = null
        terminatedByUserForUrl = null
        webView?.loadUrl(safe)
    }

    fun reload() {
        if (destroyed) return
        loadError = null
        lastAutoRecoveredCrashUrl = null
        terminatedByUserForUrl = null
        isRendererUnresponsive = false
        activeUnresponsiveRenderer = null
        val wv = webView ?: run {
            val targetUrl = WebLinks.normalizeWebUrl(url) ?: return
            val targetGen = ++loadGeneration
            wipeBrowsingData {
                if (destroyed || targetGen != loadGeneration || webView != null) return@wipeBrowsingData
                webView = createWebView().also { it.loadUrl(targetUrl) }
            }
            return
        }
        if (wv.url.isNullOrBlank() || wv.url == "about:blank") loadUrl(url) else wv.reload()
    }

    fun dismissUnresponsiveWarning() {
        isRendererUnresponsive = false
    }

    fun terminateHungRenderer() {
        val proc = activeUnresponsiveRenderer
        activeUnresponsiveRenderer = null
        isRendererUnresponsive = false
        terminatedByUserForUrl = url
        val terminated = if (proc != null) {
            try { proc.terminate() } catch (_: Throwable) { false }
        } else {
            false
        }
        if (!terminated) {
            val wv = webView
            webView = null
            exitFullscreenCustomView()
            isLoading = false
            loadError = BrowserLoadError.RENDERER_CRASHED
            if (wv != null) {
                try {
                    wv.stopLoading()
                    wv.loadUrl("about:blank")
                    (wv.parent as? android.view.ViewGroup)?.removeView(wv)
                    wv.destroy()
                } catch (_: Throwable) {}
            }
        }
    }

    fun exitFullscreenCustomView() {
        try { customViewCallback?.onCustomViewHidden() } catch (_: Throwable) {}
        customViewCallback = null
        fullscreenCustomView = null
    }

    fun stop() {
        webView?.stopLoading()
    }

    fun goBack() {
        webView?.takeIf { it.canGoBack() }?.goBack()
    }

    fun goForward() {
        webView?.takeIf { it.canGoForward() }?.goForward()
    }

    fun setZoom(percent: Int) {
        val clamped = percent.coerceIn(MIN_ZOOM, MAX_ZOOM)
        textZoom = clamped
        webView?.settings?.textZoom = clamped
    }

    fun toggleDesktopMode() {
        val wv = webView ?: return
        isDesktopMode = !isDesktopMode
        wv.settings.userAgentString = if (isDesktopMode) desktopUserAgent(defaultUserAgent) else defaultUserAgent
        wv.settings.loadWithOverviewMode = true
        wv.settings.useWideViewPort = true
        wv.reload()
    }

    fun find(query: String) {
        val wv = webView ?: return
        if (query.isBlank()) {
            clearFind()
        } else {
            wv.findAllAsync(query)
        }
    }

    fun findNext(forward: Boolean) {
        webView?.findNext(forward)
    }

    fun clearFind() {
        findMatches = 0
        findActiveIndex = 0
        webView?.clearMatches()
    }

    fun dismissLink() {
        pendingLink = null
        pendingLinkMessage = null
    }

    fun destroy() {
        if (destroyed) return
        destroyed = true
        exitFullscreenCustomView()
        webView?.let { wv ->
            webView = null
            try {
                wv.stopLoading()
                wv.loadUrl("about:blank")
                wv.clearHistory()
                wv.clearCache(true)
                wv.clearFormData()
                (wv.parent as? android.view.ViewGroup)?.removeView(wv)
                wv.removeAllViews()
                wv.destroy()
            } catch (_: Throwable) {
            }
        }
        wipeBrowsingData()
    }

    private fun installEphemeralServiceWorkerBlocker() {
        try {
            val sw = ServiceWorkerController.getInstance()
            sw.serviceWorkerWebSettings.apply {
                blockNetworkLoads = true
                allowFileAccess = false
                allowContentAccess = false
                cacheMode = WebSettings.LOAD_NO_CACHE
            }
            sw.setServiceWorkerClient(object : ServiceWorkerClient() {
                override fun shouldInterceptRequest(request: WebResourceRequest?): WebResourceResponse =
                    WebResourceResponse(
                        "text/plain",
                        "UTF-8",
                        403,
                        "Service Workers disabled in ephemeral browser",
                        mapOf("Cache-Control" to "no-store"),
                        ByteArrayInputStream(ByteArray(0))
                    )
            })
        } catch (_: Throwable) {
        }
    }

    private fun wipeBrowsingData(onDone: (() -> Unit)? = null) {
        try { WebStorage.getInstance().deleteAllData() } catch (_: Throwable) {}
        try {
            val db = WebViewDatabase.getInstance(context)
            db.clearHttpAuthUsernamePassword()
        } catch (_: Throwable) {
        }
        installEphemeralServiceWorkerBlocker()
        val fired = AtomicBoolean(false)
        val finish = {
            if (fired.compareAndSet(false, true) && onDone != null) {
                mainHandler.post { onDone() }
            }
        }
        if (onDone != null) {
            mainHandler.postDelayed({ finish() }, STORAGE_WIPE_TIMEOUT_MS)
        }
        try {
            val cm = CookieManager.getInstance()
            cm.removeAllCookies { _ ->
                try { cm.flush() } catch (_: Throwable) {}
                finish()
            }
        } catch (_: Throwable) {
            finish()
        }
    }

    private fun showLink(target: String, message: String? = null) {
        val trimmed = target.trim()
        if (trimmed.isEmpty() || trimmed.length > MAX_LINK_URL_LENGTH) return
        val lower = trimmed.lowercase(Locale.ROOT)
        if (lower.startsWith("data:") || lower.startsWith("blob:") || lower.startsWith("javascript:")) return
        pendingLinkMessage = message
        pendingLink = trimmed
    }

    @SuppressLint("SetJavaScriptEnabled", "ClickableViewAccessibility")
    private fun createWebView(): WebView = WebView(context).apply {
        importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO_EXCLUDE_DESCENDANTS
        isLongClickable = true
        setRendererPriorityPolicy(WebView.RENDERER_PRIORITY_IMPORTANT, true)
        setOnTouchListener { _, event ->
            if (event.actionMasked == MotionEvent.ACTION_DOWN || event.actionMasked == MotionEvent.ACTION_UP) {
                lastUserTouchUptimeMs = SystemClock.uptimeMillis()
            }
            false
        }
        settings.apply {
            javaScriptEnabled = true
            javaScriptCanOpenWindowsAutomatically = false
            setSupportMultipleWindows(false)
            domStorageEnabled = true
            @Suppress("DEPRECATION")
            databaseEnabled = false
            allowFileAccess = false
            allowContentAccess = false
            @Suppress("DEPRECATION")
            allowFileAccessFromFileURLs = false
            @Suppress("DEPRECATION")
            allowUniversalAccessFromFileURLs = false
            setGeolocationEnabled(false)
            mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
            safeBrowsingEnabled = true
            mediaPlaybackRequiresUserGesture = true
            builtInZoomControls = true
            displayZoomControls = false
            useWideViewPort = true
            loadWithOverviewMode = true
            cacheMode = WebSettings.LOAD_NO_CACHE
            textZoom = this@IsolatedWebSession.textZoom
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                isAlgorithmicDarkeningAllowed = darkMode
            }
        }
        defaultUserAgent = settings.userAgentString.orEmpty()
        if (isDesktopMode && defaultUserAgent.isNotEmpty()) {
            settings.userAgentString = desktopUserAgent(defaultUserAgent)
        }
        CookieManager.getInstance().setAcceptCookie(true)
        CookieManager.getInstance().setAcceptThirdPartyCookies(this, false)
        if (WebViewFeature.isFeatureSupported(WebViewFeature.WEB_VIEW_RENDERER_CLIENT_BASIC_USAGE)) {
            try {
                WebViewCompat.setWebViewRenderProcessClient(
                    this,
                    object : WebViewRenderProcessClient() {
                        override fun onRenderProcessUnresponsive(view: WebView, renderer: WebViewRenderProcess?) {
                            mainHandler.post {
                                if (!destroyed && this@IsolatedWebSession.webView === view) {
                                    activeUnresponsiveRenderer = renderer
                                    isRendererUnresponsive = true
                                }
                            }
                        }

                        override fun onRenderProcessResponsive(view: WebView, renderer: WebViewRenderProcess?) {
                            mainHandler.post {
                                if (!destroyed && this@IsolatedWebSession.webView === view) {
                                    activeUnresponsiveRenderer = null
                                    isRendererUnresponsive = false
                                }
                            }
                        }
                    }
                )
            } catch (_: Throwable) {}
        }
        setFindListener { activeMatchOrdinal, numberOfMatches, isDoneCounting ->
            if (!destroyed && this@IsolatedWebSession.webView === this && isDoneCounting) {
                this@IsolatedWebSession.findMatches = numberOfMatches
                this@IsolatedWebSession.findActiveIndex = if (numberOfMatches > 0) activeMatchOrdinal + 1 else 0
            }
        }
        setDownloadListener { downloadUrl, _, _, _, _ ->
            if (destroyed || this@IsolatedWebSession.webView !== this) return@setDownloadListener
            val hasRecentUserTouch = (SystemClock.uptimeMillis() - lastUserTouchUptimeMs) in 0L..USER_GESTURE_WINDOW_MS
            if (!hasRecentUserTouch) return@setDownloadListener
            val normalized = downloadUrl
                ?.takeIf { it.length <= MAX_LINK_URL_LENGTH }
                ?.let { WebLinks.normalizeWebUrl(it) }
            if (normalized != null) {
                showLink(normalized, downloadBlockedMessage)
            }
        }
        setOnLongClickListener { view ->
            if (destroyed || this@IsolatedWebSession.webView !== view) return@setOnLongClickListener false
            val hit = (view as WebView).hitTestResult
            val extra = hit.extra?.trim()
            when (hit.type) {
                WebView.HitTestResult.SRC_ANCHOR_TYPE,
                WebView.HitTestResult.SRC_IMAGE_ANCHOR_TYPE,
                WebView.HitTestResult.IMAGE_TYPE -> {
                    val lower = extra?.lowercase(Locale.ROOT).orEmpty()
                    if (!extra.isNullOrBlank() &&
                        extra.length <= MAX_LINK_URL_LENGTH &&
                        !lower.startsWith("data:") &&
                        !lower.startsWith("blob:") &&
                        !lower.startsWith("javascript:")
                    ) {
                        showLink(extra)
                        true
                    } else {
                        false
                    }
                }
                else -> false
            }
        }
        webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
                if (destroyed || this@IsolatedWebSession.webView !== view) return true
                val target = request.url ?: return true
                val scheme = target.scheme?.lowercase(Locale.ROOT)
                if (scheme == "http" || scheme == "https") return false
                if (request.isForMainFrame && request.hasGesture()) showLink(target.toString())
                return true
            }

            override fun onPageStarted(view: WebView, startedUrl: String?, favicon: Bitmap?) {
                if (destroyed || this@IsolatedWebSession.webView !== view) return
                this@IsolatedWebSession.isLoading = true
                this@IsolatedWebSession.loadError = null
                startedUrl?.let {
                    this@IsolatedWebSession.url = it
                    this@IsolatedWebSession.isSecure = it.startsWith("https://", ignoreCase = true)
                }
                refreshNavigation(view)
            }

            override fun onPageFinished(view: WebView, finishedUrl: String?) {
                if (destroyed || this@IsolatedWebSession.webView !== view) return
                this@IsolatedWebSession.isLoading = false
                this@IsolatedWebSession.progress = 1f
                finishedUrl?.takeIf { it != "about:blank" }?.let {
                    this@IsolatedWebSession.url = it
                    this@IsolatedWebSession.isSecure = it.startsWith("https://", ignoreCase = true)
                }
                view.title?.takeIf { it.isNotBlank() && it != "about:blank" }?.let { this@IsolatedWebSession.title = it }
                refreshNavigation(view)
            }

            override fun doUpdateVisitedHistory(view: WebView, historyUrl: String?, isReload: Boolean) {
                if (destroyed || this@IsolatedWebSession.webView !== view) return
                historyUrl?.takeIf { it != "about:blank" }?.let { this@IsolatedWebSession.url = it }
                refreshNavigation(view)
            }

            override fun onReceivedError(view: WebView, request: WebResourceRequest, error: WebResourceError) {
                if (destroyed || this@IsolatedWebSession.webView !== view) return
                if (request.isForMainFrame) {
                    this@IsolatedWebSession.loadError = BrowserLoadError.NETWORK
                    this@IsolatedWebSession.isLoading = false
                }
            }

            @SuppressLint("WebViewClientOnReceivedSslError")
            override fun onReceivedSslError(view: WebView, handler: SslErrorHandler, error: SslError) {
                handler.cancel()
                if (destroyed || this@IsolatedWebSession.webView !== view) return
                this@IsolatedWebSession.loadError = BrowserLoadError.CERTIFICATE
                this@IsolatedWebSession.isLoading = false
                this@IsolatedWebSession.isSecure = false
            }

            override fun onRenderProcessGone(view: WebView, detail: RenderProcessGoneDetail): Boolean {
                val lastUrl = this@IsolatedWebSession.url
                if (!destroyed && this@IsolatedWebSession.webView === view) {
                    exitFullscreenCustomView()
                    this@IsolatedWebSession.webView = null
                    activeUnresponsiveRenderer = null
                    isRendererUnresponsive = false
                    isLoading = false
                    try {
                        (view.parent as? android.view.ViewGroup)?.removeView(view)
                        view.destroy()
                    } catch (_: Throwable) {
                    }
                    val userTerminated = (terminatedByUserForUrl != null && terminatedByUserForUrl == lastUrl)
                    terminatedByUserForUrl = null
                    // Guard against crash-reload loops AND never auto-reload a hung script the user just stopped
                    if (!userTerminated && lastAutoRecoveredCrashUrl != lastUrl && !detail.didCrash()) {
                        lastAutoRecoveredCrashUrl = lastUrl
                        this@IsolatedWebSession.webView = createWebView().also { replacement ->
                            WebLinks.normalizeWebUrl(lastUrl)?.let(replacement::loadUrl)
                        }
                    } else {
                        this@IsolatedWebSession.loadError = BrowserLoadError.RENDERER_CRASHED
                    }
                }
                return true
            }
        }
        webChromeClient = object : WebChromeClient() {
            override fun onProgressChanged(view: WebView, newProgress: Int) {
                if (destroyed || this@IsolatedWebSession.webView !== view) return
                this@IsolatedWebSession.progress = (newProgress / 100f).coerceIn(0f, 1f)
            }

            override fun onReceivedTitle(view: WebView, receivedTitle: String?) {
                if (destroyed || this@IsolatedWebSession.webView !== view) return
                receivedTitle?.takeIf { it.isNotBlank() && it != "about:blank" }?.let { this@IsolatedWebSession.title = it }
            }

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

            override fun onCreateWindow(view: WebView, isDialog: Boolean, isUserGesture: Boolean, resultMsg: android.os.Message?): Boolean = false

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

            override fun onShowCustomView(view: View?, callback: CustomViewCallback?) {
                if (destroyed || this@IsolatedWebSession.webView !== this@apply || view == null) {
                    callback?.onCustomViewHidden()
                    return
                }
                exitFullscreenCustomView()
                customViewCallback = callback
                fullscreenCustomView = view
            }

            override fun onHideCustomView() {
                if (destroyed || this@IsolatedWebSession.webView !== this@apply) return
                customViewCallback = null
                fullscreenCustomView = null
            }
        }
    }

    private fun refreshNavigation(view: WebView) {
        canGoBack = view.canGoBack()
        canGoForward = view.canGoForward()
    }

    companion object {
        const val MIN_ZOOM = 50
        const val MAX_ZOOM = 250
        private const val MAX_LINK_URL_LENGTH = 4096
        private const val USER_GESTURE_WINDOW_MS = 1500L
        private const val STORAGE_WIPE_TIMEOUT_MS = 500L

        fun desktopUserAgent(mobile: String): String {
            if (mobile.isBlank()) return mobile
            return mobile
                .replace(Regex("\\(Linux; Android [^)]*\\)"), "(X11; Linux x86_64)")
                .replace(" Mobile", "")
        }
    }
}
