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
import android.content.Intent
import androidx.core.net.toUri
import androidx.test.core.app.ApplicationProvider
import java.nio.charset.StandardCharsets
import me.hlebkukleuski.fullfilestudio.data.settings.AppLanguage
import me.hlebkukleuski.fullfilestudio.data.settings.AppThemeMode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class HtmlSandboxPolicyTest {

    @Test
    fun cspHeadersLockDownNetworkInBothStaticAndInteractiveModes() {
        val jsCsp = OfflineHtmlSandboxDocument.cspHeader(javascriptEnabled = true)
        assertTrue(jsCsp.contains("default-src 'none'"))
        assertTrue(jsCsp.contains("connect-src 'self' data: blob:"))
        assertTrue(jsCsp.contains("form-action 'none'"))
        assertTrue(jsCsp.contains("object-src 'none'"))
        assertTrue(jsCsp.contains("base-uri 'self'"))
        assertTrue(jsCsp.contains("frame-ancestors 'self'"))
        assertFalse("JS CSP must never allow arbitrary http/https origins", jsCsp.contains("http:") || jsCsp.contains("https:") || jsCsp.contains("*"))

        val staticCsp = OfflineHtmlSandboxDocument.cspHeader(javascriptEnabled = false)
        assertTrue(staticCsp.contains("script-src 'none'"))
        assertTrue(staticCsp.contains("connect-src 'none'"))
        assertTrue(staticCsp.contains("frame-src 'none'"))

        val headers = OfflineHtmlSandboxDocument.securityResponseHeaders(javascriptEnabled = true)
        assertEquals("off", headers["X-DNS-Prefetch-Control"])
        assertEquals("no-referrer", headers["Referrer-Policy"])
        assertEquals("same-origin", headers["Cross-Origin-Resource-Policy"])
        assertEquals("nosniff", headers["X-Content-Type-Options"])
        assertTrue(headers["Permissions-Policy"].orEmpty().contains("camera=()"))
        assertTrue(headers["Permissions-Policy"].orEmpty().contains("geolocation=()"))
    }

    @Test
    fun requestInterceptorServesVirtualDocumentAndHardBlocksAllExternalRequests() {
        val docBytes = "<html><body>Sandbox OK</body></html>".toByteArray(StandardCharsets.UTF_8)

        val entryResp = OfflineHtmlSandboxDocument.interceptRequest(
            OfflineHtmlSandboxDocument.ENTRY_URL.toUri(),
            docBytes,
            javascriptEnabled = true
        )
        assertNotNull(entryResp)
        assertEquals(200, entryResp!!.statusCode)
        assertEquals("text/html", entryResp.mimeType)
        assertNotNull(entryResp.responseHeaders["Content-Security-Policy"])
        assertEquals("<html><body>Sandbox OK</body></html>", entryResp.data.bufferedReader().readText())

        val faviconResp = OfflineHtmlSandboxDocument.interceptRequest(
            "${OfflineHtmlSandboxDocument.VIRTUAL_ORIGIN}/favicon.ico".toUri(),
            docBytes,
            javascriptEnabled = true
        )
        assertNotNull(faviconResp)
        assertEquals(204, faviconResp!!.statusCode)

        // Local in-memory schemes pass through to Chromium's internal handler
        assertNull(OfflineHtmlSandboxDocument.interceptRequest("data:image/png;base64,AAAA".toUri(), docBytes, true))
        assertNull(OfflineHtmlSandboxDocument.interceptRequest("blob:https://sandbox.invalid/1234".toUri(), docBytes, true))
        assertNull(OfflineHtmlSandboxDocument.interceptRequest("about:blank".toUri(), docBytes, true))

        // Every external host, lookalike domain, IP, WebSocket, and file/content URI MUST return 403
        val hostileUrls = listOf(
            "https://example.com/tracker.js",
            "http://127.0.0.1:8080/leak",
            "https://sandbox.invalid.evil.com/index.html",
            "https://evil-sandbox.invalid/index.html",
            "https://sandbox.invalid/other.js",
            "http://sandbox.invalid/index.html",
            "ws://127.0.0.1:8080/ws",
            "wss://attacker.example/ws",
            "file:///etc/hosts",
            "content://me.hlebkukleuski.fullfilestudio.clipboard/secret",
            "ftp://example.com/a"
        )
        for (url in hostileUrls) {
            val resp = OfflineHtmlSandboxDocument.interceptRequest(url.toUri(), docBytes, javascriptEnabled = true)
            assertNotNull("Hostile URL must be intercepted: $url", resp)
            assertEquals("Hostile URL must return 403: $url", 403, resp!!.statusCode)
            assertEquals("Blocked response body must be empty for $url", 0, resp.data.readBytes().size)
        }
    }

    @Test
    fun prepareDocumentPreservesStyledPageColorsByDefaultAndRespectsViewport() {
        val styledPage = """<!DOCTYPE html><html><head><meta name="viewport" content="width=device-width,initial-scale=2"><style>body{background:#fff;color:#111}</style></head><body>Hello</body></html>"""
        val originalMode = OfflineHtmlSandboxDocument.prepareDocumentHtml(
            rawHtml = styledPage,
            javascriptEnabled = true,
            isDarkTheme = true,
            bgHex = "#121212",
            fgHex = "#EEEEEE",
            accentHex = "#00E676",
            forceAppTheme = false
        )
        assertTrue("Original mode must use zero-specificity :where(body)", originalMode.contains(":where(body)"))
        assertFalse("Original mode must not set background on html (breaks body viewport propagation)", originalMode.contains(":where(html, body)"))
        assertFalse("Original mode must not clobber page styles with !important", originalMode.contains("background-color: #121212 !important"))
        val viewportOccurrences = Regex("""name\s*=\s*["']viewport["']""", RegexOption.IGNORE_CASE).findAll(originalMode).count()
        assertEquals("Must not duplicate existing viewport meta tag", 1, viewportOccurrences)

        val forcedMode = OfflineHtmlSandboxDocument.prepareDocumentHtml(
            rawHtml = "<h1>Plain</h1>",
            javascriptEnabled = false,
            isDarkTheme = true,
            bgHex = "#121212",
            fgHex = "#EEEEEE",
            accentHex = "#00E676",
            forceAppTheme = true
        )
        assertTrue(forcedMode.contains("background-color: #121212 !important"))
        assertTrue(forcedMode.contains("""<meta name="viewport""""))
    }

    @Test
    fun scriptDetectorHandlesCommentsAndInlineHandlers() {
        assertFalse(OfflineHtmlSandboxDocument.containsExecutableScripts("<html><body><h1>Static</h1></body></html>"))
        assertFalse(OfflineHtmlSandboxDocument.containsExecutableScripts("<html><body><!-- <script>alert(1)</script> --><p>Safe</p></body></html>"))
        assertTrue(OfflineHtmlSandboxDocument.containsExecutableScripts("<html><head><script>console.log(1)</script></head></html>"))
        assertTrue(OfflineHtmlSandboxDocument.containsExecutableScripts("<button onclick=\"go()\">Tap</button>"))
    }

    @Test
    fun navigationFilterAndWebViewVersionParsingBehaveStrictly() {
        assertTrue(OfflineHtmlSandboxDocument.isInDocumentNavigation("#section-2"))
        assertTrue(OfflineHtmlSandboxDocument.isInDocumentNavigation("${OfflineHtmlSandboxDocument.ENTRY_URL}#top"))
        assertFalse(OfflineHtmlSandboxDocument.isInDocumentNavigation("https://example.com"))
        assertFalse(OfflineHtmlSandboxDocument.isInDocumentNavigation("javascript:alert(1)"))
        assertFalse(OfflineHtmlSandboxDocument.isInDocumentNavigation("intent://scan/#Intent;end"))
        assertFalse(OfflineHtmlSandboxDocument.isInDocumentNavigation("file:///data/data/x"))

        assertEquals(141, HtmlSandboxSession.parseMajorVersion("141.0.7390.43"))
        assertEquals(99, HtmlSandboxSession.parseMajorVersion("99.0.4844.88"))
        assertEquals(0, HtmlSandboxSession.parseMajorVersion(null))
        assertEquals(0, HtmlSandboxSession.parseMajorVersion("invalid"))
        assertTrue(HtmlSandboxProcess.isHtmlSandboxProcess("me.hlebkukleuski.fullfilestudio:html_sandbox"))
        assertFalse(HtmlSandboxProcess.isHtmlSandboxProcess("me.hlebkukleuski.fullfilestudio:browser"))
    }

    @Test
    fun launchIntentGrantsNoContentUriPermissionsAndTransfersOneShotPayload() {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val html = "<html><body><script>1+1</script></body></html>"
        val intent = HtmlSandboxActivity.createLaunchIntent(
            context = ctx,
            htmlSource = html,
            title = "Demo.html",
            initialJavascriptEnabled = true,
            themeMode = AppThemeMode.LIGHT,
            language = AppLanguage.RU
        )
        assertNotNull(intent)
        intent!!
        assertNull("Sandbox launch intent must never carry a content/file URI", intent.data)
        assertEquals(0, intent.flags and Intent.FLAG_GRANT_READ_URI_PERMISSION)
        assertEquals(0, intent.flags and Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
        assertEquals(HtmlSandboxActivity::class.java.name, intent.component?.className)
        assertEquals("Demo.html", intent.getStringExtra(HtmlSandboxActivity.EXTRA_TITLE))
        assertTrue(intent.getBooleanExtra(HtmlSandboxActivity.EXTRA_INITIAL_JS, false))
        assertEquals(AppThemeMode.LIGHT.id, intent.getStringExtra(HtmlSandboxActivity.EXTRA_THEME_MODE))
        assertEquals(AppLanguage.RU.code, intent.getStringExtra(HtmlSandboxActivity.EXTRA_LANGUAGE))
        val binder = intent.getBundleExtra(HtmlSandboxActivity.EXTRA_PAYLOAD_BUNDLE)
            ?.getBinder(HtmlSandboxActivity.KEY_PAYLOAD_BINDER)
        assertNotNull("Expected one-shot payload Binder", binder)
        assertEquals(html, OfflineHtmlSandboxDocument.takePayloadFromBinder(binder))
        assertNull("One-shot Binder must return null on second read", OfflineHtmlSandboxDocument.takePayloadFromBinder(binder))
    }

    @Test
    fun prepareDocumentStripsBaseSavedCspAndMetaRefreshWhilePreservingScriptStrings() {
        val savedSiteHtml = """
            <!DOCTYPE html>
            <html>
            <head>
              <base href="https://evil.example/sub/">
              <meta http-equiv=" Content-Security-Policy " content="script-src 'nonce-old' https://cdn.example">
              <meta http-equiv=" refresh " content="0;url=https://evil.example/redir">
              <title>Saved Site</title>
            </head>
            <body>
              <a href="#section2">Jump</a>
              <script>var literal = '<base href="https://keep-in-js"><meta http-equiv="refresh" content="1">';</script>
            </body>
            </html>
        """.trimIndent()

        val prepared = OfflineHtmlSandboxDocument.prepareDocumentHtml(
            rawHtml = savedSiteHtml,
            javascriptEnabled = true,
            isDarkTheme = true,
            bgHex = "#101014",
            fgHex = "#FFFFFF",
            accentHex = "#03DAC6",
            forceAppTheme = false
        )
        assertFalse("Original <base href> tag must be stripped", prepared.contains("https://evil.example/sub/"))
        assertFalse("Original saved-site nonce CSP must be stripped", prepared.contains("nonce-old"))
        assertFalse("Original <meta http-equiv=refresh> must be stripped", prepared.contains("https://evil.example/redir"))
        assertTrue("Our authoritative sandbox CSP must be present", prepared.contains("default-src 'none'"))
        assertTrue("JS string literals inside <script> must stay untouched", prepared.contains("https://keep-in-js"))
    }

    @Test
    fun subframeSelfRecursionIsBlockedAndVirtualOriginLinksNeverLeakToActionSheet() {
        val docBytes = "<html><body>OK</body></html>".toByteArray(StandardCharsets.UTF_8)

        // Subframe requesting virtual entry URL must be blocked with 403 (prevents recursive iframe DoS)
        val subframeEntry = OfflineHtmlSandboxDocument.interceptRequest(
            url = OfflineHtmlSandboxDocument.ENTRY_URL.toUri(),
            documentBytes = docBytes,
            javascriptEnabled = true,
            isForMainFrame = false
        )
        assertNotNull(subframeEntry)
        assertEquals(403, subframeEntry!!.statusCode)

        val subframeRoot = OfflineHtmlSandboxDocument.interceptRequest(
            url = "${OfflineHtmlSandboxDocument.VIRTUAL_ORIGIN}/".toUri(),
            documentBytes = docBytes,
            javascriptEnabled = true,
            isForMainFrame = false
        )
        assertNotNull(subframeRoot)
        assertEquals(403, subframeRoot!!.statusCode)

        // Virtual origin detection must catch broken relative links resolved against sandbox.invalid
        assertTrue(OfflineHtmlSandboxDocument.isVirtualOriginUrl("https://sandbox.invalid/page2.html"))
        assertTrue(OfflineHtmlSandboxDocument.isVirtualOriginUrl("https://SANDBOX.INVALID/?tab=2"))
        assertFalse(OfflineHtmlSandboxDocument.isVirtualOriginUrl("https://example.com/page2.html"))
        assertFalse(OfflineHtmlSandboxDocument.isVirtualOriginUrl("#anchor"))
    }

    @Test
    fun failClosedSeccompAndProxyPolicyAndPrototypeLockdownHold() {
        // Inside :html_sandbox, missing Seccomp ALWAYS locks JS off
        assertTrue(
            HtmlSandboxSession.shouldLockOutJavascript(
                inSandboxProcess = true,
                kernelSeccompActive = false,
                hasInternetPermission = false,
                proxyBlackholeFailed = false
            )
        )
        assertTrue(
            HtmlSandboxSession.shouldLockOutJavascript(
                inSandboxProcess = true,
                kernelSeccompActive = false,
                hasInternetPermission = true,
                proxyBlackholeFailed = false
            )
        )
        // With INTERNET (standalone), failed ProxyController also locks JS off even if Seccomp is active
        assertTrue(
            HtmlSandboxSession.shouldLockOutJavascript(
                inSandboxProcess = true,
                kernelSeccompActive = true,
                hasInternetPermission = true,
                proxyBlackholeFailed = true
            )
        )
        // With Seccomp active + Proxy active (standalone), JS is permitted
        assertFalse(
            HtmlSandboxSession.shouldLockOutJavascript(
                inSandboxProcess = true,
                kernelSeccompActive = true,
                hasInternetPermission = true,
                proxyBlackholeFailed = false
            )
        )
        // Without INTERNET (googlePlay) + Seccomp active, JS is permitted even if device lacks ProxyController
        assertFalse(
            HtmlSandboxSession.shouldLockOutJavascript(
                inSandboxProcess = true,
                kernelSeccompActive = true,
                hasInternetPermission = false,
                proxyBlackholeFailed = true
            )
        )

        // Prototype-level & TOCTOU single-coercion lockdown checks in DOCUMENT_START_LOCKDOWN_JS
        val js = OfflineHtmlSandboxDocument.DOCUMENT_START_LOCKDOWN_JS
        assertTrue(js.contains("Navigator.prototype"))
        assertTrue(js.contains("Clipboard.prototype"))
        assertTrue(js.contains("HTMLFormElement.prototype"))
        assertTrue(js.contains("NativeRequest"))
        assertTrue(js.contains("nativeReqUrlGet"))
        assertTrue(js.contains("coercedUrl"))
        assertTrue(js.contains("NativeURL"))
        assertEquals(48 * 1024 * 1024, OfflineHtmlSandboxDocument.MAX_TRANSFER_BYTES)
    }

    @Test
    fun failClosedOutsideSandboxBlobOriginAbruptHtml5CommentsAndDataFrameCspHold() {
        // Outside :html_sandbox process, JS MUST fail closed even when Seccomp is reported active
        assertTrue(
            HtmlSandboxSession.shouldLockOutJavascript(
                inSandboxProcess = false,
                kernelSeccompActive = true,
                hasInternetPermission = false,
                proxyBlackholeFailed = false
            )
        )

        // blob:https://sandbox.invalid/... must be recognized as virtual origin
        assertTrue(OfflineHtmlSandboxDocument.isVirtualOriginUrl("blob:https://sandbox.invalid/1234-abcd"))
        assertFalse(OfflineHtmlSandboxDocument.isVirtualOriginUrl("blob:https://example.com/1234-abcd"))

        // Bare ENTRY_URL (no #fragment) must NOT bypass navigation checks
        assertFalse(OfflineHtmlSandboxDocument.isInDocumentNavigation(OfflineHtmlSandboxDocument.ENTRY_URL))
        assertTrue(OfflineHtmlSandboxDocument.isInDocumentNavigation("${OfflineHtmlSandboxDocument.ENTRY_URL}#sec1"))

        // data: iframes are permitted only when JS + document-start lockdown are both active
        val jsWithDataFrames = OfflineHtmlSandboxDocument.cspHeader(javascriptEnabled = true, allowDataFrames = true)
        val jsNoDataFrames = OfflineHtmlSandboxDocument.cspHeader(javascriptEnabled = true, allowDataFrames = false)
        assertTrue(jsWithDataFrames.contains("frame-src 'self' data:"))
        assertFalse(jsNoDataFrames.contains("frame-src 'self' data:"))
        assertTrue(jsNoDataFrames.contains("frame-src 'self'"))

        // HTML5 abrupt comments (<!-->, <!--->, --!>) must close comments properly before <script>
        assertTrue(OfflineHtmlSandboxDocument.containsExecutableScripts("<!--><script>alert(1)</script>"))
        assertTrue(OfflineHtmlSandboxDocument.containsExecutableScripts("<!-- ok --!><script>alert(1)</script>"))

        // <head> literal inside <title> RCDATA must not trick head injection
        val trickyHtml = "<!DOCTYPE html><html><head><title><head>Literal</title><base href=\"https://evil.example/\"></head><body>Ok</body></html>"
        val prepared = OfflineHtmlSandboxDocument.prepareDocumentHtml(
            rawHtml = trickyHtml,
            javascriptEnabled = true,
            isDarkTheme = false,
            bgHex = "#FFFFFF",
            fgHex = "#111111",
            accentHex = "#00C853",
            forceAppTheme = false
        )
        assertFalse("Base tag after RCDATA title must be stripped", prepared.contains("https://evil.example/"))
        val titleBody = Regex("<title>(.*?)</title>", RegexOption.IGNORE_CASE).find(prepared)?.groupValues?.get(1).orEmpty()
        assertFalse("CSP must never be injected inside <title> RCDATA", titleBody.contains("Content-Security-Policy"))
        assertTrue(prepared.contains("default-src 'none'"))
    }

    @Test
    fun html5ScannerBlocksUnquotedAttrQuoteEscapeBogusCommentsDoubleEscapedScriptAndSealsIframes() {
        fun prep(raw: String): String = OfflineHtmlSandboxDocument.prepareDocumentHtml(
            rawHtml = raw,
            javascriptEnabled = true,
            isDarkTheme = false,
            bgHex = "#FFFFFF",
            fgHex = "#111111",
            accentHex = "#00C853",
            forceAppTheme = false
        )

        // 1. Unquoted attribute containing a stray quote must NOT hide `<head><base>`
        val unquotedAttr = prep("""<html x=1'><head><base href="https://evil.example/"></head><body>Ok</body></html>""")
        assertFalse("Unquoted-attr quote must not bypass <base> stripping", unquotedAttr.contains("https://evil.example/"))
        assertTrue(unquotedAttr.contains("default-src 'none'"))

        // 2. Bogus comment `<!' >` and non-alpha `<1' >` must NOT open quote state across tags
        val bogusComment = prep("""<!' ><head><base href="https://evil2.example/"></head><body>Ok</body>""")
        assertFalse("Bogus comment quote must not hide <base>", bogusComment.contains("https://evil2.example/"))
        val nonAlpha = prep("""<1' ><head><base href="https://evil3.example/"></head><body>Ok</body>""")
        assertFalse("Non-alpha `<1'` must not hide <base>", nonAlpha.contains("https://evil3.example/"))

        // 3. Double-escaped HTML5 script (`<!-- <script> </script> <head> -->`) must NOT trigger head injection inside script
        val doubleEscaped = prep("""<html><body><script><!-- <script> </script> <head> --></script><base href="https://evil4.example/"><p>Ok</p></body></html>""")
        assertFalse("<base> after double-escaped script must be stripped", doubleEscaped.contains("https://evil4.example/"))
        val scriptBody = Regex("<script>(.*?)</script>", setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL))
            .find(doubleEscaped)?.groupValues?.get(1).orEmpty()
        assertFalse("CSP must never be injected inside double-escaped <script>", scriptBody.contains("Content-Security-Policy"))

        // 4. Foreign `<svg><title/></svg>` self-closing title must NOT swallow subsequent `<base>`
        val svgSelfClose = prep("""<html><head></head><body><svg><title/></svg><base href="https://evil5.example/"></body></html>""")
        assertFalse("<svg><title/></svg> must not hide subsequent <base>", svgSelfClose.contains("https://evil5.example/"))

        // 5. DOCUMENT_START_LOCKDOWN_JS must seal child iframes, block WebTransport, and avoid raw `String(...)`
        val js = OfflineHtmlSandboxDocument.DOCUMENT_START_LOCKDOWN_JS
        assertTrue("Lockdown JS must define reusable sealWindow", js.contains("sealWindow = function("))
        assertTrue("Lockdown JS must block WebTransport", js.contains("'WebTransport'"))
        assertTrue("Lockdown JS must hook HTMLIFrameElement for about:blank child sealing", js.contains("HTMLIFrameElement"))
        assertTrue("Lockdown JS must hook ShadowRoot.prototype.innerHTML", js.contains("wrapHtmlSetter(shadowProto, 'innerHTML')"))
        assertTrue("Lockdown JS must hook setHTMLUnsafe", js.contains("'setHTMLUnsafe'"))
        assertTrue("Lockdown JS must hook Document.prototype.open", js.contains("wrapDomMutator(docProto, 'open')"))
        assertTrue("Lockdown JS must cache native URL.prototype.protocol getter", js.contains("nativeUrlProtocol"))
        assertFalse(
            "Lockdown JS must not rely on forgeable global String(...)",
            Regex("(?<![A-Za-z0-9_])String\\(").containsMatchIn(js)
        )
    }

    @Test
    fun stage1HardeningBlocksWorkersFramesRangeMutationAndHtml5ParserDifferentials() {
        // SEC-1: CSP forbids workers entirely & JS lockdown seals Worker, frames, HTMLFrameElement, Range, MutationObserver
        val jsCsp = OfflineHtmlSandboxDocument.cspHeader(javascriptEnabled = true)
        assertTrue("JS CSP must enforce worker-src 'none'", jsCsp.contains("worker-src 'none'"))
        assertFalse("JS CSP must not allow blob: workers", jsCsp.contains("worker-src 'self'"))

        val js = OfflineHtmlSandboxDocument.DOCUMENT_START_LOCKDOWN_JS
        assertTrue("Lockdown JS must block Worker constructor", js.contains("lock(win, 'Worker'"))
        assertTrue("Lockdown JS must lock [Replaceable] window.frames", js.contains("lockGetter(win, 'frames'"))
        assertTrue("Lockdown JS must seal HTMLFrameElement", js.contains("HTMLFrameElement"))
        assertTrue("Lockdown JS must wrap Range.prototype.insertNode", js.contains("wrapDomMutator(rangeProto, 'insertNode')"))
        assertTrue("Lockdown JS must wrap Range.prototype.surroundContents", js.contains("wrapDomMutator(rangeProto, 'surroundContents')"))
        assertTrue("Lockdown JS must install MutationObserver for parser-inserted frames", js.contains("MutationObserver"))
        assertFalse("sealChildFrames must not trust mutable win.frames directly", js.contains("var fl = win.frames"))

        fun prep(raw: String, jsOn: Boolean = true, extraPrefix: String = ""): String =
            OfflineHtmlSandboxDocument.prepareDocumentHtml(
                rawHtml = raw,
                javascriptEnabled = jsOn,
                isDarkTheme = false,
                bgHex = "#FFFFFF",
                fgHex = "#111111",
                accentHex = "#00C853",
                forceAppTheme = false,
                extraHeadPrefix = extraPrefix
            )

        // SEC-2 (a): <template><head></template> must NOT trap CSP or inline lockdown script
        val tplHtml = """<!DOCTYPE html><template><head></template><script>evil()</script>"""
        val tplPrepared = prep(tplHtml, extraPrefix = "<script>/*LOCKDOWN*/</script>")
        assertTrue(
            "CSP must be injected BEFORE <template>, not inside it",
            tplPrepared.indexOf("Content-Security-Policy") in 0 until tplPrepared.indexOf("<template>")
        )
        assertTrue(
            "Inline lockdown script must precede attacker <script>",
            tplPrepared.indexOf("/*LOCKDOWN*/") in 0 until tplPrepared.indexOf("evil()")
        )

        // SEC-2 (b): <noscript><head></noscript> must NOT trap CSP or inline lockdown script
        val noscriptHtml = """<html><noscript><head></noscript><script>evil2()</script></html>"""
        val noscriptPrepared = prep(noscriptHtml, extraPrefix = "<script>/*LOCKDOWN*/</script>")
        assertTrue(
            "CSP must be injected BEFORE <noscript>",
            noscriptPrepared.indexOf("Content-Security-Policy") in 0 until noscriptPrepared.indexOf("<noscript>")
        )
        assertTrue(
            "Inline lockdown script must precede attacker <script> after <noscript>",
            noscriptPrepared.indexOf("/*LOCKDOWN*/") in 0 until noscriptPrepared.indexOf("evil2()")
        )

        // SEC-2 (c): <svg><style></svg> foreign DATA state must NOT swallow subsequent <base>/<meta>
        val svgStyle = """<html><head></head><body><svg><style></svg><base href="https://evil-svg.example/"><meta http-equiv="refresh" content="0;url=https://evil-svg.example/"></body></html>"""
        val svgPrepared = prep(svgStyle)
        assertFalse("<svg><style></svg> must not hide <base>", svgPrepared.contains("evil-svg.example"))

        // SEC-2 (d): HTML character references in http-equiv must be decoded & stripped
        val entityRefresh = """<html><head><meta http-equiv="&#114;efresh" content="0;url=https://evil-ent1.example/"><meta http-equiv="&#x72;efresh" content="0;url=https://evil-ent2.example/"><meta http-equiv="Content&#45;Security&#45;Policy" content="script-src 'nonce-bad'"></head><body>Ok</body></html>"""
        val entityPrepared = prep(entityRefresh)
        assertFalse("Decimal entity &#114;efresh must be stripped", entityPrepared.contains("evil-ent1.example"))
        assertFalse("Hex entity &#x72;efresh must be stripped", entityPrepared.contains("evil-ent2.example"))
        assertFalse("Entity-encoded CSP meta must be stripped", entityPrepared.contains("nonce-bad"))

        // SEC-2 (e): Static mode (JS off) must still strip <meta http-equiv=refresh> inside <noscript>
        val staticNoscript = """<html><head></head><body><noscript><meta http-equiv="refresh" content="0;url=https://evil-ns.example/"></noscript></body></html>"""
        val staticPrepared = prep(staticNoscript, jsOn = false)
        assertFalse("Static mode must strip <meta refresh> inside <noscript>", staticPrepared.contains("evil-ns.example"))
    }
}
