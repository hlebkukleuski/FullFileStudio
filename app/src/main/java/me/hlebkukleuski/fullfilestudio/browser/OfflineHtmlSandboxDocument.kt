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

import android.net.Uri
import android.os.Binder
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.Parcel
import android.os.Process
import android.os.SharedMemory
import android.system.OsConstants
import android.webkit.WebResourceResponse
import androidx.core.net.toUri
import java.io.ByteArrayInputStream
import java.nio.charset.StandardCharsets
import java.util.Locale
import java.util.concurrent.atomic.AtomicReference

/**
 * Shared security & rendering primitives for FullFileStudio's offline HTML/MHTML viewers
 * (both static inline preview and the dedicated kernel-seccomp `:html_sandbox` JS process).
 *
 * Key invariants:
 * - Documents are served from a virtual RFC 2606 `.invalid` HTTPS origin (`https://sandbox.invalid/index.html`)
 *   so modern web APIs (`history.replaceState`, `URL(..., location.href)`, `#hash` anchors, `crypto.subtle`,
 *   ephemeral `localStorage`/`sessionStorage`, Canvas, WebGL, WASM, `data:`/`blob:` fetches) work cleanly
 *   without touching the network.
 * - Security policies (`Content-Security-Policy`, `Permissions-Policy`, `X-DNS-Prefetch-Control`,
 *   `Referrer-Policy`) are enforced BOTH as real HTTP response headers AND as comment-safe `<meta>` tags.
 * - Cross-process document handoff uses kernel read-only `SharedMemory` (`PROT_READ`), writing zero
 *   temp files to storage and granting zero `content://` URIs to `:html_sandbox`.
 */
object OfflineHtmlSandboxDocument {

    const val VIRTUAL_SCHEME = "https"
    const val VIRTUAL_HOST = "sandbox.invalid"
    const val VIRTUAL_ORIGIN = "$VIRTUAL_SCHEME://$VIRTUAL_HOST"
    const val ENTRY_URL = "$VIRTUAL_ORIGIN/index.html"
    const val MAX_TRANSFER_BYTES = 48 * 1024 * 1024

    fun cspHeader(
        javascriptEnabled: Boolean,
        includeFrameAncestors: Boolean = true,
        allowDataFrames: Boolean = javascriptEnabled
    ): String {
        val base = if (javascriptEnabled) {
            val frameSources = if (allowDataFrames) "'self' data: blob: about:" else "'self' blob: about:"
            "default-src 'none'; " +
                "script-src 'self' 'unsafe-inline' 'unsafe-eval' 'wasm-unsafe-eval' data: blob:; " +
                "style-src 'self' 'unsafe-inline' data: blob:; " +
                "img-src 'self' data: blob: about:; " +
                "font-src 'self' data: blob:; " +
                "media-src 'self' data: blob:; " +
                "worker-src 'none'; " +
                "child-src $frameSources; " +
                "frame-src $frameSources; " +
                "connect-src 'self' data: blob:; " +
                "form-action 'none'; " +
                "base-uri 'self'; " +
                "object-src 'none'"
        } else {
            "default-src 'none'; " +
                "script-src 'none'; " +
                "style-src 'self' 'unsafe-inline' data: blob:; " +
                "img-src 'self' data: blob: about:; " +
                "font-src 'self' data: blob:; " +
                "media-src 'self' data: blob:; " +
                "frame-src 'none'; " +
                "connect-src 'none'; " +
                "form-action 'none'; " +
                "base-uri 'self'; " +
                "object-src 'none'"
        }
        return if (includeFrameAncestors) "$base; frame-ancestors 'self'" else base
    }

    fun securityResponseHeaders(
        javascriptEnabled: Boolean,
        allowDataFrames: Boolean = javascriptEnabled
    ): Map<String, String> = mapOf(
        "Content-Security-Policy" to cspHeader(javascriptEnabled, includeFrameAncestors = true, allowDataFrames = allowDataFrames),
        "X-DNS-Prefetch-Control" to "off",
        "Referrer-Policy" to "no-referrer",
        "Permissions-Policy" to "camera=(), microphone=(), geolocation=(), payment=(), display-capture=(), publickey-credentials-get=()",
        "X-Content-Type-Options" to "nosniff",
        "Cross-Origin-Resource-Policy" to "same-origin",
        "Cache-Control" to "no-store, max-age=0"
    )

    /**
     * Injected into every frame (`main`, `iframe`, `srcdoc`, `blob:`) via
     * `WebViewCompat.addDocumentStartJavaScript` BEFORE any page script parses.
     * Neutralizes out-of-band network/DNS/WebRTC/hardware/dialog exfiltration channels while
     * preserving 100% of offline rendering, DOM, Canvas, SVG, WebGL, WASM, and `data:`/`blob:` APIs.
     */
    const val DOCUMENT_START_LOCKDOWN_JS: String = """
(function() {
  'use strict';
  var sealWindow = function(win) {
    if (!win) return;
    try {
      if (win.__ffsSandboxSealed) return;
    } catch (_) {
      return;
    }
    var defProp = win.Object.defineProperty;
    var getDesc = win.Object.getOwnPropertyDescriptor;
    var freezeObj = win.Object.freeze;
    var lock = function(obj, prop, value) {
      if (!obj) return;
      try {
        defProp(obj, prop, { value: value, writable: false, configurable: false, enumerable: false });
      } catch (_) {}
    };
    var lockGetter = function(obj, prop, getter) {
      if (!obj) return;
      try {
        defProp(obj, prop, { get: getter, set: undefined, configurable: false, enumerable: false });
      } catch (_) {}
    };
    lock(win, '__ffsSandboxSealed', true);

    var NativeURL = win.URL;
    var urlProto = NativeURL && NativeURL.prototype;
    var urlProtoDesc = urlProto ? getDesc(urlProto, 'protocol') : null;
    var nativeUrlProtocol = (urlProtoDesc && typeof urlProtoDesc.get === 'function') ? urlProtoDesc.get : null;
    var urlHostDesc = urlProto ? getDesc(urlProto, 'hostname') : null;
    var nativeUrlHostname = (urlHostDesc && typeof urlHostDesc.get === 'function') ? urlHostDesc.get : null;
    var nativeString = win.String;
    var nativeReflectApply = win.Reflect ? win.Reflect.apply : null;
    var safeApply = function(fn, thisArg, args) {
      return nativeReflectApply ? nativeReflectApply(fn, thisArg, args) : fn.apply(thisArg, args);
    };
    var nativeSlice = win.Array.prototype.slice;
    var NativeDOMException = win.DOMException;
    var NativeTypeError = win.TypeError;
    var NativePromise = win.Promise;
    var blockedCtor = function(name) {
      return function() {
        throw new NativeDOMException(name + ' is disabled in FullFileStudio Offline Sandbox', 'SecurityError');
      };
    };
    var isAllowedUrl = function(raw) {
      try {
        var u = new NativeURL(nativeString(raw), win.location.href);
        var proto = nativeUrlProtocol ? nativeString(safeApply(nativeUrlProtocol, u, [])) : nativeString(u.protocol);
        if (proto === 'data:' || proto === 'blob:' || proto === 'about:') return true;
        var host = nativeUrlHostname ? nativeString(safeApply(nativeUrlHostname, u, [])) : nativeString(u.hostname);
        return proto === 'https:' && host === 'sandbox.invalid';
      } catch (_) {
        return false;
      }
    };

    // Block WebSocket, WebTransport, EventSource, WebRTC (STUN/TURN/ICE/mDNS), Worker, SharedWorker
    lock(win, 'WebSocket', blockedCtor('WebSocket'));
    lock(win, 'WebTransport', blockedCtor('WebTransport'));
    lock(win, 'EventSource', blockedCtor('EventSource'));
    lock(win, 'RTCPeerConnection', blockedCtor('RTCPeerConnection'));
    lock(win, 'webkitRTCPeerConnection', blockedCtor('RTCPeerConnection'));
    lock(win, 'mozRTCPeerConnection', blockedCtor('RTCPeerConnection'));
    lock(win, 'RTCDataChannel', blockedCtor('RTCDataChannel'));
    lock(win, 'RTCSessionDescription', blockedCtor('RTCSessionDescription'));
    lock(win, 'RTCIceCandidate', blockedCtor('RTCIceCandidate'));
    lock(win, 'Worker', blockedCtor('Worker'));
    lock(win, 'SharedWorker', blockedCtor('SharedWorker'));

    // Wrap fetch() with single-coercion URL check & native Request.prototype.url getter
    if (typeof win.fetch === 'function') {
      var nativeFetch = win.fetch.bind(win);
      var NativeRequest = win.Request;
      var reqUrlDesc = (NativeRequest && NativeRequest.prototype)
        ? getDesc(NativeRequest.prototype, 'url')
        : null;
      var nativeReqUrlGet = (reqUrlDesc && typeof reqUrlDesc.get === 'function') ? reqUrlDesc.get : null;
      lock(win, 'fetch', function(input, init) {
        if (NativeRequest && input instanceof NativeRequest) {
          var reqUrl;
          try {
            reqUrl = nativeReqUrlGet
              ? nativeString(safeApply(nativeReqUrlGet, input, []))
              : nativeString(input.url);
          } catch (_) {
            return NativePromise.reject(new NativeTypeError('Blocked by FullFileStudio Offline Sandbox'));
          }
          if (!isAllowedUrl(reqUrl)) {
            return NativePromise.reject(new NativeTypeError('Blocked by FullFileStudio Offline Sandbox'));
          }
          return nativeFetch(input, init);
        }
        var coercedUrl;
        try {
          coercedUrl = nativeString(input);
        } catch (_) {
          return NativePromise.reject(new NativeTypeError('Blocked by FullFileStudio Offline Sandbox'));
        }
        if (!isAllowedUrl(coercedUrl)) {
          return NativePromise.reject(new NativeTypeError('Blocked by FullFileStudio Offline Sandbox'));
        }
        return nativeFetch(coercedUrl, init);
      });
    }

    // Wrap XMLHttpRequest.prototype.open with single-coercion URL check (prevents TOCTOU bypass)
    if (win.XMLHttpRequest && win.XMLHttpRequest.prototype) {
      var nativeOpen = win.XMLHttpRequest.prototype.open;
      lock(win.XMLHttpRequest.prototype, 'open', function(method, url) {
        var coercedUrl = nativeString(url);
        if (!isAllowedUrl(coercedUrl)) {
          throw new NativeDOMException('Blocked by FullFileStudio Offline Sandbox', 'SecurityError');
        }
        var args = safeApply(nativeSlice, arguments, []);
        args[1] = coercedUrl;
        return safeApply(nativeOpen, this, args);
      });
    }

    // Neutralize navigator exfiltration & hardware APIs on BOTH Navigator.prototype and navigator
    var blockedGeo = freezeObj({
      getCurrentPosition: function(_, err) { if (typeof err === 'function') err({ code: 1, message: 'Blocked' }); },
      watchPosition: function(_, err) { if (typeof err === 'function') err({ code: 1, message: 'Blocked' }); return 0; },
      clearWatch: function() {}
    });
    var blockedSendBeacon = function() { return false; };
    var blockedPromise = function() { return NativePromise.reject(new NativeDOMException('Blocked by FullFileStudio Offline Sandbox', 'NotAllowedError')); };
    var returnUndef = function() { return undefined; };
    var returnBlockedGeo = function() { return blockedGeo; };
    var navProto = win.Navigator && win.Navigator.prototype;
    if (navProto) {
      lock(navProto, 'sendBeacon', blockedSendBeacon);
      lock(navProto, 'share', blockedPromise);
      lock(navProto, 'getBattery', blockedPromise);
      lock(navProto, 'vibrate', function() { return false; });
      lockGetter(navProto, 'geolocation', returnBlockedGeo);
      lockGetter(navProto, 'mediaDevices', returnUndef);
      lockGetter(navProto, 'bluetooth', returnUndef);
      lockGetter(navProto, 'usb', returnUndef);
      lockGetter(navProto, 'serial', returnUndef);
      lockGetter(navProto, 'hid', returnUndef);
      lockGetter(navProto, 'nfc', returnUndef);
      lockGetter(navProto, 'credentials', returnUndef);
      lockGetter(navProto, 'serviceWorker', returnUndef);
      lockGetter(navProto, 'connection', returnUndef);
    }
    if (win.Clipboard && win.Clipboard.prototype) {
      lock(win.Clipboard.prototype, 'read', blockedPromise);
      lock(win.Clipboard.prototype, 'readText', blockedPromise);
    }
    var nav = win.navigator;
    if (nav) {
      lock(nav, 'sendBeacon', blockedSendBeacon);
      lock(nav, 'geolocation', blockedGeo);
      lock(nav, 'mediaDevices', undefined);
      lock(nav, 'bluetooth', undefined);
      lock(nav, 'usb', undefined);
      lock(nav, 'serial', undefined);
      lock(nav, 'hid', undefined);
      lock(nav, 'nfc', undefined);
      lock(nav, 'credentials', undefined);
      lock(nav, 'serviceWorker', undefined);
      lock(nav, 'share', undefined);
      lock(nav, 'getBattery', undefined);
      lock(nav, 'connection', undefined);
      if (nav.clipboard) {
        try {
          lock(nav.clipboard, 'read', blockedPromise);
          lock(nav.clipboard, 'readText', blockedPromise);
        } catch (_) {}
      }
    }

    // Prevent popup loops and blocking JS dialog DoS (also blocked natively in WebChromeClient)
    lock(win, 'open', function() { return null; });
    lock(win, 'alert', function() {});
    lock(win, 'confirm', function() { return false; });
    lock(win, 'prompt', function() { return null; });
    lock(win, 'print', function() {});

    // Prevent form navigation exfiltration
    if (win.HTMLFormElement && win.HTMLFormElement.prototype) {
      lock(win.HTMLFormElement.prototype, 'submit', function() {});
      lock(win.HTMLFormElement.prototype, 'requestSubmit', function() {});
    }

    // Seal synchronous about:blank / static / dynamically inserted iframes immediately so fresh child
    // realms cannot expose unpatched RTCPeerConnection/WebSocket/Worker/fetch before document-start fires.
    var winLenDesc = getDesc(win, 'length');
    var nativeWinLenGet = (winLenDesc && typeof winLenDesc.get === 'function') ? winLenDesc.get : null;
    var docQsa = (win.Document && win.Document.prototype && typeof win.Document.prototype.querySelectorAll === 'function')
      ? win.Document.prototype.querySelectorAll
      : null;
    var captureGetter = function(proto, prop) {
      var d = proto ? getDesc(proto, prop) : null;
      return (d && typeof d.get === 'function') ? d.get : null;
    };
    var iframeProto = win.HTMLIFrameElement && win.HTMLIFrameElement.prototype;
    var frameProto = win.HTMLFrameElement && win.HTMLFrameElement.prototype;
    var objectProto = win.HTMLObjectElement && win.HTMLObjectElement.prototype;
    var embedProto = win.HTMLEmbedElement && win.HTMLEmbedElement.prototype;
    var nativeIFrameCw = captureGetter(iframeProto, 'contentWindow');
    var nativeFrameCw = captureGetter(frameProto, 'contentWindow');
    var nativeObjectCw = captureGetter(objectProto, 'contentWindow');

    var sealFrameNode = function(el) {
      if (!el) return;
      try {
        var cw = null;
        if (nativeIFrameCw && win.HTMLIFrameElement && el instanceof win.HTMLIFrameElement) {
          cw = safeApply(nativeIFrameCw, el, []);
        } else if (nativeFrameCw && win.HTMLFrameElement && el instanceof win.HTMLFrameElement) {
          cw = safeApply(nativeFrameCw, el, []);
        } else if (nativeObjectCw && win.HTMLObjectElement && el instanceof win.HTMLObjectElement) {
          cw = safeApply(nativeObjectCw, el, []);
        }
        if (cw) sealWindow(cw);
      } catch (_) {}
    };

    var sealChildFrames = function() {
      try {
        var count = nativeWinLenGet ? safeApply(nativeWinLenGet, win, []) : win.length;
        if (typeof count === 'number' && count > 0) {
          for (var i = 0; i < count; i++) {
            try { if (win[i]) sealWindow(win[i]); } catch (_) {}
          }
        }
      } catch (_) {}
      try {
        var d = win.document;
        if (d && docQsa) {
          var nodes = safeApply(docQsa, d, ['iframe,frame,object,embed']);
          if (nodes && nodes.length) {
            for (var j = 0; j < nodes.length; j++) {
              sealFrameNode(nodes[j]);
            }
          }
        }
      } catch (_) {}
    };

    // Lock [Replaceable] window.frames so attackers cannot neutralize sealChildFrames or bypass frame sealing
    lockGetter(win, 'frames', function() {
      sealChildFrames();
      return win;
    });

    var wrapFrameAccessor = function(proto, prop, isDoc) {
      if (!proto) return;
      var d = getDesc(proto, prop);
      if (!d || typeof d.get !== 'function') return;
      var origGet = d.get;
      lockGetter(proto, prop, function() {
        var res = safeApply(origGet, this, []);
        try {
          var targetWin = isDoc ? (res && res.defaultView) : res;
          if (targetWin) sealWindow(targetWin);
        } catch (_) {}
        return res;
      });
    };
    var wrapSvgDocMethod = function(proto) {
      if (!proto || typeof proto.getSVGDocument !== 'function') return;
      var orig = proto.getSVGDocument;
      lock(proto, 'getSVGDocument', function() {
        var doc = safeApply(orig, this, arguments);
        try { if (doc && doc.defaultView) sealWindow(doc.defaultView); } catch (_) {}
        return doc;
      });
    };
    wrapFrameAccessor(iframeProto, 'contentWindow', false);
    wrapFrameAccessor(iframeProto, 'contentDocument', true);
    wrapFrameAccessor(frameProto, 'contentWindow', false);
    wrapFrameAccessor(frameProto, 'contentDocument', true);
    wrapFrameAccessor(objectProto, 'contentWindow', false);
    wrapFrameAccessor(objectProto, 'contentDocument', true);
    wrapSvgDocMethod(iframeProto);
    wrapSvgDocMethod(objectProto);
    wrapSvgDocMethod(embedProto);

    var wrapDomMutator = function(proto, method) {
      if (!proto || typeof proto[method] !== 'function') return;
      var orig = proto[method];
      lock(proto, method, function() {
        var res = safeApply(orig, this, arguments);
        sealChildFrames();
        return res;
      });
    };
    var nodeProto = win.Node && win.Node.prototype;
    wrapDomMutator(nodeProto, 'appendChild');
    wrapDomMutator(nodeProto, 'insertBefore');
    wrapDomMutator(nodeProto, 'replaceChild');
    var elemProto = win.Element && win.Element.prototype;
    wrapDomMutator(elemProto, 'append');
    wrapDomMutator(elemProto, 'prepend');
    wrapDomMutator(elemProto, 'after');
    wrapDomMutator(elemProto, 'before');
    wrapDomMutator(elemProto, 'replaceWith');
    wrapDomMutator(elemProto, 'replaceChildren');
    wrapDomMutator(elemProto, 'insertAdjacentElement');
    wrapDomMutator(elemProto, 'insertAdjacentHTML');
    wrapDomMutator(elemProto, 'setHTMLUnsafe');
    var docProto = win.Document && win.Document.prototype;
    wrapDomMutator(docProto, 'open');
    wrapDomMutator(docProto, 'write');
    wrapDomMutator(docProto, 'writeln');
    wrapDomMutator(docProto, 'append');
    wrapDomMutator(docProto, 'prepend');
    wrapDomMutator(docProto, 'replaceChildren');
    var fragProto = win.DocumentFragment && win.DocumentFragment.prototype;
    wrapDomMutator(fragProto, 'append');
    wrapDomMutator(fragProto, 'prepend');
    wrapDomMutator(fragProto, 'replaceChildren');
    var charDataProto = win.CharacterData && win.CharacterData.prototype;
    wrapDomMutator(charDataProto, 'after');
    wrapDomMutator(charDataProto, 'before');
    wrapDomMutator(charDataProto, 'replaceWith');
    var rangeProto = win.Range && win.Range.prototype;
    wrapDomMutator(rangeProto, 'insertNode');
    wrapDomMutator(rangeProto, 'surroundContents');
    var shadowProto = win.ShadowRoot && win.ShadowRoot.prototype;
    wrapDomMutator(shadowProto, 'append');
    wrapDomMutator(shadowProto, 'prepend');
    wrapDomMutator(shadowProto, 'replaceChildren');
    wrapDomMutator(shadowProto, 'setHTMLUnsafe');
    var wrapHtmlSetter = function(proto, prop) {
      if (!proto) return;
      var d = getDesc(proto, prop);
      if (!d || typeof d.set !== 'function') return;
      var origGet = d.get;
      var origSet = d.set;
      try {
        defProp(proto, prop, {
          get: origGet,
          set: function(v) {
            safeApply(origSet, this, [v]);
            sealChildFrames();
          },
          configurable: false,
          enumerable: d.enumerable
        });
      } catch (_) {}
    };
    wrapHtmlSetter(elemProto, 'innerHTML');
    wrapHtmlSetter(elemProto, 'outerHTML');
    wrapHtmlSetter(shadowProto, 'innerHTML');

    // Seal static HTML-parsed frames as soon as they enter the DOM tree
    try {
      var NativeMO = win.MutationObserver;
      if (typeof NativeMO === 'function' && win.document) {
        var mo = new NativeMO(function() { sealChildFrames(); });
        mo.observe(win.document, { childList: true, subtree: true });
      }
      if (typeof win.addEventListener === 'function') {
        win.addEventListener('DOMContentLoaded', sealChildFrames, true);
      }
    } catch (_) {}
    sealChildFrames();
  };
  sealWindow(window);
})();
"""

    /**
     * Prepares an HTML document with strict CSP + DNS prefetch disable + non-destructive fallback
     * typography/colors (or optional forced app theme colors).
     */
    fun prepareDocumentHtml(
        rawHtml: String,
        javascriptEnabled: Boolean,
        isDarkTheme: Boolean,
        bgHex: String,
        fgHex: String,
        accentHex: String,
        forceAppTheme: Boolean,
        allowDataFrames: Boolean = javascriptEnabled,
        extraHeadPrefix: String = ""
    ): String {
        val cleanedHtml = stripConflictingHeadTagsCommentSafe(rawHtml, javascriptEnabled = javascriptEnabled)
        val hasViewport = VIEWPORT_META_REGEX.containsMatchIn(cleanedHtml)
        val viewportMeta = if (hasViewport) "" else """<meta name="viewport" content="width=device-width, initial-scale=1.0">"""
        val styleBlock = if (forceAppTheme) {
            """
            <style id="ffs-theme-defaults">
                :root { color-scheme: ${if (isDarkTheme) "dark" else "light"}; }
                html, body {
                    background-color: $bgHex !important;
                    color: $fgHex !important;
                    font-family: -apple-system, BlinkMacSystemFont, "Segoe UI", Roboto, sans-serif;
                    line-height: 1.55;
                    word-wrap: break-word;
                }
                a { color: $accentHex !important; }
                img, svg, video, canvas, table { max-width: 100%; height: auto; }
                pre, code { overflow-x: auto; max-width: 100%; }
            </style>
            """.trimIndent()
        } else {
            // Zero-specificity :where(body) defaults so bare HTML inherits the app palette cleanly,
            // while saved pages styling `body { background: ... }` propagate seamlessly across the
            // entire CSS viewport canvas (setting background on `html` would block propagation).
            """
            <style id="ffs-theme-defaults">
                :where(body) {
                    background-color: $bgHex;
                    color: $fgHex;
                    font-family: -apple-system, BlinkMacSystemFont, "Segoe UI", Roboto, sans-serif;
                    line-height: 1.55;
                    margin: 12px;
                    word-wrap: break-word;
                }
                :where(a) { color: $accentHex; }
                :where(img, svg, video, canvas) { max-width: 100%; height: auto; }
                :where(pre, code) { overflow-x: auto; max-width: 100%; }
            </style>
            """.trimIndent()
        }
        val metaCsp = cspHeader(javascriptEnabled, includeFrameAncestors = false, allowDataFrames = allowDataFrames)
        val header = buildString {
            append("""<meta charset="UTF-8">""")
            if (viewportMeta.isNotEmpty()) append('\n').append(viewportMeta)
            append('\n').append("""<meta http-equiv="Content-Security-Policy" content="$metaCsp">""")
            append('\n').append("""<meta http-equiv="x-dns-prefetch-control" content="off">""")
            append('\n').append("""<meta name="referrer" content="no-referrer">""")
            if (extraHeadPrefix.isNotEmpty()) append('\n').append(extraHeadPrefix)
            append('\n').append(styleBlock)
        }
        return injectHeadContentCommentSafe(cleanedHtml, header, javascriptEnabled = javascriptEnabled)
    }

    /**
     * Serves `https://sandbox.invalid/index.html` (and `/`) from memory ONLY for top-level main-frame
     * loads (`isForMainFrame == true`, blocking recursive `<iframe src="https://sandbox.invalid/">`
     * DoS), lets local `data:` / `blob:` / `about:` pass through Chromium's in-memory handler,
     * silences favicon requests on the virtual origin, and hard-blocks EVERY external request with 403.
     */
    fun interceptRequest(
        url: Uri?,
        documentBytes: ByteArray,
        javascriptEnabled: Boolean,
        isForMainFrame: Boolean = true,
        allowDataFrames: Boolean = javascriptEnabled
    ): WebResourceResponse? {
        if (url == null) return blockedResponse()
        val scheme = url.scheme?.lowercase(Locale.ROOT) ?: ""
        if (scheme == "about" || scheme == "data" || scheme == "blob") {
            return null
        }
        if (scheme == VIRTUAL_SCHEME && url.host.equals(VIRTUAL_HOST, ignoreCase = true)) {
            val path = url.path.orEmpty()
            if (isForMainFrame && (path.isEmpty() || path == "/" || path == "/index.html")) {
                return WebResourceResponse(
                    "text/html",
                    "UTF-8",
                    200,
                    "OK",
                    securityResponseHeaders(javascriptEnabled, allowDataFrames = allowDataFrames),
                    ByteArrayInputStream(documentBytes)
                )
            }
            if (path == "/favicon.ico") {
                return WebResourceResponse(
                    "image/x-icon",
                    null,
                    204,
                    "No Content",
                    mapOf("Cache-Control" to "no-store"),
                    ByteArrayInputStream(ByteArray(0))
                )
            }
        }
        return blockedResponse()
    }

    fun blockedResponse(): WebResourceResponse = WebResourceResponse(
        "text/plain",
        "UTF-8",
        403,
        "Blocked by FullFileStudio Offline Sandbox",
        mapOf("Cache-Control" to "no-store"),
        ByteArrayInputStream(ByteArray(0))
    )

    /**
     * Returns true when [url] is an in-document anchor or same-virtual-origin entry URL that should
     * be handled inside the page rather than routed to [LinkActionSheet].
     */
    fun isInDocumentNavigation(url: String?): Boolean {
        if (url.isNullOrBlank()) return false
        if (url.startsWith("#")) return true
        if (url.startsWith("about:blank#")) return true
        if (url.startsWith("$ENTRY_URL#") || url.startsWith("$VIRTUAL_ORIGIN/#")) return true
        return false
    }

    /**
     * Returns true when [url] points at our internal virtual RFC 2606 `.invalid` host (e.g. a
     * broken relative link like `page2.html` resolved to `https://sandbox.invalid/page2.html`, or
     * a `blob:https://sandbox.invalid/<uuid>` URL), which must NEVER be offered to the user in
     * `LinkActionSheet` / external browsers.
     */
    fun isVirtualOriginUrl(url: String?): Boolean {
        if (url.isNullOrBlank()) return false
        var candidate = url.trim()
        while (candidate.startsWith("blob:", ignoreCase = true)) {
            candidate = candidate.substring(5).trimStart()
        }
        if (candidate.isEmpty()) return false
        return try {
            candidate.toUri().host.equals(VIRTUAL_HOST, ignoreCase = true)
        } catch (_: Throwable) {
            candidate.contains("://$VIRTUAL_HOST", ignoreCase = true)
        }
    }

    /**
     * Strips `<base ...>`, saved-page `<meta http-equiv="Content-Security-Policy" ...>`, and
     * `<meta http-equiv="refresh" ...>` tags outside HTML comments, `<script>`, and `<style>` blocks
     * so saved site metadata cannot hijack `#anchors` to external domains or intersect with our CSP
     * to block MHTML-inlined `data:` scripts/styles.
     */
    fun stripConflictingHeadTagsCommentSafe(
        htmlSource: String,
        javascriptEnabled: Boolean = true
    ): String {
        if (htmlSource.isEmpty()) return htmlSource
        val hasCandidate = htmlSource.contains("<base", ignoreCase = true) ||
            htmlSource.contains("http-equiv", ignoreCase = true)
        if (!hasCandidate) return htmlSource

        val sb = StringBuilder(htmlSource.length)
        val len = htmlSource.length
        var i = 0
        var changed = false
        // Stack of namespace frames: true = foreign (SVG/MathML DATA state), false = HTML integration point
        val foreignStack = ArrayList<Boolean>()

        while (i < len) {
            val lt = htmlSource.indexOf('<', i)
            if (lt < 0) {
                sb.append(htmlSource, i, len)
                break
            }
            if (lt > i) sb.append(htmlSource, i, lt)

            if (lt + 4 <= len && htmlSource.startsWith("<!--", lt)) {
                val end = findHtmlCommentEnd(htmlSource, lt)
                sb.append(htmlSource, lt, end)
                i = end
                continue
            }

            if (lt + 1 < len && (htmlSource[lt + 1] == '!' || htmlSource[lt + 1] == '?' || htmlSource[lt + 1] == '/')) {
                val gt = htmlSource.indexOf('>', lt + 1)
                val end = if (gt >= 0) gt + 1 else len
                if (htmlSource[lt + 1] == '/' && foreignStack.isNotEmpty()) {
                    val closeName = extractTagName(htmlSource, lt + 2, if (gt >= 0) gt else len)
                    if (closeName == "svg" || closeName == "math") {
                        while (foreignStack.isNotEmpty()) {
                            val wasForeign = foreignStack.removeAt(foreignStack.lastIndex)
                            if (wasForeign) break
                        }
                    } else if (closeName in SVG_HTML_INTEGRATION_POINTS && foreignStack.lastOrNull() == false) {
                        foreignStack.removeAt(foreignStack.lastIndex)
                    }
                }
                sb.append(htmlSource, lt, end)
                i = end
                continue
            }

            // Per WHATWG HTML5 §13.2.5.6, start tag names MUST begin with ASCII alpha.
            val nameStart = lt + 1
            if (nameStart >= len || !isAsciiAlpha(htmlSource[nameStart])) {
                sb.append('<')
                i = lt + 1
                continue
            }
            var nameEnd = nameStart + 1
            while (nameEnd < len && isHtmlTagNameRest(htmlSource[nameEnd])) {
                nameEnd++
            }

            val gt = findTagCloseHtml5(htmlSource, nameEnd)
            if (gt < 0) {
                sb.append(htmlSource, lt, len)
                break
            }
            val tagName = htmlSource.substring(nameStart, nameEnd).lowercase(Locale.ROOT)
            val rawTag = htmlSource.substring(lt, gt + 1)
            val selfClosing = isSelfClosingTag(htmlSource, nameEnd, gt)
            var inForeignContent = foreignStack.lastOrNull() == true

            // Per WHATWG HTML5 §13.2.6.5, certain HTML tags break out of foreign SVG/MathML content
            if (inForeignContent && tagName in FOREIGN_BREAKOUT_TAGS) {
                foreignStack.clear()
                inForeignContent = false
            }

            val shouldStrip = when (tagName) {
                "base" -> true
                "meta" -> isConflictingMetaTagHtml5(htmlSource, nameEnd, gt)
                else -> false
            }

            if (shouldStrip) {
                changed = true
            } else {
                sb.append(rawTag)
            }
            i = gt + 1

            if ((tagName == "svg" || tagName == "math") && !selfClosing) {
                foreignStack.add(true)
            } else if (inForeignContent && tagName in SVG_HTML_INTEGRATION_POINTS && !selfClosing) {
                foreignStack.add(false)
            } else if (!inForeignContent && (tagName in RAW_OR_RCDATA_ELEMENTS || (javascriptEnabled && tagName == "noscript"))) {
                // In HTML5 §13.2.6.5, foreign content stays in DATA state (e.g., <svg><style></svg> has NO rawtext mode)
                val closeIdx = findRawTextClosingTag(htmlSource, i, tagName)
                if (closeIdx >= 0) {
                    sb.append(htmlSource, i, closeIdx)
                    i = closeIdx
                } else {
                    sb.append(htmlSource, i, len)
                    break
                }
            }
        }

        return if (changed) sb.toString() else htmlSource
    }

    /**
     * Comment-aware HTML `<head>` injector that skips `<!-- ... -->` comments, bogus comments,
     * whitespace, and `<!DOCTYPE ...>` declarations before locating the real opening `<head>` tag.
     *
     * Stops immediately before any non-wrapper start tag (`<template>`, `<noscript>`, `<script>`,
     * `<style>`, `<svg>`, `<div>`, `<body>`, etc.) so neither HTML5 `<template>`/`<noscript>`
     * smuggling nor pre-`<head>` scripts/body elements can trap or precede our injected CSP and
     * inline lockdown `<script>`.
     */
    fun injectHeadContentCommentSafe(
        htmlSource: String,
        headContent: String,
        javascriptEnabled: Boolean = true
    ): String {
        var i = 0
        val len = htmlSource.length
        var htmlOpenTagEnd = -1
        var doctypeEnd = -1

        while (i < len) {
            val lt = htmlSource.indexOf('<', i)
            if (lt < 0) break
            // Non-whitespace text before <head> implicitly opens <head></head><body> in HTML5;
            // inject <head> before it rather than scanning into body content.
            if (hasNonWhitespaceBetween(htmlSource, i, lt)) break
            if (lt + 4 <= len && htmlSource.startsWith("<!--", lt)) {
                i = findHtmlCommentEnd(htmlSource, lt)
                continue
            }
            if (lt + 9 <= len && htmlSource.regionMatches(lt, "<!doctype", 0, 9, ignoreCase = true)) {
                val gt = htmlSource.indexOf('>', lt + 9)
                if (gt < 0) break
                doctypeEnd = gt + 1
                i = gt + 1
                continue
            }
            if (lt + 1 < len && (htmlSource[lt + 1] == '!' || htmlSource[lt + 1] == '?')) {
                val gt = htmlSource.indexOf('>', lt + 1)
                if (gt < 0) break
                i = gt + 1
                continue
            }
            if (lt + 1 < len && htmlSource[lt + 1] == '/') {
                val gt = htmlSource.indexOf('>', lt + 2)
                if (gt < 0) break
                val endName = extractTagName(htmlSource, lt + 2, gt)
                if (endName == "head" || endName == "body" || endName == "html" || endName == "br") {
                    break
                }
                i = gt + 1
                continue
            }
            val nameStart = lt + 1
            if (nameStart >= len || !isAsciiAlpha(htmlSource[nameStart])) {
                break
            }
            var nameEnd = nameStart + 1
            while (nameEnd < len && isHtmlTagNameRest(htmlSource[nameEnd])) {
                nameEnd++
            }
            val nextGt = findTagCloseHtml5(htmlSource, nameEnd)
            if (nextGt < 0) break
            val tagName = htmlSource.substring(nameStart, nameEnd).lowercase(Locale.ROOT)

            if (tagName == "head") {
                return buildString(len + headContent.length + 16) {
                    append(htmlSource, 0, nextGt + 1)
                    append('\n')
                    append(headContent)
                    append(htmlSource, nextGt + 1, len)
                }
            }
            if (htmlOpenTagEnd < 0 && tagName == "html") {
                htmlOpenTagEnd = nextGt + 1
                i = nextGt + 1
                continue
            }

            // Any other element before <head> (<template>, <noscript>, <script>, <style>, <svg>,
            // <body>, <div>, etc.) either opens an implicit <head> (so injecting after it would
            // run attacker scripts first or land inside <template>/<noscript>) or closes <head>
            // and enters <body> (where Chromium ignores <meta http-equiv="Content-Security-Policy">).
            break
        }

        if (htmlOpenTagEnd >= 0) {
            return buildString(len + headContent.length + 32) {
                append(htmlSource, 0, htmlOpenTagEnd)
                append("<head>")
                append(headContent)
                append("</head>")
                append(htmlSource, htmlOpenTagEnd, len)
            }
        }
        if (doctypeEnd >= 0) {
            return buildString(len + headContent.length + 48) {
                append(htmlSource, 0, doctypeEnd)
                append("<html><head>")
                append(headContent)
                append("</head><body>")
                append(htmlSource, doctypeEnd, len)
                append("</body></html>")
            }
        }
        return "<!DOCTYPE html><html><head>$headContent</head><body>$htmlSource</body></html>"
    }

    /**
     * Fast comment-aware check whether [htmlSource] contains `<script>` tags or inline DOM event
     * handlers so the static inline viewer can surface a 1-tap "Open in JS Sandbox" prompt.
     */
    fun containsExecutableScripts(htmlSource: String): Boolean {
        if (htmlSource.isEmpty()) return false
        val stripped = stripHtmlCommentsHtml5(htmlSource)
        return SCRIPT_TAG_REGEX.containsMatchIn(stripped) || INLINE_HANDLER_REGEX.containsMatchIn(stripped)
    }

    private const val BINDER_INTERFACE_TOKEN = "me.hlebkukleuski.fullfilestudio.browser.IHtmlSandboxPayload"
    private const val CODE_TAKE_PAYLOAD = IBinder.FIRST_CALL_TRANSACTION
    private const val PAYLOAD_MODE_EMPTY = 0
    private const val PAYLOAD_MODE_SHM = 1
    private const val PAYLOAD_MODE_INLINE = 2
    private const val SHM_ORPHAN_TIMEOUT_MS = 30_000L

    /**
     * Creates a UID-verified, one-shot `IBinder` that transfers HTML UTF-8 bytes to `:html_sandbox`
     * over a kernel read-only `SharedMemory` (`PROT_READ`) segment (falling back to inline bytes
     * only when `SharedMemory` is unavailable, e.g. Robolectric JVM tests).
     *
     * Why a Binder instead of putting `SharedMemory` directly in `Intent` extras:
     * Android's `IActivityTaskManager.startActivity` forbids raw file descriptors inside `Intent`
     * parcels (`Not allowed to write file descriptors here`), whereas direct app-to-app Binder
     * transactions natively duplicate `SharedMemory` FDs with zero disk I/O and no 1 MB Binder cap.
     */
    fun createOneShotPayloadBinder(htmlSource: String): IBinder? {
        val bytes = htmlSource.toByteArray(StandardCharsets.UTF_8)
        if (bytes.isEmpty() || bytes.size > MAX_TRANSFER_BYTES) return null

        val shmRef = AtomicReference(packBytesIntoReadOnlySharedMemory(bytes))
        val inlineFallbackRef = AtomicReference(if (shmRef.get() == null && bytes.size <= 256 * 1024) bytes else null)
        if (shmRef.get() == null && inlineFallbackRef.get() == null) return null

        // Auto-reap unconsumed SharedMemory after 30s if the target activity is cancelled before reading
        if (shmRef.get() != null) {
            try {
                Handler(Looper.getMainLooper()).postDelayed({
                    try { shmRef.getAndSet(null)?.close() } catch (_: Throwable) {}
                }, SHM_ORPHAN_TIMEOUT_MS)
            } catch (_: Throwable) {}
        }

        val ownerUid = Process.myUid()
        return object : Binder() {
            override fun onTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean {
                if (code != CODE_TAKE_PAYLOAD) {
                    return super.onTransact(code, data, reply, flags)
                }
                data.enforceInterface(BINDER_INTERFACE_TOKEN)
                if (getCallingUid() != ownerUid) {
                    throw SecurityException("Unauthorized caller UID for HTML sandbox payload")
                }
                val out = reply ?: return true
                out.writeNoException()
                val shm = shmRef.getAndSet(null)
                if (shm != null) {
                    try {
                        out.writeInt(PAYLOAD_MODE_SHM)
                        shm.writeToParcel(out, 0)
                    } finally {
                        try { shm.close() } catch (_: Throwable) {}
                    }
                    return true
                }
                val inlineBytes = inlineFallbackRef.getAndSet(null)
                if (inlineBytes != null) {
                    out.writeInt(PAYLOAD_MODE_INLINE)
                    out.writeByteArray(inlineBytes)
                    return true
                }
                out.writeInt(PAYLOAD_MODE_EMPTY)
                return true
            }
        }
    }

    /**
     * Fetches the one-shot HTML payload from [binder] (inside `:html_sandbox`), immediately unmaps
     * and closes the read-only `SharedMemory` segment, and returns the decoded UTF-8 HTML.
     */
    fun takePayloadFromBinder(binder: IBinder?): String? {
        if (binder == null) return null
        val data = Parcel.obtain()
        val reply = Parcel.obtain()
        return try {
            data.writeInterfaceToken(BINDER_INTERFACE_TOKEN)
            if (!binder.transact(CODE_TAKE_PAYLOAD, data, reply, 0)) return null
            reply.readException()
            when (reply.readInt()) {
                PAYLOAD_MODE_SHM -> {
                    val shm = SharedMemory.CREATOR.createFromParcel(reply)
                    readAndCloseSharedMemory(shm)
                }
                PAYLOAD_MODE_INLINE -> {
                    val bytes = reply.createByteArray() ?: return null
                    if (bytes.isEmpty() || bytes.size > MAX_TRANSFER_BYTES) null else String(bytes, StandardCharsets.UTF_8)
                }
                else -> null
            }
        } catch (_: Throwable) {
            null
        } finally {
            data.recycle()
            reply.recycle()
        }
    }

    /**
     * Packs UTF-8 HTML into a kernel read-only (`PROT_READ`) `SharedMemory` segment for zero-disk,
     * zero-URI-grant cross-process transfer to `:html_sandbox` (avoids 1 MB Binder `TransactionTooLargeException`).
     */
    fun packIntoReadOnlySharedMemory(htmlSource: String): SharedMemory? =
        packBytesIntoReadOnlySharedMemory(htmlSource.toByteArray(StandardCharsets.UTF_8))

    private fun packBytesIntoReadOnlySharedMemory(bytes: ByteArray): SharedMemory? {
        if (bytes.isEmpty() || bytes.size > MAX_TRANSFER_BYTES) return null
        val shm = try {
            SharedMemory.create("ffs_html_sandbox", bytes.size)
        } catch (_: Throwable) {
            return null
        }
        try {
            val map = shm.mapReadWrite()
            try {
                map.put(bytes)
            } finally {
                SharedMemory.unmap(map)
            }
            shm.setProtect(OsConstants.PROT_READ)
            return shm
        } catch (_: Throwable) {
            try { shm.close() } catch (_: Throwable) {}
            return null
        }
    }

    /**
     * Reads UTF-8 HTML from a read-only `SharedMemory` segment and immediately unmaps & closes it.
     */
    fun readAndCloseSharedMemory(shm: SharedMemory?): String? {
        if (shm == null) return null
        try {
            val size = shm.size
            if (size <= 0 || size > MAX_TRANSFER_BYTES) return null
            val map = shm.mapReadOnly()
            return try {
                val out = ByteArray(size)
                map.get(out)
                String(out, StandardCharsets.UTF_8)
            } finally {
                SharedMemory.unmap(map)
            }
        } catch (_: Throwable) {
            return null
        } finally {
            try { shm.close() } catch (_: Throwable) {}
        }
    }

    private fun isAsciiAlpha(ch: Char): Boolean = ch in 'a'..'z' || ch in 'A'..'Z'

    private fun isHtml5Whitespace(ch: Char): Boolean =
        ch == ' ' || ch == '\t' || ch == '\n' || ch == '\r' || ch == '\u000C'

    private fun isHtmlTagNameRest(ch: Char): Boolean =
        !isHtml5Whitespace(ch) && ch != '/' && ch != '>' && ch != '\u0000'

    private fun extractTagName(src: String, start: Int, limit: Int): String {
        if (start >= limit || !isAsciiAlpha(src[start])) return ""
        var end = start + 1
        while (end < limit && isHtmlTagNameRest(src[end])) end++
        return src.substring(start, end).lowercase(Locale.ROOT)
    }

    private fun isSelfClosingTag(src: String, afterName: Int, gtIdx: Int): Boolean {
        var k = gtIdx - 1
        while (k >= afterName && isHtml5Whitespace(src[k])) k--
        return k >= afterName && src[k] == '/'
    }

    /**
     * WHATWG HTML5 §13.2.5.32–38 attribute-aware tag-close finder.
     * Enters single/double-quoted mode ONLY immediately after `=` (+ whitespace); quotes inside
     * unquoted attribute values (e.g. `<html x=1'>`) do NOT suppress `>` termination.
     */
    private fun findTagCloseHtml5(src: String, startIdx: Int): Int {
        // 0=beforeAttrName, 1=attrName, 2=afterAttrName, 3=beforeAttrVal, 4=unquotedVal, 5=dq, 6=sq
        var state = 0
        var idx = startIdx
        val len = src.length
        while (idx < len) {
            val ch = src[idx]
            when (state) {
                0 -> when {
                    ch == '>' -> return idx
                    isHtml5Whitespace(ch) || ch == '/' -> {}
                    else -> state = 1
                }
                1 -> when {
                    ch == '>' -> return idx
                    ch == '=' -> state = 3
                    isHtml5Whitespace(ch) -> state = 2
                    ch == '/' -> state = 0
                }
                2 -> when {
                    ch == '>' -> return idx
                    ch == '=' -> state = 3
                    isHtml5Whitespace(ch) -> {}
                    ch == '/' -> state = 0
                    else -> state = 1
                }
                3 -> when {
                    ch == '>' -> return idx
                    isHtml5Whitespace(ch) -> {}
                    ch == '"' -> state = 5
                    ch == '\'' -> state = 6
                    else -> state = 4
                }
                4 -> when {
                    ch == '>' -> return idx
                    isHtml5Whitespace(ch) -> state = 0
                }
                5 -> if (ch == '"') state = 0
                6 -> if (ch == '\'') state = 0
            }
            idx++
        }
        return -1
    }

    /**
     * Returns the index immediately after an HTML5 comment starting at [lt] (`<!--`),
     * honoring WHATWG HTML5 §13.2.5.42–49 abrupt closings (`<!-->`, `<!--->`) and
     * incorrectly-closed comment syntax (`--!>`) in addition to `-->`.
     */
    internal fun findHtmlCommentEnd(src: String, lt: Int): Int {
        val len = src.length
        val bodyStart = lt + 4
        if (bodyStart >= len) return len
        if (src[bodyStart] == '>') return bodyStart + 1
        if (bodyStart + 1 < len && src[bodyStart] == '-' && src[bodyStart + 1] == '>') return bodyStart + 2
        var idx = bodyStart
        while (idx + 2 < len) {
            if (src[idx] == '-' && src[idx + 1] == '-') {
                if (src[idx + 2] == '>') return idx + 3
                if (idx + 3 < len && src[idx + 2] == '!' && src[idx + 3] == '>') return idx + 4
            }
            idx++
        }
        return len
    }

    private fun stripHtmlCommentsHtml5(src: String): String {
        val first = src.indexOf("<!--")
        if (first < 0) return src
        val sb = StringBuilder(src.length)
        var i = 0
        while (i < src.length) {
            val lt = src.indexOf("<!--", i)
            if (lt < 0) {
                sb.append(src, i, src.length)
                break
            }
            if (lt > i) sb.append(src, i, lt)
            i = findHtmlCommentEnd(src, lt)
        }
        return sb.toString()
    }

    private fun findRawTextClosingTag(src: String, startIdx: Int, tagName: String): Int {
        if (tagName == "plaintext") return -1
        val len = src.length
        if (tagName == "script") {
            // WHATWG HTML5 §13.2.5.17–29 script data escaped & double-escaped states
            var escaped = false
            var doubleEscaped = false
            var pos = startIdx
            while (pos < len) {
                val ch = src[pos]
                if (ch == '-' && escaped && pos + 2 < len && src[pos + 1] == '-' && src[pos + 2] == '>') {
                    escaped = false
                    doubleEscaped = false
                    pos += 3
                    continue
                }
                if (ch == '<') {
                    if (!escaped && pos + 3 < len && src.startsWith("<!--", pos)) {
                        escaped = true
                        pos += 4
                        continue
                    }
                    if (escaped && !doubleEscaped && pos + 7 < len &&
                        src.regionMatches(pos, "<script", 0, 7, ignoreCase = true)
                    ) {
                        val after = src[pos + 7]
                        if (after == '>' || after == '/' || isHtml5Whitespace(after)) {
                            doubleEscaped = true
                            pos += 8
                            continue
                        }
                    }
                    if (pos + 8 < len && src.regionMatches(pos, "</script", 0, 8, ignoreCase = true)) {
                        val after = src[pos + 8]
                        if (after == '>' || after == '/' || isHtml5Whitespace(after)) {
                            if (doubleEscaped) {
                                doubleEscaped = false
                                pos += 9
                                continue
                            }
                            return pos
                        }
                    }
                }
                pos++
            }
            return -1
        }
        val needle = "</$tagName"
        var pos = startIdx
        while (pos < len) {
            val found = src.indexOf(needle, pos, ignoreCase = true)
            if (found < 0) return -1
            val after = found + needle.length
            if (after < len && (src[after] == '>' || src[after] == '/' || isHtml5Whitespace(src[after]))) {
                return found
            }
            pos = after
        }
        return -1
    }

    private fun hasNonWhitespaceBetween(src: String, start: Int, end: Int): Boolean {
        for (idx in start until end) {
            val ch = src[idx]
            if (ch != ' ' && ch != '\t' && ch != '\n' && ch != '\r' && ch != '\u000C' && ch != '\uFEFF') {
                return true
            }
        }
        return false
    }

    /**
     * WHATWG HTML5 attribute-aware check for `<meta http-equiv="...">` tags that decodes numeric
     * (`&#114;`, `&#x72;`, optional `;`) and common named character references before matching
     * `content-security-policy`, `content-security-policy-report-only`, `refresh`, or `set-cookie`.
     */
    private fun isConflictingMetaTagHtml5(src: String, attrStart: Int, gtIdx: Int): Boolean {
        var idx = attrStart
        var seenHttpEquiv = false
        while (idx < gtIdx) {
            while (idx < gtIdx && (isHtml5Whitespace(src[idx]) || src[idx] == '/')) idx++
            if (idx >= gtIdx) break
            val nameStart = idx
            // WHATWG HTML5 §13.2.5.32: a leading '=' starts an attribute name containing '='
            idx++
            while (idx < gtIdx && !isHtml5Whitespace(src[idx]) && src[idx] != '=' && src[idx] != '/') idx++
            val attrName = src.substring(nameStart, idx).lowercase(Locale.ROOT)
            while (idx < gtIdx && isHtml5Whitespace(src[idx])) idx++
            var rawVal: String? = null
            if (idx < gtIdx && src[idx] == '=') {
                idx++
                while (idx < gtIdx && isHtml5Whitespace(src[idx])) idx++
                if (idx < gtIdx) {
                    when (src[idx]) {
                        '"', '\'' -> {
                            val quote = src[idx++]
                            val valStart = idx
                            while (idx < gtIdx && src[idx] != quote) idx++
                            rawVal = src.substring(valStart, idx)
                            if (idx < gtIdx && src[idx] == quote) idx++
                        }
                        else -> {
                            val valStart = idx
                            while (idx < gtIdx && !isHtml5Whitespace(src[idx])) idx++
                            rawVal = src.substring(valStart, idx)
                        }
                    }
                }
            }
            if (attrName == "http-equiv" && !seenHttpEquiv) {
                seenHttpEquiv = true
                val decoded = decodeHtmlAttrEntities(rawVal.orEmpty())
                    .trim { it == ' ' || it == '\t' || it == '\n' || it == '\r' || it == '\u000C' }
                    .lowercase(Locale.ROOT)
                if (decoded in CONFLICTING_HTTP_EQUIV_VALUES) return true
            }
        }
        return false
    }

    private fun decodeHtmlAttrEntities(raw: String): String {
        if ('&' !in raw) return raw
        val sb = StringBuilder(raw.length)
        var i = 0
        val len = raw.length
        while (i < len) {
            val ch = raw[i]
            if (ch != '&' || i + 1 >= len) {
                sb.append(ch)
                i++
                continue
            }
            if (raw[i + 1] == '#') {
                var pos = i + 2
                val isHex = pos < len && (raw[pos] == 'x' || raw[pos] == 'X')
                if (isHex) pos++
                val numStart = pos
                while (pos < len) {
                    val d = raw[pos]
                    val ok = if (isHex) (d in '0'..'9' || d in 'a'..'f' || d in 'A'..'F') else (d in '0'..'9')
                    if (!ok) break
                    pos++
                }
                if (pos > numStart) {
                    val codePoint = raw.substring(numStart, pos)
                        .toIntOrNull(if (isHex) 16 else 10)
                    if (pos < len && raw[pos] == ';') pos++
                    if (codePoint != null && codePoint in 1..0x10FFFF) {
                        sb.appendCodePoint(codePoint)
                        i = pos
                        continue
                    }
                }
            } else if (isAsciiAlpha(raw[i + 1])) {
                var pos = i + 1
                while (pos < len && (isAsciiAlpha(raw[pos]) || raw[pos] in '0'..'9')) pos++
                if (pos < len && raw[pos] == ';') {
                    val replacement = when (raw.substring(i + 1, pos).lowercase(Locale.ROOT)) {
                        "hyphen", "dash" -> '-'
                        "tab" -> '\t'
                        "newline" -> '\n'
                        "colon" -> ':'
                        "amp" -> '&'
                        else -> null
                    }
                    if (replacement != null) {
                        sb.append(replacement)
                        i = pos + 1
                        continue
                    }
                }
            }
            sb.append(ch)
            i++
        }
        return sb.toString()
    }

    private val RAW_OR_RCDATA_ELEMENTS = setOf(
        "script", "style", "title", "textarea", "xmp", "iframe", "noembed", "noframes", "plaintext"
    )
    private val SVG_HTML_INTEGRATION_POINTS = setOf("foreignobject", "desc", "title")
    private val FOREIGN_BREAKOUT_TAGS = setOf(
        "b", "big", "blockquote", "body", "br", "center", "code", "dd", "div", "dl", "dt", "em",
        "embed", "h1", "h2", "h3", "h4", "h5", "h6", "head", "hr", "i", "img", "li", "listing",
        "menu", "meta", "nobr", "ol", "p", "pre", "ruby", "s", "small", "span", "strong", "strike",
        "sub", "sup", "table", "tt", "u", "ul", "var"
    )
    private val CONFLICTING_HTTP_EQUIV_VALUES = setOf(
        "content-security-policy",
        "content-security-policy-report-only",
        "refresh",
        "set-cookie"
    )
    private val VIEWPORT_META_REGEX = Regex(
        """<meta\b[^>]*\bname\s*=\s*["']?viewport["']?""",
        RegexOption.IGNORE_CASE
    )
    private val SCRIPT_TAG_REGEX = Regex("""<script\b""", RegexOption.IGNORE_CASE)
    private val INLINE_HANDLER_REGEX = Regex(
        """\bon(?:click|load|change|input|submit|keydown|keyup|mouseover|pointerdown)\s*=""",
        RegexOption.IGNORE_CASE
    )
}
