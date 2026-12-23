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

import android.Manifest
import android.annotation.SuppressLint
import android.app.Application
import android.content.Context
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.webkit.CookieManager
import android.webkit.GeolocationPermissions
import android.webkit.JsPromptResult
import android.webkit.JsResult
import android.webkit.PermissionRequest
import android.webkit.RenderProcessGoneDetail
import android.webkit.ServiceWorkerClient
import android.webkit.ServiceWorkerController
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebStorage
import android.webkit.WebView
import android.webkit.WebViewClient
import android.webkit.WebViewDatabase
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.webkit.ProxyConfig
import androidx.webkit.ProxyController
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import androidx.webkit.WebViewRenderProcess
import androidx.webkit.WebViewRenderProcessClient
import java.lang.ref.WeakReference
import java.nio.charset.StandardCharsets
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * Production controller for the isolated `:html_sandbox` offline interactive HTML/MHTML WebView.
 *
 * Security layers active inside `:html_sandbox`:
 *  1. Dedicated process (`android:process=":html_sandbox"`) with isolated `html_sandbox` data directory,
 *     zero `AppContainer`, zero `ContentResolver` URI grants, and Chromium's own `isolatedProcess` renderer.
 *  2. Kernel Seccomp-BPF (`SecurityArena.setupHtmlSandboxSeccompBPF`, `TSYNC`) denying all non-`AF_UNIX`
 *     sockets (`AF_INET`, `AF_INET6`, `AF_NETLINK`, `AF_PACKET`, etc.), `execve`, `ptrace`, and `io_uring`.
 *  3. Process-wide Chromium `ProxyController` blackhole (`127.0.0.1:1`, zero bypasses) awaited before
 *     first load so Chromium never resolves external hostnames through Android's `dnsproxyd`.
 *  4. Real HTTP security response headers (`Content-Security-Policy`, `X-DNS-Prefetch-Control: off`,
 *     `Referrer-Policy: no-referrer`, `Permissions-Policy`) served on `https://sandbox.invalid/index.html`,
 *     with `shouldInterceptRequest` + `ServiceWorkerClient` returning 403 for every external request.
 *  5. `WebViewCompat.addDocumentStartJavaScript` freezing/blocking `WebSocket`, `EventSource`,
 *     `RTCPeerConnection`, external `fetch`/`XHR`, `sendBeacon`, hardware/sensor/clipboard-read APIs,
 *     popups, and blocking JS dialogs in every frame before page script parses.
 *  6. Crash (`onRenderProcessGone`) and hang (`onRenderProcessUnresponsive` -> `renderer.terminate()`)
 *     recovery plus complete ephemeral storage wipe on open and close.
 */
@Stable
class HtmlSandboxSession(
    private val context: Context,
    isDarkTheme: Boolean,
    bgHex: String,
    fgHex: String,
    accentHex: String,
    canvasBackgroundArgb: Int,
    initialJavascriptEnabled: Boolean = true,
    initialForceAppTheme: Boolean = false,
    initialTextZoom: Int = 100
) {
    private var isDarkTheme: Boolean = isDarkTheme
    private var lastUserTouchUptimeMs: Long = 0L
    private var bgHex: String = bgHex
    private var fgHex: String = fgHex
    private var accentHex: String = accentHex
    private var canvasBackgroundArgb: Int = canvasBackgroundArgb
    private val mainHandler = Handler(Looper.getMainLooper())
    private val blockedCounter = AtomicInteger(0)
    private val blockedPostPending = AtomicBoolean(false)
    private var rawHtmlSource: String = ""
    @Volatile
    private var preparedHtmlBytes: ByteArray = ByteArray(0)
    private var activeUnresponsiveRenderer: WebViewRenderProcess? = null
    private var customViewCallback: WebChromeClient.CustomViewCallback? = null
    private var loadGeneration: Int = 0
    private var destroyed = false
    private val inSandboxProcess: Boolean =
        HtmlSandboxProcess.isHtmlSandboxProcess(resolveCurrentProcessName())
    private val hasInternetPermission: Boolean = try {
        context.checkSelfPermission(Manifest.permission.INTERNET) == PackageManager.PERMISSION_GRANTED
    } catch (_: Throwable) {
        true
    }

    val isKernelSeccompActive: Boolean = HtmlSandboxProcess.isKernelSeccompActive
    val webViewMajorVersion: Int = detectWebViewMajorVersion()
    val isWebViewOutdated: Boolean = webViewMajorVersion in 1 until MIN_RECOMMENDED_WEBVIEW_MAJOR

    var isJavascriptLockedOut by mutableStateOf(
        shouldLockOutJavascript(
            inSandboxProcess = inSandboxProcess,
            kernelSeccompActive = isKernelSeccompActive,
            hasInternetPermission = hasInternetPermission,
            proxyBlackholeFailed = false
        )
    )
        private set

    var title by mutableStateOf("")
        private set
    var progress by mutableFloatStateOf(0f)
        private set
    var isLoading by mutableStateOf(false)
        private set
    var pageFinishVersion by mutableIntStateOf(0)
        private set
    var canGoBack by mutableStateOf(false)
        private set
    var canGoForward by mutableStateOf(false)
        private set
    var javascriptEnabled by mutableStateOf(initialJavascriptEnabled && !isWebViewOutdated && !isJavascriptLockedOut)
        private set
    var forceAppTheme by mutableStateOf(initialForceAppTheme)
        private set
    var textZoom by mutableIntStateOf(initialTextZoom.coerceIn(MIN_ZOOM, MAX_ZOOM))
        private set
    var findMatches by mutableIntStateOf(0)
        private set
    var findActiveIndex by mutableIntStateOf(0)
        private set
    var blockedRequestsCount by mutableIntStateOf(0)
        private set
    var rendererCrashed by mutableStateOf(false)
        private set
    var isRendererUnresponsive by mutableStateOf(false)
        private set
    var pendingLink by mutableStateOf<String?>(null)
    var pendingLinkMessage by mutableStateOf<String?>(null)
        private set
    var fullscreenCustomView by mutableStateOf<View?>(null)
        private set
    var webView by mutableStateOf<WebView?>(null)
        private set

    var downloadBlockedMessage: String = ""

    fun attach(htmlSource: String, documentTitle: String) {
        if (destroyed || webView != null || loadGeneration > 0) return
        rawHtmlSource = htmlSource
        title = documentTitle
        val targetGen = ++loadGeneration
        installServiceWorkerBlocker()
        wipeSandboxStorage {
            if (destroyed || targetGen != loadGeneration) return@wipeSandboxStorage
            ensureProxyBlackholeInstalled { proxyActive ->
                if (destroyed || targetGen != loadGeneration) return@ensureProxyBlackholeInstalled
                destroyCurrentWebView()
                applyFailClosedPolicy(proxyFailed = !proxyActive)
                val (wv, docStartActive) = createHardenedWebView()
                rebuildPreparedDocumentBytes(docStartActive = docStartActive)
                webView = wv
                wv.loadUrl(OfflineHtmlSandboxDocument.ENTRY_URL)
            }
        }
    }

    fun reload(disableJavascript: Boolean = false) {
        if (destroyed) return
        if (disableJavascript || isJavascriptLockedOut) {
            javascriptEnabled = false
        }
        rendererCrashed = false
        isRendererUnresponsive = false
        activeUnresponsiveRenderer = null
        blockedCounter.set(0)
        blockedRequestsCount = 0
        recreateWebView()
    }

    fun toggleJavascript() {
        if (destroyed || isJavascriptLockedOut) return
        javascriptEnabled = !javascriptEnabled
        rendererCrashed = false
        isRendererUnresponsive = false
        activeUnresponsiveRenderer = null
        blockedCounter.set(0)
        blockedRequestsCount = 0
        recreateWebView()
    }

    fun toggleForceAppTheme() {
        if (destroyed) return
        forceAppTheme = !forceAppTheme
        recreateWebView()
    }

    fun updateThemeColors(
        isDarkTheme: Boolean,
        bgHex: String,
        fgHex: String,
        accentHex: String,
        canvasBackgroundArgb: Int
    ) {
        if (destroyed) return
        if (this.isDarkTheme == isDarkTheme &&
            this.bgHex == bgHex &&
            this.fgHex == fgHex &&
            this.accentHex == accentHex &&
            this.canvasBackgroundArgb == canvasBackgroundArgb
        ) {
            return
        }
        this.isDarkTheme = isDarkTheme
        this.bgHex = bgHex
        this.fgHex = fgHex
        this.accentHex = accentHex
        this.canvasBackgroundArgb = canvasBackgroundArgb
        if (webView != null) {
            recreateWebView()
        }
    }

    fun setZoom(percent: Int) {
        val clamped = percent.coerceIn(MIN_ZOOM, MAX_ZOOM)
        textZoom = clamped
        webView?.settings?.textZoom = clamped
    }

    fun stop() {
        webView?.stopLoading()
        isLoading = false
    }

    fun goBack() {
        webView?.takeIf { it.canGoBack() }?.goBack()
    }

    fun goForward() {
        webView?.takeIf { it.canGoForward() }?.goForward()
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

    fun dismissUnresponsiveWarning() {
        isRendererUnresponsive = false
    }

    fun exitFullscreenCustomView() {
        try {
            customViewCallback?.onCustomViewHidden()
        } catch (_: Throwable) {}
        customViewCallback = null
        fullscreenCustomView = null
    }

    /**
     * Force-terminates an infinite-loop/frozen renderer process and immediately reloads cleanly
     * in static safe mode (JS disabled) so the user regains control without losing the file.
     */
    fun terminateHungRendererAndFallbackStatic() {
        val proc = activeUnresponsiveRenderer
        activeUnresponsiveRenderer = null
        isRendererUnresponsive = false
        try {
            proc?.terminate()
        } catch (_: Throwable) {}
        reload(disableJavascript = true)
    }

    fun destroy() {
        if (destroyed) return
        destroyed = true
        if (activeSwSessionRef.get() === this) {
            activeSwSessionRef = WeakReference(null)
        }
        exitFullscreenCustomView()
        destroyCurrentWebView()
        wipeSandboxStorage()
        preparedHtmlBytes = ByteArray(0)
        rawHtmlSource = ""
    }

    private fun applyFailClosedPolicy(proxyFailed: Boolean) {
        val lockedOut = shouldLockOutJavascript(
            inSandboxProcess = inSandboxProcess,
            kernelSeccompActive = isKernelSeccompActive,
            hasInternetPermission = hasInternetPermission,
            proxyBlackholeFailed = proxyFailed
        )
        isJavascriptLockedOut = lockedOut
        if (lockedOut && javascriptEnabled) {
            javascriptEnabled = false
        }
    }

    private fun recreateWebView() {
        val targetGen = ++loadGeneration
        exitFullscreenCustomView()
        destroyCurrentWebView()
        findMatches = 0
        findActiveIndex = 0
        canGoBack = false
        canGoForward = false
        isLoading = false
        progress = 0f
        wipeSandboxStorage {
            if (destroyed || targetGen != loadGeneration) return@wipeSandboxStorage
            ensureProxyBlackholeInstalled { proxyActive ->
                if (destroyed || targetGen != loadGeneration) return@ensureProxyBlackholeInstalled
                destroyCurrentWebView()
                applyFailClosedPolicy(proxyFailed = !proxyActive)
                val (wv, docStartActive) = createHardenedWebView()
                rebuildPreparedDocumentBytes(docStartActive = docStartActive)
                webView = wv
                wv.loadUrl(OfflineHtmlSandboxDocument.ENTRY_URL)
            }
        }
    }

    private fun destroyCurrentWebView() {
        val wv = webView ?: return
        webView = null
        try {
            wv.stopLoading()
            wv.loadUrl("about:blank")
            wv.clearHistory()
            wv.clearCache(true)
            wv.clearFormData()
            (wv.parent as? ViewGroup)?.removeView(wv)
            wv.removeAllViews()
            wv.destroy()
        } catch (_: Throwable) {}
    }

    private fun rebuildPreparedDocumentBytes(docStartActive: Boolean) {
        val jsOn = javascriptEnabled
        // If DOCUMENT_START_SCRIPT is unavailable or failed to install on this WebView, embed
        // the lockdown shim inline right after our CSP meta tags in the same single <head> pass.
        val inlineLockdown = if (jsOn && !docStartActive) {
            "<script>${OfflineHtmlSandboxDocument.DOCUMENT_START_LOCKDOWN_JS}</script>"
        } else {
            ""
        }
        val prepared = OfflineHtmlSandboxDocument.prepareDocumentHtml(
            rawHtml = rawHtmlSource,
            javascriptEnabled = jsOn,
            isDarkTheme = isDarkTheme,
            bgHex = bgHex,
            fgHex = fgHex,
            accentHex = accentHex,
            forceAppTheme = forceAppTheme,
            allowDataFrames = jsOn && docStartActive,
            extraHeadPrefix = inlineLockdown
        )
        preparedHtmlBytes = prepared.toByteArray(StandardCharsets.UTF_8)
    }

    private fun ensureProxyBlackholeInstalled(onReady: (proxyActive: Boolean) -> Unit) {
        if (!inSandboxProcess) {
            onReady(false)
            return
        }
        var immediateReady: Boolean? = null
        var shouldInstall = false
        synchronized(proxyLock) {
            when (proxyBlackholeState) {
                ProxyState.ACTIVE -> immediateReady = true
                ProxyState.FAILED -> immediateReady = false
                ProxyState.IN_PROGRESS -> pendingProxyCallbacks.add(onReady)
                ProxyState.UNINITIALIZED -> {
                    proxyBlackholeState = ProxyState.IN_PROGRESS
                    pendingProxyCallbacks.add(onReady)
                    shouldInstall = true
                }
            }
        }
        immediateReady?.let {
            onReady(it)
            return
        }
        if (!shouldInstall) return

        if (WebViewFeature.isFeatureSupported(WebViewFeature.PROXY_OVERRIDE)) {
            try {
                val proxyConfig = ProxyConfig.Builder()
                    .addProxyRule("http://127.0.0.1:1")
                    .removeImplicitRules()
                    .build()
                ProxyController.getInstance().setProxyOverride(
                    proxyConfig,
                    { r -> mainHandler.post(r) },
                    { completeProxyBlackholeInstall(active = true) }
                )
            } catch (_: Throwable) {
                completeProxyBlackholeInstall(active = false)
            }
        } else {
            completeProxyBlackholeInstall(active = false)
        }
    }

    private fun completeProxyBlackholeInstall(active: Boolean) {
        val callbacks: List<(Boolean) -> Unit>
        synchronized(proxyLock) {
            proxyBlackholeState = if (active) ProxyState.ACTIVE else ProxyState.FAILED
            callbacks = pendingProxyCallbacks.toList()
            pendingProxyCallbacks.clear()
        }
        for (cb in callbacks) {
            cb(active)
        }
    }

    private fun installServiceWorkerBlocker() {
        activeSwSessionRef = WeakReference(this)
        if (!swBlockerInstalled.compareAndSet(false, true)) return
        try {
            val swController = ServiceWorkerController.getInstance()
            swController.serviceWorkerWebSettings.apply {
                blockNetworkLoads = true
                allowContentAccess = false
                allowFileAccess = false
                cacheMode = WebSettings.LOAD_NO_CACHE
            }
            swController.setServiceWorkerClient(object : ServiceWorkerClient() {
                override fun shouldInterceptRequest(request: WebResourceRequest?): WebResourceResponse {
                    activeSwSessionRef.get()?.recordBlockedRequest()
                    return OfflineHtmlSandboxDocument.blockedResponse()
                }
            })
        } catch (_: Throwable) {
            swBlockerInstalled.set(false)
        }
    }

    private fun wipeSandboxStorage(onDone: (() -> Unit)? = null) {
        try { WebStorage.getInstance().deleteAllData() } catch (_: Throwable) {}
        try {
            WebViewDatabase.getInstance(context).clearHttpAuthUsernamePassword()
        } catch (_: Throwable) {}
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
            cm.setAcceptCookie(false)
            cm.removeAllCookies { _ ->
                try { cm.flush() } catch (_: Throwable) {}
                finish()
            }
        } catch (_: Throwable) {
            finish()
        }
    }

    private fun recordBlockedRequest() {
        blockedCounter.incrementAndGet()
        if (blockedPostPending.compareAndSet(false, true)) {
            mainHandler.post {
                blockedPostPending.set(false)
                if (!destroyed) blockedRequestsCount = blockedCounter.get()
            }
        }
    }

    private fun showLink(target: String, message: String? = null) {
        val trimmed = target.trim()
        if (trimmed.isEmpty() || trimmed.length > MAX_DOWNLOAD_URL_LENGTH) return
        val lower = trimmed.lowercase(java.util.Locale.ROOT)
        if (lower.startsWith("data:") || lower.startsWith("blob:") || lower.startsWith("javascript:")) return
        pendingLinkMessage = message
        pendingLink = trimmed
    }

    @SuppressLint("SetJavaScriptEnabled", "ClickableViewAccessibility")
    private fun createHardenedWebView(): Pair<WebView, Boolean> {
        val jsOn = javascriptEnabled
        var docStartActive = false
        val wv = WebView(context).apply {
            setBackgroundColor(canvasBackgroundArgb)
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
                javaScriptEnabled = jsOn
                javaScriptCanOpenWindowsAutomatically = false
                setSupportMultipleWindows(false)
                // Ephemeral in-sandbox DOM storage lets interactive HTML apps work; wiped on open & destroy
                domStorageEnabled = jsOn
                @Suppress("DEPRECATION")
                databaseEnabled = false
                blockNetworkLoads = true
                blockNetworkImage = true
                allowFileAccess = false
                allowContentAccess = false
                @Suppress("DEPRECATION")
                allowFileAccessFromFileURLs = false
                @Suppress("DEPRECATION")
                allowUniversalAccessFromFileURLs = false
                setGeolocationEnabled(false)
                mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
                safeBrowsingEnabled = false
                mediaPlaybackRequiresUserGesture = true
                builtInZoomControls = true
                displayZoomControls = false
                useWideViewPort = true
                loadWithOverviewMode = true
                cacheMode = WebSettings.LOAD_NO_CACHE
                defaultTextEncodingName = "UTF-8"
                textZoom = this@HtmlSandboxSession.textZoom
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    isAlgorithmicDarkeningAllowed = isDarkTheme && forceAppTheme
                }
            }

            try {
                CookieManager.getInstance().setAcceptCookie(false)
                CookieManager.getInstance().setAcceptThirdPartyCookies(this, false)
            } catch (_: Throwable) {}

            // Inject lockdown shim into EVERY frame (main, iframe, srcdoc, data:, sandbox) before page script parses
            if (jsOn && WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT)) {
                try {
                    WebViewCompat.addDocumentStartJavaScript(
                        this,
                        OfflineHtmlSandboxDocument.DOCUMENT_START_LOCKDOWN_JS,
                        setOf("*")
                    )
                    docStartActive = true
                } catch (_: Throwable) {
                    docStartActive = false
                }
            }

            // Detect hung/infinite-loop JS renderers and let user terminate cleanly
            if (WebViewFeature.isFeatureSupported(WebViewFeature.WEB_VIEW_RENDERER_CLIENT_BASIC_USAGE)) {
                try {
                    WebViewCompat.setWebViewRenderProcessClient(
                        this,
                        object : WebViewRenderProcessClient() {
                            override fun onRenderProcessUnresponsive(view: WebView, renderer: WebViewRenderProcess?) {
                                mainHandler.post {
                                    if (!destroyed && this@HtmlSandboxSession.webView === view) {
                                        activeUnresponsiveRenderer = renderer
                                        isRendererUnresponsive = true
                                    }
                                }
                            }

                            override fun onRenderProcessResponsive(view: WebView, renderer: WebViewRenderProcess?) {
                                mainHandler.post {
                                    if (!destroyed && this@HtmlSandboxSession.webView === view) {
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
                if (!destroyed && this@HtmlSandboxSession.webView === this && isDoneCounting) {
                    this@HtmlSandboxSession.findMatches = numberOfMatches
                    this@HtmlSandboxSession.findActiveIndex = if (numberOfMatches > 0) activeMatchOrdinal + 1 else 0
                }
            }

            setDownloadListener { downloadUrl, _, _, _, _ ->
                if (destroyed || this@HtmlSandboxSession.webView !== this) return@setDownloadListener
                // Gate downloads on recent explicit user touch so page scripts cannot spoof LinkActionSheet
                val hasRecentUserTouch = (SystemClock.uptimeMillis() - lastUserTouchUptimeMs) in 0L..USER_GESTURE_WINDOW_MS
                if (!hasRecentUserTouch) {
                    recordBlockedRequest()
                    return@setDownloadListener
                }
                val normalized = downloadUrl
                    ?.takeIf { it.length <= MAX_DOWNLOAD_URL_LENGTH }
                    ?.let { WebLinks.normalizeWebUrl(it) }
                if (normalized != null && !OfflineHtmlSandboxDocument.isVirtualOriginUrl(normalized)) {
                    showLink(normalized, downloadBlockedMessage)
                }
            }

            setOnLongClickListener { view ->
                if (destroyed || this@HtmlSandboxSession.webView !== view) return@setOnLongClickListener false
                val hit = (view as WebView).hitTestResult
                val extra = hit.extra
                when (hit.type) {
                    WebView.HitTestResult.SRC_ANCHOR_TYPE,
                    WebView.HitTestResult.SRC_IMAGE_ANCHOR_TYPE -> {
                        if (!extra.isNullOrBlank() &&
                            !OfflineHtmlSandboxDocument.isInDocumentNavigation(extra) &&
                            !OfflineHtmlSandboxDocument.isVirtualOriginUrl(extra)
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
                override fun shouldInterceptRequest(
                    view: WebView?,
                    request: WebResourceRequest?
                ): WebResourceResponse? {
                    val uri = request?.url
                    val response = OfflineHtmlSandboxDocument.interceptRequest(
                        url = uri,
                        documentBytes = preparedHtmlBytes,
                        javascriptEnabled = jsOn,
                        isForMainFrame = request?.isForMainFrame ?: false,
                        allowDataFrames = jsOn && docStartActive
                    )
                    if (response != null && response.statusCode == 403) {
                        recordBlockedRequest()
                    }
                    return response
                }

                override fun shouldOverrideUrlLoading(
                    view: WebView?,
                    request: WebResourceRequest?
                ): Boolean {
                    val targetUrl = request?.url?.toString() ?: return true
                    if (OfflineHtmlSandboxDocument.isInDocumentNavigation(targetUrl)) {
                        return false
                    }
                    if (targetUrl == OfflineHtmlSandboxDocument.ENTRY_URL && request.isForMainFrame && request.hasGesture()) {
                        return false
                    }
                    if (OfflineHtmlSandboxDocument.isVirtualOriginUrl(targetUrl)) {
                        recordBlockedRequest()
                        return true
                    }
                    // Route external links ONLY on explicit user gesture so malicious scripts cannot
                    // spam LinkActionSheet via location.href / meta-refresh redirects
                    if (request.isForMainFrame && request.hasGesture()) {
                        showLink(targetUrl)
                    } else {
                        recordBlockedRequest()
                    }
                    return true
                }

                override fun onPageStarted(view: WebView, startedUrl: String?, favicon: android.graphics.Bitmap?) {
                    if (destroyed || this@HtmlSandboxSession.webView !== view) return
                    isLoading = true
                    refreshNav(view)
                }

                override fun onPageFinished(view: WebView, finishedUrl: String?) {
                    if (destroyed || this@HtmlSandboxSession.webView !== view) return
                    this@HtmlSandboxSession.isLoading = false
                    this@HtmlSandboxSession.progress = 1f
                    this@HtmlSandboxSession.pageFinishVersion++
                    view.title?.takeIf { it.isNotBlank() && it != "about:blank" && !it.startsWith(OfflineHtmlSandboxDocument.VIRTUAL_HOST) }
                        ?.let { this@HtmlSandboxSession.title = it }
                    refreshNav(view)
                }

                override fun doUpdateVisitedHistory(view: WebView, historyUrl: String?, isReload: Boolean) {
                    if (destroyed || this@HtmlSandboxSession.webView !== view) return
                    refreshNav(view)
                }

                override fun onRenderProcessGone(view: WebView, detail: RenderProcessGoneDetail): Boolean {
                    if (this@HtmlSandboxSession.webView === view) {
                        exitFullscreenCustomView()
                        this@HtmlSandboxSession.webView = null
                        activeUnresponsiveRenderer = null
                        isRendererUnresponsive = false
                        isLoading = false
                        rendererCrashed = true
                        try {
                            (view.parent as? ViewGroup)?.removeView(view)
                            view.destroy()
                        } catch (_: Throwable) {}
                    }
                    return true
                }
            }

            webChromeClient = object : WebChromeClient() {
                override fun onProgressChanged(view: WebView, newProgress: Int) {
                    if (destroyed || this@HtmlSandboxSession.webView !== view) return
                    this@HtmlSandboxSession.progress = (newProgress / 100f).coerceIn(0f, 1f)
                }

                override fun onReceivedTitle(view: WebView, receivedTitle: String?) {
                    if (destroyed || this@HtmlSandboxSession.webView !== view) return
                    receivedTitle?.takeIf { it.isNotBlank() && it != "about:blank" && !it.startsWith(OfflineHtmlSandboxDocument.VIRTUAL_HOST) }
                        ?.let { this@HtmlSandboxSession.title = it }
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

                override fun onShowCustomView(view: View?, callback: CustomViewCallback?) {
                    if (view == null || destroyed || this@HtmlSandboxSession.webView !== this@apply) {
                        callback?.onCustomViewHidden()
                        return
                    }
                    exitFullscreenCustomView()
                    customViewCallback = callback
                    fullscreenCustomView = view
                }

                override fun onHideCustomView() {
                    if (destroyed || this@HtmlSandboxSession.webView !== this@apply) return
                    customViewCallback = null
                    fullscreenCustomView = null
                }
            }
        }
        return wv to docStartActive
    }

    private fun refreshNav(view: WebView) {
        canGoBack = view.canGoBack()
        canGoForward = view.canGoForward()
    }

    private enum class ProxyState { UNINITIALIZED, IN_PROGRESS, ACTIVE, FAILED }

    companion object {
        const val MIN_ZOOM = 50
        const val MAX_ZOOM = 250
        const val MIN_RECOMMENDED_WEBVIEW_MAJOR = 100
        private const val MAX_DOWNLOAD_URL_LENGTH = 4096
        private const val USER_GESTURE_WINDOW_MS = 1500L
        private const val STORAGE_WIPE_TIMEOUT_MS = 500L
        private val proxyLock = Any()
        private var proxyBlackholeState = ProxyState.UNINITIALIZED
        private val pendingProxyCallbacks = ArrayList<(Boolean) -> Unit>()
        private val swBlockerInstalled = AtomicBoolean(false)
        @Volatile
        private var activeSwSessionRef: WeakReference<HtmlSandboxSession> = WeakReference(null)

        /**
         * Fail-closed JavaScript policy for `:html_sandbox`:
         * - If kernel Seccomp-BPF is NOT active inside `:html_sandbox`, JavaScript is locked OFF.
         * - If the app holds `INTERNET` permission (`standalone`) and Chromium's `ProxyController`
         *   blackhole failed to install, JavaScript is locked OFF.
         */
        internal fun shouldLockOutJavascript(
            inSandboxProcess: Boolean,
            kernelSeccompActive: Boolean,
            hasInternetPermission: Boolean,
            proxyBlackholeFailed: Boolean
        ): Boolean {
            if (!inSandboxProcess) return true
            if (!kernelSeccompActive) return true
            if (hasInternetPermission && proxyBlackholeFailed) return true
            return false
        }

        private fun resolveCurrentProcessName(): String = try {
            Application.getProcessName()
        } catch (_: Throwable) {
            ""
        }

        internal fun parseMajorVersion(versionName: String?): Int {
            if (versionName.isNullOrBlank()) return 0
            val major = versionName.trim().substringBefore('.').toIntOrNull() ?: 0
            return major.coerceAtLeast(0)
        }

        private fun detectWebViewMajorVersion(): Int = try {
            parseMajorVersion(WebView.getCurrentWebViewPackage()?.versionName)
        } catch (_: Throwable) {
            0
        }
    }
}
