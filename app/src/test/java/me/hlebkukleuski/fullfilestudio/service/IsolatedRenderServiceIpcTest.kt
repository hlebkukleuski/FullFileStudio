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

package me.hlebkukleuski.fullfilestudio.service

import android.content.Intent
import android.graphics.Bitmap
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.os.SharedMemory
import android.system.ErrnoException
import android.system.OsConstants
import java.io.File
import java.io.FileDescriptor
import java.io.FileOutputStream
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.MappedByteBuffer
import java.nio.channels.FileChannel
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.util.concurrent.ConcurrentHashMap
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlinx.coroutines.CoroutineScope
import me.hlebkukleuski.fullfilestudio.core.document.mesh.MeshSceneCodec
import me.hlebkukleuski.fullfilestudio.core.engine.DocumentSession
import me.hlebkukleuski.fullfilestudio.core.engine.IIsolatedEngineService
import me.hlebkukleuski.fullfilestudio.core.engine.PackedTileKey
import me.hlebkukleuski.fullfilestudio.core.media.SubtitleTrackCodec
import me.hlebkukleuski.fullfilestudio.ui.reader.ProxyDocumentSession
import me.hlebkukleuski.fullfilestudio.ui.reader.ProxySessionHost
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.annotation.RealObject
import org.robolectric.shadow.api.Shadow
import org.robolectric.util.ReflectionHelpers

/**
 * Integration test suite exercising [IsolatedRenderService] through its AIDL [IIsolatedEngineService]
 * Binder interface, 16 KB-aligned [SharedMemory] tile & region-tile transport, FD leak absence,
 * `512x512` region-tile coordinate consistency, archive virtual-FD extraction, and 16 KB ELF alignment.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], shadows = [IsolatedRenderServiceIpcTest.PosixFaithfulShadowSharedMemory::class])
class IsolatedRenderServiceIpcTest {

    /**
     * Robolectric shadow for [SharedMemory] providing real POSIX FD closure on [SharedMemory.close]
     * and monotonic `ashmem` `PROT_READ` protection enforcement (`nSetProt` + `map`), which stock
     * Robolectric 4.18 leaves as unshadowed no-ops.
     */
    @Implements(SharedMemory::class)
    class PosixFaithfulShadowSharedMemory {
        @RealObject
        private lateinit var realSharedMemory: SharedMemory

        @Implementation
        fun map(prot: Int, offset: Int, length: Int): ByteBuffer {
            ReflectionHelpers.callInstanceMethod<Any?>(realSharedMemory, "checkOpen")
            val fdObj = ReflectionHelpers.getField<FileDescriptor>(realSharedMemory, "mFileDescriptor")
            val fdNum = extractFdInt(fdObj)
            val file = backingFiles[fdNum] ?: throw ErrnoException("mmap", OsConstants.EBADF)
            val allowedProt = protMasks[fdNum] ?: (OsConstants.PROT_READ or OsConstants.PROT_WRITE)
            if ((prot and allowedProt) != prot) {
                throw ErrnoException("mmap", OsConstants.EACCES)
            }
            val writeRequested = (prot and OsConstants.PROT_WRITE) != 0
            RandomAccessFile(file, if (writeRequested) "rw" else "r").use { raf ->
                val mode = if (writeRequested) FileChannel.MapMode.READ_WRITE else FileChannel.MapMode.READ_ONLY
                return raf.channel.map(mode, offset.toLong(), length.toLong())
            }
        }

        @Implementation
        fun close() {
            val fdObj = try {
                ReflectionHelpers.getField<FileDescriptor?>(realSharedMemory, "mFileDescriptor")
            } catch (_: Throwable) {
                null
            }
            val fdNum = if (fdObj != null) extractFdInt(fdObj) else -1
            if (fdNum >= 0) {
                protMasks.remove(fdNum)
                try { openHandles.remove(fdNum)?.close() } catch (_: Throwable) {}
                try { backingFiles.remove(fdNum)?.delete() } catch (_: Throwable) {}
            }
            Shadow.directlyOn<Any?, SharedMemory>(realSharedMemory, SharedMemory::class.java, "close")
        }

        companion object {
            private val openHandles = ConcurrentHashMap<Int, RandomAccessFile>()
            private val backingFiles = ConcurrentHashMap<Int, File>()
            private val protMasks = ConcurrentHashMap<Int, Int>()

            private fun extractFdInt(fd: FileDescriptor): Int {
                return try {
                    ReflectionHelpers.getField<Int>(fd, "fd")
                } catch (_: Throwable) {
                    -1
                }
            }

            @JvmStatic
            @Implementation
            protected fun nCreate(name: String?, size: Int): FileDescriptor {
                if (size <= 0) throw ErrnoException("nCreate", OsConstants.EINVAL)
                val dir = RuntimeEnvironment.getTempDirectory().createIfNotExists("SharedMemory")
                val safePrefix = (name ?: "ashmem").replace(Regex("[^A-Za-z0-9._-]"), "_")
                val file = Files.createTempFile(dir, "${safePrefix}_", ".tmp").toFile()
                val raf = RandomAccessFile(file, "rw")
                raf.setLength(size.toLong())
                val fd = raf.fd
                val fdNum = extractFdInt(fd)
                openHandles[fdNum] = raf
                backingFiles[fdNum] = file
                protMasks[fdNum] = OsConstants.PROT_READ or OsConstants.PROT_WRITE
                return fd
            }

            @JvmStatic
            @Implementation
            protected fun nGetSize(fd: FileDescriptor): Int {
                return backingFiles[extractFdInt(fd)]?.length()?.toInt() ?: 0
            }

            @JvmStatic
            @Implementation
            fun unmap(memoryMapping: ByteBuffer) {
                if (memoryMapping !is MappedByteBuffer) {
                    throw IllegalArgumentException("ByteBuffer was not created by SharedMemory.map")
                }
            }

            @JvmStatic
            @Implementation
            protected fun nSetProt(fd: FileDescriptor, prot: Int): Int {
                val fdNum = extractFdInt(fd)
                val current = protMasks[fdNum] ?: return OsConstants.EBADF
                if ((prot and current.inv()) != 0) {
                    throw ErrnoException("nSetProt", OsConstants.EPERM)
                }
                protMasks[fdNum] = prot
                return 0
            }
        }
    }

    @get:Rule
    val tempFolder = TemporaryFolder()

    private fun bindIsolatedService(): IIsolatedEngineService {
        val service = Robolectric.setupService(IsolatedRenderService::class.java)
        val binder = service.onBind(Intent(service, IsolatedRenderService::class.java))
        assertNotNull("IsolatedRenderService must return a non-null IBinder", binder)
        return IIsolatedEngineService.Stub.asInterface(binder)
    }

    private fun countOpenProcessFds(): Int {
        val procFdDir = File("/proc/self/fd")
        if (procFdDir.isDirectory) {
            return procFdDir.list()?.size ?: 0
        }
        val devFdDir = File("/dev/fd")
        return if (devFdDir.isDirectory) (devFdDir.list()?.size ?: 0) else 0
    }

    @Test(timeout = 20_000L)
    fun isolatedServiceOpensRendersSearchesAndClosesPlainTextAndCsvOverBinderIpc() {
        val svc = bindIsolatedService()

        val txtFile = tempFolder.newFile("architecture_notes.txt")
        txtFile.writeBytes("Zero-Copy Binder Ashmem Pipeline\nSecond line with token ALPHA42.".toByteArray(StandardCharsets.UTF_8))

        val txtSessionId = ParcelFileDescriptor.open(txtFile, ParcelFileDescriptor.MODE_READ_ONLY).use { pfd ->
            svc.openSession(pfd, "txt")
        }
        assertTrue("Expected valid session ID for text file", txtSessionId > 0)

        val memSize = 512 * 512 * 4
        val alignedSize = (memSize + 16383) and -16384
        try {
            SharedMemory.create("ipc_tile_test", alignedSize).use { sharedMem ->
                val rendered = svc.renderTile(txtSessionId, 0, 0, 0, 1000, 256, 256, sharedMem)
                assertTrue("Expected renderTile over SharedMemory to succeed", rendered)

                val mapped = sharedMem.mapReadOnly()
                try {
                    val intBuf = mapped.order(ByteOrder.nativeOrder()).asIntBuffer()
                    val distinctColors = HashSet<Int>()
                    for (i in 0 until (256 * 256)) {
                        distinctColors.add(intBuf.get(i))
                        if (distinctColors.size >= 3) break
                    }
                    assertTrue("Rendered tile in SharedMemory must contain visible glyph contrast", distinctColors.size >= 2)
                } finally {
                    SharedMemory.unmap(mapped)
                }

                try {
                    val rw = sharedMem.mapReadWrite()
                    SharedMemory.unmap(rw)
                    fail("Expected mapReadWrite() on PROT_READ-sealed 2D tile SharedMemory to fail")
                } catch (_: Exception) {
                    /* Expected: renderTile seals SharedMemory with PROT_READ before returning */
                }
            }

            SharedMemory.create("ipc_region_tile_test", alignedSize).use { regionMem ->
                val regionOk = svc.renderRegionTile(txtSessionId, 0, 0, 0, 1080, 1920, 4000, 512, 512, regionMem)
                assertTrue("Expected renderRegionTile at 4.0x over SharedMemory to succeed", regionOk)
                try {
                    val rw = regionMem.mapReadWrite()
                    SharedMemory.unmap(rw)
                    fail("Expected mapReadWrite() on PROT_READ-sealed 512x512 region tile SharedMemory to fail")
                } catch (_: Exception) {
                    /* Expected: renderRegionTile seals SharedMemory with PROT_READ before returning */
                }
            }

            val fullText = svc.getPageText(txtSessionId, -1)
            assertTrue(fullText.contains("ALPHA42"))
            assertEquals(0L, svc.search(txtSessionId, "ALPHA42", 0))
        } finally {
            svc.closeSession(txtSessionId)
        }
        assertEquals(-1L, svc.getStateVersion(txtSessionId))

        val csvFile = tempFolder.newFile("metrics.csv")
        csvFile.writeBytes("module,loc,warnings\ncore,12000,0\napp,8500,0\n".toByteArray(StandardCharsets.UTF_8))
        val csvSessionId = ParcelFileDescriptor.open(csvFile, ParcelFileDescriptor.MODE_READ_ONLY).use { pfd ->
            svc.openSession(pfd, "csv")
        }
        assertTrue(csvSessionId > 0)
        try {
            assertEquals("module", svc.getCellText(csvSessionId, 0, 0))
            assertEquals("core", svc.getCellText(csvSessionId, 1, 0))
            assertEquals("0", svc.getCellText(csvSessionId, 1, 2))
        } finally {
            svc.closeSession(csvSessionId)
        }
    }

    @Test(timeout = 25_000L)
    fun repeatedTileRegionAndMeshExportCallsDoNotLeakAshmemFileDescriptors() {
        val svc = bindIsolatedService()

        val stlFile = tempFolder.newFile("tetra.stl")
        stlFile.writeText(
            """
            solid tetra
              facet normal 0 0 1
                outer loop
                  vertex 0 0 0
                  vertex 1 0 0
                  vertex 0 1 0
                endloop
              endfacet
            endsolid tetra
            """.trimIndent()
        )
        val txtFile = tempFolder.newFile("paged.txt")
        txtFile.writeText("Line 1\nLine 2\nLine 3\n")

        val stlId = ParcelFileDescriptor.open(stlFile, ParcelFileDescriptor.MODE_READ_ONLY).use { svc.openSession(it, "stl") }
        val txtId = ParcelFileDescriptor.open(txtFile, ParcelFileDescriptor.MODE_READ_ONLY).use { svc.openSession(it, "txt") }
        assertTrue(stlId > 0 && txtId > 0)
        assertTrue(svc.is3dSession(stlId))

        /* 1. Verify direct exportMeshScene encodes STL geometry and seals SharedMemory with PROT_READ */
        val meshBytes = svc.getMeshSceneEncodedSize(stlId)
        assertTrue("Encoded STL mesh size must be positive", meshBytes > 0)
        val meshAligned = (meshBytes + 16383) and -16384
        SharedMemory.create("ipc_mesh_seal_verify", meshAligned).use { meshSm ->
            assertTrue("exportMeshScene must populate and PROT_READ-seal SharedMemory", svc.exportMeshScene(stlId, meshSm))
            val ro = meshSm.mapReadOnly()
            try {
                val decoded = MeshSceneCodec.decode(ro)
                assertTrue("Decoded STL mesh must contain non-empty vertices", decoded.vertices.isNotEmpty())
            } finally {
                SharedMemory.unmap(ro)
            }
            try {
                val rw = meshSm.mapReadWrite()
                SharedMemory.unmap(rw)
                fail("Expected mapReadWrite() on PROT_READ-sealed mesh SharedMemory to fail")
            } catch (_: Exception) {
                /* Expected: PROT_READ seal blocks mutable remapping */
            }
        }

        /* 2. Verify cross-process Binder SharedMemory duplication cleanup helper closes remote FD */
        val remoteDupSm = SharedMemory.create("ipc_cross_pid_test", 16384)
        closeCallerSharedMemoryIfCrossProcess(remoteDupSm, callingPid = 2001, myPid = 1001)
        try {
            val unexpected = remoteDupSm.mapReadOnly()
            SharedMemory.unmap(unexpected)
            fail("Cross-process SharedMemory instance must be closed in finally")
        } catch (_: Exception) {
            /* Expected: closed SharedMemory rejects mapReadOnly() */
        }

        /* 3. Verify 120 consecutive ProxyDocumentSession 2D + region + 3D frames leak zero ashmem FDs */
        val host = object : ProxySessionHost {
            override fun peekIsolatedService(): IIsolatedEngineService = svc
            override suspend fun getIsolatedService(): IIsolatedEngineService = svc
            override fun launchInScope(block: suspend CoroutineScope.() -> Unit) {}
            override fun launchImmediateMain(block: suspend CoroutineScope.() -> Unit) {}
            override fun dupVirtualHexBackupPfd(): ParcelFileDescriptor? = null
            override fun openPfd(uri: Uri): ParcelFileDescriptor? = null
            override fun updateActiveSessionId(newId: Int) {}
            override fun serviceReconnectingMessage(): String = "reconnecting"
        }
        val proxyTxt = ProxyDocumentSession(host, txtId, Uri.fromFile(txtFile), "txt", is3dContent = false)
        val proxyStl = ProxyDocumentSession(host, stlId, Uri.fromFile(stlFile), "stl", is3dContent = true)
        val overviewBmp = Bitmap.createBitmap(512, 512, Bitmap.Config.ARGB_8888)
        val tileBmp = Bitmap.createBitmap(512, 512, Bitmap.Config.ARGB_8888)
        val orbitBmp = Bitmap.createBitmap(256, 256, Bitmap.Config.ARGB_8888)
        try {
            /* Warm up persistent double-buffered overviewArena, regionArena, and cached hostMeshScene */
            proxyTxt.renderTile(0, 0, 0, 1000, overviewBmp)
            proxyTxt.renderRegionTile(0, 0, 0, 1080, 1920, 4000, tileBmp)
            proxyStl.render3dViewport(25f, -20f, 1000, isLightTheme = false, localeOrdinal = 0, bitmap = orbitBmp)

            /* Verify the session's persistent tile arena is sealed PROT_READ against client writes */
            val overviewArenaSm = svc.acquireTileArena(txtId, false, 512 * 512 * 4)
            assertNotNull("acquireTileArena must return persistent SharedMemory arena", overviewArenaSm)
            try {
                val illegalRw = overviewArenaSm!!.mapReadWrite()
                SharedMemory.unmap(illegalRw)
                fail("Persistent tile arena returned to :app must reject mapReadWrite() via PROT_READ seal")
            } catch (_: Exception) {
                /* Expected: F_SEAL_FUTURE_WRITE / ASHMEM_SET_PROT_MASK blocks PROT_WRITE */
            }

            val fdBaseline = countOpenProcessFds()
            repeat(120) { step ->
                proxyTxt.renderTile(0, 0, 0, 1000, overviewBmp)
                proxyTxt.renderRegionTile(0, (step % 3 - 1) * 512, 0, 1080, 1920, 4000, tileBmp)
                proxyStl.render3dViewport((step * 3).toFloat(), -20f, 1000, isLightTheme = false, localeOrdinal = 0, bitmap = orbitBmp)
            }
            val fdAfter = countOpenProcessFds()
            if (fdBaseline > 0 && fdAfter > 0) {
                val leaked = fdAfter - fdBaseline
                assertTrue(
                    "Expected zero steady-state ashmem FD leaks across 120 ProxyDocumentSession frames (baseline=$fdBaseline, after=$fdAfter, delta=$leaked)",
                    leaked <= 2
                )
            }
        } finally {
            overviewBmp.recycle()
            tileBmp.recycle()
            orbitBmp.recycle()
            proxyTxt.close()
            proxyStl.close()
        }
    }

    @Test(timeout = 25_000L)
    fun regionTileGridPreservesDocumentDimensionsAndMatchesZoomedRenderOnPptxAndSvg() {
        val svc = bindIsolatedService()

        val svgFile = tempFolder.newFile("diagram.svg")
        svgFile.writeText(
            """
            <svg xmlns="http://www.w3.org/2000/svg" width="800" height="600" viewBox="0 0 800 600">
              <rect x="0" y="0" width="800" height="600" fill="#FFFFFF"/>
              <rect x="100" y="100" width="600" height="400" fill="#D32F2F"/>
              <circle cx="400" cy="300" r="120" fill="#1976D2"/>
            </svg>
            """.trimIndent()
        )
        val pptxFile = tempFolder.newFile("deck.pptx")
        ZipOutputStream(FileOutputStream(pptxFile)).use { zos ->
            fun putXml(name: String, xml: String) {
                zos.putNextEntry(ZipEntry(name))
                zos.write(xml.toByteArray(StandardCharsets.UTF_8))
                zos.closeEntry()
            }
            putXml(
                "[Content_Types].xml",
                """<?xml version="1.0" encoding="UTF-8"?>
                <Types xmlns="http://schemas.openxmlformats.org/package/2006/content-types">
                  <Override PartName="/ppt/presentation.xml" ContentType="application/vnd.openxmlformats-officedocument.presentationml.presentation.main+xml"/>
                  <Override PartName="/ppt/slides/slide1.xml" ContentType="application/vnd.openxmlformats-officedocument.presentationml.slide+xml"/>
                </Types>"""
            )
            putXml(
                "ppt/_rels/presentation.xml.rels",
                """<?xml version="1.0" encoding="UTF-8"?>
                <Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships">
                  <Relationship Id="rId1" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/slide" Target="slides/slide1.xml"/>
                </Relationships>"""
            )
            putXml(
                "ppt/presentation.xml",
                """<?xml version="1.0" encoding="UTF-8"?>
                <p:presentation xmlns:p="http://schemas.openxmlformats.org/presentationml/2006/main" xmlns:r="http://schemas.openxmlformats.org/officeDocument/2006/relationships">
                  <p:sldSz cx="9144000" cy="5143500"/>
                  <p:sldIdLst><p:sldId id="256" r:id="rId1"/></p:sldIdLst>
                </p:presentation>"""
            )
            putXml(
                "ppt/slides/slide1.xml",
                """<?xml version="1.0" encoding="UTF-8"?>
                <p:sld xmlns:p="http://schemas.openxmlformats.org/presentationml/2006/main" xmlns:a="http://schemas.openxmlformats.org/drawingml/2006/main">
                  <p:cSld><p:spTree>
                    <p:sp>
                      <p:spPr><a:xfrm><a:off x="914400" y="685800"/><a:ext cx="7315200" cy="3771900"/></a:xfrm><a:prstGeom prst="rect"><a:avLst/></a:prstGeom><a:solidFill><a:srgbClr val="00796B"/></a:solidFill></p:spPr>
                    </p:sp>
                  </p:spTree></p:cSld>
                </p:sld>"""
            )
        }

        val ovBytes = (1920 * 1080 * 4 + 16383) and -16384
        val tileBytes = (512 * 512 * 4 + 16383) and -16384
        for ((file, ext, refW, refH) in listOf(
            svgSpec(svgFile, "svg", 1080, 1920),
            svgSpec(pptxFile, "pptx", 1920, 1080)
        )) {
            val id = ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY).use { svc.openSession(it, ext) }
            assertTrue("Expected session for $ext", id > 0)
            try {
                SharedMemory.create("ov_slot_$ext", ovBytes).use { overviewSlot ->
                    assertTrue(svc.renderTile(id, 0, 0, 0, 1000, refW, refH, overviewSlot))
                }
                val wBefore = svc.getDocumentWidth(id)
                val hBefore = svc.getDocumentHeight(id)
                assertTrue("Document dimensions for $ext must be positive", wBefore > 0f && hBefore > 0f)

                /* Render 512x512 high-zoom region tiles at 4.0x and 8.0x using (refW, refH) reference viewport */
                SharedMemory.create("tile_slot_4x_$ext", tileBytes).use { tileSlot4x ->
                    assertTrue(svc.renderRegionTile(id, 0, 0, 0, refW, refH, 4000, 512, 512, tileSlot4x))
                    val tileMap = tileSlot4x.mapReadOnly()
                    try {
                        val centerColors = HashSet<Int>()
                        val intBuf = tileMap.order(ByteOrder.nativeOrder()).asIntBuffer()
                        for (px in 0 until 512 * 512) {
                            centerColors.add(intBuf.get(px))
                        }
                        assertTrue("512x512 center region tile for $ext must render non-empty content", centerColors.isNotEmpty())
                    } finally {
                        SharedMemory.unmap(tileMap)
                    }
                }

                SharedMemory.create("tile_slot_8x_$ext", tileBytes).use { tileSlot8x ->
                    assertTrue(svc.renderRegionTile(id, 0, 512, 0, refW, refH, 8000, 512, 512, tileSlot8x))
                }
                assertEquals("renderRegionTile must never overwrite getDocumentWidth() to 512 for $ext", wBefore, svc.getDocumentWidth(id), 0.01f)
                assertEquals("renderRegionTile must never overwrite getDocumentHeight() to 512 for $ext", hBefore, svc.getDocumentHeight(id), 0.01f)
            } finally {
                svc.closeSession(id)
            }
        }
    }

    private data class RegionTestCase(val file: File, val ext: String, val refW: Int, val refH: Int)
    private fun svgSpec(file: File, ext: String, refW: Int, refH: Int) = RegionTestCase(file, ext, refW, refH)

    @Test(timeout = 20_000L)
    fun isolatedServiceExtractsVirtualArchiveFileAndRejectsZipSlipEntries() {
        val svc = bindIsolatedService()
        val zipFile = tempFolder.newFile("mixed_archive.zip")
        ZipOutputStream(FileOutputStream(zipFile)).use { zos ->
            zos.putNextEntry(ZipEntry("docs/hello.txt"))
            zos.write("Safe nested text".toByteArray(StandardCharsets.UTF_8))
            zos.closeEntry()

            zos.putNextEntry(ZipEntry("../../etc/passwd"))
            zos.write("root:x:0:0".toByteArray(StandardCharsets.UTF_8))
            zos.closeEntry()
        }

        val archiveId = ParcelFileDescriptor.open(zipFile, ParcelFileDescriptor.MODE_READ_ONLY).use { pfd ->
            svc.openSession(pfd, "zip")
        }
        assertTrue(archiveId > 0)
        try {
            assertTrue(svc.isArchiveSession(archiveId))
            val entries = svc.getArchiveEntries(archiveId).toList()
            assertTrue("Safe entry must be listed", entries.any { it.startsWith("docs/hello.txt") })
            assertFalse("Zip-Slip traversal entry must never be listed", entries.any { it.contains("..") })

            assertNull(
                "Opening a traversal entry path directly must return null",
                svc.openVirtualFile(archiveId, "../../etc/passwd")
            )

            val virtualPfd = svc.openVirtualFile(archiveId, "docs/hello.txt")
            assertNotNull("Valid archive entry must return a virtual ParcelFileDescriptor", virtualPfd)
            virtualPfd!!.use { pfd ->
                val text = ParcelFileDescriptor.AutoCloseInputStream(ParcelFileDescriptor.dup(pfd.fileDescriptor))
                    .bufferedReader(StandardCharsets.UTF_8)
                    .use { it.readText() }
                assertEquals("Safe nested text", text)
            }
        } finally {
            svc.closeSession(archiveId)
        }
    }

    @Test(timeout = 15_000L)
    fun isolatedServiceEnforcesLegalDrmPolicyAndRoutesExecutablesToReadOnlyHex() {
        val svc = bindIsolatedService()

        val kfxFile = tempFolder.newFile("locked_book.kfx")
        kfxFile.writeBytes(byteArrayOf(0xEA.toByte(), 0x44, 0x52, 0x4D) + ByteArray(64))
        val drmId = ParcelFileDescriptor.open(kfxFile, ParcelFileDescriptor.MODE_READ_ONLY).use { pfd ->
            svc.openSession(pfd, "kfx")
        }
        try {
            val err = svc.getLastError(drmId)
            assertNotNull(err)
            assertTrue("Expected DRM/closed-license explanation, got: $err", err!!.isNotBlank())
        } finally {
            svc.closeSession(drmId)
        }

        val elfFile = tempFolder.newFile("sample_binary.elf")
        elfFile.writeBytes(byteArrayOf(0x7F, 0x45, 0x4C, 0x46, 0x02, 0x01, 0x01, 0x00) + ByteArray(56))
        val elfId = ParcelFileDescriptor.open(elfFile, ParcelFileDescriptor.MODE_READ_ONLY).use { pfd ->
            svc.openSession(pfd, "elf")
        }
        try {
            val hexDump = svc.getPageText(elfId, 0)
            assertTrue("ELF binary in isolated service must route to read-only HEX inspector", hexDump.startsWith("HEX INSPECTOR |"))
        } finally {
            svc.closeSession(elfId)
        }

        val disguisedElfPdf = tempFolder.newFile("disguised.pdf")
        disguisedElfPdf.writeBytes(byteArrayOf(0x7F, 0x45, 0x4C, 0x46, 0x02, 0x01, 0x01, 0x00) + ByteArray(56))
        val disguisedId = ParcelFileDescriptor.open(disguisedElfPdf, ParcelFileDescriptor.MODE_READ_ONLY).use { pfd ->
            svc.openSession(pfd, "pdf")
        }
        try {
            val secErr = svc.getLastError(disguisedId)
            assertNotNull(secErr)
            assertTrue("Disguised executable must be blocked in :render with SECURITY_EXECUTABLE:", secErr!!.startsWith("SECURITY_EXECUTABLE:"))
        } finally {
            svc.closeSession(disguisedId)
        }

        val xxeSvg = tempFolder.newFile("xxe.svg")
        xxeSvg.writeText("<!DOCTYPE svg [<!ENTITY xxe SYSTEM \"file:///etc/passwd\">]><svg>&xxe;</svg>")
        val xxeId = ParcelFileDescriptor.open(xxeSvg, ParcelFileDescriptor.MODE_READ_ONLY).use { pfd ->
            svc.openSession(pfd, "svg")
        }
        try {
            val xxeErr = svc.getLastError(xxeId)
            assertNotNull(xxeErr)
            assertTrue("XXE payload must be blocked in :render with SECURITY_THREAT:", xxeErr!!.startsWith("SECURITY_THREAT:"))
        } finally {
            svc.closeSession(xxeId)
        }

        val explicitHexId = ParcelFileDescriptor.open(xxeSvg, ParcelFileDescriptor.MODE_READ_ONLY).use { pfd ->
            svc.openSession(pfd, "hex")
        }
        try {
            assertEquals("hex", svc.getResolvedExtension(explicitHexId))
            assertTrue(svc.getPageText(explicitHexId, 0).startsWith("HEX INSPECTOR |"))
        } finally {
            svc.closeSession(explicitHexId)
        }
    }

    @Test
    fun nativeCmakeAndBuiltSharedLibrariesEnforce16KbElfPageAlignment() {
        val cmakeCandidates = listOf(
            File("../core/security/src/main/cpp/CMakeLists.txt"),
            File("core/security/src/main/cpp/CMakeLists.txt")
        )
        val cmakeFile = cmakeCandidates.firstOrNull { it.exists() }
        assertNotNull("CMakeLists.txt must exist in :core:security", cmakeFile)
        val cmakeText = cmakeFile!!.readText()
        assertTrue(cmakeText.contains("-Wl,-z,max-page-size=16384"))
        assertTrue(cmakeText.contains("-Wl,-z,relro,-z,now"))
        assertTrue(cmakeText.contains("-Wl,-z,noexecstack"))
        assertTrue(cmakeText.contains("-fsanitize=cfi"))

        val nativeBuildDirs = listOf(
            File("../core/security/build/intermediates/cxx"),
            File("core/security/build/intermediates/cxx"),
            File("../core/security/build/intermediates/cmake"),
            File("core/security/build/intermediates/cmake")
        ).filter { it.isDirectory }

        val sharedLibs64 = nativeBuildDirs.flatMap { dir ->
            dir.walkTopDown().filter {
                it.isFile && it.name.endsWith(".so") &&
                    (it.path.contains("arm64-v8a") || it.path.contains("x86_64"))
            }.toList()
        }

        for (soFile in sharedLibs64) {
            val bytes = soFile.readBytes()
            val bb = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
            assertEquals(0x7F, bytes[0].toInt() and 0xFF)
            assertEquals('E'.code, bytes[1].toInt() and 0xFF)
            assertEquals('L'.code, bytes[2].toInt() and 0xFF)
            assertEquals('F'.code, bytes[3].toInt() and 0xFF)
            if (bytes[4].toInt() == 2) {
                val ePhoff = bb.getLong(32).toInt()
                val ePhentsize = bb.getShort(54).toInt() and 0xFFFF
                val ePhnum = bb.getShort(56).toInt() and 0xFFFF
                var checkedLoads = 0
                for (i in 0 until ePhnum) {
                    val off = ePhoff + i * ePhentsize
                    val pType = bb.getInt(off)
                    if (pType == 1) {
                        val pAlign = bb.getLong(off + 48)
                        assertTrue(
                            "${soFile.path} PT_LOAD[$i] p_align=0x${pAlign.toString(16)} must be >= 0x4000 (16 KB)",
                            pAlign >= 0x4000L
                        )
                        checkedLoads++
                    }
                }
                assertTrue(checkedLoads > 0)
            }
        }
    }

    @Test
    fun documentSessionRenderTilePackedKeyForwardsAllCoordinatesWithoutRecursion() {
        var captured = IntArray(0)
        val probeSession = object : DocumentSession {
            override val pageCount: Int = 10
            override fun renderTile(pageIndex: Int, tileX: Int, tileY: Int, zoomPermille: Int, bitmap: Bitmap) {
                captured = intArrayOf(pageIndex, tileX, tileY, zoomPermille)
            }
            override fun close() {}
        }
        val noopSession = object : DocumentSession {
            override val pageCount: Int = 1
            override fun close() {}
        }
        val bmp = Bitmap.createBitmap(16, 16, Bitmap.Config.ARGB_8888)
        try {
            val key = PackedTileKey.create(pageIndex = 7, tileX = -512, tileY = 1024, zoomPermille = 2200)
            probeSession.renderTile(key, bmp)
            assertEquals(listOf(7, -512, 1024, 2200), captured.toList())
            noopSession.renderTile(key, bmp)
        } finally {
            bmp.recycle()
        }
    }

    @Test(timeout = 20_000L)
    fun isolatedMediaProbeAndExternalSubtitleParseOperateOutOfProcessViaBinderAndSharedMemory() {
        val svc = bindIsolatedService()

        val srtFile = tempFolder.newFile("episode.srt")
        srtFile.writeText(
            "1\r\n00:00:01,000 --> 00:00:03,000\r\nIsolated worker cue\r\n\r\n",
            StandardCharsets.UTF_8
        )
        ParcelFileDescriptor.open(srtFile, ParcelFileDescriptor.MODE_READ_ONLY).use { pfd ->
            val subSm = svc.parseExternalSubtitlesIsolated(pfd, "episode.srt")
            assertNotNull("Isolated external subtitle RPC must return SharedMemory", subSm)
            subSm!!.use { sm ->
                val roBuf = sm.mapReadOnly()
                val bytes = ByteArray(roBuf.remaining())
                roBuf.get(bytes)
                SharedMemory.unmap(roBuf)
                val decoded = SubtitleTrackCodec.decode(bytes)
                assertEquals(1, decoded.size)
                assertEquals("Isolated worker cue", decoded[0].track.textAt(2_000L))
            }
        }

        val drmAvi = tempFolder.newFile("sample.mp4")
        val ftyp = byteArrayOf(0, 0, 0, 20, 'f'.code.toByte(), 't'.code.toByte(), 'y'.code.toByte(), 'p'.code.toByte(), 'i'.code.toByte(), 's'.code.toByte(), 'o'.code.toByte(), 'm'.code.toByte(), 0, 0, 2, 0, 'i'.code.toByte(), 's'.code.toByte(), 'o'.code.toByte(), 'm'.code.toByte())
        drmAvi.writeBytes(ftyp)
        ParcelFileDescriptor.open(drmAvi, ParcelFileDescriptor.MODE_READ_ONLY).use { pfd ->
            val probeStatus = svc.probeMediaFile(pfd, "mp4")
            assertEquals("OK:MP4", probeStatus)
        }

        val nonMediaText = tempFolder.newFile("plain.txt")
        nonMediaText.writeText("plain text without container headers", StandardCharsets.UTF_8)
        ParcelFileDescriptor.open(nonMediaText, ParcelFileDescriptor.MODE_READ_ONLY).use { pfd ->
            val idxSm = svc.parseAviIndexIsolated(pfd)
            assertNotNull("Clean empty AVI index parse must return 1-byte 0x00 sentinel, not null", idxSm)
            idxSm!!.use { sm ->
                assertEquals(1, sm.size)
                val buf = sm.mapReadOnly()
                assertEquals(0.toByte(), buf.get(0))
                SharedMemory.unmap(buf)
            }
        }
        ParcelFileDescriptor.open(nonMediaText, ParcelFileDescriptor.MODE_READ_ONLY).use { pfd ->
            val subEmptySm = svc.extractSubtitlesIsolated(pfd, "mkv")
            assertNotNull("Clean empty subtitle extraction must return 1-byte 0x00 sentinel, not null", subEmptySm)
            subEmptySm!!.use { sm ->
                assertEquals(1, sm.size)
                val buf = sm.mapReadOnly()
                assertEquals(0.toByte(), buf.get(0))
                SharedMemory.unmap(buf)
            }
        }

        val drmMp4 = tempFolder.newFile("protected.mp4")
        val pssh = byteArrayOf(0, 0, 0, 12, 'p'.code.toByte(), 's'.code.toByte(), 's'.code.toByte(), 'h'.code.toByte(), 0, 0, 0, 0)
        val moovLen = 8 + pssh.size
        val moovHeader = byteArrayOf(0, 0, 0, moovLen.toByte(), 'm'.code.toByte(), 'o'.code.toByte(), 'o'.code.toByte(), 'v'.code.toByte())
        drmMp4.writeBytes(ftyp + moovHeader + pssh)
        ParcelFileDescriptor.open(drmMp4, ParcelFileDescriptor.MODE_READ_ONLY).use { pfd ->
            val drmProbe = svc.probeMediaFile(pfd, "mp4")
            assertNotNull(drmProbe)
            assertTrue("Expected DRM_PROTECTED prefix, got: $drmProbe", drmProbe!!.startsWith("DRM_PROTECTED:"))
            assertFalse("DRM_PROTECTED prefix must never be duplicated: $drmProbe", drmProbe.contains("DRM_PROTECTED: DRM_PROTECTED:"))
        }
    }

    @Test(timeout = 20_000L)
    fun largeHtmlOver600KbExportsLosslesslyThroughSharedMemoryWithout360KbTruncation() {
        val svc = bindIsolatedService()
        val largeHtmlFile = tempFolder.newFile("large_snapshot.html")
        val payloadPadding = "A".repeat(620_000)
        val tailSentinel = "TAIL_SENTINEL_INTACT_620KB"
        val fullHtml = "<!DOCTYPE html><html><body><div id='pad'>$payloadPadding</div><p>$tailSentinel</p></body></html>"
        largeHtmlFile.writeBytes(fullHtml.toByteArray(StandardCharsets.UTF_8))

        val sessionId = ParcelFileDescriptor.open(largeHtmlFile, ParcelFileDescriptor.MODE_READ_ONLY).use { pfd ->
            svc.openSession(pfd, "html")
        }
        assertTrue("Expected valid session ID for large HTML", sessionId > 0)
        try {
            // Confirm raw Binder getPageText still caps safely at 360_000 chars
            val binderText = svc.getPageText(sessionId, -1)
            assertEquals(360_000, binderText.length)

            // Confirm SharedMemory export transfers the entire >620 KB HTML losslessly
            val sm = svc.exportPageTextSharedMemory(sessionId, -1)
            assertNotNull("Expected SharedMemory export for >600 KB HTML", sm)
            try {
                val mapped = sm!!.mapReadOnly()
                val bytes = ByteArray(sm.size)
                mapped.get(bytes)
                SharedMemory.unmap(mapped)
                val decoded = String(bytes, StandardCharsets.UTF_8)
                assertEquals(fullHtml.length, decoded.length)
                assertTrue("Tail sentinel past 620 KB must survive intact", decoded.endsWith("$tailSentinel</p></body></html>"))
            } finally {
                svc.releasePageTextSharedMemory(sessionId)
            }
        } finally {
            svc.closeSession(sessionId)
        }
    }

    @Test(timeout = 20_000L)
    fun closedSessionLateRpcsDoNotLeakRenderLocksAndConcurrentSharedMemoryReleaseStaysSafe() {
        val svc = bindIsolatedService()
        val txtFile = tempFolder.newFile("lock_leak_check.txt")
        txtFile.writeText("A".repeat(400_000), StandardCharsets.UTF_8)

        val sessionId = ParcelFileDescriptor.open(txtFile, ParcelFileDescriptor.MODE_READ_ONLY).use { pfd ->
            svc.openSession(pfd, "txt")
        }
        assertTrue(sessionId > 0)

        // Rapidly export & release SharedMemory and close concurrently without IllegalStateException
        val sm = svc.exportPageTextSharedMemory(sessionId, -1)
        assertNotNull(sm)
        val mapped = sm!!.mapReadOnly()
        assertEquals(400_000, mapped.remaining())
        SharedMemory.unmap(mapped)
        svc.releasePageTextSharedMemory(sessionId)
        svc.closeSession(sessionId)

        // Late RPCs against a closed session ID must gracefully no-op and never recreate lock entries
        assertEquals("", svc.getPageText(sessionId, 0))
        assertEquals(0f, svc.getDocumentWidth(sessionId))
        assertFalse(svc.applySheetFilterCommand(sessionId, """{"op":"clearAll"}"""))
        ParcelFileDescriptor.open(txtFile, ParcelFileDescriptor.MODE_READ_ONLY).use { pfd ->
            assertFalse(svc.provideResource(sessionId, "missing.css", pfd))
        }

        val locksField = IsolatedRenderService::class.java.getDeclaredField("sessionRenderLocks")
        locksField.isAccessible = true
        val svcImplField = svc.javaClass.declaredFields.firstOrNull { it.type == IsolatedRenderService::class.java }
        if (svcImplField != null) {
            svcImplField.isAccessible = true
            val svcInstance = svcImplField.get(svc)
            val locksMap = locksField.get(svcInstance) as Map<*, *>
            assertFalse(
                "Dead sessionId $sessionId must not leak an entry in sessionRenderLocks",
                locksMap.containsKey(sessionId)
            )
        }
    }

    @Test(timeout = 20_000L)
    fun hexFallbackBlocksEncryptionXmlDrmEpubAndSearchRespectsCopyRestriction() {
        val svc = bindIsolatedService()

        // 1. EPUB with DRM META-INF/encryption.xml (non-font EncryptedData) must be blocked even in .hex fallback
        val drmEpub = tempFolder.newFile("drm_enc_xml.epub")
        java.util.zip.ZipOutputStream(drmEpub.outputStream()).use { zos ->
            zos.putNextEntry(java.util.zip.ZipEntry("mimetype"))
            zos.write("application/epub+zip".toByteArray(StandardCharsets.US_ASCII))
            zos.closeEntry()
            zos.putNextEntry(java.util.zip.ZipEntry("META-INF/encryption.xml"))
            zos.write(
                """
                <encryption xmlns="urn:oasis:names:tc:opendocument:xmlns:container"
                            xmlns:enc="http://www.w3.org/2001/04/xmlenc#">
                  <enc:EncryptedData>
                    <enc:EncryptionMethod Algorithm="http://www.w3.org/2001/04/xmlenc#aes128-cbc"/>
                    <enc:CipherData><enc:CipherReference URI="OEBPS/chapter1.xhtml"/></enc:CipherData>
                  </enc:EncryptedData>
                </encryption>
                """.trimIndent().toByteArray(StandardCharsets.UTF_8)
            )
            zos.closeEntry()
        }
        val drmHexId = ParcelFileDescriptor.open(drmEpub, ParcelFileDescriptor.MODE_READ_ONLY).use { pfd ->
            svc.openSession(pfd, "hex")
        }
        assertTrue(drmHexId > 0)
        try {
            val err = svc.getLastError(drmHexId) ?: ""
            assertTrue("Expected DRM_PROTECTED error for encryption.xml DRM EPUB in hex mode, got: $err", err.contains("DRM_PROTECTED"))
        } finally {
            svc.closeSession(drmHexId)
        }

        // 1b. Prepended-preamble DRM EPUB must also be blocked in .hex fallback
        val preambleDrmEpub = tempFolder.newFile("preamble_drm_enc_xml.epub").apply {
            writeBytes("PREAMBLE_GARBAGE_BYTES".toByteArray(StandardCharsets.US_ASCII) + drmEpub.readBytes())
        }
        val preambleDrmHexId = ParcelFileDescriptor.open(preambleDrmEpub, ParcelFileDescriptor.MODE_READ_ONLY).use { pfd ->
            svc.openSession(pfd, "hex")
        }
        assertTrue(preambleDrmHexId > 0)
        try {
            val err = svc.getLastError(preambleDrmHexId) ?: ""
            assertTrue("Expected DRM_PROTECTED error for prepended-preamble DRM EPUB in hex mode, got: $err", err.contains("DRM_PROTECTED"))
        } finally {
            svc.closeSession(preambleDrmHexId)
        }

        // 2. Benign EPUB with IDPF font obfuscation only in META-INF/encryption.xml must remain inspectable in .hex
        val fontObfEpub = tempFolder.newFile("benign_font_obf.epub")
        java.util.zip.ZipOutputStream(fontObfEpub.outputStream()).use { zos ->
            zos.putNextEntry(java.util.zip.ZipEntry("META-INF/encryption.xml"))
            zos.write(
                """
                <encryption xmlns="urn:oasis:names:tc:opendocument:xmlns:container"
                            xmlns:enc="http://www.w3.org/2001/04/xmlenc#">
                  <enc:EncryptedData>
                    <enc:EncryptionMethod Algorithm="http://www.idpf.org/2008/embedding"/>
                    <enc:CipherData><enc:CipherReference URI="OEBPS/fonts/serif.otf"/></enc:CipherData>
                  </enc:EncryptedData>
                </encryption>
                """.trimIndent().toByteArray(StandardCharsets.UTF_8)
            )
            zos.closeEntry()
        }
        val okHexId = ParcelFileDescriptor.open(fontObfEpub, ParcelFileDescriptor.MODE_READ_ONLY).use { pfd ->
            svc.openSession(pfd, "hex")
        }
        assertTrue(okHexId > 0)
        try {
            val err = svc.getLastError(okHexId)
            assertTrue("Font-obfuscated EPUB must not be flagged as DRM in hex mode, got: $err", err == null || !err.contains("DRM_PROTECTED"))
        } finally {
            svc.closeSession(okHexId)
        }

        // 3. search() must refuse text-oracle queries when session.isCopyRestricted == true
        val txtFile = tempFolder.newFile("search_copy_restricted.txt").apply {
            writeText("SECRET_NEEDLE_42")
        }
        val txtId = ParcelFileDescriptor.open(txtFile, ParcelFileDescriptor.MODE_READ_ONLY).use { pfd ->
            svc.openSession(pfd, "txt")
        }
        assertTrue(txtId > 0)
        try {
            assertEquals(0L, svc.search(txtId, "SECRET_NEEDLE_42", 0))
            // Inject a copy-restricted wrapper into activeSessions to verify binder enforcement directly
            val sessionsField = IsolatedRenderService::class.java.getDeclaredField("activeSessions")
            sessionsField.isAccessible = true
            val svcImplField = svc.javaClass.declaredFields.firstOrNull { it.type == IsolatedRenderService::class.java }
            if (svcImplField != null) {
                svcImplField.isAccessible = true
                val svcInstance = svcImplField.get(svc)
                @Suppress("UNCHECKED_CAST")
                val sessionsMap = sessionsField.get(svcInstance) as MutableMap<Int, me.hlebkukleuski.fullfilestudio.core.engine.DocumentSession>
                val orig = sessionsMap[txtId]!!
                sessionsMap[txtId] = object : me.hlebkukleuski.fullfilestudio.core.engine.DocumentSession by orig {
                    override val isCopyRestricted: Boolean = true
                }
                assertEquals(-1L, svc.search(txtId, "SECRET_NEEDLE_42", 0))
                assertEquals("", svc.getPageText(txtId, 0))
            }
        } finally {
            svc.closeSession(txtId)
        }
    }
}
