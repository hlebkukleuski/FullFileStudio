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
import android.view.View
import android.webkit.CookieManager
import android.webkit.GeolocationPermissions
import android.webkit.PermissionRequest
import android.webkit.RenderProcessGoneDetail
import android.webkit.SslErrorHandler
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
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
import java.util.Locale

enum class BrowserLoadError { NETWORK, CERTIFICATE }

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

    private var defaultUserAgent: String = ""
    var downloadBlockedMessage: String = ""

    fun attach(initialUrl: String) {
        if (webView != null) return
        wipeBrowsingData()
        webView = createWebView().also { it.loadUrl(initialUrl) }
        url = initialUrl
        isSecure = initialUrl.startsWith("https://", ignoreCase = true)
    }

    fun loadUrl(target: String) {
        val safe = WebLinks.normalizeWebUrl(target) ?: return
        loadError = null
        webView?.loadUrl(safe)
    }

    fun reload() {
        loadError = null
        val wv = webView ?: return
        if (wv.url.isNullOrBlank() || wv.url == "about:blank") loadUrl(url) else wv.reload()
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
        val wv = webView ?: return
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
        wipeBrowsingData()
    }

    private fun wipeBrowsingData() {
        try {
            CookieManager.getInstance().removeAllCookies(null)
            CookieManager.getInstance().flush()
        } catch (_: Throwable) {
        }
        try { WebStorage.getInstance().deleteAllData() } catch (_: Throwable) {}
        try {
            val db = WebViewDatabase.getInstance(context)
            db.clearHttpAuthUsernamePassword()
        } catch (_: Throwable) {
        }
    }

    private fun showLink(target: String, message: String? = null) {
        pendingLinkMessage = message
        pendingLink = target
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun createWebView(): WebView = WebView(context).apply {
        importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO_EXCLUDE_DESCENDANTS
        isLongClickable = true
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
        CookieManager.getInstance().setAcceptCookie(true)
        CookieManager.getInstance().setAcceptThirdPartyCookies(this, false)
        setFindListener { activeMatchOrdinal, numberOfMatches, isDoneCounting ->
            if (isDoneCounting) {
                this@IsolatedWebSession.findMatches = numberOfMatches
                this@IsolatedWebSession.findActiveIndex = if (numberOfMatches > 0) activeMatchOrdinal + 1 else 0
            }
        }
        setDownloadListener { downloadUrl, _, _, _, _ ->
            showLink(downloadUrl, downloadBlockedMessage)
        }
        setOnLongClickListener { view ->
            val hit = (view as WebView).hitTestResult
            val extra = hit.extra
            when (hit.type) {
                WebView.HitTestResult.SRC_ANCHOR_TYPE,
                WebView.HitTestResult.SRC_IMAGE_ANCHOR_TYPE,
                WebView.HitTestResult.IMAGE_TYPE -> {
                    if (!extra.isNullOrBlank()) {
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
                val target = request.url ?: return true
                val scheme = target.scheme?.lowercase(Locale.ROOT)
                if (scheme == "http" || scheme == "https") return false
                if (request.isForMainFrame && request.hasGesture()) showLink(target.toString())
                return true
            }

            override fun onPageStarted(view: WebView, startedUrl: String?, favicon: Bitmap?) {
                this@IsolatedWebSession.isLoading = true
                this@IsolatedWebSession.loadError = null
                startedUrl?.let {
                    this@IsolatedWebSession.url = it
                    this@IsolatedWebSession.isSecure = it.startsWith("https://", ignoreCase = true)
                }
                refreshNavigation(view)
            }

            override fun onPageFinished(view: WebView, finishedUrl: String?) {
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
                historyUrl?.takeIf { it != "about:blank" }?.let { this@IsolatedWebSession.url = it }
                refreshNavigation(view)
            }

            override fun onReceivedError(view: WebView, request: WebResourceRequest, error: WebResourceError) {
                if (request.isForMainFrame) {
                    this@IsolatedWebSession.loadError = BrowserLoadError.NETWORK
                    this@IsolatedWebSession.isLoading = false
                }
            }

            @SuppressLint("WebViewClientOnReceivedSslError")
            override fun onReceivedSslError(view: WebView, handler: SslErrorHandler, error: SslError) {
                handler.cancel()
                this@IsolatedWebSession.loadError = BrowserLoadError.CERTIFICATE
                this@IsolatedWebSession.isLoading = false
                this@IsolatedWebSession.isSecure = false
            }

            override fun onRenderProcessGone(view: WebView, detail: RenderProcessGoneDetail): Boolean {
                val lastUrl = this@IsolatedWebSession.url
                if (this@IsolatedWebSession.webView === view) {
                    this@IsolatedWebSession.webView = null
                    try {
                        (view.parent as? android.view.ViewGroup)?.removeView(view)
                        view.destroy()
                    } catch (_: Throwable) {
                    }
                    this@IsolatedWebSession.webView = createWebView().also { replacement ->
                        WebLinks.normalizeWebUrl(lastUrl)?.let(replacement::loadUrl)
                    }
                }
                return true
            }
        }
        webChromeClient = object : WebChromeClient() {
            override fun onProgressChanged(view: WebView, newProgress: Int) {
                this@IsolatedWebSession.progress = (newProgress / 100f).coerceIn(0f, 1f)
            }

            override fun onReceivedTitle(view: WebView, receivedTitle: String?) {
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
        }
    }

    private fun refreshNavigation(view: WebView) {
        canGoBack = view.canGoBack()
        canGoForward = view.canGoForward()
    }

    companion object {
        const val MIN_ZOOM = 50
        const val MAX_ZOOM = 250

        fun desktopUserAgent(mobile: String): String {
            if (mobile.isBlank()) return mobile
            return mobile
                .replace(Regex("\\(Linux; Android [^)]*\\)"), "(X11; Linux x86_64)")
                .replace(" Mobile", "")
        }
    }
}
