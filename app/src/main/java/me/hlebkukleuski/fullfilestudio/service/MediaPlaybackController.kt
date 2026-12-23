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

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.media.MediaFormat
import android.media.MediaMetadata
import android.media.MediaPlayer
import android.media.PlaybackParams
import android.media.session.MediaSession
import android.media.session.PlaybackState
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.provider.OpenableColumns
import androidx.core.content.ContextCompat
import androidx.core.net.toUri
import java.util.WeakHashMap
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import me.hlebkukleuski.fullfilestudio.core.media.AudioQualitySpec
import me.hlebkukleuski.fullfilestudio.core.media.EmbeddedSubtitle
import me.hlebkukleuski.fullfilestudio.core.media.IsolatedMediaBridgeRegistry
import me.hlebkukleuski.fullfilestudio.core.media.MatroskaSubtitleExtractor
import me.hlebkukleuski.fullfilestudio.core.media.MediaEngineImpl
import me.hlebkukleuski.fullfilestudio.core.media.MediaPlaybackSession
import me.hlebkukleuski.fullfilestudio.core.media.SoftwareAudioTrack
import me.hlebkukleuski.fullfilestudio.core.media.SubtitleCue
import me.hlebkukleuski.fullfilestudio.core.media.SubtitleTrack
import me.hlebkukleuski.fullfilestudio.core.media.SubtitleTrackCodec
import me.hlebkukleuski.fullfilestudio.core.media.SubtitleTrackParser
import me.hlebkukleuski.fullfilestudio.ui.reader.DocumentIntentResolver

object MediaPlaybackController {

    private const val EXTERNAL_BASE = -1000
    private const val EMBEDDED_BASE = -100000

    data class QueueItem(
        val uri: String?,
        val title: String,
        val archivePfd: ParcelFileDescriptor? = null,
        val archiveExt: String = ""
    ) {
        fun closeArchivePfd() {
            try { archivePfd?.close() } catch (_: Exception) {}
        }
    }

    data class TrackOption(val id: Int, val label: String, val external: Boolean = false)

    private val main = Handler(Looper.getMainLooper())
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private var appContext: Context? = null

    private val _session = MutableStateFlow<MediaPlaybackSession?>(null)
    val session: StateFlow<MediaPlaybackSession?> = _session.asStateFlow()

    private val _isPlaying = MutableStateFlow(false)
    val isPlaying: StateFlow<Boolean> = _isPlaying.asStateFlow()

    private val _speed = MutableStateFlow(1f)
    val speed: StateFlow<Float> = _speed.asStateFlow()

    private val _queue = MutableStateFlow<List<QueueItem>>(emptyList())
    val queue: StateFlow<List<QueueItem>> = _queue.asStateFlow()

    private val _index = MutableStateFlow(0)
    val index: StateFlow<Int> = _index.asStateFlow()

    private val _subtitleText = MutableStateFlow<String?>(null)
    val subtitleText: StateFlow<String?> = _subtitleText.asStateFlow()

    private val _subtitleCues = MutableStateFlow<List<SubtitleCue>>(emptyList())
    val subtitleCues: StateFlow<List<SubtitleCue>> = _subtitleCues.asStateFlow()

    private val _audioTracks = MutableStateFlow<List<TrackOption>>(emptyList())
    val audioTracks: StateFlow<List<TrackOption>> = _audioTracks.asStateFlow()

    private val _textTracks = MutableStateFlow<List<TrackOption>>(emptyList())
    val textTracks: StateFlow<List<TrackOption>> = _textTracks.asStateFlow()

    private val _selectedAudio = MutableStateFlow(-1)
    val selectedAudio: StateFlow<Int> = _selectedAudio.asStateFlow()

    private val _selectedText = MutableStateFlow(-1)
    val selectedText: StateFlow<Int> = _selectedText.asStateFlow()

    private val _seekRevision = MutableStateFlow(0)
    val seekRevision: StateFlow<Int> = _seekRevision.asStateFlow()

    @Volatile private var displayLocale: java.util.Locale = java.util.Locale.getDefault()

    fun currentDisplayLocale(): java.util.Locale = displayLocale

    fun setDisplayLocale(locale: java.util.Locale) {
        if (displayLocale == locale) return
        displayLocale = locale
        refreshTracks()
        if (_session.value != null) notifyState()
    }

    @Volatile var metadataProvider: ((MediaPlaybackSession) -> Triple<String, String, String>)? = null
    @Volatile private var currentAudioQualitySpec: AudioQualitySpec = AudioQualitySpec()

    fun setAudioQualitySpec(spec: AudioQualitySpec) {
        currentAudioQualitySpec = spec
        val s = _session.value?.takeIf { !it.isClosed } ?: return
        val am = appContext?.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
        s.setAudioQualitySpec(spec, am)
        refreshTracks()
        notifyState()
    }

    private val known = WeakHashMap<MediaPlaybackSession, Boolean>()
    private val externalSubs = ArrayList<Pair<String, SubtitleTrack>>()
    private var embeddedSubs: List<EmbeddedSubtitle> = emptyList()
    private var activeSubtitle: SubtitleTrack? = null
    private var userSelectedText = false
    private var subtitleJob: Job? = null
    private var embeddedJob: Job? = null
    private var tracksRevisionJob: Job? = null
    private var switchJob: Job? = null
    private var playAtJob: Job? = null
    private var lastTracksPlaybackMode: Boolean? = null
    private val queueOwnerLock = Any()
    private var queueOwnerSession: MediaPlaybackSession? = null
    private var resumeAfterTransientLoss = false
    private var ducked = false
    private var focusRequest: AudioFocusRequest? = null
    private var focusHasVideo: Boolean? = null
    private var noisyRegistered = false
    @Volatile private var pendingAutoPlay = false
    val isAutoPlayPending: Boolean get() = pendingAutoPlay
    @Volatile var externalLaunchOwned: Boolean = false
    private var mediaSession: MediaSession? = null
    private val pendingArchiveItems = HashMap<String, QueueItem>()

    val sessionToken: MediaSession.Token? get() = mediaSession?.sessionToken

    fun currentQueueItemUri(): String? = _queue.value.getOrNull(_index.value)?.uri ?: _session.value?.sourceUri

    private fun runOnMain(block: () -> Unit) {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            block()
        } else {
            main.post(block)
        }
    }

    private val noisyReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action == AudioManager.ACTION_AUDIO_BECOMING_NOISY) pause()
        }
    }

    private val focusListener = AudioManager.OnAudioFocusChangeListener { change ->
        main.post {
            when (change) {
                AudioManager.AUDIOFOCUS_LOSS -> {
                    resumeAfterTransientLoss = false
                    ducked = false
                    pause()
                }
                AudioManager.AUDIOFOCUS_LOSS_TRANSIENT -> {
                    val wasPlaying = _isPlaying.value
                    pause(abandonFocus = false)
                    resumeAfterTransientLoss = resumeAfterTransientLoss || wasPlaying
                }
                AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK -> {
                    ducked = true
                    applyVolume()
                }
                AudioManager.AUDIOFOCUS_GAIN -> {
                    if (ducked) {
                        ducked = false
                        applyVolume()
                    }
                    if (resumeAfterTransientLoss) {
                        resumeAfterTransientLoss = false
                        play()
                    }
                }
            }
        }
    }

    fun init(context: Context) {
        if (appContext == null) appContext = context.applicationContext
    }

    private fun ensureMediaSession(): MediaSession? {
        mediaSession?.let { return it }
        val ctx = appContext ?: return null
        return try {
            MediaSession(ctx, "FullFileStudioMediaSession").apply {
                setCallback(object : MediaSession.Callback() {
                    override fun onPlay() = play()
                    override fun onPause() = pause()
                    override fun onStop() = stop()
                    override fun onSkipToNext() = next()
                    override fun onSkipToPrevious() = previous()
                    override fun onSeekTo(pos: Long) = seekTo(pos)
                    override fun onSetPlaybackSpeed(speed: Float) = setSpeed(speed)
                }, main)
                setSessionActivity(
                    ctx.packageManager.getLaunchIntentForPackage(ctx.packageName)?.let { launch ->
                        android.app.PendingIntent.getActivity(ctx, 0, launch.addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP), android.app.PendingIntent.FLAG_UPDATE_CURRENT or android.app.PendingIntent.FLAG_IMMUTABLE)
                    }
                )
            }.also { mediaSession = it }
        } catch (_: Throwable) { null }
    }

    private fun publishSession(title: String, artist: String, album: String, art: android.graphics.Bitmap?) {
        val ms = ensureMediaSession() ?: return
        try {
            val meta = MediaMetadata.Builder()
                .putString(MediaMetadata.METADATA_KEY_TITLE, title)
                .putString(MediaMetadata.METADATA_KEY_ARTIST, artist)
                .putString(MediaMetadata.METADATA_KEY_ALBUM, album)
            val d = duration()
            if (d > 0L) meta.putLong(MediaMetadata.METADATA_KEY_DURATION, d)
            if (art != null && !art.isRecycled) {
                meta.putBitmap(MediaMetadata.METADATA_KEY_ALBUM_ART, art)
                meta.putBitmap(MediaMetadata.METADATA_KEY_ART, art)
            }
            ms.setMetadata(meta.build())
            var actions = PlaybackState.ACTION_PLAY or PlaybackState.ACTION_PAUSE or PlaybackState.ACTION_PLAY_PAUSE or
                PlaybackState.ACTION_SEEK_TO or PlaybackState.ACTION_STOP or PlaybackState.ACTION_SKIP_TO_PREVIOUS
            if (hasNext()) actions = actions or PlaybackState.ACTION_SKIP_TO_NEXT
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) actions = actions or PlaybackState.ACTION_SET_PLAYBACK_SPEED
            val playing = _isPlaying.value
            ms.setPlaybackState(
                PlaybackState.Builder()
                    .setActions(actions)
                    .setState(
                        if (playing) PlaybackState.STATE_PLAYING else PlaybackState.STATE_PAUSED,
                        position().coerceAtLeast(0L),
                        if (playing) _speed.value else 0f,
                        SystemClock.elapsedRealtime()
                    )
                    .build()
            )
            if (!ms.isActive) ms.isActive = true
        } catch (_: Throwable) {}
    }

    private fun deactivateSession() {
        val ms = mediaSession ?: return
        try {
            ms.setPlaybackState(PlaybackState.Builder().setState(PlaybackState.STATE_STOPPED, 0L, 0f).build())
            ms.isActive = false
        } catch (_: Throwable) {}
    }

    private fun player(): MediaPlayer? = _session.value?.takeIf { !it.isClosed }?.mediaPlayer

    private fun applyVolume() {
        val v = if (ducked) 0.2f else 1f
        try { player()?.setVolume(v, v) } catch (_: Throwable) {}
    }

    fun isKnown(s: MediaPlaybackSession): Boolean = synchronized(known) { known.containsKey(s) }

    fun sessionForUri(uri: String): MediaPlaybackSession? {
        val s = _session.value ?: return null
        return if (!s.isClosed && s.sourceUri == uri) s else null
    }

    fun registerArchiveQueueItem(
        uri: String,
        title: String,
        pfd: ParcelFileDescriptor?,
        extensionHint: String
    ) {
        synchronized(pendingArchiveItems) {
            pendingArchiveItems.remove(uri)?.closeArchivePfd()
            pendingArchiveItems[uri] = QueueItem(uri, title, pfd, extensionHint)
        }
    }

    fun attach(s: MediaPlaybackSession, title: String) {
        if (_session.value === s) return
        synchronized(known) { if (known.containsKey(s)) return; known[s] = true }
        playAtJob?.cancel()
        playAtJob = null
        val previous = _session.value
        val q = _queue.value
        val pos = q.indexOfFirst { it.uri != null && it.uri == s.sourceUri }
        val archiveItem = s.sourceUri?.let { u -> synchronized(pendingArchiveItems) { pendingArchiveItems.remove(u) } }
        if (pos >= 0 && archiveItem == null) {
            _index.value = pos
        } else {
            val newItem = archiveItem ?: QueueItem(s.sourceUri, title)
            q.forEach { if (it.archivePfd !== newItem.archivePfd) it.closeArchivePfd() }
            _queue.value = listOf(newItem)
            _index.value = 0
        }
        synchronized(queueOwnerLock) { queueOwnerSession = s }
        switchTo(s, autoPlay = false)
        if (previous != null && previous !== s) closeQuietly(previous)
    }

    private fun closeQuietly(s: MediaPlaybackSession) {
        try { s.mediaPlayer.setOnCompletionListener(null) } catch (_: Throwable) {}
        try { s.close() } catch (_: Throwable) {}
    }

    private fun switchTo(s: MediaPlaybackSession, autoPlay: Boolean) {
        val wasPlaying = _isPlaying.value
        _isPlaying.value = false
        _session.value = s
        externalSubs.clear()
        embeddedSubs = emptyList()
        activeSubtitle = null
        subtitleJob?.cancel()
        embeddedJob?.cancel()
        tracksRevisionJob?.cancel()
        switchJob?.cancel()
        lastTracksPlaybackMode = null
        _subtitleText.value = null
        _subtitleCues.value = emptyList()
        _selectedAudio.value = -1
        _selectedText.value = -1
        userSelectedText = false
        _audioTracks.value = emptyList()
        _textTracks.value = emptyList()
        pendingAutoPlay = autoPlay
        switchJob = scope.launch {
            combine(s.isPrepared, s.playbackError) { prepared, err ->
                prepared || err != null
            }.first { readyOrErr -> readyOrErr || s.isClosed || _session.value !== s }
            if (_session.value !== s || s.isClosed) return@launch
            if (!s.isPrepared.value) {
                if (autoPlay && hasNext()) next(autoPlay = true)
                return@launch
            }
            try {
                s.mediaPlayer.setOnCompletionListener { main.post { onCompleted(s) } }
                s.mediaPlayer.setWakeMode(appContext, android.os.PowerManager.PARTIAL_WAKE_LOCK)
                s.setOnSpeedAdjustedListener { actual ->
                    if (_session.value === s && !s.isClosed && kotlin.math.abs(_speed.value - actual) > 0.01f) {
                        _speed.value = actual
                        notifyState()
                    }
                }
            } catch (_: Throwable) {}
            val am = appContext?.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
            s.setAudioQualitySpec(currentAudioQualitySpec, am)
            s.awaitPendingQualitySwitch()
            if (_session.value !== s || s.isClosed) return@launch
            refreshTracks()
            tracksRevisionJob = scope.launch {
                s.audioTracksRevision.collect {
                    if (_session.value === s && !s.isClosed) {
                        refreshTracks()
                        notifyState()
                    }
                }
            }
            embeddedJob = scope.launch {
                s.embeddedSubtitles.collect { list ->
                    if (_session.value === s && list !== embeddedSubs) {
                        embeddedSubs = list
                        refreshTracks()
                        if (!userSelectedText && _selectedText.value == -1) {
                            val forcedIdx = pickBestForcedSubtitleIndex(list)
                            if (forcedIdx >= 0) {
                                selectTextTrack(EMBEDDED_BASE - forcedIdx, userInitiated = false)
                            }
                        }
                    }
                }
            }
            applyVolume()
            if (pendingAutoPlay) play() else notifyState()
        }
        if (!autoPlay && wasPlaying) notifyState()
    }

    fun refreshTracks() {
        val s = _session.value?.takeIf { !it.isClosed } ?: return
        val audioRaw = ArrayList<TrackOption>()
        val text = ArrayList<TrackOption>()
        val mkvAudio = s.mkvAudioTracks
        if (s.isSoftwarePlayback) {
            val swTracks = s.softwareAudioTracks()
            val matchedMkv = matchSoftwareMkvAudio(swTracks, mkvAudio)
            swTracks.forEachIndexed { n, t ->
                val mkv = matchedMkv[n]
                val langCode = t.language ?: mkv?.language
                val trackName = t.label?.takeIf { it.isNotBlank() } ?: mkv?.name
                val ch = if (t.channelCount > 0) t.channelCount else (mkv?.channels ?: 0)
                val label = buildAudioTrackLabel(
                    ordinal = n + 1,
                    languageCode = langCode,
                    trackName = trackName,
                    channels = ch,
                    locale = displayLocale
                )
                audioRaw.add(TrackOption(t.id, label))
            }
        } else {
            val info = try { s.mediaPlayer.trackInfo } catch (_: Throwable) { null }
            val nativeEntries = ArrayList<Triple<Int, String?, Int>>()
            info?.forEachIndexed { i, ti ->
                if (ti.trackType == MediaPlayer.TrackInfo.MEDIA_TRACK_TYPE_AUDIO) {
                    val rawLang = try { ti.language } catch (_: Throwable) { null }?.takeIf { it.isNotBlank() && !it.equals("und", ignoreCase = true) }
                    val fmtCh = try {
                        val f = ti.format
                        if (f != null && f.containsKey(MediaFormat.KEY_CHANNEL_COUNT)) f.getInteger(MediaFormat.KEY_CHANNEL_COUNT) else 0
                    } catch (_: Throwable) { 0 }
                    nativeEntries.add(Triple(i, rawLang, fmtCh))
                }
            }
            val matchedMkv = matchNativeMkvAudio(nativeEntries.map { it.second to it.third }, mkvAudio)
            nativeEntries.forEachIndexed { idx, (trackId, rawLang, fmtCh) ->
                val mkv = matchedMkv[idx]
                val ch = if (fmtCh > 0) fmtCh else (mkv?.channels ?: 0)
                val label = buildAudioTrackLabel(
                    ordinal = idx + 1,
                    languageCode = rawLang ?: mkv?.language,
                    trackName = mkv?.name,
                    channels = ch,
                    locale = displayLocale
                )
                audioRaw.add(TrackOption(trackId, label))
            }
        }
        val audio = disambiguateTrackOptions(audioRaw)
        val embeddedRaw = ArrayList<TrackOption>()
        embeddedSubs.forEachIndexed { i, e ->
            val lang = e.language?.let { formatTrackLanguageName(it, displayLocale) }
            val baseLabel = when {
                lang == null -> e.label
                e.label.startsWith("#") || e.label.equals(lang, ignoreCase = true) -> lang
                else -> "${e.label} · $lang"
            }
            val finalLabel = if (e.isForced && !baseLabel.contains("forced", ignoreCase = true) && !baseLabel.contains("форс", ignoreCase = true)) {
                "$baseLabel (Forced)"
            } else {
                baseLabel
            }
            embeddedRaw.add(TrackOption(EMBEDDED_BASE - i, finalLabel))
        }
        text.addAll(disambiguateTrackOptions(embeddedRaw))
        externalSubs.forEachIndexed { i, (name, _) -> text.add(TrackOption(EXTERNAL_BASE - i, name, external = true)) }
        _audioTracks.value = audio
        _textTracks.value = text
        val modeChanged = lastTracksPlaybackMode != s.isSoftwarePlayback
        lastTracksPlaybackMode = s.isSoftwarePlayback
        if (modeChanged || _selectedAudio.value !in audio.map { it.id }) {
            _selectedAudio.value = if (s.isSoftwarePlayback) {
                s.selectedSoftwareAudioTrack()
            } else {
                try { s.mediaPlayer.getSelectedTrack(MediaPlayer.TrackInfo.MEDIA_TRACK_TYPE_AUDIO) } catch (_: Throwable) { audio.firstOrNull()?.id ?: -1 }
            }
        }
    }

    private fun pickBestForcedSubtitleIndex(list: List<EmbeddedSubtitle>): Int {
        val forcedIndices = list.indices.filter { list[it].isForced }
        if (forcedIndices.isEmpty()) return -1
        val appLang = normalizeLanguageCode(displayLocale.language)
        val matchingAppLang = forcedIndices.firstOrNull { idx ->
            val subLang = list[idx].language?.let { normalizeLanguageCode(it) }
            subLang != null && java.util.Locale.forLanguageTag(subLang).language.equals(appLang, ignoreCase = true)
        }
        return matchingAppLang ?: forcedIndices.first()
    }

    private val iso6392BTo2T = mapOf(
        "alb" to "sqi", "arm" to "hye", "baq" to "eus", "bur" to "mya",
        "chi" to "zho", "cze" to "ces", "dut" to "nld", "fre" to "fra",
        "geo" to "kat", "ger" to "deu", "gre" to "ell", "ice" to "isl",
        "mac" to "mkd", "mao" to "mri", "may" to "msa", "per" to "fas",
        "rum" to "ron", "slo" to "slk", "tib" to "bod", "wel" to "cym"
    )

    private val iso6392TTo1: Map<String, String> by lazy {
        val map = HashMap<String, String>(256)
        for (iso1 in java.util.Locale.getISOLanguages()) {
            val iso3 = try {
                java.util.Locale.forLanguageTag(iso1).isO3Language
            } catch (_: Throwable) {
                ""
            }
            if (iso3.length == 3) {
                map.putIfAbsent(iso3.lowercase(java.util.Locale.ROOT), iso1)
            }
        }
        map
    }

    internal fun normalizeLanguageCode(code: String): String {
        val trimmed = code.trim().replace('_', '-')
        if (trimmed.isEmpty()) return ""
        val sep = trimmed.indexOf('-')
        val base = (if (sep >= 0) trimmed.substring(0, sep) else trimmed).lowercase(java.util.Locale.ROOT)
        val iso2T = iso6392BTo2T[base] ?: base
        val canonical = iso6392TTo1[iso2T] ?: iso2T
        return if (sep >= 0) canonical + trimmed.substring(sep) else canonical
    }

    internal fun formatTrackLanguageName(code: String, locale: java.util.Locale = displayLocale): String {
        val normalized = normalizeLanguageCode(code)
        if (normalized.isEmpty()) return code
        val parsed = java.util.Locale.forLanguageTag(normalized)
        val display = parsed.getDisplayLanguage(locale)
            .takeIf { it.isNotBlank() && !it.equals(normalized, ignoreCase = true) }
            ?: try {
                java.util.Locale.Builder().setLanguage(normalized.substringBefore('-')).build().getDisplayLanguage(locale)
            } catch (_: Throwable) {
                ""
            }
        val chosen = display.ifEmpty { code }
        return chosen.replaceFirstChar { ch -> if (ch.isLowerCase()) ch.titlecase(locale) else ch.toString() }
    }

    internal fun buildAudioTrackLabel(
        ordinal: Int,
        languageCode: String?,
        trackName: String?,
        channels: Int,
        locale: java.util.Locale = displayLocale
    ): String {
        val lang = languageCode?.takeIf { it.isNotBlank() && !it.equals("und", ignoreCase = true) }
            ?.let { formatTrackLanguageName(it, locale) }
        val cleanName = trackName?.trim()?.takeIf { it.isNotEmpty() }
        val base = when {
            lang != null && cleanName != null -> {
                if (cleanName.contains(lang, ignoreCase = true)) cleanName else "$lang · $cleanName"
            }
            cleanName != null -> cleanName
            lang != null -> lang
            else -> "#$ordinal"
        }
        val chTag = when (channels) {
            1 -> "1.0"
            2 -> "2.0"
            6 -> "5.1"
            8 -> "7.1"
            in 3..16 -> "${channels}ch"
            else -> null
        }
        return if (chTag != null && !base.contains(chTag, ignoreCase = true)) "$base ($chTag)" else base
    }

    internal fun languagesCompatible(a: String?, b: String?): Boolean {
        val na = a?.takeIf { it.isNotBlank() && !it.equals("und", ignoreCase = true) }
            ?.let(::normalizeLanguageCode)?.substringBefore('-')
        val nb = b?.takeIf { it.isNotBlank() && !it.equals("und", ignoreCase = true) }
            ?.let(::normalizeLanguageCode)?.substringBefore('-')
        if (na.isNullOrEmpty() || nb.isNullOrEmpty()) return true
        return java.util.Locale.forLanguageTag(na).language.equals(
            java.util.Locale.forLanguageTag(nb).language,
            ignoreCase = true
        )
    }

    internal fun matchSoftwareMkvAudio(
        tracks: List<SoftwareAudioTrack>,
        mkvAudio: List<MatroskaSubtitleExtractor.AudioTrackMeta>
    ): List<MatroskaSubtitleExtractor.AudioTrackMeta?> {
        if (mkvAudio.isEmpty()) return List(tracks.size) { null }
        return tracks.mapIndexed { idx, t ->
            val candidate = if (t.containerAudioOrdinal >= 0) {
                mkvAudio.getOrNull(t.containerAudioOrdinal)
            } else if (mkvAudio.size == tracks.size) {
                mkvAudio.getOrNull(idx)
            } else {
                null
            }
            if (candidate != null && languagesCompatible(t.language, candidate.language)) candidate else null
        }
    }

    internal fun matchNativeMkvAudio(
        nativeTracks: List<Pair<String?, Int>>,
        mkvAudio: List<MatroskaSubtitleExtractor.AudioTrackMeta>
    ): List<MatroskaSubtitleExtractor.AudioTrackMeta?> {
        if (mkvAudio.isEmpty()) return List(nativeTracks.size) { null }
        if (mkvAudio.size == nativeTracks.size) {
            return nativeTracks.mapIndexed { idx, (rawLang, _) ->
                val candidate = mkvAudio[idx]
                if (languagesCompatible(rawLang, candidate.language)) candidate else null
            }
        }
        var cursor = 0
        return nativeTracks.map { (rawLang, fmtCh) ->
            if (rawLang == null) {
                null
            } else {
                var exactMatch = -1
                var langOnlyMatch = -1
                for (m in cursor until mkvAudio.size) {
                    val meta = mkvAudio[m]
                    if (meta.language != null && languagesCompatible(rawLang, meta.language)) {
                        if (langOnlyMatch < 0) langOnlyMatch = m
                        if (fmtCh > 0 && (meta.channels == fmtCh || meta.channels == 0)) {
                            exactMatch = m
                            break
                        }
                    }
                }
                val chosen = if (exactMatch >= 0) exactMatch else langOnlyMatch
                if (chosen >= 0) {
                    cursor = chosen + 1
                    mkvAudio[chosen]
                } else {
                    null
                }
            }
        }
    }

    internal fun disambiguateTrackOptions(options: List<TrackOption>): List<TrackOption> {
        val counts = HashMap<String, Int>()
        for (opt in options) counts[opt.label] = (counts[opt.label] ?: 0) + 1
        if (counts.values.all { it <= 1 }) return options
        val seen = HashMap<String, Int>()
        return options.map { opt ->
            if ((counts[opt.label] ?: 0) > 1) {
                val n = (seen[opt.label] ?: 0) + 1
                seen[opt.label] = n
                opt.copy(label = "${opt.label} #$n")
            } else {
                opt
            }
        }
    }

    fun selectAudioTrack(id: Int) {
        val s = _session.value?.takeIf { !it.isClosed } ?: return
        if (s.isSoftwarePlayback) {
            s.selectSoftwareAudioTrack(id)
            _selectedAudio.value = s.selectedSoftwareAudioTrack()
            return
        }
        val mp = s.mediaPlayer
        val wasPlaying = _isPlaying.value
        val pos = try { mp.currentPosition } catch (_: Throwable) { 0 }
        try {
            mp.selectTrack(id)
            _selectedAudio.value = id
            mp.seekTo(pos.toLong(), MediaPlayer.SEEK_CLOSEST)
            if (wasPlaying) applySpeed()
            updateSubtitleNow(pos.toLong())
        } catch (_: Throwable) {}
    }

    fun selectTextTrack(id: Int, userInitiated: Boolean = true) {
        if (userInitiated) userSelectedText = true
        subtitleJob?.cancel()
        subtitleJob = null
        _subtitleText.value = null
        _subtitleCues.value = emptyList()
        activeSubtitle = when {
            id <= EMBEDDED_BASE -> embeddedSubs.getOrNull(EMBEDDED_BASE - id)?.track
            id <= EXTERNAL_BASE -> externalSubs.getOrNull(EXTERNAL_BASE - id)?.second
            else -> null
        }
        _selectedText.value = if (activeSubtitle != null) id else -1
        startExternalSubtitles()
    }

    private fun updateSubtitleNow(overridePosMs: Long? = null) {
        val track = activeSubtitle
        if (track == null) {
            _subtitleCues.value = emptyList()
            _subtitleText.value = null
            return
        }
        val mp = player() ?: return
        val p = overridePosMs ?: try { mp.currentPosition.toLong() } catch (_: Throwable) { 0L }
        val cues = track.activeCuesAt(p)
        _subtitleCues.value = cues
        _subtitleText.value = cues
            .filter { !it.isGraphical && it.text.isNotBlank() }
            .joinToString("\n") { it.text }
            .takeIf { it.isNotEmpty() }
    }

    private fun startExternalSubtitles() {
        subtitleJob?.cancel()
        subtitleJob = null
        if (activeSubtitle == null) return
        updateSubtitleNow()
        if (!_isPlaying.value) return
        subtitleJob = scope.launch {
            while (isActive && _isPlaying.value && activeSubtitle != null) {
                updateSubtitleNow()
                delay(100)
            }
        }
    }

    fun loadSubtitles(uri: Uri, onResult: (Boolean) -> Unit = {}) {
        val ctx = appContext ?: run {
            onResult(false)
            return
        }
        val targetSession = _session.value ?: run {
            onResult(false)
            return
        }
        scope.launch {
            val parsed: Pair<String, SubtitleTrack>? = withContext(Dispatchers.IO) {
                val name = displayName(ctx, uri) ?: uri.lastPathSegment ?: "subtitles"
                val bridge = IsolatedMediaBridgeRegistry.bridge
                var isolatedHandled = false
                val isolatedTrack = if (bridge != null) {
                    try {
                        ctx.contentResolver.openFileDescriptor(uri, "r")?.use { pfd ->
                            val encoded = bridge.parseExternalSubtitles(pfd.fileDescriptor, name)
                            if (encoded != null) {
                                isolatedHandled = true
                                if (encoded.isEmpty()) {
                                    null
                                } else {
                                    SubtitleTrackCodec.decode(encoded).firstOrNull()?.track
                                }
                            } else {
                                null
                            }
                        }
                    } catch (_: Exception) {
                        null
                    }
                } else {
                    null
                }
                if (isolatedTrack != null) {
                    return@withContext name to isolatedTrack
                }
                if (isolatedHandled) {
                    return@withContext null
                }
                val bytes = try {
                    ctx.contentResolver.openInputStream(uri)?.use { input ->
                        val buf = java.io.ByteArrayOutputStream()
                        val chunk = ByteArray(16384)
                        var total = 0
                        while (true) {
                            val r = input.read(chunk)
                            if (r <= 0) break
                            total += r
                            if (total > 16 * 1024 * 1024) return@withContext null
                            buf.write(chunk, 0, r)
                        }
                        buf.toByteArray()
                    }
                } catch (_: Exception) {
                    null
                } ?: return@withContext null
                val localTrack = SubtitleTrackParser.parse(bytes, name) ?: return@withContext null
                name to localTrack
            }
            if (parsed == null || _session.value !== targetSession || targetSession.isClosed) {
                onResult(false)
                return@launch
            }
            externalSubs.add(parsed)
            refreshTracks()
            selectTextTrack(EXTERNAL_BASE - (externalSubs.size - 1), userInitiated = true)
            onResult(true)
        }
    }

    private fun displayName(ctx: Context, uri: Uri): String? = try {
        ctx.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
            if (c.moveToFirst()) c.getString(0) else null
        }
    } catch (_: Throwable) { null }

    private fun requestFocus(): Boolean {
        val am = appContext?.getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return true
        val video = _session.value?.hasVideo == true
        val req = if (focusRequest != null && focusHasVideo == video) {
            focusRequest!!
        } else {
            focusRequest?.let { try { am.abandonAudioFocusRequest(it) } catch (_: Throwable) {} }
            AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
                .setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_MEDIA)
                        .setContentType(if (video) AudioAttributes.CONTENT_TYPE_MOVIE else AudioAttributes.CONTENT_TYPE_MUSIC)
                        .build()
                )
                .setWillPauseWhenDucked(false)
                .setOnAudioFocusChangeListener(focusListener, main)
                .build()
                .also {
                    focusRequest = it
                    focusHasVideo = video
                }
        }
        return am.requestAudioFocus(req) == AudioManager.AUDIOFOCUS_REQUEST_GRANTED
    }

    private fun abandonFocus() {
        val am = appContext?.getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return
        focusRequest?.let { try { am.abandonAudioFocusRequest(it) } catch (_: Throwable) {} }
        focusHasVideo = null
    }

    private fun setNoisyReceiver(on: Boolean) {
        val ctx = appContext ?: return
        if (on && !noisyRegistered) {
            try {
                ContextCompat.registerReceiver(
                    ctx,
                    noisyReceiver,
                    IntentFilter(AudioManager.ACTION_AUDIO_BECOMING_NOISY),
                    ContextCompat.RECEIVER_NOT_EXPORTED
                )
                noisyRegistered = true
            } catch (_: Throwable) {}
        } else if (!on && noisyRegistered) {
            try { ctx.unregisterReceiver(noisyReceiver) } catch (_: Throwable) {}
            noisyRegistered = false
        }
    }

    fun play() {
        val s = _session.value ?: return
        if (s.isClosed) return
        if (!s.isPrepared.value) { pendingAutoPlay = true; return }
        pendingAutoPlay = false
        if (!requestFocus()) return
        try {
            val mp = s.mediaPlayer
            if (mp.currentPosition >= mp.duration - 50 && mp.duration > 0) mp.seekTo(0)
            mp.start()
            applySpeed()
            _isPlaying.value = true
        } catch (_: Throwable) {
            _isPlaying.value = false
        }
        setNoisyReceiver(_isPlaying.value)
        if (activeSubtitle != null) startExternalSubtitles()
        notifyState()
    }

    fun pause(abandonFocus: Boolean = true) {
        try { player()?.takeIf { it.isPlaying }?.pause() } catch (_: Throwable) {}
        _isPlaying.value = false
        pendingAutoPlay = false
        subtitleJob?.cancel()
        subtitleJob = null
        updateSubtitleNow()
        setNoisyReceiver(false)
        if (abandonFocus) {
            resumeAfterTransientLoss = false
            ducked = false
            abandonFocus()
        }
        notifyState()
    }

    fun toggle() = if (_isPlaying.value) pause() else play()

    fun seekTo(ms: Long) {
        val safeMs = ms.coerceIn(0L, Int.MAX_VALUE.toLong())
        try { player()?.seekTo(safeMs.toInt()) } catch (_: Throwable) {}
        _seekRevision.value++
        updateSubtitleNow(safeMs)
        notifyState()
    }

    fun position(): Long = try { player()?.currentPosition?.toLong() ?: 0L } catch (_: Throwable) { 0L }

    fun duration(): Long = try { player()?.duration?.toLong()?.coerceAtLeast(0L) ?: 0L } catch (_: Throwable) { 0L }

    fun setSpeed(value: Float) {
        _speed.value = value.coerceIn(0.25f, 4f)
        if (_isPlaying.value) applySpeed()
        notifyState()
    }

    private fun applySpeed() {
        val mp = player() ?: return
        val target = _speed.value
        try {
            val current = try { mp.playbackParams.speed } catch (_: Throwable) { 1f }
            if (current != target) {
                mp.playbackParams = (try { mp.playbackParams } catch (_: Throwable) { PlaybackParams() }).setSpeed(target)
            }
            val actual = try { mp.playbackParams.speed } catch (_: Throwable) { target }
            if (actual > 0f && kotlin.math.abs(actual - target) > 0.01f) {
                _speed.value = actual
            }
        } catch (_: Throwable) {
            val actual = try { mp.playbackParams.speed } catch (_: Throwable) { 1f }
            if (actual > 0f) _speed.value = actual
        }
    }

    private fun onCompleted(s: MediaPlaybackSession) {
        if (_session.value !== s) return
        if (hasNext()) {
            next(autoPlay = true)
        } else {
            pendingAutoPlay = false
            subtitleJob?.cancel()
            subtitleJob = null
            _subtitleText.value = null
            _subtitleCues.value = emptyList()
            _isPlaying.value = false
            setNoisyReceiver(false)
            abandonFocus()
            notifyState()
        }
    }

    fun hasNext(): Boolean = _index.value < _queue.value.size - 1
    fun hasPrevious(): Boolean = _index.value > 0

    fun next(autoPlay: Boolean = _isPlaying.value) {
        if (hasNext()) playAt(_index.value + 1, autoPlay)
    }

    fun previous() {
        if (position() > 3000 || !hasPrevious()) {
            seekTo(0)
        } else {
            playAt(_index.value - 1, _isPlaying.value)
        }
    }

    fun playAt(i: Int, autoPlay: Boolean = true) {
        val item = _queue.value.getOrNull(i) ?: return
        val uri = item.uri
        val archivePfd = item.archivePfd
        if (uri == null && archivePfd == null) return
        val ctx = appContext ?: return
        playAtJob?.cancel()
        playAtJob = scope.launch {
            var created: MediaPlaybackSession? = null
            try {
                val opened = withContext(Dispatchers.IO) {
                    var s: MediaPlaybackSession? = null
                    try {
                        s = if (archivePfd != null) {
                            MediaEngineImpl().createSession(archivePfd.fileDescriptor, item.archiveExt) as? MediaPlaybackSession
                        } else {
                            val parsedUri = uri!!.toUri()
                            val resolver = DocumentIntentResolver(ctx)
                            val pfd = resolver.openSeekableDescriptor(
                                uri = parsedUri,
                                virtualDupProvider = { null },
                                bufferingErrorPrefix = "Failed to open media",
                                onBufferingProgress = {}
                            )
                            pfd?.use { descriptor ->
                                val ext = resolver.extractExtensionFromFileName(item.title)
                                    .ifEmpty { resolver.extractExtension(parsedUri) }
                                MediaEngineImpl().createSession(descriptor.fileDescriptor, ext) as? MediaPlaybackSession
                            }
                        }
                        if (!isActive && s != null) {
                            closeQuietly(s)
                            null
                        } else {
                            s
                        }
                    } catch (ce: CancellationException) {
                        s?.let { closeQuietly(it) }
                        throw ce
                    } catch (_: Exception) {
                        s?.let { closeQuietly(it) }
                        null
                    }
                }
                created = opened
                if (!isActive || created == null) {
                    created?.let { closeQuietly(it) }
                    return@launch
                }
                val liveIdx = _queue.value.indexOfFirst { it === item }
                if (liveIdx < 0) {
                    closeQuietly(created)
                    created = null
                    return@launch
                }
                created.sourceUri = uri
                synchronized(known) { known[created] = true }
                val previous = _session.value
                try { previous?.mediaPlayer?.takeIf { it.isPlaying }?.pause() } catch (_: Exception) {}
                _index.value = liveIdx
                switchTo(created, autoPlay)
                created = null
                if (previous != null) closeQuietly(previous)
            } catch (ce: CancellationException) {
                created?.let { withContext(NonCancellable) { closeQuietly(it) } }
                throw ce
            }
        }
    }

    fun addToQueue(uris: List<Uri>) {
        val ctx = appContext ?: return
        val items = uris.map { u ->
            try { ctx.contentResolver.takePersistableUriPermission(u, Intent.FLAG_GRANT_READ_URI_PERMISSION) } catch (_: Throwable) {}
            QueueItem(u.toString(), displayName(ctx, u) ?: u.lastPathSegment ?: u.toString())
        }
        if (items.isEmpty()) return
        _queue.value = _queue.value + items
        notifyState()
    }

    fun removeFromQueue(i: Int) {
        val q = _queue.value
        if (i !in q.indices || i == _index.value) return
        q[i].closeArchivePfd()
        _queue.value = q.filterIndexed { k, _ -> k != i }
        if (i < _index.value) _index.value = _index.value - 1
        notifyState()
    }

    fun moveInQueue(from: Int, to: Int) {
        val q = _queue.value.toMutableList()
        if (from !in q.indices || to !in q.indices) return
        val item = q.removeAt(from)
        q.add(to, item)
        val cur = _index.value
        _index.value = when (cur) {
            from -> to
            in (minOf(from, to)..maxOf(from, to)) -> if (from < to) cur - 1 else cur + 1
            else -> cur
        }
        _queue.value = q
        notifyState()
    }

    fun releaseFromUi(s: MediaPlaybackSession, keepPlaying: Boolean = !s.hasVideo): Boolean {
        val current = _session.value
        val owner = synchronized(queueOwnerLock) { queueOwnerSession }
        val ownsCurrent = current === s || (owner === s && current != null)
        if (!ownsCurrent) return false
        val target = current
        val shouldKeep = keepPlaying && !target.hasVideo && _isPlaying.value
        if (shouldKeep) return true
        if (Looper.myLooper() == Looper.getMainLooper()) {
            stopIfCurrentIs(target)
        } else {
            runOnMain {
                val live = _session.value
                val liveOwner = synchronized(queueOwnerLock) { queueOwnerSession }
                if (live === target || (liveOwner === s && live != null)) {
                    val liveKeep = keepPlaying && !live.hasVideo && _isPlaying.value
                    if (!liveKeep) stopIfCurrentIs(live)
                }
            }
        }
        return true
    }

    private fun stopIfCurrentIs(expected: MediaPlaybackSession?) {
        if (expected != null && _session.value !== expected) return
        stopOnMain()
    }

    fun stop() {
        runOnMain { stopOnMain() }
    }

    private fun stopOnMain() {
        val s = _session.value
        _session.value = null
        synchronized(queueOwnerLock) { queueOwnerSession = null }
        externalLaunchOwned = false
        lastTracksPlaybackMode = null
        switchJob?.cancel()
        switchJob = null
        playAtJob?.cancel()
        playAtJob = null
        tracksRevisionJob?.cancel()
        tracksRevisionJob = null
        try { s?.mediaPlayer?.takeIf { it.isPlaying }?.pause() } catch (_: Throwable) {}
        _isPlaying.value = false
        pendingAutoPlay = false
        ducked = false
        setNoisyReceiver(false)
        resumeAfterTransientLoss = false
        abandonFocus()
        subtitleJob?.cancel()
        subtitleJob = null
        embeddedJob?.cancel()
        embeddedJob = null
        activeSubtitle = null
        externalSubs.clear()
        embeddedSubs = emptyList()
        userSelectedText = false
        _queue.value.forEach { it.closeArchivePfd() }
        synchronized(pendingArchiveItems) {
            pendingArchiveItems.values.forEach { it.closeArchivePfd() }
            pendingArchiveItems.clear()
        }
        _queue.value = emptyList()
        _index.value = 0
        _selectedAudio.value = -1
        _selectedText.value = -1
        _audioTracks.value = emptyList()
        _textTracks.value = emptyList()
        _subtitleText.value = null
        _subtitleCues.value = emptyList()
        if (s != null) closeQuietly(s)
        deactivateSession()
        appContext?.let { MediaPlaybackNotificationService.stopService(it) }
    }

    fun notifyState() {
        val ctx = appContext ?: return
        val s = _session.value ?: return
        if (s.isClosed) return
        val meta = metadataProvider?.invoke(s) ?: Triple(s.trackTitle, s.trackArtist, "")
        val title = _queue.value.getOrNull(_index.value)?.title?.takeIf { !s.hasEmbeddedTitle } ?: meta.first
        publishSession(title, meta.second, meta.third, s.albumArt)
        MediaPlaybackNotificationService.updateNotification(
            context = ctx,
            title = title,
            artist = meta.second,
            audioInfo = meta.third,
            isPlaying = _isPlaying.value,
            positionMs = position(),
            durationMs = duration(),
            speed = _speed.value,
            hasNext = hasNext(),
            hasPrevious = hasPrevious() || position() > 0,
            art = s.albumArt
        )
    }
}
