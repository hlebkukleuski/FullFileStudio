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
 * Character recognition dictionaries and ONNX model integration adapted and modified from:
 * - PaddleOCR (https://github.com/PaddlePaddle/PaddleOCR, ppocr/utils/dict/),
 *   Copyright (c) 2020-2026 PaddlePaddle Authors, licensed under the Apache License, Version 2.0.
 * - paddleocr-hebrew (https://huggingface.co/rivok-labs/paddleocr-hebrew),
 *   Copyright (c) Rivok Labs, licensed under the Apache License, Version 2.0.
 * Modified for FullFileStudio in 2026.
 */

package me.hlebkukleuski.fullfilestudio.ocr

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import ai.onnxruntime.TensorInfo
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Rect
import androidx.core.graphics.createBitmap
import androidx.core.graphics.get
import androidx.core.graphics.scale
import androidx.core.graphics.withClip
import java.io.BufferedReader
import java.io.InputStreamReader
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.util.Collections
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicIntegerArray
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReferenceArray
import java.util.concurrent.locks.ReentrantReadWriteLock
import kotlin.concurrent.read
import kotlin.concurrent.write
import java.util.Locale
import kotlin.coroutines.coroutineContext
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

/**
 * 16 KB page-size aligned PaddleOCR 9-head adaptive multilingual OCR manager.
 *
 * Implements a 3-Tier Hybrid Architecture with zero MLKit dependencies:
 *   - Tier 1 (Column-Aware, Zoom-Aware & Ink-Verified Structural Aligner):
 *     Computes exact mathematical coordinates for Font Specimen Overview & 8x8 Glyph Grids at any zoom/pan
 *     and refines native `[PDF_BOX:...]` / `[PDF_QUAD:...]` bounds against rendered ink pixels.
 *   - Tier 2 (9-Head Adaptive PaddleOCR ONNX Engine with LRU Session Eviction):
 *     Planar BGR/RGB NCHW (`[1, 3, H, W]`) DBNet detector with anisotropic unclipping, 3D perspective
 *     homography rectification (`Matrix.setPolyToPoly`), curved-ribbon unwarping, and 9 script-specialized
 *     SVTR/CRNN CTC recognition heads (Latin, Cyrillic/ESlav, CJK, Arabic, Hebrew, Devanagari, Greek, Thai,
 *     Korean) with UAX #9 Bidi reordering, per-word time-interval arbitration, Script Purity scoring,
 *     Intra-Word Homoglyph Normalization, and Page Lexicon snapping.
 *   - Tier 3 (Bipolar Contrast Segmenter + 2D Projection Line/Column Splitter + Clean Topological Classifier):
 *     Splits multi-line paragraph blocks into individual lines via horizontal projection valleys,
 *     splits multi-column rows via vertical whitespace valleys, suppresses page/table borders, and segments
 *     dark-on-light and light-on-dark glyphs.
 */
object PaddleOcrManager {


    private val initLock = Any()
    private val ortRunLock = ReentrantReadWriteLock()
    private const val DET_MAX_SIDE = 960
    private const val MIN_DET_LINE_HEIGHT_PX = 14f
    private const val MAX_ACTIVE_REC_SESSIONS = 3
    private const val MAX_REC_SCRATCH_PIXELS = 1920 * 48
    private const val STRICT_HOMOGLYPH_CYR = "АВСЕНКМОРТХасеорху"
    private const val STRICT_HOMOGLYPH_LAT = "ABCEHKMOPTXaceopxy"
    private val CYRILLIC_LANGUAGE_CODES = setOf("ru", "uk", "be", "bg", "sr", "mk", "kk", "ky", "tg", "mn")
    private val LATIN_LANGUAGE_CODES = setOf(
        "en", "de", "fr", "es", "it", "pt", "pl", "cs", "sk", "nl", "sv", "no", "nb", "nn",
        "da", "fi", "tr", "vi", "id", "ms", "ro", "hu", "hr", "sl", "lt", "lv", "et", "ca",
        "eu", "gl", "is", "ga", "mt", "sq", "af", "sw", "tl", "fil"
    )
    private val recLruClock = AtomicLong(0L)
    private val recHeadInvocationCounts = AtomicIntegerArray(RecHeadKind.entries.size)
    private val recHeadExecutor: ExecutorService = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "ocr-rec-head").apply { isDaemon = true }
    }
    private val trimExecutor: ExecutorService = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "ocr-mem-trim").apply { isDaemon = true }
    }
    private const val TRIM_FLAG_NORMAL = 1
    private const val TRIM_FLAG_AGGRESSIVE = 2
    private val pendingTrimFlags = AtomicInteger(0)
    private val trimWorkerScheduled = AtomicBoolean(false)

    /**
     * Reusable pixel + NCHW + native-order direct [FloatBuffer] workspace for ONNX inference.
     * Passing a direct [FloatBuffer] lets ORT wrap memory in place instead of allocating and copying
     * a temporary native ByteBuffer on every inference call.
     */
    private class OcrScratchBuffers {
        var pixels: IntArray = IntArray(0)
        var nchw: FloatArray = FloatArray(0)
        var directFloatBuf: FloatBuffer? = null

        fun ensurePixels(minSize: Int): IntArray {
            if (pixels.size < minSize) {
                pixels = IntArray(minSize)
            }
            return pixels
        }

        fun ensureNchw(minFloats: Int): FloatArray {
            if (nchw.size < minFloats) {
                nchw = FloatArray(minFloats)
            }
            return nchw
        }

        fun copyToDirectFloatBuffer(src: FloatArray, floatCount: Int): FloatBuffer {
            var buf = directFloatBuf
            if (buf == null || buf.capacity() < floatCount) {
                buf = ByteBuffer
                    .allocateDirect(floatCount * 4)
                    .order(ByteOrder.nativeOrder())
                    .asFloatBuffer()
                directFloatBuf = buf
            }
            buf.clear()
            buf.put(src, 0, floatCount)
            buf.flip()
            return buf
        }
    }

    private val recScratchPool = AtomicReferenceArray<OcrScratchBuffers?>(2)

    private fun borrowRecScratch(): OcrScratchBuffers {
        for (i in 0 until recScratchPool.length()) {
            recScratchPool.getAndSet(i, null)?.let { return it }
        }
        return OcrScratchBuffers()
    }

    private fun returnRecScratch(buf: OcrScratchBuffers) {
        if (buf.pixels.size > MAX_REC_SCRATCH_PIXELS) return
        for (i in 0 until recScratchPool.length()) {
            if (recScratchPool.compareAndSet(i, null, buf)) return
        }
    }

    private fun clearRecScratchPool() {
        for (i in 0 until recScratchPool.length()) {
            recScratchPool.set(i, null)
        }
    }

    private class RecHeadSlot(
        val kind: RecHeadKind,
        val defaultHeight: Int = 48
    ) {
        @Volatile var assetPaths: List<String> = emptyList()
        @Volatile var session: OrtSession? = null
        @Volatile var supportsDynamicWidth: Boolean = false
        @Volatile var inputHeight: Int = defaultHeight
        @Volatile var specProbed: Boolean = false
        @Volatile var attemptedLoad: Boolean = false
        @Volatile var lastUsedSeq: Long = 0L
        val dictionary: ArrayList<String> = ArrayList(128)
    }

    private val recHeadSlots: Map<RecHeadKind, RecHeadSlot> = mapOf(
        RecHeadKind.PRIMARY_MULTILINGUAL to RecHeadSlot(RecHeadKind.PRIMARY_MULTILINGUAL, 48),
        RecHeadKind.CYRILLIC_ESLAV to RecHeadSlot(RecHeadKind.CYRILLIC_ESLAV, 48),
        RecHeadKind.LATIN to RecHeadSlot(RecHeadKind.LATIN, 48),
        RecHeadKind.ARABIC to RecHeadSlot(RecHeadKind.ARABIC, 48),
        RecHeadKind.HEBREW to RecHeadSlot(RecHeadKind.HEBREW, 48),
        RecHeadKind.KOREAN to RecHeadSlot(RecHeadKind.KOREAN, 48),
        RecHeadKind.GREEK to RecHeadSlot(RecHeadKind.GREEK, 48),
        RecHeadKind.DEVANAGARI to RecHeadSlot(RecHeadKind.DEVANAGARI, 48),
        RecHeadKind.THAI to RecHeadSlot(RecHeadKind.THAI, 48)
    )

    @Volatile
    private var ortEnv: OrtEnvironment? = null

    @Volatile
    private var detSession: OrtSession? = null

    @Volatile
    private var detIsPpOcrV6: Boolean = false

    @Volatile
    private var detAssetPaths: List<String> = emptyList()

    @Volatile
    private var detAttemptedLoad: Boolean = false

    @Volatile
    private var oriSession: OrtSession? = null

    @Volatile
    private var oriAssetPaths: List<String> = emptyList()

    @Volatile
    private var oriAttemptedLoad: Boolean = false

    @Volatile
    private var isInitialized = false

    @Volatile
    private var cachedAppContext: Context? = null

    private val cyrillicAssetDict = ArrayList<String>(600)
    private val latinAssetDict = ArrayList<String>(900)


    private fun discoverOnnxAssetsInFolder(context: Context, folder: String, preferredNames: List<String>): List<String> {
        val listed = try { context.assets.list(folder)?.toList().orEmpty() } catch (_: Throwable) { emptyList() }
        val onnxFiles = listed.filter { it.endsWith(".onnx", ignoreCase = true) }
        val onnxSet = onnxFiles.toHashSet()
        val result = LinkedHashSet<String>()
        for (pref in preferredNames) {
            if (pref in onnxSet) {
                result.add("$folder/$pref")
            }
        }
        for (f in onnxFiles.sorted()) {
            result.add("$folder/$f")
        }
        return result.toList()
    }

    private fun isSpecializedRecAssetName(assetPath: String): Boolean {
        val n = assetPath.substringAfterLast('/').lowercase(Locale.ROOT)
        return n.contains("cyrillic") || n.contains("eslav") || n.contains("latin") ||
            n.contains("arabic") || n.contains("hebrew") || n.contains("korean") ||
            n.startsWith("el_") || n.contains("greek") || n.contains("devanagari") ||
            n.startsWith("th_") || n.contains("thai")
    }

    suspend fun initialize(context: Context) = withContext(Dispatchers.IO) {
        cachedAppContext = context.applicationContext ?: context
        if (isInitialized) return@withContext
        synchronized(initLock) {
            if (isInitialized) return@synchronized
            try {
                loadMultilingualDictionaries(context)
                ensureTopologicalGlyphBankLocked()

                detAssetPaths = discoverOnnxAssetsInFolder(
                    context,
                    "models/det",
                    listOf(
                        "ppocrv6_tiny_det.onnx",
                        "ppocrv6_small_det.onnx",
                        "ppocrv5_mobile_det.onnx",
                        "multilingual_det.onnx",
                        "inference.onnx",
                        "det.onnx"
                    )
                )
                oriAssetPaths = discoverOnnxAssetsInFolder(
                    context,
                    "models/cls",
                    listOf("textline_ori.onnx", "pp_lcnet_x0_25_textline_ori.onnx", "cls.onnx")
                )

                val allRecCandidates = discoverOnnxAssetsInFolder(
                    context,
                    "models/rec",
                    listOf(
                        "ppocrv6_small_rec.onnx",
                        "ppocrv6_tiny_rec.onnx",
                        "ppocrv5_mobile_rec.onnx",
                        "multilingual_rec.onnx",
                        "inference.onnx",
                        "rec.onnx"
                    )
                )
                recHeadSlots.getValue(RecHeadKind.PRIMARY_MULTILINGUAL).assetPaths =
                    allRecCandidates.filter { !isSpecializedRecAssetName(it) }.ifEmpty { allRecCandidates }
                recHeadSlots.getValue(RecHeadKind.CYRILLIC_ESLAV).assetPaths =
                    allRecCandidates.filter {
                        val n = it.substringAfterLast('/').lowercase(Locale.ROOT)
                        n.contains("eslav") || n.contains("cyrillic")
                    }
                recHeadSlots.getValue(RecHeadKind.LATIN).assetPaths =
                    allRecCandidates.filter { it.substringAfterLast('/').contains("latin", ignoreCase = true) }
                recHeadSlots.getValue(RecHeadKind.ARABIC).assetPaths =
                    allRecCandidates.filter { it.substringAfterLast('/').contains("arabic", ignoreCase = true) }
                recHeadSlots.getValue(RecHeadKind.HEBREW).assetPaths =
                    allRecCandidates.filter { it.substringAfterLast('/').contains("hebrew", ignoreCase = true) }
                recHeadSlots.getValue(RecHeadKind.KOREAN).assetPaths =
                    allRecCandidates.filter { it.substringAfterLast('/').contains("korean", ignoreCase = true) }
                recHeadSlots.getValue(RecHeadKind.GREEK).assetPaths =
                    allRecCandidates.filter {
                        val n = it.substringAfterLast('/').lowercase(Locale.ROOT)
                        n.startsWith("el_") || n.contains("greek")
                    }
                recHeadSlots.getValue(RecHeadKind.DEVANAGARI).assetPaths =
                    allRecCandidates.filter { it.substringAfterLast('/').contains("devanagari", ignoreCase = true) }
                recHeadSlots.getValue(RecHeadKind.THAI).assetPaths =
                    allRecCandidates.filter {
                        val n = it.substringAfterLast('/').lowercase(Locale.ROOT)
                        n.startsWith("th_") || n.contains("thai")
                    }

                purgeLegacyCachedOnnxModels(context)
                val detAsset = readFirstAvailableAssetBytes(context, detAssetPaths)

                ortRunLock.write {
                    val env = try { OrtEnvironment.getEnvironment() } catch (_: Throwable) { null }
                    try { env?.setTelemetry(false) } catch (_: Throwable) { }
                    ortEnv = env
                    if (env != null && detAsset != null) {
                        val (detPath, detBytes) = detAsset
                        val workerCores = (Runtime.getRuntime().availableProcessors() - 1).coerceAtLeast(1)
                        detSession = createOrtSession(
                            env = env,
                            modelBytes = detBytes,
                            intraOpThreads = workerCores.coerceAtMost(4),
                            allowXnnpack = false
                        )
                        detIsPpOcrV6 = detPath.contains("ppocrv6", ignoreCase = true)
                        detAttemptedLoad = true
                    }
                }
            } catch (_: Throwable) {
            }
            isInitialized = true
        }
    }

    /**
     * Creates an [OrtSession] with safe provider selection. XNNPACK EP is enabled ONLY for
     * fixed-shape models (`allowXnnpack = true`, e.g. `160x80` `textline_ori.onnx`) because
     * dynamic-width Conv/SVTR models can trigger ARM64 `SIGSEGV (SEGV_ACCERR)` inside XNNPACK EP
     * on 16 KB page Android devices, whereas ORT's native ARM64 MLAS NEON CPU EP is rock-solid.
     */
    private fun createOrtSession(
        env: OrtEnvironment,
        modelBytes: ByteArray,
        intraOpThreads: Int,
        allowXnnpack: Boolean = false
    ): OrtSession? {
        if (allowXnnpack) {
            try {
                ocrSessionOptions(intraOpThreads, enableXnnpack = true).use { opts ->
                    return env.createSession(modelBytes, opts)
                }
            } catch (_: Throwable) {
            }
        }
        return try {
            ocrSessionOptions(intraOpThreads, enableXnnpack = false).use { opts ->
                return env.createSession(modelBytes, opts)
            }
        } catch (_: Throwable) {
            null
        }
    }

    private fun ensureDetSessionLoaded(): OrtSession? {
        detSession?.let { return it }
        if (detAttemptedLoad) return null
        val ctx = cachedAppContext ?: return null
        synchronized(initLock) {
            detSession?.let { return it }
            if (detAttemptedLoad) return null
            detAttemptedLoad = true
            val paths = detAssetPaths
            if (paths.isEmpty()) return null
            val detAsset = readFirstAvailableAssetBytes(ctx, paths) ?: return null
            val (detPath, detBytes) = detAsset
            val workerCores = (Runtime.getRuntime().availableProcessors() - 1).coerceAtLeast(1)
            return ortRunLock.write {
                val env = ortEnv ?: return@write null
                val sess = createOrtSession(
                    env = env,
                    modelBytes = detBytes,
                    intraOpThreads = workerCores.coerceAtMost(4),
                    allowXnnpack = false
                )
                detSession = sess
                detIsPpOcrV6 = detPath.contains("ppocrv6", ignoreCase = true)
                sess
            }
        }
    }

    private fun ensureOriSessionLoaded(): OrtSession? {
        oriSession?.let { return it }
        if (oriAttemptedLoad) return null
        val ctx = cachedAppContext ?: return null
        synchronized(initLock) {
            oriSession?.let { return it }
            if (oriAttemptedLoad) return null
            oriAttemptedLoad = true
            val paths = oriAssetPaths
            if (paths.isEmpty()) return null
            val oriAsset = readFirstAvailableAssetBytes(ctx, paths) ?: return null
            return ortRunLock.write {
                val env = ortEnv ?: return@write null
                val sess = createOrtSession(env, oriAsset.second, intraOpThreads = 2, allowXnnpack = true)
                oriSession = sess
                sess
            }
        }
    }

    /**
     * Enforces an LRU cap of [MAX_ACTIVE_REC_SESSIONS] loaded recognition sessions in native RAM
     * (keeping the two base heads + at most one active specialized head) so multi-script fallback
     * cascades never accumulate all 9 heads in memory. Must be called under [ortRunLock.write].
     */
    private fun evictExcessRecSessionsLocked(protectedHead: RecHeadKind) {
        while (recHeadSlots.values.count { it.session != null } > MAX_ACTIVE_REC_SESSIONS) {
            val victim = recHeadSlots.values
                .filter { it.session != null && it.kind != protectedHead && isSpecializedHead(it.kind) }
                .minByOrNull { it.lastUsedSeq }
                ?: recHeadSlots.values
                    .filter { it.session != null && it.kind != protectedHead }
                    .minByOrNull { it.lastUsedSeq }
                ?: break
            try {
                victim.session?.close()
            } catch (_: Throwable) {
            }
            victim.session = null
            victim.attemptedLoad = false
            victim.lastUsedSeq = 0L
        }
    }

    private fun ensureRecHeadLoaded(headKind: RecHeadKind): RecHeadSlot? {
        val slot = recHeadSlots[headKind] ?: return null
        if (slot.session != null) {
            slot.lastUsedSeq = recLruClock.incrementAndGet()
            return slot
        }
        if (slot.attemptedLoad || slot.assetPaths.isEmpty()) return null
        val ctx = cachedAppContext ?: return null
        synchronized(initLock) {
            if (slot.session != null) {
                slot.lastUsedSeq = recLruClock.incrementAndGet()
                return slot
            }
            if (slot.attemptedLoad || slot.assetPaths.isEmpty()) return null
            slot.attemptedLoad = true
            val recAsset = readFirstAvailableAssetBytes(ctx, slot.assetPaths) ?: return null
            val (assetPath, modelBytes) = recAsset
            val defaultH = if (headKind == RecHeadKind.CYRILLIC_ESLAV &&
                assetPath.contains("cyrillic_rec", ignoreCase = true)
            ) {
                32
            } else {
                slot.defaultHeight
            }
            val workerCores = (Runtime.getRuntime().availableProcessors() - 1).coerceAtLeast(1)
            val threads = (workerCores / 2).coerceIn(1, 2)
            ortRunLock.write {
                val env = ortEnv ?: return@write
                val sess = createOrtSession(
                    env = env,
                    modelBytes = modelBytes,
                    intraOpThreads = threads,
                    allowXnnpack = false
                )
                if (sess != null) {
                    if (!slot.specProbed) {
                        val (dynW, inH) = inspectAndProbeRecInputSpec(env, sess, defaultHeight = defaultH)
                        slot.supportsDynamicWidth = dynW
                        slot.inputHeight = inH
                        slot.specProbed = true
                    }
                    slot.session = sess
                    slot.lastUsedSeq = recLruClock.incrementAndGet()
                    evictExcessRecSessionsLocked(protectedHead = headKind)
                }
            }
        }
        return if (slot.session != null) slot else null
    }

    internal fun activeRecSessionCount(): Int =
        ortRunLock.read { recHeadSlots.values.count { it.session != null } }

    internal fun activeRecHeadKinds(): Set<RecHeadKind> =
        ortRunLock.read { recHeadSlots.values.filter { it.session != null }.mapTo(LinkedHashSet()) { it.kind } }

    internal fun isDetSessionLoaded(): Boolean =
        ortRunLock.read { detSession != null }

    internal fun resetRecHeadInvocationCountsForTest() {
        for (i in 0 until recHeadInvocationCounts.length()) {
            recHeadInvocationCounts.set(i, 0)
        }
    }

    internal fun recHeadInvocationCountForTest(kind: RecHeadKind): Int =
        recHeadInvocationCounts.get(kind.ordinal)

    /**
     * Non-blocking, coalescing wrapper around [trimMemory] safe to invoke from main-thread
     * `Application.onTrimMemory` / `onLowMemory` callbacks without risking ANR while ONNX
     * inference holds [ortRunLock]. Multiple calls merge so an aggressive request is never lost.
     */
    fun trimMemoryAsync(aggressive: Boolean) {
        val flag = if (aggressive) TRIM_FLAG_AGGRESSIVE else TRIM_FLAG_NORMAL
        while (true) {
            val prev = pendingTrimFlags.get()
            if (pendingTrimFlags.compareAndSet(prev, prev or flag)) break
        }
        if (!trimWorkerScheduled.compareAndSet(false, true)) return
        try {
            trimExecutor.execute {
                try {
                    while (true) {
                        val flags = pendingTrimFlags.getAndSet(0)
                        if (flags == 0) {
                            trimWorkerScheduled.set(false)
                            if (pendingTrimFlags.get() == 0 || !trimWorkerScheduled.compareAndSet(false, true)) {
                                break
                            }
                            continue
                        }
                        trimMemory(aggressive = (flags and TRIM_FLAG_AGGRESSIVE) != 0)
                    }
                } catch (_: Throwable) {
                    trimWorkerScheduled.set(false)
                }
            }
        } catch (_: Throwable) {
            trimWorkerScheduled.set(false)
        }
    }

    /**
     * Releases native ONNX Runtime sessions in response to OS memory pressure without tearing down
     * dictionaries or requiring callers to re-run [initialize]:
     * - `aggressive = false` (backgrounded / moderate trim): closes idle specialized language heads
     *   and the orientation classifier while keeping the detector and base heads warm.
     * - `aggressive = true` (low / critical memory): closes every ONNX session (det, ori, all rec
     *   heads); subsequent [recognize] calls reload only what is needed on demand.
     */
    fun trimMemory(aggressive: Boolean) {
        synchronized(initLock) {
            ortRunLock.write {
                try {
                    oriSession?.close()
                } catch (_: Throwable) {
                }
                oriSession = null
                oriAttemptedLoad = false

                for (slot in recHeadSlots.values) {
                    if (aggressive || isSpecializedHead(slot.kind)) {
                        try {
                            slot.session?.close()
                        } catch (_: Throwable) {
                        }
                        slot.session = null
                        slot.attemptedLoad = false
                        slot.lastUsedSeq = 0L
                    }
                }

                if (aggressive) {
                    try {
                        detSession?.close()
                    } catch (_: Throwable) {
                    }
                    detSession = null
                    detAttemptedLoad = false
                }
            }
        }
        clearRecScratchPool()
    }

    /**
     * Inspects the ONNX recognizer input tensor shape and, if the height dimension is dynamic (`<= 0`),
     * probes `defaultHeight` (e.g. 32 vs 48) with a tiny dummy tensor so models with fixed internal
     * pooling strides never fail at runtime.
     */
    private fun inspectAndProbeRecInputSpec(
        env: OrtEnvironment,
        rec: OrtSession,
        defaultHeight: Int = 48
    ): Pair<Boolean, Int> {
        return try {
            val info = rec.inputInfo.values.firstOrNull()?.info as? TensorInfo ?: return false to defaultHeight
            val shape = info.shape
            val dynW = shape.size >= 4 && shape[3] <= 0L
            val declaredH = if (shape.size >= 3 && shape[2] in 16L..128L) shape[2].toInt() else -1
            if (declaredH > 0) {
                return dynW to declaredH
            }
            val inputName = rec.inputNames.iterator().next()
            val candidateHeights = if (defaultHeight == 32) intArrayOf(32, 48) else intArrayOf(48, 32)
            for (testH in candidateHeights) {
                val ok = try {
                    val dummy = FloatBuffer.allocate(3 * testH * 160)
                    OnnxTensor.createTensor(env, dummy, longArrayOf(1L, 3L, testH.toLong(), 160L)).use { t ->
                        rec.run(Collections.singletonMap(inputName, t)).use { }
                    }
                    true
                } catch (_: Throwable) {
                    false
                }
                if (ok) return dynW to testH
            }
            dynW to defaultHeight
        } catch (_: Throwable) {
            false to defaultHeight
        }
    }

    private fun loadDictionaryFromAsset(context: Context, assetPath: String, target: MutableList<String>): Boolean {
        return try {
            context.assets.open(assetPath).use { input ->
                BufferedReader(InputStreamReader(input, Charsets.UTF_8)).use { reader ->
                    var line: String? = reader.readLine()
                    while (line != null) {
                        target.add(line)
                        line = reader.readLine()
                    }
                }
            }
            target.isNotEmpty()
        } catch (_: Throwable) {
            false
        }
    }

    private fun loadMultilingualDictionaries(context: Context) {
        cyrillicAssetDict.clear()
        latinAssetDict.clear()
        recHeadSlots.values.forEach { it.dictionary.clear() }

        fun loadFirstDict(target: MutableList<String>, assets: List<String>) {
            for (asset in assets) {
                if (target.isNotEmpty()) break
                loadDictionaryFromAsset(context, "models/rec/$asset", target)
            }
        }

        loadFirstDict(cyrillicAssetDict, listOf("eslav_ppocrv5_dict.txt", "cyrillic_dict.txt", "cyrillic_keys.txt"))
        recHeadSlots.getValue(RecHeadKind.CYRILLIC_ESLAV).dictionary.addAll(cyrillicAssetDict)

        loadFirstDict(latinAssetDict, listOf("latin_ppocrv5_dict.txt", "latin_dict.txt"))
        recHeadSlots.getValue(RecHeadKind.LATIN).dictionary.addAll(latinAssetDict)

        loadFirstDict(
            recHeadSlots.getValue(RecHeadKind.PRIMARY_MULTILINGUAL).dictionary,
            listOf("ppocrv6_small_dict.txt", "ppocrv6_tiny_dict.txt")
        )
        loadFirstDict(recHeadSlots.getValue(RecHeadKind.ARABIC).dictionary, listOf("arabic_ppocrv5_dict.txt", "arabic_dict.txt"))
        loadFirstDict(recHeadSlots.getValue(RecHeadKind.HEBREW).dictionary, listOf("hebrew_ppocrv5_dict.txt", "hebrew_dict.txt"))
        loadFirstDict(recHeadSlots.getValue(RecHeadKind.KOREAN).dictionary, listOf("korean_ppocrv5_dict.txt", "korean_dict.txt"))
        loadFirstDict(recHeadSlots.getValue(RecHeadKind.GREEK).dictionary, listOf("el_ppocrv5_dict.txt", "greek_dict.txt"))
        loadFirstDict(recHeadSlots.getValue(RecHeadKind.DEVANAGARI).dictionary, listOf("devanagari_ppocrv5_dict.txt", "devanagari_dict.txt"))
        loadFirstDict(recHeadSlots.getValue(RecHeadKind.THAI).dictionary, listOf("th_ppocrv5_dict.txt", "thai_dict.txt"))
    }

    private fun resolveVocabularyForLogits(vocabSize: Int, headKind: RecHeadKind): List<String> {
        val slotDict = recHeadSlots[headKind]?.dictionary
        if (!slotDict.isNullOrEmpty() &&
            (vocabSize == slotDict.size + 1 || vocabSize == slotDict.size + 2 || vocabSize in slotDict.size..(slotDict.size + 4))
        ) {
            return slotDict
        }
        if (headKind == RecHeadKind.CYRILLIC_ESLAV) {
            if (cyrillicAssetDict.isNotEmpty() &&
                (vocabSize == cyrillicAssetDict.size + 1 || vocabSize == cyrillicAssetDict.size + 2 || vocabSize in 135..240)
            ) {
                return cyrillicAssetDict
            }
            if (vocabSize == OFFICIAL_PADDLE_CYRILLIC_BASE_DICT.size + 1 ||
                vocabSize == OFFICIAL_PADDLE_CYRILLIC_BASE_DICT.size + 2 ||
                vocabSize in 135..200
            ) {
                return OFFICIAL_PADDLE_CYRILLIC_BASE_DICT
            }
            if (vocabSize == OFFICIAL_PADDLE_CYRILLIC_EXTENDED_DICT.size + 1 ||
                vocabSize == OFFICIAL_PADDLE_CYRILLIC_EXTENDED_DICT.size + 2 ||
                vocabSize in 201..250
            ) {
                return OFFICIAL_PADDLE_CYRILLIC_EXTENDED_DICT
            }
        }

        val orderedDicts = listOf(
            recHeadSlots.getValue(RecHeadKind.PRIMARY_MULTILINGUAL).dictionary,
            recHeadSlots.getValue(RecHeadKind.ARABIC).dictionary,
            recHeadSlots.getValue(RecHeadKind.HEBREW).dictionary,
            recHeadSlots.getValue(RecHeadKind.KOREAN).dictionary,
            recHeadSlots.getValue(RecHeadKind.GREEK).dictionary,
            recHeadSlots.getValue(RecHeadKind.DEVANAGARI).dictionary,
            recHeadSlots.getValue(RecHeadKind.THAI).dictionary,
            cyrillicAssetDict,
            OFFICIAL_PADDLE_CYRILLIC_BASE_DICT,
            OFFICIAL_PADDLE_CYRILLIC_EXTENDED_DICT,
            latinAssetDict,
            OFFICIAL_PADDLE_LATIN_DICT
        )
        for (dict in orderedDicts) {
            if (dict.isNotEmpty() && (vocabSize == dict.size + 1 || vocabSize == dict.size + 2)) {
                return dict
            }
        }

        if (vocabSize in 135..200) {
            if (cyrillicAssetDict.isNotEmpty() && cyrillicAssetDict.size <= vocabSize - 1) {
                return cyrillicAssetDict
            }
            return OFFICIAL_PADDLE_CYRILLIC_BASE_DICT
        }
        if (headKind == RecHeadKind.LATIN && latinAssetDict.isNotEmpty() &&
            vocabSize in latinAssetDict.size..(latinAssetDict.size + 4)
        ) {
            return latinAssetDict
        }
        if (vocabSize in 201..235) {
            return OFFICIAL_PADDLE_CYRILLIC_EXTENDED_DICT
        }
        if (vocabSize in 236..1200) {
            return if (latinAssetDict.isNotEmpty()) latinAssetDict else OFFICIAL_PADDLE_LATIN_DICT
        }

        return when {
            !slotDict.isNullOrEmpty() -> slotDict
            cyrillicAssetDict.isNotEmpty() -> cyrillicAssetDict
            else -> OFFICIAL_PADDLE_CYRILLIC_BASE_DICT
        }
    }

    /**
     * Reads the first available `.onnx` asset straight from the APK into a short-lived buffer
     * without duplicating uncompressed model files into `context.cacheDir`.
     */
    private fun readFirstAvailableAssetBytes(context: Context, candidatePaths: List<String>): Pair<String, ByteArray>? {
        for (assetPath in candidatePaths) {
            try {
                val bytes = context.assets.open(assetPath).use { it.readBytes() }
                if (bytes.size > 1024) {
                    return assetPath to bytes
                }
            } catch (_: Throwable) {
            }
        }
        return null
    }

    /** Removes stale `models_*.onnx` copies left in `cacheDir` by older versions of the app. */
    private fun purgeLegacyCachedOnnxModels(context: Context) {
        try {
            context.cacheDir?.listFiles()?.forEach { file ->
                if (file.isFile && file.name.startsWith("models_") && file.name.endsWith(".onnx", ignoreCase = true)) {
                    file.delete()
                }
            }
        } catch (_: Throwable) {
        }
    }



    internal fun splitIntoGraphemes(text: String): List<String> =
        OcrLexiconAndTypography.splitIntoGraphemes(text)

    internal fun getRelativeGraphemeWeight(g: String): Float =
        OcrLexiconAndTypography.getRelativeGraphemeWeight(g)

    internal fun normalizeIntraWordHomoglyphs(word: String): String =
        OcrLexiconAndTypography.normalizeIntraWordHomoglyphs(word)

    internal fun resolveShowcaseLineFontSize(line: String): Float =
        OcrLexiconAndTypography.resolveShowcaseLineFontSize(line)

    suspend fun recognize(
        bitmap: Bitmap,
        pageTextHint: String = "",
        zoomPermille: Int = 1000,
        tileX: Int = 0,
        tileY: Int = 0,
        docWidth: Float = 0f,
        docHeight: Float = 0f,
        preferredLanguageCode: String = ""
    ): OcrResultPayload = withContext(Dispatchers.Default) {
        if (bitmap.isRecycled || bitmap.width < 8 || bitmap.height < 8) {
            return@withContext OcrResultPayload(emptyList(), emptyList())
        }

        if (!isInitialized) {
            cachedAppContext?.let { ctx -> initialize(ctx) }
        }

        if (glyphPrototypes.isEmpty()) {
            synchronized(initLock) {
                ensureTopologicalGlyphBankLocked()
            }
        }

        val workingBitmap = flattenTransparentPixelsToWhite(bitmap)
        try {
            return@withContext recognizeInternal(
                bitmap = workingBitmap,
                pageTextHint = pageTextHint,
                zoomPermille = zoomPermille,
                tileX = tileX,
                tileY = tileY,
                docWidth = docWidth,
                docHeight = docHeight,
                preferredLanguageCode = preferredLanguageCode
            )
        } finally {
            if (workingBitmap !== bitmap && !workingBitmap.isRecycled) {
                workingBitmap.recycle()
            }
        }
    }

    private fun flattenTransparentPixelsToWhite(src: Bitmap): Bitmap {
        if (!src.hasAlpha()) return src
        return try {
            val out = createBitmap(src.width, src.height)
            val canvas = Canvas(out)
            canvas.drawColor(Color.WHITE)
            canvas.drawBitmap(src, 0f, 0f, null)
            out
        } catch (_: Throwable) {
            src
        }
    }

    private suspend fun recognizeInternal(
        bitmap: Bitmap,
        pageTextHint: String,
        zoomPermille: Int,
        tileX: Int,
        tileY: Int,
        docWidth: Float,
        docHeight: Float,
        preferredLanguageCode: String
    ): OcrResultPayload {

        val cleanHint = pageTextHint.trim()
        val zoom = (zoomPermille / 1000f).coerceIn(0.25f, 8.0f)
        val pageLexicon = extractPageLexicon(cleanHint)

        if (cleanHint.isNotEmpty()) {
            if (isFontGlyphGridPageHint(cleanHint)) {
                val gridPayload = buildFontGlyphGridPayload(bitmap, cleanHint, zoom, tileX, tileY)
                if (gridPayload.chars.isNotEmpty()) {
                    return gridPayload
                }
            }
            if (isFontSpecimenOverviewPageHint(cleanHint)) {
                val specimenPayload =
                    buildFontSpecimenOverviewPayload(bitmap, cleanHint, zoom, tileX, tileY)
                if (specimenPayload.chars.isNotEmpty()) {
                    return specimenPayload
                }
            }
            if (hasNativeBoundsMarkers(cleanHint)) {
                val pdfBoxPayload = buildPdfNativeBoxAlignedPayload(
                    bitmap = bitmap,
                    rawHint = cleanHint,
                    zoom = zoom,
                    tileX = tileX,
                    tileY = tileY,
                    docWidth = docWidth,
                    docHeight = docHeight
                )
                if (pdfBoxPayload.chars.isNotEmpty()) {
                    val maskedQuads = pdfBoxPayload.lines.map { it.quad }
                    if (!hasUnmaskedTextLikeForeground(bitmap, maskedQuads)) {
                        return pdfBoxPayload
                    }
                    /* Hybrid PDF page (contains both native vector text and embedded raster scans/stamps): */
                    /* mask out native vector quads tightly on a copy and run OCR strictly on remaining raster regions, */
                    /* then stitch both layers together seamlessly in 2D reading order. */
                    val maskedBmp = createMaskedBitmapCopy(bitmap, maskedQuads)
                    if (maskedBmp != null) {
                        try {
                            coroutineContext.ensureActive()
                            val rasterBoxes = detectTextLineBoxesHybrid(maskedBmp)
                            if (rasterBoxes.isNotEmpty()) {
                                coroutineContext.ensureActive()
                                val rasterPayload = recognizeDetectedBoxesPureRaster(
                                    bitmap = maskedBmp,
                                    boxes = rasterBoxes,
                                    startLineIndex = 0,
                                    pageLexicon = emptySet(),
                                    preferredLanguageCode = preferredLanguageCode
                                )
                                if (rasterPayload.chars.isNotEmpty()) {
                                    return stitchNativeAndRasterPayloadsSeamlessly(
                                        nativePayload = pdfBoxPayload,
                                        rasterPayload = rasterPayload
                                    )
                                }
                            }
                        } finally {
                            if (!maskedBmp.isRecycled) maskedBmp.recycle()
                        }
                    }
                    return pdfBoxPayload
                }
            }
        }

        coroutineContext.ensureActive()
        val detectedBoxes = detectTextLineBoxesHybrid(bitmap)
        coroutineContext.ensureActive()

        if (detectedBoxes.isEmpty()) {
            return OcrResultPayload(emptyList(), emptyList())
        }

        return recognizeDetectedBoxesPureRaster(
            bitmap = bitmap,
            boxes = detectedBoxes,
            startLineIndex = 0,
            pageLexicon = pageLexicon,
            preferredLanguageCode = preferredLanguageCode
        )
    }


    private suspend fun buildPdfNativeBoxAlignedPayload(
        bitmap: Bitmap,
        rawHint: String,
        zoom: Float,
        tileX: Int,
        tileY: Int,
        docWidth: Float,
        docHeight: Float
    ): OcrResultPayload {
        val bmpW = bitmap.width.toFloat()
        val bmpH = bitmap.height.toFloat()
        val effDocW = if (docWidth > 0f) docWidth else bmpW
        val effDocH = if (docHeight > 0f) docHeight else bmpH
        val baseScale = minOf(bmpW / effDocW, bmpH / effDocH).coerceAtLeast(0.05f)
        val totalScale = baseScale * zoom
        val scaledW = effDocW * totalScale
        val scaledH = effDocH * totalScale
        val dx = (bmpW - scaledW) / 2f - tileX.toFloat()
        val dy = (bmpH - scaledH) / 2f - tileY.toFloat()

        val linesOut = ArrayList<OcrRecognizedLine>()
        val charsOut = ArrayList<OcrRecognizedChar>()

        for (rawLine in rawHint.lines()) {
            coroutineContext.ensureActive()
            val parsed = parseNativeBoundsLine(rawLine) ?: continue
            val text = parsed.text
            if (text.isEmpty()) continue

            if (!parsed.isAxisAligned) {
                val nq = parsed.normQuad
                val pxQuad = OcrQuad(
                    tlX = dx + nq.tlX * scaledW, tlY = dy + nq.tlY * scaledH,
                    trX = dx + nq.trX * scaledW, trY = dy + nq.trY * scaledH,
                    brX = dx + nq.brX * scaledW, brY = dy + nq.brY * scaledH,
                    blX = dx + nq.blX * scaledW, blY = dy + nq.blY * scaledH
                )
                val aabb = pxQuad.boundingRect()
                if (aabb.right <= 4 || aabb.bottom <= 4 || aabb.left >= bitmap.width - 4 || aabb.top >= bitmap.height - 4) {
                    continue
                }
                val lineIdx = linesOut.size
                val alignedQuad = emitRotatedNativeQuadChars(
                    bitmap = bitmap,
                    pixelQuad = pxQuad,
                    text = text,
                    lineIndex = lineIdx,
                    outChars = charsOut
                )
                linesOut.add(
                    OcrRecognizedLine(
                        text = text,
                        rect = alignedQuad.boundingRect(),
                        quad = alignedQuad,
                        isRtl = OcrBidiUtils.isLinePrimarilyRtl(text)
                    )
                )
                continue
            }

            val normL = parsed.normQuad.tlX
            val normT = parsed.normQuad.tlY
            val normR = parsed.normQuad.brX
            val normB = parsed.normQuad.brY

            val rawLeft = (dx + normL * scaledW).roundToInt()
            val rawTop = (dy + normT * scaledH).roundToInt()
            val rawRight = (dx + normR * scaledW).roundToInt()
            val rawBottom = (dy + normB * scaledH).roundToInt()

            if (rawRight <= 4 || rawBottom <= 4 || rawLeft >= bitmap.width - 4 || rawTop >= bitmap.height - 4) {
                continue
            }

            val nativeBox = Rect(rawLeft, rawTop, maxOf(rawRight, rawLeft + 2), maxOf(rawBottom, rawTop + 2))
            val boxH = nativeBox.height().coerceAtLeast(8)
            val padX = (boxH * 0.15f).roundToInt().coerceIn(2, 12)
            val padY = (boxH * 0.14f).roundToInt().coerceIn(2, 8)
            val paddedBox = Rect(
                nativeBox.left - padX,
                nativeBox.top - padY,
                nativeBox.right + padX,
                nativeBox.bottom + padY
            )
            val inkBox = Rect(nativeBox.left - 1, nativeBox.top - 1, nativeBox.right + 1, nativeBox.bottom + 1)
            val isFullyVisible = inkBox.left >= 0 && inkBox.top >= 0 &&
                    inkBox.right <= bitmap.width && inkBox.bottom <= bitmap.height

            val lineIdx = linesOut.size
            if (isFullyVisible) {
                emitAlignedGraphemesWithSubComponents(
                    bitmap = bitmap,
                    box = inkBox,
                    lineStr = text,
                    lineIndex = lineIdx,
                    outChars = charsOut
                )
            } else {
                emitGraphemesIntoBox(
                    lineText = text,
                    box = nativeBox,
                    lineIndex = lineIdx,
                    outChars = charsOut
                )
            }
            linesOut.add(
                OcrRecognizedLine(
                    text = text,
                    rect = paddedBox,
                    isRtl = OcrBidiUtils.isLinePrimarilyRtl(text)
                )
            )
        }

        return OcrResultPayload(linesOut, charsOut)
    }

    /**
     * Aligns a rotated native vector `[PDF_QUAD:...]` run against rendered ink pixels inside a
     * deskewed temporary strip, then projects each glyph back to its oriented [OcrQuad] in image
     * space. Falls back to weighted sub-quad interpolation when clipped at tile edges or empty.
     */
    private fun emitRotatedNativeQuadChars(
        bitmap: Bitmap,
        pixelQuad: OcrQuad,
        text: String,
        lineIndex: Int,
        outChars: MutableList<OcrRecognizedChar>
    ): OcrQuad {
        val graphemes = splitIntoGraphemes(text)
        if (graphemes.isEmpty()) return pixelQuad

        val qW = pixelQuad.width()
        val qH = pixelQuad.height()
        val aabb = pixelQuad.boundingRect()
        val isFullyVisible = aabb.left >= 0 && aabb.top >= 0 &&
            aabb.right <= bitmap.width && aabb.bottom <= bitmap.height

        if (isFullyVisible && qW >= 8f && qH >= 6f) {
            val angleRad = pixelQuad.angleRad()
            val angleDeg = (angleRad * 180.0 / PI).toFloat()
            val padX = (qH * 0.16f).coerceIn(2f, 12f)
            val padY = (qH * 0.14f).coerceIn(2f, 10f)
            val stripW = (qW + padX * 2f).roundToInt().coerceIn(8, 2400)
            val stripH = (qH + padY * 2f).roundToInt().coerceIn(8, 512)
            val cx = pixelQuad.centerX
            val cy = pixelQuad.centerY
            val stripBmp = try { createBitmap(stripW, stripH) } catch (_: Throwable) { null }
            if (stripBmp != null) {
                try {
                    val bgColor = sampleQuadBorderMedianColor(bitmap, pixelQuad)
                    val canvas = Canvas(stripBmp)
                    canvas.drawColor(bgColor)
                    val m = Matrix().apply {
                        postTranslate(-cx, -cy)
                        postRotate(-angleDeg)
                        postTranslate(stripW * 0.5f, stripH * 0.5f)
                    }
                    canvas.drawBitmap(bitmap, m, Paint(Paint.FILTER_BITMAP_FLAG))

                    val localBox = Rect(
                        (padX - 1f).roundToInt().coerceIn(0, stripW - 2),
                        (padY - 1f).roundToInt().coerceIn(0, stripH - 2),
                        (stripW - padX + 1f).roundToInt().coerceIn(2, stripW),
                        (stripH - padY + 1f).roundToInt().coerceIn(2, stripH)
                    )
                    val localChars = ArrayList<OcrRecognizedChar>(graphemes.size)
                    val tightLocal = emitAlignedGraphemesWithSubComponents(
                        bitmap = stripBmp,
                        box = localBox,
                        lineStr = text,
                        lineIndex = lineIndex,
                        outChars = localChars
                    )
                    if (localChars.isNotEmpty()) {
                        val mapper = RectifiedLineStrip(
                            bitmap = stripBmp,
                            inkBox = tightLocal,
                            cachedInkGlyphs = emptyList(),
                            originCx = cx,
                            originCy = cy,
                            angleRad = angleRad,
                            angleDeg = angleDeg,
                            isAxisAligned = false,
                            fastLeft = 0,
                            fastTop = 0
                        )
                        for (ch in localChars) {
                            val cq = mapper.stripRectToImageQuad(ch.rect, flipped180 = false)
                            outChars.add(OcrRecognizedChar(ch.text, cq.boundingRect(), lineIndex, cq, isRtl = ch.isRtl))
                        }
                        return mapper.stripRectToImageQuad(tightLocal, flipped180 = false)
                    }
                } finally {
                    if (!stripBmp.isRecycled) stripBmp.recycle()
                }
            }
        }

        // Clipped or non-ink fallback: distribute weighted graphemes smoothly along TL -> TR (honoring UAX #9 Bidi)
        val weights = FloatArray(graphemes.size) { getRelativeGraphemeWeight(graphemes[it]) }
        val totalWeight = weights.sum().coerceAtLeast(0.001f)
        if (!OcrBidiUtils.containsRtlText(text)) {
            var acc = 0f
            for (i in graphemes.indices) {
                val u0 = acc / totalWeight
                acc += weights[i]
                val u1 = if (i == graphemes.lastIndex) 1f else (acc / totalWeight).coerceAtLeast(u0 + 0.001f)
                val cq = pixelQuad.subQuad(u0, 0f, u1, 1f)
                outChars.add(OcrRecognizedChar(graphemes[i], cq.boundingRect(), lineIndex, cq))
            }
            return pixelQuad
        }
        val bidi = OcrBidiUtils.computeBidiGraphemeLayout(text, graphemes)
        val visualQuads = arrayOfNulls<OcrQuad>(graphemes.size)
        var acc = 0f
        for (vIdx in bidi.visualToLogical.indices) {
            val logicalIdx = bidi.visualToLogical[vIdx]
            val u0 = acc / totalWeight
            acc += weights[logicalIdx]
            val u1 = if (vIdx == bidi.visualToLogical.lastIndex) 1f else (acc / totalWeight).coerceAtLeast(u0 + 0.001f)
            visualQuads[logicalIdx] = pixelQuad.subQuad(u0, 0f, u1, 1f)
        }
        for (i in graphemes.indices) {
            val cq = visualQuads[i] ?: pixelQuad
            outChars.add(OcrRecognizedChar(graphemes[i], cq.boundingRect(), lineIndex, cq, isRtl = bidi.logicalIsRtl[i]))
        }
        return pixelQuad
    }


    private fun detectTextLineBoxesHybrid(bitmap: Bitmap): List<DetectedTextBox> {
        val dbNetBoxes = runDbNetDetectionOnnx(bitmap)
        if (dbNetBoxes.isEmpty()) {
            val contrastBoxes = detectBipolarHighContrastLineBoxes(bitmap)
            return contrastBoxes
                .filter { isPlausibleTextContrastBox(bitmap, it) }
                .map { DetectedTextBox.fromRect(it, fromDbNet = false) }
        }

        /* Determine page text orientation BEFORE allocating the full-frame bipolar contrast map (~48 MB at 4K). */
        /* On tilted/vertical pages where DBNet already owns every oriented box and horizontal contrast recovery */
        /* would only chop sideways glyphs, skip detectBipolarHighContrastLineBoxes completely. */
        val dbElongated = dbNetBoxes.filter { it.quad.width() / it.quad.height().coerceAtLeast(1f) >= 1.8f }
        val dbDominantDeg = estimateDominantClusterAngleDeg(
            anglesDeg = dbElongated.map { it.angleDeg },
            weights = dbElongated.map { it.quad.width() },
            minClusterShare = 0.60f
        )
        val allowHorizontalContrastRecovery = dbDominantDeg == null || abs(dbDominantDeg) <= 12f
        val hasAxisAlignedDbBox = dbNetBoxes.any { it.curvedRibbon == null && abs(it.angleDeg) <= 4f && it.quad.isAxisAligned() }
        if (!allowHorizontalContrastRecovery && !hasAxisAlignedDbBox) {
            return sortDetectedBoxesReadingOrder(dbNetBoxes, bitmap.width)
        }

        val contrastBoxes = detectBipolarHighContrastLineBoxes(bitmap)
        if (contrastBoxes.isEmpty()) {
            return dbNetBoxes.map { box ->
                if (abs(box.angleDeg) <= 4f && box.quad.isAxisAligned()) {
                    DetectedTextBox.fromRect(tightenBoxToForegroundInk(bitmap, box.aabb), fromDbNet = true)
                } else {
                    box
                }
            }
        }

        /* Split horizontal DBNet boxes only when DBNet merged multiple vertical lines or wide table columns, */
        /* while preserving oriented/vertical DBNet OBBs intact so tilted lines are never chopped horizontally. */
        val merged = ArrayList<DetectedTextBox>(dbNetBoxes.size + contrastBoxes.size)
        for (dbDetected in dbNetBoxes) {
            if (dbDetected.curvedRibbon != null || abs(dbDetected.angleDeg) > 4f || !dbDetected.quad.isAxisAligned()) {
                merged.add(dbDetected)
                continue
            }
            val dbBox = dbDetected.aabb
            val insideDb = contrastBoxes.filter { cBox ->
                val interLeft = maxOf(dbBox.left, cBox.left)
                val interTop = maxOf(dbBox.top, cBox.top)
                val interRight = minOf(dbBox.right, cBox.right)
                val interBot = minOf(dbBox.bottom, cBox.bottom)
                if (interRight <= interLeft || interBot <= interTop) {
                    false
                } else {
                    val interArea = (interRight - interLeft).toLong() * (interBot - interTop).toLong()
                    val cArea = (cBox.width().toLong() * cBox.height().toLong()).coerceAtLeast(1L)
                    interArea.toFloat() / cArea.toFloat() > 0.70f
                }
            }

            val stackedLines = insideDb
                .filter { it.height() < dbBox.height() * 0.62f && it.height() >= dbBox.height() * 0.18f }
                .sortedBy { it.top }
            var stackedBands = 0
            var stackedCoverage = 0
            var bandBottom = Int.MIN_VALUE
            for (cBox in stackedLines) {
                if (cBox.top >= bandBottom - cBox.height() / 4) {
                    stackedBands++
                    stackedCoverage += cBox.height()
                    bandBottom = cBox.bottom
                } else if (cBox.bottom > bandBottom) {
                    stackedCoverage += cBox.bottom - bandBottom
                    bandBottom = cBox.bottom
                }
            }
            val isMultiLineSplit = stackedBands >= 2 && stackedCoverage >= dbBox.height() * 0.70f

            val isWideRow = (dbBox.width().toFloat() / dbBox.height().coerceAtLeast(1)) > 6.5f
            val columnSegments = insideDb.filter {
                it.width() < dbBox.width() * 0.65f && it.height() >= dbBox.height() * 0.55f
            }.sortedBy { it.left }
            val minColumnGap = dbBox.height() * 1.5f
            var hasColumnGutters = columnSegments.size >= 2
            for (segIdx in 1 until columnSegments.size) {
                if (columnSegments[segIdx].left - columnSegments[segIdx - 1].right < minColumnGap) {
                    hasColumnGutters = false
                    break
                }
            }
            val isMultiColumnSplit = isWideRow && hasColumnGutters

            when {
                isMultiLineSplit -> stackedLines.forEach { merged.add(DetectedTextBox.fromRect(it, fromDbNet = true)) }
                isMultiColumnSplit -> columnSegments.forEach { merged.add(DetectedTextBox.fromRect(it, fromDbNet = true)) }
                else -> merged.add(DetectedTextBox.fromRect(tightenBoxToForegroundInk(bitmap, dbBox), fromDbNet = true))
            }
        }

        /* Recover small or low-contrast horizontal lines missed by DBNet, skipping pages whose */
        /* dominant text is tilted/vertical where horizontal-only contrast boxes only chop sideways glyphs. */
        if (allowHorizontalContrastRecovery) {
            for (cBox in contrastBoxes) {
                val cQuad = OcrQuad.fromRect(cBox)
                val overlapsExisting = merged.any { existing ->
                    val rib = existing.curvedRibbon
                    if (rib != null && rib.overlapsQuad(cQuad)) {
                        true
                    } else {
                        val covA = computeQuadCoverageRatio(cQuad, existing.quad)
                        covA > 0.35f ||
                            computeQuadCoverageRatio(existing.quad, cQuad) > 0.35f ||
                            existing.quad.containsPoint(cQuad.centerX, cQuad.centerY, marginU = 6f, marginV = 6f)
                    }
                }
                if (!overlapsExisting && isPlausibleTextContrastBox(bitmap, cBox)) {
                    merged.add(DetectedTextBox.fromRect(cBox, fromDbNet = false))
                }
            }
        }

        return sortDetectedBoxesReadingOrder(merged, bitmap.width)
    }

    private fun runDbNetSinglePassLocked(bitmap: Bitmap, detScratch: OcrScratchBuffers): List<DetectedTextBox> =
        ortRunLock.read {
            val env = ortEnv ?: return@read emptyList()
            val det = detSession ?: return@read emptyList()
            runDbNetSinglePass(bitmap, env, det, detScratch)
        }

    private fun runDbNetDetectionOnnx(bitmap: Bitmap): List<DetectedTextBox> {
        ensureDetSessionLoaded() ?: return emptyList()
        /* Reuse one scratch workspace across full + tiled DBNet passes, then drop on return.
         * Acquire ortRunLock.read per individual pass so trimMemory() never waits across all 5 tiles. */
        val detScratch = OcrScratchBuffers()
        val fullBoxes = runDbNetSinglePassLocked(bitmap, detScratch)
        val origW = bitmap.width
        val origH = bitmap.height
        if (maxOf(origW, origH) < 1920 || origW < 256 || origH < 256) {
            return fullBoxes
        }
        if (!needsTiledDetection(fullBoxes.map { it.aabb }, maxOf(origW, origH))) {
            return fullBoxes
        }

        val merged = ArrayList<DetectedTextBox>(fullBoxes.size * 2)
        merged.addAll(fullBoxes)
        val tileW = (origW * 0.56f).roundToInt().coerceIn(256, origW)
        val tileH = (origH * 0.56f).roundToInt().coerceIn(256, origH)
        val xOffsets = intArrayOf(0, (origW - tileW).coerceAtLeast(0))
        val yOffsets = intArrayOf(0, (origH - tileH).coerceAtLeast(0))

        for (ty in yOffsets) {
            for (tx in xOffsets) {
                if (detSession == null) return merged
                val tileBmp = try { Bitmap.createBitmap(bitmap, tx, ty, tileW, tileH) } catch (_: Throwable) { null } ?: continue
                val tileBoxes = try {
                    runDbNetSinglePassLocked(tileBmp, detScratch)
                } finally {
                    if (tileBmp !== bitmap && !tileBmp.isRecycled) tileBmp.recycle()
                }
                for (tb in tileBoxes) {
                    val globalQuad = tb.quad.translate(tx.toFloat(), ty.toFloat())
                    val globalRibbon = tb.curvedRibbon?.translate(tx.toFloat(), ty.toFloat())
                    val rawAabb = globalRibbon?.boundingRect() ?: globalQuad.boundingRect()
                    val globalAabb = Rect(
                        rawAabb.left.coerceIn(0, (origW - 1).coerceAtLeast(0)),
                        rawAabb.top.coerceIn(0, (origH - 1).coerceAtLeast(0)),
                        rawAabb.right.coerceIn(1, origW.coerceAtLeast(1)),
                        rawAabb.bottom.coerceIn(1, origH.coerceAtLeast(1))
                    )
                    if (globalQuad.width() < 4f || globalQuad.height() < 4f) continue
                    val globalBox = DetectedTextBox(
                        quad = globalQuad,
                        aabb = globalAabb,
                        angleDeg = tb.angleDeg,
                        fromDbNet = true,
                        curvedRibbon = globalRibbon
                    )
                    val overlapsIdx = merged.indexOfFirst { ex ->
                        (ex.curvedRibbon?.overlapsQuad(globalQuad) == true) ||
                            (globalBox.curvedRibbon?.overlapsQuad(ex.quad) == true) ||
                            computeQuadCoverageRatio(globalQuad, ex.quad) >= 0.45f ||
                            computeQuadCoverageRatio(ex.quad, globalQuad) >= 0.45f
                    }
                    val touchesInternalSeam =
                        (tx > 0 && tb.aabb.left <= 6) ||
                        (tx + tileW < origW && tb.aabb.right >= tileW - 6) ||
                        (ty > 0 && tb.aabb.top <= 6) ||
                        (ty + tileH < origH && tb.aabb.bottom >= tileH - 6)
                    if (overlapsIdx < 0) {
                        merged.add(globalBox)
                    } else if (!touchesInternalSeam) {
                        val existing = merged[overlapsIdx]
                        if (existing.curvedRibbon == null && globalBox.curvedRibbon != null) {
                            merged[overlapsIdx] = globalBox
                        } else if (existing.curvedRibbon == null &&
                            globalBox.curvedRibbon == null &&
                            angularDiffMod180Deg(existing.angleDeg, globalBox.angleDeg) <= 12f
                        ) {
                            val exH = existing.quad.height()
                            val gbH = globalBox.quad.height()
                            val maxH = maxOf(exH, gbH)
                            val localBuf = FloatArray(4)
                            existing.quad.projectPointLocal(globalBox.quad.centerX, globalBox.quad.centerY, localBuf)
                            val perpOffset = abs(localBuf[1] - localBuf[3] * 0.5f)
                            if (perpOffset <= maxH * 0.5f && globalBox.quad.width() > existing.quad.width()) {
                                val combined = OcrQuad.enclosingSpan(listOf(existing.quad, globalBox.quad))
                                merged[overlapsIdx] = DetectedTextBox(
                                    quad = combined,
                                    aabb = combined.boundingRect(),
                                    angleDeg = combined.angleDeg(),
                                    fromDbNet = true
                                )
                            }
                        }
                    }
                }
            }
        }
        return merged
    }

    private fun ocrSessionOptions(intraOpThreads: Int, enableXnnpack: Boolean = true): OrtSession.SessionOptions =
        OrtSession.SessionOptions().apply {
            setOptimizationLevel(OrtSession.SessionOptions.OptLevel.ALL_OPT)
            setExecutionMode(OrtSession.SessionOptions.ExecutionMode.SEQUENTIAL)
            setInterOpNumThreads(1)
            setIntraOpNumThreads(intraOpThreads)
            addConfigEntry("session.intra_op.allow_spinning", "0")
            addConfigEntry("session.inter_op.allow_spinning", "0")
            if (enableXnnpack) {
                try {
                    addXnnpack(mapOf("intra_op_num_threads" to intraOpThreads.toString()))
                } catch (_: Throwable) {
                }
            }
        }

    internal fun needsTiledDetection(fullPassBoxes: List<Rect>, longestSidePx: Int): Boolean {
        if (fullPassBoxes.isEmpty()) return true
        val detScale = DET_MAX_SIDE.toFloat() / longestSidePx.coerceAtLeast(1)
        val smallestLineInDetPx = fullPassBoxes.minOf { it.height() } * detScale
        return smallestLineInDetPx < MIN_DET_LINE_HEIGHT_PX
    }

    private fun runDbNetSinglePass(
        bitmap: Bitmap,
        env: OrtEnvironment,
        det: OrtSession,
        scratch: OcrScratchBuffers
    ): List<DetectedTextBox> {
        return try {
            val origW = bitmap.width
            val origH = bitmap.height
            val maxSide = DET_MAX_SIDE
            val scale = minOf(1.0f, maxSide.toFloat() / maxOf(origW, origH).coerceAtLeast(1))
            val targetW = (((origW * scale).roundToInt() + 31) / 32 * 32).coerceIn(32, maxSide)
            val targetH = (((origH * scale).roundToInt() + 31) / 32 * 32).coerceIn(32, maxSide)

            val scaledDetBmp = if (targetW == origW && targetH == origH) {
                bitmap
            } else {
                bitmap.scale(targetW, targetH)
            }

            val planeSize = targetW * targetH
            val detPixels = scratch.ensurePixels(planeSize)
            scaledDetBmp.getPixels(detPixels, 0, targetW, 0, 0, targetW, targetH)
            if (scaledDetBmp !== bitmap) {
                scaledDetBmp.recycle()
            }

            val floatCount = 3 * planeSize
            val nchwArray = scratch.ensureNchw(floatCount)
            val gOffset = planeSize
            val rOffset = planeSize * 2

            for (i in 0 until planeSize) {
                val color = detPixels[i]
                val b = ((color and 0xFF) / 255.0f - 0.406f) / 0.225f
                val g = (((color ushr 8) and 0xFF) / 255.0f - 0.456f) / 0.224f
                val r = (((color ushr 16) and 0xFF) / 255.0f - 0.485f) / 0.229f
                nchwArray[i] = b
                nchwArray[gOffset + i] = g
                nchwArray[rOffset + i] = r
            }

            val detFloatBuf = scratch.copyToDirectFloatBuffer(nchwArray, floatCount)
            val detTensor = OnnxTensor.createTensor(
                env,
                detFloatBuf,
                longArrayOf(1L, 3L, targetH.toLong(), targetW.toLong())
            )
            val detected = ArrayList<DetectedTextBox>()
            detTensor.use {
                val inputName = det.inputNames.iterator().next()
                det.run(Collections.singletonMap(inputName, detTensor)).use { detResult ->
                    val outputValue = detResult.get(0).value
                    if (outputValue is Array<*>) {
                        @Suppress("UNCHECKED_CAST")
                        val probMap = outputValue[0] as? Array<Array<FloatArray>>
                        if (probMap != null && probMap.isNotEmpty()) {
                            detected.addAll(
                                postProcessDbNetOriented(
                                    probPlane = probMap[0],
                                    detW = targetW,
                                    detH = targetH,
                                    origW = origW,
                                    origH = origH,
                                    detIsPpOcrV6 = detIsPpOcrV6
                                )
                            )
                        }
                    }
                }
            }
            detected
        } catch (_: Throwable) {
            emptyList()
        }
    }

    /**
     * Runs the lightweight `PP-LCNet_x0_25_textline_ori` (`[1, 3, 80, 160]`) classifier and returns
     * the probability (`0f..1f`) that [cropBmp] is upside-down (`180°`), or `null` if unavailable.
     */
    internal fun predictTextlineOrientation180Prob(cropBmp: Bitmap): Float? {
        ensureOriSessionLoaded() ?: return null
        return ortRunLock.read {
            if (!isInitialized) return@read null
            val env = ortEnv ?: return@read null
            val ori = oriSession ?: return@read null
            val scratch = borrowRecScratch()
            try {
                val targetW = 160
                val targetH = 80
                val scaled = if (cropBmp.width == targetW && cropBmp.height == targetH) {
                    cropBmp
                } else {
                    cropBmp.scale(targetW, targetH)
                }
                val planeSize = targetW * targetH
                val pixels = scratch.ensurePixels(planeSize)
                scaled.getPixels(pixels, 0, targetW, 0, 0, targetW, targetH)
                if (scaled !== cropBmp) scaled.recycle()

                val floatCount = 3 * planeSize
                val nchw = scratch.ensureNchw(floatCount)
                val gOff = planeSize
                val rOff = planeSize * 2
                for (i in 0 until planeSize) {
                    val c = pixels[i]
                    val b = ((c and 0xFF) / 255.0f - 0.485f) / 0.229f
                    val g = (((c ushr 8) and 0xFF) / 255.0f - 0.456f) / 0.224f
                    val r = (((c ushr 16) and 0xFF) / 255.0f - 0.406f) / 0.225f
                    nchw[i] = b
                    nchw[gOff + i] = g
                    nchw[rOff + i] = r
                }
                val oriFloatBuf = scratch.copyToDirectFloatBuffer(nchw, floatCount)
                OnnxTensor.createTensor(env, oriFloatBuf, longArrayOf(1L, 3L, 80L, 160L)).use { tensor ->
                    val inputName = ori.inputNames.iterator().next()
                    ori.run(Collections.singletonMap(inputName, tensor)).use { res ->
                        val raw = res.get(0).value
                        val probs: FloatArray? = when (raw) {
                            is Array<*> -> raw.firstOrNull() as? FloatArray
                            is FloatArray -> raw
                            else -> null
                        }
                        if (probs != null && probs.size >= 2) {
                            val s0 = probs[0]
                            val s1 = probs[1]
                            val sum = s0 + s1
                            if (s0 >= -1e-3f && s1 >= -1e-3f && abs(sum - 1f) <= 0.05f) {
                                s1.coerceIn(0f, 1f)
                            } else {
                                val m = maxOf(s0, s1)
                                val e0 = exp((s0 - m).toDouble())
                                val e1 = exp((s1 - m).toDouble())
                                (e1 / (e0 + e1)).toFloat().coerceIn(0f, 1f)
                            }
                        } else {
                            null
                        }
                    }
                }
            } catch (_: Throwable) {
                null
            } finally {
                returnRecScratch(scratch)
            }
        }
    }


    /**
     * Aligns [lineStr] graphemes to the actual foreground ink sub-components (`subGlyphRects`)
     * inside [box]. Works when `subGlyphRects.size == nonSpaceGraphemes.size`, when letters touch
     * inside word clusters (`wordClusters.size == textWords.size`), or by proportionally mapping
     * words across the detected ink clusters.
     */
    private fun emitAlignedGraphemesWithSubComponents(
        bitmap: Bitmap,
        box: Rect,
        lineStr: String,
        lineIndex: Int,
        outChars: MutableList<OcrRecognizedChar>
    ): Rect {
        val graphemes = splitIntoGraphemes(lineStr)
        if (graphemes.isEmpty()) return box

        val subGlyphRects = segmentLineIntoGlyphRects(bitmap, box)
        if (subGlyphRects.isEmpty()) {
            emitGraphemesIntoBox(lineStr, box, lineIndex, outChars)
            return box
        }

        val tightLeft = subGlyphRects.minOf { it.left }.coerceAtLeast(box.left)
        val tightTop = subGlyphRects.minOf { it.top }.coerceAtLeast(box.top)
        val tightRight = subGlyphRects.maxOf { it.right }.clampTo(tightLeft + 2, box.right)
        val tightBottom = subGlyphRects.maxOf { it.bottom }.clampTo(tightTop + 2, box.bottom)
        val tightBox = Rect(tightLeft, tightTop, tightRight, tightBottom)

        // Connected cursive RTL scripts (Arabic) and mixed Bidi lines use UAX #9 visual-to-logical layout
        if (OcrBidiUtils.containsRtlText(lineStr)) {
            emitGraphemesIntoBox(lineStr, tightBox, lineIndex, outChars)
            return tightBox
        }

        val nonSpaceGraphemes = graphemes.filter { it.isNotBlank() }

        /* Case 1: Exact 1-to-1 match between connected ink components and non-space graphemes */
        if (subGlyphRects.size == nonSpaceGraphemes.size &&
            doGlyphRectsFollowGraphemeOrder(subGlyphRects, graphemes, tightBox)
        ) {
            var gIdx = 0
            for (g in graphemes) {
                if (g.isBlank()) {
                    val prevRight = outChars.lastOrNull { it.lineIndex == lineIndex }?.rect?.right ?: tightBox.left
                    val nextLeft = subGlyphRects.getOrNull(gIdx)?.left ?: tightBox.right
                    val spLeft = minOf(prevRight, nextLeft)
                    val spRight = maxOf(spLeft + 1, nextLeft)
                    outChars.add(OcrRecognizedChar(" ", Rect(spLeft, tightBox.top, spRight, tightBox.bottom), lineIndex))
                } else {
                    val r = subGlyphRects[gIdx++]
                    outChars.add(OcrRecognizedChar(g, Rect(r.left, tightBox.top, r.right, tightBox.bottom), lineIndex))
                }
            }
            return tightBox
        }

        /* Case 2: Group subGlyphRects into word clusters separated by inter-word gaps and match against words in lineStr */
        val medianH = subGlyphRects.map { it.height() }.sorted()[subGlyphRects.size / 2].toFloat().coerceAtLeast(8f)
        val wordGapThreshold = (medianH * 0.30f).coerceAtLeast(3.2f)
        val wordClusters = ArrayList<Rect>()
        for (r in subGlyphRects) {
            val prev = wordClusters.lastOrNull()
            if (prev != null && r.left - prev.right < wordGapThreshold) {
                wordClusters[wordClusters.lastIndex] = Rect(
                    minOf(prev.left, r.left),
                    minOf(prev.top, r.top),
                    maxOf(prev.right, r.right),
                    maxOf(prev.bottom, r.bottom)
                )
            } else {
                wordClusters.add(Rect(r))
            }
        }

        val textWords = lineStr.trim().split(Regex("\\s+")).filter { it.isNotEmpty() }
        if (wordClusters.size == textWords.size && textWords.isNotEmpty() &&
            doWordClustersMatchWordWidths(wordClusters, textWords)
        ) {
            for (wIdx in textWords.indices) {
                val clusterRect = wordClusters[wIdx]
                if (wIdx > 0) {
                    val prevRight = wordClusters[wIdx - 1].right
                    val spLeft = minOf(prevRight, clusterRect.left)
                    val spRight = maxOf(spLeft + 1, clusterRect.left)
                    outChars.add(OcrRecognizedChar(" ", Rect(spLeft, tightBox.top, spRight, tightBox.bottom), lineIndex))
                }
                emitGraphemesIntoBox(
                    lineText = textWords[wIdx],
                    box = Rect(clusterRect.left, tightBox.top, clusterRect.right, tightBox.bottom),
                    lineIndex = lineIndex,
                    outChars = outChars
                )
            }
            return tightBox
        }

        /* Case 3: Emit graphemes into the ink-tightened bounding box */
        emitGraphemesIntoBox(lineStr, tightBox, lineIndex, outChars)
        return tightBox
    }

    private fun doGlyphRectsFollowGraphemeOrder(glyphRects: List<Rect>, graphemes: List<String>, lineBox: Rect): Boolean {
        val weights = FloatArray(graphemes.size) { getRelativeGraphemeWeight(graphemes[it]) }
        val totalWeight = weights.sum().coerceAtLeast(0.001f)
        val lineWidth = lineBox.width().coerceAtLeast(1).toFloat()
        val maxCenterDrift = lineWidth / graphemes.size * 0.9f
        var consumedWeight = 0f
        var glyphIdx = 0
        for (i in graphemes.indices) {
            if (graphemes[i].isNotBlank()) {
                val expectedCenter = lineBox.left + lineWidth * (consumedWeight + weights[i] / 2f) / totalWeight
                if (abs(glyphRects[glyphIdx].exactCenterX() - expectedCenter) > maxCenterDrift) return false
                glyphIdx++
            }
            consumedWeight += weights[i]
        }
        return true
    }

    private fun doWordClustersMatchWordWidths(wordClusters: List<Rect>, textWords: List<String>): Boolean {
        val wordWeights = FloatArray(textWords.size) { idx ->
            var sum = 0f
            for (g in splitIntoGraphemes(textWords[idx])) sum += getRelativeGraphemeWeight(g)
            sum
        }
        val totalWeight = wordWeights.sum().coerceAtLeast(0.001f)
        val totalWidth = wordClusters.sumOf { it.width() }.toFloat().coerceAtLeast(1f)
        for (idx in textWords.indices) {
            val expectedShare = wordWeights[idx] / totalWeight
            val actualShare = wordClusters[idx].width() / totalWidth
            val tolerance = maxOf(expectedShare * 0.45f, 0.035f)
            if (abs(actualShare - expectedShare) > tolerance) return false
        }
        return true
    }

    private fun emitCharsUsingCtcSteps(
        ctcResult: CtcDecodeResult,
        paddedLeft: Int,
        paddedW: Int,
        boundedBox: Rect,
        lineIndex: Int,
        outChars: MutableList<OcrRecognizedChar>
    ) {
        val totalSteps = ctcResult.totalTimesteps.coerceAtLeast(1).toFloat()
        val stepToPx = paddedW.toFloat() / totalSteps
        val hasRtl = OcrBidiUtils.containsRtlText(ctcResult.text)
        val lineIsRtl = hasRtl && OcrBidiUtils.isLinePrimarilyRtl(ctcResult.text)
        val tokRtlFlags = if (hasRtl) {
            OcrBidiUtils.computeLogicalTokenRtlFlags(ctcResult.tokens, lineIsRtl)
        } else {
            null
        }
        var prevRight = boundedBox.left
        for ((idx, tok) in ctcResult.tokens.withIndex()) {
            val rawL = (paddedLeft + (tok.startStep - 0.35f) * stepToPx).roundToInt()
            val rawR = (paddedLeft + (tok.endStep + 1.35f) * stepToPx).roundToInt()
            val cLeft = if (hasRtl) {
                rawL.clampTo(boundedBox.left, boundedBox.right - 1)
            } else {
                maxOf(prevRight, rawL.clampTo(boundedBox.left, boundedBox.right - 1))
            }
            val cRight = if (!hasRtl && idx == ctcResult.tokens.lastIndex) {
                maxOf(cLeft + 1, rawR.clampTo(cLeft + 1, boundedBox.right))
            } else {
                rawR.clampTo(cLeft + 1, boundedBox.right)
            }
            val tokIsRtl = tokRtlFlags?.getOrElse(idx) { lineIsRtl } ?: false
            val graphemes = splitIntoGraphemes(tok.text)
            if (graphemes.size <= 1) {
                val r = Rect(cLeft, boundedBox.top, cRight, boundedBox.bottom)
                outChars.add(OcrRecognizedChar(tok.text, r, lineIndex, OcrQuad.fromRect(r), isRtl = tokIsRtl))
            } else {
                emitGraphemesIntoBox(tok.text, Rect(cLeft, boundedBox.top, cRight, boundedBox.bottom), lineIndex, outChars)
            }
            if (!hasRtl) prevRight = cRight
        }
    }

    private class RectifiedLineStrip(
        val bitmap: Bitmap,
        val inkBox: Rect,
        val cachedInkGlyphs: List<Rect>,
        val originCx: Float,
        val originCy: Float,
        val angleRad: Float,
        val angleDeg: Float,
        val isAxisAligned: Boolean,
        val fastLeft: Int,
        val fastTop: Int,
        val invHomography: Matrix? = null,
        val rawOffsetX: Float = 0f,
        val rawOffsetY: Float = 0f,
        val curvedRibbon: OcrCurvedRibbon? = null,
        val curvedRawHeight: Float = 0f
    ) {
        fun stripRectToImageQuad(localRect: Rect, flipped180: Boolean): OcrQuad {
            val l = localRect.left.toFloat()
            val t = localRect.top.toFloat()
            val r = localRect.right.toFloat()
            val b = localRect.bottom.toFloat()
            val ribbon = curvedRibbon
            if (ribbon != null) {
                val w = bitmap.width.toFloat()
                val h = bitmap.height.toFloat()
                val rawH = curvedRawHeight.coerceAtLeast(1f)
                val outPt = FloatArray(2)
                fun mapCorner(sx: Float, sy: Float): Pair<Float, Float> {
                    val rx = rawOffsetX + if (flipped180) (w - sx) else sx
                    val ry = rawOffsetY + if (flipped180) (h - sy) else sy
                    ribbon.mapStripPointToImage(rx, ry, rawH, outPt)
                    return outPt[0] to outPt[1]
                }
                val (tlX, tlY) = mapCorner(l, t)
                val (trX, trY) = mapCorner(r, t)
                val (brX, brY) = mapCorner(r, b)
                val (blX, blY) = mapCorner(l, b)
                return OcrQuad(tlX, tlY, trX, trY, brX, brY, blX, blY)
            }
            val invH = invHomography
            if (invH != null) {
                val w = bitmap.width.toFloat()
                val h = bitmap.height.toFloat()
                val pts = if (flipped180) {
                    floatArrayOf(
                        rawOffsetX + (w - l), rawOffsetY + (h - t),
                        rawOffsetX + (w - r), rawOffsetY + (h - t),
                        rawOffsetX + (w - r), rawOffsetY + (h - b),
                        rawOffsetX + (w - l), rawOffsetY + (h - b)
                    )
                } else {
                    floatArrayOf(
                        rawOffsetX + l, rawOffsetY + t,
                        rawOffsetX + r, rawOffsetY + t,
                        rawOffsetX + r, rawOffsetY + b,
                        rawOffsetX + l, rawOffsetY + b
                    )
                }
                invH.mapPoints(pts)
                return OcrQuad(
                    tlX = pts[0], tlY = pts[1],
                    trX = pts[2], trY = pts[3],
                    brX = pts[4], brY = pts[5],
                    blX = pts[6], blY = pts[7]
                )
            }
            if (isAxisAligned && !flipped180) {
                return OcrQuad(
                    tlX = fastLeft + l, tlY = fastTop + t,
                    trX = fastLeft + r, trY = fastTop + t,
                    brX = fastLeft + r, brY = fastTop + b,
                    blX = fastLeft + l, blY = fastTop + b
                )
            }
            val w = bitmap.width.toFloat()
            val h = bitmap.height.toFloat()
            if (isAxisAligned && flipped180) {
                val x0 = fastLeft + (w - l)
                val y0 = fastTop + (h - t)
                val x1 = fastLeft + (w - r)
                val y1 = fastTop + (h - b)
                return OcrQuad(
                    tlX = x0, tlY = y0,
                    trX = x1, trY = y0,
                    brX = x1, brY = y1,
                    blX = x0, blY = y1
                )
            }
            val halfW = w * 0.5f
            val halfH = h * 0.5f
            val cosA = cos(angleRad)
            val sinA = sin(angleRad)
            fun mapX(sx: Float, sy: Float): Float {
                val dx = if (flipped180) halfW - sx else sx - halfW
                val dy = if (flipped180) halfH - sy else sy - halfH
                return originCx + dx * cosA - dy * sinA
            }
            fun mapY(sx: Float, sy: Float): Float {
                val dx = if (flipped180) halfW - sx else sx - halfW
                val dy = if (flipped180) halfH - sy else sy - halfH
                return originCy + dx * sinA + dy * cosA
            }
            return OcrQuad(
                tlX = mapX(l, t), tlY = mapY(l, t),
                trX = mapX(r, t), trY = mapY(r, t),
                brX = mapX(r, b), brY = mapY(r, b),
                blX = mapX(l, b), blY = mapY(l, b)
            )
        }
    }

    private fun sampleQuadBorderMedianColor(bitmap: Bitmap, quad: OcrQuad): Int {
        val w = bitmap.width.coerceAtLeast(1)
        val h = bitmap.height.coerceAtLeast(1)
        val reds = IntArray(16)
        val greens = IntArray(16)
        val blues = IntArray(16)
        var n = 0
        fun sampleAt(u: Float, v: Float) {
            if (n >= 16) return
            val px = quad.pointAtX(u, v).roundToInt().coerceIn(0, w - 1)
            val py = quad.pointAtY(u, v).roundToInt().coerceIn(0, h - 1)
            val c = bitmap[px, py]
            reds[n] = (c ushr 16) and 0xFF
            greens[n] = (c ushr 8) and 0xFF
            blues[n] = c and 0xFF
            n++
        }
        for (i in 0 until 6) {
            val u = (i + 0.5f) / 6f
            sampleAt(u, -0.06f)
            sampleAt(u, 1.06f)
        }
        for (i in 0 until 2) {
            val v = (i + 0.5f) / 2f
            sampleAt(-0.04f, v)
            sampleAt(1.04f, v)
        }
        reds.sort(0, n)
        greens.sort(0, n)
        blues.sort(0, n)
        val mid = n / 2
        return Color.rgb(reds[mid], greens[mid], blues[mid])
    }

    /**
     * Detects merged stacked lines or wide table-column gutters inside an already-rectified
     * horizontal [rawStrip] so dense tilted paragraphs and tilted multi-column tables are split
     * cleanly along their true reading axis without detaching diacritics.
     */
    private fun splitRectifiedStripSubRegions(rawStrip: Bitmap): List<Rect> {
        val w = rawStrip.width
        val h = rawStrip.height
        val full = listOf(Rect(0, 0, w, h))
        if (w < 12 || h < 12) return full
        val shouldTryVertSplit = h >= 28
        val shouldTryHorizSplit = w.toFloat() / h.coerceAtLeast(1) > 6.0f
        if (!shouldTryVertSplit && !shouldTryHorizSplit) return full

        val pixels = IntArray(w * h)
        rawStrip.getPixels(pixels, 0, w, 0, 0, w, h)
        val fgMask = binarizeCropBipolar(pixels, w, h) ?: return full

        // Step 1: Horizontal projection valleys to split merged stacked tilted lines
        val verticalBands = ArrayList<IntRange>()
        if (shouldTryVertSplit) {
            val rowCounts = IntArray(h)
            var maxRowCount = 0
            for (y in 0 until h) {
                val off = y * w
                var c = 0
                for (x in 0 until w) if (fgMask[off + x]) c++
                rowCounts[y] = c
                if (c > maxRowCount) maxRowCount = c
            }
            if (maxRowCount >= 4) {
                val isNarrowOrSquare = w * 100 <= h * 145
                // Never slice narrow/square single-glyph crops (e.g. "E", "4", "Δ", "電") through
                // continuous vertical/diagonal strokes or small intra-character radical gaps.
                val valleyThreshold = if (isNarrowOrSquare) 0 else maxOf(1, (maxRowCount * 0.10f).roundToInt())
                val rawRanges = ArrayList<IntRange>()
                var inBand = false
                var bandStart = 0
                for (y in 0 until h) {
                    if (rowCounts[y] > valleyThreshold) {
                        if (!inBand) {
                            inBand = true
                            bandStart = y
                        }
                    } else if (inBand) {
                        if (y - bandStart >= 3) rawRanges.add(bandStart until y)
                        inBand = false
                    }
                }
                if (inBand && h - bandStart >= 3) rawRanges.add(bandStart until h)

                if (isNarrowOrSquare && rawRanges.size >= 2) {
                    val minInterLineGap = maxOf(4, (h * 0.16f).roundToInt())
                    val minBandHeight = maxOf(10, (w * 0.55f).roundToInt())
                    val hasGenuineStackedLines = (0 until rawRanges.size - 1).any { idx ->
                        val gap = rawRanges[idx + 1].first - rawRanges[idx].last - 1
                        val h1 = rawRanges[idx].last - rawRanges[idx].first + 1
                        val h2 = rawRanges[idx + 1].last - rawRanges[idx + 1].first + 1
                        gap >= minInterLineGap && h1 >= minBandHeight && h2 >= minBandHeight
                    }
                    if (!hasGenuineStackedLines) {
                        rawRanges.clear()
                    }
                }

                if (rawRanges.size >= 2) {
                    val tallest = rawRanges.maxOf { it.last - it.first + 1 }
                    val merged = ArrayList<IntRange>(rawRanges.size)
                    var idx = 0
                    while (idx < rawRanges.size) {
                        val range = rawRanges[idx]
                        val isShort = (range.last - range.first + 1) * 100 < tallest * 45
                        if (isShort) {
                            val prev = merged.lastOrNull()
                            val next = rawRanges.getOrNull(idx + 1)
                            val gapPrev = if (prev != null) range.first - prev.last else Int.MAX_VALUE
                            val gapNext = if (next != null) next.first - range.last else Int.MAX_VALUE
                            if (next != null && gapNext < gapPrev) {
                                rawRanges[idx + 1] = range.first..next.last
                                idx++
                                continue
                            }
                            if (prev != null) {
                                merged[merged.lastIndex] = prev.first..range.last
                                idx++
                                continue
                            }
                        }
                        merged.add(range)
                        idx++
                    }
                    if (merged.size >= 2) {
                        // Drop thin border-bleed slivers clipped at y==0 or y==h-1 (peeking adjacent lines
                        // caught inside DBNet unclipping margins) rather than splitting them into ghost lines.
                        val centerBand = merged.minByOrNull { abs((it.first + it.last) * 0.5f - h * 0.5f) }
                        val centerH = centerBand?.let { it.last - it.first + 1 } ?: tallest
                        val keptBands = merged.filter { yr ->
                            val bh = yr.last - yr.first + 1
                            val touchesBorder = yr.first <= 1 || yr.last >= h - 2
                            val isBorderBleed = touchesBorder && yr != centerBand && bh < centerH * 0.72f
                            if (isBorderBleed || bh < 8) {
                                false
                            } else {
                                var minX = w
                                var maxX = -1
                                for (y in yr) {
                                    val off = y * w
                                    for (x in 0 until w) {
                                        if (fgMask[off + x]) {
                                            if (x < minX) minX = x
                                            if (x > maxX) maxX = x
                                        }
                                    }
                                }
                                val spanX = maxX - minX + 1
                                maxX >= minX && spanX >= maxOf(10, (w * 0.20f).roundToInt()) &&
                                    (yr == centerBand || bh >= tallest * 0.55f)
                            }
                        }
                        if (keptBands.isNotEmpty()) {
                            verticalBands.addAll(keptBands)
                        }
                    }
                }
            }
        }
        if (verticalBands.isEmpty()) verticalBands.add(0 until h)

        // Step 2: Vertical projection gutters to split wide tilted table columns
        val outRegions = ArrayList<Rect>(verticalBands.size * 2)
        for (yRange in verticalBands) {
            val bandTop = yRange.first
            val bandBot = yRange.last + 1
            val bandH = (bandBot - bandTop).coerceAtLeast(1)

            var bandMinX = w
            var bandMaxX = -1
            for (y in bandTop until bandBot) {
                val off = y * w
                for (x in 0 until w) {
                    if (fgMask[off + x]) {
                        if (x < bandMinX) bandMinX = x
                        if (x > bandMaxX) bandMaxX = x
                    }
                }
            }
            if (bandMaxX < bandMinX) continue
            val bandW = bandMaxX - bandMinX + 1

            if (bandW.toFloat() / bandH > 6.0f) {
                val minGutter = maxOf((bandH * 1.65f).roundToInt(), 12)
                val segs = ArrayList<IntRange>()
                var segStart = -1
                var lastInkX = -1
                var segPixels = 0
                fun flushColSeg(x0: Int, x1: Int, pxCount: Int) {
                    if (x1 >= x0 && pxCount >= 12 && (x1 - x0 + 1) >= (bandH * 0.75f).roundToInt().coerceAtLeast(6)) {
                        segs.add(x0..x1)
                    }
                }
                for (x in bandMinX..bandMaxX) {
                    var colInk = 0
                    for (y in bandTop until bandBot) if (fgMask[y * w + x]) colInk++
                    if (colInk > 0) {
                        if (segStart < 0) {
                            segStart = x
                            segPixels = colInk
                        } else if (x - lastInkX > minGutter) {
                            flushColSeg(segStart, lastInkX, segPixels)
                            segStart = x
                            segPixels = colInk
                        } else {
                            segPixels += colInk
                        }
                        lastInkX = x
                    }
                }
                if (segStart >= 0 && lastInkX >= segStart) flushColSeg(segStart, lastInkX, segPixels)
                if (segs.size >= 2) {
                    for (seg in segs) {
                        outRegions.add(Rect(seg.first, bandTop, (seg.last + 1).coerceAtMost(w), bandBot))
                    }
                    continue
                }
            }
            outRegions.add(Rect(bandMinX, bandTop, (bandMaxX + 1).coerceAtMost(w), bandBot))
        }
        return if (outRegions.isNotEmpty()) outRegions else full
    }

    private fun extractRectifiedLineStrips(bitmap: Bitmap, detected: DetectedTextBox): List<RectifiedLineStrip> {
        val ribbon = detected.curvedRibbon
        if (ribbon != null) {
            return extractCurvedRibbonStrips(bitmap, ribbon)
        }
        val isHorizontalFastPath = detected.quad.isAxisAligned() &&
            abs(detected.angleDeg) < 0.5f &&
            !(detected.aabb.height() > detected.aabb.width() * 2.2f && detected.aabb.height() >= 36)

        if (isHorizontalFastPath) {
            val rawBox = detected.aabb
            val bxL = rawBox.left.coerceIn(0, (bitmap.width - 2).coerceAtLeast(0))
            val bxT = rawBox.top.coerceIn(0, (bitmap.height - 2).coerceAtLeast(0))
            val bxW = rawBox.width().coerceIn(1, (bitmap.width - bxL).coerceAtLeast(1))
            val bxH = rawBox.height().coerceIn(1, (bitmap.height - bxT).coerceAtLeast(1))
            if (bxW < 3 || bxH < 4) return emptyList()

            // Split dense stacked horizontal lines or wide table columns even on the horizontal fast-path
            if (bxH >= 28 || bxW.toFloat() / bxH.coerceAtLeast(1) > 6.0f) {
                val rawCrop = try { Bitmap.createBitmap(bitmap, bxL, bxT, bxW, bxH) } catch (_: Throwable) { null }
                if (rawCrop != null) {
                    val splitRegions = try {
                        splitRectifiedStripSubRegions(rawCrop)
                    } catch (_: Throwable) {
                        emptyList()
                    } finally {
                        if (rawCrop !== bitmap && !rawCrop.isRecycled) rawCrop.recycle()
                    }
                    val hasRealSplit = splitRegions.size > 1 || (
                        splitRegions.size == 1 && (
                            splitRegions[0].top > 2 || splitRegions[0].bottom < bxH - 2
                        )
                    )
                    if (hasRealSplit) {
                        val bgColor = sampleQuadBorderMedianColor(bitmap, detected.quad)
                        val outStrips = ArrayList<RectifiedLineStrip>(splitRegions.size)
                        for (reg in splitRegions) {
                            val subGlobal = Rect(
                                (bxL + reg.left).coerceIn(0, (bitmap.width - 2).coerceAtLeast(0)),
                                (bxT + reg.top).coerceIn(0, (bitmap.height - 2).coerceAtLeast(0)),
                                (bxL + reg.right).coerceIn(1, bitmap.width),
                                (bxT + reg.bottom).coerceIn(1, bitmap.height)
                            )
                            if (subGlobal.width() < 3 || subGlobal.height() < 4) continue
                            val subGlyphs = segmentLineIntoGlyphRects(bitmap, subGlobal)
                            val tightened = if (subGlyphs.isNotEmpty()) {
                                val minL = subGlyphs.minOf { it.left }.coerceAtLeast(subGlobal.left)
                                val minT = subGlyphs.minOf { it.top }.coerceAtLeast(subGlobal.top)
                                val maxR = subGlyphs.maxOf { it.right }.clampTo(minL + 2, subGlobal.right)
                                val maxB = subGlyphs.maxOf { it.bottom }.clampTo(minT + 2, subGlobal.bottom)
                                Rect(minL, minT, maxR, maxB)
                            } else {
                                subGlobal
                            }
                            val padX = (tightened.height() * 0.14f).roundToInt().coerceIn(2, 10)
                            val padY = (tightened.height() * 0.10f).roundToInt().coerceIn(1, 6)
                            val paddedW = (tightened.width() + padX * 2).coerceAtLeast(4)
                            val paddedH = (tightened.height() + padY * 2).coerceAtLeast(4)
                            val paddedBmp = try { createBitmap(paddedW, paddedH) } catch (_: Throwable) { continue }
                            val padCanvas = Canvas(paddedBmp)
                            padCanvas.drawColor(bgColor)
                            padCanvas.drawBitmap(
                                bitmap,
                                tightened,
                                Rect(padX, padY, padX + tightened.width(), padY + tightened.height()),
                                null
                            )
                            val fastLeft = tightened.left - padX
                            val fastTop = tightened.top - padY
                            val inkBoxLocal = Rect(padX, padY, padX + tightened.width(), padY + tightened.height())
                            val glyphsLocal = subGlyphs.map { g ->
                                Rect(
                                    (g.left - fastLeft).coerceIn(0, paddedW - 1),
                                    (g.top - fastTop).coerceIn(0, paddedH - 1),
                                    (g.right - fastLeft).coerceIn(1, paddedW),
                                    (g.bottom - fastTop).coerceIn(1, paddedH)
                                )
                            }
                            outStrips.add(
                                RectifiedLineStrip(
                                    bitmap = paddedBmp,
                                    inkBox = inkBoxLocal,
                                    cachedInkGlyphs = glyphsLocal,
                                    originCx = fastLeft + paddedW * 0.5f,
                                    originCy = fastTop + paddedH * 0.5f,
                                    angleRad = 0f,
                                    angleDeg = 0f,
                                    isAxisAligned = true,
                                    fastLeft = fastLeft,
                                    fastTop = fastTop
                                )
                            )
                        }
                        if (outStrips.isNotEmpty()) return outStrips
                    }
                }
            }

            val rawGlyphs = segmentLineIntoGlyphRects(bitmap, rawBox)
            val box = if (rawGlyphs.isNotEmpty()) {
                val minL = rawGlyphs.minOf { it.left }.coerceAtLeast(rawBox.left)
                val minT = rawGlyphs.minOf { it.top }.coerceAtLeast(rawBox.top)
                val maxR = rawGlyphs.maxOf { it.right }.clampTo(minL + 2, rawBox.right)
                val maxB = rawGlyphs.maxOf { it.bottom }.clampTo(minT + 2, rawBox.bottom)
                Rect(minL, minT, maxR, maxB)
            } else {
                rawBox
            }
            val cropLeft = box.left.coerceIn(0, (bitmap.width - 2).coerceAtLeast(0))
            val cropTop = box.top.coerceIn(0, (bitmap.height - 2).coerceAtLeast(0))
            val cropW = box.width().coerceIn(1, (bitmap.width - cropLeft).coerceAtLeast(1))
            val cropH = box.height().coerceIn(1, (bitmap.height - cropTop).coerceAtLeast(1))
            if (cropW < 3 || cropH < 4) return emptyList()

            val padX = (cropH * 0.14f).roundToInt().coerceIn(2, 10)
            val padY = (cropH * 0.10f).roundToInt().coerceIn(1, 6)
            val paddedLeft = (cropLeft - padX).coerceIn(0, (bitmap.width - 2).coerceAtLeast(0))
            val paddedTop = (cropTop - padY).coerceIn(0, (bitmap.height - 2).coerceAtLeast(0))
            val paddedW = (cropLeft + cropW + padX - paddedLeft).coerceIn(1, (bitmap.width - paddedLeft).coerceAtLeast(1))
            val paddedH = (cropTop + cropH + padY - paddedTop).coerceIn(1, (bitmap.height - paddedTop).coerceAtLeast(1))

            val paddedBmp = try {
                Bitmap.createBitmap(bitmap, paddedLeft, paddedTop, paddedW, paddedH)
            } catch (_: Throwable) {
                return emptyList()
            }
            val inkBoxLocal = Rect(
                cropLeft - paddedLeft,
                cropTop - paddedTop,
                cropLeft + cropW - paddedLeft,
                cropTop + cropH - paddedTop
            )
            val glyphsLocal = rawGlyphs.map { g ->
                Rect(
                    (g.left - paddedLeft).coerceIn(0, paddedW - 1),
                    (g.top - paddedTop).coerceIn(0, paddedH - 1),
                    (g.right - paddedLeft).coerceIn(1, paddedW),
                    (g.bottom - paddedTop).coerceIn(1, paddedH)
                )
            }
            return listOf(
                RectifiedLineStrip(
                    bitmap = paddedBmp,
                    inkBox = inkBoxLocal,
                    cachedInkGlyphs = glyphsLocal,
                    originCx = paddedLeft + paddedW * 0.5f,
                    originCy = paddedTop + paddedH * 0.5f,
                    angleRad = 0f,
                    angleDeg = 0f,
                    isAxisAligned = true,
                    fastLeft = paddedLeft,
                    fastTop = paddedTop
                )
            )
        }

        // Oriented / vertical / 3D perspective path: projective or affine warp directly into a tight horizontal strip
        val quad = if (detected.quad.isAxisAligned() && detected.aabb.height() > detected.aabb.width() * 2.2f) {
            OcrQuad.fromObb(
                cx = detected.aabb.exactCenterX(),
                cy = detected.aabb.exactCenterY(),
                width = detected.aabb.height().toFloat(),
                height = detected.aabb.width().toFloat(),
                angleRad = (PI / 2.0).toFloat()
            )
        } else {
            detected.quad
        }
        val usePerspectiveHomography = quad.isPerspective()
        val rawW = if (usePerspectiveHomography) {
            val topW = hypot(quad.trX - quad.tlX, quad.trY - quad.tlY)
            val botW = hypot(quad.brX - quad.blX, quad.brY - quad.blY)
            ceil(maxOf(topW, botW).toDouble()).toInt().coerceIn(4, maxOf(bitmap.width, bitmap.height) * 2)
        } else {
            ceil(quad.width().toDouble()).toInt().coerceIn(4, maxOf(bitmap.width, bitmap.height) * 2)
        }
        val rawH = if (usePerspectiveHomography) {
            val leftH = hypot(quad.blX - quad.tlX, quad.blY - quad.tlY)
            val rightH = hypot(quad.brX - quad.trX, quad.brY - quad.trY)
            ceil(maxOf(leftH, rightH).toDouble()).toInt().coerceIn(4, maxOf(bitmap.width, bitmap.height) * 2)
        } else {
            ceil(quad.height().toDouble()).toInt().coerceIn(4, maxOf(bitmap.width, bitmap.height) * 2)
        }
        if (rawW < 4 || rawH < 4) return emptyList()

        val cx = quad.centerX
        val cy = quad.centerY
        val angleRad = quad.angleRad()
        val angleDeg = quad.angleDeg()
        val bgColor = sampleQuadBorderMedianColor(bitmap, quad)

        val rawStrip = try { createBitmap(rawW, rawH) } catch (_: Throwable) { return emptyList() }
        val resultStrips = ArrayList<RectifiedLineStrip>(2)
        try {
            val canvas = Canvas(rawStrip)
            canvas.drawColor(bgColor)
            var invHomography: Matrix? = null
            if (usePerspectiveHomography) {
                val srcPts = floatArrayOf(
                    quad.tlX, quad.tlY,
                    quad.trX, quad.trY,
                    quad.brX, quad.brY,
                    quad.blX, quad.blY
                )
                val dstPts = floatArrayOf(
                    0f, 0f,
                    rawW.toFloat(), 0f,
                    rawW.toFloat(), rawH.toFloat(),
                    0f, rawH.toFloat()
                )
                val homography = Matrix()
                val inv = Matrix()
                if (homography.setPolyToPoly(srcPts, 0, dstPts, 0, 4) && homography.invert(inv)) {
                    canvas.drawBitmap(bitmap, homography, Paint(Paint.FILTER_BITMAP_FLAG))
                    invHomography = inv
                }
            }
            if (invHomography == null) {
                val matrix = Matrix().apply {
                    postTranslate(-cx, -cy)
                    postRotate(-angleDeg)
                    postTranslate(rawW * 0.5f, rawH * 0.5f)
                }
                canvas.drawBitmap(bitmap, matrix, Paint(Paint.FILTER_BITMAP_FLAG))
            }

            val subRegions = splitRectifiedStripSubRegions(rawStrip)
            val cosA = cos(angleRad)
            val sinA = sin(angleRad)

            for (region in subRegions) {
                val rawGlyphs = segmentLineIntoGlyphRects(rawStrip, region)
                val meaningfulGlyphs = rawGlyphs.filter { it.width() >= 2 || it.height() >= 2 }.ifEmpty { rawGlyphs }
                val tightened = if (meaningfulGlyphs.isNotEmpty()) {
                    val minL = meaningfulGlyphs.minOf { it.left }.coerceIn(region.left, (region.right - 2).coerceAtLeast(region.left))
                    val minT = meaningfulGlyphs.minOf { it.top }.coerceIn(region.top, (region.bottom - 2).coerceAtLeast(region.top))
                    val maxR = meaningfulGlyphs.maxOf { it.right }.clampTo(minL + 2, region.right)
                    val maxB = meaningfulGlyphs.maxOf { it.bottom }.clampTo(minT + 2, region.bottom)
                    if (maxR - minL >= 3 && maxB - minT >= 4) Rect(minL, minT, maxR, maxB) else region
                } else {
                    region
                }

                val inkH = tightened.height().coerceAtLeast(4)
                val padX = (inkH * 0.14f).roundToInt().coerceIn(2, 10)
                val padY = (inkH * 0.10f).roundToInt().coerceIn(1, 6)
                val pLeft = tightened.left - padX
                val pTop = tightened.top - padY
                val pRight = tightened.right + padX
                val pBot = tightened.bottom + padY
                val paddedW = (pRight - pLeft).coerceAtLeast(4)
                val paddedH = (pBot - pTop).coerceAtLeast(4)

                val paddedBmp = createBitmap(paddedW, paddedH)
                val padCanvas = Canvas(paddedBmp)
                padCanvas.drawColor(bgColor)
                val isTrimmedRegion = region.left > 0 || region.top > 0 || region.right < rawW || region.bottom < rawH
                if (subRegions.size > 1 || isTrimmedRegion) {
                    // Clip strictly to the active sub-region so dropped border-bleed slivers or neighboring lines never leak into padY
                    padCanvas.drawBitmap(
                        rawStrip,
                        region,
                        Rect(region.left - pLeft, region.top - pTop, region.right - pLeft, region.bottom - pTop),
                        null
                    )
                } else {
                    padCanvas.drawBitmap(rawStrip, -pLeft.toFloat(), -pTop.toFloat(), null)
                }

                val inkBoxLocal = Rect(
                    tightened.left - pLeft,
                    tightened.top - pTop,
                    tightened.right - pLeft,
                    tightened.bottom - pTop
                )
                val glyphsLocal = meaningfulGlyphs.map { g ->
                    Rect(
                        (g.left - pLeft).coerceIn(0, paddedW - 1),
                        (g.top - pTop).coerceIn(0, paddedH - 1),
                        (g.right - pLeft).coerceIn(1, paddedW),
                        (g.bottom - pTop).coerceIn(1, paddedH)
                    )
                }
                val pMidX = (pLeft + pRight) * 0.5f - rawW * 0.5f
                val pMidY = (pTop + pBot) * 0.5f - rawH * 0.5f
                val newCx = cx + pMidX * cosA - pMidY * sinA
                val newCy = cy + pMidX * sinA + pMidY * cosA

                resultStrips.add(
                    RectifiedLineStrip(
                        bitmap = paddedBmp,
                        inkBox = inkBoxLocal,
                        cachedInkGlyphs = glyphsLocal,
                        originCx = newCx,
                        originCy = newCy,
                        angleRad = angleRad,
                        angleDeg = angleDeg,
                        isAxisAligned = false,
                        fastLeft = 0,
                        fastTop = 0,
                        invHomography = invHomography,
                        rawOffsetX = pLeft.toFloat(),
                        rawOffsetY = pTop.toFloat()
                    )
                )
            }
            return resultStrips
        } catch (_: Throwable) {
            resultStrips.forEach { if (!it.bitmap.isRecycled) it.bitmap.recycle() }
            return emptyList()
        } finally {
            if (!rawStrip.isRecycled) rawStrip.recycle()
        }
    }

    /**
     * Unrolls a curved/arched [OcrCurvedRibbon] into a flat horizontal strip using piecewise
     * projective homography (`Matrix.setPolyToPoly`) across each adjacent station quad, then runs
     * ink tightening and padding so CTC recognition sees straight, level characters.
     */
    private fun unrollRibbonToBitmap(bitmap: Bitmap, ribbon: OcrCurvedRibbon, bgColor: Int): Bitmap? {
        val rawW = ceil(ribbon.totalArcLength.toDouble()).toInt().coerceIn(8, maxOf(bitmap.width, bitmap.height) * 2)
        val rawH = ceil(ribbon.ribbonHeight.toDouble()).toInt().coerceIn(6, maxOf(bitmap.width, bitmap.height))
        if (rawW < 8 || rawH < 6) return null
        val rawStrip = try { createBitmap(rawW, rawH) } catch (_: Throwable) { return null }
        val canvas = Canvas(rawStrip)
        canvas.drawColor(bgColor)
        val paint = Paint(Paint.FILTER_BITMAP_FLAG)
        val segMatrix = Matrix()
        val srcPts = FloatArray(8)
        val dstPts = FloatArray(8)
        for (k in 0 until ribbon.stationCount - 1) {
            val x0 = ribbon.cumArcLen[k]
            val x1 = ribbon.cumArcLen[k + 1]
            if (x1 - x0 < 0.5f) continue
            srcPts[0] = ribbon.topX[k]; srcPts[1] = ribbon.topY[k]
            srcPts[2] = ribbon.topX[k + 1]; srcPts[3] = ribbon.topY[k + 1]
            srcPts[4] = ribbon.botX[k + 1]; srcPts[5] = ribbon.botY[k + 1]
            srcPts[6] = ribbon.botX[k]; srcPts[7] = ribbon.botY[k]
            dstPts[0] = x0; dstPts[1] = 0f
            dstPts[2] = x1; dstPts[3] = 0f
            dstPts[4] = x1; dstPts[5] = rawH.toFloat()
            dstPts[6] = x0; dstPts[7] = rawH.toFloat()
            if (segMatrix.setPolyToPoly(srcPts, 0, dstPts, 0, 4)) {
                canvas.withClip(x0, 0f, x1 + 0.5f, rawH.toFloat()) {
                    drawBitmap(bitmap, segMatrix, paint)
                }
            }
        }
        return rawStrip
    }

    private fun extractMeaningfulCurvedGlyphs(rawStrip: Bitmap): List<Rect> {
        val rawW = rawStrip.width
        val rawH = rawStrip.height
        val rawGlyphs = segmentLineIntoGlyphRects(rawStrip, Rect(0, 0, rawW, rawH))
        val baseGlyphs = rawGlyphs.filter { it.width() >= 2 || it.height() >= 2 }.ifEmpty { rawGlyphs }
        if (baseGlyphs.size < 4) return baseGlyphs
        val medH = baseGlyphs.map { it.height() }.sorted()[baseGlyphs.size / 2].coerceAtLeast(6)
        return baseGlyphs.filterIndexed { idx, g ->
            val touchesLeft = idx == 0 && g.left <= 1 && g.width() < medH * 0.40f &&
                (baseGlyphs[1].left - g.right) > medH * 0.25f
            val touchesRight = idx == baseGlyphs.lastIndex && g.right >= rawW - 2 && g.width() < medH * 0.40f &&
                (g.left - baseGlyphs[idx - 1].right) > medH * 0.25f
            !touchesLeft && !touchesRight
        }.ifEmpty { baseGlyphs }
    }

    private fun extractCurvedRibbonStrips(bitmap: Bitmap, ribbon: OcrCurvedRibbon): List<RectifiedLineStrip> {
        val bgColor = sampleQuadBorderMedianColor(bitmap, ribbon.chordQuad())
        var activeRibbon = ribbon
        var rawStrip = unrollRibbonToBitmap(bitmap, activeRibbon, bgColor) ?: return emptyList()
        val resultStrips = ArrayList<RectifiedLineStrip>(1)
        try {
            var meaningfulGlyphs = extractMeaningfulCurvedGlyphs(rawStrip)
            // One-step ink-guided ribbon refinement: locks centerline and tangents onto true ink glyphs
            val refined = refineCurvedRibbonFromStripGlyphs(activeRibbon, rawStrip.height.toFloat(), meaningfulGlyphs)
            if (refined != null) {
                val refinedStrip = unrollRibbonToBitmap(bitmap, refined, bgColor)
                if (refinedStrip != null) {
                    if (!rawStrip.isRecycled) rawStrip.recycle()
                    rawStrip = refinedStrip
                    activeRibbon = refined
                    meaningfulGlyphs = extractMeaningfulCurvedGlyphs(rawStrip)
                }
            }
            val rawW = rawStrip.width
            val rawH = rawStrip.height
            val fullRegion = Rect(0, 0, rawW, rawH)
            val tightened = if (meaningfulGlyphs.isNotEmpty()) {
                val minL = meaningfulGlyphs.minOf { it.left }.coerceIn(0, (rawW - 2).coerceAtLeast(0))
                val minT = meaningfulGlyphs.minOf { it.top }.coerceIn(0, (rawH - 2).coerceAtLeast(0))
                val maxR = meaningfulGlyphs.maxOf { it.right }.clampTo(minL + 2, rawW)
                val maxB = meaningfulGlyphs.maxOf { it.bottom }.clampTo(minT + 2, rawH)
                if (maxR - minL >= 4 && maxB - minT >= 4) Rect(minL, minT, maxR, maxB) else fullRegion
            } else {
                fullRegion
            }

            val inkH = tightened.height().coerceAtLeast(4)
            val padX = (inkH * 0.14f).roundToInt().coerceIn(2, 10)
            val padY = (inkH * 0.10f).roundToInt().coerceIn(1, 6)
            val pLeft = tightened.left - padX
            val pTop = tightened.top - padY
            val pRight = tightened.right + padX
            val pBot = tightened.bottom + padY
            val paddedW = (pRight - pLeft).coerceAtLeast(4)
            val paddedH = (pBot - pTop).coerceAtLeast(4)

            val paddedBmp = createBitmap(paddedW, paddedH)
            val padCanvas = Canvas(paddedBmp)
            padCanvas.drawColor(bgColor)
            val isTrimmedCurved = tightened.left > 0 || tightened.top > 0 ||
                tightened.right < rawW || tightened.bottom < rawH
            if (isTrimmedCurved) {
                val dstRect = Rect(
                    tightened.left - pLeft,
                    tightened.top - pTop,
                    tightened.right - pLeft,
                    tightened.bottom - pTop
                )
                padCanvas.drawBitmap(rawStrip, tightened, dstRect, null)
            } else {
                padCanvas.drawBitmap(rawStrip, -pLeft.toFloat(), -pTop.toFloat(), null)
            }

            val inkBoxLocal = Rect(
                tightened.left - pLeft,
                tightened.top - pTop,
                tightened.right - pLeft,
                tightened.bottom - pTop
            )
            val glyphsLocal = meaningfulGlyphs.map { g ->
                Rect(
                    (g.left - pLeft).coerceIn(0, paddedW - 1),
                    (g.top - pTop).coerceIn(0, paddedH - 1),
                    (g.right - pLeft).coerceIn(1, paddedW),
                    (g.bottom - pTop).coerceIn(1, paddedH)
                )
            }
            val chord = activeRibbon.chordQuad()
            resultStrips.add(
                RectifiedLineStrip(
                    bitmap = paddedBmp,
                    inkBox = inkBoxLocal,
                    cachedInkGlyphs = glyphsLocal,
                    originCx = chord.centerX,
                    originCy = chord.centerY,
                    angleRad = chord.angleRad(),
                    angleDeg = chord.angleDeg(),
                    isAxisAligned = false,
                    fastLeft = 0,
                    fastTop = 0,
                    rawOffsetX = pLeft.toFloat(),
                    rawOffsetY = pTop.toFloat(),
                    curvedRibbon = activeRibbon,
                    curvedRawHeight = rawH.toFloat()
                )
            )
            return resultStrips
        } catch (_: Throwable) {
            resultStrips.forEach { if (!it.bitmap.isRecycled) it.bitmap.recycle() }
            return emptyList()
        } finally {
            if (!rawStrip.isRecycled) rawStrip.recycle()
        }
    }

    private data class StripRecOutcome(
        val result: CtcDecodeResult?,
        val flipped180: Boolean,
        val orientationAmbiguous: Boolean
    )

    private fun isRotationallySymmetricOrShort(text: String): Boolean {
        val compact = text.filter { !it.isWhitespace() }
        if (compact.length <= 4) return true
        return compact.all { it in "01689HILMNOSXZ-+=.*:/()" }
    }

    private fun recognizeRectifiedStrip(
        strip: RectifiedLineStrip,
        env: OrtEnvironment?,
        pageLexicon: Set<String>,
        preferredLanguageCode: String,
        stickySpecializedHead: RecHeadKind? = null,
        stickyBaseHead: RecHeadKind? = null,
        allowSpecializedLead: Boolean = true,
        assumeUprightFastPath: Boolean = false,
        forcedFlipped180: Boolean? = null
    ): StripRecOutcome {
        if (env == null || !hasAnyRecSession()) return StripRecOutcome(null, false, false)
        val bgMedian = sampleBorderMedianColor(strip.bitmap)
        val allowCascade = isPlausibleRectifiedStrip(
            stripBmp = strip.bitmap,
            precomputedGlyphs = strip.cachedInkGlyphs,
            allowContrastFallback = false
        )

        var flippedBmpCache: Bitmap? = null
        fun getOrCreateFlippedBmp(): Bitmap? {
            flippedBmpCache?.let { if (!it.isRecycled) return it }
            val created = rotateBitmapCopy(strip.bitmap, 180f, bgMedian)
            flippedBmpCache = created
            return created
        }

        try {
            if (forcedFlipped180 != null) {
                val res = if (forcedFlipped180) {
                    getOrCreateFlippedBmp()?.let { bmp ->
                        runRecHeadArbitration(
                            bmp, env, pageLexicon, preferredLanguageCode,
                            stickySpecializedHead, stickyBaseHead, allowSpecializedLead, allowCascade
                        )
                    }
                } else {
                    runRecHeadArbitration(
                        strip.bitmap, env, pageLexicon, preferredLanguageCode,
                        stickySpecializedHead, stickyBaseHead, allowSpecializedLead, allowCascade
                    )
                }
                return StripRecOutcome(res, forcedFlipped180, false)
            }

            val isSteepOrVertical = abs(strip.angleDeg) > 45f
            val inkAspect = strip.inkBox.width().toFloat() / strip.inkBox.height().coerceAtLeast(1)
            // PP-LCNet_x0_25_textline_ori (160x80) is trained on multi-char lines and mis-flips lone
            // single glyphs (e.g. Δ -> ∇, 6 -> 9, M -> W). Keep single horizontal glyphs upright first
            // and let the page-level 360° consensus pass flip them on upside-down 180° pages.
            val isSingleCharHorizontal = !isSteepOrVertical && abs(strip.angleDeg) < 12f &&
                inkAspect < 1.65f && strip.cachedInkGlyphs.size <= 2

            // Run lightweight PP-LCNet_x0_25_textline_ori (~1.5 ms) upfront unless >=3 consecutive
            // horizontal lines already proved this is an upright 0° page (if upright recognition is
            // weak, we immediately fall back to running textline_ori so upside-down footers still flip).
            val skipUpfrontOri = isSingleCharHorizontal || (assumeUprightFastPath && !isSteepOrVertical && abs(strip.angleDeg) < 12f)
            var prob180 = if (skipUpfrontOri) null else predictTextlineOrientation180Prob(strip.bitmap)
            // PP-LCNet_x0_25_textline_ori (trained on Latin/CJK) mistakes Devanagari's top shirorekha
            // headline bar for an upside-down underline. Guard horizontal strips with an unmistakable
            // upright shirorekha + hanging stems so upright Devanagari runs first instead of 180°.
            if (!isSteepOrVertical && prob180 != null && prob180 >= 0.55f &&
                OcrScriptGeometryPrioritizer.hasStrongUprightShirorekha(strip.bitmap)
            ) {
                prob180 = 0.20f
            }
            if (prob180 != null && prob180 >= 0.72f) {
                val flipRes = getOrCreateFlippedBmp()?.let { bmp ->
                    runRecHeadArbitration(
                        bmp, env, pageLexicon, preferredLanguageCode,
                        stickySpecializedHead, stickyBaseHead, allowSpecializedLead, allowCascade
                    )
                }
                if (flipRes != null && flipRes.text.isNotBlank() &&
                    flipRes.averageConfidence >= 0.74f && flipRes.arbitrationScore >= 0.65f
                ) {
                    return StripRecOutcome(flipRes, true, isRotationallySymmetricOrShort(flipRes.text))
                }
                val upRes = runRecHeadArbitration(
                    strip.bitmap, env, pageLexicon, preferredLanguageCode,
                    stickySpecializedHead, stickyBaseHead, allowSpecializedLead, allowCascade
                )
                return pickBetweenUprightAndFlipped(upRes, flipRes, isSteepOrVertical = true)
            }
            if (prob180 != null && prob180 <= 0.15f && isSteepOrVertical) {
                val upRes = runRecHeadArbitration(
                    strip.bitmap, env, pageLexicon, preferredLanguageCode,
                    stickySpecializedHead, stickyBaseHead, allowSpecializedLead, allowCascade
                )
                if (upRes != null && upRes.text.isNotBlank() &&
                    upRes.averageConfidence >= 0.74f && upRes.arbitrationScore >= 0.65f
                ) {
                    return StripRecOutcome(upRes, false, isRotationallySymmetricOrShort(upRes.text))
                }
                val flipRes = getOrCreateFlippedBmp()?.let { bmp ->
                    runRecHeadArbitration(
                        bmp, env, pageLexicon, preferredLanguageCode,
                        stickySpecializedHead, stickyBaseHead, allowSpecializedLead, allowCascade
                    )
                }
                return pickBetweenUprightAndFlipped(upRes, flipRes, isSteepOrVertical = true)
            }

            // Stage 1: run base Cyrillic/Latin + optional lead head ONCE upright (reused if cascade runs)
            val uprightState = runBaseAndLeadRecHeads(
                strip.bitmap, env, pageLexicon, preferredLanguageCode,
                stickySpecializedHead, stickyBaseHead, allowSpecializedLead
            )
            val uprightQuick = uprightState.best ?: uprightState.bestSpecialized
            val uprightStrong = uprightQuick != null &&
                uprightQuick.text.isNotBlank() &&
                detectLeakedSpecializedHeadFromBase(uprightQuick) == null &&
                uprightQuick.averageConfidence >= 0.78f &&
                uprightQuick.arbitrationScore >= 0.70f &&
                computeTimelineCoverage(uprightQuick) >= 0.70f

            if (!isSteepOrVertical && uprightStrong && (prob180 == null || prob180 < 0.45f)) {
                return StripRecOutcome(uprightQuick, false, isRotationallySymmetricOrShort(uprightQuick.text))
            }

            if (skipUpfrontOri && !isSingleCharHorizontal && prob180 == null) {
                prob180 = predictTextlineOrientation180Prob(strip.bitmap)
                if (prob180 != null && prob180 >= 0.72f) {
                    val flipRes = getOrCreateFlippedBmp()?.let { bmp ->
                        runRecHeadArbitration(
                            bmp, env, pageLexicon, preferredLanguageCode,
                            stickySpecializedHead, stickyBaseHead, allowSpecializedLead, allowCascade
                        )
                    }
                    if (flipRes != null && flipRes.text.isNotBlank() &&
                        flipRes.averageConfidence >= 0.74f && flipRes.arbitrationScore >= 0.65f
                    ) {
                        return StripRecOutcome(flipRes, true, isRotationallySymmetricOrShort(flipRes.text))
                    }
                    val upRes = if (allowCascade) {
                        runSpecializedCascadeOnState(strip.bitmap, env, uprightState, pageLexicon)
                    } else {
                        uprightQuick
                    }
                    return pickBetweenUprightAndFlipped(upRes, flipRes, isSteepOrVertical = true)
                }
            }

            // Stage 2: run base heads ONCE at 180° when upright was weak or steep (reused if flipped cascade runs)
            var flipState: BaseArbitrationState? = null
            if (!isSingleCharHorizontal && (isSteepOrVertical || !uprightStrong || (prob180 != null && prob180 >= 0.35f))) {
                val flippedBmp = getOrCreateFlippedBmp()
                if (flippedBmp != null) {
                    flipState = runBaseAndLeadRecHeads(
                        flippedBmp, env, pageLexicon, preferredLanguageCode,
                        stickySpecializedHead, stickyBaseHead, allowSpecializedLead
                    )
                }
            }
            val flipQuick = flipState?.let { it.best ?: it.bestSpecialized }
            val quickWinner = pickBetweenUprightAndFlipped(uprightQuick, flipQuick, isSteepOrVertical = isSteepOrVertical)
            val qwRes = quickWinner.result
            val quickStrong = qwRes != null &&
                qwRes.text.isNotBlank() &&
                detectLeakedSpecializedHeadFromBase(qwRes) == null &&
                qwRes.averageConfidence >= 0.78f &&
                qwRes.arbitrationScore >= 0.68f &&
                computeTimelineCoverage(qwRes) >= 0.70f
            if (quickStrong || !allowCascade) {
                return quickWinner
            }

            // Stage 3: neither upright nor 180° Latin/Cyrillic nailed the strip -> run specialized multi-script
            // cascade directly on top of the ALREADY-COMPUTED base states (zero duplicate eslav/latin/lead runs).
            // Trust textline_ori over noisy Latin garbage when choosing which orientation cascades first.
            val tryFlippedFirst = when {
                isSingleCharHorizontal -> false
                prob180 != null && prob180 >= 0.55f -> true
                prob180 != null && prob180 <= 0.35f -> false
                else -> quickWinner.flipped180
            }

            fun runCascadeForOrientation(flipped: Boolean): CtcDecodeResult? {
                return if (flipped) {
                    val bmp = getOrCreateFlippedBmp() ?: return null
                    val st = flipState ?: runBaseAndLeadRecHeads(
                        bmp, env, pageLexicon, preferredLanguageCode,
                        stickySpecializedHead, stickyBaseHead, allowSpecializedLead
                    ).also { flipState = it }
                    runSpecializedCascadeOnState(bmp, env, st, pageLexicon)
                } else {
                    runSpecializedCascadeOnState(strip.bitmap, env, uprightState, pageLexicon)
                }
            }

            val primaryCasc = runCascadeForOrientation(tryFlippedFirst)
            val primaryStrongNative = primaryCasc != null && primaryCasc.text.isNotBlank() &&
                containsNativeScriptForHead(primaryCasc.text, primaryCasc.headKind) &&
                primaryCasc.averageConfidence >= 0.76f &&
                primaryCasc.arbitrationScore >= 0.68f &&
                (computeTimelineCoverage(primaryCasc) >= 0.60f ||
                    (countNonBlankChars(primaryCasc.text) in 1..2 &&
                        countDistinctNonHomoglyphNativeChars(primaryCasc.text, primaryCasc.headKind) >= 1 &&
                        primaryCasc.averageConfidence >= 0.88f))
            val primaryStrongGeneral = primaryCasc != null && primaryCasc.text.isNotBlank() &&
                primaryCasc.averageConfidence >= 0.80f &&
                primaryCasc.arbitrationScore >= 0.72f
            if (primaryStrongNative || primaryStrongGeneral) {
                return StripRecOutcome(primaryCasc, tryFlippedFirst, isRotationallySymmetricOrShort(primaryCasc.text))
            }

            // Skip burning a full 7-head upside-down cascade on confirmed-upright horizontal non-text artifacts
            // or single horizontal glyphs that already decoded plausibly upright. Never skip when the strip
            // exhibits an inverted shirorekha (180°-rotated Devanagari fools textline_ori into low prob180).
            val skipAltCascade = (isSingleCharHorizontal && primaryCasc != null && primaryCasc.averageConfidence >= 0.72f) ||
                (!tryFlippedFirst && !isSteepOrVertical &&
                    prob180 != null && prob180 <= 0.18f &&
                    (primaryCasc == null || !containsNativeScriptForHead(primaryCasc.text, primaryCasc.headKind)) &&
                    !OcrScriptGeometryPrioritizer.hasStrongInvertedShirorekha(strip.bitmap))
            if (skipAltCascade) {
                return StripRecOutcome(primaryCasc, false, primaryCasc != null && isRotationallySymmetricOrShort(primaryCasc.text))
            }

            val altCasc = runCascadeForOrientation(!tryFlippedFirst)
            return if (tryFlippedFirst) {
                pickBetweenUprightAndFlipped(altCasc, primaryCasc, isSteepOrVertical = isSteepOrVertical || prob180 == null)
            } else {
                pickBetweenUprightAndFlipped(primaryCasc, altCasc, isSteepOrVertical = isSteepOrVertical)
            }
        } finally {
            flippedBmpCache?.let { if (!it.isRecycled) it.recycle() }
        }
    }

    private fun pickBetweenUprightAndFlipped(
        uprightRes: CtcDecodeResult?,
        flipRes: CtcDecodeResult?,
        isSteepOrVertical: Boolean
    ): StripRecOutcome {
        if (flipRes == null || flipRes.text.isBlank()) {
            val ambig = uprightRes != null && isRotationallySymmetricOrShort(uprightRes.text)
            return StripRecOutcome(uprightRes, false, ambig)
        }
        if (uprightRes == null || uprightRes.text.isBlank()) {
            val ambig = isRotationallySymmetricOrShort(flipRes.text)
            return StripRecOutcome(flipRes, true, ambig)
        }
        val upScore = uprightRes.arbitrationScore + uprightRes.averageConfidence * 0.25f
        val flScore = flipRes.arbitrationScore + flipRes.averageConfidence * 0.25f
        val chooseFlip = if (isSteepOrVertical) {
            flScore > upScore
        } else {
            flipRes.arbitrationScore > uprightRes.arbitrationScore + 0.05f ||
                flipRes.averageConfidence >= uprightRes.averageConfidence + 0.08f
        }
        val winner = if (chooseFlip) flipRes else uprightRes
        val closeMargin = abs(flScore - upScore) < 0.14f
        return StripRecOutcome(winner, chooseFlip, closeMargin || isRotationallySymmetricOrShort(winner.text))
    }

    private fun emitStripCharsAligned(
        strip: RectifiedLineStrip,
        ctcResult: CtcDecodeResult,
        snappedText: String,
        flipped180: Boolean,
        lineIndex: Int,
        outChars: MutableList<OcrRecognizedChar>
    ): OcrQuad {
        val w = strip.bitmap.width
        val h = strip.bitmap.height
        val activeInkBox = if (!flipped180) {
            strip.inkBox
        } else {
            Rect(
                (w - strip.inkBox.right).coerceIn(0, (w - 2).coerceAtLeast(0)),
                (h - strip.inkBox.bottom).coerceIn(0, (h - 2).coerceAtLeast(0)),
                (w - strip.inkBox.left).coerceIn(1, w),
                (h - strip.inkBox.top).coerceIn(1, h)
            )
        }
        val subGlyphs = if (!flipped180) {
            strip.cachedInkGlyphs
        } else {
            strip.cachedInkGlyphs.asReversed().map { g ->
                Rect(
                    (w - g.right).coerceIn(0, (w - 1).coerceAtLeast(0)),
                    (h - g.bottom).coerceIn(0, (h - 1).coerceAtLeast(0)),
                    (w - g.left).coerceIn(1, w),
                    (h - g.top).coerceIn(1, h)
                )
            }
        }

        val localChars = ArrayList<OcrRecognizedChar>(snappedText.length + 2)
        val localLineBox: Rect = emitLocalStripGraphemes(
            subGlyphRects = subGlyphs,
            inkBox = activeInkBox,
            stripWidth = w,
            ctcResult = ctcResult,
            lineStr = snappedText,
            lineIndex = lineIndex,
            outLocalChars = localChars
        )

        for (lc in localChars) {
            val q = strip.stripRectToImageQuad(lc.rect, flipped180)
            outChars.add(OcrRecognizedChar(lc.text, q.boundingRect(), lineIndex, q, isRtl = lc.isRtl))
        }
        return strip.stripRectToImageQuad(localLineBox, flipped180)
    }

    private fun emitLocalStripGraphemes(
        subGlyphRects: List<Rect>,
        inkBox: Rect,
        stripWidth: Int,
        ctcResult: CtcDecodeResult,
        lineStr: String,
        lineIndex: Int,
        outLocalChars: MutableList<OcrRecognizedChar>
    ): Rect {
        val graphemes = splitIntoGraphemes(lineStr)
        if (graphemes.isEmpty()) return inkBox

        if (subGlyphRects.isEmpty()) {
            if (lineStr == ctcResult.text && ctcResult.tokens.isNotEmpty()) {
                emitCharsUsingCtcSteps(ctcResult, 0, stripWidth, inkBox, lineIndex, outLocalChars)
            } else {
                emitGraphemesIntoBox(lineStr, inkBox, lineIndex, outLocalChars)
            }
            return inkBox
        }

        val tightLeft = subGlyphRects.minOf { it.left }.coerceAtLeast(inkBox.left)
        val tightTop = subGlyphRects.minOf { it.top }.coerceAtLeast(inkBox.top)
        val tightRight = subGlyphRects.maxOf { it.right }.clampTo(tightLeft + 2, inkBox.right)
        val tightBottom = subGlyphRects.maxOf { it.bottom }.clampTo(tightTop + 2, inkBox.bottom)
        val tightBox = Rect(tightLeft, tightTop, tightRight, tightBottom)

        // Connected cursive RTL scripts (Arabic) and mixed Bidi lines use CTC visual steps or UAX #9 layout
        if (OcrBidiUtils.containsRtlText(lineStr)) {
            if (lineStr == ctcResult.text && ctcResult.tokens.isNotEmpty()) {
                emitCharsUsingCtcSteps(ctcResult, 0, stripWidth, tightBox, lineIndex, outLocalChars)
            } else {
                emitGraphemesIntoBox(lineStr, tightBox, lineIndex, outLocalChars)
            }
            return tightBox
        }

        val nonSpaceGraphemes = graphemes.filter { it.isNotBlank() }

        /* Case 1: Exact 1-to-1 match between connected ink components and non-space graphemes */
        if (subGlyphRects.size == nonSpaceGraphemes.size &&
            doGlyphRectsFollowGraphemeOrder(subGlyphRects, graphemes, tightBox)
        ) {
            var gIdx = 0
            for (g in graphemes) {
                if (g.isBlank()) {
                    val prevRight = outLocalChars.lastOrNull { it.lineIndex == lineIndex }?.rect?.right ?: tightBox.left
                    val nextLeft = subGlyphRects.getOrNull(gIdx)?.left ?: tightBox.right
                    val spLeft = minOf(prevRight, nextLeft)
                    val spRight = maxOf(spLeft + 1, nextLeft)
                    outLocalChars.add(OcrRecognizedChar(" ", Rect(spLeft, tightBox.top, spRight, tightBox.bottom), lineIndex))
                } else {
                    val r = subGlyphRects[gIdx++]
                    outLocalChars.add(OcrRecognizedChar(g, Rect(r.left, tightBox.top, r.right, tightBox.bottom), lineIndex))
                }
            }
            return tightBox
        }

        /* Case 2: Group subGlyphRects into word clusters separated by inter-word gaps and match against words */
        val medianH = subGlyphRects.map { it.height() }.sorted()[subGlyphRects.size / 2].toFloat().coerceAtLeast(8f)
        val wordGapThreshold = (medianH * 0.30f).coerceAtLeast(3.2f)
        val wordClusters = ArrayList<Rect>()
        for (r in subGlyphRects) {
            val prev = wordClusters.lastOrNull()
            if (prev != null && r.left - prev.right < wordGapThreshold) {
                wordClusters[wordClusters.lastIndex] = Rect(
                    minOf(prev.left, r.left),
                    minOf(prev.top, r.top),
                    maxOf(prev.right, r.right),
                    maxOf(prev.bottom, r.bottom)
                )
            } else {
                wordClusters.add(Rect(r))
            }
        }

        val textWords = lineStr.trim().split(Regex("\\s+")).filter { it.isNotEmpty() }
        if (wordClusters.size == textWords.size && textWords.isNotEmpty() &&
            doWordClustersMatchWordWidths(wordClusters, textWords)
        ) {
            for (wIdx in textWords.indices) {
                val clusterRect = wordClusters[wIdx]
                if (wIdx > 0) {
                    val prevRight = wordClusters[wIdx - 1].right
                    val spLeft = minOf(prevRight, clusterRect.left)
                    val spRight = maxOf(spLeft + 1, clusterRect.left)
                    outLocalChars.add(OcrRecognizedChar(" ", Rect(spLeft, tightBox.top, spRight, tightBox.bottom), lineIndex))
                }
                emitGraphemesIntoBox(
                    lineText = textWords[wIdx],
                    box = Rect(clusterRect.left, tightBox.top, clusterRect.right, tightBox.bottom),
                    lineIndex = lineIndex,
                    outChars = outLocalChars
                )
            }
            return tightBox
        }

        /* Case 3: When binarization degraded into giant shadow/noise blobs on a photo, trust CTC timesteps */
        val maxGlyphW = subGlyphRects.maxOfOrNull { it.width() } ?: 0
        val isDegenerateBlobbing = nonSpaceGraphemes.size >= 4 && (
            maxGlyphW > tightBox.width() * 0.55f ||
                subGlyphRects.size <= maxOf(2, nonSpaceGraphemes.size / 4)
            )
        if (isDegenerateBlobbing && lineStr == ctcResult.text && ctcResult.tokens.isNotEmpty()) {
            val beforeCount = outLocalChars.size
            emitCharsUsingCtcSteps(ctcResult, 0, stripWidth, tightBox, lineIndex, outLocalChars)
            val emittedNonBlank = outLocalChars.subList(beforeCount, outLocalChars.size).filter { it.text.isNotBlank() }
            return if (emittedNonBlank.isNotEmpty()) {
                val cL = emittedNonBlank.minOf { it.rect.left }
                val cR = emittedNonBlank.maxOf { it.rect.right }.coerceAtLeast(cL + 2)
                Rect(cL, tightBox.top, cR, tightBox.bottom)
            } else {
                tightBox
            }
        }

        /* Case 4: Emit graphemes proportionally into the ink-tightened bounding box */
        emitGraphemesIntoBox(lineStr, tightBox, lineIndex, outLocalChars)
        return tightBox
    }

    private data class RecognizedLineRecord(
        var line: OcrRecognizedLine,
        var chars: List<OcrRecognizedChar>,
        val detected: DetectedTextBox,
        val stripIndexInDetected: Int,
        var flipped180: Boolean,
        val ambiguousOrientation: Boolean,
        var score: Float
    )

    private fun angularDiff360Deg(a: Float, b: Float): Float {
        var d = abs((a - b) % 360f)
        if (d > 180f) d = 360f - d
        return d
    }

    private fun isSpecializedHead(kind: RecHeadKind): Boolean =
        kind != RecHeadKind.CYRILLIC_ESLAV && kind != RecHeadKind.LATIN

    private suspend fun recognizeDetectedBoxesPureRaster(
        bitmap: Bitmap,
        boxes: List<DetectedTextBox>,
        startLineIndex: Int = 0,
        pageLexicon: Set<String> = emptySet(),
        preferredLanguageCode: String = ""
    ): OcrResultPayload {
        if (boxes.isEmpty()) return OcrResultPayload(emptyList(), emptyList())

        val env = ortEnv
        val records = ArrayList<RecognizedLineRecord>(boxes.size)
        var lineIndex = startLineIndex
        var stickySpecializedHead: RecHeadKind? = null
        var consecutiveSpecializedMisses = 0
        var suppressSpecializedLead = false
        var consecutiveCyrillicWins = 0
        var consecutiveLatinWins = 0
        var consecutiveUprightWins = 0

        for (detected in boxes) {
            coroutineContext.ensureActive()
            val strips = extractRectifiedLineStrips(bitmap, detected)
            try {
            for ((stripIdx, strip) in strips.withIndex()) {
                try {
                    coroutineContext.ensureActive()
                    val stickyBaseHead = when {
                        consecutiveCyrillicWins >= 2 -> RecHeadKind.CYRILLIC_ESLAV
                        consecutiveLatinWins >= 2 -> RecHeadKind.LATIN
                        else -> null
                    }
                    val outcome = recognizeRectifiedStrip(
                        strip = strip,
                        env = env,
                        pageLexicon = pageLexicon,
                        preferredLanguageCode = preferredLanguageCode,
                        stickySpecializedHead = stickySpecializedHead,
                        stickyBaseHead = stickyBaseHead,
                        allowSpecializedLead = !suppressSpecializedLead,
                        assumeUprightFastPath = consecutiveUprightWins >= 3
                    )
                    val ctcResult = outcome.result
                    val flipped180 = outcome.flipped180
                    val useOnnxResult = ctcResult != null &&
                        isPlausibleRectifiedLine(ctcResult.text, ctcResult, strip)

                    if (ctcResult != null && useOnnxResult) {
                        if (isSpecializedHead(ctcResult.headKind) &&
                            ctcResult.averageConfidence >= 0.80f &&
                            containsNativeScriptForHead(ctcResult.text, ctcResult.headKind)
                        ) {
                            stickySpecializedHead = ctcResult.headKind
                            consecutiveSpecializedMisses = 0
                            suppressSpecializedLead = false
                            consecutiveCyrillicWins = 0
                            consecutiveLatinWins = 0
                        } else if (ctcResult.headKind == RecHeadKind.CYRILLIC_ESLAV &&
                            isPureStrongBaseHeadMatch(ctcResult, RecHeadKind.CYRILLIC_ESLAV)
                        ) {
                            consecutiveCyrillicWins++
                            consecutiveLatinWins = 0
                            consecutiveSpecializedMisses++
                            if (consecutiveSpecializedMisses >= 2) {
                                stickySpecializedHead = null
                                suppressSpecializedLead = true
                            }
                        } else if (ctcResult.headKind == RecHeadKind.LATIN &&
                            isPureStrongBaseHeadMatch(ctcResult, RecHeadKind.LATIN)
                        ) {
                            consecutiveLatinWins++
                            consecutiveCyrillicWins = 0
                            consecutiveSpecializedMisses++
                            if (consecutiveSpecializedMisses >= 2) {
                                stickySpecializedHead = null
                                suppressSpecializedLead = true
                            }
                        } else {
                            // Mixed Cyrillic+Latin lines still decay a stuck specialized lead, whereas
                            // pure-digit lines ("2026", "100%") preserve an active specialized script.
                            val hasDistinctBaseLetters = ctcResult.text.any {
                                (it in '\u0400'..'\u052F' && it !in "АВЕКМНОРСТУХІЇЈаеорсухіїј") ||
                                    ((it in 'A'..'Z' || it in 'a'..'z' || it in '\u00C0'..'\u024F') && it !in STRICT_HOMOGLYPH_LAT)
                            }
                            if (!isSpecializedHead(ctcResult.headKind) && hasDistinctBaseLetters && ctcResult.averageConfidence >= 0.80f) {
                                consecutiveSpecializedMisses++
                                if (consecutiveSpecializedMisses >= 2) {
                                    stickySpecializedHead = null
                                    suppressSpecializedLead = true
                                }
                            }
                            consecutiveCyrillicWins = 0
                            consecutiveLatinWins = 0
                        }
                        if (!flipped180 && abs(strip.angleDeg) < 12f &&
                            !outcome.orientationAmbiguous && ctcResult.averageConfidence >= 0.84f
                        ) {
                            consecutiveUprightWins++
                        } else if (flipped180 || abs(strip.angleDeg) >= 12f) {
                            consecutiveUprightWins = 0
                        }
                        val snappedText = snapLineToPageLexicon(ctcResult.text, pageLexicon)
                        val lineChars = ArrayList<OcrRecognizedChar>(snappedText.length + 2)
                        val lineQuad = emitStripCharsAligned(
                            strip = strip,
                            ctcResult = ctcResult,
                            snappedText = snappedText,
                            flipped180 = flipped180,
                            lineIndex = lineIndex,
                            outChars = lineChars
                        )
                        val orientedRibbon = if (flipped180) {
                            strip.curvedRibbon?.flipped180()
                        } else {
                            strip.curvedRibbon
                        }
                        val recLine = OcrRecognizedLine(
                            text = snappedText,
                            rect = orientedRibbon?.boundingRect() ?: lineQuad.boundingRect(),
                            quad = lineQuad,
                            curvedRibbon = orientedRibbon,
                            isRtl = OcrBidiUtils.isLinePrimarilyRtl(snappedText)
                        )
                        records.add(
                            RecognizedLineRecord(
                                line = recLine,
                                chars = lineChars,
                                detected = detected,
                                stripIndexInDetected = stripIdx,
                                flipped180 = flipped180,
                                ambiguousOrientation = outcome.orientationAmbiguous,
                                score = ctcResult.arbitrationScore + ctcResult.averageConfidence * 0.25f
                            )
                        )
                        lineIndex++
                    } else if (!hasAnyRecSession()) {
                        val tier3Line = recognizeLineViaTopologicalClassifier(
                            fullBitmap = strip.bitmap,
                            globalBox = strip.inkBox,
                            ctcHint = ctcResult,
                            lineIndex = lineIndex,
                            pageLexicon = pageLexicon
                        )
                        if (tier3Line != null && tier3Line.first.text.isNotBlank()) {
                            val lineQuad = strip.stripRectToImageQuad(tier3Line.first.rect, flipped180 = false)
                            val lineChars = ArrayList<OcrRecognizedChar>(tier3Line.second.size)
                            for (ch in tier3Line.second) {
                                val cq = strip.stripRectToImageQuad(ch.rect, flipped180 = false)
                                lineChars.add(OcrRecognizedChar(ch.text, cq.boundingRect(), lineIndex, cq))
                            }
                            records.add(
                                RecognizedLineRecord(
                                    line = OcrRecognizedLine(tier3Line.first.text, lineQuad.boundingRect(), lineQuad),
                                    chars = lineChars,
                                    detected = detected,
                                    stripIndexInDetected = stripIdx,
                                    flipped180 = false,
                                    ambiguousOrientation = false,
                                    score = 0.5f
                                )
                            )
                            lineIndex++
                        }
                    }
                } finally {
                    if (strip.bitmap !== bitmap && !strip.bitmap.isRecycled) {
                        strip.bitmap.recycle()
                    }
                }
            }
            } finally {
                for (strip in strips) {
                    if (strip.bitmap !== bitmap && !strip.bitmap.isRecycled) {
                        strip.bitmap.recycle()
                    }
                }
            }
        }

        // Page-level 360° orientation consensus pass for short/symmetric/ambiguous lines (e.g. "808", "SOS", "100")
        if (records.size >= 3 && records.any { it.ambiguousOrientation }) {
            val confidentLong = records.filter { !it.ambiguousOrientation && countNonBlankChars(it.line.text) >= 5 }
            if (confidentLong.size >= 2) {
                val dominant360 = estimateDominantFullCircleAngleDeg(
                    anglesDeg = confidentLong.map { it.line.quad.angleDeg() },
                    weights = confidentLong.map { it.line.quad.width() },
                    minClusterShare = 0.65f
                )
                if (dominant360 != null) {
                    for ((recIdx, rec) in records.withIndex()) {
                        if (!rec.ambiguousOrientation) continue
                        if (angularDiff360Deg(rec.line.quad.angleDeg(), dominant360) < 150f) continue
                        coroutineContext.ensureActive()
                        val targetFlip = !rec.flipped180
                        val strips = extractRectifiedLineStrips(bitmap, rec.detected)
                        try {
                            val strip = strips.getOrNull(rec.stripIndexInDetected)
                            if (strip != null) {
                                val altOutcome = recognizeRectifiedStrip(
                                    strip = strip,
                                    env = env,
                                    pageLexicon = pageLexicon,
                                    preferredLanguageCode = preferredLanguageCode,
                                    stickySpecializedHead = stickySpecializedHead,
                                    forcedFlipped180 = targetFlip
                                )
                                val altCtc = altOutcome.result
                                if (altCtc != null && altCtc.text.isNotBlank() &&
                                    isPlausibleRectifiedLine(altCtc.text, altCtc, strip)
                                ) {
                                    val altScore = altCtc.arbitrationScore + altCtc.averageConfidence * 0.25f
                                    if (altScore >= rec.score - 0.15f || isRotationallySymmetricOrShort(rec.line.text)) {
                                        val snapped = snapLineToPageLexicon(altCtc.text, pageLexicon)
                                        val targetLineIdx = startLineIndex + recIdx
                                        val altChars = ArrayList<OcrRecognizedChar>(snapped.length + 2)
                                        val altQuad = emitStripCharsAligned(
                                            strip = strip,
                                            ctcResult = altCtc,
                                            snappedText = snapped,
                                            flipped180 = targetFlip,
                                            lineIndex = targetLineIdx,
                                            outChars = altChars
                                        )
                                        val altRibbon = if (targetFlip) {
                                            strip.curvedRibbon?.flipped180()
                                        } else {
                                            strip.curvedRibbon
                                        }
                                        rec.line = OcrRecognizedLine(
                                            text = snapped,
                                            rect = altRibbon?.boundingRect() ?: altQuad.boundingRect(),
                                            quad = altQuad,
                                            curvedRibbon = altRibbon,
                                            isRtl = OcrBidiUtils.isLinePrimarilyRtl(snapped)
                                        )
                                        rec.chars = altChars
                                        rec.flipped180 = targetFlip
                                        rec.score = altScore
                                    }
                                }
                            }
                        } finally {
                            strips.forEach { s ->
                                if (s.bitmap !== bitmap && !s.bitmap.isRecycled) s.bitmap.recycle()
                            }
                        }
                    }
                }
            }
        }

        // Page-level script consensus pass for pure Cyrillic/Latin homoglyph lines (e.g. Line 1 title
        // "TAX" on an English invoice opened on a Russian phone, or "СОК" on a Russian label on an
        // English phone). Keeps bilingual pages untouched so local stickyBaseHead decisions prevail.
        if (records.size >= 2) {
            var uniqueCyrLines = 0
            var uniqueLatLines = 0
            for (rec in records) {
                var uCyr = 0
                var uLat = 0
                for (ch in rec.line.text) {
                    when {
                        ch in '\u0400'..'\u052F' && ch !in "АВЕКМНОРСТУХІЇЈаеорсухіїј" -> uCyr++
                        (ch in 'A'..'Z' || ch in 'a'..'z' || ch in '\u00C0'..'\u024F') && ch !in STRICT_HOMOGLYPH_LAT -> uLat++
                    }
                }
                if (uCyr >= 2 && uLat == 0) uniqueCyrLines++
                else if (uLat >= 2 && uCyr == 0) uniqueLatLines++
            }
            val dominantPageBase: RecHeadKind? = when {
                uniqueCyrLines >= 1 && (uniqueLatLines == 0 || (uniqueCyrLines >= 2 && uniqueCyrLines >= uniqueLatLines * 4)) ->
                    RecHeadKind.CYRILLIC_ESLAV
                uniqueLatLines >= 1 && (uniqueCyrLines == 0 || (uniqueLatLines >= 2 && uniqueLatLines >= uniqueCyrLines * 4)) ->
                    RecHeadKind.LATIN
                else -> null
            }
            if (dominantPageBase != null) {
                val toCyr = dominantPageBase == RecHeadKind.CYRILLIC_ESLAV
                for (rec in records) {
                    val origText = rec.line.text
                    if (!isPureCyrLatHomoglyphText(origText)) continue
                    if (pageLexicon.isNotEmpty() && origText.trim() in pageLexicon) continue
                    val alignedText = convertStrictHomoglyphs(origText, toCyrillic = toCyr)
                    if (alignedText != origText) {
                        rec.line = rec.line.copy(text = alignedText)
                        var prevCh = '\u0000'
                        rec.chars = rec.chars.map { c ->
                            val converted = if (c.text == "C" && prevCh == '°') {
                                c.text
                            } else {
                                convertStrictHomoglyphs(c.text, toCyrillic = toCyr)
                            }
                            if (c.text.isNotEmpty()) prevCh = c.text.last()
                            if (converted == c.text) c else c.copy(text = converted)
                        }
                    }
                }
            }
        }

        val lines = ArrayList<OcrRecognizedLine>(records.size)
        val chars = ArrayList<OcrRecognizedChar>(records.size * 12)
        for (rec in records) {
            lines.add(rec.line)
            chars.addAll(rec.chars)
        }

        return reorderRecognizedPayloadInTrueReadingFrame(
            lines = lines,
            chars = chars,
            pageWidth = bitmap.width,
            pageHeight = bitmap.height,
            startLineIndex = startLineIndex
        )
    }

    private fun isPlausibleRectifiedLine(
        text: String,
        res: CtcDecodeResult,
        strip: RectifiedLineStrip
    ): Boolean {
        val trimmed = text.trim()
        if (trimmed.isEmpty()) return false
        val minConf = if (trimmed.length <= 2) 0.58f else 0.45f
        if (res.averageConfidence < minConf || res.arbitrationScore < 0.42f) return false
        val nonSpace = trimmed.filter { !it.isWhitespace() }
        if (nonSpace.length >= 4 && nonSpace.toSet().size == 1 && !nonSpace[0].isLetterOrDigit()) {
            return false
        }
        return isPlausibleRectifiedStrip(
            stripBmp = strip.bitmap,
            precomputedGlyphs = strip.cachedInkGlyphs,
            allowContrastFallback = res.averageConfidence >= 0.72f
        )
    }

    internal fun isPlausibleRecognizedLine(
        text: String,
        res: CtcDecodeResult,
        box: Rect,
        bitmap: Bitmap
    ): Boolean {
        val trimmed = text.trim()
        if (trimmed.isEmpty()) return false
        val minConf = if (trimmed.length <= 2) 0.58f else 0.45f
        if (res.averageConfidence < minConf || res.arbitrationScore < 0.42f) return false
        val nonSpace = trimmed.filter { !it.isWhitespace() }
        if (nonSpace.length >= 4 && nonSpace.toSet().size == 1 && !nonSpace[0].isLetterOrDigit()) {
            return false
        }
        return isPlausibleTextContrastBox(bitmap, box)
    }

    private fun rotateBitmapCopy(src: Bitmap, degrees: Float, bgColor: Int): Bitmap? {
        return try {
            val matrix = Matrix().apply { postRotate(degrees) }
            val rotated = Bitmap.createBitmap(src, 0, 0, src.width, src.height, matrix, true)
            if (!rotated.hasAlpha()) return rotated
            val flat = createBitmap(rotated.width, rotated.height)
            val canvas = Canvas(flat)
            canvas.drawColor(bgColor)
            canvas.drawBitmap(rotated, 0f, 0f, null)
            if (rotated !== src) rotated.recycle()
            flat
        } catch (_: Throwable) {
            null
        }
    }


    private fun runEslavAndLatinHeadsConcurrently(
        cropBmp: Bitmap,
        env: OrtEnvironment,
        pageLexicon: Set<String>
    ): Pair<CtcDecodeResult?, CtcDecodeResult?> {
        val latinCrop = try { cropBmp.copy(Bitmap.Config.ARGB_8888, false) } catch (_: Throwable) { null }
        if (latinCrop == null) {
            return runRecHead(RecHeadKind.CYRILLIC_ESLAV, cropBmp, env, pageLexicon) to
                runRecHead(RecHeadKind.LATIN, cropBmp, env, pageLexicon)
        }
        val latinCropClaimed = AtomicBoolean(false)
        val latinFuture = try {
            recHeadExecutor.submit<CtcDecodeResult?> {
                if (!latinCropClaimed.compareAndSet(false, true)) return@submit null
                try {
                    runRecHead(RecHeadKind.LATIN, latinCrop, env, pageLexicon)
                } finally {
                    if (!latinCrop.isRecycled) latinCrop.recycle()
                }
            }
        } catch (_: java.util.concurrent.RejectedExecutionException) {
            if (latinCropClaimed.compareAndSet(false, true) && !latinCrop.isRecycled) latinCrop.recycle()
            return runRecHead(RecHeadKind.CYRILLIC_ESLAV, cropBmp, env, pageLexicon) to
                runRecHead(RecHeadKind.LATIN, cropBmp, env, pageLexicon)
        }
        val eslav = runRecHead(RecHeadKind.CYRILLIC_ESLAV, cropBmp, env, pageLexicon)
        val latin = try {
            latinFuture.get()
        } catch (_: java.util.concurrent.ExecutionException) {
            null
        } catch (_: InterruptedException) {
            latinFuture.cancel(true)
            if (latinCropClaimed.compareAndSet(false, true) && !latinCrop.isRecycled) {
                latinCrop.recycle()
            }
            Thread.currentThread().interrupt()
            null
        }
        return eslav to latin
    }

    private fun hasAnyRecSession(): Boolean =
        recHeadSlots.values.any { it.session != null || (!it.attemptedLoad && it.assetPaths.isNotEmpty()) }

    private fun runRecHead(
        headKind: RecHeadKind,
        cropBmp: Bitmap,
        env: OrtEnvironment,
        pageLexicon: Set<String>
    ): CtcDecodeResult? {
        val slot = ensureRecHeadLoaded(headKind) ?: return null
        recHeadInvocationCounts.incrementAndGet(headKind.ordinal)
        return runOnnxRecognitionWithDynamicSlicing(
            cropBmp = cropBmp,
            env = env,
            slot = slot,
            supportsDynamicW = slot.supportsDynamicWidth,
            targetH = slot.inputHeight,
            headKind = headKind,
            pageLexicon = pageLexicon
        )
    }

    private fun isArabicChar(ch: Char): Boolean =
        ch in '\u0600'..'\u06FF' || ch in '\u0750'..'\u077F' || ch in '\u08A0'..'\u08FF' ||
            ch in '\uFB50'..'\uFDFF' || ch in '\uFE70'..'\uFEFF'

    private fun isHebrewChar(ch: Char): Boolean = ch in '\u0590'..'\u05FF'

    private fun isHangulChar(ch: Char): Boolean =
        ch in '\uAC00'..'\uD7AF' || ch in '\u1100'..'\u11FF' || ch in '\u3130'..'\u318F'

    private fun isGreekChar(ch: Char): Boolean =
        ch in '\u0370'..'\u03FF' || ch in '\u1F00'..'\u1FFF'

    private fun isDevanagariChar(ch: Char): Boolean = ch in '\u0900'..'\u097F'

    private fun isThaiChar(ch: Char): Boolean = ch in '\u0E00'..'\u0E7F'

    private fun isCjkOrKanaChar(ch: Char): Boolean =
        Character.UnicodeScript.of(ch.code) == Character.UnicodeScript.HAN || ch in '\u3040'..'\u30FF'

    private fun containsHan(text: String): Boolean = text.any(::isCjkOrKanaChar)

    private fun countNativeScriptCharsForHead(text: String, headKind: RecHeadKind): Int = when (headKind) {
        RecHeadKind.PRIMARY_MULTILINGUAL -> text.count(::isCjkOrKanaChar)
        RecHeadKind.CYRILLIC_ESLAV -> text.count { it in '\u0400'..'\u052F' }
        RecHeadKind.LATIN -> text.count { it in 'A'..'Z' || it in 'a'..'z' || it in '\u00C0'..'\u024F' }
        RecHeadKind.ARABIC -> text.count(::isArabicChar)
        RecHeadKind.HEBREW -> text.count(::isHebrewChar)
        RecHeadKind.KOREAN -> text.count(::isHangulChar)
        RecHeadKind.GREEK -> text.count(::isGreekChar)
        RecHeadKind.DEVANAGARI -> text.count(::isDevanagariChar)
        RecHeadKind.THAI -> text.count(::isThaiChar)
    }

    private fun isDistinctNonHomoglyphNativeChar(ch: Char, headKind: RecHeadKind): Boolean = when (headKind) {
        RecHeadKind.PRIMARY_MULTILINGUAL -> isCjkOrKanaChar(ch) && ch != '一' && ch != 'ー'
        RecHeadKind.GREEK -> isGreekChar(ch) && ch !in "ΑΒΕΖΗΙΚΜΝΟΡΤΥΧοαεκμνρτυχω"
        RecHeadKind.KOREAN -> ch in '\uAC00'..'\uD7AF'
        RecHeadKind.ARABIC -> isArabicChar(ch) && ch !in "اإأآ"
        RecHeadKind.HEBREW -> isHebrewChar(ch) && ch != 'ו' && ch != 'י'
        RecHeadKind.DEVANAGARI -> ch in '\u0905'..'\u0939'
        RecHeadKind.THAI -> ch in '\u0E01'..'\u0E3A'
        else -> false
    }

    private fun countDistinctNonHomoglyphNativeChars(text: String, headKind: RecHeadKind): Int =
        text.count { isDistinctNonHomoglyphNativeChar(it, headKind) }

    private fun containsNativeScriptForHead(text: String, headKind: RecHeadKind): Boolean =
        countNativeScriptCharsForHead(text, headKind) > 0

    private fun isPureCyrLatHomoglyphText(text: String): Boolean {
        var homoglyphLetters = 0
        for (ch in text) {
            if (!ch.isLetter()) continue
            if (ch in STRICT_HOMOGLYPH_CYR || ch in STRICT_HOMOGLYPH_LAT) {
                homoglyphLetters++
            } else {
                return false
            }
        }
        return homoglyphLetters > 0
    }

    private fun convertStrictHomoglyphs(text: String, toCyrillic: Boolean): String {
        val src = if (toCyrillic) STRICT_HOMOGLYPH_LAT else STRICT_HOMOGLYPH_CYR
        val dst = if (toCyrillic) STRICT_HOMOGLYPH_CYR else STRICT_HOMOGLYPH_LAT
        val sb = StringBuilder(text.length)
        var changed = false
        for (i in text.indices) {
            val ch = text[i]
            if (toCyrillic && ch == 'C' && i > 0 && text[i - 1] == '°') {
                sb.append(ch)
                continue
            }
            val idx = src.indexOf(ch)
            if (idx >= 0) {
                sb.append(dst[idx])
                changed = true
            } else {
                sb.append(ch)
            }
        }
        return if (changed) sb.toString() else text
    }

    private fun convertCtcResultStrictHomoglyphs(res: CtcDecodeResult, targetHead: RecHeadKind): CtcDecodeResult {
        val toCyr = targetHead == RecHeadKind.CYRILLIC_ESLAV
        val convertedText = convertStrictHomoglyphs(res.text, toCyrillic = toCyr)
        if (convertedText == res.text && res.headKind == targetHead) return res
        var prevCh = '\u0000'
        val convertedTokens = res.tokens.map { tok ->
            val t = if (toCyr && tok.text == "C" && prevCh == '°') {
                tok.text
            } else {
                convertStrictHomoglyphs(tok.text, toCyrillic = toCyr)
            }
            if (tok.text.isNotEmpty()) prevCh = tok.text.last()
            if (t == tok.text) tok else tok.copy(text = t)
        }
        return res.copy(text = convertedText, tokens = convertedTokens, headKind = targetHead)
    }

    private fun areHomoglyphEquivalent(a: String, b: String): Boolean {
        if (a.length != b.length) return false
        return convertStrictHomoglyphs(a, toCyrillic = false) == convertStrictHomoglyphs(b, toCyrillic = false)
    }

    private fun resolvePreferredBaseScript(
        preferredLanguageCode: String,
        pageLexicon: Set<String>,
        stickyBaseHead: RecHeadKind?
    ): RecHeadKind? {
        if (pageLexicon.isNotEmpty()) {
            var lexUniqueCyr = 0
            var lexUniqueLat = 0
            for (w in pageLexicon) {
                for (ch in w) {
                    when {
                        ch in '\u0400'..'\u052F' && ch !in "АВЕКМНОРСТУХІЇЈаеорсухіїј" -> lexUniqueCyr++
                        (ch in 'A'..'Z' || ch in 'a'..'z' || ch in '\u00C0'..'\u024F') && ch !in STRICT_HOMOGLYPH_LAT -> lexUniqueLat++
                    }
                }
            }
            if (lexUniqueCyr >= 2 && lexUniqueCyr > lexUniqueLat * 2) return RecHeadKind.CYRILLIC_ESLAV
            if (lexUniqueLat >= 2 && lexUniqueLat > lexUniqueCyr * 2) return RecHeadKind.LATIN
        }
        if (stickyBaseHead == RecHeadKind.CYRILLIC_ESLAV || stickyBaseHead == RecHeadKind.LATIN) {
            return stickyBaseHead
        }
        val baseLang = preferredLanguageCode.trim().lowercase(Locale.ROOT).substringBefore('-').substringBefore('_')
        return when {
            baseLang in CYRILLIC_LANGUAGE_CODES -> RecHeadKind.CYRILLIC_ESLAV
            baseLang in LATIN_LANGUAGE_CODES -> RecHeadKind.LATIN
            else -> null
        }
    }

    private fun resolvePreferredSpecializedHead(
        preferredLanguageCode: String,
        pageLexicon: Set<String>,
        stickySpecializedHead: RecHeadKind?
    ): RecHeadKind? {
        if (stickySpecializedHead != null) return stickySpecializedHead
        val lang = preferredLanguageCode.lowercase(Locale.ROOT)
        return when {
            lang.startsWith("zh") || lang.startsWith("ja") || pageLexicon.any(::containsHan) -> RecHeadKind.PRIMARY_MULTILINGUAL
            lang.startsWith("ar") || lang.startsWith("fa") || lang.startsWith("ur") || pageLexicon.any { it.any(::isArabicChar) } -> RecHeadKind.ARABIC
            lang.startsWith("he") || lang.startsWith("iw") || pageLexicon.any { it.any(::isHebrewChar) } -> RecHeadKind.HEBREW
            lang.startsWith("ko") || pageLexicon.any { it.any(::isHangulChar) } -> RecHeadKind.KOREAN
            lang.startsWith("el") || pageLexicon.any { it.any(::isGreekChar) } -> RecHeadKind.GREEK
            lang.startsWith("hi") || lang.startsWith("mr") || lang.startsWith("ne") || lang.startsWith("sa") || pageLexicon.any { it.any(::isDevanagariChar) } -> RecHeadKind.DEVANAGARI
            lang.startsWith("th") || pageLexicon.any { it.any(::isThaiChar) } -> RecHeadKind.THAI
            else -> null
        }
    }

    private fun countNonBlankChars(text: String): Int = text.count { !it.isWhitespace() }

    private fun computeTimelineCoverage(res: CtcDecodeResult): Float {
        var minStep = Int.MAX_VALUE
        var maxStep = Int.MIN_VALUE
        for (tok in res.tokens) {
            if (tok.text.isBlank()) continue
            if (tok.startStep < minStep) minStep = tok.startStep
            if (tok.endStep > maxStep) maxStep = tok.endStep
        }
        if (minStep > maxStep) return 0f
        return (maxStep - minStep + 1).toFloat() / res.totalTimesteps.coerceAtLeast(1)
    }

    private data class CtcWordSpan(
        val text: String,
        val tokens: List<DecodedCtcToken>,
        val startNorm: Float,
        val endNorm: Float,
        val avgConf: Float
    )

    private fun extractWordSpans(res: CtcDecodeResult): List<CtcWordSpan> {
        val total = res.totalTimesteps.coerceAtLeast(1).toFloat()
        val out = ArrayList<CtcWordSpan>()
        val cur = ArrayList<DecodedCtcToken>()
        fun flush() {
            if (cur.isEmpty()) return
            val sb = StringBuilder(cur.size)
            var confSum = 0f
            var minS = Int.MAX_VALUE
            var maxE = Int.MIN_VALUE
            for (t in cur) {
                sb.append(t.text)
                confSum += t.confidence
                if (t.startStep < minS) minS = t.startStep
                if (t.endStep > maxE) maxE = t.endStep
            }
            out.add(
                CtcWordSpan(
                    text = sb.toString(),
                    tokens = ArrayList(cur),
                    startNorm = (minS / total).coerceIn(0f, 1f),
                    endNorm = ((maxE + 1) / total).coerceIn(0f, 1f),
                    avgConf = confSum / cur.size
                )
            )
            cur.clear()
        }
        for (tok in res.tokens) {
            if (tok.text.isBlank()) flush() else cur.add(tok)
        }
        flush()
        return out
    }

    /**
     * Performs per-word CTC time-interval arbitration between Cyrillic (`eslav`) and Extended Latin
     * (`latin`) heads so mixed-script lines (e.g. `Поездка в Łódź и München`) preserve both genuine
     * Cyrillic words and European diacritic Latin words inside the same line.
     */
    internal fun mergeEslavAndLatinWordByWord(
        eslavRes: CtcDecodeResult,
        latinRes: CtcDecodeResult,
        pageLexicon: Set<String> = emptySet()
    ): CtcDecodeResult? {
        val esHasDistinctCyr = eslavRes.text.any { it in '\u0400'..'\u052F' && it !in "АВЕКМНОРСТУХІЇЈаеорсухіїј" }
        val latHasExtendedOrDistinct = latinRes.text.any {
            it in '\u00C0'..'\u024F' || ((it in 'A'..'Z' || it in 'a'..'z') && it !in "ABCEHKMOPTXaceopxy")
        }
        if (!esHasDistinctCyr || !latHasExtendedOrDistinct) return null

        val esWords = extractWordSpans(eslavRes)
        val latWords = extractWordSpans(latinRes)
        if (esWords.size < 2 || latWords.size < 2) return null

        val usedLat = BooleanArray(latWords.size)
        val pairs = ArrayList<Pair<CtcWordSpan, CtcWordSpan?>>(esWords.size)
        var alignedCount = 0
        for (ew in esWords) {
            val ewW = (ew.endNorm - ew.startNorm).coerceAtLeast(0.01f)
            val ewC = (ew.startNorm + ew.endNorm) * 0.5f
            var bestJ = -1
            var bestScore = 0.25f
            for (j in latWords.indices) {
                if (usedLat[j]) continue
                val lw = latWords[j]
                val lwW = (lw.endNorm - lw.startNorm).coerceAtLeast(0.01f)
                val lwC = (lw.startNorm + lw.endNorm) * 0.5f
                val minW = minOf(ewW, lwW)
                val maxW = maxOf(ewW, lwW)
                if (maxW > minW * 1.95f + 0.035f) continue
                val inter = (minOf(ew.endNorm, lw.endNorm) - maxOf(ew.startNorm, lw.startNorm)).coerceAtLeast(0f)
                val union = (maxOf(ew.endNorm, lw.endNorm) - minOf(ew.startNorm, lw.startNorm)).coerceAtLeast(1e-4f)
                val iou = inter / union
                val contain = inter / minW
                val centerDist = abs(ewC - lwC)
                val score = when {
                    iou >= 0.32f -> iou
                    contain >= 0.50f && centerDist <= maxW * 0.65f -> 0.30f + contain * 0.30f
                    minW <= 0.05f && centerDist <= 0.045f -> 0.35f - centerDist
                    else -> 0f
                }
                if (score > bestScore) {
                    bestScore = score
                    bestJ = j
                }
            }
            if (bestJ >= 0) {
                usedLat[bestJ] = true
                pairs.add(ew to latWords[bestJ])
                alignedCount++
            } else {
                pairs.add(ew to null)
            }
        }
        if (alignedCount < 2 || alignedCount * 5 < minOf(esWords.size, latWords.size) * 3) return null

        val unifiedSteps = 1000
        val mergedTokens = ArrayList<DecodedCtcToken>(eslavRes.tokens.size + 4)
        var pickedEslav = 0
        var pickedLatin = 0
        var confSum = 0f
        var tokCount = 0

        for ((idx, pair) in pairs.withIndex()) {
            val (ew, lw) = pair
            val chooseLatin = if (lw == null) {
                false
            } else {
                val eUniqueCyr = ew.text.count { it in '\u0400'..'\u052F' && it !in "АВЕКМНОРСТУХІЇЈаеорсухіїј" }
                val eUniqueAsciiLat = ew.text.count { (it in 'A'..'Z' || it in 'a'..'z') && it !in "ABCEHKMOPTXaceopxy" }
                val eIsMixedScript = eUniqueCyr >= 1 && eUniqueAsciiLat >= 1
                val lDiacritic = lw.text.count { it in '\u00C0'..'\u024F' }
                val lUniqueAscii = lw.text.count { (it in 'A'..'Z' || it in 'a'..'z') && it !in "ABCEHKMOPTXaceopxy" }
                val eInLex = pageLexicon.isNotEmpty() && ew.text in pageLexicon
                val lInLex = pageLexicon.isNotEmpty() && lw.text in pageLexicon
                when {
                    lInLex && !eInLex -> true
                    eInLex && !lInLex -> false
                    eIsMixedScript && (lDiacritic + lUniqueAscii >= 2) && lw.avgConf >= 0.72f -> true
                    eUniqueCyr >= 1 && !eIsMixedScript && ew.avgConf >= 0.70f -> false
                    lDiacritic >= 1 && lw.avgConf >= 0.72f && (eUniqueCyr == 0 || eIsMixedScript || (ew.avgConf < 0.65f && lw.avgConf >= 0.88f)) -> true
                    lUniqueAscii >= 2 && eUniqueCyr == 0 && lw.avgConf >= ew.avgConf - 0.02f -> true
                    else -> false
                }
            }
            val chosen = if (chooseLatin && lw != null) {
                pickedLatin++
                lw
            } else {
                pickedEslav++
                ew
            }
            val srcTotal = (if (chooseLatin && lw != null) latinRes.totalTimesteps else eslavRes.totalTimesteps)
                .coerceAtLeast(1).toFloat()
            if (idx > 0 && mergedTokens.isNotEmpty()) {
                val prevEnd = mergedTokens.last().endStep
                val nextStart = (chosen.tokens.first().startStep / srcTotal * unifiedSteps).roundToInt()
                    .coerceIn(prevEnd, unifiedSteps - 1)
                mergedTokens.add(DecodedCtcToken(" ", prevEnd, nextStart, 1f))
            }
            for (t in chosen.tokens) {
                val s = (t.startStep / srcTotal * unifiedSteps).roundToInt().coerceIn(0, unifiedSteps - 1)
                val e = (t.endStep / srcTotal * unifiedSteps).roundToInt().coerceIn(s, unifiedSteps - 1)
                mergedTokens.add(t.copy(startStep = s, endStep = e))
                confSum += t.confidence
                tokCount++
            }
        }
        if (pickedEslav == 0 || pickedLatin == 0 || mergedTokens.isEmpty()) return null

        val normalized = normalizeCtcTokens(mergedTokens)
        val mergedText = normalized.joinToString("") { it.text }
        val avgConf = if (tokCount > 0) confSum / tokCount else maxOf(eslavRes.averageConfidence, latinRes.averageConfidence)
        val mergedScore = (avgConf + 0.06f).coerceAtMost(1f)
        return CtcDecodeResult(
            text = mergedText,
            tokens = normalized,
            totalTimesteps = unifiedSteps,
            averageConfidence = avgConf,
            arbitrationScore = mergedScore,
            headKind = RecHeadKind.CYRILLIC_ESLAV
        )
    }

    /**
     * When `eslav` wins a mixed Cyrillic+Latin line (e.g. `"Поездка в Łódź и München"`), whole-line
     * `latin_ppocrv5_rec` can suffer SVTR self-attention collapse from leading Cyrillic words.
     * Isolates only suspicious non-Cyrillic / mixed-script / low-confidence words onto clean ink-tight
     * single-word crops and re-runs `latin_ppocrv5_rec` on each without Cyrillic context pollution.
     */
    private fun refineSuspiciousWordsWithIsolatedLatinHead(
        cropBmp: Bitmap,
        eslavRes: CtcDecodeResult,
        env: OrtEnvironment,
        pageLexicon: Set<String>
    ): CtcDecodeResult? {
        val esHasDistinctCyr = eslavRes.text.any { it in '\u0400'..'\u052F' && it !in "АВЕКМНОРСТУХІЇЈаеорсухіїј" }
        if (!esHasDistinctCyr) return null
        val esWords = extractWordSpans(eslavRes)
        if (esWords.size < 2) return null

        // Identify only genuinely suspicious words (mixed Cyrillic+Latin, non-Cyrillic Latin/diacritic, or low-conf)
        val suspiciousIndices = ArrayList<Int>(4)
        for ((idx, ew) in esWords.withIndex()) {
            val clean = ew.text.filter { it.isLetter() }
            if (clean.length < 2) continue
            val eUniqueCyr = clean.count { it in '\u0400'..'\u052F' && it !in "АВЕКМНОРСТУХІЇЈаеорсухіїј" }
            val eUniqueAsciiLat = clean.count { (it in 'A'..'Z' || it in 'a'..'z') && it !in "ABCEHKMOPTXaceopxy" }
            val eDiacritic = clean.count { it in '\u00C0'..'\u024F' }
            val eIsMixed = eUniqueCyr >= 1 && eUniqueAsciiLat >= 1
            val isSuspicious = eIsMixed ||
                (eUniqueCyr == 0 && (eUniqueAsciiLat >= 1 || eDiacritic >= 1 || ew.avgConf < 0.80f)) ||
                ew.avgConf < 0.60f
            if (isSuspicious) {
                suspiciousIndices.add(idx)
            }
        }
        if (suspiciousIndices.isEmpty() || suspiciousIndices.size > 6) return null

        val glyphs = segmentLineIntoGlyphRects(cropBmp, Rect(0, 0, cropBmp.width, cropBmp.height))
        val wordClusters = ArrayList<Rect>()
        if (glyphs.isNotEmpty()) {
            val medH = glyphs.map { it.height() }.sorted()[glyphs.size / 2].toFloat().coerceAtLeast(8f)
            val gapThresh = (medH * 0.30f).coerceAtLeast(3.2f)
            for (g in glyphs) {
                val prev = wordClusters.lastOrNull()
                if (prev != null && g.left - prev.right < gapThresh) {
                    wordClusters[wordClusters.lastIndex] = Rect(
                        minOf(prev.left, g.left),
                        minOf(prev.top, g.top),
                        maxOf(prev.right, g.right),
                        maxOf(prev.bottom, g.bottom)
                    )
                } else {
                    wordClusters.add(Rect(g))
                }
            }
        }

        val bgColor = sampleBorderMedianColor(cropBmp)
        val totalW = cropBmp.width.coerceAtLeast(1).toFloat()
        val unifiedSteps = 1000
        val replacements = HashMap<Int, Pair<CtcDecodeResult, Pair<Int, Int>>>(suspiciousIndices.size)

        for (idx in suspiciousIndices) {
            val ew = esWords[idx]
            val clIdx = when {
                wordClusters.size == esWords.size -> idx
                wordClusters.isNotEmpty() -> {
                    val ewL = ew.startNorm * totalW
                    val ewR = ew.endNorm * totalW
                    val ewC = (ewL + ewR) * 0.5f
                    var bestCi = -1
                    var bestDist = Float.MAX_VALUE
                    for (ci in wordClusters.indices) {
                        val cl = wordClusters[ci]
                        val overlaps = cl.right >= ewL - cropBmp.height * 0.4f && cl.left <= ewR + cropBmp.height * 0.4f
                        val dist = abs(cl.exactCenterX() - ewC)
                        if (overlaps && dist < bestDist) {
                            bestDist = dist
                            bestCi = ci
                        }
                    }
                    bestCi
                }
                else -> -1
            }
            val rawL: Int
            val rawR: Int
            if (clIdx in wordClusters.indices) {
                val cl = wordClusters[clIdx]
                val prevRight = if (clIdx > 0) wordClusters[clIdx - 1].right else 0
                val nextLeft = if (clIdx + 1 < wordClusters.size) wordClusters[clIdx + 1].left else cropBmp.width
                val leftGap = (cl.left - prevRight).coerceAtLeast(0)
                val rightGap = (nextLeft - cl.right).coerceAtLeast(0)
                rawL = (cl.left - minOf(2, leftGap / 2)).coerceIn(0, (cropBmp.width - 2).coerceAtLeast(0))
                rawR = (cl.right + minOf(2, rightGap / 2)).coerceIn(rawL + 2, cropBmp.width)
            } else {
                rawL = (ew.startNorm * totalW).roundToInt().coerceIn(0, (cropBmp.width - 2).coerceAtLeast(0))
                rawR = (ew.endNorm * totalW).roundToInt().coerceIn(rawL + 2, cropBmp.width)
            }
            val rawW = rawR - rawL
            if (rawW < 6) continue

            val padX = (cropBmp.height * 0.24f).roundToInt().coerceIn(6, 18)
            val paddedW = rawW + padX * 2
            val wordBmp = try { createBitmap(paddedW, cropBmp.height) } catch (_: Throwable) { continue }
            val lwRes = try {
                val c = Canvas(wordBmp)
                c.drawColor(bgColor)
                c.drawBitmap(cropBmp, Rect(rawL, 0, rawR, cropBmp.height), Rect(padX, 0, padX + rawW, cropBmp.height), null)
                runRecHead(RecHeadKind.LATIN, wordBmp, env, pageLexicon)
            } finally {
                if (!wordBmp.isRecycled) wordBmp.recycle()
            }
            if (lwRes == null || lwRes.tokens.isEmpty()) continue
            val lwText = lwRes.text.trim()
            if (lwText.isEmpty() || lwText.any { it.isWhitespace() }) continue

            val eUniqueCyr = ew.text.count { it in '\u0400'..'\u052F' && it !in "АВЕКМНОРСТУХІЇЈаеорсухіїј" }
            val eUniqueAsciiLat = ew.text.count { (it in 'A'..'Z' || it in 'a'..'z') && it !in "ABCEHKMOPTXaceopxy" }
            val eIsMixed = eUniqueCyr >= 1 && eUniqueAsciiLat >= 1
            val lDiacritic = lwText.count { it in '\u00C0'..'\u024F' }
            val lUniqueAscii = lwText.count { (it in 'A'..'Z' || it in 'a'..'z') && it !in "ABCEHKMOPTXaceopxy" }
            val eInLex = pageLexicon.isNotEmpty() && ew.text in pageLexicon
            val lInLex = pageLexicon.isNotEmpty() && lwText in pageLexicon
            val chooseLatin = when {
                lInLex && !eInLex -> true
                eInLex && !lInLex -> false
                eIsMixed && (lDiacritic + lUniqueAscii >= 2) && lwRes.averageConfidence >= 0.72f -> true
                eUniqueCyr >= 1 && !eIsMixed && (ew.avgConf >= 0.60f || lwText.length < ew.text.length) -> false
                lDiacritic >= 1 && lwRes.averageConfidence >= 0.74f && (eUniqueCyr == 0 || eIsMixed || (ew.avgConf < 0.60f && lwRes.averageConfidence >= 0.88f)) -> true
                lUniqueAscii >= 2 && eUniqueCyr == 0 && lwRes.averageConfidence >= ew.avgConf - 0.02f -> true
                else -> false
            }
            if (chooseLatin) {
                replacements[idx] = lwRes to (rawL to rawR)
            }
        }
        if (replacements.isEmpty()) return null

        val mergedTokens = ArrayList<DecodedCtcToken>(eslavRes.tokens.size + 6)
        val esTotal = eslavRes.totalTimesteps.coerceAtLeast(1).toFloat()
        var confSum = 0f
        var tokCount = 0

        for ((idx, ew) in esWords.withIndex()) {
            val rep = replacements[idx]
            if (idx > 0 && mergedTokens.isNotEmpty()) {
                val prevEnd = mergedTokens.last().endStep
                val nextStart = if (rep != null) {
                    (rep.second.first / totalW * unifiedSteps).roundToInt().coerceIn(prevEnd, unifiedSteps - 1)
                } else {
                    (ew.tokens.first().startStep / esTotal * unifiedSteps).roundToInt().coerceIn(prevEnd, unifiedSteps - 1)
                }
                mergedTokens.add(DecodedCtcToken(" ", prevEnd, nextStart, 1f))
            }
            if (rep != null) {
                val (lwRes, spanPx) = rep
                val (rawL, rawR) = spanPx
                val rawW = (rawR - rawL).coerceAtLeast(1).toFloat()
                val lwTotal = lwRes.totalTimesteps.coerceAtLeast(1).toFloat()
                for (t in lwRes.tokens) {
                    val s = ((rawL + (t.startStep / lwTotal) * rawW) / totalW * unifiedSteps).roundToInt().coerceIn(0, unifiedSteps - 1)
                    val e = ((rawL + ((t.endStep + 1f) / lwTotal) * rawW) / totalW * unifiedSteps).roundToInt().coerceIn(s, unifiedSteps - 1)
                    mergedTokens.add(t.copy(startStep = s, endStep = e))
                    confSum += t.confidence
                    tokCount++
                }
            } else {
                for (t in ew.tokens) {
                    val s = (t.startStep / esTotal * unifiedSteps).roundToInt().coerceIn(0, unifiedSteps - 1)
                    val e = (t.endStep / esTotal * unifiedSteps).roundToInt().coerceIn(s, unifiedSteps - 1)
                    mergedTokens.add(t.copy(startStep = s, endStep = e))
                    confSum += t.confidence
                    tokCount++
                }
            }
        }
        if (mergedTokens.isEmpty()) return null
        val normalized = normalizeCtcTokens(mergedTokens)
        val mergedText = normalized.joinToString("") { it.text }
        val avgConf = if (tokCount > 0) confSum / tokCount else eslavRes.averageConfidence
        val mergedScore = (avgConf + 0.06f).coerceAtMost(1f)
        return CtcDecodeResult(
            text = mergedText,
            tokens = normalized,
            totalTimesteps = unifiedSteps,
            averageConfidence = avgConf,
            arbitrationScore = mergedScore,
            headKind = RecHeadKind.CYRILLIC_ESLAV
        )
    }

    /**
     * Checks whether a single base-head decode (`CYRILLIC_ESLAV` or `LATIN`) is overwhelmingly
     * pure-script and high-confidence on every word, allowing mono-script pages to skip running
     * the opposing base head (~2x faster) with zero accuracy risk on mixed-script lines.
     */
    private fun isPureStrongBaseHeadMatch(res: CtcDecodeResult?, kind: RecHeadKind): Boolean {
        if (res == null || res.text.isBlank()) return false
        if (res.averageConfidence < 0.88f || res.arbitrationScore < 0.80f) return false
        if (computeTimelineCoverage(res) < 0.72f) return false

        val text = res.text
        var uniqueCyr = 0
        var uniqueAsciiLat = 0
        var diacriticLat = 0
        var anyCyr = 0
        for (ch in text) {
            when {
                ch in '\u0400'..'\u052F' -> {
                    anyCyr++
                    if (ch !in "АВЕКМНОРСТУХІЇЈаеорсухіїј") uniqueCyr++
                }
                ch in '\u00C0'..'\u024F' -> diacriticLat++
                (ch in 'A'..'Z' || ch in 'a'..'z') && ch !in "ABCEHKMOPTXaceopxy" -> uniqueAsciiLat++
            }
        }
        val scriptClean = when (kind) {
            RecHeadKind.CYRILLIC_ESLAV -> uniqueCyr >= 2 && uniqueAsciiLat == 0 && diacriticLat == 0
            RecHeadKind.LATIN -> (uniqueAsciiLat + diacriticLat) >= 2 && anyCyr == 0
            else -> false
        }
        if (!scriptClean) return false

        // Reject if any individual letter-bearing word has borderline confidence (e.g. hidden foreign word)
        val words = extractWordSpans(res)
        for (w in words) {
            if (w.text.any { it.isLetter() } && w.avgConf < 0.78f) return false
        }
        return true
    }

    private data class BaseArbitrationState(
        val best: CtcDecodeResult?,
        val bestSpecialized: CtcDecodeResult?,
        val tried: MutableSet<RecHeadKind>,
        val eslavRes: CtcDecodeResult? = null,
        val latinRes: CtcDecodeResult? = null,
        val earlyResolved: Boolean = false
    )

    /**
     * Splits a CTC decode result into word spans on whitespace AND on transitions between
     * native characters of [specHead] and non-native letters (so unspaced CJK+garbled-Latin
     * decodes like `"npNBeT東京"` cleanly separate into non-native `"npNBeT"` and native `"東京"`).
     */
    private fun extractScriptSegmentedWordSpans(res: CtcDecodeResult, specHead: RecHeadKind): List<CtcWordSpan> {
        val total = res.totalTimesteps.coerceAtLeast(1).toFloat()
        val out = ArrayList<CtcWordSpan>()
        val cur = ArrayList<DecodedCtcToken>()
        var curNativeMode: Boolean? = null

        fun flush() {
            if (cur.isEmpty()) return
            val sb = StringBuilder(cur.size)
            var confSum = 0f
            var minS = Int.MAX_VALUE
            var maxE = Int.MIN_VALUE
            for (t in cur) {
                sb.append(t.text)
                confSum += t.confidence
                if (t.startStep < minS) minS = t.startStep
                if (t.endStep > maxE) maxE = t.endStep
            }
            out.add(
                CtcWordSpan(
                    text = sb.toString(),
                    tokens = ArrayList(cur),
                    startNorm = (minS / total).coerceIn(0f, 1f),
                    endNorm = ((maxE + 1) / total).coerceIn(0f, 1f),
                    avgConf = confSum / cur.size
                )
            )
            cur.clear()
            curNativeMode = null
        }

        for (tok in res.tokens) {
            if (tok.text.isBlank()) {
                flush()
                continue
            }
            val tokIsLetter = tok.text.any { it.isLetter() }
            if (tokIsLetter) {
                val tokIsNative = containsNativeScriptForHead(tok.text, specHead)
                if (curNativeMode != null && curNativeMode != tokIsNative) {
                    flush()
                }
                curNativeMode = tokIsNative
            }
            cur.add(tok)
        }
        flush()
        return out
    }

    /**
     * Word-level visual-timeline arbitration between a base head (`CYRILLIC_ESLAV` or `LATIN`) and
     * a specialized script head (`PRIMARY_MULTILINGUAL`, `ARABIC`, `HEBREW`, `KOREAN`, `GREEK`,
     * `DEVANAGARI`, `THAI`) so single lines combining Cyrillic/diacritic Latin with non-European
     * scripts (e.g. `"Привет 東京"`, `"Москва مرحبا بالعالم"`, `"Цена Καλημέρα"`, `"Łódź 東京"`)
     * preserve both scripts with zero extra ONNX inferences and exact Bidi logical/visual ordering.
     */
    internal fun mergeBaseAndSpecializedWordByWord(
        baseRes: CtcDecodeResult,
        specRes: CtcDecodeResult
    ): CtcDecodeResult? {
        if (!isSpecializedHead(specRes.headKind)) return null
        if (baseRes.headKind != RecHeadKind.CYRILLIC_ESLAV && baseRes.headKind != RecHeadKind.LATIN) return null

        val specKind = specRes.headKind
        val specNativeTotal = countNativeScriptCharsForHead(specRes.text, specKind)
        val specDistinctTotal = countDistinctNonHomoglyphNativeChars(specRes.text, specKind)
        if (specNativeTotal == 0) return null
        if (specNativeTotal < 2 && (specDistinctTotal < 1 || specRes.averageConfidence < 0.84f)) return null

        val baseUniqueCyrTotal = baseRes.text.count { it in '\u0400'..'\u052F' && it !in "АВЕКМНОРСТУХІЇЈаеорсухіїј" }
        val baseDiacriticTotal = baseRes.text.count { it in '\u00C0'..'\u024F' }
        val baseHasTargetScript = if (baseRes.headKind == RecHeadKind.CYRILLIC_ESLAV) {
            baseUniqueCyrTotal >= 2
        } else {
            baseDiacriticTotal >= 1
        }
        if (!baseHasTargetScript) return null

        data class MergeSpan(
            val span: CtcWordSpan,
            val srcTotalSteps: Float,
            val isFromSpec: Boolean,
            val isStrongNative: Boolean,
            val isStrongBase: Boolean
        )

        val specWords = extractScriptSegmentedWordSpans(specRes, specKind)
        val baseWords = extractWordSpans(baseRes)
        if (specWords.isEmpty() || baseWords.isEmpty()) return null

        fun overlapRatio(a: CtcWordSpan, b: CtcWordSpan): Float {
            val inter = (minOf(a.endNorm, b.endNorm) - maxOf(a.startNorm, b.startNorm)).coerceAtLeast(0f)
            val minW = minOf(a.endNorm - a.startNorm, b.endNorm - b.startNorm).coerceAtLeast(0.01f)
            return inter / minW
        }

        val strongSpecSpans = ArrayList<MergeSpan>()
        val neutralSpecSpans = ArrayList<MergeSpan>()
        for (sw in specWords) {
            val natCount = countNativeScriptCharsForHead(sw.text, specKind)
            val distCount = countDistinctNonHomoglyphNativeChars(sw.text, specKind)
            val isStrongNat = (natCount >= 2 && sw.avgConf >= 0.72f) ||
                (natCount == 1 && distCount >= 1 && sw.avgConf >= 0.84f)
            if (isStrongNat) {
                strongSpecSpans.add(MergeSpan(sw, specRes.totalTimesteps.coerceAtLeast(1).toFloat(), true, true, false))
            } else if (sw.avgConf >= 0.75f) {
                neutralSpecSpans.add(MergeSpan(sw, specRes.totalTimesteps.coerceAtLeast(1).toFloat(), true, false, false))
            }
        }
        if (strongSpecSpans.isEmpty()) return null

        val strongBaseSpans = ArrayList<MergeSpan>()
        val neutralBaseSpans = ArrayList<MergeSpan>()
        for (bw in baseWords) {
            val overlapsNative = strongSpecSpans.any { overlapRatio(bw, it.span) >= 0.35f }
            if (overlapsNative) continue
            val overlapsAnySpec = specWords.any { overlapRatio(bw, it) >= 0.25f }
            val uCyr = bw.text.count { it in '\u0400'..'\u052F' && it !in "АВЕКМНОРСТУХІЇЈаеорсухіїј" }
            val nonCyrLetters = bw.text.count { it.isLetter() && it !in '\u0400'..'\u052F' }
            val diac = bw.text.count { it in '\u00C0'..'\u024F' }
            val letters = bw.text.count { it.isLetter() }
            // When specRes left this region completely blank (common across Arabic/Thai/Devanagari where
            // taller ascenders/descenders + SVTR cross-script attention dampen base-head softmax peaks),
            // accept clean pure-script base words down to 0.52f with zero extra inference.
            val isStrongBase = if (baseRes.headKind == RecHeadKind.CYRILLIC_ESLAV) {
                (uCyr >= 2 && bw.avgConf >= 0.72f) ||
                    (!overlapsAnySpec && uCyr >= 2 && nonCyrLetters == 0 && letters >= 3 && bw.avgConf >= 0.52f)
            } else {
                (diac >= 1 && letters >= 2 && bw.avgConf >= 0.76f) ||
                    (!overlapsAnySpec && diac >= 1 && letters >= 3 && bw.avgConf >= 0.62f)
            }
            if (isStrongBase) {
                strongBaseSpans.add(MergeSpan(bw, baseRes.totalTimesteps.coerceAtLeast(1).toFloat(), false, false, true))
            } else if (bw.avgConf >= 0.78f) {
                neutralBaseSpans.add(MergeSpan(bw, baseRes.totalTimesteps.coerceAtLeast(1).toFloat(), false, false, false))
            }
        }
        if (strongBaseSpans.isEmpty()) return null

        // Combine all strong native + strong base spans, then fill remaining non-overlapping neutral tokens (digits/prepositions)
        val chosen = ArrayList<MergeSpan>(strongSpecSpans.size + strongBaseSpans.size + 4)
        chosen.addAll(strongSpecSpans)
        chosen.addAll(strongBaseSpans)
        for (cand in (neutralBaseSpans + neutralSpecSpans).sortedByDescending { it.span.avgConf }) {
            if (chosen.none { overlapRatio(cand.span, it.span) >= 0.35f }) {
                chosen.add(cand)
            }
        }

        // Order spans visually left-to-right, then apply UAX #9 visual-word reordering so both
        // LTR-majority mixed lines ("Москва مرحبا 2026 بالعالم") and RTL-majority mixed lines
        // preserve exact logical order and accurate visual space step bounds.
        chosen.sortBy { it.span.startNorm }
        val (_, orderedSpans) = OcrBidiUtils.orderVisualWordsToLogical(chosen) { it.span.text }

        val unifiedSteps = 1000
        val mergedTokens = ArrayList<DecodedCtcToken>(baseRes.tokens.size + specRes.tokens.size + 4)
        var confSum = 0f
        var tokCount = 0

        fun spanVisualStepBounds(item: MergeSpan): Pair<Int, Int> {
            val minS = (item.span.startNorm * unifiedSteps).roundToInt().coerceIn(0, unifiedSteps - 1)
            val maxE = (item.span.endNorm * unifiedSteps).roundToInt().coerceIn(minS, unifiedSteps - 1)
            return minS to maxE
        }

        for ((wIdx, entry) in orderedSpans.withIndex()) {
            val item = entry.item
            if (wIdx > 0 && mergedTokens.isNotEmpty()) {
                val prevEntry = orderedSpans[wIdx - 1]
                val (spStart, spEnd) = if (entry.runId == prevEntry.runId) {
                    val (prevMin, prevMax) = spanVisualStepBounds(prevEntry.item)
                    val (curMin, curMax) = spanVisualStepBounds(item)
                    if (entry.visualIndex > prevEntry.visualIndex) {
                        minOf(prevMax, curMin) to maxOf(prevMax, curMin)
                    } else {
                        minOf(curMax, prevMin) to maxOf(curMax, prevMin)
                    }
                } else {
                    val prevRunRight = spanVisualStepBounds(chosen[prevEntry.runMaxVisualIndex]).second
                    val prevRunLeft = spanVisualStepBounds(chosen[prevEntry.runMinVisualIndex]).first
                    val curRunLeft = spanVisualStepBounds(chosen[entry.runMinVisualIndex]).first
                    val curRunRight = spanVisualStepBounds(chosen[entry.runMaxVisualIndex]).second
                    if (entry.runMinVisualIndex > prevEntry.runMaxVisualIndex) {
                        minOf(prevRunRight, curRunLeft) to maxOf(prevRunRight, curRunLeft)
                    } else {
                        minOf(curRunRight, prevRunLeft) to maxOf(curRunRight, prevRunLeft)
                    }
                }
                mergedTokens.add(DecodedCtcToken(" ", spStart, spEnd, 1f))
            }
            for (t in item.span.tokens) {
                val s = (t.startStep / item.srcTotalSteps * unifiedSteps).roundToInt().coerceIn(0, unifiedSteps - 1)
                val e = (t.endStep / item.srcTotalSteps * unifiedSteps).roundToInt().coerceIn(s, unifiedSteps - 1)
                mergedTokens.add(t.copy(startStep = s, endStep = e))
                confSum += t.confidence
                tokCount++
            }
        }
        if (mergedTokens.isEmpty() || tokCount == 0) return null

        val normalized = normalizeCtcTokens(mergedTokens)
        val mergedText = normalized.joinToString("") { it.text }
        val avgConf = confSum / tokCount
        val mergedRes = CtcDecodeResult(
            text = mergedText,
            tokens = normalized,
            totalTimesteps = unifiedSteps,
            averageConfidence = avgConf,
            arbitrationScore = (avgConf + 0.06f).coerceAtMost(1f),
            headKind = specKind
        )

        // Every strongSpecSpan introduces native script impossible for eslav/latin; verify that adding
        // strongBaseSpans either filled a blank gap left by specRes or replaced a non-strong span in specRes.
        val mergedCov = computeTimelineCoverage(mergedRes)
        val specCov = computeTimelineCoverage(specRes)
        val strongSpecSet = strongSpecSpans.mapTo(HashSet(strongSpecSpans.size)) { it.span }
        val specHadReplacedOverlap = strongBaseSpans.any { b ->
            specWords.any { sw ->
                sw !in strongSpecSet && overlapRatio(b.span, sw) >= 0.35f
            }
        }
        if (mergedCov < specCov + 0.06f && !specHadReplacedOverlap) {
            return null
        }
        return mergedRes
    }

    private fun tryMergeSpecializedWithBases(
        baseState: BaseArbitrationState,
        specRes: CtcDecodeResult?
    ): CtcDecodeResult? {
        if (specRes == null || specRes.text.isBlank() || !isSpecializedHead(specRes.headKind)) return null
        val cyrMerged = baseState.eslavRes?.let { mergeBaseAndSpecializedWordByWord(it, specRes) }
        val latMerged = baseState.latinRes?.let { mergeBaseAndSpecializedWordByWord(it, specRes) }
        return when {
            cyrMerged != null && latMerged != null ->
                if (computeTimelineCoverage(cyrMerged) + cyrMerged.averageConfidence * 0.2f >=
                    computeTimelineCoverage(latMerged) + latMerged.averageConfidence * 0.2f
                ) {
                    cyrMerged
                } else {
                    latMerged
                }
            cyrMerged != null -> cyrMerged
            else -> latMerged
        }
    }

    /**
     * Fallback for mixed-script lines where a specialized head (e.g. Arabic/CJK/Korean) cleanly
     * decoded its own portion of the strip while skipping an adjacent Cyrillic or Latin word as CTC
     * blanks AND whole-line `eslav`/`latin` suffered SVTR cross-script collapse on that same strip.
     * Runs only when [specRes] leaves a substantial uncovered foreground ink cluster (`cov < 0.78`).
     */
    private fun recoverUncoveredBaseClustersAroundSpecialized(
        cropBmp: Bitmap,
        specRes: CtcDecodeResult?,
        env: OrtEnvironment,
        pageLexicon: Set<String>
    ): CtcDecodeResult? {
        if (specRes == null || specRes.text.isBlank() || !isSpecializedHead(specRes.headKind)) return null
        if (!containsNativeScriptForHead(specRes.text, specRes.headKind)) return null
        if (specRes.averageConfidence < 0.76f) return null
        if (cropBmp.width < cropBmp.height * 2.2f) return null
        if (computeTimelineCoverage(specRes) >= 0.78f) return null

        val glyphs = segmentLineIntoGlyphRects(cropBmp, Rect(0, 0, cropBmp.width, cropBmp.height))
        if (glyphs.size < 2) return null

        val totalW = cropBmp.width.coerceAtLeast(1).toFloat()
        val lineInkH = (glyphs.maxOf { it.bottom } - glyphs.minOf { it.top }).toFloat().coerceAtLeast(8f)
        val specWords = extractScriptSegmentedWordSpans(specRes, specRes.headKind)
        val specCoveredIntervals = specWords.map { it.startNorm to it.endNorm }

        // Collect foreground glyphs not covered by specRes and group them into contiguous uncovered
        // horizontal runs (split only when a covered specialized interval lies between them or by a huge gap).
        val uncoveredGlyphs = glyphs.filter { g ->
            val gL = g.left / totalW
            val gR = g.right / totalW
            val gW = (gR - gL).coerceAtLeast(0.005f)
            val maxOv = specCoveredIntervals.maxOfOrNull { (s, e) ->
                (minOf(gR, e) - maxOf(gL, s)).coerceAtLeast(0f) / gW
            } ?: 0f
            maxOv < 0.25f
        }
        if (uncoveredGlyphs.isEmpty()) return null

        val runGapThresh = (lineInkH * 1.15f).coerceAtLeast(14f)
        val uncovered = ArrayList<Rect>(3)
        for (g in uncoveredGlyphs) {
            val prev = uncovered.lastOrNull()
            val blockedBySpec = prev != null && specCoveredIntervals.any { (s, e) ->
                val mid = (s + e) * 0.5f * totalW
                mid > prev.right && mid < g.left
            }
            if (prev != null && !blockedBySpec && g.left - prev.right <= runGapThresh) {
                uncovered[uncovered.lastIndex] = Rect(
                    minOf(prev.left, g.left),
                    minOf(prev.top, g.top),
                    maxOf(prev.right, g.right),
                    maxOf(prev.bottom, g.bottom)
                )
            } else {
                uncovered.add(Rect(g))
            }
        }
        val filteredUncovered = uncovered.filter { it.width() >= cropBmp.height * 0.45f }.take(3)
        if (filteredUncovered.isEmpty()) return null

        data class VisualSpanItem(
            val text: String,
            val tokens: List<DecodedCtcToken>,
            val startNorm: Float,
            val endNorm: Float,
            val avgConf: Float
        )

        val unifiedSteps = 1000
        val bgColor = sampleBorderMedianColor(cropBmp)
        val recoveredItems = ArrayList<VisualSpanItem>(filteredUncovered.size)
        for (cl in filteredUncovered) {
            val padX = (cl.height() * 0.18f).roundToInt().coerceIn(4, 14)
            val padY = (cl.height() * 0.14f).roundToInt().coerceIn(2, 8)
            val rawL = (cl.left - 2).coerceIn(0, (cropBmp.width - 2).coerceAtLeast(0))
            val rawR = (cl.right + 2).coerceIn(rawL + 2, cropBmp.width)
            val rawT = (cl.top - 1).coerceIn(0, (cropBmp.height - 2).coerceAtLeast(0))
            val rawB = (cl.bottom + 1).coerceIn(rawT + 2, cropBmp.height)
            val rawW = rawR - rawL
            val rawH = rawB - rawT
            if (rawW < 8 || rawH < 6) continue
            val wordBmpW = rawW + padX * 2
            val wordBmpH = rawH + padY * 2
            val wordBmp = try { createBitmap(wordBmpW, wordBmpH) } catch (_: Throwable) { null } ?: continue
            val pair = try {
                val c = Canvas(wordBmp)
                c.drawColor(bgColor)
                c.drawBitmap(cropBmp, Rect(rawL, rawT, rawR, rawB), Rect(padX, padY, padX + rawW, padY + rawH), null)
                runEslavAndLatinHeadsConcurrently(wordBmp, env, pageLexicon)
            } finally {
                if (!wordBmp.isRecycled) wordBmp.recycle()
            }
            val esWord = pair.first?.takeIf { it.text.isNotBlank() && it.averageConfidence >= 0.74f }
            val latWord = pair.second?.takeIf { it.text.isNotBlank() && it.averageConfidence >= 0.74f }
            val picked = when {
                esWord != null && latWord != null -> {
                    val esScore = computeScriptArbitrationScore(esWord.text, esWord.averageConfidence, RecHeadKind.CYRILLIC_ESLAV, pageLexicon, latWord.text, latWord.averageConfidence)
                    val latScore = computeScriptArbitrationScore(latWord.text, latWord.averageConfidence, RecHeadKind.LATIN, pageLexicon, esWord.text, esWord.averageConfidence)
                    if (latScore > esScore + 0.02f) latWord else esWord
                }
                esWord != null -> esWord
                latWord != null -> latWord
                else -> null
            } ?: continue
            val letters = picked.text.count { it.isLetter() }
            if (letters < 2) continue
            val subSteps = picked.totalTimesteps.coerceAtLeast(1).toFloat()
            val mappedTokens = picked.tokens.map { t ->
                val xStart = (rawL - padX + (t.startStep / subSteps) * wordBmpW).coerceIn(cl.left.toFloat(), cl.right.toFloat())
                val xEnd = (rawL - padX + ((t.endStep + 1f) / subSteps) * wordBmpW).coerceIn(xStart, cl.right.toFloat())
                val s = (xStart / totalW * unifiedSteps).roundToInt().coerceIn(0, unifiedSteps - 1)
                val e = (xEnd / totalW * unifiedSteps).roundToInt().coerceIn(s, unifiedSteps - 1)
                t.copy(startStep = s, endStep = e)
            }
            if (mappedTokens.isEmpty()) continue
            recoveredItems.add(
                VisualSpanItem(
                    text = mappedTokens.joinToString("") { it.text },
                    tokens = mappedTokens,
                    startNorm = (cl.left / totalW).coerceIn(0f, 1f),
                    endNorm = (cl.right / totalW).coerceIn(0f, 1f),
                    avgConf = picked.averageConfidence
                )
            )
        }
        if (recoveredItems.isEmpty()) return null

        val specTotalSteps = specRes.totalTimesteps.coerceAtLeast(1).toFloat()
        val allItems = ArrayList<VisualSpanItem>(specWords.size + recoveredItems.size)
        for (sw in specWords) {
            val mapped = sw.tokens.map { t ->
                val s = (t.startStep / specTotalSteps * unifiedSteps).roundToInt().coerceIn(0, unifiedSteps - 1)
                val e = (t.endStep / specTotalSteps * unifiedSteps).roundToInt().coerceIn(s, unifiedSteps - 1)
                t.copy(startStep = s, endStep = e)
            }
            allItems.add(VisualSpanItem(sw.text, mapped, sw.startNorm, sw.endNorm, sw.avgConf))
        }
        allItems.addAll(recoveredItems)
        allItems.sortBy { it.startNorm }

        val (_, orderedItems) = OcrBidiUtils.orderVisualWordsToLogical(allItems) { it.text }

        fun itemVisualStepBounds(item: VisualSpanItem): Pair<Int, Int> {
            val minS = (item.startNorm * unifiedSteps).roundToInt().coerceIn(0, unifiedSteps - 1)
            val maxE = (item.endNorm * unifiedSteps).roundToInt().coerceIn(minS, unifiedSteps - 1)
            return minS to maxE
        }

        val mergedTokens = ArrayList<DecodedCtcToken>(specRes.tokens.size + 16)
        var confSum = 0f
        var tokCount = 0
        for ((wIdx, entry) in orderedItems.withIndex()) {
            val item = entry.item
            if (wIdx > 0 && mergedTokens.isNotEmpty()) {
                val prevEntry = orderedItems[wIdx - 1]
                val (spStart, spEnd) = if (entry.runId == prevEntry.runId) {
                    val (prevMin, prevMax) = itemVisualStepBounds(prevEntry.item)
                    val (curMin, curMax) = itemVisualStepBounds(item)
                    if (entry.visualIndex > prevEntry.visualIndex) {
                        minOf(prevMax, curMin) to maxOf(prevMax, curMin)
                    } else {
                        minOf(curMax, prevMin) to maxOf(curMax, prevMin)
                    }
                } else {
                    val prevRunRight = itemVisualStepBounds(allItems[prevEntry.runMaxVisualIndex]).second
                    val prevRunLeft = itemVisualStepBounds(allItems[prevEntry.runMinVisualIndex]).first
                    val curRunLeft = itemVisualStepBounds(allItems[entry.runMinVisualIndex]).first
                    val curRunRight = itemVisualStepBounds(allItems[entry.runMaxVisualIndex]).second
                    if (entry.runMinVisualIndex > prevEntry.runMaxVisualIndex) {
                        minOf(prevRunRight, curRunLeft) to maxOf(prevRunRight, curRunLeft)
                    } else {
                        minOf(curRunRight, prevRunLeft) to maxOf(curRunRight, prevRunLeft)
                    }
                }
                mergedTokens.add(DecodedCtcToken(" ", spStart, spEnd, 1f))
            }
            for (t in item.tokens) {
                mergedTokens.add(t)
                confSum += t.confidence
                tokCount++
            }
        }
        if (mergedTokens.isEmpty() || tokCount == 0) return null
        val normalized = normalizeCtcTokens(mergedTokens)
        val avgConf = confSum / tokCount
        return CtcDecodeResult(
            text = normalized.joinToString("") { it.text },
            tokens = normalized,
            totalTimesteps = unifiedSteps,
            averageConfidence = avgConf,
            arbitrationScore = (avgConf + 0.06f).coerceAtMost(1f),
            headKind = specRes.headKind
        )
    }

    private fun selectBetterWithSpecializedCandidate(
        cur: CtcDecodeResult?,
        candidate: CtcDecodeResult?,
        pageLexicon: Set<String>
    ): CtcDecodeResult? {
        if (candidate == null || candidate.text.isBlank()) return cur
        if (cur == null) return candidate
        val candScore = computeScriptArbitrationScore(
            candidate.text, candidate.averageConfidence, candidate.headKind,
            pageLexicon, cur.text, cur.averageConfidence
        )
        val curReScored = computeScriptArbitrationScore(
            cur.text, cur.averageConfidence, cur.headKind,
            pageLexicon, candidate.text, candidate.averageConfidence
        )
        val nativeMatch = containsNativeScriptForHead(candidate.text, candidate.headKind)
        val candCov = computeTimelineCoverage(candidate)
        val curCov = computeTimelineCoverage(cur)
        val candChars = countNonBlankChars(candidate.text)
        val curChars = countNonBlankChars(cur.text)
        val curHasLetters = cur.text.any { it.isLetter() }
        val muchBetterCoverage = nativeMatch &&
            candidate.averageConfidence >= 0.78f &&
            candCov >= curCov + 0.18f &&
            candChars >= curChars + 2 &&
            (!curHasLetters || curCov < 0.65f)
        val distinctShortNative = candChars in 1..2 &&
            countDistinctNonHomoglyphNativeChars(candidate.text, candidate.headKind) >= 1 &&
            candidate.averageConfidence >= 0.88f &&
            (cur.text.isBlank() ||
                candidate.averageConfidence >= cur.averageConfidence + 0.04f ||
                (candidate.averageConfidence >= 0.94f && candidate.averageConfidence >= cur.averageConfidence - 0.01f) ||
                (!curHasLetters && candidate.averageConfidence >= 0.90f))
        val margin = if (nativeMatch) 0.03f else 0.07f
        return if (candScore > curReScored + margin ||
            muchBetterCoverage ||
            distinctShortNative ||
            (nativeMatch && candidate.averageConfidence >= 0.84f && cur.averageConfidence < 0.74f)
        ) {
            val effectiveScore = if (muchBetterCoverage || distinctShortNative) {
                maxOf(candScore, candidate.averageConfidence)
            } else {
                candScore
            }
            candidate.copy(arbitrationScore = effectiveScore)
        } else {
            cur
        }
    }

    private fun runBaseAndLeadRecHeads(
        cropBmp: Bitmap,
        env: OrtEnvironment,
        pageLexicon: Set<String> = emptySet(),
        preferredLanguageCode: String = "",
        stickySpecializedHead: RecHeadKind? = null,
        stickyBaseHead: RecHeadKind? = null,
        allowSpecializedLead: Boolean = true
    ): BaseArbitrationState {
        val tried = HashSet<RecHeadKind>(4)
        val leadHead = if (allowSpecializedLead) {
            resolvePreferredSpecializedHead(preferredLanguageCode, pageLexicon, stickySpecializedHead)
        } else {
            null
        }
        var bestSpecialized: CtcDecodeResult? = null

        if (leadHead != null) {
            tried.add(leadHead)
            val leadRes = runRecHead(leadHead, cropBmp, env, pageLexicon)
            if (leadRes != null && leadRes.text.isNotBlank()) {
                bestSpecialized = leadRes
                val leadCovOk = computeTimelineCoverage(leadRes) >= 0.72f ||
                    (countNonBlankChars(leadRes.text) in 1..2 &&
                        countDistinctNonHomoglyphNativeChars(leadRes.text, leadHead) >= 1 &&
                        leadRes.averageConfidence >= 0.90f)
                // If the specialized lead head produced a suspicious/low-confidence non-native span
                // (e.g. Cyrillic/diacritic Latin garbled as ASCII beside Japanese/Arabic), let eslav/latin
                // run so tryMergeSpecializedWithBases can recover the European words cleanly.
                val leadHasSuspiciousNonNative = extractScriptSegmentedWordSpans(leadRes, leadHead).any { sw ->
                    val letters = sw.text.count { it.isLetter() }
                    letters >= 2 && countNativeScriptCharsForHead(sw.text, leadHead) == 0 && sw.avgConf < 0.88f
                }
                if (containsNativeScriptForHead(leadRes.text, leadHead) &&
                    leadRes.averageConfidence >= 0.80f &&
                    leadRes.arbitrationScore >= 0.72f &&
                    leadCovOk &&
                    !leadHasSuspiciousNonNative
                ) {
                    return BaseArbitrationState(leadRes, leadRes, tried, earlyResolved = true)
                }
            }
        }

        // Fast mono-script path: when >=2 prior lines on this page were pure Cyrillic or pure Latin,
        // try that winning head alone first; only run the opposing base head if anything looks mixed or weak.
        val eslavRes: CtcDecodeResult?
        val latinRes: CtcDecodeResult?
        if (leadHead == null && (stickyBaseHead == RecHeadKind.CYRILLIC_ESLAV || stickyBaseHead == RecHeadKind.LATIN)) {
            val firstRes = runRecHead(stickyBaseHead, cropBmp, env, pageLexicon)
            tried.add(stickyBaseHead)
            if (isPureStrongBaseHeadMatch(firstRes, stickyBaseHead)) {
                return BaseArbitrationState(
                    best = firstRes,
                    bestSpecialized = bestSpecialized,
                    tried = tried,
                    eslavRes = if (stickyBaseHead == RecHeadKind.CYRILLIC_ESLAV) firstRes else null,
                    latinRes = if (stickyBaseHead == RecHeadKind.LATIN) firstRes else null,
                    earlyResolved = true
                )
            }
            val otherKind = if (stickyBaseHead == RecHeadKind.CYRILLIC_ESLAV) RecHeadKind.LATIN else RecHeadKind.CYRILLIC_ESLAV
            val secondRes = runRecHead(otherKind, cropBmp, env, pageLexicon)
            tried.add(otherKind)
            if (stickyBaseHead == RecHeadKind.CYRILLIC_ESLAV) {
                eslavRes = firstRes
                latinRes = secondRes
            } else {
                eslavRes = secondRes
                latinRes = firstRes
            }
        } else {
            val pair = runEslavAndLatinHeadsConcurrently(cropBmp, env, pageLexicon)
            eslavRes = pair.first
            latinRes = pair.second
            tried.add(RecHeadKind.CYRILLIC_ESLAV)
            tried.add(RecHeadKind.LATIN)
        }

        val preferredBaseScript = resolvePreferredBaseScript(preferredLanguageCode, pageLexicon, stickyBaseHead)
        var best: CtcDecodeResult? = when {
            eslavRes != null && eslavRes.text.isNotBlank() && latinRes != null && latinRes.text.isNotBlank() -> {
                val wordMerged = mergeEslavAndLatinWordByWord(eslavRes, latinRes, pageLexicon)
                val esScore = computeScriptArbitrationScore(
                    eslavRes.text, eslavRes.averageConfidence, RecHeadKind.CYRILLIC_ESLAV,
                    pageLexicon, latinRes.text, latinRes.averageConfidence
                )
                val latScore = computeScriptArbitrationScore(
                    latinRes.text, latinRes.averageConfidence, RecHeadKind.LATIN,
                    pageLexicon, eslavRes.text, eslavRes.averageConfidence
                )
                val bothPureHomoglyph = isPureCyrLatHomoglyphText(eslavRes.text) && isPureCyrLatHomoglyphText(latinRes.text)
                val lineWinner = if (bothPureHomoglyph && preferredBaseScript != null) {
                    val esExactLex = pageLexicon.isNotEmpty() && eslavRes.text.trim() in pageLexicon
                    val latExactLex = pageLexicon.isNotEmpty() && latinRes.text.trim() in pageLexicon
                    val homoglyphSame = areHomoglyphEquivalent(eslavRes.text.trim(), latinRes.text.trim())
                    when {
                        latExactLex && !esExactLex -> latinRes.copy(arbitrationScore = maxOf(latScore, esScore))
                        esExactLex && !latExactLex ->
                            convertCtcResultStrictHomoglyphs(eslavRes, RecHeadKind.CYRILLIC_ESLAV)
                                .copy(arbitrationScore = maxOf(esScore, latScore))
                        preferredBaseScript == RecHeadKind.LATIN &&
                            (homoglyphSame || latinRes.averageConfidence >= eslavRes.averageConfidence - 0.12f) &&
                            countNonBlankChars(latinRes.text) * 10 >= countNonBlankChars(eslavRes.text) * 8 ->
                            latinRes.copy(arbitrationScore = maxOf(latScore, esScore))
                        preferredBaseScript == RecHeadKind.CYRILLIC_ESLAV &&
                            (homoglyphSame || eslavRes.averageConfidence >= latinRes.averageConfidence - 0.12f) &&
                            countNonBlankChars(eslavRes.text) * 10 >= countNonBlankChars(latinRes.text) * 8 ->
                            convertCtcResultStrictHomoglyphs(eslavRes, RecHeadKind.CYRILLIC_ESLAV)
                                .copy(arbitrationScore = maxOf(esScore, latScore))
                        else -> {
                            val qualityPick = if (latScore > esScore) latinRes.copy(arbitrationScore = latScore) else eslavRes.copy(arbitrationScore = esScore)
                            convertCtcResultStrictHomoglyphs(qualityPick, preferredBaseScript)
                        }
                    }
                } else if (latScore > esScore + 0.02f &&
                    countNonBlankChars(latinRes.text) * 10 >= countNonBlankChars(eslavRes.text) * 7
                ) {
                    latinRes.copy(arbitrationScore = latScore)
                } else {
                    eslavRes.copy(arbitrationScore = esScore)
                }
                if (wordMerged != null && wordMerged.averageConfidence >= lineWinner.averageConfidence - 0.06f) {
                    wordMerged
                } else {
                    lineWinner
                }
            }
            eslavRes != null && eslavRes.text.isNotBlank() ->
                if (preferredBaseScript != null && isPureCyrLatHomoglyphText(eslavRes.text) &&
                    (pageLexicon.isEmpty() || eslavRes.text.trim() !in pageLexicon)
                ) {
                    convertCtcResultStrictHomoglyphs(eslavRes, preferredBaseScript)
                } else {
                    eslavRes
                }
            latinRes != null && latinRes.text.isNotBlank() ->
                if (preferredBaseScript != null && isPureCyrLatHomoglyphText(latinRes.text) &&
                    (pageLexicon.isEmpty() || latinRes.text.trim() !in pageLexicon)
                ) {
                    convertCtcResultStrictHomoglyphs(latinRes, preferredBaseScript)
                } else {
                    latinRes
                }
            else -> null
        }
        best?.let { curBest ->
            if (curBest.headKind == RecHeadKind.CYRILLIC_ESLAV) {
                best = refineSuspiciousWordsWithIsolatedLatinHead(cropBmp, curBest, env, pageLexicon) ?: curBest
            }
        }
        val stateSoFar = BaseArbitrationState(best, bestSpecialized, tried, eslavRes, latinRes)
        val mergedWithLead = tryMergeSpecializedWithBases(stateSoFar, bestSpecialized)
            ?: recoverUncoveredBaseClustersAroundSpecialized(cropBmp, bestSpecialized, env, pageLexicon)
        best = if (mergedWithLead != null) {
            mergedWithLead
        } else {
            selectBetterWithSpecializedCandidate(best, bestSpecialized, pageLexicon)
        }
        return BaseArbitrationState(best, bestSpecialized, tried, eslavRes, latinRes)
    }

    /**
     * Detects when a base head (`LATIN` or `CYRILLIC_ESLAV`) outputs non-base script glyphs that
     * exist partially in its vocabulary (notably unaccented lowercase Greek in `latin_ppocrv5_rec`,
     * which drops Greek capitals/tonos accents like `Καλημέρα -> αλημρα`), signaling that the
     * dedicated specialized head MUST run immediately.
     */
    private fun detectLeakedSpecializedHeadFromBase(res: CtcDecodeResult?): RecHeadKind? {
        if (res == null || isSpecializedHead(res.headKind) || res.text.isBlank()) return null
        if (res.text.count(::isGreekChar) >= 2) return RecHeadKind.GREEK
        return null
    }

    private fun runSpecializedCascadeOnState(
        cropBmp: Bitmap,
        env: OrtEnvironment,
        baseState: BaseArbitrationState,
        pageLexicon: Set<String> = emptySet()
    ): CtcDecodeResult? {
        if (baseState.earlyResolved) return baseState.best ?: baseState.bestSpecialized
        var best = baseState.best
        val bestNow = best
        val leakedSpecHead = detectLeakedSpecializedHeadFromBase(bestNow)
            ?: detectLeakedSpecializedHeadFromBase(baseState.latinRes)
            ?: detectLeakedSpecializedHeadFromBase(baseState.eslavRes)
        val hasCollapsedForeignWord = bestNow != null &&
            !isSpecializedHead(bestNow.headKind) &&
            extractWordSpans(bestNow).let { ws ->
                ws.size >= 2 && ws.any { w -> w.text.any { it.isLetter() } && w.avgConf < 0.62f }
            }
        val needsFallback = bestNow == null ||
            leakedSpecHead != null ||
            computeTimelineCoverage(bestNow) < 0.70f ||
            bestNow.averageConfidence < 0.78f ||
            bestNow.arbitrationScore < 0.68f ||
            hasCollapsedForeignWord
        if (!needsFallback) return bestNow

        val defaultOrder = listOf(
            RecHeadKind.PRIMARY_MULTILINGUAL,
            RecHeadKind.ARABIC,
            RecHeadKind.KOREAN,
            RecHeadKind.HEBREW,
            RecHeadKind.GREEK,
            RecHeadKind.DEVANAGARI,
            RecHeadKind.THAI
        )
        // Reorder untried specialized heads by lightweight (~0.1 ms, zero-model) glyph-geometry
        // signature + RAM-locality bonus so unmistakable scripts (Devanagari shirorekha, Arabic
        // cursive + dots, Thai tri-tier marks, CJK/Korean blocks, Hebrew roof) run first.
        val untried = ArrayList<RecHeadKind>(defaultOrder.size)
        val resident = HashSet<RecHeadKind>(4)
        for (k in defaultOrder) {
            if (k !in baseState.tried) {
                untried.add(k)
                if (recHeadSlots[k]?.session != null) resident.add(k)
            }
        }
        val geomOrdered = OcrScriptGeometryPrioritizer.prioritize(cropBmp, untried, resident)
        val ordered = if (leakedSpecHead != null && leakedSpecHead in geomOrdered) {
            ArrayList<RecHeadKind>(geomOrdered.size).apply {
                add(leakedSpecHead)
                for (k in geomOrdered) if (k != leakedSpecHead) add(k)
            }
        } else {
            geomOrdered
        }

        for (kind in ordered) {
            val slot = recHeadSlots[kind] ?: continue
            if (slot.session == null && (slot.attemptedLoad || slot.assetPaths.isEmpty())) continue
            baseState.tried.add(kind)
            val res = runRecHead(kind, cropBmp, env, pageLexicon)
            val merged = tryMergeSpecializedWithBases(baseState, res)
                ?: recoverUncoveredBaseClustersAroundSpecialized(cropBmp, res, env, pageLexicon)
            if (merged != null) {
                val curCov = best?.let(::computeTimelineCoverage) ?: 0f
                val curBest = best
                val mergedCov = computeTimelineCoverage(merged)
                val replacesBase = curBest != null && !isSpecializedHead(curBest.headKind) &&
                    merged.arbitrationScore >= curBest.arbitrationScore - 0.04f &&
                    mergedCov >= curCov - 0.05f
                if (curBest == null ||
                    replacesBase ||
                    mergedCov >= curCov + 0.04f ||
                    merged.arbitrationScore >= curBest.arbitrationScore + 0.02f
                ) {
                    best = merged
                }
            } else {
                best = selectBetterWithSpecializedCandidate(best, res, pageLexicon)
            }
            val curBest = best
            if (curBest != null && curBest.headKind == kind) {
                val nativeCount = countNativeScriptCharsForHead(curBest.text, kind)
                val strongMultiCharNative = (nativeCount >= 3 || (merged != null && nativeCount >= 2)) &&
                    curBest.averageConfidence >= 0.78f &&
                    curBest.arbitrationScore >= 0.74f &&
                    computeTimelineCoverage(curBest) >= 0.60f
                val strongShortNative = nativeCount >= 1 &&
                    curBest.averageConfidence >= 0.86f &&
                    curBest.arbitrationScore >= 0.78f &&
                    (computeTimelineCoverage(curBest) >= 0.65f ||
                        (countNonBlankChars(curBest.text) in 1..2 &&
                            countDistinctNonHomoglyphNativeChars(curBest.text, kind) >= 1 &&
                            curBest.averageConfidence >= 0.92f))
                if (strongMultiCharNative || strongShortNative) {
                    break
                }
            }
        }
        return best ?: baseState.bestSpecialized
    }

    private fun runRecHeadArbitration(
        cropBmp: Bitmap,
        env: OrtEnvironment,
        pageLexicon: Set<String> = emptySet(),
        preferredLanguageCode: String = "",
        stickySpecializedHead: RecHeadKind? = null,
        stickyBaseHead: RecHeadKind? = null,
        allowSpecializedLead: Boolean = true,
        allowSpecializedCascade: Boolean = true
    ): CtcDecodeResult? {
        val baseState = runBaseAndLeadRecHeads(
            cropBmp, env, pageLexicon, preferredLanguageCode,
            stickySpecializedHead, stickyBaseHead, allowSpecializedLead
        )
        return if (allowSpecializedCascade) {
            runSpecializedCascadeOnState(cropBmp, env, baseState, pageLexicon)
        } else {
            baseState.best ?: baseState.bestSpecialized
        }
    }

    /**
     * Computes a normalized script-coherence and lexicon-grounded arbitration score for a candidate recognition result.
     */
    internal fun computeScriptArbitrationScore(
        text: String,
        avgMarginalConfidence: Float,
        headKind: RecHeadKind,
        pageLexicon: Set<String> = emptySet(),
        counterpartText: String = "",
        counterpartConfidence: Float = 0f
    ): Float {
        if (text.isBlank()) return 0f

        val lexiconHasHan = pageLexicon.any { w -> w.any(::isCjkOrKanaChar) }
        val lexiconHasCyr = pageLexicon.any { w -> w.any { it in '\u0400'..'\u052F' } }

        // Compensate for smaller softmax denominators of focused 120..850-class heads vs 18k-class CJK head
        val calibratedBaseConf = when (headKind) {
            RecHeadKind.CYRILLIC_ESLAV -> (avgMarginalConfidence - 0.055f).coerceAtLeast(0f)
            RecHeadKind.HEBREW, RecHeadKind.GREEK, RecHeadKind.THAI, RecHeadKind.DEVANAGARI, RecHeadKind.ARABIC ->
                (avgMarginalConfidence - 0.045f).coerceAtLeast(0f)
            else -> avgMarginalConfidence
        }

        var penalty = 0f
        var bonus = 0f

        val words = text.trim().split(Regex("\\s+")).filter { it.isNotEmpty() }
        var totalCyr = 0
        var totalUniqueCyr = 0
        var totalLat = 0
        var totalUniqueLat = 0
        var totalUniqueAsciiLat = 0
        var totalHan = 0
        var totalAr = 0
        var totalHeb = 0
        var totalKor = 0
        var totalGrk = 0
        var totalDev = 0
        var totalThai = 0

        for (word in words) {
            var wordHasLat = false
            var wordHasCyr = false
            var wordHasHan = false
            var wordHasOtherScript = false
            for (ch in word) {
                when {
                    ch in '\u0400'..'\u052F' -> {
                        wordHasCyr = true
                        totalCyr++
                        if (ch !in "АВЕКМНОРСТУХІЇЈаеорсухіїј") {
                            totalUniqueCyr++
                        }
                    }
                    ch in 'A'..'Z' || ch in 'a'..'z' || ch in '\u00C0'..'\u024F' -> {
                        wordHasLat = true
                        totalLat++
                        if (ch !in "ABCEHKMOPTXaceopxy") {
                            totalUniqueLat++
                            if (ch in 'A'..'Z' || ch in 'a'..'z') {
                                totalUniqueAsciiLat++
                            }
                        }
                    }
                    isCjkOrKanaChar(ch) -> {
                        wordHasHan = true
                        totalHan++
                    }
                    isArabicChar(ch) -> { wordHasOtherScript = true; totalAr++ }
                    isHebrewChar(ch) -> { wordHasOtherScript = true; totalHeb++ }
                    isHangulChar(ch) -> { wordHasOtherScript = true; totalKor++ }
                    isGreekChar(ch) -> { wordHasOtherScript = true; totalGrk++ }
                    isDevanagariChar(ch) -> { wordHasOtherScript = true; totalDev++ }
                    isThaiChar(ch) -> { wordHasOtherScript = true; totalThai++ }
                }
            }

            if (wordHasHan && (wordHasLat || wordHasCyr)) {
                penalty += 0.42f
            } else if (wordHasOtherScript && (wordHasLat || wordHasCyr || wordHasHan)) {
                penalty += 0.22f
            } else if (wordHasLat && wordHasCyr) {
                penalty += 0.14f
            }

            val cleanWord = word.trim(',', '.', ';', ':', '!', '?', '(', ')', '[', ']', '"', '«', '»')
            if (cleanWord.length >= 2 && pageLexicon.isNotEmpty()) {
                val normalizedWord = normalizeIntraWordHomoglyphs(cleanWord)
                if (cleanWord in pageLexicon ||
                    normalizedWord in pageLexicon ||
                    pageLexicon.any { it.equals(cleanWord, ignoreCase = true) || it.equals(normalizedWord, ignoreCase = true) }
                ) {
                    bonus += 0.18f
                }
            }
        }

        val counterpartHasDistinctCyrillic = counterpartText.any {
            it in '\u0400'..'\u052F' && it !in "АВЕКМНОРСТУХІЇЈаеорсухіїј"
        }

        if (totalHan > 0 && !lexiconHasHan) {
            if (lexiconHasCyr || (counterpartHasDistinctCyrillic && counterpartConfidence >= 0.68f)) {
                penalty += 0.40f
            } else if (totalCyr + totalLat > totalHan) {
                penalty += 0.28f
            } else if (avgMarginalConfidence < 0.84f && counterpartConfidence >= 0.78f && counterpartText.any { it.isLetter() }) {
                penalty += 0.22f
            }
        }

        val counterpartUniqueAsciiLatCount = counterpartText.count {
            (it in 'A'..'Z' || it in 'a'..'z') && it !in "ABCEHKMOPTXaceopxy"
        }

        if (headKind == RecHeadKind.CYRILLIC_ESLAV && totalUniqueCyr >= 1 && avgMarginalConfidence >= 0.72f &&
            (counterpartUniqueAsciiLatCount < 2 || counterpartConfidence < avgMarginalConfidence)
        ) {
            bonus += 0.08f
        }

        val counterpartHasDistinctLatin = counterpartText.any {
            (it in 'A'..'Z' || it in 'a'..'z' || it in '\u00C0'..'\u024F') && it !in "ABCEHKMOPTXaceopxy"
        }
        if ((headKind == RecHeadKind.LATIN || headKind == RecHeadKind.PRIMARY_MULTILINGUAL) &&
            totalUniqueLat >= 1 && avgMarginalConfidence >= 0.72f &&
            (!counterpartHasDistinctCyrillic || totalUniqueAsciiLat >= 2)
        ) {
            bonus += 0.08f
        }
        if (headKind == RecHeadKind.CYRILLIC_ESLAV && totalUniqueCyr == 0 && counterpartHasDistinctLatin && counterpartConfidence >= 0.70f) {
            penalty += 0.10f
        }
        if ((headKind == RecHeadKind.LATIN || headKind == RecHeadKind.PRIMARY_MULTILINGUAL) &&
            totalUniqueAsciiLat == 0 && totalUniqueLat <= 1 &&
            counterpartHasDistinctCyrillic && counterpartConfidence >= 0.70f
        ) {
            penalty += 0.12f
        }

        // Reward specialized script heads when they cleanly decode native characters of their target script
        val nativeScriptChars = when (headKind) {
            RecHeadKind.PRIMARY_MULTILINGUAL -> totalHan
            RecHeadKind.ARABIC -> totalAr
            RecHeadKind.HEBREW -> totalHeb
            RecHeadKind.KOREAN -> totalKor
            RecHeadKind.GREEK -> totalGrk
            RecHeadKind.DEVANAGARI -> totalDev
            RecHeadKind.THAI -> totalThai
            else -> 0
        }
        if (isSpecializedHead(headKind)) {
            val distinctSingleNative = countDistinctNonHomoglyphNativeChars(text, headKind)
            val nonBlankLen = countNonBlankChars(text)
            if (nativeScriptChars >= 2 && avgMarginalConfidence >= 0.76f && !counterpartHasDistinctCyrillic) {
                bonus += 0.11f
            } else if (distinctSingleNative >= 1 &&
                nonBlankLen in 1..2 &&
                avgMarginalConfidence >= 0.88f &&
                !counterpartHasDistinctCyrillic &&
                (counterpartText.isBlank() ||
                    !counterpartText.any { it.isLetter() } ||
                    counterpartConfidence <= avgMarginalConfidence - 0.03f)
            ) {
                bonus += 0.10f
            } else if (nativeScriptChars == 0 && headKind != RecHeadKind.PRIMARY_MULTILINGUAL) {
                penalty += 0.08f
            }
        }

        return (calibratedBaseConf - penalty + bonus.coerceAtMost(0.26f)).coerceIn(0f, 1f)
    }

    private fun sampleBorderMedianColor(bmp: Bitmap): Int {
        val w = bmp.width.coerceAtLeast(1)
        val h = bmp.height.coerceAtLeast(1)
        val reds = IntArray(16)
        val greens = IntArray(16)
        val blues = IntArray(16)
        var n = 0
        fun record(x: Int, y: Int) {
            if (n >= 16) return
            val c = bmp[x.coerceIn(0, w - 1), y.coerceIn(0, h - 1)]
            reds[n] = (c ushr 16) and 0xFF
            greens[n] = (c ushr 8) and 0xFF
            blues[n] = c and 0xFF
            n++
        }
        for (i in 0 until 6) {
            val y = (i * (h - 1)) / 5
            record(w - 1, y)
            record(0, y)
        }
        for (i in 1..2) {
            val x = (i * (w - 1)) / 3
            record(x, 0)
            record(x, h - 1)
        }
        reds.sort(0, n)
        greens.sort(0, n)
        blues.sort(0, n)
        val mid = n / 2
        return Color.rgb(reds[mid], greens[mid], blues[mid])
    }

    private fun runOnnxRecognitionWithDynamicSlicing(
        cropBmp: Bitmap,
        env: OrtEnvironment,
        slot: RecHeadSlot,
        supportsDynamicW: Boolean,
        targetH: Int = 48,
        headKind: RecHeadKind,
        pageLexicon: Set<String> = emptySet()
    ): CtcDecodeResult? {
        val effectiveH = targetH.coerceIn(32, 64)
        val aspect = cropBmp.width.toFloat() / cropBmp.height.coerceAtLeast(1)

        // Word-level Hebrew CTC recognizer (<= 25 chars, outputs LOGICAL Unicode order per word):
        // segment multi-word strips along inter-word gaps, decode each word crop in logical order,
        // project each word's glyphs onto its visual pixel span via UAX #9, and order RTL words right-to-left.
        if (headKind == RecHeadKind.HEBREW && aspect > 1.8f) {
            val glyphs = segmentLineIntoGlyphRects(cropBmp, Rect(0, 0, cropBmp.width, cropBmp.height))
            if (glyphs.size >= 2) {
                val medH = glyphs.map { it.height() }.sorted()[glyphs.size / 2].toFloat().coerceAtLeast(8f)
                val gapThresh = (medH * 0.30f).coerceAtLeast(3.2f)
                val clusters = ArrayList<Rect>()
                for (g in glyphs) {
                    val prev = clusters.lastOrNull()
                    if (prev != null && g.left - prev.right < gapThresh) {
                        clusters[clusters.lastIndex] = Rect(
                            minOf(prev.left, g.left),
                            minOf(prev.top, g.top),
                            maxOf(prev.right, g.right),
                            maxOf(prev.bottom, g.bottom)
                        )
                    } else {
                        clusters.add(Rect(g))
                    }
                }
                if (clusters.size >= 2) {
                    data class DecodedVisualWord(
                        val text: String,
                        val tokens: List<DecodedCtcToken>,
                        val startStep: Int,
                        val endStep: Int
                    )
                    val unifiedSteps = 1000
                    val visualWords = ArrayList<DecodedVisualWord>(clusters.size)
                    var confSum = 0f
                    val totalW = cropBmp.width.coerceAtLeast(1).toFloat()
                    for (cl in clusters) {
                        val pad = (cl.height() * 0.16f).roundToInt().coerceIn(2, 10)
                        val sl = (cl.left - pad).coerceIn(0, (cropBmp.width - 2).coerceAtLeast(0))
                        val sr = (cl.right + pad).coerceIn(sl + 2, cropBmp.width)
                        val sw = sr - sl
                        if (sw < 4) continue
                        val wordBmp = try { Bitmap.createBitmap(cropBmp, sl, 0, sw, cropBmp.height) } catch (_: Throwable) { null } ?: continue
                        val wordAspect = sw.toFloat() / cropBmp.height.coerceAtLeast(1)
                        val wordTargetW = if (supportsDynamicW) {
                            (((effectiveH * wordAspect).roundToInt() + 7) / 8 * 8).coerceIn(48, 640)
                        } else {
                            320
                        }
                        val subRes = try {
                            runSingleCropRecognitionOnnx(wordBmp, env, slot, effectiveH, wordTargetW, headKind, pageLexicon, applyBidiReorder = false)
                        } finally {
                            if (wordBmp !== cropBmp && !wordBmp.isRecycled) wordBmp.recycle()
                        }
                        if (subRes != null && subRes.tokens.isNotEmpty()) {
                            val clStartStep = (cl.left / totalW * unifiedSteps).roundToInt().coerceIn(0, unifiedSteps - 1)
                            val clEndStep = (cl.right / totalW * unifiedSteps).roundToInt().coerceIn(clStartStep + 1, unifiedSteps)
                            val wordText = subRes.tokens.joinToString("") { it.text }
                            val isLtrWord = !OcrBidiUtils.containsRtlText(wordText)
                            val mappedTokens = if (!isLtrWord) {
                                OcrBidiUtils.assignVisualStepsToLogicalCtcTokens(subRes.tokens, clStartStep, clEndStep)
                            } else {
                                val subSteps = subRes.totalTimesteps.coerceAtLeast(1).toFloat()
                                subRes.tokens.map { tok ->
                                    val s = ((sl + (tok.startStep / subSteps) * sw) / totalW * unifiedSteps).roundToInt().coerceIn(0, unifiedSteps - 1)
                                    val e = ((sl + ((tok.endStep + 1f) / subSteps) * sw) / totalW * unifiedSteps).roundToInt().coerceIn(s, unifiedSteps - 1)
                                    tok.copy(startStep = s, endStep = e)
                                }
                            }
                            visualWords.add(DecodedVisualWord(wordText, mappedTokens, clStartStep, clEndStep))
                            confSum += subRes.averageConfidence
                        }
                    }
                    if (visualWords.isNotEmpty()) {
                        val (_, orderedWords) = OcrBidiUtils.orderVisualWordsToLogical(visualWords) { it.text }
                        val logicalTokens = ArrayList<DecodedCtcToken>(visualWords.sumOf { it.tokens.size } + visualWords.size)
                        for ((wIdx, entry) in orderedWords.withIndex()) {
                            val w = entry.item
                            if (wIdx > 0) {
                                val prevEntry = orderedWords[wIdx - 1]
                                val (leftEdge, rightEdge) = if (entry.runId == prevEntry.runId) {
                                    if (entry.visualIndex > prevEntry.visualIndex) {
                                        prevEntry.item.endStep to w.startStep
                                    } else {
                                        w.endStep to prevEntry.item.startStep
                                    }
                                } else {
                                    if (entry.runMinVisualIndex > prevEntry.runMaxVisualIndex) {
                                        visualWords[prevEntry.runMaxVisualIndex].endStep to visualWords[entry.runMinVisualIndex].startStep
                                    } else {
                                        visualWords[entry.runMaxVisualIndex].endStep to visualWords[prevEntry.runMinVisualIndex].startStep
                                    }
                                }
                                val spStart = minOf(leftEdge, rightEdge).coerceIn(0, unifiedSteps - 1)
                                val spEnd = maxOf(leftEdge, rightEdge).coerceIn(spStart, unifiedSteps - 1)
                                logicalTokens.add(DecodedCtcToken(" ", spStart, spEnd, 1f))
                            }
                            logicalTokens.addAll(w.tokens)
                        }
                        val finalText = logicalTokens.joinToString("") { it.text }
                        val avgConf = confSum / visualWords.size.coerceAtLeast(1)
                        return CtcDecodeResult(
                            text = finalText,
                            tokens = logicalTokens,
                            totalTimesteps = unifiedSteps,
                            averageConfidence = avgConf,
                            arbitrationScore = computeScriptArbitrationScore(finalText, avgConf, headKind, pageLexicon),
                            headKind = headKind
                        )
                    }
                }
            }
        }

        // Slice ultra-wide lines for BOTH fixed-width (aspect > 6.8) and dynamic-width (aspect > 36, avoiding 1920px squish)
        val shouldSlice = cropBmp.width >= 32 && ((!supportsDynamicW && aspect > 6.8f) || (supportsDynamicW && aspect > 36.0f))
        if (shouldSlice) {
            val sliceAspect = if (supportsDynamicW) 30.0f else 5.8f
            val sliceWidthPx = (cropBmp.height * sliceAspect).roundToInt().coerceIn(32, cropBmp.width)
            val overlapPx = (cropBmp.height * 0.85f).roundToInt().coerceIn(16, 64).coerceAtMost(sliceWidthPx / 3)
            val stepPx = (sliceWidthPx - overlapPx).coerceAtLeast(16)
            data class DecodedSlice(val curX: Int, val width: Int, val res: CtcDecodeResult)
            val decodedSlices = ArrayList<DecodedSlice>()
            var curX = 0
            val unifiedSteps = 1000
            val totalW = cropBmp.width.coerceAtLeast(1).toFloat()

            while (curX < cropBmp.width) {
                val w = minOf(sliceWidthPx, cropBmp.width - curX)
                if (w < 8) break
                val sliceBmp = Bitmap.createBitmap(cropBmp, curX, 0, w, cropBmp.height)
                val sliceTensorW = if (supportsDynamicW) {
                    (((effectiveH * (w.toFloat() / cropBmp.height.coerceAtLeast(1))).roundToInt() + 7) / 8 * 8).coerceIn(48, 1920)
                } else {
                    320
                }
                val subRes = runSingleCropRecognitionOnnx(
                    sliceBmp, env, slot, effectiveH, sliceTensorW, headKind, pageLexicon, applyBidiReorder = false
                )
                if (sliceBmp !== cropBmp) sliceBmp.recycle()

                if (subRes != null && subRes.text.isNotEmpty()) {
                    decodedSlices.add(DecodedSlice(curX, w, subRes))
                }
                if (curX + w >= cropBmp.width) break
                curX += stepPx
            }
            if (decodedSlices.isEmpty()) return null

            val isHebrewRtlLine = headKind == RecHeadKind.HEBREW &&
                OcrBidiUtils.isVisualLinePrimarilyRtl(decodedSlices.joinToString(" ") { it.res.text })
            val stitchOrder = if (isHebrewRtlLine) decodedSlices.asReversed() else decodedSlices
            val combinedTokens = ArrayList<DecodedCtcToken>()
            val combinedText = StringBuilder()
            var confSum = 0f
            for (sl in stitchOrder) {
                val subRes = sl.res
                var appendStr = subRes.text
                var matchedK = 0
                if (combinedText.isNotEmpty()) {
                    val existing = combinedText.toString()
                    val maxOverlap = minOf(3, minOf(existing.length, appendStr.length))
                    for (k in maxOverlap downTo 1) {
                        if (existing.endsWith(appendStr.substring(0, k))) {
                            matchedK = k
                            break
                        }
                    }
                    if (matchedK > 0) {
                        appendStr = appendStr.substring(matchedK)
                    }
                }
                combinedText.append(appendStr)
                val sliceStartStep = (sl.curX / totalW * unifiedSteps).roundToInt().coerceIn(0, unifiedSteps - 1)
                val sliceEndStep = ((sl.curX + sl.width) / totalW * unifiedSteps).roundToInt().coerceIn(sliceStartStep + 1, unifiedSteps)
                val keptTokens = ArrayList<DecodedCtcToken>(subRes.tokens.size)
                var skippedChars = 0
                for (tok in subRes.tokens) {
                    if (skippedChars < matchedK) {
                        skippedChars += tok.text.length
                        continue
                    }
                    keptTokens.add(tok)
                }
                if (headKind == RecHeadKind.HEBREW) {
                    val sliceText = keptTokens.joinToString("") { it.text }
                    if (OcrBidiUtils.containsRtlText(sliceText)) {
                        combinedTokens.addAll(
                            OcrBidiUtils.assignVisualStepsToLogicalCtcTokens(keptTokens, sliceStartStep, sliceEndStep)
                        )
                    } else {
                        val stepSpan = subRes.totalTimesteps.coerceAtLeast(1).toFloat()
                        for (tok in keptTokens) {
                            val s = ((sl.curX + (tok.startStep / stepSpan) * sl.width) / totalW * unifiedSteps).roundToInt().coerceIn(0, unifiedSteps - 1)
                            val e = ((sl.curX + ((tok.endStep + 1f) / stepSpan) * sl.width) / totalW * unifiedSteps).roundToInt().coerceIn(s, unifiedSteps - 1)
                            combinedTokens.add(tok.copy(startStep = s, endStep = e))
                        }
                    }
                } else {
                    val stepSpan = subRes.totalTimesteps.coerceAtLeast(1).toFloat()
                    for (tok in keptTokens) {
                        val s = ((sl.curX + (tok.startStep / stepSpan) * sl.width) / totalW * unifiedSteps).roundToInt().coerceIn(0, unifiedSteps - 1)
                        val e = ((sl.curX + ((tok.endStep + 1f) / stepSpan) * sl.width) / totalW * unifiedSteps).roundToInt().coerceIn(s, unifiedSteps - 1)
                        combinedTokens.add(tok.copy(startStep = s, endStep = e))
                    }
                }
                confSum += subRes.averageConfidence
            }
            if (combinedText.isEmpty()) return null
            val normalizedTokens = normalizeCtcTokens(combinedTokens)
            val (finalStr, logicalTokens) = if (headKind == RecHeadKind.HEBREW) {
                normalizedTokens.joinToString("") { it.text } to normalizedTokens
            } else {
                OcrBidiUtils.reorderVisualCtcTokensToLogical(normalizedTokens)
            }
            val avgConf = confSum / decodedSlices.size.coerceAtLeast(1)
            return CtcDecodeResult(
                text = finalStr,
                tokens = logicalTokens,
                totalTimesteps = unifiedSteps,
                averageConfidence = avgConf,
                arbitrationScore = computeScriptArbitrationScore(finalStr, avgConf, headKind, pageLexicon),
                headKind = headKind
            )
        }

        val maxTargetW = if (supportsDynamicW) {
            (((effectiveH * aspect).roundToInt() + 7) / 8 * 8).coerceIn(48, 1920)
        } else {
            320
        }
        return runSingleCropRecognitionOnnx(cropBmp, env, slot, effectiveH, maxTargetW, headKind, pageLexicon, applyBidiReorder = true)
    }

    private fun runSingleCropRecognitionOnnx(
        cropBmp: Bitmap,
        env: OrtEnvironment,
        slot: RecHeadSlot,
        targetH: Int,
        tensorW: Int,
        headKind: RecHeadKind,
        pageLexicon: Set<String> = emptySet(),
        applyBidiReorder: Boolean = true
    ): CtcDecodeResult? {
        return ortRunLock.read {
            if (!isInitialized) return@read null
            val rec = slot.session ?: return@read null
            val scratch = borrowRecScratch()
            try {
                val aspect = cropBmp.width.toFloat() / cropBmp.height.coerceAtLeast(1)
                val contentW = (targetH * aspect).roundToInt().coerceIn(1, tensorW)

                val planeSize = tensorW * targetH
                val pixels = scratch.ensurePixels(planeSize)
                val tempScaledBmp = cropBmp.scale(contentW, targetH)
                var paddedBmp: Bitmap? = null
                try {
                    paddedBmp = if (contentW < tensorW) {
                        val padded = createBitmap(tensorW, targetH)
                        val canvas = Canvas(padded)
                        val edgeColor = sampleBorderMedianColor(tempScaledBmp)
                        canvas.drawColor(edgeColor)
                        canvas.drawBitmap(tempScaledBmp, 0f, 0f, null)
                        padded
                    } else {
                        tempScaledBmp
                    }
                    paddedBmp.getPixels(pixels, 0, tensorW, 0, 0, tensorW, targetH)
                } finally {
                    if (paddedBmp != null && paddedBmp !== tempScaledBmp && paddedBmp !== cropBmp && !paddedBmp.isRecycled) {
                        paddedBmp.recycle()
                    }
                    if (tempScaledBmp !== cropBmp && !tempScaledBmp.isRecycled) {
                        tempScaledBmp.recycle()
                    }
                }

                val floatCount = 3 * planeSize
                val nchwArray = scratch.ensureNchw(floatCount)
                val gOffset = planeSize
                val rOffset = planeSize * 2

                for (i in 0 until planeSize) {
                    val color = pixels[i]
                    val b = ((color and 0xFF) / 255.0f - 0.5f) / 0.5f
                    val g = (((color ushr 8) and 0xFF) / 255.0f - 0.5f) / 0.5f
                    val r = (((color ushr 16) and 0xFF) / 255.0f - 0.5f) / 0.5f
                    nchwArray[i] = b
                    nchwArray[gOffset + i] = g
                    nchwArray[rOffset + i] = r
                }

                val floatBuf = scratch.copyToDirectFloatBuffer(nchwArray, floatCount)
                val tensor = OnnxTensor.createTensor(
                    env,
                    floatBuf,
                    longArrayOf(1L, 3L, targetH.toLong(), tensorW.toLong())
                )

                var result: CtcDecodeResult? = null
                tensor.use {
                    val inputName = rec.inputNames.iterator().next()
                    rec.run(Collections.singletonMap(inputName, tensor)).use { recResult ->
                        val outputValue = recResult.get(0).value
                        if (outputValue is Array<*>) {
                            @Suppress("UNCHECKED_CAST")
                            val logits = outputValue[0] as? Array<FloatArray>
                            if (logits != null && logits.isNotEmpty()) {
                                val activeRatio = contentW.toFloat() / tensorW.coerceAtLeast(1)
                                val validTimesteps = (logits.size * activeRatio).roundToInt().coerceIn(1, logits.size)
                                result = decodeCtcLogitsWithTimesteps(logits, validTimesteps, headKind, pageLexicon, applyBidiReorder)
                            }
                        }
                    }
                }
                result
            } catch (_: Throwable) {
                null
            } finally {
                returnRecScratch(scratch)
            }
        }
    }

    private fun decodeCtcLogitsWithTimesteps(
        logits: Array<FloatArray>,
        validTimesteps: Int,
        headKind: RecHeadKind,
        pageLexicon: Set<String> = emptySet(),
        applyBidiReorder: Boolean = true
    ): CtcDecodeResult {
        val vocabSize = logits.firstOrNull()?.size ?: 0
        val activeVocabulary = resolveVocabularyForLogits(vocabSize, headKind)

        val tokens = ArrayList<DecodedCtcToken>()
        val sb = StringBuilder()
        var prevIndex = 0
        var activeTokenText: String? = null
        var activeStartStep = 0
        var activeMaxProb = 0f
        var confSum = 0f
        var tokenCount = 0

        for (t in 0 until validTimesteps) {
            val stepLogits = logits[t]
            var maxIdx = 0
            var maxVal = Float.NEGATIVE_INFINITY
            var minVal = Float.POSITIVE_INFINITY
            var sumRow = 0f

            for (i in stepLogits.indices) {
                val v = stepLogits[i]
                sumRow += v
                if (v < minVal) minVal = v
                if (v > maxVal) {
                    maxVal = v
                    maxIdx = i
                }
            }

            val isAlreadyProbability = minVal >= -1e-4f && maxVal <= 1.0005f && abs(sumRow - 1.0f) <= 0.05f
            val prob = if (isAlreadyProbability) {
                maxVal.coerceIn(0f, 1f)
            } else {
                var expSum = 0.0
                for (i in stepLogits.indices) {
                    val d = stepLogits[i] - maxVal
                    if (d >= -20f) {
                        expSum += exp(d.toDouble())
                    }
                }
                (1.0 / expSum.coerceAtLeast(1.0)).toFloat().coerceIn(0f, 1f)
            }

            if (maxIdx != 0) {
                val dictIdx = maxIdx - 1
                val isSpaceClass = (dictIdx == activeVocabulary.size) ||
                        (maxIdx == stepLogits.size - 1 && stepLogits.size > activeVocabulary.size + 1)
                val tokenStr = when {
                    isSpaceClass -> " "
                    dictIdx in activeVocabulary.indices -> activeVocabulary[dictIdx]
                    maxIdx == stepLogits.size - 1 -> " "
                    else -> ""
                }
                if (tokenStr.isNotEmpty()) {
                    if (maxIdx == prevIndex && activeTokenText != null) {
                        if (prob > activeMaxProb) activeMaxProb = prob
                    } else {
                        if (activeTokenText != null) {
                            tokens.add(DecodedCtcToken(activeTokenText, activeStartStep, t - 1, activeMaxProb))
                            sb.append(activeTokenText)
                            confSum += activeMaxProb
                            tokenCount++
                        }
                        activeTokenText = tokenStr
                        activeStartStep = t
                        activeMaxProb = prob
                    }
                }
            } else if (activeTokenText != null) {
                tokens.add(DecodedCtcToken(activeTokenText, activeStartStep, t - 1, activeMaxProb))
                sb.append(activeTokenText)
                confSum += activeMaxProb
                tokenCount++
                activeTokenText = null
            }

            prevIndex = maxIdx
        }

        if (activeTokenText != null) {
            tokens.add(DecodedCtcToken(activeTokenText, activeStartStep, validTimesteps - 1, activeMaxProb))
            sb.append(activeTokenText)
            confSum += activeMaxProb
            tokenCount++
        }

        val normalizedTokens = normalizeCtcTokens(tokens)
        val (finalText, logicalTokens) = if (applyBidiReorder) {
            if (headKind == RecHeadKind.HEBREW) {
                val mapped = OcrBidiUtils.assignVisualStepsToLogicalCtcTokens(
                    normalizedTokens,
                    0,
                    validTimesteps.coerceAtLeast(1)
                )
                mapped.joinToString("") { it.text } to mapped
            } else {
                OcrBidiUtils.reorderVisualCtcTokensToLogical(normalizedTokens)
            }
        } else {
            normalizedTokens.joinToString("") { it.text } to normalizedTokens
        }
        val avgConf = if (logicalTokens.isNotEmpty()) {
            var sum = 0f
            for (tok in logicalTokens) sum += tok.confidence
            sum / logicalTokens.size
        } else if (tokenCount > 0) {
            confSum / tokenCount
        } else {
            0f
        }
        return CtcDecodeResult(
            text = finalText,
            tokens = logicalTokens,
            totalTimesteps = validTimesteps.coerceAtLeast(1),
            averageConfidence = avgConf,
            arbitrationScore = computeScriptArbitrationScore(finalText, avgConf, headKind, pageLexicon),
            headKind = headKind
        )
    }

    /**
     * Trims leading/trailing whitespace tokens and applies intra-word homoglyph normalization
     * synchronously onto the token list so [CtcDecodeResult.tokens] stays character-for-character
     * aligned with [CtcDecodeResult.text] when CTC-timestep fallback emits character quads.
     */
    internal fun normalizeCtcTokens(rawTokens: List<DecodedCtcToken>): List<DecodedCtcToken> {
        if (rawTokens.isEmpty()) return emptyList()
        var first = 0
        var last = rawTokens.lastIndex
        while (first <= last && rawTokens[first].text.isBlank()) first++
        while (last >= first && rawTokens[last].text.isBlank()) last--
        if (first > last) return emptyList()

        val result = ArrayList<DecodedCtcToken>(last - first + 1)
        var i = first
        while (i <= last) {
            val tok = rawTokens[i]
            if (tok.text.isBlank()) {
                result.add(tok)
                i++
                continue
            }
            val wordStart = i
            val wordSb = StringBuilder()
            while (i <= last && rawTokens[i].text.isNotBlank()) {
                wordSb.append(rawTokens[i].text)
                i++
            }
            val rawWord = wordSb.toString()
            val normalizedWord = normalizeIntraWordHomoglyphs(rawWord)
            if (normalizedWord == rawWord || normalizedWord.length != rawWord.length) {
                for (k in wordStart until i) result.add(rawTokens[k])
            } else {
                var offset = 0
                for (k in wordStart until i) {
                    val t = rawTokens[k]
                    val len = t.text.length
                    val slice = normalizedWord.substring(offset, offset + len)
                    result.add(if (slice == t.text) t else t.copy(text = slice))
                    offset += len
                }
            }
        }
        return result
    }


    fun release() {
        synchronized(initLock) {
            ortRunLock.write {
                isInitialized = false
                try {
                    detSession?.close()
                } catch (_: Throwable) {
                }
                try {
                    oriSession?.close()
                } catch (_: Throwable) {
                }
                for (slot in recHeadSlots.values) {
                    try {
                        slot.session?.close()
                    } catch (_: Throwable) {
                    }
                    slot.session = null
                    slot.specProbed = false
                    slot.attemptedLoad = false
                    slot.lastUsedSeq = 0L
                }
                detSession = null
                detIsPpOcrV6 = false
                detAttemptedLoad = false
                oriSession = null
                oriAttemptedLoad = false
            }
        }
        clearRecScratchPool()
    }
}
