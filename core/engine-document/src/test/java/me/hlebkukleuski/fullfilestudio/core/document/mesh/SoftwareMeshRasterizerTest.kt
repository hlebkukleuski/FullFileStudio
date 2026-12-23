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

package me.hlebkukleuski.fullfilestudio.core.document.mesh

import android.graphics.Bitmap
import android.graphics.Color
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class SoftwareMeshRasterizerTest {

    private fun quad(z: Float, color: Int): Pair<FloatArray, IntArray> {
        val v = floatArrayOf(-1f, -1f, z, 1f, -1f, z, 1f, 1f, z, -1f, -1f, z, 1f, 1f, z, -1f, 1f, z)
        return v to intArrayOf(color, color)
    }

    private fun scene(v: FloatArray, c: IntArray, uvs: FloatArray? = null, tex: IntArray? = null, textures: List<Bitmap> = emptyList(), ntex: IntArray? = null) =
        MeshScene(v, v.size, c, -1f, 1f, -1f, 1f, -1f, 1f, true, "t", false, 1000, emptyList(), null,
            uvs = uvs, triTextures = tex, textures = textures, triNormalTextures = ntex)

    @Test
    fun depthBufferKeepsNearestSurface() {
        val (back, bc) = quad(-0.5f, Color.RED)
        val (front, fc) = quad(0.5f, Color.BLUE)
        val bmp = Bitmap.createBitmap(64, 64, Bitmap.Config.ARGB_8888)
        val s = scene(back + front, bc + fc)
        SoftwareMeshRasterizer().render(s, bmp, 0f, 0f, 1f, false, 1000)
        val center = bmp.getPixel(32, 32)
        assertTrue(Color.blue(center) > 150 && Color.red(center) < 40)
        assertEquals(Color.rgb(0x12, 0x12, 0x12), bmp.getPixel(0, 0))
        val s2 = scene(front + back, fc + bc)
        val bmp2 = Bitmap.createBitmap(64, 64, Bitmap.Config.ARGB_8888)
        SoftwareMeshRasterizer().render(s2, bmp2, 0f, 0f, 1f, false, 1000)
        assertEquals(center, bmp2.getPixel(32, 32))
    }

    @Test
    fun normalMapChangesShading() {
        val (v, c) = quad(0f, Color.WHITE)
        val uv = floatArrayOf(0f, 1f, 1f, 1f, 1f, 0f, 0f, 1f, 1f, 0f, 0f, 0f)
        val flat = Bitmap.createBitmap(4, 4, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.rgb(128, 128, 255)) }
        val tilted = Bitmap.createBitmap(4, 4, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.rgb(230, 128, 160)) }
        val opposite = Bitmap.createBitmap(4, 4, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.rgb(25, 128, 160)) }
        fun render(n: Bitmap): Int {
            val bmp = Bitmap.createBitmap(64, 64, Bitmap.Config.ARGB_8888)
            SoftwareMeshRasterizer().render(scene(v, c, uv, intArrayOf(-1, -1), listOf(n), intArrayOf(0, 0)), bmp, 0f, 0f, 1f, false, 1000)
            return bmp.getPixel(32, 32)
        }
        val plain = Bitmap.createBitmap(64, 64, Bitmap.Config.ARGB_8888)
        SoftwareMeshRasterizer().render(scene(v, c), plain, 0f, 0f, 1f, false, 1000)
        val a = render(flat)
        val b = render(tilted)
        val o = render(opposite)
        val p = plain.getPixel(32, 32)
        assertTrue("flat=${Integer.toHexString(a)} plain=${Integer.toHexString(p)}", kotlin.math.abs(Color.red(a) - Color.red(p)) <= 3)
        assertTrue("flat=${Integer.toHexString(a)} tilted=${Integer.toHexString(b)}", Color.red(a) != Color.red(b))
        assertTrue("tilted=${Integer.toHexString(b)} opposite=${Integer.toHexString(o)}", kotlin.math.abs(Color.red(b) - Color.red(o)) > 20)
    }

    private fun projectNdc(mvp: FloatArray, x: Float, y: Float, z: Float): FloatArray {
        val cx = mvp[0] * x + mvp[4] * y + mvp[8] * z + mvp[12]
        val cy = mvp[1] * x + mvp[5] * y + mvp[9] * z + mvp[13]
        val cz = mvp[2] * x + mvp[6] * y + mvp[10] * z + mvp[14]
        val cw = mvp[3] * x + mvp[7] * y + mvp[11] * z + mvp[15]
        return floatArrayOf(cx / cw, cy / cw, cz / cw)
    }

    @Test
    fun cameraOrientationProjectsTopUpwardAndRespectsFlipYAndPan() {
        val mv = FloatArray(16)
        val mvp = FloatArray(16)

        // Y-up 3D model rendered to WindowSurface (flipY = false): +Y must map to +NDC Y (top).
        MeshCamera.compute(
            400, 400, yawDeg = 0f, pitchDeg = 0f, scale = 1f, isYUp = true,
            minX = -1f, maxX = 1f, minY = -1f, maxY = 1f, minZ = -1f, maxZ = 1f,
            mv = mv, mvp = mvp, flipY = false
        )
        val topNdc = projectNdc(mvp, 0f, 1f, 0f)
        val botNdc = projectNdc(mvp, 0f, -1f, 0f)
        assertTrue("Expected +Y at top (ndcY > 0), got ${topNdc[1]}", topNdc[1] > 0.1f)
        assertTrue("Expected -Y at bottom (ndcY < 0), got ${botNdc[1]}", botNdc[1] < -0.1f)

        // Z-up 3D model (STL/STEP/3D DWG): +Z must map to +NDC Y (top).
        MeshCamera.compute(
            400, 400, yawDeg = 0f, pitchDeg = 0f, scale = 1f, isYUp = false,
            minX = -1f, maxX = 1f, minY = -1f, maxY = 1f, minZ = -1f, maxZ = 1f,
            mv = mv, mvp = mvp, flipY = false
        )
        val zTopNdc = projectNdc(mvp, 0f, 0f, 1f)
        val zBotNdc = projectNdc(mvp, 0f, 0f, -1f)
        assertTrue("Expected +Z at top (ndcY > 0), got ${zTopNdc[1]}", zTopNdc[1] > 0.1f)
        assertTrue("Expected -Z at bottom (ndcY < 0), got ${zBotNdc[1]}", zBotNdc[1] < -0.1f)

        // Flat 2D CAD plan in orthographic mode with pan: +X right, +Y up, +panX right, +panY down.
        MeshCamera.compute(
            400, 400, yawDeg = 0f, pitchDeg = 0f, scale = 1f, isYUp = false,
            minX = 0f, maxX = 100f, minY = 0f, maxY = 100f, minZ = 0f, maxZ = 0f,
            mv = mv, mvp = mvp, panX = 0.25f, panY = 0.4f, ortho = true, flipY = false
        )
        val centerOrtho = projectNdc(mvp, 50f, 50f, 0f)
        assertEquals(0.25f, centerOrtho[0], 0.002f)
        assertEquals(-0.4f, centerOrtho[1], 0.002f)

        // Offscreen flipY = true must negate BOTH vertical geometry AND panY cleanly.
        val mvpFlipped = FloatArray(16)
        MeshCamera.compute(
            400, 400, yawDeg = 0f, pitchDeg = 0f, scale = 1f, isYUp = false,
            minX = 0f, maxX = 100f, minY = 0f, maxY = 100f, minZ = 0f, maxZ = 0f,
            mv = mv, mvp = mvpFlipped, panX = 0.25f, panY = 0.4f, ortho = true, flipY = true
        )
        val centerFlipped = projectNdc(mvpFlipped, 50f, 50f, 0f)
        assertEquals(0.25f, centerFlipped[0], 0.002f)
        assertEquals(0.4f, centerFlipped[1], 0.002f)
    }

    @Test
    fun rasterizerDrawsTopAtTopAdaptiveDwgWireColorAndStlColorOverride() {
        // Top half red (y in [0.1, 1.0]), bottom half blue (y in [-1.0, -0.1])
        val verts = floatArrayOf(
            -1f, 0.1f, 0f,  1f, 0.1f, 0f,  1f, 1f, 0f,
            -1f, 0.1f, 0f,  1f, 1f, 0f,   -1f, 1f, 0f,
            -1f, -1f, 0f,   1f, -1f, 0f,   1f, -0.1f, 0f,
            -1f, -1f, 0f,   1f, -0.1f, 0f, -1f, -0.1f, 0f
        )
        val colors = intArrayOf(Color.RED, Color.RED, Color.BLUE, Color.BLUE)
        val bmp = Bitmap.createBitmap(80, 80, Bitmap.Config.ARGB_8888)
        SoftwareMeshRasterizer().render(scene(verts, colors), bmp, 0f, 0f, 1f, false, 1000)
        val upperPixel = bmp.getPixel(40, 26)
        val lowerPixel = bmp.getPixel(40, 54)
        assertTrue("Upper half should be red, got ${Integer.toHexString(upperPixel)}", Color.red(upperPixel) > 150 && Color.blue(upperPixel) < 50)
        assertTrue("Lower half should be blue, got ${Integer.toHexString(lowerPixel)}", Color.blue(lowerPixel) > 150 && Color.red(lowerPixel) < 50)

        // Default ACI-7 DWG wireframe (color == 0) must render adaptive white on dark / charcoal on light (NOT neon green).
        val wireVerts = floatArrayOf(-1f, 0f, 0f, 1f, 0f, 0f, -1f, 0f, 0f)
        val wireScene = MeshScene(
            wireVerts, wireVerts.size, intArrayOf(0),
            -1f, 1f, -1f, 1f, 0f, 0f,
            isYUp = false, modelType = "DWG (DWG Compatible 2018+)",
            isTruncated = false, maxPolygons = 1000, labels = emptyList(), preview = null
        )
        assertTrue("Flat DWG must default to 2D plan mode", wireScene.isFlat2dDefault)
        assertTrue("Pure wireframe DWG must not show STL solid color override", !wireScene.supportsModelColorOverride)

        val darkWireBmp = Bitmap.createBitmap(64, 64, Bitmap.Config.ARGB_8888)
        SoftwareMeshRasterizer().render(wireScene, darkWireBmp, 0f, 0f, 1f, isLight = false, maxTriangles = 1000, ortho = true)
        val dw = darkWireBmp.getPixel(32, 32)
        assertEquals(Color.rgb(0xEA, 0xEC, 0xEF), dw)

        val lightWireBmp = Bitmap.createBitmap(64, 64, Bitmap.Config.ARGB_8888)
        SoftwareMeshRasterizer().render(wireScene, lightWireBmp, 0f, 0f, 1f, isLight = true, maxTriangles = 1000, ortho = true)
        val lw = lightWireBmp.getPixel(32, 32)
        assertEquals(Color.rgb(0x1A, 0x1C, 0x24), lw)

        // Untextured Z-up STL front quad (in XZ plane, +Z up) with modelColorOverride turns Cobalt Blue cleanly.
        val stlV = floatArrayOf(
            -1f, 0f, -1f,  1f, 0f, -1f,  1f, 0f, 1f,
            -1f, 0f, -1f,  1f, 0f,  1f, -1f, 0f, 1f
        )
        val stlC = intArrayOf(0, 0)
        val stlScene = MeshScene(
            stlV, stlV.size, stlC, -1f, 1f, -1f, 1f, -1f, 1f,
            isYUp = false, modelType = "Binary STL",
            isTruncated = false, maxPolygons = 1000, labels = emptyList(), preview = null
        )
        assertTrue("STL must default to 3D mode", !stlScene.isFlat2dDefault)
        assertTrue("Untextured STL must support model color override", stlScene.supportsModelColorOverride)

        val blueStlBmp = Bitmap.createBitmap(64, 64, Bitmap.Config.ARGB_8888)
        SoftwareMeshRasterizer().render(
            stlScene, blueStlBmp, 0f, 0f, 1f, isLight = false, maxTriangles = 1000,
            modelColorOverride = Color.rgb(37, 99, 235)
        )
        val px = blueStlBmp.getPixel(32, 32)
        assertTrue("Overridden STL center should be blue, got ${Integer.toHexString(px)}", Color.blue(px) > 150 && Color.red(px) < 100)
    }

    @Test
    fun coplanar25dCadDrawingWithStrayZMarkerStillDefaultsTo2dPlan() {
        // 100 flat lines at z = 0 across [0..1000] + 1 stray elevation marker at z = 500
        val polyCount = 101
        val verts = FloatArray(polyCount * 9)
        for (i in 0 until 100) {
            val b = i * 9
            val y = i * 10f
            verts[b] = 0f; verts[b + 1] = y; verts[b + 2] = 0f
            verts[b + 3] = 1000f; verts[b + 4] = y; verts[b + 5] = 0f
            verts[b + 6] = 0f; verts[b + 7] = y; verts[b + 8] = 0f
        }
        val sb = 100 * 9
        verts[sb] = 500f; verts[sb + 1] = 500f; verts[sb + 2] = 500f
        verts[sb + 3] = 501f; verts[sb + 4] = 500f; verts[sb + 5] = 500f
        verts[sb + 6] = 500f; verts[sb + 7] = 500f; verts[sb + 8] = 500f

        val messy2dDwg = MeshScene(
            verts, verts.size, IntArray(polyCount),
            0f, 1000f, 0f, 1000f, 0f, 500f,
            isYUp = false, modelType = "DWG (DWG Compatible 2018+)",
            isTruncated = false, maxPolygons = 1000, labels = emptyList(), preview = null
        )
        assertTrue("99% coplanar DWG with 1 stray Z marker must still detect as flat 2D plan", messy2dDwg.isFlat2dPlan)
        assertTrue("99% coplanar DWG must default to 2D mode", messy2dDwg.isFlat2dDefault)

        // Genuine 3D DWG with vertices distributed across many Z elevations must stay 3D
        val v3d = FloatArray(30 * 9)
        for (i in 0 until 30) {
            val b = i * 9
            val z = i * 30f
            v3d[b] = 0f; v3d[b + 1] = 0f; v3d[b + 2] = z
            v3d[b + 3] = 1000f; v3d[b + 4] = 0f; v3d[b + 5] = z
            v3d[b + 6] = 0f; v3d[b + 7] = 0f; v3d[b + 8] = z
        }
        val true3dDwg = MeshScene(
            v3d, v3d.size, IntArray(30),
            0f, 1000f, 0f, 1000f, 0f, 870f,
            isYUp = false, modelType = "DWG (DWG Compatible 2018+)",
            isTruncated = false, maxPolygons = 1000, labels = emptyList(), preview = null
        )
        assertTrue("Genuine 3D DWG must remain 3D", !true3dDwg.isFlat2dPlan)
        assertTrue("Genuine 3D DWG must not default to 2D", !true3dDwg.isFlat2dDefault)
    }

    @Test
    fun cadDrawingsNeverExposeSolidModelColorOverrideAndAdaptExtremeColorsForBothThemes() {
        // Architectural DWG with solid HATCH triangle + wireframe lines must NOT expose STL color override
        val dwgVerts = floatArrayOf(
            // Solid hatch triangle
            0f, 0f, 0f, 100f, 0f, 0f, 100f, 50f, 0f,
            // Wireframe line
            0f, 0f, 0f, 100f, 50f, 0f, 0f, 0f, 0f
        )
        val dwgScene = MeshScene(
            dwgVerts, dwgVerts.size, intArrayOf(Color.rgb(80, 80, 80), 0),
            0f, 100f, 0f, 50f, 0f, 0f,
            isYUp = false, modelType = "DWG (DWG Compatible 2018+)",
            isTruncated = false, maxPolygons = 1000, labels = emptyList(), preview = null
        )
        assertTrue("DWG with HATCH triangles has solid triangles", dwgScene.hasSolidTriangles)
        assertTrue("DWG drawing must NOT expose STL model color override", !dwgScene.supportsModelColorOverride)

        val stlScene = MeshScene(
            dwgVerts, 9, intArrayOf(0),
            0f, 100f, 0f, 50f, 0f, 10f,
            isYUp = false, modelType = "Binary STL",
            isTruncated = false, maxPolygons = 1000, labels = emptyList(), preview = null
        )
        assertTrue("Binary STL must expose model color override", stlScene.supportsModelColorOverride)

        // Pure black TrueColor in dark theme must lift to crisp light gray
        val blackInDark = MeshColorAdaptation.adaptCadColor(Color.rgb(0, 0, 0), isLightTheme = false)
        assertTrue("Black TrueColor in dark theme must be bright", Color.red(blackInDark) > 200)

        // Pure white TrueColor in light theme must invert to crisp dark charcoal
        val whiteInLight = MeshColorAdaptation.adaptCadColor(Color.rgb(255, 255, 255), isLightTheme = true)
        assertTrue("White TrueColor in light theme must be dark", Color.red(whiteInLight) < 50)

        // Bright yellow ACI 2 in light theme must darken for legibility while staying warm
        val yellowInLight = MeshColorAdaptation.adaptCadColor(Color.rgb(255, 204, 0), isLightTheme = true)
        val yellowLuma = (0.2126f * Color.red(yellowInLight) + 0.7152f * Color.green(yellowInLight) + 0.0722f * Color.blue(yellowInLight)) / 255f
        assertTrue("Bright yellow in light theme must darken (luma=$yellowLuma)", yellowLuma < 0.56f)
        assertTrue("Darkened yellow must keep red > blue hue", Color.red(yellowInLight) > Color.blue(yellowInLight) + 60)

        // Very dark navy in dark theme must lift for legibility
        val navyInDark = MeshColorAdaptation.adaptCadColor(Color.rgb(0, 0, 128), isLightTheme = false)
        assertTrue("Dark navy in dark theme must brighten", Color.blue(navyInDark) > 170)

        // Black SOLID/HATCH triangle in DWG rendered in dark theme must adapt to visible light fill
        val blackSolidDwg = MeshScene(
            floatArrayOf(-50f, -50f, 0f, 50f, -50f, 0f, 0f, 50f, 0f),
            9,
            intArrayOf(Color.rgb(0, 0, 0)),
            -50f, 50f, -50f, 50f, 0f, 0f,
            isYUp = false, modelType = "DWG (DWG Compatible 2018+)",
            isTruncated = false, maxPolygons = 100, labels = emptyList(), preview = null
        )
        val bmp = Bitmap.createBitmap(120, 120, Bitmap.Config.ARGB_8888)
        try {
            SoftwareMeshRasterizer().render(blackSolidDwg, bmp, 0f, 0f, 1f, isLight = false, maxTriangles = 100, ortho = true)
            val centerPx = bmp.getPixel(60, 60)
            assertTrue(
                "Black SOLID triangle in DWG must lift cleanly on dark canvas (got r=${Color.red(centerPx)})",
                Color.red(centerPx) > 120
            )
        } finally {
            bmp.recycle()
        }
    }

    @Test
    fun binaryDxfIsTreatedAsCadDrawingAndIgnoresStlColorOverride() {
        val verts = floatArrayOf(-50f, -50f, 0f, 50f, -50f, 0f, 0f, 50f, 0f)
        val binaryDxf = MeshScene(
            verts, 9, intArrayOf(0),
            -50f, 50f, -50f, 50f, 0f, 0f,
            isYUp = false, modelType = "Binary DXF",
            isTruncated = false, maxPolygons = 100, labels = emptyList(), preview = null
        )
        assertTrue("Binary DXF must be recognized as CAD drawing", binaryDxf.isCadDrawing)
        assertTrue("Binary DXF flat plan must default to 2D", binaryDxf.isFlat2dDefault)
        assertTrue("Binary DXF must not expose STL solid color override", !binaryDxf.supportsModelColorOverride)

        val bmp = Bitmap.createBitmap(80, 80, Bitmap.Config.ARGB_8888)
        try {
            SoftwareMeshRasterizer().render(
                binaryDxf, bmp, 0f, 0f, 1f, isLight = false, maxTriangles = 100, ortho = true,
                modelColorOverride = Color.rgb(37, 99, 235)
            )
            val px = bmp.getPixel(40, 40)
            // Must NOT turn Cobalt Blue (r << b) because CAD drawings ignore modelColorOverride
            assertTrue(
                "Binary DXF must ignore STL blue override, got ${Integer.toHexString(px)}",
                Color.blue(px) - Color.red(px) < 40
            )
        } finally {
            bmp.recycle()
        }
    }
}
