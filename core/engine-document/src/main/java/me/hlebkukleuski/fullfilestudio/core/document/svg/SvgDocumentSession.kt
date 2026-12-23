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
 *
 * Portions ported and adapted from resvg, usvg, svgtypes, simplecss, unicode-vo,
 * fontdb, tiny-skia, and kurbo (https://github.com/linebender/resvg),
 * Copyright (c) Yevhenii Reizner, The resvg Authors, and The Linebender Authors,
 * licensed under Apache-2.0 / MIT (tiny-skia under BSD-3-Clause; fontdb under MIT).
 * Ported to Kotlin and modified for FullFileStudio in 2026.
 *
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 */

package me.hlebkukleuski.fullfilestudio.core.document.svg

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Typeface
import android.os.ParcelFileDescriptor
import android.system.Os
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.FileDescriptor
import java.nio.ByteBuffer
import java.nio.charset.StandardCharsets
import java.util.Locale
import java.util.zip.GZIPInputStream
import kotlin.math.abs
import me.hlebkukleuski.fullfilestudio.core.document.EbookTextSession
import me.hlebkukleuski.fullfilestudio.core.document.NativeBoundsTagCodec
import me.hlebkukleuski.fullfilestudio.core.document.PdfStructureTextExtractor
import me.hlebkukleuski.fullfilestudio.core.engine.DocumentSession
import me.hlebkukleuski.fullfilestudio.core.security.ZeroCacheReadableSource

internal class SvgDocumentModel(private val source: String, private val fonts: SvgFontDb?) {
    var tree: SvgTree? = null
        private set
    var plainText: String = ""
        private set
    var boxedText: String = ""
        private set
    var error: String? = null
        private set
    private val external = HashMap<String, ByteArray>()
    private val missing = LinkedHashSet<String>()

    val missingResources: List<String> get() = missing.toList()

    fun build() {
        missing.clear()
        try {
            val doc = SvgDoc.parse(source)
            plainText = SvgDocumentSession.extractText(doc)
            val opt = SvgOptions(resolveExternal = { resolveExternal(it) }, textRenderer = fonts?.let { SvgText(it) })
            val t = SvgConverter.convert(doc, opt)
            tree = t
            boxedText = if (t != null) {
                SvgDocumentSession.extractTextWithBoxes(doc, t.width, t.height).ifEmpty { plainText }
            } else {
                plainText
            }
            error = if (t == null) "SVG document has no valid root <svg> element or has zero dimensions." else null
        } catch (e: SvgXmlException) {
            error = "Malformed SVG markup: ${e.message}"
            tree = null
        } catch (e: StackOverflowError) {
            error = "SVG element nesting depth limit exceeded."
            tree = null
        } catch (e: OutOfMemoryError) {
            error = "Insufficient memory to process SVG document."
            tree = null
        } catch (e: RuntimeException) {
            error = "SVG processing error: ${e.localizedMessage}"
            tree = null
        }
    }

    fun provide(name: String, bytes: ByteArray): Boolean {
        val n = normalizeRef(name)
        val base = n.substringAfterLast('/')
        val wanted = missing.any { normalizeRef(it).let { m -> m == n || m.substringAfterLast('/') == base } }
        if (!wanted) return false
        external[n] = bytes
        external[base] = bytes
        return true
    }

    fun clear() {
        tree = null
        external.clear()
    }

    private fun resolveExternal(href: String): ByteArray? {
        val h = href.trim()
        val lower = h.lowercase(Locale.ROOT)
        if (lower.startsWith("http:") || lower.startsWith("https:") || lower.startsWith("ftp:") || lower.startsWith("data:") || lower.startsWith("blob:") || lower.startsWith("//")) return null
        if (h.isEmpty() || h.startsWith("#")) return null
        val n = normalizeRef(h)
        if (n.isEmpty()) return null
        external[n]?.let { return it }
        external[n.substringAfterLast('/')]?.let { return it }
        val original = try { java.net.URLDecoder.decode(h.replace("+", "%2B"), "UTF-8") } catch (_: Throwable) { h }
        missing.add(original.replace('\\', '/').removePrefix("file://").removePrefix("file:").removePrefix("./").substringBefore('#').substringBefore('?').trim())
        return null
    }

    private fun normalizeRef(ref: String): String {
        val decoded = try { java.net.URLDecoder.decode(ref.replace("+", "%2B"), "UTF-8") } catch (_: Throwable) { ref }
        var n = decoded.replace('\\', '/').trim().trim('"')
        n = n.removePrefix("file://").removePrefix("file:")
        while (n.startsWith("./")) n = n.substring(2)
        return n.substringBefore('#').substringBefore('?').lowercase(Locale.ROOT)
    }
}

class SvgDocumentSession(private val pfd: ParcelFileDescriptor) : DocumentSession {
    @Volatile private var isClosed = false
    @Volatile private var stateVersionCounter = 1L
    @Volatile private var lastErrorMsg: String? = null
    private var model: SvgDocumentModel? = null
    private var scratch: Bitmap? = null

    companion object {
        private const val MAX_SVG_UNCOMPRESSED_BYTES = 32 * 1024 * 1024
        private const val MAX_RESOURCE_BYTES = 64L * 1024 * 1024

        internal fun decodeText(bytes: ByteArray): String {
            val charset = try { EbookTextSession.detectXmlCharset(bytes) } catch (_: Throwable) { StandardCharsets.UTF_8 }
            val bom = charset == StandardCharsets.UTF_8 && bytes.size >= 3 && bytes[0] == 0xEF.toByte() && bytes[1] == 0xBB.toByte() && bytes[2] == 0xBF.toByte()
            val text = String(bytes, if (bom) 3 else 0, bytes.size - if (bom) 3 else 0, charset)
            return if (text.isNotEmpty() && text[0] == '\uFEFF') text.substring(1) else text
        }

        internal fun gunzipIfNeeded(raw: ByteArray, limit: Int): ByteArray {
            val isGzip = raw.size >= 2 && (raw[0].toInt() and 0xFF) == 0x1F && (raw[1].toInt() and 0xFF) == 0x8B
            if (!isGzip) return raw
            GZIPInputStream(ByteArrayInputStream(raw)).use { gis ->
                val bos = ByteArrayOutputStream(minOf(raw.size * 3, limit))
                val buf = ByteArray(16 * 1024)
                var total = 0
                while (true) {
                    val r = gis.read(buf)
                    if (r == -1) break
                    total += r
                    if (total > limit) throw SecurityException("SVGZ decompression limit exceeded (32 MB).")
                    bos.write(buf, 0, r)
                }
                return bos.toByteArray()
            }
        }

        private val NON_RENDERED_SVG_TAGS = setOf(
            "defs", "clipPath", "mask", "pattern", "marker", "symbol",
            "filter", "title", "desc", "metadata", "style", "script"
        )

        private fun isHiddenDisplay(n: SvgNode): Boolean =
            n.attr("display")?.trim()?.equals("none", ignoreCase = true) == true

        private fun resolveVisibility(n: SvgNode, inherited: Boolean): Boolean =
            when (n.attr("visibility")?.trim()?.lowercase(Locale.ROOT)) {
                "hidden", "collapse" -> false
                "visible" -> true
                else -> inherited
            }

        internal fun extractText(doc: SvgDoc): String {
            val lines = ArrayList<String>()
            fun collectVisibleText(node: SvgNode, vis: Boolean, out: StringBuilder) {
                if (node.isText) {
                    if (vis) out.append(node.textContent())
                    return
                }
                if (isHiddenDisplay(node)) return
                val childVis = resolveVisibility(node, vis)
                for (c in node.children) collectVisibleText(c, childVis, out)
            }
            fun walk(n: SvgNode, inheritedVisible: Boolean, allowSymbolRoot: Boolean = false) {
                if (isHiddenDisplay(n)) return
                val tag = n.tag
                if (tag != null && tag in NON_RENDERED_SVG_TAGS && !(allowSymbolRoot && tag == "symbol")) return
                val visible = resolveVisibility(n, inheritedVisible)
                if (tag == "use") {
                    for (c in n.children) walk(c, visible, allowSymbolRoot = true)
                    return
                }
                if (tag == "text") {
                    val buf = StringBuilder()
                    for (c in n.children) collectVisibleText(c, visible, buf)
                    val t = buf.toString().trim()
                    if (t.isNotEmpty()) lines.add(t)
                    return
                }
                for (c in n.children) walk(c, visible, allowSymbolRoot = false)
            }
            val svgRoot = doc.rootElement() ?: doc.root
            walk(svgRoot, inheritedVisible = true)
            return lines.joinToString("\n")
        }

        private fun measureSvgTextWidth(text: String, fontSize: Float, fontFamily: String, isBold: Boolean): Float {
            val lowFam = fontFamily.lowercase(Locale.ROOT)
            val isMono = lowFam.contains("mono") || lowFam.contains("courier") || lowFam.contains("consolas")
            val measured = try {
                val p = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                    textSize = fontSize
                    val base = when {
                        isMono -> Typeface.MONOSPACE
                        lowFam.contains("serif") && !lowFam.contains("sans") -> Typeface.SERIF
                        else -> Typeface.SANS_SERIF
                    }
                    typeface = if (isBold) Typeface.create(base, Typeface.BOLD) else base
                }
                val w = p.measureText(text)
                // Legacy Robolectric stubs return 0f or exact char count (1px/char); guard against stub outputs.
                if (w.isFinite() && w > fontSize * 0.25f && abs(w - text.length.toFloat()) > 0.01f) w else -1f
            } catch (_: Throwable) {
                -1f
            }
            if (measured > 0f) return measured
            return PdfStructureTextExtractor.estimateTextWidthEm(text, isMono) * fontSize * (if (isBold) 1.05f else 1f)
        }

        internal fun extractTextWithBoxes(doc: SvgDoc, treeW: Float, treeH: Float): String {
            if (!(treeW > 0f) || !(treeH > 0f)) return extractText(doc)
            val svgRoot = doc.rootElement() ?: return extractText(doc)
            if (isHiddenDisplay(svgRoot)) return ""
            val vbParts = svgRoot.attr("viewBox")
                ?.trim()
                ?.split(Regex("[\\s,]+"))
                ?.mapNotNull { it.toFloatOrNull() }
            val viewBox = if (vbParts != null && vbParts.size == 4 && vbParts[2] > 0f && vbParts[3] > 0f) {
                SRect(vbParts[0], vbParts[1], vbParts[2], vbParts[3])
            } else {
                SRect(0f, 0f, treeW, treeH)
            }
            val coordW = viewBox.w
            val coordH = viewBox.h
            val rootAspect = svgRoot.attr("preserveAspectRatio")?.let { SvgSyntax.aspect(it) } ?: SvgAspect.DEFAULT
            val svgRootLocalTs = svgRoot.attr("transform")?.let { SvgSyntax.transform(it)?.let { d -> Ts.of(d) } } ?: Ts.IDENTITY
            val rootTs = svgRootLocalTs.pre(SvgConverter.viewBoxTransform(viewBox, rootAspect, treeW, treeH))
            val rootBaseFs = (coordH * 0.03f).coerceAtLeast(1f)

            val sb = StringBuilder()
            fun parseNum(raw: String?, refFs: Float = 16f, axisLen: Float = coordW): Float? {
                val trimmed = raw?.trim() ?: return null
                if (trimmed.isEmpty()) return null
                val lower = trimmed.lowercase(Locale.ROOT)
                return when {
                    lower.endsWith("rem") -> lower.dropLast(3).trim().toFloatOrNull()?.times(rootBaseFs)
                    lower.endsWith("em") -> lower.dropLast(2).trim().toFloatOrNull()?.times(refFs)
                    lower.endsWith("ex") -> lower.dropLast(2).trim().toFloatOrNull()?.times(refFs * 0.5f)
                    lower.endsWith("%") -> lower.dropLast(1).trim().toFloatOrNull()?.let { it / 100f * axisLen }
                    lower.endsWith("px") -> lower.dropLast(2).trim().toFloatOrNull()
                    lower.endsWith("pt") -> lower.dropLast(2).trim().toFloatOrNull()?.times(96f / 72f)
                    lower.endsWith("pc") -> lower.dropLast(2).trim().toFloatOrNull()?.times(16f)
                    lower.endsWith("in") -> lower.dropLast(2).trim().toFloatOrNull()?.times(96f)
                    lower.endsWith("cm") -> lower.dropLast(2).trim().toFloatOrNull()?.times(96f / 2.54f)
                    lower.endsWith("mm") -> lower.dropLast(2).trim().toFloatOrNull()?.times(96f / 25.4f)
                    else -> lower.toFloatOrNull()
                }
            }
            fun parseFirstCoord(n: SvgNode, attrName: String, refFs: Float, axisLen: Float): Float? =
                parseNum(n.attr(attrName)?.split(Regex("[\\s,]+"))?.firstOrNull(), refFs, axisLen)

            fun emitPositionedRun(
                rawText: String,
                xVal: Float,
                yVal: Float,
                fs: Float,
                anchor: String?,
                fontFamily: String,
                isBold: Boolean,
                ts: Ts,
                scopeW: Float,
                scopeH: Float
            ) {
                val lines = rawText.lines().map { it.trim() }.filter { it.isNotEmpty() }
                if (lines.isEmpty()) return
                val lineStep = fs * 1.2f
                for ((li, clean) in lines.withIndex()) {
                    val estW = measureSvgTextWidth(clean, fs, fontFamily, isBold)
                        .coerceIn(fs * 0.4f, maxOf(scopeW, scopeH) * 0.98f)
                    val leftCoord = when (anchor) {
                        "middle" -> xVal - estW * 0.5f
                        "end" -> xVal - estW
                        else -> xVal
                    }
                    val baseY = yVal + li * lineStep
                    val topCoord = baseY - fs * 0.88f
                    val botCoord = baseY + fs * 0.22f
                    val pTl = ts.map(leftCoord, topCoord)
                    val pTr = ts.map(leftCoord + estW, topCoord)
                    val pBr = ts.map(leftCoord + estW, botCoord)
                    val pBl = ts.map(leftCoord, botCoord)
                    sb.append(
                        NativeBoundsTagCodec.formatNormalizedQuadLine(
                            tlX = pTl[0] / treeW, tlY = pTl[1] / treeH,
                            trX = pTr[0] / treeW, trY = pTr[1] / treeH,
                            brX = pBr[0] / treeW, brY = pBr[1] / treeH,
                            blX = pBl[0] / treeW, blY = pBl[1] / treeH,
                            text = clean
                        )
                    ).append('\n')
                }
            }

            fun walk(
                n: SvgNode,
                parentTs: Ts,
                hasElementTransform: Boolean,
                inhFs: Float,
                inhAnchor: String?,
                inhFamily: String,
                inhBold: Boolean,
                inhVisible: Boolean,
                scopeW: Float,
                scopeH: Float,
                allowSymbolRoot: Boolean = false
            ) {
                if (isHiddenDisplay(n)) return
                val tag = n.tag
                if (tag != null && tag in NON_RENDERED_SVG_TAGS && !(allowSymbolRoot && tag == "symbol")) return
                val curVisible = resolveVisibility(n, inhVisible)

                val localTs = n.attr("transform")?.let { SvgSyntax.transform(it)?.let { d -> Ts.of(d) } } ?: Ts.IDENTITY
                var curTs = if (localTs.isIdentity) parentTs else parentTs.pre(localTs)
                var curHasTransform = hasElementTransform || !localTs.isIdentity
                val curFs = (parseNum(n.attr("font-size"), inhFs, inhFs) ?: inhFs)
                    .coerceIn(scopeH * 0.004f, scopeH * 0.90f)
                val curAnchor = n.attr("text-anchor")?.trim()?.lowercase(Locale.ROOT) ?: inhAnchor
                val curFamily = n.attr("font-family") ?: inhFamily
                val fwAttr = n.attr("font-weight")?.trim()?.lowercase(Locale.ROOT)
                val curBold = when {
                    fwAttr == null -> inhBold
                    fwAttr == "bold" || fwAttr == "bolder" -> true
                    (fwAttr.toIntOrNull() ?: 400) >= 600 -> true
                    else -> false
                }

                if (tag == "use") {
                    val ux = parseNum(n.attr("x"), curFs, scopeW) ?: 0f
                    val uy = parseNum(n.attr("y"), curFs, scopeH) ?: 0f
                    if (ux != 0f || uy != 0f) {
                        curTs = curTs.preTranslate(ux, uy)
                        curHasTransform = true
                    }
                    val target = n.children.firstOrNull() ?: return
                    if (target.tag == "symbol") {
                        if (isHiddenDisplay(target)) return
                        val symVisible = resolveVisibility(target, curVisible)
                        val symLocalTs = target.attr("transform")?.let { SvgSyntax.transform(it)?.let { d -> Ts.of(d) } } ?: Ts.IDENTITY
                        if (!symLocalTs.isIdentity) {
                            curTs = curTs.pre(symLocalTs)
                            curHasTransform = true
                        }
                        val sx = parseNum(target.attr("x"), curFs, scopeW) ?: 0f
                        val sy = parseNum(target.attr("y"), curFs, scopeH) ?: 0f
                        if (sx != 0f || sy != 0f) {
                            curTs = curTs.preTranslate(sx, sy)
                            curHasTransform = true
                        }
                        val symW = parseNum(n.attr("width") ?: target.attr("width"), curFs, scopeW) ?: scopeW
                        val symH = parseNum(n.attr("height") ?: target.attr("height"), curFs, scopeH) ?: scopeH
                        val symVbParts = target.attr("viewBox")?.trim()?.split(Regex("[\\s,]+"))?.mapNotNull { it.toFloatOrNull() }
                        var nextW = symW
                        var nextH = symH
                        if (symVbParts != null && symVbParts.size == 4 && symVbParts[2] > 0f && symVbParts[3] > 0f && symW > 0f && symH > 0f) {
                            val symVb = SRect(symVbParts[0], symVbParts[1], symVbParts[2], symVbParts[3])
                            val symAsp = target.attr("preserveAspectRatio")?.let { SvgSyntax.aspect(it) } ?: SvgAspect.DEFAULT
                            curTs = curTs.pre(SvgConverter.viewBoxTransform(symVb, symAsp, symW, symH))
                            nextW = symVb.w
                            nextH = symVb.h
                            curHasTransform = true
                        }
                        val symFs = (parseNum(target.attr("font-size"), curFs, curFs) ?: curFs)
                            .coerceIn(nextH * 0.004f, nextH * 0.90f)
                        val symAnchor = target.attr("text-anchor")?.trim()?.lowercase(Locale.ROOT) ?: curAnchor
                        val symFamily = target.attr("font-family") ?: curFamily
                        val symFw = target.attr("font-weight")?.trim()?.lowercase(Locale.ROOT)
                        val symBold = when {
                            symFw == null -> curBold
                            symFw == "bold" || symFw == "bolder" -> true
                            (symFw.toIntOrNull() ?: 400) >= 600 -> true
                            else -> false
                        }
                        for (c in target.children) {
                            walk(c, curTs, curHasTransform, symFs, symAnchor, symFamily, symBold, symVisible, nextW, nextH, allowSymbolRoot = false)
                        }
                    } else {
                        walk(target, curTs, curHasTransform, curFs, curAnchor, curFamily, curBold, curVisible, scopeW, scopeH, allowSymbolRoot = false)
                    }
                    return
                }

                if (tag == "svg" && n !== svgRoot) {
                    val nx = parseNum(n.attr("x"), curFs, scopeW) ?: 0f
                    val ny = parseNum(n.attr("y"), curFs, scopeH) ?: 0f
                    if (nx != 0f || ny != 0f) {
                        curTs = curTs.preTranslate(nx, ny)
                        curHasTransform = true
                    }
                    val nw = parseNum(n.attr("width"), curFs, scopeW) ?: scopeW
                    val nh = parseNum(n.attr("height"), curFs, scopeH) ?: scopeH
                    val nestedVbParts = n.attr("viewBox")?.trim()?.split(Regex("[\\s,]+"))?.mapNotNull { it.toFloatOrNull() }
                    var nextW = nw
                    var nextH = nh
                    if (nestedVbParts != null && nestedVbParts.size == 4 && nestedVbParts[2] > 0f && nestedVbParts[3] > 0f && nw > 0f && nh > 0f) {
                        val nvb = SRect(nestedVbParts[0], nestedVbParts[1], nestedVbParts[2], nestedVbParts[3])
                        val nasp = n.attr("preserveAspectRatio")?.let { SvgSyntax.aspect(it) } ?: SvgAspect.DEFAULT
                        curTs = curTs.pre(SvgConverter.viewBoxTransform(nvb, nasp, nw, nh))
                        nextW = nvb.w
                        nextH = nvb.h
                        curHasTransform = true
                    }
                    for (c in n.children) {
                        walk(c, curTs, curHasTransform, curFs, curAnchor, curFamily, curBold, curVisible, nextW, nextH)
                    }
                    return
                }

                if (tag == "text") {
                    // Do not bail on !curVisible: child <tspan visibility="visible"> can override hidden visibility.
                    val baseX = parseFirstCoord(n, "x", curFs, scopeW) ?: 0f
                    val baseY = parseFirstCoord(n, "y", curFs, scopeH) ?: 0f
                    val hasBasePos = n.attr("x") != null || n.attr("y") != null || curHasTransform

                    var penX = baseX
                    var penY = baseY
                    val runBuf = StringBuilder()
                    var runX = baseX
                    var runY = baseY
                    var runFs = curFs
                    var runAnchor = curAnchor
                    var runFamily = curFamily
                    var runBold = curBold
                    var runHasPos = hasBasePos

                    fun flushRun() {
                        val txt = runBuf.toString().trim()
                        runBuf.setLength(0)
                        if (txt.isEmpty()) return
                        if (runHasPos) {
                            val estW = measureSvgTextWidth(txt, runFs, runFamily, runBold)
                                .coerceIn(runFs * 0.4f, maxOf(scopeW, scopeH) * 0.98f)
                            val leftCoord = when (runAnchor) {
                                "middle" -> runX - estW * 0.5f
                                "end" -> runX - estW
                                else -> runX
                            }
                            emitPositionedRun(txt, runX, runY, runFs, runAnchor, runFamily, runBold, curTs, scopeW, scopeH)
                            penX = leftCoord + estW
                        } else {
                            sb.append(txt).append('\n')
                        }
                    }

                    fun visitTextChild(
                        child: SvgNode,
                        fs: Float,
                        anchor: String?,
                        family: String,
                        bold: Boolean,
                        vis: Boolean
                    ) {
                        if (child.isText) {
                            if (!vis) return
                            val t = child.textContent()
                            if (t.isNotEmpty()) {
                                if (runBuf.isEmpty()) {
                                    if (t.isBlank()) return
                                    runX = penX
                                    runY = penY
                                    runFs = fs
                                    runAnchor = anchor
                                    runFamily = family
                                    runBold = bold
                                }
                                runBuf.append(t)
                            }
                            return
                        }
                        if (isHiddenDisplay(child)) return
                        val childVis = resolveVisibility(child, vis)
                        if (child.tag == "tspan") {
                            val tFs = (parseNum(child.attr("font-size"), fs, fs) ?: fs)
                                .coerceIn(scopeH * 0.004f, scopeH * 0.90f)
                            val tAnchor = child.attr("text-anchor")?.trim()?.lowercase(Locale.ROOT) ?: anchor
                            val tFamily = child.attr("font-family") ?: family
                            val tFw = child.attr("font-weight")?.trim()?.lowercase(Locale.ROOT)
                            val tBold = when {
                                tFw == null -> bold
                                tFw == "bold" || tFw == "bolder" -> true
                                (tFw.toIntOrNull() ?: 400) >= 600 -> true
                                else -> false
                            }
                            val ex = parseFirstCoord(child, "x", tFs, scopeW)
                            val ey = parseFirstCoord(child, "y", tFs, scopeH)
                            val dx = parseFirstCoord(child, "dx", tFs, scopeW)
                            val dy = parseFirstCoord(child, "dy", tFs, scopeH)
                            val startsNewPositionedRun = ex != null || ey != null ||
                                (dy != null && abs(dy) > 0.1f) ||
                                (dx != null && abs(dx) > tFs * 1.4f)
                            if (startsNewPositionedRun) {
                                flushRun()
                                penX = (ex ?: penX) + (dx ?: 0f)
                                penY = (ey ?: penY) + (dy ?: 0f)
                                runHasPos = true
                            }
                            for (gc in child.children) {
                                visitTextChild(gc, tFs, tAnchor, tFamily, tBold, childVis)
                            }
                            return
                        }
                        for (gc in child.children) {
                            visitTextChild(gc, fs, anchor, family, bold, childVis)
                        }
                    }

                    for (c in n.children) {
                        visitTextChild(c, curFs, curAnchor, curFamily, curBold, curVisible)
                    }
                    flushRun()
                    return
                }
                for (c in n.children) {
                    walk(c, curTs, curHasTransform, curFs, curAnchor, curFamily, curBold, curVisible, scopeW, scopeH)
                }
            }

            val rootFs = (parseNum(svgRoot.attr("font-size"), rootBaseFs, rootBaseFs) ?: rootBaseFs)
                .coerceIn(coordH * 0.004f, coordH * 0.90f)
            val rootAnchor = svgRoot.attr("text-anchor")?.trim()?.lowercase(Locale.ROOT)
            val rootFamily = svgRoot.attr("font-family") ?: ""
            val rootFw = svgRoot.attr("font-weight")?.trim()?.lowercase(Locale.ROOT)
            val rootBold = rootFw == "bold" || rootFw == "bolder" || ((rootFw?.toIntOrNull() ?: 400) >= 600)
            val rootVisible = resolveVisibility(svgRoot, true)
            for (c in svgRoot.children) {
                walk(
                    n = c,
                    parentTs = rootTs,
                    hasElementTransform = !svgRootLocalTs.isIdentity,
                    inhFs = rootFs,
                    inhAnchor = rootAnchor,
                    inhFamily = rootFamily,
                    inhBold = rootBold,
                    inhVisible = rootVisible,
                    scopeW = coordW,
                    scopeH = coordH
                )
            }
            return sb.toString().trim()
        }

        fun looksLikeSvg(bytes: ByteArray): Boolean = try {
            val head = gunzipHead(bytes)
            val text = decodeText(head).trimStart()
            text.startsWith("<") && Regex("<(?:[A-Za-z_][\\w.-]*:)?svg[\\s>/]").containsMatchIn(text.take(8192))
        } catch (e: Exception) {
            false
        }

        private fun gunzipHead(bytes: ByteArray): ByteArray {
            val isGzip = bytes.size >= 2 && (bytes[0].toInt() and 0xFF) == 0x1F && (bytes[1].toInt() and 0xFF) == 0x8B
            if (!isGzip) return if (bytes.size > 16384) bytes.copyOf(16384) else bytes
            GZIPInputStream(ByteArrayInputStream(bytes)).use { gis ->
                val buf = ByteArray(16384)
                var n = 0
                while (n < buf.size) { val r = gis.read(buf, n, buf.size - n); if (r <= 0) break; n += r }
                return buf.copyOf(n)
            }
        }

        fun rasterize(bytes: ByteArray, maxSide: Int): Bitmap? = try {
            val doc = SvgDoc.parse(decodeText(gunzipIfNeeded(bytes, MAX_SVG_UNCOMPRESSED_BYTES)))
            val t = SvgConverter.convert(doc, SvgOptions(textRenderer = SvgText(SvgFontDb.system)))
            if (t == null || !(t.width > 0f) || !(t.height > 0f)) null else {
                val s = maxSide / maxOf(t.width, t.height)
                val w = Math.round(t.width * s).coerceIn(1, maxSide)
                val h = Math.round(t.height * s).coerceIn(1, maxSide)
                val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
                SvgRender.render(t, Ts.scale(w / t.width, h / t.height), bmp)
                bmp
            }
        } catch (e: Exception) {
            null
        } catch (e: StackOverflowError) {
            null
        } catch (e: OutOfMemoryError) {
            null
        }
    }

    init {
        load()
    }

    private fun load() {
        val bytes = readSvgBytes() ?: return
        val m = SvgDocumentModel(decodeText(bytes), SvgFontDb.system)
        m.build()
        model = m
        lastErrorMsg = m.error
    }

    private fun readSvgBytes(): ByteArray? {
        val src = ZeroCacheReadableSource(pfd.fileDescriptor)
        val rawSize = minOf(src.size, MAX_SVG_UNCOMPRESSED_BYTES.toLong()).toInt()
        if (rawSize <= 0) {
            lastErrorMsg = "SVG/SVGZ file is empty (0 bytes)."
            return null
        }
        val direct = ByteBuffer.allocateDirect(rawSize)
        val read = src.readAt(0L, direct)
        if (read <= 0) {
            lastErrorMsg = "Unable to read SVG/SVGZ data."
            return null
        }
        val raw = ByteArray(read)
        direct.flip()
        direct.get(raw)
        return try {
            gunzipIfNeeded(raw, MAX_SVG_UNCOMPRESSED_BYTES)
        } catch (e: SecurityException) {
            lastErrorMsg = e.message
            null
        } catch (e: Exception) {
            lastErrorMsg = "Corrupted SVGZ archive (GZIP decompression error): ${e.localizedMessage}"
            null
        }
    }

    override val pageCount: Int = 1

    override fun getLastError(): String? = lastErrorMsg

    override fun getDocumentWidth(): Float = model?.tree?.width?.takeIf { it > 0f } ?: 1000f

    override fun getDocumentHeight(): Float = model?.tree?.height?.takeIf { it > 0f } ?: 1000f

    override fun getPageText(pageIndex: Int): String {
        val m = model ?: return ""
        return if (pageIndex == -1) m.plainText else m.boxedText.ifEmpty { m.plainText }
    }

    override fun search(query: String, startPage: Int): Long {
        if (query.isBlank() || isClosed) return -1L
        return if (model?.plainText?.contains(query, ignoreCase = true) == true) 0L else -1L
    }

    @Synchronized
    override fun getMissingResources(): List<String> = model?.missingResources ?: emptyList()

    @Synchronized
    override fun provideResource(name: String, fd: FileDescriptor): Boolean {
        if (isClosed) return false
        val bytes = try {
            val size = try { Os.fstat(fd).st_size } catch (_: Throwable) { -1L }
            if (size > MAX_RESOURCE_BYTES) return false
            java.io.FileInputStream(fd).use { it.readBytes() }
        } catch (_: Throwable) {
            return false
        }
        return model?.provide(name, bytes) == true
    }

    @Synchronized
    override fun applyProvidedResources(): Boolean {
        if (isClosed) return false
        val m = model ?: return false
        m.build()
        lastErrorMsg = m.error
        if (m.tree != null) {
            stateVersionCounter++
            return true
        }
        return false
    }

    override fun getStateVersion(): Long = stateVersionCounter

    @Synchronized
    override fun renderTile(pageIndex: Int, tileX: Int, tileY: Int, zoomPermille: Int, bitmap: Bitmap) {
        renderSvgRegionInternal(tileX, tileY, bitmap.width.toFloat(), bitmap.height.toFloat(), zoomPermille, bitmap)
    }

    @Synchronized
    override fun renderRegionTile(
        pageIndex: Int,
        tileCenterX: Int,
        tileCenterY: Int,
        referenceWidth: Int,
        referenceHeight: Int,
        zoomPermille: Int,
        tileBitmap: Bitmap
    ) {
        renderSvgRegionInternal(
            tileCenterX,
            tileCenterY,
            referenceWidth.toFloat(),
            referenceHeight.toFloat(),
            zoomPermille,
            tileBitmap
        )
    }

    private fun renderSvgRegionInternal(
        tileX: Int,
        tileY: Int,
        refWidth: Float,
        refHeight: Float,
        zoomPermille: Int,
        bitmap: Bitmap
    ) {
        if (isClosed) return
        val canvas = Canvas(bitmap)
        canvas.drawColor(Color.WHITE)
        val t = model?.tree ?: return
        val docW = t.width
        val docH = t.height
        if (!(docW > 0f) || !(docH > 0f)) return
        val fitScale = minOf(refWidth / docW, refHeight / docH).coerceAtLeast(0.001f)
        val userZoom = (zoomPermille / 1000f).coerceIn(0.25f, 8.0f)
        val s = fitScale * userZoom
        val dx = (bitmap.width - docW * s) / 2f - tileX
        val dy = (bitmap.height - docH * s) / 2f - tileY
        var layer = scratch
        if (layer == null || layer.isRecycled || layer.width != bitmap.width || layer.height != bitmap.height) {
            layer?.recycle()
            layer = try { Bitmap.createBitmap(bitmap.width, bitmap.height, Bitmap.Config.ARGB_8888) } catch (_: OutOfMemoryError) { null } ?: return
            scratch = layer
        }
        layer.eraseColor(Color.TRANSPARENT)
        try {
            SvgRender.render(t, Ts(s, 0f, 0f, s, dx, dy), layer)
        } catch (e: OutOfMemoryError) {
            lastErrorMsg = "Insufficient memory to rasterize SVG."
        } catch (e: RuntimeException) {
            lastErrorMsg = "SVG rasterization error: ${e.localizedMessage}"
        }
        canvas.drawBitmap(layer, 0f, 0f, null)
    }


    @Synchronized
    override fun close() {
        if (isClosed) return
        isClosed = true
        model?.clear()
        model = null
        scratch?.recycle()
        scratch = null
        try { pfd.close() } catch (_: Exception) {}
    }
}
