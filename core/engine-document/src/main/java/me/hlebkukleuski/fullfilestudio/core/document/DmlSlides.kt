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

package me.hlebkukleuski.fullfilestudio.core.document

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import java.util.Locale

class DmlSheet(
    val path: String,
    val root: DmlNode,
    val kind: Int,
    val parent: DmlSheet?,
    val clrMap: Map<String, String>
) {
    val spTree: DmlNode? get() = root.path("cSld", "spTree")
    val showMasterShapes: Boolean get() = root.bool("showMasterSp") ?: true
    val hidden: Boolean get() = root.bool("show") == false

    fun master(): DmlSheet? {
        var s: DmlSheet? = this
        var guard = 0
        while (s != null && s.kind != KIND_MASTER && guard++ < 4) s = s.parent
        return s
    }

    companion object {
        const val KIND_SLIDE = 0
        const val KIND_LAYOUT = 1
        const val KIND_MASTER = 2
        const val KIND_NOTES = 3
    }
}

class DmlPresentation(val pkg: DmlPackage) {
    var slideWidth = 9144000L
        private set
    var slideHeight = 6858000L
        private set
    val slides = ArrayList<DmlSheet>()
    val theme: DmlTheme
    val defaultTextStyle: DmlNode?
    val tableStyles: Map<String, DmlNode>
    private val sheetCache = HashMap<String, DmlSheet>()
    private val themeCache = HashMap<String, DmlTheme>()
    private val imageCache = object : android.util.LruCache<String, Any>(64 * 1024 * 1024) {
        override fun sizeOf(key: String, value: Any): Int = (value as? PptImage)?.byteSize?.coerceAtLeast(1) ?: 1
    }
    private val failedImages = HashSet<String>()
    val presentationPath: String
    @Volatile var chartCells: ChartCellResolver? = null
    @Volatile var spreadsheet = false

    init {
        val root = pkg.xml("_rels/.rels")
        presentationPath = root?.all("Relationship")?.firstOrNull { (it.attr("Type") ?: "").endsWith("/officeDocument") }
            ?.attr("Target")?.let { DmlPackage.normalize(it) } ?: "ppt/presentation.xml"
        val pres = pkg.xml(presentationPath)
        pres?.child("sldSz")?.let {
            it.long("cx")?.takeIf { v -> v > 0 }?.let { v -> slideWidth = v }
            it.long("cy")?.takeIf { v -> v > 0 }?.let { v -> slideHeight = v }
        }
        defaultTextStyle = pres?.child("defaultTextStyle")
        val firstMaster = pres?.child("sldMasterIdLst")?.child("sldMasterId")?.attr("r:id")?.let { pkg.relTarget(presentationPath, it) }
        theme = firstMaster?.let { themeFor(it) } ?: DmlTheme(pkg.relByType(presentationPath, "/theme")?.let { pkg.xml(it) })
        val ts = HashMap<String, DmlNode>()
        pkg.relByType(presentationPath, "/tableStyles")?.let { pkg.xml(it) }?.all("tblStyle")?.forEach { s ->
            s.attr("styleId")?.let { ts[it.uppercase(Locale.ROOT)] = s }
        }
        tableStyles = ts
        val ids = pres?.child("sldIdLst")?.all("sldId").orEmpty()
        for (id in ids) {
            val target = pkg.relTarget(presentationPath, id.attr("r:id")) ?: continue
            sheet(target, DmlSheet.KIND_SLIDE)?.let { slides.add(it) }
            if (slides.size >= 5000) break
        }
    }

    fun themeFor(masterPath: String): DmlTheme? {
        val tp = pkg.relByType(masterPath, "/theme") ?: return null
        return synchronized(themeCache) { themeCache.getOrPut(tp) { DmlTheme(pkg.xml(tp)) } }
    }

    fun themeOf(sheet: DmlSheet): DmlTheme = sheet.master()?.let { themeFor(it.path) } ?: theme

    fun themePathOf(sheet: DmlSheet): String? = sheet.master()?.let { pkg.relByType(it.path, "/theme") }

    fun sheet(path: String, kind: Int): DmlSheet? {
        synchronized(sheetCache) { sheetCache[path]?.let { return it } }
        val root = pkg.xml(path) ?: return null
        val parent = when (kind) {
            DmlSheet.KIND_SLIDE -> pkg.relByType(path, "/slideLayout")?.let { sheet(it, DmlSheet.KIND_LAYOUT) }
            DmlSheet.KIND_LAYOUT -> pkg.relByType(path, "/slideMaster")?.let { sheet(it, DmlSheet.KIND_MASTER) }
            DmlSheet.KIND_NOTES -> pkg.relByType(path, "/notesMaster")?.let { sheet(it, DmlSheet.KIND_MASTER) }
            else -> null
        }
        val clr = HashMap<String, String>()
        if (kind == DmlSheet.KIND_MASTER) {
            root.child("clrMap")?.attrs?.let { clr.putAll(it) }
        } else {
            parent?.clrMap?.let { clr.putAll(it) }
            root.path("clrMapOvr", "overrideClrMapping")?.attrs?.let { clr.putAll(it) }
        }
        val s = DmlSheet(path, root, kind, parent, clr)
        synchronized(sheetCache) { sheetCache[path] = s }
        return s
    }

    fun notesText(slide: DmlSheet): String {
        val notesPath = pkg.relByType(slide.path, "/notesSlide") ?: return ""
        val root = pkg.xml(notesPath) ?: return ""
        val sb = StringBuilder()
        for (sp in root.path("cSld", "spTree")?.descendants("sp").orEmpty()) {
            val ph = sp.path("nvSpPr", "nvPr", "ph")
            if (ph?.attr("type") != "body") continue
            val t = paragraphsText(sp.child("txBody"))
            if (t.isNotBlank()) {
                if (sb.isNotEmpty()) sb.append('\n')
                sb.append(t.trim())
            }
        }
        return sb.toString()
    }

    fun slideTextWithBoxes(index: Int): String {
        val slide = slides.getOrNull(index) ?: return ""
        val sw = slideWidth.toFloat().coerceAtLeast(1f)
        val sh = slideHeight.toFloat().coerceAtLeast(1f)
        val sb = StringBuilder()

        // 2D affine matrix [a, b, c, d, tx, ty] mapping (x, y) -> (a*x + c*y + tx, b*x + d*y + ty)
        fun mulAffine(o: FloatArray, i: FloatArray): FloatArray = floatArrayOf(
            o[0] * i[0] + o[2] * i[1],
            o[1] * i[0] + o[3] * i[1],
            o[0] * i[2] + o[2] * i[3],
            o[1] * i[2] + o[3] * i[3],
            o[0] * i[4] + o[2] * i[5] + o[4],
            o[1] * i[4] + o[3] * i[5] + o[5]
        )
        fun rotAround(deg: Float, px: Float, py: Float): FloatArray {
            val rad = deg * kotlin.math.PI / 180.0
            val cs = kotlin.math.cos(rad).toFloat()
            val sn = kotlin.math.sin(rad).toFloat()
            return floatArrayOf(cs, sn, -sn, cs, px - px * cs + py * sn, py - px * sn - py * cs)
        }
        fun scaleAround(sx: Float, sy: Float, px: Float, py: Float): FloatArray =
            floatArrayOf(sx, 0f, 0f, sy, px * (1f - sx), py * (1f - sy))
        fun mapPt(m: FloatArray, x: Float, y: Float): Pair<Float, Float> =
            (m[0] * x + m[2] * y + m[4]) to (m[1] * x + m[3] * y + m[5])

        fun extractParagraphLinesWithSizes(txBody: DmlNode?): List<Pair<String, Float>> {
            if (txBody == null) return emptyList()
            val out = ArrayList<Pair<String, Float>>()
            for (p in txBody.all("p")) {
                var maxSzPt = 0f
                val pBuf = StringBuilder()
                for (ch in p.children) {
                    when (ch.name) {
                        "r", "fld" -> {
                            val szHundredths = ch.child("rPr")?.int("sz") ?: 0
                            if (szHundredths > 0) {
                                maxSzPt = maxOf(maxSzPt, szHundredths / 100f)
                            }
                            pBuf.append(ch.child("t")?.text ?: "")
                        }
                        "br" -> pBuf.append('\n')
                    }
                }
                if (maxSzPt <= 0f) {
                    val defSz = p.path("pPr", "defRPr")?.int("sz") ?: 0
                    maxSzPt = if (defSz > 0) defSz / 100f else 18f
                }
                for (ln in pBuf.toString().lines()) {
                    val clean = ln.trim()
                    if (clean.isNotEmpty()) out.add(clean to maxSzPt)
                }
            }
            return out
        }

        fun emitBoxedLines(
            lineSpecs: List<Pair<String, Float>>,
            x: Float,
            y: Float,
            w: Float,
            h: Float,
            groupAffine: FloatArray,
            shapeRotDeg: Float = 0f,
            bodyRotDeg: Float = 0f,
            anchor: String? = null,
            lIns: Float = 91440f,
            tIns: Float = 45720f,
            rIns: Float = 91440f,
            bIns: Float = 45720f
        ) {
            if (lineSpecs.isEmpty()) return
            val cx = x + w * 0.5f
            val cy = y + h * 0.5f
            val swapBodyDims = kotlin.math.abs((((bodyRotDeg % 180f) + 180f) % 180f) - 90f) < 1f
            val localW = if (swapBodyDims) h else w
            val localH = if (swapBodyDims) w else h
            val padL = lIns.coerceIn(0f, localW * 0.25f)
            val padR = rIns.coerceIn(0f, localW * 0.25f)
            val padT = tIns.coerceIn(0f, localH * 0.25f)
            val padB = bIns.coerceIn(0f, localH * 0.25f)
            val innerL = cx - localW * 0.5f + padL
            val innerR = (cx + localW * 0.5f - padR).coerceAtLeast(innerL + 1f)
            val innerT = cy - localH * 0.5f + padT
            val availH = (localH - padT - padB).coerceAtLeast(1f)

            // 1 pt = 12700 EMU; keep tight font-based line heights instead of stretching 1 line across a tall box.
            val rawHeights = FloatArray(lineSpecs.size) { idx ->
                (lineSpecs[idx].second.coerceIn(6f, 144f) * 12700f * 1.25f)
            }
            val totalRawH = rawHeights.sum().coerceAtLeast(1f)
            val fitScale = if (totalRawH > availH) availH / totalRawH else 1f
            val usedH = totalRawH * fitScale
            var curY = when (anchor?.lowercase(Locale.ROOT)) {
                "ctr", "middle", "center" -> innerT + ((availH - usedH) * 0.5f).coerceAtLeast(0f)
                "b", "bottom" -> innerT + (availH - usedH).coerceAtLeast(0f)
                else -> innerT
            }

            val totalLocalRot = shapeRotDeg + bodyRotDeg
            val normLocalRot = ((totalLocalRot % 360f) + 360f) % 360f
            val shapeAffine = if (normLocalRot >= 0.5f && normLocalRot <= 359.5f) {
                mulAffine(groupAffine, rotAround(normLocalRot, cx, cy))
            } else {
                groupAffine
            }

            for ((idx, spec) in lineSpecs.withIndex()) {
                val lh = rawHeights[idx] * fitScale
                val lt = curY
                val lb = curY + lh
                curY = lb
                val (tlX, tlY) = mapPt(shapeAffine, innerL, lt)
                val (trX, trY) = mapPt(shapeAffine, innerR, lt)
                val (brX, brY) = mapPt(shapeAffine, innerR, lb)
                val (blX, blY) = mapPt(shapeAffine, innerL, lb)
                sb.append(
                    NativeBoundsTagCodec.formatNormalizedQuadLine(
                        tlX = tlX / sw, tlY = tlY / sh,
                        trX = trX / sw, trY = trY / sh,
                        brX = brX / sw, brY = brY / sh,
                        blX = blX / sw, blY = blY / sh,
                        text = spec.first
                    )
                ).append('\n')
            }
        }

        fun walk(node: DmlNode?, depth: Int, pm: FloatArray?, groupAffine: FloatArray) {
            if (node == null || depth > 32) return
            for (c in node.children) {
                when (c.name) {
                    "sp" -> {
                        if (c.path("nvSpPr", "cNvPr")?.bool("hidden") == true) continue
                        val txBody = c.child("txBody")
                        val lineSpecs = extractParagraphLinesWithSizes(txBody)
                        if (lineSpecs.isEmpty()) continue
                        val xf = c.path("spPr", "xfrm")
                        val off = xf?.child("off")
                        val ext = xf?.child("ext")
                        if (off != null && ext != null) {
                            val rx = (off.long("x") ?: 0L).toFloat()
                            val ry = (off.long("y") ?: 0L).toFloat()
                            val rw = (ext.long("cx") ?: 0L).toFloat()
                            val rh = (ext.long("cy") ?: 0L).toFloat()
                            val x = if (pm != null) pm[2] + rx * pm[0] else rx
                            val y = if (pm != null) pm[3] + ry * pm[1] else ry
                            val w = if (pm != null) rw * pm[0] else rw
                            val h = if (pm != null) rh * pm[1] else rh
                            val shapeRot = (xf.int("rot") ?: 0) / 60000f
                            val bp = txBody?.child("bodyPr")
                            val vertRot = when (bp?.attr("vert")) {
                                "vert", "eaVert", "wordArtVertRtl" -> 90f
                                "vert270" -> 270f
                                else -> 0f
                            }
                            val bodyRot = vertRot + ((bp?.int("rot") ?: 0) / 60000f)
                            val lIns = (bp?.long("lIns") ?: 91440L).toFloat()
                            val tIns = (bp?.long("tIns") ?: 45720L).toFloat()
                            val rIns = (bp?.long("rIns") ?: 91440L).toFloat()
                            val bIns = (bp?.long("bIns") ?: 45720L).toFloat()
                            if (w > 0f && h > 0f) {
                                emitBoxedLines(
                                    lineSpecs = lineSpecs,
                                    x = x, y = y, w = w, h = h,
                                    groupAffine = groupAffine,
                                    shapeRotDeg = shapeRot,
                                    bodyRotDeg = bodyRot,
                                    anchor = bp?.attr("anchor"),
                                    lIns = lIns, tIns = tIns, rIns = rIns, bIns = bIns
                                )
                            } else {
                                lineSpecs.forEach { sb.append(it.first).append('\n') }
                            }
                        } else {
                            lineSpecs.forEach { sb.append(it.first).append('\n') }
                        }
                    }
                    "grpSp" -> {
                        val xf = c.path("grpSpPr", "xfrm")
                        if (xf == null) {
                            walk(c, depth + 1, pm, groupAffine)
                            continue
                        }
                        val off = xf.child("off")
                        val ext = xf.child("ext")
                        val chOff = xf.child("chOff")
                        val chExt = xf.child("chExt")
                        val rx = (off?.long("x") ?: 0L).toFloat()
                        val ry = (off?.long("y") ?: 0L).toFloat()
                        val rw = (ext?.long("cx") ?: 0L).toFloat()
                        val rh = (ext?.long("cy") ?: 0L).toFloat()
                        val chX = (chOff?.long("x") ?: off?.long("x") ?: 0L).toFloat()
                        val chY = (chOff?.long("y") ?: off?.long("y") ?: 0L).toFloat()
                        val chW = (chExt?.long("cx") ?: ext?.long("cx") ?: 0L).toFloat()
                        val chH = (chExt?.long("cy") ?: ext?.long("cy") ?: 0L).toFloat()

                        val x = if (pm != null) pm[2] + rx * pm[0] else rx
                        val y = if (pm != null) pm[3] + ry * pm[1] else ry
                        val w = if (pm != null) rw * pm[0] else rw
                        val h = if (pm != null) rh * pm[1] else rh
                        val gcx = x + w * 0.5f
                        val gcy = y + h * 0.5f

                        var nextAffine = groupAffine
                        val grpRot = (xf.int("rot") ?: 0) / 60000f
                        if (kotlin.math.abs(grpRot) >= 0.25f) {
                            nextAffine = mulAffine(nextAffine, rotAround(grpRot, gcx, gcy))
                        }
                        if (xf.bool("flipH") == true) {
                            nextAffine = mulAffine(nextAffine, scaleAround(-1f, 1f, gcx, gcy))
                        }
                        if (xf.bool("flipV") == true) {
                            nextAffine = mulAffine(nextAffine, scaleAround(1f, -1f, gcx, gcy))
                        }
                        val sx = if (chW != 0f) w / chW else 1f
                        val sy = if (chH != 0f) h / chH else 1f
                        val nextPm = floatArrayOf(sx, sy, x - chX * sx, y - chY * sy)
                        walk(c, depth + 1, nextPm, nextAffine)
                    }
                    "graphicFrame" -> {
                        val tbl = c.path("graphic", "graphicData", "tbl") ?: continue
                        val xf = c.child("xfrm")
                        val rx = (xf?.child("off")?.long("x") ?: 0L).toFloat()
                        val ry = (xf?.child("off")?.long("y") ?: 0L).toFloat()
                        val rw = (xf?.child("ext")?.long("cx") ?: 0L).toFloat()
                        val rh = (xf?.child("ext")?.long("cy") ?: 0L).toFloat()
                        val gx = if (pm != null) pm[2] + rx * pm[0] else rx
                        val gy = if (pm != null) pm[3] + ry * pm[1] else ry
                        val gw = if (pm != null) rw * pm[0] else rw
                        val gh = if (pm != null) rh * pm[1] else rh
                        val rows = tbl.all("tr")
                        val rCount = rows.size.coerceAtLeast(1)
                        val rH = if (gh > 0f) gh / rCount else 0f
                        for ((rIdx, tr) in rows.withIndex()) {
                            val cells = tr.all("tc").map { paragraphsText(it.child("txBody")).replace('\n', ' ').trim() }
                            if (cells.any { it.isNotEmpty() }) {
                                val line = cells.joinToString("\t")
                                if (gw > 0f && rH > 0f) {
                                    emitBoxedLines(
                                        lineSpecs = listOf(line to 14f),
                                        x = gx, y = gy + rIdx * rH, w = gw, h = rH,
                                        groupAffine = groupAffine,
                                        anchor = "ctr",
                                        lIns = 0f, tIns = 0f, rIns = 0f, bIns = 0f
                                    )
                                } else {
                                    sb.append(line).append('\n')
                                }
                            }
                        }
                    }
                }
            }
        }
        walk(slide.spTree, 0, null, floatArrayOf(1f, 0f, 0f, 1f, 0f, 0f))
        return sb.toString().trim()
    }

    fun slideText(index: Int): String {
        val slide = slides.getOrNull(index) ?: return ""
        val sb = StringBuilder()
        fun walk(node: DmlNode?, depth: Int) {
            if (node == null || depth > 32) return
            for (c in node.children) {
                when (c.name) {
                    "sp" -> {
                        if (c.path("nvSpPr", "cNvPr")?.bool("hidden") == true) continue
                        val t = paragraphsText(c.child("txBody")).trim()
                        if (t.isNotEmpty()) { if (sb.isNotEmpty()) sb.append('\n'); sb.append(t) }
                    }
                    "grpSp" -> walk(c, depth + 1)
                    "graphicFrame" -> {
                        val tbl = c.path("graphic", "graphicData", "tbl")
                        if (tbl != null) {
                            for (tr in tbl.all("tr")) {
                                val cells = tr.all("tc").map { paragraphsText(it.child("txBody")).replace('\n', ' ').trim() }
                                if (cells.any { it.isNotEmpty() }) {
                                    if (sb.isNotEmpty()) sb.append('\n')
                                    sb.append(cells.joinToString("\t"))
                                }
                            }
                        }
                    }
                }
            }
        }
        walk(slide.spTree, 0)
        return sb.toString()
    }

    fun paragraphsText(txBody: DmlNode?): String {
        if (txBody == null) return ""
        return txBody.all("p").joinToString("\n") { p ->
            p.children.joinToString("") {
                when (it.name) {
                    "r", "fld" -> it.child("t")?.text ?: ""
                    "br" -> "\n"
                    else -> ""
                }
            }
        }
    }

    internal fun image(sheetPath: String, relId: String?): PptImage? {
        val target = pkg.relTarget(sheetPath, relId) ?: return null
        return imageAt(target)
    }

    internal fun imageAt(target: String): PptImage? {
        synchronized(imageCache) {
            (imageCache.get(target) as? PptImage)?.let { return it }
            if (target in failedImages) return null
        }
        val bytes = pkg.bytes(target)
        val img = bytes?.let { decodeImage(it) }
        synchronized(imageCache) {
            if (img != null) imageCache.put(target, img) else failedImages.add(target)
        }
        return img
    }

    fun clearCaches() {
        synchronized(imageCache) { imageCache.evictAll() }
    }

    companion object {
        internal fun decodeImage(bytes: ByteArray): PptImage? {
            if (MetafileRenderer.isEmf(bytes) || MetafileRenderer.isWmf(bytes)) {
                MetafileRenderer.decode(bytes)?.let { return PptImage(null, it) }
            }
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
            if (bounds.outWidth > 0 && bounds.outHeight > 0) {
                var sample = 1
                while (bounds.outWidth / sample > 3072 || bounds.outHeight / sample > 3072) sample *= 2
                val bmp: Bitmap? = BitmapFactory.decodeByteArray(bytes, 0, bytes.size, BitmapFactory.Options().apply { inSampleSize = sample })
                if (bmp != null) return PptImage(bmp, null)
            }
            if (bytes.size > 4 && ((bytes[0] == 'I'.code.toByte() && bytes[1] == 'I'.code.toByte()) || (bytes[0] == 'M'.code.toByte() && bytes[1] == 'M'.code.toByte()))) {
                TiffDecoder.decodeFromBytes(bytes)?.let { return PptImage(it, null) }
            }
            return EmbeddedImageScanner.decodeMetafileOrSvgBitmap(bytes)?.let { PptImage(it, null) }
        }
    }
}
