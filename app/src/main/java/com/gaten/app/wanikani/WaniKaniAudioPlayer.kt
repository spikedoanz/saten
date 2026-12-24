/*
 * Gaten
 * Copyright (C) 2026 Anurag Raut
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package com.gaten.app.wanikani

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.media.MediaPlayer
import android.os.Handler
import android.os.Looper
import java.io.File

/** What asking to play a word's recording answered. */
internal sealed interface WaniKaniPlayback {
    /** The recording was found (cached or just downloaded) and handed to the player. */
    data object Playing : WaniKaniPlayback

    /** The subject has no recording Gaten can play. */
    data object NoAudio : WaniKaniPlayback

    data class Failed(val failure: WaniKaniFailure) : WaniKaniPlayback
}

/**
 * Plays a vocabulary word's recording: the one [selectAudio] chooses for the reader's voice, fetched
 * once through [WaniKaniApi.getAudio] (no token, allow-listed host, no redirects) and kept in a
 * [WaniKaniAudioCache], then played with the platform's `MediaPlayer` - no player library.
 *
 * It plays as short spoken content under a transient, ducking audio focus request and gives focus
 * back the moment the clip ends or [stop] is called, so whatever else was playing resumes by itself.
 * That is also why it does not touch [com.gaten.app.media.MediaPauser]: that pauses *other* apps'
 * sessions for the lookup overlay and resumes only what it paused, and a clip of ours is never one of
 * those sessions. One clip at a time - a new one replaces the one still playing - and the screen
 * calls [stop] when the app leaves the foreground.
 */
internal class WaniKaniAudioPlayer(
    context: Context,
    private val api: WaniKaniApi = WaniKaniApi()
) {
    private val app = context.applicationContext
    private val cache = WaniKaniAudioCache(WaniKaniRepository.audioDir(app))
    private val main = Handler(Looper.getMainLooper())
    private val audioManager = app.getSystemService(Context.AUDIO_SERVICE) as AudioManager

    // Touched on the main thread only.
    private var player: MediaPlayer? = null
    private var focus: AudioFocusRequest? = null

    suspend fun play(
        audios: List<WaniKaniAudio>,
        voice: WaniKaniVoice,
        subjectId: Int,
        reading: String?
    ): WaniKaniPlayback {
        val chosen = selectAudio(audios, voice, subjectId, reading) ?: return WaniKaniPlayback.NoAudio
        val file = cache.get(chosen.url) ?: when (val fetched = api.getAudio(chosen.url)) {
            is WaniKaniAudioFetch.Bytes -> cache.put(chosen.url, fetched.bytes)
                ?: return WaniKaniPlayback.Failed(WaniKaniFailure.STORAGE)
            is WaniKaniAudioFetch.Failed -> return WaniKaniPlayback.Failed(fetched.failure)
        }
        main.post { start(file) }
        return WaniKaniPlayback.Playing
    }

    /** Stops the clip that is playing, if any, and gives audio focus back. */
    fun stop() {
        main.post { release() }
    }

    private fun start(file: File) {
        release()
        try {
            val request = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK)
                .setAudioAttributes(ATTRIBUTES)
                .setOnAudioFocusChangeListener { change ->
                    if (change == AudioManager.AUDIOFOCUS_LOSS) release()
                }
                .build()
            if (audioManager.requestAudioFocus(request) != AudioManager.AUDIOFOCUS_REQUEST_GRANTED) return
            focus = request
            val next = MediaPlayer()
            player = next
            next.setAudioAttributes(ATTRIBUTES)
            next.setDataSource(file.path)
            next.setOnCompletionListener { release() }
            next.setOnErrorListener { _, _, _ ->
                release()
                true
            }
            next.setOnPreparedListener { it.start() }
            next.prepareAsync()
        } catch (e: Exception) {
            // A recording that cannot be played is a recording that is not played: never a crash.
            release()
        }
    }

    private fun release() {
        player?.let {
            try {
                it.release()
            } catch (e: Exception) {
                // Already released.
            }
        }
        player = null
        focus?.let { audioManager.abandonAudioFocusRequest(it) }
        focus = null
    }

    private companion object {
        val ATTRIBUTES: AudioAttributes = AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_MEDIA)
            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
            .build()
    }
}
