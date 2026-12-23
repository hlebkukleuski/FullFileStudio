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

package me.hlebkukleuski.fullfilestudio.ui.viewer

import android.graphics.SurfaceTexture
import android.view.TextureView
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.viewinterop.AndroidView
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicReference
import me.hlebkukleuski.fullfilestudio.core.document.mesh.Gles30MeshRenderer
import me.hlebkukleuski.fullfilestudio.core.document.mesh.Gles30WindowContext
import me.hlebkukleuski.fullfilestudio.core.document.mesh.MeshScene
import me.hlebkukleuski.fullfilestudio.core.document.mesh.MeshSceneRenderer
import me.hlebkukleuski.fullfilestudio.data.settings.AppLanguage
import me.hlebkukleuski.fullfilestudio.ui.theme.LocalAppPalette

private data class Direct3dFrameParams(
    val scene: MeshScene,
    val yawDeg: Float,
    val pitchDeg: Float,
    val panX: Float,
    val panY: Float,
    val isOrtho2d: Boolean,
    val modelColorOverride: Int,
    val zoomPermille: Int,
    val isLight: Boolean,
    val width: Int,
    val height: Int,
    val animTime: Float,
    val animClip: Int
)

/**
 * Zero-copy GLES 3.0 3D viewport backed by an EGL14 WindowSurface ([TextureView] +
 * [Gles30WindowContext]) with `eglSwapBuffers()` directly on a dedicated single-thread GL
 * executor, eliminating per-frame `glReadPixels` GPU-to-CPU bitmap transfers.
 */
@Composable
internal fun Mesh3dSurfaceViewport(
    scene: MeshScene,
    gestureContext: BitmapGestureContext,
    controller: ViewerCanvasController,
    activeLang: AppLanguage,
    onHardwareUnavailable: () -> Unit,
    modifier: Modifier = Modifier
) {
    val palette = LocalAppPalette.current
    val orbit3d = controller.orbit3d
    val transform = controller.transform

    val glExecutor = remember {
        Executors.newSingleThreadExecutor { runnable ->
            Thread(runnable, "ffs-gles30-viewport").apply { isDaemon = true }
        }
    }
    val overlayRenderer = remember { MeshSceneRenderer() }
    val pendingParams = remember { AtomicReference<Direct3dFrameParams?>(null) }

    val glState = remember {
        object {
            var windowContext: Gles30WindowContext? = null
            var meshRenderer: Gles30MeshRenderer? = null
            var surfaceRenderer: MeshSceneRenderer? = null
        }
    }

    var surfaceWidth by remember { mutableIntStateOf(0) }
    var surfaceHeight by remember { mutableIntStateOf(0) }
    var surfaceReadyTick by remember { mutableIntStateOf(0) }

    fun releaseGlOnThread() {
        try {
            val ctx = glState.windowContext
            if (ctx != null && ctx.isInitialized) {
                ctx.makeCurrent(16, 16)
                glState.meshRenderer?.destroy()
            }
        } catch (_: Throwable) {
        } finally {
            glState.meshRenderer = null
            try { glState.windowContext?.destroy() } catch (_: Throwable) {}
            glState.windowContext = null
            try { glState.surfaceRenderer?.release() } catch (_: Throwable) {}
            glState.surfaceRenderer = null
        }
    }

    DisposableEffect(Unit) {
        onDispose {
            pendingParams.set(null)
            try {
                glExecutor.execute { releaseGlOnThread() }
            } catch (_: Throwable) {
            }
            glExecutor.shutdown()
            overlayRenderer.release()
        }
    }

    val zoomPermille = (transform.scale * 1000f).toInt().coerceIn(100, 40_000)
    val isLight = !palette.isDark

    LaunchedEffect(
        scene,
        orbit3d.yaw,
        orbit3d.pitch,
        orbit3d.panX,
        orbit3d.panY,
        orbit3d.is2dMode,
        orbit3d.modelColorOverride,
        zoomPermille,
        isLight,
        orbit3d.animTime,
        orbit3d.animClip,
        surfaceWidth,
        surfaceHeight,
        surfaceReadyTick
    ) {
        if (surfaceWidth <= 0 || surfaceHeight <= 0 || surfaceReadyTick <= 0) return@LaunchedEffect
        val params = Direct3dFrameParams(
            scene = scene,
            yawDeg = orbit3d.yaw,
            pitchDeg = orbit3d.pitch,
            panX = orbit3d.panX,
            panY = orbit3d.panY,
            isOrtho2d = orbit3d.is2dMode,
            modelColorOverride = orbit3d.modelColorOverride,
            zoomPermille = zoomPermille,
            isLight = isLight,
            width = surfaceWidth,
            height = surfaceHeight,
            animTime = orbit3d.animTime,
            animClip = orbit3d.animClip
        )
        val hadPending = pendingParams.getAndSet(params) != null
        if (!hadPending && !glExecutor.isShutdown) {
            glExecutor.execute {
                while (true) {
                    val req = pendingParams.getAndSet(null) ?: break
                    val ctx = glState.windowContext
                    val meshRen = glState.meshRenderer
                    val sceneRen = glState.surfaceRenderer
                    if (ctx == null || !ctx.isInitialized || meshRen == null || !meshRen.isCompiled || sceneRen == null) {
                        continue
                    }
                    sceneRen.animationTime = req.animTime
                    sceneRen.animationClip = req.animClip
                    sceneRen.renderDirectToWindow(
                        original = req.scene,
                        windowContext = ctx,
                        windowRenderer = meshRen,
                        yawDeg = req.yawDeg,
                        pitchDeg = req.pitchDeg,
                        zoomPermille = req.zoomPermille,
                        isLight = req.isLight,
                        width = req.width,
                        height = req.height,
                        panX = req.panX,
                        panY = req.panY,
                        ortho = req.isOrtho2d,
                        modelColorOverride = req.modelColorOverride
                    )
                }
            }
        }
    }

    Box(modifier = modifier.fillMaxSize()) {
        AndroidView(
            modifier = Modifier.fillMaxSize(),
            factory = { ctx ->
                TextureView(ctx).apply {
                    isOpaque = true
                    surfaceTextureListener = object : TextureView.SurfaceTextureListener {
                        override fun onSurfaceTextureAvailable(surface: SurfaceTexture, width: Int, height: Int) {
                            surfaceWidth = width
                            surfaceHeight = height
                            if (!glExecutor.isShutdown) {
                                glExecutor.execute {
                                    releaseGlOnThread()
                                    val wCtx = Gles30WindowContext(surface)
                                    if (!wCtx.isInitialized) {
                                        wCtx.destroy()
                                        post { onHardwareUnavailable() }
                                        return@execute
                                    }
                                    wCtx.makeCurrent(width, height)
                                    val mRen = Gles30MeshRenderer()
                                    if (!mRen.isCompiled) {
                                        mRen.destroy()
                                        wCtx.destroy()
                                        post { onHardwareUnavailable() }
                                        return@execute
                                    }
                                    glState.windowContext = wCtx
                                    glState.meshRenderer = mRen
                                    glState.surfaceRenderer = MeshSceneRenderer()
                                    wCtx.releaseCurrent()
                                    post { surfaceReadyTick++ }
                                }
                            }
                        }

                        override fun onSurfaceTextureSizeChanged(surface: SurfaceTexture, width: Int, height: Int) {
                            surfaceWidth = width
                            surfaceHeight = height
                            surfaceReadyTick++
                        }

                        override fun onSurfaceTextureDestroyed(surface: SurfaceTexture): Boolean {
                            pendingParams.set(null)
                            if (!glExecutor.isShutdown) {
                                glExecutor.execute { releaseGlOnThread() }
                            }
                            return true
                        }

                        override fun onSurfaceTextureUpdated(surface: SurfaceTexture) = Unit
                    }
                }
            }
        )

        Canvas(
            modifier = Modifier
                .fillMaxSize()
                .semantics {
                    contentDescription =
                        "3D scene, yaw ${orbit3d.yaw.toInt()}°, pitch ${orbit3d.pitch.toInt()}°, zoom ${zoomPermille / 10}%"
                }
                .viewerBitmapGestureInput(gestureContext)
        ) {
            overlayRenderer.animationTime = orbit3d.animTime
            overlayRenderer.animationClip = orbit3d.animClip
            overlayRenderer.drawLabelsAndHudOverlay(
                canvas = drawContext.canvas.nativeCanvas,
                original = scene,
                width = size.width.toInt(),
                height = size.height.toInt(),
                yawDeg = orbit3d.yaw,
                pitchDeg = orbit3d.pitch,
                zoomPermille = zoomPermille,
                isLight = isLight,
                langOrdinal = activeLang.ordinal,
                panX = orbit3d.panX,
                panY = orbit3d.panY,
                ortho = orbit3d.is2dMode
            )
        }
    }
}
