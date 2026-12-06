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

import android.media.AudioTrack

internal class SwClock(
    startUs: Long,
    initialSpeed: Float,
    private val nanoTimeProvider: () -> Long = System::nanoTime
) {
    private val clockLock = Any()
    private var anchorUs = startUs
    private var anchorNs = nanoTimeProvider()
    private var speed = initialSpeed.coerceIn(0.25f, 4f)
    private var track: AudioTrack? = null
    private var trackRate = 0
    private var trackBaseUs = 0L
    private var trackHeadAnchorFrames = 0L
    private var lastTrackUs = Long.MIN_VALUE
    private var waitingForAudio = false

    fun setWaitingForAudio(waiting: Boolean) {
        synchronized(clockLock) {
            waitingForAudio = waiting
            anchorNs = nanoTimeProvider()
        }
    }

    fun updateSpeed(newSpeed: Float) {
        val clamped = newSpeed.coerceIn(0.25f, 4f)
        synchronized(clockLock) {
            val now = nowUsLocked()
            anchorUs = now
            anchorNs = nanoTimeProvider()
            val t = track
            if (t != null) {
                trackBaseUs = now
                lastTrackUs = now
                trackHeadAnchorFrames = try { t.playbackHeadPosition.toLong() and 0xFFFFFFFFL } catch (_: Throwable) { 0L }
            }
            speed = clamped
        }
    }

    fun currentSpeed(): Float = synchronized(clockLock) { speed }

    fun attachAudio(t: AudioTrack, rate: Int, baseUs: Long) {
        synchronized(clockLock) {
            track = t
            trackRate = rate
            trackBaseUs = baseUs
            trackHeadAnchorFrames = try { t.playbackHeadPosition.toLong() and 0xFFFFFFFFL } catch (_: Throwable) { 0L }
            lastTrackUs = baseUs
            waitingForAudio = false
            anchorUs = baseUs
            anchorNs = nanoTimeProvider()
        }
    }

    fun detachAudio(t: AudioTrack?) {
        synchronized(clockLock) {
            if (t != null && track !== t) return
            val now = nowUsLocked()
            track = null
            trackHeadAnchorFrames = 0L
            waitingForAudio = false
            anchorUs = now
            anchorNs = nanoTimeProvider()
        }
    }

    fun nowUs(): Long = synchronized(clockLock) { nowUsLocked() }

    private fun nowUsLocked(): Long {
        val t = track
        if (t != null && trackRate > 0) {
            val frames = try { t.playbackHeadPosition.toLong() and 0xFFFFFFFFL } catch (_: Throwable) { trackHeadAnchorFrames }
            val deltaFrames = (frames - trackHeadAnchorFrames).coerceAtLeast(0L)
            val v = maxOf(trackBaseUs + deltaFrames * 1_000_000L / trackRate, lastTrackUs)
            lastTrackUs = v
            return v
        }
        if (waitingForAudio) return anchorUs
        return anchorUs + ((nanoTimeProvider() - anchorNs) / 1000.0 * speed).toLong()
    }
}
