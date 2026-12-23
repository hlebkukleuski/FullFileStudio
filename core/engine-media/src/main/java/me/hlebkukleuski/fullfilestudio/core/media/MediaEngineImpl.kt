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
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.media.AudioAttributes
import android.media.AudioManager
import android.media.MediaMetadataRetriever
import android.media.MediaPlayer
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.system.Os
import android.system.OsConstants
import android.view.Surface
import java.io.FileDescriptor
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.charset.StandardCharsets
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.min
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import me.hlebkukleuski.fullfilestudio.core.engine.DocumentSession
import me.hlebkukleuski.fullfilestudio.core.engine.FileEngineProvider
import me.hlebkukleuski.fullfilestudio.core.security.ZeroCacheReadableSource

class MediaEngineImpl : FileEngineProvider {
    companion object {
        val SUPPORTED_MEDIA_EXTENSIONS = setOf(
            "mp4", "m4v", "mkv", "mka", "webm", "mov", "avi",
            "wmv", "asf", "wma", "flv", "mpg", "mpeg", "vob",
            "m2ts", "mts", "ogv", "oga", "ogg", "3gp", "3g2", "opus",
            "mp3", "wav", "aac", "flac", "m4a", "amr", "aif", "aiff", "mid", "midi"
        )

        private val EXCLUDED_IMAGE_EXTENSIONS = setOf("avif", "avifs", "heic", "heif", "hif")
        private val EXCLUDED_ISOBMFF_BRANDS = setOf(
            "avif", "avis", "avio", "ma1b", "ma1a",
            "heic", "heix", "hevc", "hevx", "heim", "heis", "hevm", "hevs",
            "mif1", "msf1", "miaf", "mihe", "mihb", "heif", "hif "
        )
        private val ASF_HEADER_GUID = byteArrayOf(
            0x30, 0x26, 0xB2.toByte(), 0x75, 0x8E.toByte(), 0x66, 0xCF.toByte(), 0x11,
            0xA6.toByte(), 0xD9.toByte(), 0x00, 0xAA.toByte(), 0x00, 0x62, 0xCE.toByte(), 0x6C
        )

        fun isValidMpegAudioSync(sig: ByteArray, offset: Int = 0): Boolean {
            if (offset + 4 > sig.size) return false
            val b0 = sig[offset].toInt() and 0xFF
            val b1 = sig[offset + 1].toInt() and 0xFF
            if (b0 == 0xFF && b1 == 0xFE) return false // UTF-16LE BOM
            if (b0 != 0xFF || (b1 and 0xE0) != 0xE0) return false
            val ver = (b1 ushr 3) and 0x03
            val layer = (b1 ushr 1) and 0x03
            if (ver == 1) return false
            val b2 = sig[offset + 2].toInt() and 0xFF
            val brIdx = (b2 ushr 4) and 0x0F
            val srIdx = (b2 ushr 2) and 0x03
            if (srIdx == 3) return false
            return if (layer == 0) brIdx == 0 else (brIdx != 0 && brIdx != 15)
        }

        fun isVerifiedMpegTs(sig: ByteArray): Boolean {
            if (sig.size >= 380 && sig[0] == 0x47.toByte() && sig[188] == 0x47.toByte() && sig[376] == 0x47.toByte()) {
                return true
            }
            if (sig.size >= 392 && sig[4] == 0x47.toByte() && sig[196] == 0x47.toByte() && sig[388] == 0x47.toByte()) {
                return true
            }
            return false
        }
    }

    override fun canHandle(signature: ByteArray, extension: String): Boolean {
        val ext = extension.lowercase(Locale.ROOT).trim()
        if (ext in EXCLUDED_IMAGE_EXTENSIONS) return false
        if (ext in SUPPORTED_MEDIA_EXTENSIONS) return true
        if (ext == "ts" && isVerifiedMpegTs(signature)) return true

        if (signature.size >= 4) {
            val b0 = signature[0].toInt() and 0xFF
            val b1 = signature[1].toInt() and 0xFF
            val b2 = signature[2].toInt() and 0xFF
            val b3 = signature[3].toInt() and 0xFF

            if (signature.size >= 12 && b0 == 0x52 && b1 == 0x49 && b2 == 0x46 && b3 == 0x46) {
                val subType = String(signature, 8, 4, StandardCharsets.US_ASCII)
                if (subType == "WAVE" || subType == "AVI ") return true
            }
            if (signature.size >= 12 && b0 == 0x46 && b1 == 0x4F && b2 == 0x52 && b3 == 0x4D) {
                val formType = String(signature, 8, 4, StandardCharsets.US_ASCII)
                if (formType == "AIFF" || formType == "AIFC") return true
            }
            if (b0 == 0x66 && b1 == 0x4C && b2 == 0x61 && b3 == 0x43) return true // fLaC
            if (b0 == 0x4F && b1 == 0x67 && b2 == 0x67 && b3 == 0x53) return true // OggS
            if (b0 == 0x1A && b1 == 0x45 && b2 == 0xDF && b3 == 0xA3) return true // EBML (MKV/MKA/WEBM)
            if (b0 == 0x46 && b1 == 0x4C && b2 == 0x56 && b3 == 0x01) return true // FLV
            if (b0 == 0x00 && b1 == 0x00 && b2 == 0x01 && (b3 == 0xBA || b3 == 0xB3)) return true // MPEG-PS
            if (b0 == 0x4D && b1 == 0x54 && b2 == 0x68 && b3 == 0x64) return true // MIDI ("MThd")
            if (signature.size >= 6 && b0 == 0x23 && b1 == 0x21 && b2 == 0x41 && b3 == 0x4D &&
                signature[4] == 'R'.code.toByte()
            ) return true // #!AMR
            if (signature.size >= 16 && ASF_HEADER_GUID.indices.all { signature[it] == ASF_HEADER_GUID[it] }) return true
            if (isVerifiedMpegTs(signature)) return true

            if (signature.size >= 12 && signature[4] == 'f'.code.toByte() &&
                signature[5] == 't'.code.toByte() &&
                signature[6] == 'y'.code.toByte() &&
                signature[7] == 'p'.code.toByte()
            ) {
                val rawBoxSize = ByteBuffer.wrap(signature, 0, 4).order(ByteOrder.BIG_ENDIAN).int.toLong() and 0xFFFFFFFFL
                val brandOffset = if (rawBoxSize == 1L && signature.size >= 20) 16 else 8
                val endOffset = if (rawBoxSize == 1L) signature.size else min(signature.size, rawBoxSize.toInt().coerceAtLeast(12))
                val ftypHeader = String(signature, brandOffset, (endOffset - brandOffset).coerceAtLeast(4), StandardCharsets.US_ASCII).lowercase(Locale.ROOT)
                val majorBrand = ftypHeader.take(4)
                if (majorBrand !in EXCLUDED_ISOBMFF_BRANDS &&
                    !ftypHeader.contains("avif") && !ftypHeader.contains("heic")
                ) {
                    return true
                }
            }
            if (signature.size >= 12) {
                val atomSize = ByteBuffer.wrap(signature, 0, 4).order(ByteOrder.BIG_ENDIAN).int.toLong() and 0xFFFFFFFFL
                val atomName = String(signature, 4, 4, StandardCharsets.US_ASCII)
                if ((atomSize >= 8L || (atomSize == 1L && signature.size >= 16)) &&
                    atomName in setOf("moov", "mdat", "wide", "free", "skip")
                ) {
                    return true
                }
            }
            if ((b0 == 0x49 && b1 == 0x44 && b2 == 0x33) ||
                (ext in setOf("mp3", "aac", "mp2", "mpa") && isValidMpegAudioSync(signature))
            ) {
                return true
            }
        }
        return false
    }

    override fun createSession(fd: FileDescriptor): DocumentSession = createSession(fd, "")

    fun createSession(fd: FileDescriptor, extensionHint: String): DocumentSession {
        val pfd = ParcelFileDescriptor.dup(fd)
        return MediaPlaybackSession(pfd, extensionHint)
    }
}

class MediaPlaybackSession(
    private val pfd: ParcelFileDescriptor,
    @Volatile var extensionHint: String = ""
) : DocumentSession {
    @Volatile var isClosed = false
        private set
    @Volatile var sourceUri: String? = null
    private val hybridPlayer = HybridMediaPlayer()
    val mediaPlayer: MediaPlayer get() = hybridPlayer
    private val sessionScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val qualitySwitchLock = Any()
    private var qualitySwitchJob: Job? = null
    private var errorRecoveryJob: Job? = null
    @Volatile private var lastFailedQualitySpec: AudioQualitySpec? = null
    @Volatile private var desiredAudioQualitySpec: AudioQualitySpec = AudioQualitySpec()
    @Volatile private var desiredAudioManager: AudioManager? = null
    private val errorFallbackTriggered = AtomicBoolean(false)

    val isSoftwarePlayback: Boolean get() = hybridPlayer.isSoftwareAviMode

    fun detachSurface(surface: Surface) = hybridPlayer.detachSurface(surface)

    fun setOnSpeedAdjustedListener(listener: ((Float) -> Unit)?) {
        hybridPlayer.onSpeedAdjusted = listener
    }

    fun softwareAudioTracks(): List<SoftwareAudioTrack> = hybridPlayer.softwareAudioTracks()

    fun selectedSoftwareAudioTrack(): Int = hybridPlayer.selectedSoftwareAudio()

    fun selectSoftwareAudioTrack(id: Int) = hybridPlayer.selectSoftwareAudio(id)

    val embeddedSubtitles: StateFlow<List<EmbeddedSubtitle>> get() = hybridPlayer.embeddedSubtitles

    @Volatile var mkvAudioTracks: List<MatroskaSubtitleExtractor.AudioTrackMeta> = emptyList()
        private set

    val activeAudioOutputConfig: StateFlow<Pair<Int, Int>> get() = hybridPlayer.activeAudioOutputConfig

    private val _audioTracksRevision = MutableStateFlow(0)
    val audioTracksRevision: StateFlow<Int> = _audioTracksRevision.asStateFlow()

    fun setAudioQualitySpec(spec: AudioQualitySpec, audioManager: AudioManager? = null) {
        if (isClosed) return
        synchronized(qualitySwitchLock) {
            if (spec != desiredAudioQualitySpec) {
                lastFailedQualitySpec = null
            }
            desiredAudioQualitySpec = spec
            if (audioManager != null) desiredAudioManager = audioManager
            if (qualitySwitchJob != null) {
                return
            }
            if (spec == lastFailedQualitySpec) {
                hybridPlayer.updateAudioQualitySpec(spec, audioManager)
                return
            }
            val needsPromote = spec.targetSampleRateHz > 0 && !hybridPlayer.isSoftwareAviMode && _isPrepared.value
            val needsRestoreNative = spec.targetSampleRateHz == 0 && hybridPlayer.isSoftwareAviMode && !hybridPlayer.isExtractorFallbackMode && !hybridPlayer.isNativeFallbackAviMode && _isPrepared.value
            if (!needsPromote && !needsRestoreNative) {
                hybridPlayer.updateAudioQualitySpec(spec, audioManager)
                return
            }
            qualitySwitchJob = sessionScope.launch {
                runQualitySwitchLoop()
            }
        }
    }

    suspend fun awaitPendingQualitySwitch() {
        val job = synchronized(qualitySwitchLock) { qualitySwitchJob }
        job?.join()
    }

    private fun runQualitySwitchLoop() {
        try {
            while (!isClosed) {
                val targetSpec: AudioQualitySpec
                val targetAm: AudioManager?
                val needsPromote: Boolean
                val needsRestoreNative: Boolean
                synchronized(qualitySwitchLock) {
                    targetSpec = desiredAudioQualitySpec
                    targetAm = desiredAudioManager
                    if (targetSpec == lastFailedQualitySpec) {
                        qualitySwitchJob = null
                        return
                    }
                    needsPromote = targetSpec.targetSampleRateHz > 0 && !hybridPlayer.isSoftwareAviMode && _isPrepared.value
                    needsRestoreNative = targetSpec.targetSampleRateHz == 0 && hybridPlayer.isSoftwareAviMode && !hybridPlayer.isExtractorFallbackMode && !hybridPlayer.isNativeFallbackAviMode && _isPrepared.value
                    if (!needsPromote && !needsRestoreNative) {
                        hybridPlayer.updateAudioQualitySpec(targetSpec, targetAm)
                        qualitySwitchJob = null
                        return
                    }
                }
                hybridPlayer.updateAudioQualitySpec(targetSpec, targetAm)

                val wasPlaying = try { hybridPlayer.isPlaying } catch (_: Throwable) { false }
                val savedPosMs = try { hybridPlayer.currentPosition.coerceAtLeast(0) } catch (_: Throwable) { 0 }
                val rawSpeed = try { hybridPlayer.playbackParams.speed } catch (_: Throwable) { 1f }
                val savedSpeed = if (rawSpeed > 0f) rawSpeed else hybridPlayer.swSpeed.takeIf { it > 0f } ?: 1f
                val savedAudioOrdinal = try {
                    if (hybridPlayer.isSoftwareAviMode) {
                        val curId = hybridPlayer.selectedSoftwareAudio()
                        hybridPlayer.softwareAudioTracks().indexOfFirst { it.id == curId }
                    } else {
                        val curNative = hybridPlayer.getSelectedTrack(MediaPlayer.TrackInfo.MEDIA_TRACK_TYPE_AUDIO)
                        hybridPlayer.trackInfo
                            ?.mapIndexedNotNull { idx, ti -> if (ti.trackType == MediaPlayer.TrackInfo.MEDIA_TRACK_TYPE_AUDIO) idx else null }
                            ?.indexOf(curNative) ?: -1
                    }
                } catch (_: Throwable) { -1 }
                if (isClosed) break

                if (needsPromote) {
                    hybridPlayer.detachAndResetNativePlayer()
                    if (tryActivateInternalAviOrExtractorFallback(isNativePromotion = true)) {
                        if (savedAudioOrdinal >= 0) {
                            hybridPlayer.softwareAudioTracks().getOrNull(savedAudioOrdinal)?.let {
                                hybridPlayer.selectSoftwareAudio(it.id)
                            }
                        }
                        hybridPlayer.setSoftwareInitialState(savedPosMs, savedSpeed)
                        if (wasPlaying && !isClosed && !hybridPlayer.pauseRequestedDuringSwitch) {
                            hybridPlayer.start()
                        }
                    } else if (!isClosed) {
                        lastFailedQualitySpec = targetSpec
                        val fileSize = resolveFdSize(pfd.fileDescriptor)
                        hybridPlayer.restoreNativeHardwareMode(
                            pfd.fileDescriptor, fileSize, savedPosMs, savedSpeed, wasPlaying && !hybridPlayer.pauseRequestedDuringSwitch,
                            preferredAudioOrdinal = savedAudioOrdinal
                        )
                    }
                    _audioTracksRevision.value++
                } else if (needsRestoreNative) {
                    val fileSize = resolveFdSize(pfd.fileDescriptor)
                    if (!hybridPlayer.restoreNativeHardwareMode(
                            pfd.fileDescriptor, fileSize, savedPosMs, savedSpeed, wasPlaying && !hybridPlayer.pauseRequestedDuringSwitch,
                            preferredAudioOrdinal = savedAudioOrdinal
                        )
                    ) {
                        lastFailedQualitySpec = targetSpec
                        if (tryActivateInternalAviOrExtractorFallback(isNativePromotion = true)) {
                            if (savedAudioOrdinal >= 0) {
                                hybridPlayer.softwareAudioTracks().getOrNull(savedAudioOrdinal)?.let {
                                    hybridPlayer.selectSoftwareAudio(it.id)
                                }
                            }
                            hybridPlayer.setSoftwareInitialState(savedPosMs, savedSpeed)
                            if (wasPlaying && !isClosed && !hybridPlayer.pauseRequestedDuringSwitch) hybridPlayer.start()
                        }
                    }
                    _audioTracksRevision.value++
                }
            }
        } finally {
            synchronized(qualitySwitchLock) {
                qualitySwitchJob = null
            }
        }
    }

    private val readableSource: ZeroCacheReadableSource by lazy { ZeroCacheReadableSource(pfd.fileDescriptor) }

    private val _isPrepared = MutableStateFlow(false)
    val isPrepared: StateFlow<Boolean> = _isPrepared.asStateFlow()

    private val _playbackError = MutableStateFlow<String?>(null)
    val playbackError: StateFlow<String?> = _playbackError.asStateFlow()

    private val _hasVideoState = MutableStateFlow(false)
    val hasVideoState: StateFlow<Boolean> = _hasVideoState.asStateFlow()

    private val _videoRotationDegrees = MutableStateFlow(0)
    val videoRotationDegrees: StateFlow<Int> = _videoRotationDegrees.asStateFlow()

    @Volatile private var rawMetadataWidth: Int = 0
    @Volatile private var rawMetadataHeight: Int = 0

    val hasVideo: Boolean get() = _hasVideoState.value

    fun resolveDisplayVideoSize(reportedWidth: Int, reportedHeight: Int): Pair<Int, Int> {
        if (reportedWidth <= 0 || reportedHeight <= 0) return reportedWidth to reportedHeight
        if (isSoftwarePlayback) return reportedWidth to reportedHeight
        val rot = _videoRotationDegrees.value
        if (rot != 90 && rot != 270) return reportedWidth to reportedHeight
        val mw = rawMetadataWidth
        val mh = rawMetadataHeight
        // Only swap if native MediaPlayer reported unrotated coded dims (matching metadata) or metadata unavailable
        if (mw > 0 && mh > 0 && mw != mh && reportedWidth == mh && reportedHeight == mw) {
            return reportedWidth to reportedHeight
        }
        return reportedHeight to reportedWidth
    }

    var trackTitle: String = ""
        private set
    var hasEmbeddedTitle: Boolean = false
        private set
    var trackArtist: String = ""
        private set
    var hasEmbeddedArtist: Boolean = false
        private set
    var albumArt: Bitmap? = null
        private set
    var durationMs: Int = 0
        private set

    private fun resolveFdSize(fd: FileDescriptor): Long {
        try {
            val st = Os.fstat(fd)
            if (st.st_size > 0L) return st.st_size
            if (st.st_size == 0L && OsConstants.S_ISREG(st.st_mode)) return 0L
        } catch (_: Throwable) {}
        return try {
            val cur = Os.lseek(fd, 0L, OsConstants.SEEK_CUR)
            val end = Os.lseek(fd, 0L, OsConstants.SEEK_END)
            Os.lseek(fd, cur, OsConstants.SEEK_SET)
            if (end >= 0L) end else -1L
        } catch (_: Throwable) {
            -1L
        }
    }

    private fun tryActivateInternalAviOrExtractorFallback(isNativePromotion: Boolean = false): Boolean {
        return try {
            val source = readableSource
            val bridge = IsolatedMediaBridgeRegistry.bridge
            val isolatedAviBytes = bridge?.parseAviIndex(pfd.fileDescriptor)
            val demuxer = when {
                isolatedAviBytes == null -> AviDemuxer(source)
                isolatedAviBytes.isEmpty() -> null
                else -> AviIndexCodec.decode(source, isolatedAviBytes)
            }
            if (demuxer != null && demuxer.isValidAvi && hybridPlayer.activateInternalAviMode(demuxer, isNativeFallback = !isNativePromotion)) {
                if (isClosed) return false
                _hasVideoState.value = hybridPlayer.softwareHasVideo
                _videoRotationDegrees.value = hybridPlayer.swVideoRotationDegrees
                durationMs = demuxer.totalDurationMs
                if (albumArt == null && hasVideo) {
                    albumArt = demuxer.decodeVideoFrameAt(0)
                }
                hybridPlayer.previewFallbackBitmap = albumArt
                _playbackError.value = null
                if (!isClosed) _isPrepared.value = true
                return !isClosed
            }

            val extFallback = hybridPlayer.activateMediaExtractorCodecFallback(source, isNativePromotion)
            if (extFallback != null) {
                if (isClosed) return false
                _hasVideoState.value = extFallback.first
                _videoRotationDegrees.value = hybridPlayer.swVideoRotationDegrees
                durationMs = extFallback.second
                hybridPlayer.previewFallbackBitmap = albumArt
                hybridPlayer.loadEmbeddedSubtitles(pfd.fileDescriptor, source, extensionHint)
                _playbackError.value = null
                if (!isClosed) _isPrepared.value = true
                return !isClosed
            }
            false
        } catch (_: Throwable) {
            false
        }
    }

    init {
        val fd = pfd.fileDescriptor
        val fileSize = resolveFdSize(fd)

        if (fileSize == 0L) {
            _playbackError.value = "Media file is corrupted or empty (0 bytes)."
            try { hybridPlayer.release() } catch (_: Exception) {}
        } else {
            val bridge = IsolatedMediaBridgeRegistry.bridge
            val probeVerdict = bridge?.probeMediaFormat(fd, extensionHint)
            val drmBlocked = if (probeVerdict != null) {
                probeVerdict.startsWith("DRM_PROTECTED") || probeVerdict.startsWith("SECURITY_")
            } else {
                MediaDrmDetector.isDrmProtected(readableSource)
            }
            if (drmBlocked) {
                _playbackError.value = probeVerdict ?: MediaDrmDetector.MEDIA_DRM_ERROR
                try { hybridPlayer.release() } catch (_: Exception) {}
            } else {
                initPreparedPlayer(fd, fileSize)
            }
        }
    }

    private fun initPreparedPlayer(fd: FileDescriptor, fileSize: Long) {
        var metadataFound = false
        try {
            val src = readableSource
            if (src.size > 4L) {
                val head = ByteArray(4)
                val got = src.readAt(0L, ByteBuffer.wrap(head))
                if (got == 4 && MatroskaSubtitleExtractor.isMatroska(head)) {
                    mkvAudioTracks = MatroskaSubtitleExtractor.readAudioTrackMetadata(
                        MatroskaSubtitleExtractor.Reader { off, dst, dstOff, len ->
                            src.readAt(off, ByteBuffer.wrap(dst, dstOff, len))
                        },
                        src.size
                    )
                }
            }
        } catch (_: Throwable) {}
        val retriever = MediaMetadataRetriever()
        try {
            try { Os.lseek(fd, 0L, OsConstants.SEEK_SET) } catch (_: Throwable) {}
            if (fileSize > 0L) {
                retriever.setDataSource(fd, 0L, fileSize)
            } else {
                retriever.setDataSource(fd)
            }

            val title = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_TITLE)
            val artist = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_ARTIST)
            val dur = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)
            val hasVideoStr = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_HAS_VIDEO)
            val hasAudioStr = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_HAS_AUDIO)
            val videoWidthStr = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH)
            val videoHeightStr = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT)
            val videoRotStr = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION)
            val artBytes = retriever.embeddedPicture

            if (!title.isNullOrEmpty()) {
                trackTitle = title
                hasEmbeddedTitle = true
            }
            if (!artist.isNullOrEmpty()) {
                trackArtist = artist
                hasEmbeddedArtist = true
            }
            if (!dur.isNullOrEmpty()) durationMs = dur.toIntOrNull() ?: 0
            rawMetadataWidth = videoWidthStr?.toIntOrNull() ?: 0
            rawMetadataHeight = videoHeightStr?.toIntOrNull() ?: 0
            _videoRotationDegrees.value = ((videoRotStr?.toIntOrNull() ?: 0) % 360 + 360) % 360
            if (hasVideoStr == "yes" || rawMetadataWidth > 0) {
                _hasVideoState.value = true
            }
            if (hasVideoStr == "yes" || hasAudioStr == "yes" || dur != null) {
                metadataFound = true
            }

            if (artBytes != null && artBytes.isNotEmpty()) {
                albumArt = BitmapFactory.decodeByteArray(artBytes, 0, artBytes.size)
            }
            hybridPlayer.previewFallbackBitmap = albumArt
        } catch (_: Exception) {
        } finally {
            try { retriever.release() } catch (_: Exception) {}
        }

        try {
            try { Os.lseek(fd, 0L, OsConstants.SEEK_SET) } catch (_: Throwable) {}

            try {
                val mediaAudioAttributes = AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(if (hasVideo) AudioAttributes.CONTENT_TYPE_MOVIE else AudioAttributes.CONTENT_TYPE_MUSIC)
                    .build()
                hybridPlayer.setAudioAttributes(mediaAudioAttributes)
            } catch (_: Throwable) {}

            hybridPlayer.setOnErrorListener { _, what, extra ->
                if (!isClosed && errorFallbackTriggered.compareAndSet(false, true)) {
                    val job = sessionScope.launch {
                        val wasPlaying = try { hybridPlayer.isPlaying } catch (_: Throwable) { false }
                        val savedPosMs = try { hybridPlayer.currentPosition.coerceAtLeast(0) } catch (_: Throwable) { 0 }
                        val rawSpeed = try { hybridPlayer.playbackParams.speed } catch (_: Throwable) { 1f }
                        val savedSpeed = if (rawSpeed > 0f) rawSpeed else hybridPlayer.swSpeed.takeIf { it > 0f } ?: 1f
                        val recovered = synchronized(qualitySwitchLock) {
                            if (isClosed) {
                                false
                            } else {
                                hybridPlayer.detachAndResetNativePlayer()
                                tryActivateInternalAviOrExtractorFallback(isNativePromotion = false).also { ok ->
                                    if (ok) {
                                        hybridPlayer.setSoftwareInitialState(savedPosMs, savedSpeed)
                                        if (wasPlaying && !isClosed && !hybridPlayer.pauseRequestedDuringSwitch) {
                                            hybridPlayer.start()
                                        }
                                    }
                                }
                            }
                        }
                        if (recovered) {
                            _audioTracksRevision.value++
                        } else if (!isClosed) {
                            _isPrepared.value = false
                            _playbackError.value = "Media stream decoding failed (code $what / $extra). Unsupported codec or container."
                        }
                    }
                    synchronized(qualitySwitchLock) { errorRecoveryJob = job }
                }
                true
            }

            val isBgThread = Looper.myLooper() != Looper.getMainLooper()
            hybridPlayer.setOnPreparedListener { mp ->
                if (isBgThread) return@setOnPreparedListener
                onNativePrepared(mp)
            }

            if (fileSize > 0L) {
                hybridPlayer.setDataSource(fd, 0L, fileSize)
            } else {
                hybridPlayer.setDataSource(fd)
            }

            if (isBgThread) {
                hybridPlayer.prepare()
                onNativePrepared(hybridPlayer)
            } else {
                hybridPlayer.prepareAsync()
            }
        } catch (e: Exception) {
            if (!tryActivateInternalAviOrExtractorFallback()) {
                _isPrepared.value = false
                val msg = if (!metadataFound) {
                    "Media file is corrupted or uses an unsupported codec: ${e.localizedMessage ?: "Unsupported codec"}"
                } else {
                    "Failed to initialize media player: ${e.localizedMessage ?: "I/O Error"}"
                }
                _playbackError.value = msg
                try { hybridPlayer.release() } catch (_: Exception) {}
            }
        }
    }

    private fun onNativePrepared(mp: MediaPlayer) {
        synchronized(this@MediaPlaybackSession) {
            if (isClosed) return
            if (mp.videoWidth > 0 && mp.videoHeight > 0) {
                _hasVideoState.value = true
            }
            if (durationMs <= 0 && mp.duration > 0) {
                durationMs = mp.duration
            }
            hybridPlayer.loadEmbeddedSubtitles(pfd.fileDescriptor, readableSource, extensionHint)
            _isPrepared.value = true
        }
    }

    override val pageCount: Int = 1

    override fun getLastError(): String? = _playbackError.value

    override fun renderTile(pageIndex: Int, tileX: Int, tileY: Int, zoomPermille: Int, bitmap: Bitmap) {
        if (isClosed) return
        val canvas = Canvas(bitmap)
        canvas.drawColor(Color.rgb(0x12, 0x13, 0x1A))
        val preview = albumArt
        if (preview != null && !preview.isRecycled) {
            val cw = bitmap.width.toFloat()
            val ch = bitmap.height.toFloat()
            val aspect = preview.width.toFloat() / preview.height.toFloat().coerceAtLeast(1f)
            val targetAspect = cw / ch.coerceAtLeast(1f)
            val dstW = if (aspect > targetAspect) cw else ch * aspect
            val dstH = if (aspect > targetAspect) cw / aspect else ch
            val left = (cw - dstW) / 2f
            val top = (ch - dstH) / 2f
            canvas.drawBitmap(preview, null, RectF(left, top, left + dstW, top + dstH), Paint(Paint.FILTER_BITMAP_FLAG))
        }
    }

    override fun close() {
        synchronized(this) {
            if (isClosed) return
            isClosed = true
        }
        val wasPrepared = _isPrepared.value
        _isPrepared.value = false
        val activeJobs = synchronized(qualitySwitchLock) {
            val qj = qualitySwitchJob
            val ej = errorRecoveryJob
            qualitySwitchJob = null
            errorRecoveryJob = null
            listOfNotNull(qj, ej)
        }
        activeJobs.forEach { it.cancel() }
        hybridPlayer.onSpeedAdjusted = null
        try {
            hybridPlayer.setOnPreparedListener(null)
            hybridPlayer.setOnErrorListener(null)
            hybridPlayer.setOnCompletionListener(null)
            hybridPlayer.setOnVideoSizeChangedListener(null)
        } catch (_: Exception) {}
        try {
            if (wasPrepared && hybridPlayer.isPlaying) {
                hybridPlayer.stop()
            }
        } catch (_: Exception) {}
        try {
            hybridPlayer.release()
        } catch (_: Exception) {}
        if (!hybridPlayer.hasActiveIo() && activeJobs.none { it.isActive }) {
            try { pfd.close() } catch (_: Exception) {}
            try { sessionScope.cancel() } catch (_: Throwable) {}
        } else {
            /* Close PFD only after active background IO and switch/recovery jobs finish using it */
            sessionScope.launch {
                try {
                    val deadline = System.currentTimeMillis() + 500L
                    for (j in activeJobs) {
                        val rem = deadline - System.currentTimeMillis()
                        if (rem <= 0L) break
                        kotlinx.coroutines.withTimeoutOrNull(rem) { j.join() }
                    }
                    val rem = (deadline - System.currentTimeMillis()).coerceAtLeast(100L)
                    hybridPlayer.awaitShutdown(rem)
                } catch (ce: CancellationException) {
                    throw ce
                } catch (_: Throwable) {
                } finally {
                    try { pfd.close() } catch (_: Exception) {}
                    try { sessionScope.cancel() } catch (_: Throwable) {}
                }
            }
        }
    }
}
