/*
 * Copyright (C) 2026 Hleb Kukleuski <hlebkukleuskiprojectssupport@gmail.com>
 *
 * Dual-licensed under GPL-3.0-or-later and Commercial License.
 * See LICENSING.md and LICENSE in the repository root for details.
 */

package me.hlebkukleuski.fullfilestudio.core.document

import android.graphics.Bitmap
import android.util.Base64
import java.io.ByteArrayOutputStream
import java.net.URI
import java.nio.charset.Charset
import java.nio.charset.StandardCharsets
import java.util.Locale

object MhtmlParser {

    data class MhtmlResult(
        val htmlContent: String,
        val plainText: String,
        val embeddedImages: List<Bitmap>
    )

    private class ExpansionBudget(var remainingChars: Int) {
        fun tryConsume(extraChars: Int): Boolean {
            if (extraChars <= 0) return true
            if (extraChars > remainingChars) return false
            remainingChars -= extraChars
            return true
        }
    }

    private fun copyResourceIndex(src: ResourceIndex): ResourceIndex = src.copy()

    private data class DeferredPart(
        val content: String,
        val location: String?,
        val contentId: String?
    )

    private class ResourceIndex {
        private val exactMap = LinkedHashMap<String, String>()
        private val querylessMap = LinkedHashMap<String, String>()
        private val absPathMap = LinkedHashMap<String, String>()
        private val basenameMap = LinkedHashMap<String, String?>() // null marks ambiguous collision

        fun copy(): ResourceIndex = ResourceIndex().also { dst ->
            dst.exactMap.putAll(exactMap)
            dst.querylessMap.putAll(querylessMap)
            dst.absPathMap.putAll(absPathMap)
            dst.basenameMap.putAll(basenameMap)
        }

        fun register(location: String?, contentId: String?, dataUri: String, overwrite: Boolean = false) {
            location?.trim()?.takeIf { it.isNotEmpty() }?.let { loc ->
                val previousDataUri = if (overwrite) exactMap[loc] else null
                exactMap[loc] = dataUri
                val noFrag = loc.substringBefore('#')
                if (noFrag.isNotEmpty()) {
                    if (overwrite) exactMap[noFrag] = dataUri else exactMap.putIfAbsent(noFrag, dataUri)
                }
                val noQuery = noFrag.substringBefore('?')
                if (noQuery.isNotEmpty()) {
                    if (overwrite) querylessMap[noQuery] = dataUri else querylessMap.putIfAbsent(noQuery, dataUri)
                }

                val schemeIdx = noFrag.indexOf("://")
                if (schemeIdx > 0) {
                    val pathStart = noFrag.indexOf('/', schemeIdx + 3)
                    if (pathStart > 0) {
                        val absPath = noFrag.substring(pathStart)
                        if (absPath.length > 1) {
                            if (overwrite) absPathMap[absPath] = dataUri else absPathMap.putIfAbsent(absPath, dataUri)
                        }
                        val absPathNoQuery = absPath.substringBefore('?')
                        if (absPathNoQuery.length > 1) {
                            if (overwrite) absPathMap[absPathNoQuery] = dataUri else absPathMap.putIfAbsent(absPathNoQuery, dataUri)
                        }
                    }
                }

                val lastSeg = noQuery.substringAfterLast('/')
                if (lastSeg.length >= 3 && '.' in lastSeg) {
                    if (!basenameMap.containsKey(lastSeg)) {
                        basenameMap[lastSeg] = dataUri
                    } else if (overwrite && previousDataUri != null && basenameMap[lastSeg] == previousDataUri) {
                        // In-place pass-2 update of the exact same resource: keep unique mapping fresh
                        basenameMap[lastSeg] = dataUri
                    } else if (basenameMap[lastSeg] != dataUri) {
                        // Ambiguous basename across distinct resources: never guess blindly
                        basenameMap[lastSeg] = null
                    }
                }
            }
            contentId?.trim()?.takeIf { it.isNotEmpty() }?.let { cid ->
                exactMap["cid:$cid"] = dataUri
                if (overwrite) exactMap[cid] = dataUri else exactMap.putIfAbsent(cid, dataUri)
            }
        }

        fun isEmpty(): Boolean = exactMap.isEmpty()

        fun resolve(rawRef: String, baseLocation: String?): String? {
            val trimmed = rawRef.trim()
            if (trimmed.isEmpty()) return null
            val lower = trimmed.lowercase(Locale.ROOT)
            if (lower.startsWith("data:") ||
                lower.startsWith("blob:") ||
                lower.startsWith("about:") ||
                lower.startsWith("javascript:") ||
                lower.startsWith("mailto:") ||
                lower.startsWith("tel:") ||
                trimmed.startsWith("#")
            ) {
                return null
            }

            // Unescape &amp; commonly present in HTML attribute URLs when MIME headers have raw '&'
            val ref = if ('&' in trimmed) trimmed.replace("&amp;", "&") else trimmed
            val refNoFrag = ref.substringBefore('#')

            exactMap[ref]?.let { return it }
            exactMap[refNoFrag]?.let { return it }

            // Resolve relative URL against part's Content-Location
            val resolved = resolveRelativeUrl(baseLocation, refNoFrag)
            if (resolved != null) {
                exactMap[resolved]?.let { return it }
                val resolvedNoQuery = resolved.substringBefore('?')
                querylessMap[resolvedNoQuery]?.let { return it }
            }

            // Root-relative path match (e.g. "/assets/app.css")
            if (refNoFrag.startsWith("/")) {
                absPathMap[refNoFrag]?.let { return it }
                absPathMap[refNoFrag.substringBefore('?')]?.let { return it }
            }

            // Query-stripped exact match
            val refNoQuery = refNoFrag.substringBefore('?')
            querylessMap[refNoQuery]?.let { return it }

            // Unique-basename fallback (only for relative/same-host refs and ONLY when unambiguous)
            if (!refNoQuery.contains("://") && !refNoQuery.startsWith("//")) {
                val seg = refNoQuery.substringAfterLast('/')
                if (seg.length >= 3 && '.' in seg) {
                    basenameMap[seg]?.let { return it }
                }
            }
            return null
        }

        private fun resolveRelativeUrl(baseLocation: String?, ref: String): String? {
            if (baseLocation.isNullOrBlank()) return null
            if (ref.contains("://") || ref.startsWith("cid:", ignoreCase = true)) return ref
            if (ref.startsWith("//")) {
                val scheme = baseLocation.substringBefore("://", missingDelimiterValue = "")
                return if (scheme.isNotEmpty()) "$scheme:$ref" else "https:$ref"
            }
            return try {
                URI(baseLocation.trim()).resolve(ref).toString()
            } catch (_: Throwable) {
                val baseNoQuery = baseLocation.trim().substringBefore('#').substringBefore('?')
                val slash = baseNoQuery.lastIndexOf('/')
                if (slash > 0) {
                    val cleanRef = ref.removePrefix("./")
                    baseNoQuery.substring(0, slash + 1) + cleanRef
                } else {
                    null
                }
            }
        }
    }

    fun parse(stream: ByteArray): MhtmlResult {
        // Use ISO-8859-1 (1-to-1 byte preservation) for MIME envelope parsing so non-UTF-8 text
        // charsets (windows-1251, ISO-8859-1, Shift_JIS) and binary/8bit parts are NEVER corrupted.
        val rawLatin1 = String(stream, StandardCharsets.ISO_8859_1)
        // Scan top-level MIME headers only (up to first blank line or 8 KB) for boundary declaration
        val headerLimit = findTopLevelHeaderEnd(rawLatin1)
        val headerSlice = rawLatin1.substring(0, headerLimit)
        val boundaryMatch = BOUNDARY_HEADER_REGEX.find(headerSlice)
        var boundary: String? = boundaryMatch?.let { m ->
            m.groups[1]?.value?.trimEnd(' ', '\t')
                ?: m.groups[2]?.value?.trimEnd(' ', '\t')
                ?: m.groups[3]?.value?.trim()
        }

        if (boundary.isNullOrEmpty()) {
            val probeSlice = rawLatin1.substring(0, minOf(rawLatin1.length, 65_536))
            boundary = BOUNDARY_FALLBACK_REGEX.find(probeSlice)?.groupValues?.get(1)?.trim()
        }

        if (boundary.isNullOrEmpty()) {
            val utf8Content = String(stream, StandardCharsets.UTF_8)
            val plain = LegacyDocSession.extractPrintableRunsFromBinary(stream)
            return MhtmlResult(
                htmlContent = utf8Content,
                plainText = plain,
                embeddedImages = emptyList()
            )
        }

        val parts = splitByLineStartBoundary(rawLatin1, boundary)
        var primaryHtml: String? = null
        var primaryLocation: String? = null
        var fallbackHtml: String? = null
        val resourceIndex = ResourceIndex()
        val cssParts = ArrayList<DeferredPart>()
        val secondaryHtmlParts = ArrayList<DeferredPart>()
        val imagesList = mutableListOf<Bitmap>()

        // Skip parts[0] (MIME preamble before first --boundary) and stop at closing --boundary--
        for (partIdx in 1 until parts.size) {
            val rawPart = parts[partIdx]
            if (rawPart.startsWith("--")) break

            // Strip optional linear whitespace + single EOL terminating the boundary delimiter line
            var startPos = 0
            while (startPos < rawPart.length && (rawPart[startPos] == ' ' || rawPart[startPos] == '\t')) {
                startPos++
            }
            if (startPos + 1 < rawPart.length && rawPart[startPos] == '\r' && rawPart[startPos + 1] == '\n') {
                startPos += 2
            } else if (startPos < rawPart.length && rawPart[startPos] == '\n') {
                startPos += 1
            } else if (startPos < rawPart.length && rawPart[startPos] == '\r') {
                startPos += 1
            }
            if (startPos >= rawPart.length) continue

            // Per RFC 2046 §5.1.1, strip ONLY the single CRLF/LF belonging to the next boundary line
            // so binary parts that legitimately end with 0x0D/0x0A keep every payload byte intact.
            var endPos = rawPart.length
            if (endPos - startPos >= 2 && rawPart[endPos - 2] == '\r' && rawPart[endPos - 1] == '\n') {
                endPos -= 2
            } else if (endPos - startPos >= 1 && (rawPart[endPos - 1] == '\n' || rawPart[endPos - 1] == '\r')) {
                endPos -= 1
            }
            if (endPos <= startPos) continue

            val partSlice = rawPart.substring(startPos, endPos)
            val crlfEnd = partSlice.indexOf("\r\n\r\n")
            val lfEnd = partSlice.indexOf("\n\n")
            val headerEnd: Int
            val bodyStartOffset: Int
            when {
                crlfEnd >= 0 && (lfEnd < 0 || crlfEnd < lfEnd) -> {
                    headerEnd = crlfEnd
                    bodyStartOffset = crlfEnd + 4
                }
                lfEnd >= 0 -> {
                    headerEnd = lfEnd
                    bodyStartOffset = lfEnd + 2
                }
                else -> continue
            }

            val rawHeaderText = partSlice.substring(0, headerEnd)
            val rawBodyText = partSlice.substring(bodyStartOffset)
            val unfoldedHeaders = HEADER_UNFOLD_REGEX.replace(rawHeaderText, " ")

            var contentType = ""
            var encoding = ""
            var location: String? = null
            var contentId: String? = null
            var charsetName: String? = null

            for (hLine in unfoldedHeaders.split(LINE_SPLIT_REGEX)) {
                val colon = hLine.indexOf(':')
                if (colon < 0) continue
                val name = hLine.substring(0, colon).trim().lowercase(Locale.ROOT)
                val valStr = hLine.substring(colon + 1).trim()

                when (name) {
                    "content-type" -> {
                        contentType = valStr.substringBefore(';').trim().lowercase(Locale.ROOT)
                        val csMatch = CHARSET_PARAM_REGEX.find(valStr)
                        if (csMatch != null) charsetName = csMatch.groupValues[1].trim()
                    }
                    "content-transfer-encoding" -> encoding = valStr.lowercase(Locale.ROOT)
                    "content-location" -> location = valStr
                    "content-id" -> contentId = valStr.trim('<', '>', ' ')
                }
            }

            val decodedBytes: ByteArray = when (encoding) {
                "base64" -> {
                    try {
                        val cleanB64 = WHITESPACE_REGEX.replace(rawBodyText, "")
                        Base64.decode(cleanB64, Base64.DEFAULT)
                    } catch (_: Throwable) {
                        rawBodyText.toByteArray(StandardCharsets.ISO_8859_1)
                    }
                }
                "quoted-printable" -> decodeQuotedPrintable(rawBodyText)
                else -> rawBodyText.toByteArray(StandardCharsets.ISO_8859_1)
            }

            val isHtmlPart = contentType.contains("text/html") || contentType.contains("application/xhtml")
            val sniffedHtml = contentType.isEmpty() && primaryHtml == null &&
                String(decodedBytes, 0, minOf(decodedBytes.size, 512), StandardCharsets.ISO_8859_1).let {
                    it.contains("<html", true) || it.contains("<!DOCTYPE", true)
                }

            if (isHtmlPart || sniffedHtml) {
                val resolvedCharset = resolveTextCharset(charsetName, decodedBytes, isHtml = true)
                val decodedStr = String(decodedBytes, resolvedCharset)
                if (primaryHtml == null) {
                    primaryHtml = decodedStr
                    primaryLocation = location
                } else {
                    if (fallbackHtml == null) fallbackHtml = decodedStr
                    // Defer encoding secondary HTML parts (iframes) until ALL resources & CSS are indexed
                    secondaryHtmlParts.add(DeferredPart(decodedStr, location, contentId))
                }
            } else if (contentType.startsWith("image/")) {
                val mime = sanitizeMimeType(contentType, "image/png")
                val b64Data = Base64.encodeToString(decodedBytes, Base64.NO_WRAP)
                resourceIndex.register(location, contentId, "data:$mime;base64,$b64Data")

                if (imagesList.size < 32) {
                    EmbeddedImageScanner.decodeMetafileOrSvgBitmap(decodedBytes, 0, decodedBytes.size)?.let { bmp ->
                        imagesList.add(bmp)
                    }
                }
            } else if (contentType.contains("text/css")) {
                val resolvedCharset = resolveTextCharset(charsetName, decodedBytes, isHtml = false)
                val cssStr = String(decodedBytes, resolvedCharset)
                cssParts.add(DeferredPart(cssStr, location, contentId))
            } else if (contentType.contains("javascript") ||
                contentType.contains("ecmascript") ||
                contentType.startsWith("font/") ||
                contentType.contains("font-") ||
                contentType == "application/vnd.ms-fontobject" ||
                contentType == "application/json" ||
                contentType == "application/wasm" ||
                contentType.startsWith("audio/") ||
                contentType.startsWith("video/")
            ) {
                val mime = sanitizeMimeType(contentType, "application/octet-stream")
                val b64Data = Base64.encodeToString(decodedBytes, Base64.NO_WRAP)
                resourceIndex.register(location, contentId, "data:$mime;base64,$b64Data")
            }
        }

        // Cumulative expansion budget prevents "Billion Laughs" OOM DoS from repeated/chained refs.
        val budget = ExpansionBudget(MAX_TOTAL_INLINED_CHARS)

        // Stage 2: Rewrite CSS parts against Stage-1 (non-CSS) resources first, then register
        // pass-1 results after the loop; run pass-2 @import expansion against a frozen snapshot of
        // pass-1 so chained CSS parts cannot amplify exponentially (O(N) instead of O(k^N)).
        val firstPassCss = ArrayList<Pair<DeferredPart, String>>(cssParts.size)
        val pass1CssEncoded = ArrayList<Pair<DeferredPart, String>>(cssParts.size)
        for (css in cssParts) {
            val rewritten = rewriteCssUrls(css.content, resourceIndex, baseLocation = css.location ?: primaryLocation, budget = budget)
            firstPassCss.add(css to rewritten)
            val utf8 = rewritten.toByteArray(StandardCharsets.UTF_8)
            val estB64 = ((utf8.size + 2) / 3) * 4 + 36
            if (estB64 <= MAX_SINGLE_INLINED_PART_CHARS && budget.tryConsume(estB64)) {
                val b64Data = Base64.encodeToString(utf8, Base64.NO_WRAP)
                pass1CssEncoded.add(css to "data:text/css;charset=utf-8;base64,$b64Data")
            }
        }
        for ((css, dataUri) in pass1CssEncoded) {
            resourceIndex.register(css.location, css.contentId, dataUri)
        }
        if (cssParts.size > 1) {
            val pass1Snapshot = copyResourceIndex(resourceIndex)
            val pass2CssEncoded = ArrayList<Pair<DeferredPart, String>>()
            for ((css, pass1) in firstPassCss) {
                if (pass1.contains("@import", ignoreCase = true)) {
                    val pass2 = rewriteCssUrls(pass1, pass1Snapshot, baseLocation = css.location ?: primaryLocation, budget = budget)
                    if (pass2 != pass1) {
                        val utf8 = pass2.toByteArray(StandardCharsets.UTF_8)
                        val estB64 = ((utf8.size + 2) / 3) * 4 + 36
                        if (estB64 <= MAX_SINGLE_INLINED_PART_CHARS && budget.tryConsume(estB64)) {
                            val b64Data = Base64.encodeToString(utf8, Base64.NO_WRAP)
                            pass2CssEncoded.add(css to "data:text/css;charset=utf-8;base64,$b64Data")
                        }
                    }
                }
            }
            for ((css, dataUri) in pass2CssEncoded) {
                resourceIndex.register(css.location, css.contentId, dataUri, overwrite = true)
            }
        }

        // Stage 3: Rewrite secondary HTML parts (embedded iframes) against the pre-Stage-3 index
        // so iframes receive images/fonts/CSS without cascading exponentially into each other.
        val encodedSubHtml = ArrayList<Pair<DeferredPart, String>>(secondaryHtmlParts.size)
        for (subHtml in secondaryHtmlParts) {
            val rewrittenSub = rewriteHtmlResources(
                html = subHtml.content,
                index = resourceIndex,
                baseLocation = subHtml.location ?: primaryLocation,
                budget = budget
            )
            val utf8 = rewrittenSub.toByteArray(StandardCharsets.UTF_8)
            val estB64 = ((utf8.size + 2) / 3) * 4 + 36
            if (estB64 <= MAX_SINGLE_INLINED_PART_CHARS && budget.tryConsume(estB64)) {
                val b64Data = Base64.encodeToString(utf8, Base64.NO_WRAP)
                encodedSubHtml.add(subHtml to "data:text/html;charset=utf-8;base64,$b64Data")
            }
        }
        for ((subHtml, dataUri) in encodedSubHtml) {
            resourceIndex.register(subHtml.location, subHtml.contentId, dataUri)
        }

        // Stage 4: Rewrite primary HTML (only inside URL attributes, <style>, and inline style="...")
        val rawHtml = primaryHtml ?: fallbackHtml ?: String(stream, StandardCharsets.UTF_8)
        val finalHtml = rewriteHtmlResources(rawHtml, resourceIndex, baseLocation = primaryLocation, budget = budget)

        // Extract plainText from pre-inlining rawHtml (identical visible prose without scanning
        // up to 32 MB of base64 data URIs).
        val plainText = stripMobiHtmlToRichText(rawHtml, imagesList.size)
        return MhtmlResult(
            htmlContent = finalHtml,
            plainText = plainText,
            embeddedImages = imagesList
        )
    }

    private fun resolveTextCharset(headerCharset: String?, bytes: ByteArray, isHtml: Boolean): Charset {
        if (!headerCharset.isNullOrBlank()) {
            try {
                return Charset.forName(headerCharset)
            } catch (_: Throwable) {}
        }
        if (isHtml && bytes.isNotEmpty()) {
            val headAscii = String(bytes, 0, minOf(bytes.size, 2048), StandardCharsets.ISO_8859_1)
            val metaMatch = HTML_META_CHARSET_REGEX.find(headAscii)
            val sniffed = metaMatch?.groupValues?.getOrNull(1)?.trim()
            if (!sniffed.isNullOrEmpty()) {
                try {
                    return Charset.forName(sniffed)
                } catch (_: Throwable) {}
            }
        }
        return StandardCharsets.UTF_8
    }

    /**
     * Rewrites CSS `url(...)` and `@import "..."` references without touching selectors or prose.
     */
    private fun rewriteCssUrls(
        css: String,
        index: ResourceIndex,
        baseLocation: String?,
        budget: ExpansionBudget,
        defaultUrlQuote: Char = '"'
    ): String {
        if (css.isEmpty() || index.isEmpty()) return css
        var out = CSS_URL_REGEX.replace(css) { match ->
            val dq = match.groupValues[1]
            val sq = match.groupValues[2]
            val uq = match.groupValues[3]
            val (quote, rawUrl) = when {
                match.groups[1] != null -> "\"" to dq.trim()
                match.groups[2] != null -> "'" to sq.trim()
                else -> "" to uq.trim()
            }
            val replacement = index.resolve(rawUrl, baseLocation)
            if (replacement != null && replacement.length <= MAX_SINGLE_INLINED_PART_CHARS &&
                budget.tryConsume(replacement.length - rawUrl.length)
            ) {
                val q = if (quote.isNotEmpty()) quote else defaultUrlQuote.toString()
                "url($q$replacement$q)"
            } else {
                match.value
            }
        }
        if (out.contains("@import", ignoreCase = true)) {
            out = CSS_IMPORT_STRING_REGEX.replace(out) { match ->
                val prefix = match.groupValues[1]
                val quote = match.groupValues[2]
                val rawUrl = match.groupValues[3].trim()
                val replacement = index.resolve(rawUrl, baseLocation)
                if (replacement != null && replacement.length <= MAX_SINGLE_INLINED_PART_CHARS &&
                    budget.tryConsume(replacement.length - rawUrl.length)
                ) {
                    "$prefix$quote$replacement$quote"
                } else {
                    match.value
                }
            }
        }
        return out
    }

    /**
     * Context-aware HTML resource rewriter:
     * - Skips `<!-- ... -->` comments and `<script>...</script>` body text untouched.
     * - Rewrites `<style>...</style>` blocks and inline `style="..."` attributes via [rewriteCssUrls].
     * - Rewrites ONLY URL attributes (`src`, `href`, `srcset`, `poster`, `data`, `background`,
     *   `xlink:href`) — plain article prose is NEVER modified.
     * - Strips `integrity="..."` and `crossorigin` from any tag whose resource URL was inlined to
     *   `data:...`, preventing Chromium SRI hash mismatches from blocking rewritten CSS/JS.
     */
    private fun rewriteHtmlResources(
        html: String,
        index: ResourceIndex,
        baseLocation: String?,
        budget: ExpansionBudget
    ): String {
        if (html.isEmpty() || index.isEmpty()) return html
        val sb = StringBuilder(html.length + 1024)
        val len = html.length
        var i = 0
        var foreignDepth = 0

        while (i < len) {
            val lt = html.indexOf('<', i)
            if (lt < 0) {
                sb.append(html, i, len)
                break
            }
            if (lt > i) {
                sb.append(html, i, lt)
            }

            // Preserve HTML5 comments verbatim (including <!-->, <!--->, and --!>)
            if (lt + 4 <= len && html.startsWith("<!--", lt)) {
                val end = findHtmlCommentEnd(html, lt)
                sb.append(html, lt, end)
                i = end
                continue
            }

            // Preserve closing tags, declarations, and processing instructions verbatim
            if (lt + 1 < len && (html[lt + 1] == '!' || html[lt + 1] == '?' || html[lt + 1] == '/')) {
                val gt = html.indexOf('>', lt + 1)
                val end = if (gt >= 0) gt + 1 else len
                if (html[lt + 1] == '/') {
                    var cEnd = lt + 2
                    while (cEnd < end && isTagNameChar(html[cEnd])) cEnd++
                    if (cEnd > lt + 2) {
                        val closingName = html.substring(lt + 2, cEnd).lowercase(Locale.ROOT)
                        if (closingName == "svg" || closingName == "math") {
                            foreignDepth = (foreignDepth - 1).coerceAtLeast(0)
                        }
                    }
                }
                sb.append(html, lt, end)
                i = end
                continue
            }

            // Per HTML5 §13.2.5.6, an opening tag name MUST start with an ASCII alpha character.
            val tagNameStart = lt + 1
            if (tagNameStart >= len || !isAsciiAlpha(html[tagNameStart])) {
                sb.append('<')
                i = lt + 1
                continue
            }
            var tagNameEnd = tagNameStart + 1
            while (tagNameEnd < len && isTagNameChar(html[tagNameEnd])) {
                tagNameEnd++
            }

            val tagClose = findTagCloseHtml5(html, tagNameEnd)
            if (tagClose < 0) {
                sb.append(html, lt, len)
                break
            }

            val tagName = html.substring(tagNameStart, tagNameEnd).lowercase(Locale.ROOT)
            val selfClosing = isSelfClosingSlash(html, tagNameEnd, tagClose)
            val rawTag = html.substring(lt, tagClose + 1)
            sb.append(rewriteOpeningTagAttributes(rawTag, tagName, tagNameEnd - lt, index, baseLocation, budget))
            i = tagClose + 1

            if ((tagName == "svg" || tagName == "math") && !selfClosing) {
                foreignDepth++
                continue
            }

            // In HTML namespace (foreignDepth == 0), RAWTEXT / RCDATA / script elements are NEVER
            // self-closing. Inside foreign content (<svg>/<math>), XML self-closing `/>` applies.
            val entersRawBody = (foreignDepth == 0) || !selfClosing
            if (!entersRawBody) continue

            when {
                tagName == "style" -> {
                    val closeIdx = findClosingTagIndex(html, i, "style")
                    if (closeIdx >= 0) {
                        val cssBody = html.substring(i, closeIdx)
                        sb.append(rewriteCssUrls(cssBody, index, baseLocation, budget))
                        i = closeIdx
                    } else {
                        val cssBody = html.substring(i, len)
                        sb.append(rewriteCssUrls(cssBody, index, baseLocation, budget))
                        break
                    }
                }
                tagName == "script" -> {
                    val closeIdx = findScriptClosingTagIndex(html, i)
                    if (closeIdx >= 0) {
                        sb.append(html, i, closeIdx)
                        i = closeIdx
                    } else {
                        sb.append(html, i, len)
                        break
                    }
                }
                tagName == "plaintext" && foreignDepth == 0 -> {
                    sb.append(html, i, len)
                    break
                }
                tagName in VERBATIM_RAW_OR_RCDATA_TAGS -> {
                    val closeIdx = findClosingTagIndex(html, i, tagName)
                    if (closeIdx >= 0) {
                        sb.append(html, i, closeIdx)
                        i = closeIdx
                    } else {
                        sb.append(html, i, len)
                        break
                    }
                }
            }
        }
        return sb.toString()
    }

    private fun rewriteOpeningTagAttributes(
        rawTag: String,
        tagName: String,
        attrScanStart: Int,
        index: ResourceIndex,
        baseLocation: String?,
        budget: ExpansionBudget
    ): String {
        val len = rawTag.length
        if (attrScanStart >= len - 1) return rawTag

        data class ParsedAttr(
            val start: Int,
            val end: Int,
            val nameLower: String,
            val replacement: String?,
            val rewrittenToDataUri: Boolean
        )

        val attrs = ArrayList<ParsedAttr>()
        var anyUrlInlined = false
        var pos = attrScanStart
        // Per HTML5 §13.2.5.38, a trailing '/' immediately after an unquoted attribute value
        // (e.g. `<iframe src=https://ex.test/dir/>`) is part of the attribute value, not a tag terminator;
        // standalone `/` before `>` is skipped cleanly by the attribute-name scan.
        val limit = len - 1

        while (pos < limit) {
            while (pos < limit && rawTag[pos].isWhitespace()) pos++
            if (pos >= limit) break

            val attrStart = pos
            val nameStart = pos
            while (pos < limit && !rawTag[pos].isWhitespace() && rawTag[pos] != '=' && rawTag[pos] != '/' && rawTag[pos] != '>') {
                pos++
            }
            if (pos == nameStart) {
                pos++
                continue
            }
            val attrNameRaw = rawTag.substring(nameStart, pos)
            val attrNameLower = attrNameRaw.lowercase(Locale.ROOT)

            var scan = pos
            while (scan < limit && rawTag[scan].isWhitespace()) scan++
            if (scan >= limit || rawTag[scan] != '=') {
                // Boolean attribute (e.g. `crossorigin`, `defer`, `async`)
                attrs.add(ParsedAttr(attrStart, pos, attrNameLower, null, false))
                pos = scan
                continue
            }

            // Has `= value`
            scan++ // skip '='
            while (scan < limit && rawTag[scan].isWhitespace()) scan++
            if (scan >= limit) {
                attrs.add(ParsedAttr(attrStart, scan, attrNameLower, null, false))
                pos = scan
                continue
            }

            val quoteChar: Char
            val valStart: Int
            val valEnd: Int
            val attrEnd: Int
            if (rawTag[scan] == '"' || rawTag[scan] == '\'') {
                quoteChar = rawTag[scan]
                valStart = scan + 1
                val closeQ = rawTag.indexOf(quoteChar, valStart)
                if (closeQ in valStart until limit) {
                    valEnd = closeQ
                    attrEnd = closeQ + 1
                } else {
                    valEnd = limit
                    attrEnd = limit
                }
            } else {
                quoteChar = '\u0000'
                valStart = scan
                var endUnq = scan
                while (endUnq < limit && !rawTag[endUnq].isWhitespace()) endUnq++
                valEnd = endUnq
                attrEnd = endUnq
            }
            pos = attrEnd

            val rawValue = rawTag.substring(valStart, valEnd)
            val isRewritableUrlAttr = attrNameLower in ALWAYS_URL_ATTRIBUTES ||
                (attrNameLower == "href" && tagName != "a" && tagName != "area" && tagName != "base")
            when {
                isRewritableUrlAttr -> {
                    val resolved = index.resolve(rawValue, baseLocation)
                    if (resolved != null && resolved.length <= MAX_SINGLE_INLINED_PART_CHARS &&
                        budget.tryConsume(resolved.length - rawValue.length)
                    ) {
                        anyUrlInlined = true
                        val q = if (quoteChar != '\u0000') quoteChar else '"'
                        attrs.add(ParsedAttr(attrStart, attrEnd, attrNameLower, "$attrNameRaw=$q$resolved$q", true))
                    } else {
                        attrs.add(ParsedAttr(attrStart, attrEnd, attrNameLower, null, false))
                    }
                }
                attrNameLower == "srcset" -> {
                    val rewrittenSrcset = rewriteSrcset(rawValue, index, baseLocation, budget)
                    if (rewrittenSrcset != rawValue) {
                        anyUrlInlined = true
                        val q = if (quoteChar != '\u0000') quoteChar else '"'
                        attrs.add(ParsedAttr(attrStart, attrEnd, attrNameLower, "$attrNameRaw=$q$rewrittenSrcset$q", true))
                    } else {
                        attrs.add(ParsedAttr(attrStart, attrEnd, attrNameLower, null, false))
                    }
                }
                attrNameLower == "style" -> {
                    val q = if (quoteChar != '\u0000') quoteChar else '"'
                    val innerDefaultQuote = if (q == '"') '\'' else '"'
                    val unescapedStyle = unescapeBasicHtmlAttrEntities(rawValue)
                    val rewrittenStyle = rewriteCssUrls(
                        unescapedStyle,
                        index,
                        baseLocation,
                        budget,
                        defaultUrlQuote = innerDefaultQuote
                    )
                    if (rewrittenStyle != unescapedStyle) {
                        val safeStyle = if (q == '"') {
                            rewrittenStyle.replace("&", "&amp;").replace("\"", "&quot;")
                        } else {
                            rewrittenStyle.replace("&", "&amp;").replace("'", "&#39;")
                        }
                        attrs.add(ParsedAttr(attrStart, attrEnd, attrNameLower, "$attrNameRaw=$q$safeStyle$q", false))
                    } else {
                        attrs.add(ParsedAttr(attrStart, attrEnd, attrNameLower, null, false))
                    }
                }
                else -> {
                    attrs.add(ParsedAttr(attrStart, attrEnd, attrNameLower, null, false))
                }
            }
        }

        val hasAnyChange = attrs.any { it.replacement != null } ||
            (anyUrlInlined && attrs.any { it.nameLower == "integrity" || it.nameLower == "crossorigin" })
        if (!hasAnyChange) return rawTag

        val out = StringBuilder(rawTag.length + 128)
        var cursor = 0
        for (attr in attrs) {
            val dropSri = anyUrlInlined && (attr.nameLower == "integrity" || attr.nameLower == "crossorigin")
            if (dropSri) {
                // Trim preceding single space if present to keep output tidy
                val copyEnd = if (attr.start > cursor && rawTag[attr.start - 1] == ' ') attr.start - 1 else attr.start
                out.append(rawTag, cursor, copyEnd)
                cursor = attr.end
            } else if (attr.replacement != null) {
                out.append(rawTag, cursor, attr.start)
                out.append(attr.replacement)
                cursor = attr.end
            }
        }
        out.append(rawTag, cursor, len)
        return out.toString()
    }

    private fun rewriteSrcset(
        srcset: String,
        index: ResourceIndex,
        baseLocation: String?,
        budget: ExpansionBudget
    ): String {
        if (srcset.isBlank()) return srcset
        val candidates = splitSrcsetCandidates(srcset)
        var changed = false
        val rewritten = candidates.map { candidate ->
            val trimmed = candidate.trim()
            if (trimmed.isEmpty()) {
                candidate
            } else {
                val wsIdx = trimmed.indexOfFirst { it.isWhitespace() }
                val urlPart = if (wsIdx >= 0) trimmed.substring(0, wsIdx) else trimmed
                val descPart = if (wsIdx >= 0) trimmed.substring(wsIdx) else ""
                val resolved = index.resolve(urlPart, baseLocation)
                if (resolved != null && resolved.length <= MAX_SINGLE_INLINED_PART_CHARS &&
                    budget.tryConsume(resolved.length - urlPart.length)
                ) {
                    changed = true
                    resolved + descPart
                } else {
                    trimmed
                }
            }
        }
        return if (changed) rewritten.joinToString(", ") else srcset
    }

    private fun splitSrcsetCandidates(srcset: String): List<String> {
        val out = ArrayList<String>()
        var i = 0
        val len = srcset.length
        while (i < len) {
            while (i < len && (srcset[i].isWhitespace() || srcset[i] == ',')) i++
            if (i >= len) break
            val start = i
            // Read URL (cannot contain whitespace; if it starts with data:, consume until whitespace)
            while (i < len && !srcset[i].isWhitespace()) {
                if (srcset[i] == ',' && !srcset.regionMatches(start, "data:", 0, 5, ignoreCase = true)) {
                    // Comma separates candidates when followed by whitespace or end
                    if (i + 1 >= len || srcset[i + 1].isWhitespace()) break
                }
                i++
            }
            // Read optional descriptor until comma
            while (i < len && srcset[i] != ',') i++
            out.add(srcset.substring(start, i))
            if (i < len && srcset[i] == ',') i++
        }
        return out
    }

    private fun unescapeBasicHtmlAttrEntities(value: String): String {
        if ('&' !in value) return value
        return BASIC_ATTR_ENTITY_REGEX.replace(value) { m ->
            when (m.groupValues[1].lowercase(Locale.ROOT)) {
                "quot", "#34", "#x22" -> "\""
                "apos", "#39", "#x27" -> "'"
                "amp" -> "&"
                else -> {
                    val body = m.groupValues[1].lowercase(Locale.ROOT)
                    when {
                        body.startsWith("#x") && body.substring(2).trimStart('0') == "22" -> "\""
                        body.startsWith("#x") && body.substring(2).trimStart('0') == "27" -> "'"
                        body.startsWith("#") && body.substring(1).trimStart('0') == "34" -> "\""
                        body.startsWith("#") && body.substring(1).trimStart('0') == "39" -> "'"
                        else -> m.value
                    }
                }
            }
        }
    }

    /**
     * WHATWG HTML5 §13.2.5.32–38 attribute-aware tag close finder: quotes only begin a quoted
     * attribute value immediately after `=` (plus optional ASCII whitespace). Stray quotes inside
     * unquoted attribute values (e.g. `<div x=1'>`) do NOT swallow the closing `>`.
     */
    private fun findTagCloseHtml5(src: String, startIdx: Int): Int {
        // 0 = BEFORE_ATTR_NAME, 1 = ATTR_NAME, 2 = AFTER_ATTR_NAME, 3 = BEFORE_ATTR_VALUE,
        // 4 = DOUBLE_QUOTED, 5 = SINGLE_QUOTED, 6 = UNQUOTED
        var state = 0
        var idx = startIdx
        val len = src.length
        while (idx < len) {
            val ch = src[idx]
            when (state) {
                0 -> when {
                    ch == '>' -> return idx
                    ch.isWhitespace() || ch == '/' -> Unit
                    else -> state = 1
                }
                1 -> when {
                    ch == '>' -> return idx
                    ch == '=' -> state = 3
                    ch.isWhitespace() -> state = 2
                    ch == '/' -> state = 0
                    else -> Unit
                }
                2 -> when {
                    ch == '>' -> return idx
                    ch == '=' -> state = 3
                    ch.isWhitespace() -> Unit
                    ch == '/' -> state = 0
                    else -> state = 1
                }
                3 -> when {
                    ch == '>' -> return idx
                    ch.isWhitespace() -> Unit
                    ch == '"' -> state = 4
                    ch == '\'' -> state = 5
                    else -> state = 6
                }
                4 -> if (ch == '"') state = 0
                5 -> if (ch == '\'') state = 0
                6 -> when {
                    ch == '>' -> return idx
                    ch.isWhitespace() -> state = 0
                    else -> Unit
                }
            }
            idx++
        }
        return -1
    }

    private fun isSelfClosingSlash(src: String, attrStart: Int, tagClose: Int): Boolean {
        var idx = tagClose - 1
        while (idx >= attrStart && src[idx].isWhitespace()) idx--
        return idx >= attrStart && src[idx] == '/'
    }

    private fun findClosingTagIndex(html: String, startIdx: Int, tagName: String): Int {
        val needle = "</$tagName"
        var pos = startIdx
        while (pos < html.length) {
            val found = html.indexOf(needle, pos, ignoreCase = true)
            if (found < 0) return -1
            val after = found + needle.length
            if (after < html.length && (html[after] == '>' || html[after] == '/' || html[after].isWhitespace())) {
                return found
            }
            pos = after
        }
        return -1
    }

    /**
     * WHATWG HTML5 §13.2.5.17–29 script data tokenizer (DATA / ESCAPED / DOUBLE_ESCAPED) so
     * `<!-- <script> </script> -->` inside a script block does not terminate the script early.
     */
    private fun findScriptClosingTagIndex(html: String, startIdx: Int): Int {
        val len = html.length
        var state = 0 // 0 = DATA, 1 = ESCAPED, 2 = DOUBLE_ESCAPED
        var pos = startIdx
        while (pos < len) {
            val ch = html[pos]
            if (state == 0) {
                if (ch == '<') {
                    if (pos + 4 <= len && html.regionMatches(pos, "<!--", 0, 4)) {
                        state = 1
                        pos += 4
                        continue
                    }
                    if (isScriptTagAt(html, pos, closing = true)) {
                        return pos
                    }
                }
                pos++
            } else if (state == 1) {
                if (ch == '-' && pos + 3 <= len && html[pos + 1] == '-' && html[pos + 2] == '>') {
                    state = 0
                    pos += 3
                    continue
                }
                if (ch == '<') {
                    if (isScriptTagAt(html, pos, closing = true)) {
                        return pos
                    }
                    if (isScriptTagAt(html, pos, closing = false)) {
                        state = 2
                        pos += 7
                        continue
                    }
                }
                pos++
            } else {
                if (ch == '-' && pos + 3 <= len && html[pos + 1] == '-' && html[pos + 2] == '>') {
                    state = 0
                    pos += 3
                    continue
                }
                if (ch == '<' && isScriptTagAt(html, pos, closing = true)) {
                    state = 1
                    pos += 8
                    continue
                }
                pos++
            }
        }
        return -1
    }

    private fun isScriptTagAt(html: String, pos: Int, closing: Boolean): Boolean {
        val needle = if (closing) "</script" else "<script"
        val after = pos + needle.length
        if (after >= html.length) return false
        if (!html.regionMatches(pos, needle, 0, needle.length, ignoreCase = true)) return false
        val next = html[after]
        return next == '>' || next == '/' || next.isWhitespace()
    }

    private fun isAsciiAlpha(ch: Char): Boolean = ch in 'a'..'z' || ch in 'A'..'Z'

    private fun isTagNameChar(ch: Char): Boolean =
        ch in 'a'..'z' || ch in 'A'..'Z' || ch in '0'..'9' || ch == '-' || ch == ':'

    private fun decodeQuotedPrintable(input: String): ByteArray {
        val bos = ByteArrayOutputStream(input.length)
        var i = 0
        val bytes = input.toByteArray(StandardCharsets.ISO_8859_1)
        val len = bytes.size
        while (i < len) {
            val c = bytes[i].toInt() and 0xFF
            if (c == '='.code) {
                // RFC 2045 §6.7: soft line breaks allow trailing horizontal whitespace (`=[ \t]*\r?\n`)
                var ws = i + 1
                while (ws < len && (bytes[ws] == ' '.code.toByte() || bytes[ws] == '\t'.code.toByte())) {
                    ws++
                }
                if (ws < len && bytes[ws] == '\n'.code.toByte()) {
                    i = ws + 1
                    continue
                }
                if (ws + 1 < len && bytes[ws] == '\r'.code.toByte() && bytes[ws + 1] == '\n'.code.toByte()) {
                    i = ws + 2
                    continue
                }
                if (ws == i + 1 && i + 2 < len) {
                    val h1 = (bytes[i + 1].toInt() and 0xFF).toChar()
                    val h2 = (bytes[i + 2].toInt() and 0xFF).toChar()
                    val bVal = hexNibble(h1)?.let { hi -> hexNibble(h2)?.let { lo -> (hi shl 4) or lo } }
                    if (bVal != null) {
                        bos.write(bVal)
                        i += 3
                        continue
                    }
                }
            }
            bos.write(c)
            i++
        }
        return bos.toByteArray()
    }

    private fun hexNibble(ch: Char): Int? = when (ch) {
        in '0'..'9' -> ch - '0'
        in 'a'..'f' -> ch - 'a' + 10
        in 'A'..'F' -> ch - 'A' + 10
        else -> null
    }

    private fun findTopLevelHeaderEnd(raw: String): Int {
        val maxScan = minOf(raw.length, 32_768)
        var i = 0
        while (i < maxScan) {
            if (raw[i] == '\r' && i + 3 < maxScan && raw[i + 1] == '\n' && raw[i + 2] == '\r' && raw[i + 3] == '\n') {
                return i
            }
            if (raw[i] == '\n' && i + 1 < maxScan && raw[i + 1] == '\n') {
                return i
            }
            i++
        }
        return minOf(raw.length, 8_192)
    }

    private fun splitByLineStartBoundary(raw: String, boundary: String): List<String> {
        val marker = "--$boundary"
        val out = ArrayList<String>()
        val len = raw.length
        val mLen = marker.length
        var sliceStart = 0
        var i = 0
        while (i <= len - mLen) {
            val atLineStart = (i == 0) || raw[i - 1] == '\n'
            if (atLineStart && raw.regionMatches(i, marker, 0, mLen)) {
                // RFC 2046 §5.1.1: boundary delimiter line must end with optional `--`,
                // optional linear whitespace `[ \t]*`, and CRLF/LF/EOF. Reject prefix
                // collisions such as `--B1_inner` or `--B1--extra`.
                var after = i + mLen
                if (after + 1 < len && raw[after] == '-' && raw[after + 1] == '-') {
                    after += 2
                }
                while (after < len && (raw[after] == ' ' || raw[after] == '\t')) {
                    after++
                }
                if (after == len || raw[after] == '\r' || raw[after] == '\n') {
                    out.add(raw.substring(sliceStart, i))
                    sliceStart = i + mLen
                    i = after
                    continue
                }
            }
            val nextNl = raw.indexOf('\n', i)
            if (nextNl < 0) break
            i = nextNl + 1
        }
        out.add(raw.substring(sliceStart, len))
        return out
    }

    private fun findHtmlCommentEnd(src: String, lt: Int): Int {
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

    private fun sanitizeMimeType(raw: String, fallback: String): String {
        val candidate = raw.trim().lowercase(Locale.ROOT)
        return if (candidate.length <= 127 && VALID_MIME_REGEX.matches(candidate)) candidate else fallback
    }

    private const val MAX_TOTAL_INLINED_CHARS = 32 * 1024 * 1024
    private const val MAX_SINGLE_INLINED_PART_CHARS = 16 * 1024 * 1024
    private val VALID_MIME_REGEX = Regex("""^[a-z0-9!#${'$'}&^_.+-]+/[a-z0-9!#${'$'}&^_.+-]+${'$'}""")
    private val ALWAYS_URL_ATTRIBUTES = setOf("src", "poster", "data", "background", "xlink:href")
    private val VERBATIM_RAW_OR_RCDATA_TAGS = setOf("textarea", "title", "xmp", "iframe", "noembed", "noframes")
    private val BASIC_ATTR_ENTITY_REGEX = Regex(
        """&(#x0*22|#0*34|quot|#x0*27|#0*39|apos|amp);""",
        RegexOption.IGNORE_CASE
    )
    private val BOUNDARY_HEADER_REGEX = Regex(
        """boundary\s*=\s*(?:"([^"\r\n]+)"|'([^'\r\n]+)'|([^\s;\r\n]+))""",
        RegexOption.IGNORE_CASE
    )
    private val BOUNDARY_FALLBACK_REGEX = Regex("""^--([A-Za-z0-9_=\-\.\+]+)""", RegexOption.MULTILINE)
    private val HEADER_UNFOLD_REGEX = Regex("""\r?\n[ \t]+""")
    private val LINE_SPLIT_REGEX = Regex("""\r?\n""")
    private val CHARSET_PARAM_REGEX = Regex("""charset\s*=\s*["']?([^"';\r\n]+)["']?""", RegexOption.IGNORE_CASE)
    private val WHITESPACE_REGEX = Regex("""\s+""")
    private val HTML_META_CHARSET_REGEX = Regex(
        """<meta\b[^>]*\bcharset\s*=\s*["']?([A-Za-z0-9._-]+)["']?""",
        RegexOption.IGNORE_CASE
    )
    private val CSS_URL_REGEX = Regex(
        """url\(\s*(?:"([^"\r\n]*)"|'([^'\r\n]*)'|([^"')\s\r\n]+))\s*\)""",
        RegexOption.IGNORE_CASE
    )
    private val CSS_IMPORT_STRING_REGEX = Regex(
        """(@import\s*)(["'])([^"']+)\2""",
        RegexOption.IGNORE_CASE
    )
}
