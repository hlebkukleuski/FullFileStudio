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

package me.hlebkukleuski.fullfilestudio.core.media

import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioTrack
import android.media.MediaCodec
import android.media.MediaCodecList
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaPlayer
import android.media.PlaybackParams
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.view.Surface
import java.io.ByteArrayOutputStream
import java.io.FileDescriptor
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import me.hlebkukleuski.fullfilestudio.core.security.ZeroCacheReadableSource

/**
 * Optional bridge allowing `:core:engine-media` in `:app` to delegate untrusted container
 * probing, DRM scanning, AVI chunk indexing, and subtitle parsing to `:render` (`isolatedProcess`).
 *
 * For binary-returning methods (`parseAviIndex`, `extractEmbeddedSubtitles`, `parseExternalSubtitles`),
 * a non-null empty [ByteArray] means `:render` cleanly processed the input and found nothing
 * (or determined the container does not match), so `:app` must NOT fall back to local parsing;
 * `null` strictly indicates the isolated bridge was unavailable or IPC failed.
 */
interface IsolatedMediaBridge {
    fun probeMediaFormat(fd: FileDescriptor, extensionHint: String): String?
    fun parseAviIndex(fd: FileDescriptor): ByteArray?
    fun extractEmbeddedSubtitles(fd: FileDescriptor, extensionHint: String): ByteArray?
    fun parseExternalSubtitles(fd: FileDescriptor, nameHint: String): ByteArray?
}

object IsolatedMediaBridgeRegistry {
    @Volatile
    var bridge: IsolatedMediaBridge? = null
}

class SoftwareAudioTrack(
    val id: Int,
    val label: String?,
    val language: String?,
    val channelCount: Int = 0,
    val containerAudioOrdinal: Int = -1
)

internal class HybridMediaPlayer : MediaPlayer() {
    @Volatile var isSoftwareAviMode = false
        private set
    @Volatile var isExtractorFallbackMode = false
        private set
    @Volatile var isNativeFallbackAviMode = false
        private set
    @Volatile var pauseRequestedDuringSwitch = false
        private set

    private var aviDemuxer: AviDemuxer? = null
    private var dataSource: ZeroCacheReadableSource? = null
    private var exVideoTrack = -1
    private var exVideoFormat: MediaFormat? = null
    private val exAudioFormats = HashMap<Int, MediaFormat>()
    private var exDurationMs = 0
    private val swAudioTracks = ArrayList<SoftwareAudioTrack>()
    @Volatile private var selectedAudioId = -1
    @Volatile private var swVideoWidth = 0
    @Volatile private var swVideoHeight = 0
    @Volatile var previewFallbackBitmap: Bitmap? = null
    @Volatile private var attachedSurface: Surface? = null
    @Volatile private var activeVideoCodec: MediaCodec? = null
    @Volatile private var swPlaying = false
    @Volatile private var swCurrentPositionMs = 0
    @Volatile var swSpeed = 1f
        private set
    @Volatile private var swVolume = 1f
    private val trackLock = Any()
    private var activeAudioTrack: AudioTrack? = null
    private var activeMixerAttrs: Pair<AudioAttributes, AudioDeviceInfo>? = null
    @Volatile private var clock: SwClock? = null
    @Volatile private var swCompletionListener: OnCompletionListener? = null
    @Volatile private var swVideoSizeListener: OnVideoSizeChangedListener? = null
    @Volatile var onSpeedAdjusted: ((Float) -> Unit)? = null
    @Volatile private var audioJob: Job? = null
    @Volatile private var videoJob: Job? = null
    @Volatile private var watchJob: Job? = null
    @Volatile private var previewJob: Job? = null
    @Volatile private var subtitleJob: Job? = null
    @Volatile private var generation = 0
    private val lock = Any()

    private val _embeddedSubtitles = MutableStateFlow<List<EmbeddedSubtitle>>(emptyList())
    val embeddedSubtitles: StateFlow<List<EmbeddedSubtitle>> = _embeddedSubtitles.asStateFlow()

    @Volatile var audioQualitySpec: AudioQualitySpec = AudioQualitySpec()
        private set
    @Volatile var audioManagerRef: AudioManager? = null
    private val _activeAudioOutputConfig = MutableStateFlow(0 to 0)
    val activeAudioOutputConfig: StateFlow<Pair<Int, Int>> = _activeAudioOutputConfig.asStateFlow()

    private val playbackScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val mainHandler = Handler(Looper.getMainLooper())
    private val drawPaint = Paint(Paint.FILTER_BITMAP_FLAG or Paint.ANTI_ALIAS_FLAG)

    fun updateAudioQualitySpec(spec: AudioQualitySpec, audioManager: AudioManager?) {
        synchronized(lock) {
            if (audioManager != null) audioManagerRef = audioManager
            if (spec == audioQualitySpec) return
            audioQualitySpec = spec
            if (isSoftwareAviMode && swPlaying) {
                restartAudioOnly()
            }
        }
    }

    fun detachAndResetNativePlayer() {
        try { super.setSurface(null) } catch (_: Throwable) {}
        try { if (super.isPlaying()) super.stop() } catch (_: Throwable) {}
        try { super.reset() } catch (_: Throwable) {}
    }

    fun restoreNativeHardwareMode(
        fd: FileDescriptor,
        fileSize: Long,
        positionMs: Int,
        speed: Float,
        resumePlay: Boolean,
        preferredAudioOrdinal: Int = -1
    ): Boolean {
        val jobsToWait = synchronized(lock) {
            stopSoftware()
            val list = listOfNotNull(audioJob, videoJob, previewJob, watchJob)
            previewJob?.cancel()
            isSoftwareAviMode = false
            isExtractorFallbackMode = false
            isNativeFallbackAviMode = false
            swVideoRotationDegrees = 0
            exVideoTrack = -1
            exVideoFormat = null
            exAudioFormats.clear()
            swAudioTracks.clear()
            list
        }
        if (jobsToWait.any { it.isActive }) {
            try {
                kotlinx.coroutines.runBlocking {
                    kotlinx.coroutines.withTimeoutOrNull(400L) {
                        jobsToWait.forEach { it.join() }
                    }
                }
            } catch (_: Throwable) {}
        }
        return try {
            try { super.reset() } catch (_: Throwable) {}
            swCompletionListener?.let { try { super.setOnCompletionListener(it) } catch (_: Throwable) {} }
            swVideoSizeListener?.let { try { super.setOnVideoSizeChangedListener(it) } catch (_: Throwable) {} }
            try {
                val attrs = AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(if (swVideoWidth > 0) AudioAttributes.CONTENT_TYPE_MOVIE else AudioAttributes.CONTENT_TYPE_MUSIC)
                    .build()
                super.setAudioAttributes(attrs)
            } catch (_: Throwable) {}
            if (fileSize > 0L) {
                super.setDataSource(fd, 0L, fileSize)
            } else {
                super.setDataSource(fd)
            }
            super.prepare()
            attachedSurface?.takeIf { it.isValid }?.let { super.setSurface(it) }
            if (preferredAudioOrdinal >= 0) {
                try {
                    val audioIndices = super.getTrackInfo()
                        ?.mapIndexedNotNull { idx, ti -> if (ti.trackType == TrackInfo.MEDIA_TRACK_TYPE_AUDIO) idx else null }
                        .orEmpty()
                    audioIndices.getOrNull(preferredAudioOrdinal)?.let { super.selectTrack(it) }
                } catch (_: Throwable) {}
            }
            if (positionMs > 0) {
                super.seekTo(positionMs.toLong(), SEEK_CLOSEST)
            } else if (!resumePlay && attachedSurface?.isValid == true) {
                try { super.seekTo(1L, SEEK_CLOSEST) } catch (_: Throwable) {}
            }
            if (resumePlay) {
                super.start()
                if (speed != 1f) {
                    try { super.setPlaybackParams(PlaybackParams().setSpeed(speed)) } catch (_: Throwable) {}
                }
            }
            true
        } catch (_: Throwable) {
            false
        }
    }

    fun setSoftwareInitialState(positionMs: Int, speed: Float) {
        synchronized(lock) {
            swCurrentPositionMs = positionMs.coerceIn(0, swDurationMs())
            swSpeed = speed.coerceIn(0.25f, 4f)
        }
    }

    fun softwareAudioTracks(): List<SoftwareAudioTrack> = synchronized(lock) { swAudioTracks.toList() }

    fun selectedSoftwareAudio(): Int = selectedAudioId

    fun selectSoftwareAudio(id: Int) {
        synchronized(lock) {
            if (swAudioTracks.none { it.id == id } || id == selectedAudioId) return
            selectedAudioId = id
            if (swPlaying) restartAudioOnly()
        }
    }

    fun loadEmbeddedSubtitles(fd: FileDescriptor, readableSource: ZeroCacheReadableSource, extensionHint: String) {
        if (subtitleJob?.isActive == true || _embeddedSubtitles.value.isNotEmpty()) return
        subtitleJob = playbackScope.launch {
            val list = try {
                val bridge = IsolatedMediaBridgeRegistry.bridge
                val encoded = bridge?.extractEmbeddedSubtitles(fd, extensionHint)
                if (encoded != null) {
                    if (encoded.isEmpty()) emptyList() else SubtitleTrackCodec.decode(encoded)
                } else {
                    extractEmbeddedSubtitlesLocally(readableSource, isCancelled = { !isActive })
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (_: Throwable) {
                emptyList()
            }
            if (list.isNotEmpty()) _embeddedSubtitles.value = list
        }
    }

    internal fun extractEmbeddedSubtitlesLocally(src: ZeroCacheReadableSource, isCancelled: () -> Boolean = { false }): List<EmbeddedSubtitle> =
        IsolatedMediaWorker.extractEmbeddedSubtitlesFromSource(src, isCancelled)

    override fun setOnVideoSizeChangedListener(listener: OnVideoSizeChangedListener?) {
        swVideoSizeListener = listener
        try { super.setOnVideoSizeChangedListener(listener) } catch (_: Throwable) {}
    }

    override fun setPlaybackParams(params: PlaybackParams) {
        if (isSoftwareAviMode) {
            val sp = try { params.speed } catch (_: Throwable) { 1f }
            synchronized(lock) {
                val target = sp.coerceIn(0.25f, 4f)
                if (target == swSpeed) return
                var applied = target
                synchronized(trackLock) {
                    activeAudioTrack?.let { t ->
                        try {
                            t.playbackParams = PlaybackParams().setSpeed(target)
                        } catch (_: Throwable) {
                            applied = try { t.playbackParams.speed.takeIf { it > 0f } ?: swSpeed } catch (_: Throwable) { swSpeed }
                        }
                    }
                }
                swSpeed = applied
                clock?.updateSpeed(applied)
                if (applied != target) {
                    val cb = onSpeedAdjusted
                    if (cb != null) mainHandler.post { cb(applied) }
                }
            }
        } else {
            super.setPlaybackParams(params)
        }
    }

    override fun getPlaybackParams(): PlaybackParams =
        if (isSoftwareAviMode) PlaybackParams().setSpeed(swSpeed) else super.getPlaybackParams()

    override fun setVolume(leftVolume: Float, rightVolume: Float) {
        swVolume = maxOf(leftVolume, rightVolume).coerceIn(0f, 1f)
        synchronized(trackLock) {
            activeAudioTrack?.let { t -> try { t.setVolume(swVolume) } catch (_: Throwable) {} }
        }
        if (!isSoftwareAviMode) try { super.setVolume(leftVolume, rightVolume) } catch (_: Throwable) {}
    }

    private fun hasDecoder(format: MediaFormat): Boolean {
        val mime = format.getString(MediaFormat.KEY_MIME) ?: return false
        return try {
            val list = MediaCodecList(MediaCodecList.REGULAR_CODECS)
            val byFormat = try { list.findDecoderForFormat(format) } catch (_: Throwable) { null }
            byFormat != null || list.codecInfos.any { info -> !info.isEncoder && info.supportedTypes.any { it.equals(mime, ignoreCase = true) } }
        } catch (_: Throwable) {
            false
        }
    }

    private fun createDecoder(format: MediaFormat, softwareOnly: Boolean = false): MediaCodec {
        val mime = format.getString(MediaFormat.KEY_MIME)!!
        val list = MediaCodecList(MediaCodecList.REGULAR_CODECS)
        val name = if (softwareOnly) {
            list.codecInfos.firstOrNull { info ->
                !info.isEncoder && info.isSoftwareOnly && info.supportedTypes.any { it.equals(mime, ignoreCase = true) }
            }?.name ?: throw IllegalStateException("no software decoder")
        } else {
            try { list.findDecoderForFormat(format) } catch (_: Throwable) { null }
        }
        return if (name != null) MediaCodec.createByCodecName(name) else MediaCodec.createDecoderByType(mime)
    }

    private fun aviAudioFormat(st: AviDemuxer.AudioStream): MediaFormat? {
        val mime = st.mimeType ?: return null
        if (st.isRawPcm || st.isAdpcm) return null
        val f = MediaFormat.createAudioFormat(mime, st.sampleRate.coerceAtLeast(8000), st.channels.coerceIn(1, 8))
        val maxChunk = st.chunks.maxSize()
        f.setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, (maxChunk + 4096).coerceAtLeast(16 * 1024))
        val extra = st.extra
        when {
            mime == MediaFormat.MIMETYPE_AUDIO_AAC && (st.formatTag == 0x1600 || st.formatTag == 0x1601) -> f.setInteger(MediaFormat.KEY_IS_ADTS, 1)
            mime == MediaFormat.MIMETYPE_AUDIO_AAC -> {
                val asc = if (extra != null && extra.size >= 2 && st.formatTag != 0xFFFE) extra else {
                    val rates = intArrayOf(96000, 88200, 64000, 48000, 44100, 32000, 24000, 22050, 16000, 12000, 11025, 8000, 7350)
                    val fi = rates.indexOfFirst { it == st.sampleRate }.let { if (it < 0) 4 else it }
                    val ch = st.channels.coerceIn(1, 7)
                    byteArrayOf(((2 shl 3) or (fi shr 1)).toByte(), (((fi and 1) shl 7) or (ch shl 3)).toByte())
                }
                f.setByteBuffer("csd-0", ByteBuffer.wrap(asc))
            }
            mime == MediaFormat.MIMETYPE_AUDIO_MPEG -> {}
            extra != null && extra.isNotEmpty() -> f.setByteBuffer("csd-0", ByteBuffer.wrap(extra))
        }
        return f
    }

    private fun aviAudioPlayable(st: AviDemuxer.AudioStream): Boolean {
        if (st.sampleRate <= 0 || st.chunks.isEmpty) return false
        if (st.isRawPcm) return st.formatTag == 3 && st.bitsPerSample in setOf(32, 64) || st.formatTag == 1 && st.bitsPerSample in setOf(8, 16, 24, 32)
        if (st.isAdpcm) return st.blockAlign > 0 && st.channels in 1..2
        val f = aviAudioFormat(st) ?: return false
        return hasDecoder(f)
    }

    fun activateInternalAviMode(demuxer: AviDemuxer, isNativeFallback: Boolean = false): Boolean {
        val vf = demuxer.videoFormat()
        val hasHardwareVideo = vf != null && demuxer.videoChunks.isNotEmpty && hasDecoder(vf)
        val hasSoftwareVideo = !hasHardwareVideo && demuxer.videoChunks.isNotEmpty && demuxer.decodeVideoFrameAt(0)?.also {
            if (previewFallbackBitmap == null) previewFallbackBitmap = it else it.recycle()
        } != null
        val tracks = ArrayList<SoftwareAudioTrack>()
        demuxer.audioStreams.forEachIndexed { i, st ->
            if (aviAudioPlayable(st)) tracks.add(SoftwareAudioTrack(i, st.name, null, st.channels, containerAudioOrdinal = i))
        }
        if (!hasHardwareVideo && !hasSoftwareVideo && tracks.isEmpty()) return false
        synchronized(lock) {
            aviDemuxer = demuxer
            swAudioTracks.clear()
            swAudioTracks.addAll(tracks)
            selectedAudioId = tracks.firstOrNull()?.id ?: -1
            swVideoWidth = if (hasHardwareVideo || hasSoftwareVideo) demuxer.width else 0
            swVideoHeight = if (hasHardwareVideo || hasSoftwareVideo) demuxer.height else 0
            swVideoRotationDegrees = 0
            isSoftwareAviMode = true
            isExtractorFallbackMode = false
            isNativeFallbackAviMode = isNativeFallback
        }
        if (demuxer.textStreams.isNotEmpty()) {
            playbackScope.launch {
                val subs = try { demuxer.loadSubtitles() } catch (_: Throwable) { emptyList() }
                if (subs.isNotEmpty()) _embeddedSubtitles.value = subs
            }
        }
        return true
    }

    val softwareHasVideo: Boolean get() = swVideoWidth > 0

    fun activateMediaExtractorCodecFallback(source: ZeroCacheReadableSource, isNativePromotion: Boolean = false): Pair<Boolean, Int>? {
        val extractor = MediaExtractor()
        return try {
            extractor.setDataSource(FdMediaDataSource(source))
            if (extractor.trackCount <= 0) return null
            var maxDurUs = 0L
            var videoIdx = -1
            var videoFmt: MediaFormat? = null
            val audio = ArrayList<SoftwareAudioTrack>()
            val audioFormats = HashMap<Int, MediaFormat>()
            var defaultAudio = -1
            var audioStreamOrdinal = 0
            for (i in 0 until extractor.trackCount) {
                val fmt = extractor.getTrackFormat(i)
                val mime = fmt.getString(MediaFormat.KEY_MIME) ?: ""
                if (fmt.containsKey(MediaFormat.KEY_DURATION)) maxDurUs = maxOf(maxDurUs, fmt.getLong(MediaFormat.KEY_DURATION))
                if (mime.startsWith("video/") && videoIdx < 0 && hasDecoder(fmt)) {
                    videoIdx = i
                    videoFmt = fmt
                } else if (mime.startsWith("audio/")) {
                    val containerOrdinal = audioStreamOrdinal++
                    if (hasDecoder(fmt)) {
                        val lang = fmt.getString(MediaFormat.KEY_LANGUAGE)?.takeIf { it.isNotBlank() && it != "und" }
                        val ch = if (fmt.containsKey(MediaFormat.KEY_CHANNEL_COUNT)) fmt.getInteger(MediaFormat.KEY_CHANNEL_COUNT) else 0
                        audio.add(SoftwareAudioTrack(i, null, lang, ch, containerAudioOrdinal = containerOrdinal))
                        audioFormats[i] = fmt
                        if (defaultAudio < 0 && fmt.containsKey(MediaFormat.KEY_IS_DEFAULT) && fmt.getInteger(MediaFormat.KEY_IS_DEFAULT) == 1) defaultAudio = i
                    }
                }
            }
            if (videoIdx < 0 && audio.isEmpty()) return null
            synchronized(lock) {
                dataSource = source
                exVideoTrack = videoIdx
                exVideoFormat = videoFmt
                exAudioFormats.clear()
                exAudioFormats.putAll(audioFormats)
                swAudioTracks.clear()
                swAudioTracks.addAll(audio)
                selectedAudioId = if (defaultAudio >= 0) defaultAudio else audio.firstOrNull()?.id ?: -1
                exDurationMs = (maxDurUs / 1000L).coerceIn(1L, Int.MAX_VALUE.toLong()).toInt()
                if (videoFmt != null) {
                    var w = if (videoFmt.containsKey(MediaFormat.KEY_WIDTH)) videoFmt.getInteger(MediaFormat.KEY_WIDTH) else 0
                    var h = if (videoFmt.containsKey(MediaFormat.KEY_HEIGHT)) videoFmt.getInteger(MediaFormat.KEY_HEIGHT) else 0
                    val rot = if (videoFmt.containsKey(MediaFormat.KEY_ROTATION)) ((videoFmt.getInteger(MediaFormat.KEY_ROTATION) % 360) + 360) % 360 else 0
                    if (rot == 90 || rot == 270) { val t = w; w = h; h = t }
                    swVideoWidth = w
                    swVideoHeight = h
                    swVideoRotationDegrees = rot
                } else {
                    swVideoRotationDegrees = 0
                }
                isSoftwareAviMode = true
                isExtractorFallbackMode = !isNativePromotion
            }
            (videoIdx >= 0) to exDurationMs
        } catch (_: Throwable) {
            null
        } finally {
            try { extractor.release() } catch (_: Throwable) {}
        }
    }

    private fun drawBitmapCenteredOnSurface(surface: Surface, bmp: Bitmap) {
        if (!surface.isValid || bmp.isRecycled) return
        try {
            val canvas = surface.lockCanvas(null)
            try {
                canvas.drawColor(Color.BLACK)
                val cw = canvas.width.toFloat()
                val ch = canvas.height.toFloat()
                val aspect = bmp.width.toFloat() / bmp.height.toFloat().coerceAtLeast(1f)
                val targetAspect = cw / ch.coerceAtLeast(1f)
                val dstW = if (aspect > targetAspect) cw else ch * aspect
                val dstH = if (aspect > targetAspect) cw / aspect else ch
                val left = (cw - dstW) / 2f
                val top = (ch - dstH) / 2f
                canvas.drawBitmap(bmp, null, RectF(left, top, left + dstW, top + dstH), drawPaint)
            } finally {
                surface.unlockCanvasAndPost(canvas)
            }
        } catch (_: Throwable) {}
    }

    @Volatile
    internal var swVideoRotationDegrees: Int = 0
        private set

    private val liveSurfaces = ArrayList<Surface>()

    fun detachSurface(surface: Surface) {
        val fallback = synchronized(liveSurfaces) {
            liveSurfaces.removeAll { it === surface || !it.isValid }
            liveSurfaces.lastOrNull()
        }
        if (attachedSurface === surface) setSurface(fallback)
    }

    override fun getVideoWidth(): Int = if (isSoftwareAviMode) swVideoWidth else super.getVideoWidth()

    override fun getVideoHeight(): Int = if (isSoftwareAviMode) swVideoHeight else super.getVideoHeight()

    override fun setSurface(surface: Surface?) {
        val prev = attachedSurface
        if (surface === prev && (surface == null || surface.isValid)) return
        attachedSurface = surface
        if (surface != null) synchronized(liveSurfaces) {
            liveSurfaces.removeAll { it === surface || !it.isValid }
            liveSurfaces.add(surface)
        }
        if (!isSoftwareAviMode) {
            try {
                super.setSurface(surface)
            } catch (_: Throwable) {}
            return
        }
        synchronized(lock) {
            if (swPlaying) {
                val codec = activeVideoCodec
                if (surface != null && surface.isValid && codec != null) {
                    val swapped = try {
                        codec.setOutputSurface(surface)
                        true
                    } catch (_: Throwable) {
                        false
                    }
                    if (!swapped) restartVideo()
                } else {
                    restartVideo()
                }
            } else if (surface != null && surface.isValid) {
                schedulePreview()
            }
        }
    }

    override fun setOnCompletionListener(listener: OnCompletionListener?) {
        swCompletionListener = listener
        try { super.setOnCompletionListener(listener) } catch (_: Throwable) {}
    }

    override fun isPlaying(): Boolean =
        if (isSoftwareAviMode) swPlaying else try { super.isPlaying() } catch (_: Throwable) { false }

    private fun swDurationMs(): Int = (aviDemuxer?.totalDurationMs ?: exDurationMs).coerceAtLeast(1)

    private fun swHasVideo(): Boolean = swVideoWidth > 0

    private fun livePositionMs(): Int {
        val c = clock
        return if (swPlaying && c != null) (c.nowUs() / 1000L).coerceIn(0L, swDurationMs().toLong()).toInt() else swCurrentPositionMs
    }

    override fun getDuration(): Int =
        if (isSoftwareAviMode) swDurationMs() else try { super.getDuration() } catch (_: Throwable) { 1 }

    override fun getCurrentPosition(): Int =
        if (isSoftwareAviMode) livePositionMs() else try { super.getCurrentPosition() } catch (_: Throwable) { 0 }

    override fun seekTo(msec: Int) {
        if (!isSoftwareAviMode) {
            try { super.seekTo(msec.toLong(), SEEK_CLOSEST) } catch (_: Throwable) {}
            return
        }
        synchronized(lock) {
            swCurrentPositionMs = msec.coerceIn(0, swDurationMs())
            if (swPlaying) startSoftware() else schedulePreview()
        }
    }

    override fun start() {
        pauseRequestedDuringSwitch = false
        if (!isSoftwareAviMode) {
            super.start()
            return
        }
        synchronized(lock) {
            if (swPlaying) return
            if (swCurrentPositionMs >= swDurationMs() - 50) swCurrentPositionMs = 0
            startSoftware()
        }
    }

    override fun pause() {
        pauseRequestedDuringSwitch = true
        if (isSoftwareAviMode) stopSoftware() else super.pause()
    }

    override fun stop() {
        if (isSoftwareAviMode) stopSoftware() else super.stop()
    }

    override fun release() {
        stopSoftware()
        previewJob?.cancel()
        subtitleJob?.cancel()
        try { playbackScope.cancel() } catch (_: Throwable) {}
        swVideoSizeListener = null
        swCompletionListener = null
        onSpeedAdjusted = null
        attachedSurface = null
        synchronized(liveSurfaces) { liveSurfaces.clear() }
        aviDemuxer = null
        dataSource = null
        previewFallbackBitmap = null
        try { super.release() } catch (_: Throwable) {}
    }

    fun hasActiveIo(): Boolean =
        listOfNotNull(audioJob, videoJob, watchJob, previewJob, subtitleJob).any { it.isActive }

    suspend fun awaitShutdown(timeoutMs: Long = 400L) {
        val jobs = listOfNotNull(audioJob, videoJob, watchJob, previewJob, subtitleJob)
        val deadline = System.currentTimeMillis() + timeoutMs
        for (j in jobs) {
            if (!j.isActive) continue
            val rem = deadline - System.currentTimeMillis()
            if (rem <= 0L) break
            kotlinx.coroutines.withTimeoutOrNull(rem) { j.join() }
        }
    }

    private fun haltAudioOutput() {
        synchronized(trackLock) {
            activeAudioTrack?.let { t ->
                try {
                    t.pause()
                    t.flush()
                } catch (_: Throwable) {}
            }
        }
    }

    private fun stopSoftware() {
        synchronized(lock) {
            if (swPlaying) swCurrentPositionMs = livePositionMs()
            swPlaying = false
            generation++
            clock = null
            haltAudioOutput()
            audioJob?.cancel()
            videoJob?.cancel()
            watchJob?.cancel()
        }
    }

    private fun restartAudioOnly() {
        val c = clock ?: return
        val gen = ++generation
        val startUs = c.nowUs()
        val prevA = audioJob
        c.detachAudio(null)
        val audioOk = selectedAudioId >= 0 && swAudioTracks.any { it.id == selectedAudioId }
        c.setWaitingForAudio(audioOk)
        val newAudioJob = if (audioOk) playbackScope.launch {
            prevA?.join()
            if (generation != gen || clock !== c || !swPlaying) return@launch
            runAudio(c, startUs, gen)
        } else null
        audioJob = newAudioJob
        prevA?.cancel()
        haltAudioOutput()
        watchJob?.cancel()
        watchJob = launchWatchJob(c, gen)
    }

    private fun launchWatchJob(c: SwClock, gen: Int): Job = playbackScope.launch {
        while (true) {
            val (a, v) = synchronized(lock) {
                if (generation != gen) return@launch
                audioJob to videoJob
            }
            a?.join()
            v?.join()
            val done = synchronized(lock) {
                if (generation != gen) return@launch
                a === audioJob && v === videoJob
            }
            if (done) break
        }
        if (synchronized(lock) { audioJob == null && videoJob == null }) waitClockEnd(c)
        synchronized(lock) {
            if (generation != gen || !swPlaying) return@launch
            swPlaying = false
            swCurrentPositionMs = swDurationMs()
            clock = null
        }
        mainHandler.post {
            if (generation == gen) try { swCompletionListener?.onCompletion(this@HybridMediaPlayer) } catch (_: Throwable) {}
        }
    }

    private fun startSoftware() {
        val gen = ++generation
        val startUs = swCurrentPositionMs * 1000L
        val c = SwClock(startUs, swSpeed)
        haltAudioOutput()
        val prevA = audioJob
        val prevV = videoJob
        val prevP = previewJob
        prevA?.cancel()
        prevV?.cancel()
        prevP?.cancel()
        watchJob?.cancel()
        val audioOk = selectedAudioId >= 0 && swAudioTracks.any { it.id == selectedAudioId }
        if (audioOk) c.setWaitingForAudio(true)
        clock = c
        swPlaying = true
        audioJob = if (audioOk) playbackScope.launch {
            prevA?.join()
            if (generation != gen || clock !== c || !swPlaying) return@launch
            runAudio(c, startUs, gen)
        } else null
        videoJob = launchVideo(c, listOfNotNull(prevV, prevP))
        watchJob = launchWatchJob(c, gen)
    }

    private fun restartVideo() {
        val c = clock ?: return
        val gen = ++generation
        val prevV = videoJob
        val newVideoJob = launchVideo(c, listOfNotNull(prevV, previewJob))
        videoJob = newVideoJob
        prevV?.cancel()
        watchJob?.cancel()
        watchJob = launchWatchJob(c, gen)
    }

    private fun launchVideo(c: SwClock, waitFor: List<Job>): Job? {
        if (!swHasVideo()) return null
        val surface = attachedSurface?.takeIf { it.isValid }
        return playbackScope.launch {
            waitFor.forEach { it.join() }
            if (surface == null || !surface.isValid) {
                waitClockEnd(c)
                return@launch
            }
            try {
                runVideo(c, surface)
            } catch (ce: CancellationException) {
                throw ce
            } catch (_: Throwable) {
                waitClockEnd(c)
            }
        }
    }

    private suspend fun waitClockEnd(c: SwClock) {
        val endUs = swDurationMs() * 1000L
        while (currentCoroutineContext().isActive) {
            val left = endUs - c.nowUs()
            if (left <= 0L) break
            delay((left / 1000L / c.currentSpeed()).toLong().coerceIn(5L, 200L))
        }
    }

    private fun schedulePreview() {
        if (!swHasVideo()) return
        val surface = attachedSurface?.takeIf { it.isValid } ?: return
        val prev = previewJob
        prev?.cancel()
        val prevV = videoJob
        val posUs = swCurrentPositionMs * 1000L
        previewJob = playbackScope.launch {
            prev?.join()
            prevV?.join()
            try {
                renderPreview(surface, posUs)
            } catch (ce: CancellationException) {
                throw ce
            } catch (_: Throwable) {}
        }
    }

    private suspend fun renderPreview(surface: Surface, posUs: Long) {
        val demux = aviDemuxer
        if (demux != null) {
            val vf = demux.videoFormat()
            if (vf != null && hasDecoder(vf)) {
                val target = (posUs / demux.frameDurationUs).toInt().coerceIn(0, demux.videoChunks.lastIndex)
                val key = demux.keyFrameAtOrBefore(target)
                if (runVideoDecoder(vf, { AviVideoPacketSource(demux, key) }, surface, target * demux.frameDurationUs, null)) return
            }
            val idx = (posUs / demux.frameDurationUs).toInt().coerceIn(0, demux.videoChunks.lastIndex)
            val bmp = demux.decodeVideoFrameAt(idx) ?: previewFallbackBitmap
            if (bmp != null && !bmp.isRecycled) {
                drawBitmapCenteredOnSurface(surface, bmp)
                if (bmp !== previewFallbackBitmap) bmp.recycle()
            }
            return
        }
        val src = dataSource ?: return
        val fmt = exVideoFormat ?: return
        runVideoDecoder(fmt, { ExtractorPacketSource(src, exVideoTrack, posUs) }, surface, posUs, null)
    }

    private suspend fun runVideo(c: SwClock, surface: Surface) {
        val startUs = c.nowUs()
        val demux = aviDemuxer
        if (demux != null) {
            val vf = demux.videoFormat()
            if (vf != null && hasDecoder(vf)) {
                val target = (startUs / demux.frameDurationUs).toInt().coerceIn(0, demux.videoChunks.lastIndex)
                val key = demux.keyFrameAtOrBefore(target)
                if (runVideoDecoder(vf, { AviVideoPacketSource(demux, key) }, surface, startUs, c)) return
            }
            runAviCpuVideo(demux, c, surface)
            return
        }
        val src = dataSource ?: return
        val fmt = exVideoFormat ?: return
        if (!runVideoDecoder(fmt, { ExtractorPacketSource(src, exVideoTrack, startUs) }, surface, startUs, c)) waitClockEnd(c)
    }

    private suspend fun runAviCpuVideo(demux: AviDemuxer, c: SwClock, surface: Surface) {
        var lastIdx = -1
        val frameUs = demux.frameDurationUs
        while (currentCoroutineContext().isActive) {
            val now = c.nowUs()
            val idx = (now / frameUs).toInt()
            if (idx > demux.videoChunks.lastIndex) break
            if (idx != lastIdx && surface.isValid) {
                val bmp = demux.decodeVideoFrameAt(idx)
                if (bmp != null) {
                    drawBitmapCenteredOnSurface(surface, bmp)
                    bmp.recycle()
                }
                lastIdx = idx
            }
            val nextUs = (idx + 1L) * frameUs
            delay(((nextUs - c.nowUs()) / 1000L / c.currentSpeed()).toLong().coerceIn(1L, 50L))
        }
        waitClockEnd(c)
    }

    private class DecoderStalled : Exception()

    private suspend fun runVideoDecoder(format: MediaFormat, sourceFactory: () -> SwPacketSource, surface: Surface, startUs: Long, c: SwClock?): Boolean {
        for (softwareOnly in booleanArrayOf(false, true)) {
            val src = try { sourceFactory() } catch (ce: CancellationException) { throw ce } catch (_: Throwable) { return false }
            try {
                return decodeVideo(format, src, surface, startUs, c, softwareOnly) ?: continue
            } catch (_: DecoderStalled) {
                continue
            } catch (_: MediaCodec.CodecException) {
                if (softwareOnly) return false
                continue
            } catch (_: IllegalStateException) {
                if (softwareOnly) return false
                continue
            } finally {
                src.close()
            }
        }
        return false
    }

    private suspend fun decodeVideo(format: MediaFormat, src: SwPacketSource, surface: Surface, startUs: Long, c: SwClock?, softwareOnly: Boolean): Boolean? {
        val codec = try {
            createDecoder(format, softwareOnly).also {
                try {
                    it.configure(format, surface, null, 0)
                    it.start()
                } catch (t: Throwable) {
                    try { it.release() } catch (_: Throwable) {}
                    throw t
                }
            }
        } catch (ce: CancellationException) {
            throw ce
        } catch (_: Throwable) {
            return null
        }
        activeVideoCodec = codec
        try {
            val info = MediaCodec.BufferInfo()
            val pkt = SwPacket()
            var inEos = false
            var rendered = false
            var outputs = 0
            var lastProgressNs = System.nanoTime()

            fun pumpInput() {
                if (inEos) return
                val ii = codec.dequeueInputBuffer(2_000L)
                if (ii >= 0) {
                    lastProgressNs = System.nanoTime()
                    val b = codec.getInputBuffer(ii)
                    b?.clear()
                    if (b != null && src.next(b, pkt)) {
                        codec.queueInputBuffer(ii, 0, pkt.size, pkt.ptsUs, 0)
                    } else {
                        codec.queueInputBuffer(ii, 0, 0, 0L, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                        inEos = true
                    }
                }
            }

            while (currentCoroutineContext().isActive) {
                pumpInput()
                val oi = codec.dequeueOutputBuffer(info, 4_000L)
                if (oi == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    val outFmt = try { codec.outputFormat } catch (_: Throwable) { null }
                    if (outFmt != null) {
                        var ow = if (outFmt.containsKey(MediaFormat.KEY_WIDTH)) outFmt.getInteger(MediaFormat.KEY_WIDTH) else swVideoWidth
                        var oh = if (outFmt.containsKey(MediaFormat.KEY_HEIGHT)) outFmt.getInteger(MediaFormat.KEY_HEIGHT) else swVideoHeight
                        if (outFmt.containsKey("crop-left") && outFmt.containsKey("crop-right") &&
                            outFmt.containsKey("crop-top") && outFmt.containsKey("crop-bottom")
                        ) {
                            ow = outFmt.getInteger("crop-right") - outFmt.getInteger("crop-left") + 1
                            oh = outFmt.getInteger("crop-bottom") - outFmt.getInteger("crop-top") + 1
                        }
                        val rot = when {
                            outFmt.containsKey(MediaFormat.KEY_ROTATION) -> ((outFmt.getInteger(MediaFormat.KEY_ROTATION) % 360) + 360) % 360
                            format.containsKey(MediaFormat.KEY_ROTATION) -> ((format.getInteger(MediaFormat.KEY_ROTATION) % 360) + 360) % 360
                            else -> swVideoRotationDegrees
                        }
                        if (rot == 90 || rot == 270) {
                            val t = ow; ow = oh; oh = t
                        }
                        if (ow > 0 && oh > 0 && (ow != swVideoWidth || oh != swVideoHeight)) {
                            swVideoWidth = ow
                            swVideoHeight = oh
                            mainHandler.post { swVideoSizeListener?.onVideoSizeChanged(this@HybridMediaPlayer, ow, oh) }
                        }
                    }
                    continue
                }
                if (oi < 0) {
                    if (outputs == 0 && !softwareOnly && System.nanoTime() - lastProgressNs > 1_500_000_000L) throw DecoderStalled()
                    continue
                }
                lastProgressNs = System.nanoTime()
                val eos = (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0
                if (eos && info.size <= 0) {
                    codec.releaseOutputBuffer(oi, false)
                    break
                }
                val p = src.outputPts(outputs, info.presentationTimeUs)
                outputs++
                if (p < startUs - 1_000L && !eos) {
                    codec.releaseOutputBuffer(oi, false)
                    continue
                }
                if (c == null) {
                    codec.releaseOutputBuffer(oi, attachedSurface?.isValid == true)
                    break
                }
                while (currentCoroutineContext().isActive) {
                    val aheadUs = p - c.nowUs()
                    if (aheadUs <= 32_000L) break
                    pumpInput()
                    delay(((aheadUs - 20_000L) / 1000L / c.currentSpeed()).toLong().coerceIn(1L, 12L))
                }
                if (!currentCoroutineContext().isActive) {
                    codec.releaseOutputBuffer(oi, false)
                    break
                }
                val liveSurface = attachedSurface
                val deltaUs = p - c.nowUs()
                if (liveSurface == null || !liveSurface.isValid || (rendered && deltaUs < -80_000L)) {
                    codec.releaseOutputBuffer(oi, false)
                } else {
                    val renderTsNs = System.nanoTime() + ((deltaUs.coerceAtLeast(0L) * 1000.0) / c.currentSpeed()).toLong()
                    codec.releaseOutputBuffer(oi, renderTsNs)
                    rendered = true
                }
                if (eos) break
            }
            if (c != null && currentCoroutineContext().isActive) waitClockEnd(c)
            return true
        } finally {
            if (activeVideoCodec === codec) activeVideoCodec = null
            try { codec.stop() } catch (_: Throwable) {}
            try { codec.release() } catch (_: Throwable) {}
        }
    }

    private inner class PcmSink(private val c: SwClock) {
        private var track: AudioTrack? = null
        private var rate = 0
        private var channels = 0
        private var encoding = 0
        private var requestedEncoding = 0
        private var frameBytes = 1
        private var written = 0L
        private val resampler = StreamingPcmResampler()

        private fun bytesPer(enc: Int) = when (enc) {
            AudioFormat.ENCODING_PCM_8BIT -> 1
            AudioFormat.ENCODING_PCM_FLOAT, AudioFormat.ENCODING_PCM_32BIT -> 4
            AudioFormat.ENCODING_PCM_24BIT_PACKED -> 3
            else -> 2
        }

        private fun mask(n: Int) = when (n) {
            1 -> AudioFormat.CHANNEL_OUT_MONO
            2 -> AudioFormat.CHANNEL_OUT_STEREO
            3 -> AudioFormat.CHANNEL_OUT_STEREO or AudioFormat.CHANNEL_OUT_FRONT_CENTER
            4 -> AudioFormat.CHANNEL_OUT_QUAD
            5 -> AudioFormat.CHANNEL_OUT_QUAD or AudioFormat.CHANNEL_OUT_FRONT_CENTER
            6 -> AudioFormat.CHANNEL_OUT_5POINT1
            7 -> AudioFormat.CHANNEL_OUT_5POINT1 or AudioFormat.CHANNEL_OUT_BACK_CENTER
            else -> AudioFormat.CHANNEL_OUT_7POINT1_SURROUND
        }

        fun configure(r: Int, ch: Int, enc: Int, baseUs: Long): Boolean {
            if (track != null && r == rate && ch == channels && enc == requestedEncoding) return true
            finish()
            return try {
                val m = mask(ch)
                var chosenEnc = enc
                var minBuf = AudioTrack.getMinBufferSize(r, m, chosenEnc)
                if (minBuf <= 0 && chosenEnc != AudioFormat.ENCODING_PCM_16BIT) {
                    chosenEnc = AudioFormat.ENCODING_PCM_16BIT
                    minBuf = AudioTrack.getMinBufferSize(r, m, chosenEnc)
                }
                if (minBuf <= 0) return false
                val attrs = AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(if (swHasVideo()) AudioAttributes.CONTENT_TYPE_MOVIE else AudioAttributes.CONTENT_TYPE_MUSIC)
                    .build()
                val fmt = AudioFormat.Builder()
                    .setSampleRate(r)
                    .setChannelMask(m)
                    .setEncoding(chosenEnc)
                    .build()
                val t = AudioTrack.Builder()
                    .setAudioAttributes(attrs)
                    .setAudioFormat(fmt)
                    .setBufferSizeInBytes(maxOf(minBuf * 2, 16 * 1024))
                    .setTransferMode(AudioTrack.MODE_STREAM)
                    .build()
                val spd: Float
                synchronized(trackLock) {
                    activeAudioTrack = t
                    try { t.setVolume(swVolume) } catch (_: Throwable) {}
                    spd = c.currentSpeed()
                    if (spd != 1f) {
                        try {
                            t.playbackParams = PlaybackParams().setSpeed(spd)
                        } catch (_: Throwable) {
                            val actual = try { t.playbackParams.speed.takeIf { it > 0f } ?: 1f } catch (_: Throwable) { 1f }
                            swSpeed = actual
                            c.updateSpeed(actual)
                            val cb = onSpeedAdjusted
                            if (cb != null) mainHandler.post { cb(actual) }
                        }
                    }
                }
                rate = r
                channels = ch
                encoding = chosenEnc
                requestedEncoding = enc
                frameBytes = ch * bytesPer(chosenEnc)
                written = 0L
                resampler.reset()
                track = t
                _activeAudioOutputConfig.value = t.sampleRate to t.audioFormat
                t.play()
                applyPreferredMixerAttributesIfSupported(attrs, t, r, chosenEnc)
                c.attachAudio(t, r, baseUs)
                true
            } catch (_: Throwable) {
                false
            }
        }

        private fun applyPreferredMixerAttributesIfSupported(
            attrs: AudioAttributes,
            audioTrack: AudioTrack,
            targetRate: Int,
            targetEnc: Int
        ) {
            if (Build.VERSION.SDK_INT < 34) return
            val am = audioManagerRef ?: return
            try {
                val dev = audioTrack.routedDevice ?: return
                val supported = am.getSupportedMixerAttributes(dev)
                val match = supported.firstOrNull { ma ->
                    ma.format.sampleRate == targetRate && ma.format.encoding == targetEnc
                } ?: supported.firstOrNull { ma ->
                    ma.format.sampleRate == targetRate
                }
                if (match != null && am.setPreferredMixerAttributes(attrs, dev, match)) {
                    synchronized(trackLock) { activeMixerAttrs = attrs to dev }
                }
            } catch (_: Throwable) {}
        }

        fun writeDecoded(buf: ByteBuffer, inRate: Int, ch: Int, inEnc: Int, baseUs: Long): Boolean {
            val spec = audioQualitySpec
            val (targetRate, targetEnc) = AudioPcmQualityProcessor.resolveOutputFormat(inRate, inEnc, spec)
            if (!configure(targetRate, ch, targetEnc, baseUs)) return false
            if (inRate == rate && inEnc == encoding) {
                return write(buf)
            }
            val converted = resampler.process(buf, inRate, ch, inEnc, rate, encoding)
            if (!converted.hasRemaining()) return true
            return write(converted)
        }

        fun write(buf: ByteBuffer): Boolean {
            val t = track ?: return false
            val len = buf.remaining()
            while (buf.hasRemaining()) {
                val w = try { t.write(buf, buf.remaining(), AudioTrack.WRITE_BLOCKING) } catch (_: Throwable) { -1 }
                if (w <= 0) return false
            }
            written += len / frameBytes
            return true
        }

        suspend fun drain() {
            val t = track ?: return
            val head0 = try { t.playbackHeadPosition.toLong() and 0xFFFFFFFFL } catch (_: Throwable) { return }
            val remainingUs = (written - head0).coerceAtLeast(0L) * 1_000_000L / rate.coerceAtLeast(1)
            val deadline = System.nanoTime() + (remainingUs * 1000L / c.currentSpeed()).toLong() + 1_500_000_000L
            while (currentCoroutineContext().isActive && System.nanoTime() < deadline) {
                val head = try { t.playbackHeadPosition.toLong() and 0xFFFFFFFFL } catch (_: Throwable) { break }
                if (head >= written) break
                delay(15)
            }
        }

        fun finish() {
            val t = track ?: return
            track = null
            c.detachAudio(t)
            val mixerToClear = synchronized(trackLock) {
                if (activeAudioTrack === t) {
                    activeAudioTrack = null
                    _activeAudioOutputConfig.value = 0 to 0
                }
                activeMixerAttrs.also { activeMixerAttrs = null }
            }
            if (Build.VERSION.SDK_INT >= 34 && mixerToClear != null) {
                try { audioManagerRef?.clearPreferredMixerAttributes(mixerToClear.first, mixerToClear.second) } catch (_: Throwable) {}
            }
            try {
                t.pause()
                t.flush()
            } catch (_: Throwable) {}
            try { t.release() } catch (_: Throwable) {}
        }
    }

    private suspend fun runAudio(c: SwClock, startUs: Long, gen: Int) {
        val sink = PcmSink(c)
        try {
            val demux = aviDemuxer
            if (demux != null) {
                val st = demux.audioStreams.getOrNull(selectedAudioId) ?: return
                when {
                    st.isRawPcm || st.isAdpcm -> runAviPcm(demux, st, startUs, sink)
                    else -> {
                        val fmt = aviAudioFormat(st) ?: return
                        runAudioDecoder(fmt, AviAudioPacketSource(demux, st, st.chunkAt(startUs)), startUs, sink)
                    }
                }
            } else {
                val src = dataSource ?: return
                val baseFmt = exAudioFormats[selectedAudioId] ?: return
                val fmt = cloneAudioFormat(baseFmt)
                val packets = ExtractorPacketSource(src, selectedAudioId, startUs)
                try {
                    runAudioDecoder(fmt, packets, startUs, sink)
                } finally {
                    packets.close()
                }
            }
            sink.drain()
        } catch (ce: CancellationException) {
            throw ce
        } catch (_: Throwable) {
        } finally {
            sink.finish()
            val stillOwner = synchronized(lock) { generation == gen && clock === c }
            if (stillOwner && currentCoroutineContext().isActive) {
                c.detachAudio(null)
            }
        }
    }

    private fun cloneAudioFormat(src: MediaFormat): MediaFormat {
        val mime = src.getString(MediaFormat.KEY_MIME) ?: "audio/mp4a-latm"
        val sr = if (src.containsKey(MediaFormat.KEY_SAMPLE_RATE)) src.getInteger(MediaFormat.KEY_SAMPLE_RATE) else 44100
        val ch = if (src.containsKey(MediaFormat.KEY_CHANNEL_COUNT)) src.getInteger(MediaFormat.KEY_CHANNEL_COUNT) else 2
        val copy = MediaFormat.createAudioFormat(mime, sr, ch)
        for (i in 0..3) {
            val k = "csd-$i"
            if (src.containsKey(k)) {
                src.getByteBuffer(k)?.let { copy.setByteBuffer(k, it.duplicate()) }
            }
        }
        if (src.containsKey(MediaFormat.KEY_MAX_INPUT_SIZE)) {
            copy.setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, src.getInteger(MediaFormat.KEY_MAX_INPUT_SIZE))
        }
        if (src.containsKey(MediaFormat.KEY_IS_ADTS)) {
            copy.setInteger(MediaFormat.KEY_IS_ADTS, src.getInteger(MediaFormat.KEY_IS_ADTS))
        }
        return copy
    }

    private suspend fun runAviPcm(demux: AviDemuxer, st: AviDemuxer.AudioStream, startUs: Long, sink: PcmSink) {
        val ch = st.channels.coerceIn(1, 8)
        val bits = st.bitsPerSample
        val adpcm = st.isAdpcm
        val inEnc = when {
            adpcm -> AudioFormat.ENCODING_PCM_16BIT
            st.formatTag == 3 -> AudioFormat.ENCODING_PCM_FLOAT
            bits == 8 -> AudioFormat.ENCODING_PCM_8BIT
            bits == 24 -> AudioFormat.ENCODING_PCM_24BIT_PACKED
            bits == 32 && st.formatTag == 1 -> AudioFormat.ENCODING_PCM_32BIT
            else -> AudioFormat.ENCODING_PCM_16BIT
        }
        val inFrame = if (adpcm) st.blockAlign else (st.blockAlign.takeIf { it > 0 } ?: (ch * ((bits + 7) / 8)))
        val frameUnitUs = if (adpcm) {
            AdpcmDecoder.samplesPerBlock(st.formatTag, st.blockAlign, ch, st.extra).toLong() * 1_000_000L / st.sampleRate
        } else {
            1_000_000L / st.sampleRate.coerceAtLeast(1)
        }
        val first = st.chunkAt(startUs)
        val conv = ByteArrayOutputStream()
        var pendingAdpcm = ByteArray(0)
        for (i in first until st.chunks.size) {
            if (!currentCoroutineContext().isActive) break
            val rawBytes = demux.readAudioChunkBytes(st, i) ?: continue
            val chunkUs = st.chunkStartUs(i)
            var off = 0
            var baseUs = chunkUs
            if (i == first && startUs > chunkUs && inFrame > 0) {
                pendingAdpcm = ByteArray(0)
                val units = if (adpcm) (startUs - chunkUs) / frameUnitUs.coerceAtLeast(1L) else (startUs - chunkUs) * st.sampleRate / 1_000_000L
                off = (units * inFrame).coerceIn(0L, (rawBytes.size / inFrame * inFrame).toLong()).toInt()
                baseUs = chunkUs + (if (adpcm) units * frameUnitUs else units * 1_000_000L / st.sampleRate)
            }
            conv.reset()
            when {
                adpcm -> {
                    val carriedBytes = pendingAdpcm.size
                    val combined = if (carriedBytes > 0) {
                        val tail = rawBytes.copyOfRange(off, rawBytes.size)
                        pendingAdpcm + tail
                    } else if (off > 0) {
                        rawBytes.copyOfRange(off, rawBytes.size)
                    } else {
                        rawBytes
                    }
                    val fullBlockBytes = if (inFrame > 0) (combined.size / inFrame) * inFrame else combined.size
                    pendingAdpcm = if (inFrame > 0 && fullBlockBytes < combined.size) {
                        combined.copyOfRange(fullBlockBytes, combined.size)
                    } else {
                        ByteArray(0)
                    }
                    if (fullBlockBytes > 0) {
                        val slice = if (fullBlockBytes == combined.size) combined else combined.copyOfRange(0, fullBlockBytes)
                        AdpcmDecoder.decode(st.formatTag, slice, 0, st.blockAlign, ch, st.extra, conv)
                        if (carriedBytes > 0 && inFrame > 0) {
                            val shiftUs = carriedBytes.toLong() * frameUnitUs / inFrame
                            baseUs = (baseUs - shiftUs).coerceAtLeast(0L)
                        }
                    }
                }
                st.formatTag == 3 && bits == 64 -> {
                    val bb = ByteBuffer.wrap(rawBytes).order(ByteOrder.LITTLE_ENDIAN)
                    val ob = ByteBuffer.allocate((rawBytes.size - off) / 2).order(ByteOrder.LITTLE_ENDIAN)
                    var p = off
                    while (p + 8 <= rawBytes.size) {
                        ob.putFloat(bb.getDouble(p).toFloat())
                        p += 8
                    }
                    conv.write(ob.array(), 0, ob.position())
                }
                else -> conv.write(rawBytes, off, rawBytes.size - off)
            }
            if (conv.size() == 0) continue
            if (!sink.writeDecoded(ByteBuffer.wrap(conv.toByteArray()), st.sampleRate, ch, inEnc, baseUs)) break
        }
    }

    private suspend fun runAudioDecoder(format: MediaFormat, src: SwPacketSource, startUs: Long, sink: PcmSink) {
        val codec = createDecoder(format)
        try {
            val wantFloat = audioQualitySpec.targetBitDepth >= 24 || audioQualitySpec.targetSampleRateHz == 0
            var configured = false
            if (wantFloat) {
                try {
                    format.setInteger(MediaFormat.KEY_PCM_ENCODING, AudioFormat.ENCODING_PCM_FLOAT)
                    codec.configure(format, null, null, 0)
                    configured = true
                } catch (_: Throwable) {
                    try { codec.reset() } catch (_: Throwable) {}
                    format.setInteger(MediaFormat.KEY_PCM_ENCODING, AudioFormat.ENCODING_PCM_16BIT)
                }
            }
            if (!configured) {
                codec.configure(format, null, null, 0)
            }
            codec.start()
            val info = MediaCodec.BufferInfo()
            val pkt = SwPacket()
            var inEos = false
            while (currentCoroutineContext().isActive) {
                if (!inEos) {
                    val ii = codec.dequeueInputBuffer(5_000L)
                    if (ii >= 0) {
                        val b = codec.getInputBuffer(ii)
                        b?.clear()
                        if (b != null && src.next(b, pkt)) {
                            codec.queueInputBuffer(ii, 0, pkt.size, pkt.ptsUs, 0)
                        } else {
                            codec.queueInputBuffer(ii, 0, 0, 0L, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                            inEos = true
                        }
                    }
                }
                val oi = codec.dequeueOutputBuffer(info, 5_000L)
                if (oi < 0) continue
                val eos = (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0
                if (info.size > 0) {
                    val of = codec.getOutputFormat(oi)
                    val r = of.getInteger(MediaFormat.KEY_SAMPLE_RATE)
                    val ch = of.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
                    val enc = if (of.containsKey(MediaFormat.KEY_PCM_ENCODING)) of.getInteger(MediaFormat.KEY_PCM_ENCODING) else AudioFormat.ENCODING_PCM_16BIT
                    val fb = ch * AudioPcmQualityProcessor.bytesPerSample(enc)
                    var off = info.offset
                    var len = info.size
                    var p = info.presentationTimeUs
                    if (p < startUs && r > 0) {
                        val drop = ((startUs - p) * r / 1_000_000L) * fb
                        if (drop >= len) {
                            len = 0
                        } else {
                            off += drop.toInt()
                            len -= drop.toInt()
                            p = startUs
                        }
                    }
                    if (len > 0) {
                        val ob = codec.getOutputBuffer(oi)
                        if (ob != null) {
                            ob.limit(off + len)
                            ob.position(off)
                            if (!sink.writeDecoded(ob, r, ch, enc, p)) {
                                codec.releaseOutputBuffer(oi, false)
                                break
                            }
                        }
                    }
                }
                codec.releaseOutputBuffer(oi, false)
                if (eos) break
            }
        } finally {
            try { codec.stop() } catch (_: Throwable) {}
            try { codec.release() } catch (_: Throwable) {}
        }
    }
}
