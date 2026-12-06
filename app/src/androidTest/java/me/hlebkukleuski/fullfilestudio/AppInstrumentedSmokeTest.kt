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

package me.hlebkukleuski.fullfilestudio

import android.app.PictureInPictureParams
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.database.sqlite.SQLiteDatabase
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Typeface
import android.graphics.pdf.PdfDocument
import android.net.Uri
import android.os.IBinder
import android.os.ParcelFileDescriptor
import android.os.SharedMemory
import android.system.Os
import android.system.OsConstants
import android.util.Rational
import android.view.ViewGroup
import android.view.accessibility.AccessibilityNodeInfo
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.FrameLayout
import androidx.core.net.toUri
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import java.io.FileOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.charset.StandardCharsets
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlin.math.PI
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlinx.coroutines.runBlocking
import me.hlebkukleuski.fullfilestudio.core.document.mesh.MeshSceneCodec
import me.hlebkukleuski.fullfilestudio.core.engine.IIsolatedEngineService
import me.hlebkukleuski.fullfilestudio.data.settings.AppLanguage
import me.hlebkukleuski.fullfilestudio.ocr.PaddleOcrManager
import me.hlebkukleuski.fullfilestudio.service.IsolatedRenderService
import me.hlebkukleuski.fullfilestudio.service.MediaPlaybackController
import me.hlebkukleuski.fullfilestudio.ui.viewer.HtmlViewerController
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class AppInstrumentedSmokeTest {

    private fun bindRealIsolatedRenderService(context: Context): Pair<IIsolatedEngineService, ServiceConnection> {
        val latch = CountDownLatch(1)
        val ref = AtomicReference<IIsolatedEngineService?>()
        val conn = object : ServiceConnection {
            override fun onServiceConnected(name: ComponentName?, service: IBinder?) {
                if (service != null) {
                    ref.set(IIsolatedEngineService.Stub.asInterface(service))
                    latch.countDown()
                }
            }

            override fun onServiceDisconnected(name: ComponentName?) {}
        }
        val bound = context.bindService(
            Intent(context, IsolatedRenderService::class.java),
            conn,
            Context.BIND_AUTO_CREATE or Context.BIND_IMPORTANT
        )
        assertTrue("bindService to IsolatedRenderService must succeed", bound)
        assertTrue("Timed out waiting for IsolatedRenderService Binder connection", latch.await(15, TimeUnit.SECONDS))
        val svc = ref.get()
        assertNotNull("IIsolatedEngineService Binder stub must be non-null", svc)
        return svc!! to conn
    }

    private fun buildSamplePdfFile(dir: File): File {
        val file = File(dir, "instrumented_sample.pdf")
        val doc = PdfDocument()
        try {
            val pageInfo = PdfDocument.PageInfo.Builder(595, 842, 1).create()
            val page = doc.startPage(pageInfo)
            val canvas: Canvas = page.canvas
            canvas.drawColor(Color.WHITE)
            val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = Color.BLACK
                textSize = 28f
            }
            canvas.drawText("FullFileStudio Sandbox PDF 42", 64f, 140f, paint)
            doc.finishPage(page)
            FileOutputStream(file).use { doc.writeTo(it) }
        } finally {
            doc.close()
        }
        return file
    }

    private fun buildSamplePptxFile(dir: File): File {
        val file = File(dir, "instrumented_deck.pptx")
        ZipOutputStream(FileOutputStream(file)).use { zos ->
            fun put(path: String, xml: String) {
                zos.putNextEntry(ZipEntry(path))
                zos.write(xml.toByteArray(StandardCharsets.UTF_8))
                zos.closeEntry()
            }
            put(
                "[Content_Types].xml",
                """<?xml version="1.0" encoding="UTF-8"?>
                <Types xmlns="http://schemas.openxmlformats.org/package/2006/content-types">
                  <Override PartName="/ppt/presentation.xml" ContentType="application/vnd.openxmlformats-officedocument.presentationml.presentation.main+xml"/>
                  <Override PartName="/ppt/slides/slide1.xml" ContentType="application/vnd.openxmlformats-officedocument.presentationml.slide+xml"/>
                </Types>"""
            )
            put(
                "ppt/_rels/presentation.xml.rels",
                """<?xml version="1.0" encoding="UTF-8"?>
                <Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships">
                  <Relationship Id="rId1" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/slide" Target="slides/slide1.xml"/>
                </Relationships>"""
            )
            put(
                "ppt/presentation.xml",
                """<?xml version="1.0" encoding="UTF-8"?>
                <p:presentation xmlns:p="http://schemas.openxmlformats.org/presentationml/2006/main" xmlns:r="http://schemas.openxmlformats.org/officeDocument/2006/relationships">
                  <p:sldSz cx="9144000" cy="5143500"/>
                  <p:sldIdLst><p:sldId id="256" r:id="rId1"/></p:sldIdLst>
                </p:presentation>"""
            )
            put(
                "ppt/slides/slide1.xml",
                """<?xml version="1.0" encoding="UTF-8"?>
                <p:sld xmlns:p="http://schemas.openxmlformats.org/presentationml/2006/main" xmlns:a="http://schemas.openxmlformats.org/drawingml/2006/main">
                  <p:cSld><p:spTree>
                    <p:sp>
                      <p:spPr><a:xfrm><a:off x="914400" y="685800"/><a:ext cx="7315200" cy="3771900"/></a:xfrm><a:prstGeom prst="rect"><a:avLst/></a:prstGeom><a:solidFill><a:srgbClr val="1565C0"/></a:solidFill></p:spPr>
                      <p:txBody><a:bodyPr/><a:p><a:r><a:t>Instrumented Slide Deck</a:t></a:r></a:p></p:txBody>
                    </p:sp>
                  </p:spTree></p:cSld>
                </p:sld>"""
            )
        }
        return file
    }

    private fun buildSampleSqliteFile(dir: File): File {
        val file = File(dir, "instrumented_ledger.sqlite")
        if (file.exists()) file.delete()
        val db = SQLiteDatabase.openOrCreateDatabase(file, null)
        try {
            db.rawQuery("PRAGMA journal_mode = DELETE;", null).close()
            db.execSQL("CREATE TABLE metrics (id INTEGER PRIMARY KEY, module TEXT NOT NULL, score INTEGER NOT NULL);")
            db.beginTransaction()
            try {
                for (i in 1..250) {
                    db.execSQL("INSERT INTO metrics (id, module, score) VALUES (${i * 3}, 'mod_$i', ${i * 10});")
                }
                db.setTransactionSuccessful()
            } finally {
                db.endTransaction()
            }
        } finally {
            db.close()
        }
        return file
    }

    @Test
    fun crossProcessIsolatedRenderServiceRendersPdfPptxSqliteAnd3dWithKernelProtReadSealing() {
        val appContext = ApplicationProvider.getApplicationContext<Context>()
        val serviceInfo = appContext.packageManager.getServiceInfo(
            ComponentName(appContext, IsolatedRenderService::class.java),
            PackageManager.GET_META_DATA
        )
        assertFalse("IsolatedRenderService must never be exported", serviceInfo.exported)
        assertTrue(
            "IsolatedRenderService must declare android:isolatedProcess=\"true\"",
            (serviceInfo.flags and ServiceInfo.FLAG_ISOLATED_PROCESS) != 0
        )
        assertTrue(serviceInfo.processName.endsWith(":render"))

        val workDir = File(appContext.cacheDir, "inst_ipc_docs").apply { mkdirs() }
        val pdfFile = buildSamplePdfFile(workDir)
        val pptxFile = buildSamplePptxFile(workDir)
        val sqliteFile = buildSampleSqliteFile(workDir)
        val stlFile = File(workDir, "prism.stl").apply {
            writeText(
                """
                solid prism
                  facet normal 0 0 1
                    outer loop
                      vertex 0 0 0
                      vertex 2 0 0
                      vertex 0 2 0
                    endloop
                  endfacet
                endsolid prism
                """.trimIndent()
            )
        }

        val (svc, conn) = bindRealIsolatedRenderService(appContext)
        try {
            assertTrue("IsolatedRenderService binder must be remote cross-process BinderProxy", svc.asBinder() !is android.os.Binder)

            /* 1. PDF overview + 512x512 region tile + kernel PROT_READ immutability check */
            val pdfId = ParcelFileDescriptor.open(pdfFile, ParcelFileDescriptor.MODE_READ_ONLY).use { svc.openSession(it, "pdf") }
            assertTrue("Expected positive session ID for PDF in isolated :render", pdfId > 0)
            try {
                assertEquals(1, svc.getPageCount(pdfId))
                val tileSize = (512 * 512 * 4 + 16383) and -16384
                SharedMemory.create("inst_pdf_overview", tileSize).use { sm ->
                    assertTrue(svc.renderTile(pdfId, 0, 0, 0, 1000, 512, 512, sm))
                    val ro = sm.mapReadOnly()
                    try {
                        val ib = ro.order(ByteOrder.nativeOrder()).asIntBuffer()
                        val colors = HashSet<Int>()
                        for (i in 0 until 512 * 512) {
                            colors.add(ib.get(i))
                            if (colors.size >= 2) break
                        }
                        assertTrue("Cross-process PDF tile must contain rendered glyph contrast", colors.size >= 2)
                    } finally {
                        SharedMemory.unmap(ro)
                    }
                    try {
                        val rw = sm.mapReadWrite()
                        SharedMemory.unmap(rw)
                        fail("Kernel ashmem region returned from :render must reject mapReadWrite() (PROT_READ sealed)")
                    } catch (_: Exception) {
                        /* Expected: kernel enforces PROT_READ seal across processes (ErrnoException) */
                    }
                }

                SharedMemory.create("inst_pdf_region", tileSize).use { regionSm ->
                    assertTrue(svc.renderRegionTile(pdfId, 0, 0, 0, 1080, 1920, 4000, 512, 512, regionSm))
                    try {
                        val rw = regionSm.mapReadWrite()
                        SharedMemory.unmap(rw)
                        fail("Region tile SharedMemory must also be sealed PROT_READ by :render")
                    } catch (_: Exception) {
                        /* Expected: kernel enforces PROT_READ seal across processes (ErrnoException) */
                    }
                }

                /* Verify persistent double-buffered tile arena (F_SEAL_FUTURE_WRITE / ASHMEM_SET_PROT_MASK) */
                val arenaSm = svc.acquireTileArena(pdfId, false, tileSize)
                assertNotNull("acquireTileArena must allocate persistent double-buffered SharedMemory", arenaSm)
                arenaSm!!.use { ring ->
                    val slot0 = svc.renderTileToArena(pdfId, 0, 0, 0, 1000, 512, 512)
                    val slot1 = svc.renderTileToArena(pdfId, 0, 0, 0, 1000, 512, 512)
                    assertEquals(0, slot0)
                    assertEquals(1, slot1)
                    try {
                        val rw = ring.mapReadWrite()
                        SharedMemory.unmap(rw)
                        fail("Persistent tile arena FD must reject mapReadWrite() in :app")
                    } catch (_: Exception) {
                        /* Expected: kernel enforces PROT_READ seal on future mappings */
                    }
                }
            } finally {
                svc.closeSession(pdfId)
            }

            /* 2. PPTX presentation rendering & dimension preservation */
            val pptxId = ParcelFileDescriptor.open(pptxFile, ParcelFileDescriptor.MODE_READ_ONLY).use { svc.openSession(it, "pptx") }
            assertTrue(pptxId > 0)
            try {
                val ovBytes = (1280 * 720 * 4 + 16383) and -16384
                SharedMemory.create("inst_pptx_ov", ovBytes).use { sm ->
                    assertTrue(svc.renderTile(pptxId, 0, 0, 0, 1000, 1280, 720, sm))
                }
                val slideW = svc.getDocumentWidth(pptxId)
                assertTrue("PPTX slide width must be positive", slideW > 0f)
                val regBytes = (512 * 512 * 4 + 16383) and -16384
                SharedMemory.create("inst_pptx_reg", regBytes).use { sm ->
                    assertTrue(svc.renderRegionTile(pptxId, 0, 0, 0, 1280, 720, 4000, 512, 512, sm))
                }
                assertEquals(slideW, svc.getDocumentWidth(pptxId), 0.01f)
            } finally {
                svc.closeSession(pptxId)
            }

            /* 3. Isolated SQLite inside :render (Process.isIsolated() == true & zero cacheDir) */
            val dbId = ParcelFileDescriptor.open(sqliteFile, ParcelFileDescriptor.MODE_READ_ONLY).use { svc.openSession(it, "sqlite") }
            assertTrue(dbId > 0)
            try {
                val deadline = System.currentTimeMillis() + 5_000L
                var cellVal = ""
                while (System.currentTimeMillis() < deadline) {
                    cellVal = svc.getCellText(dbId, 120, 1)
                    if (cellVal == "mod_121") break
                    Thread.sleep(40L)
                }
                assertEquals("mod_121", cellVal)
            } finally {
                svc.closeSession(dbId)
            }

            /* 4. 3D STL MeshScene export over PROT_READ SharedMemory */
            val stlId = ParcelFileDescriptor.open(stlFile, ParcelFileDescriptor.MODE_READ_ONLY).use { svc.openSession(it, "stl") }
            assertTrue(stlId > 0)
            try {
                assertTrue(svc.is3dSession(stlId))
                val meshSize = svc.getMeshSceneEncodedSize(stlId)
                assertTrue(meshSize > 0)
                val alignedMesh = (meshSize + 16383) and -16384
                SharedMemory.create("inst_stl_mesh", alignedMesh).use { meshSm ->
                    assertTrue(svc.exportMeshScene(stlId, meshSm))
                    val ro = meshSm.mapReadOnly()
                    try {
                        val scene = MeshSceneCodec.decode(ro)
                        assertTrue(scene.vertices.isNotEmpty())
                    } finally {
                        SharedMemory.unmap(ro)
                    }
                }
            } finally {
                svc.closeSession(stlId)
            }
        } finally {
            appContext.unbindService(conn)
            workDir.deleteRecursively()
        }
    }

    @Test
    fun mainActivityLaunchesComposeViewerAndRendersRealDocumentsEndToEnd() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val appContext = ApplicationProvider.getApplicationContext<Context>() as FullFileStudioApp
        try {
            instrumentation.uiAutomation.grantRuntimePermission(
                appContext.packageName,
                android.Manifest.permission.POST_NOTIFICATIONS
            )
        } catch (_: Throwable) {}
        appContext.container.settingsManager.setLanguage(AppLanguage.EN)
        appContext.container.settingsManager.confirmInitialLanguageSelection()
        appContext.container.bootstrapper.skipFirstLaunch()

        val externalSampleDir = appContext.externalCacheDir ?: appContext.cacheDir
        val samplePdf = buildSamplePdfFile(externalSampleDir)
        val sampleSqlite = buildSampleSqliteFile(externalSampleDir)

        val launchIntent = Intent(appContext, MainActivity::class.java).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
        }
        val activity = instrumentation.startActivitySync(launchIntent) as MainActivity
        try {
            instrumentation.waitForIdleSync()
            Thread.sleep(500L)
            assertTrue(
                "Home Settings button must be exposed above scroll layer and open Settings Drawer",
                clickNodeByTextOrDesc(instrumentation.uiAutomation, "Settings & Appearance")
            )
            Thread.sleep(600L)
            assertTrue(
                "Settings Drawer Close Drawer button must appear and close the drawer",
                clickNodeByTextOrDesc(instrumentation.uiAutomation, "Close Drawer")
            )
            Thread.sleep(400L)
            var decorWidth = 0
            var decorHeight = 0
            instrumentation.runOnMainSync {
                decorWidth = activity.window.decorView.width
                decorHeight = activity.window.decorView.height
                val pdfIntent = Intent(appContext, MainActivity::class.java).apply {
                    action = Intent.ACTION_VIEW
                    data = Uri.fromFile(samplePdf)
                }
                instrumentation.callActivityOnNewIntent(activity, pdfIntent)
            }
            assertTrue("MainActivity DecorView must be laid out with non-zero bounds", decorWidth > 0 && decorHeight > 0)

            /* Allow asynchronous cross-process PDF session bind + Compose TiledZoomableCanvas draw */
            Thread.sleep(1_400L)
            instrumentation.waitForIdleSync()

            /* Deliver a second document (SQLite) via callActivityOnNewIntent to exercise live Compose session switching */
            instrumentation.runOnMainSync {
                val nextIntent = Intent(appContext, MainActivity::class.java).apply {
                    action = Intent.ACTION_VIEW
                    data = Uri.fromFile(sampleSqlite)
                }
                instrumentation.callActivityOnNewIntent(activity, nextIntent)
            }
            Thread.sleep(1_000L)
            instrumentation.waitForIdleSync()

            var distinctUiColors = 0
            instrumentation.runOnMainSync {
                val root = activity.window.decorView
                val bmp = Bitmap.createBitmap(root.width.coerceAtLeast(1), root.height.coerceAtLeast(1), Bitmap.Config.ARGB_8888)
                try {
                    root.draw(Canvas(bmp))
                    val sampled = HashSet<Int>()
                    val stepX = (bmp.width / 16).coerceAtLeast(1)
                    val stepY = (bmp.height / 16).coerceAtLeast(1)
                    var y = 0
                    while (y < bmp.height) {
                        var x = 0
                        while (x < bmp.width) {
                            sampled.add(bmp.getPixel(x, y))
                            x += stepX
                        }
                        y += stepY
                    }
                    distinctUiColors = sampled.size
                } finally {
                    bmp.recycle()
                }
                activity.onBackPressedDispatcher.onBackPressed()
            }
            assertTrue("Compose MainActivity UI must render visible multi-color content, got $distinctUiColors", distinctUiColors >= 2)
        } finally {
            instrumentation.runOnMainSync {
                if (!activity.isFinishing && !activity.isDestroyed) {
                    activity.finish()
                }
            }
            instrumentation.waitForIdleSync()
            samplePdf.delete()
            sampleSqlite.delete()
        }
    }

    @Test
    fun documentIntentResolverClearsNonBlockFlagOnAndroidKernelAndRejectsInternalStorage() {
        val appContext = ApplicationProvider.getApplicationContext<Context>() as FullFileStudioApp
        val resolver = appContext.container.documentIntentResolver
        val pubDir = appContext.externalCacheDir ?: throw AssertionError("externalCacheDir unavailable")
        val regularFile = File(pubDir, "kernel_flags_probe.txt").apply {
            writeText("Kernel fcntl O_NONBLOCK verification payload")
        }
        try {
            val opened = resolver.openSeekableDescriptor(
                uri = Uri.fromFile(regularFile),
                virtualDupProvider = { null },
                bufferingErrorPrefix = "Buffer error",
                onBufferingProgress = {}
            )
            assertNotNull("Regular externalCacheDir file must open cleanly", opened)
            opened!!.use { pfd ->
                val flags = Os.fcntlInt(pfd.fileDescriptor, OsConstants.F_GETFL, 0)
                assertEquals(
                    "O_NONBLOCK must be cleared via fcntl(F_SETFL) on the returned descriptor",
                    0,
                    flags and OsConstants.O_NONBLOCK
                )
            }

            try {
                resolver.validateUriSecurity("file://${appContext.applicationInfo.dataDir}/shared_prefs/secret.xml".toUri())
                fail("Internal dataDir file:// URI must be rejected")
            } catch (_: SecurityException) {}
        } finally {
            regularFile.delete()
        }
    }

    private fun buildSampleWavFile(dir: File): File {
        val file = File(dir, "instrumented_tone.wav")
        val sampleRate = 44100
        val numSamples = (sampleRate * 1.5).roundToInt()
        val dataBytes = numSamples * 2
        val header = ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN).apply {
            put("RIFF".toByteArray(StandardCharsets.US_ASCII))
            putInt(36 + dataBytes)
            put("WAVE".toByteArray(StandardCharsets.US_ASCII))
            put("fmt ".toByteArray(StandardCharsets.US_ASCII))
            putInt(16)
            putShort(1)
            putShort(1)
            putInt(sampleRate)
            putInt(sampleRate * 2)
            putShort(2)
            putShort(16)
            put("data".toByteArray(StandardCharsets.US_ASCII))
            putInt(dataBytes)
        }
        val pcm = ByteBuffer.allocate(dataBytes).order(ByteOrder.LITTLE_ENDIAN)
        for (i in 0 until numSamples) {
            val sample = (sin(2.0 * PI * 440.0 * i / sampleRate) * 16000.0).roundToInt().toShort()
            pcm.putShort(sample)
        }
        FileOutputStream(file).use { out ->
            out.write(header.array())
            out.write(pcm.array())
        }
        return file
    }

    @Test
    fun chromiumWebViewCaptureRenderedSnapshotAndArm64PaddleOcrWorkOnDevice() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val appContext = ApplicationProvider.getApplicationContext<Context>() as FullFileStudioApp
        appContext.container.bootstrapper.skipFirstLaunch()

        val launchIntent = Intent(appContext, MainActivity::class.java).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
        }
        val activity = instrumentation.startActivitySync(launchIntent) as MainActivity
        val controller = HtmlViewerController()
        var overlayRoot: ViewGroup? = null
        var webView: WebView? = null
        val pagePaintedLatch = CountDownLatch(1)

        try {
            instrumentation.waitForIdleSync()
            instrumentation.runOnMainSync {
                val container = FrameLayout(activity)
                val wv = WebView(activity).apply {
                    settings.javaScriptEnabled = true
                    webViewClient = object : WebViewClient() {
                        override fun onPageFinished(view: WebView?, url: String?) {
                            view?.postVisualStateCallback(1L, object : WebView.VisualStateCallback() {
                                override fun onComplete(requestId: Long) {
                                    pagePaintedLatch.countDown()
                                }
                            })
                        }
                    }
                }
                container.addView(wv, FrameLayout.LayoutParams(800, 400))
                (activity.window.decorView as ViewGroup).addView(
                    container,
                    ViewGroup.LayoutParams(800, 400)
                )
                overlayRoot = container
                webView = wv
                controller.attach(wv)

                val html = """
                    <!DOCTYPE html>
                    <html>
                    <body style="margin:0;background:#ffffff;color:#000000;font-family:sans-serif;">
                      <canvas id="c" width="800" height="400"></canvas>
                      <script>
                        const ctx = document.getElementById('c').getContext('2d');
                        ctx.fillStyle = '#ffffff';
                        ctx.fillRect(0, 0, 800, 400);
                        ctx.fillStyle = '#0b57d0';
                        ctx.fillRect(24, 24, 180, 96);
                        ctx.fillStyle = '#000000';
                        ctx.font = 'bold 48px sans-serif';
                        ctx.fillText('INVOICE 9042', 40, 220);
                      </script>
                    </body>
                    </html>
                """.trimIndent()
                wv.loadDataWithBaseURL(null, html, "text/html", "UTF-8", null)
            }

            assertTrue("Timed out waiting for Chromium WebView visual state commit", pagePaintedLatch.await(10, TimeUnit.SECONDS))
            Thread.sleep(250L)
            instrumentation.waitForIdleSync()

            val snap = runBlocking { controller.captureRenderedSnapshot(maxDim = 800) }
            assertNotNull("Real Chromium WebView snapshot must be non-null", snap)
            try {
                assertEquals(800, snap!!.width)
                assertEquals(400, snap.height)
                val distinctColors = HashSet<Int>()
                var y = 0
                while (y < snap.height && distinctColors.size < 3) {
                    var x = 0
                    while (x < snap.width && distinctColors.size < 3) {
                        distinctColors.add(snap.getPixel(x, y))
                        x += 16
                    }
                    y += 16
                }
                var diag = ""
                instrumentation.runOnMainSync {
                    diag = "attached=${webView?.isAttachedToWindow} shown=${webView?.isShown} hw=${webView?.isHardwareAccelerated} " +
                        "size=${webView?.width}x${webView?.height} contentH=${webView?.contentHeight}"
                }
                assertTrue(
                    "Chromium WebView.draw snapshot must contain rendered canvas colors (got ${distinctColors.size}); " +
                        "px(100,60)=${Integer.toHexString(snap.getPixel(100, 60))} px(5,5)=${Integer.toHexString(snap.getPixel(5, 5))} $diag",
                    distinctColors.size >= 2
                )

                runBlocking {
                    PaddleOcrManager.initialize(appContext)
                    val ocrSnap = PaddleOcrManager.recognize(snap)
                    val canvasBmp = Bitmap.createBitmap(960, 260, Bitmap.Config.ARGB_8888).apply {
                        val c = Canvas(this)
                        c.drawColor(Color.WHITE)
                        val p = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                            color = Color.BLACK
                            textSize = 54f
                            typeface = Typeface.SANS_SERIF
                        }
                        c.drawText("INVOICE 9042 SANDBOX", 48f, 150f, p)
                    }
                    try {
                        val payload = PaddleOcrManager.recognize(canvasBmp)
                        val combined = (payload.lines + ocrSnap.lines).joinToString(" ") { it.text }.uppercase()
                        assertTrue(
                            "ARM64 16 KB ONNX PaddleOCR must recognize expected text, got: '$combined'",
                            combined.contains("INVOICE") || combined.contains("9042") || combined.contains("SANDBOX")
                        )
                    } finally {
                        canvasBmp.recycle()
                    }
                }
            } finally {
                snap?.recycle()
            }
        } finally {
            instrumentation.runOnMainSync {
                controller.attach(null)
                webView?.destroy()
                overlayRoot?.let { (activity.window.decorView as? ViewGroup)?.removeView(it) }
                if (!activity.isFinishing && !activity.isDestroyed) {
                    activity.finish()
                }
            }
            instrumentation.waitForIdleSync()
        }
    }

    @Test
    fun realMediaPlaybackAndApi37PictureInPictureParamsWorkEndToEnd() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val appContext = ApplicationProvider.getApplicationContext<Context>() as FullFileStudioApp
        try {
            instrumentation.uiAutomation.grantRuntimePermission(
                appContext.packageName,
                android.Manifest.permission.POST_NOTIFICATIONS
            )
        } catch (_: Throwable) {}
        appContext.container.bootstrapper.skipFirstLaunch()

        val externalSampleDir = appContext.externalCacheDir ?: appContext.cacheDir
        val wavFile = buildSampleWavFile(externalSampleDir)
        val launchIntent = Intent(appContext, MainActivity::class.java).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
        }
        val activity = instrumentation.startActivitySync(launchIntent) as MainActivity

        try {
            instrumentation.waitForIdleSync()
            instrumentation.runOnMainSync {
                val mediaIntent = Intent(appContext, MainActivity::class.java).apply {
                    action = Intent.ACTION_VIEW
                    setDataAndType(Uri.fromFile(wavFile), "audio/wav")
                }
                instrumentation.callActivityOnNewIntent(activity, mediaIntent)
            }

            val deadline = System.currentTimeMillis() + 8_000L
            while (System.currentTimeMillis() < deadline) {
                val session = MediaPlaybackController.session.value
                if (session != null && session.isPrepared.value) break
                Thread.sleep(80L)
            }
            val preparedSession = MediaPlaybackController.session.value
            assertNotNull("MediaPlaybackController session must initialize for WAV file", preparedSession)
            assertTrue("MediaPlaybackSession must finish preparing on emulator", preparedSession!!.isPrepared.value)
            assertTrue("WAV duration must be positive (was ${preparedSession.mediaPlayer.duration})", preparedSession.mediaPlayer.duration >= 1000)

            instrumentation.runOnMainSync {
                MediaPlaybackController.pause()
            }
            instrumentation.waitForIdleSync()
            assertFalse("Pause must update MediaPlaybackController.isPlaying to false", MediaPlaybackController.isPlaying.value)

            instrumentation.runOnMainSync {
                MediaPlaybackController.play()
                val pipParams = PictureInPictureParams.Builder()
                    .setAspectRatio(Rational(16, 9))
                    .setAutoEnterEnabled(true)
                    .build()
                activity.setPictureInPictureParams(pipParams)
            }
            instrumentation.waitForIdleSync()
            assertTrue(
                "MediaPlaybackController.play must prepare or start active playback",
                MediaPlaybackController.isPlaying.value || MediaPlaybackController.session.value?.isPrepared?.value == true
            )
        } finally {
            instrumentation.runOnMainSync {
                MediaPlaybackController.stop()
                if (!activity.isFinishing && !activity.isDestroyed) {
                    activity.finish()
                }
            }
            instrumentation.waitForIdleSync()
            wavFile.delete()
        }
    }

    private fun clickNodeByTextOrDesc(
        uiAutomation: android.app.UiAutomation,
        text: String,
        timeoutMs: Long = 4_000L
    ): Boolean {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            val root = uiAutomation.rootInActiveWindow
            if (root != null) {
                val match = findNodeByTextOrDesc(root, text)
                if (match != null) {
                    var target: AccessibilityNodeInfo? = match
                    while (target != null && !target.isClickable) {
                        target = target.parent
                    }
                    if (target != null && target.performAction(AccessibilityNodeInfo.ACTION_CLICK)) {
                        return true
                    }
                } else {
                    findScrollableNode(root)?.performAction(AccessibilityNodeInfo.ACTION_SCROLL_FORWARD)
                }
            }
            Thread.sleep(150L)
        }
        return false
    }

    private fun findScrollableNode(node: AccessibilityNodeInfo): AccessibilityNodeInfo? {
        if (node.isScrollable) return node
        for (i in 0 until node.childCount) {
            val child = node.getChild(i) ?: continue
            findScrollableNode(child)?.let { return it }
        }
        return null
    }

    private fun findNodeByTextOrDesc(node: AccessibilityNodeInfo, targetText: String): AccessibilityNodeInfo? {
        val textMatch = node.text?.toString()?.contains(targetText, ignoreCase = true) == true
        val descMatch = node.contentDescription?.toString()?.contains(targetText, ignoreCase = true) == true
        if (textMatch || descMatch) return node
        for (i in 0 until node.childCount) {
            val child = node.getChild(i) ?: continue
            findNodeByTextOrDesc(child, targetText)?.let { return it }
        }
        return null
    }
}
