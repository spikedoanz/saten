/*
 * Saten
 * Copyright (C) 2026 Anurag Raut
 * Portions derived from CircleToSearch, Copyright (C) 2025 AKS-Labs
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package com.saten.app.media

import android.content.ComponentName
import android.content.Context
import android.media.AudioManager
import android.media.session.MediaController
import android.media.session.MediaSessionManager
import android.media.session.PlaybackState
import android.util.Log
import android.view.KeyEvent
import androidx.core.app.NotificationManagerCompat
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

private const val TAG = "Saten"
private const val PauseVerifyDelayMs = 400L

/**
 * True when the user has granted Saten notification-listener access in system settings.
 *
 * That grant is what lets [MediaPauser] see the active media sessions; it is the same switch the
 * app offers on its home screen.
 */
fun hasNotificationAccess(context: Context): Boolean =
    NotificationManagerCompat.getEnabledListenerPackages(context).contains(context.packageName)

/**
 * The state half of [PlaybackState], read once per session and kept instead of the controller's live
 * state: it is what [MediaPauser] decides on and what it restores by, so the decision and the restore
 * can never disagree. Android-free so the state machine can be unit-tested.
 */
internal data class MediaPlayback(val state: Int, val speed: Float)

/**
 * One media session, as far as pausing and resuming are concerned.
 *
 * [playbackState] must be read fresh and may throw: the session's process can be gone between the
 * moment the platform listed it and the moment it is used.
 */
internal interface MediaSessionHandle {
    val packageName: String
    val playbackState: MediaPlayback?
    fun pause()
    fun play()
}

/**
 * The platform's active-session list. [active] throws [SecurityException] when notification-listener
 * access is missing or was revoked.
 */
internal interface MediaSessions {
    fun active(): List<MediaSessionHandle>
}

/** The media-button fallback used when no session can be paused: one key press (a DOWN and an UP). */
internal interface MediaKeys {
    fun dispatch(keyCode: Int)
    fun isMusicActive(): Boolean
}

/**
 * Pauses the media playing behind the lookup overlay, and resumes exactly that playback after.
 *
 * The overlay paints a frozen screenshot in a window that never touches the activity stack, so the
 * app behind keeps playing — a video advancing under a still picture is what this exists to stop.
 * The overlay draws the media pause and the media play, so the two are always paired.
 *
 * **The rule, with or without notification access: only playback that was actually playing is
 * recorded for resume, and only that is played back.** Media the user had paused, or silence, is left
 * alone on both sides.
 *
 * Pausing is by media session ([MediaSessions.active]), which needs the notification-listener access
 * [hasNotificationAccess] reports; only sessions that are actually playing are touched. A later
 * [pause] while this cycle already holds a pause still stops whatever is playing now — a video the
 * user restarted while captions stayed paused — and records each session/package once, so one
 * [resume] plays everything back once. Resume plays back only the sessions this instance paused, and
 * only when they were playing at the time, so a session the user had paused themselves is never
 * started.
 *
 * A player can accept a transport pause and keep playing (a stale session, or sessionless playback).
 * A delayed check re-reads the sessions that pause sent to; if any is still playing while
 * `isMusicActive` is true, one media pause key is sent as a fallback. The check is dropped when the
 * resume cycle moves on or [resume] cancels it, so it cannot stop playback after the overlay closes.
 *
 * The media key fallback obeys the same record rule: when no listed session is playing and one is
 * paused or stopped, the pause key is still sent when `isMusicActive` says something is playing
 * (that may be a sessionless player the session list cannot see), but it is not recorded for resume
 * — sending the play key later would start the session the user had paused. With a plain key-event
 * pause (no access, or no paused session at all), the pause is recorded once and [resume] sends the
 * matching play key.
 *
 * **A pause survives automatic dismissal.** [pause] is called the moment the frozen frame is on screen,
 * so from that instant the lookup has asked for the pause and nothing that later ends the lookup
 * un-asks it: [discard] — the path every automatic dismissal takes — drops the record of what to play
 * back, leaving the media paused for whatever took the screen, and [pauseNow] runs to completion even
 * when the lookup it belonged to is already gone. A newer lookup supersedes a pending pause, and
 * a resume — the user closing the overlay — cancels it (and the delayed fallback check), so an old
 * task cannot stop playback after the new lookup closes. [release] tears the worker thread down,
 * dropping anything still queued with it.
 *
 * Without that access the session list is unavailable, so [pause] falls back to dispatching a media
 * pause key event, and only when `AudioManager.isMusicActive` says something is playing; [resume]
 * sends a media play one only if that pause key was sent. `AudioManager.dispatchMediaKeyEvent` is public
 * API (since API 19) with no permission requirement — not annotated `@RequiresPermission` in the
 * SDK, and the platform's `MediaSessionService.dispatchMediaKeyEvent` enforces none — so a plain
 * app can send the same key the hardware button would.
 *
 * A lookup can also end without the user asking: the screen goes off, a call arrives, the overlay
 * loses its window. Those go through [discard] instead of [resume] — nothing is played back, and
 * every trace of the pause is dropped, so a later lookup can never resume a call or a session it did
 * not pause.
 *
 * Work runs on a private thread: the session list is a binder call and the overlay shows on the main
 * thread. Both calls share one executor, so a queued resume always runs before a later pause.
 *
 * [hasAccess], [sessions] and [audio] are the platform seams, so the state machine below is testable
 * without a device; [MediaPauser] itself builds the real ones.
 */
class MediaPauser internal constructor(
    private val hasAccess: () -> Boolean,
    private val sessions: MediaSessions,
    private val audio: MediaKeys,
    private val executor: ScheduledExecutorService = Executors.newSingleThreadScheduledExecutor()
) {

    constructor(context: Context) : this(
        hasAccess = { hasNotificationAccess(context) },
        sessions = AndroidMediaSessions(context),
        audio = AndroidMediaKeys(context)
    )

    /** The delayed pause, retained across [discard] so [pause] or [resume] can cancel it; caller-thread only. */
    private var pendingPause: ScheduledFuture<*>? = null

    /** The delayed post-pause check; cancelled when the pause cycle moves on or closes. */
    @Volatile
    private var pendingVerification: ScheduledFuture<*>? = null

    /**
     * The resume cycle's identity. [discard] and [release] move it on, so a resume that a manual
     * close already queued never plays after something took the screen — and so a pause that lands
     * after the lookup was abandoned records nothing that a later lookup could play back.
     */
    private val generation = AtomicLong(0L)

    /** Sessions [pause] stopped, with the playing state each was in, so [resume] restores those. */
    private val paused = mutableListOf<Pair<MediaSessionHandle, MediaPlayback>>()

    /** Set when [pause] had no session list and fell back to a media key event. */
    private var pausedByKeyEvent = false

    /**
     * Pauses the media playing now, remembering it for [resume]. Safe to call with nothing playing.
     *
     * The session lookup and the transport calls run on the private executor; nothing is reported
     * back. The lookup overlay already shows a frozen screenshot by the time this is called, so
     * nobody waits for the player to actually stop. [delayMs] holds the pause back on that executor,
     * off the caller's thread, so a busy main thread cannot hold it back further.
     *
     * The resume cycle this pause belongs to is taken **now**, not when the task finally runs: what
     * the pause records must be decided by the cycle that asked for it, not by whatever cycle happens
     * to be current by then. Calling this while a pause is already held still stops whatever is
     * playing now and adds it to the same record.
     */
    fun pause(delayMs: Long = 0) {
        // A new lookup owns the pending pause, including one left armed by discard().
        pendingPause?.cancel(false)
        val token = generation.get()
        val requestedNanos = System.nanoTime()
        pendingPause = executor.schedule(
            { pauseNow(token, requestedNanos) },
            delayMs,
            TimeUnit.MILLISECONDS
        )
    }

    /**
     * Plays back only what [pause] stopped. A no-op when nothing was paused; a pause still waiting
     * out its delay and the delayed fallback check are cancelled instead, so they cannot stop the
     * media after this.
     */
    fun resume() {
        val token = generation.get()
        pendingPause?.cancel(false)
        pendingPause = null
        pendingVerification?.cancel(false)
        pendingVerification = null
        executor.execute { resumeNow(token) }
    }

    /**
     * Gives up the lookup without playing anything back.
     *
     * A pause already armed still lands: what the frozen frame asked for stands, and stopping the
     * media for the call, the lock or the dialog that took the screen is what the reader hears
     * anyway when the pause had already been dispatched. What goes is the *record* — nothing will be
     * played back later, and a later lookup can never resume a player it did not pause. The resume
     * cycle moves on too, so a resume a manual close already queued cannot play after this.
     *
     * The armed task is deliberately left alone rather than cancelled: cancelling it here is what
     * let an automatic dismissal land in the same beat as the frozen frame and silently drop the
     * pause, leaving the video playing under an overlay that had already asked for it to stop.
     */
    fun discard() {
        generation.incrementAndGet()
        pendingVerification?.cancel(false)
        pendingVerification = null
        executor.execute { forget() }
    }

    /** Stops the worker thread once the service is gone; queued work is dropped with it. */
    fun release() {
        pendingPause?.cancel(false)
        pendingPause = null
        pendingVerification?.cancel(false)
        pendingVerification = null
        generation.incrementAndGet()
        // shutdownNow rather than shutdown: the service is gone, so nothing queued may still reach a
        // player through a controller it kept.
        executor.shutdownNow()
    }

    /** Drops everything this instance would play back; whatever is playing is left alone. */
    private fun forget() {
        pendingVerification?.cancel(false)
        pendingVerification = null
        paused.clear()
        pausedByKeyEvent = false
    }

    /**
     * Pauses active playback for the cycle that asked for it, running to completion once it starts.
     *
     * [token] is read as the resume cycle the pause was armed under: when it has moved on, the lookup
     * that wanted this pause is over, so the pause still stops the media (the reader must not hear it
     * play on under a call) but records nothing for a later resume to start again.
     */
    private fun pauseNow(token: Long, requestedNanos: Long) {
        val abandoned = token != generation.get()
        Log.d(
            TAG,
            "Media pause ran ${(System.nanoTime() - requestedNanos) / 1_000_000} ms after it was" +
                " requested" + if (abandoned) " (the lookup it belonged to was abandoned)" else ""
        )

        if (paused.isNotEmpty() || pausedByKeyEvent) {
            Log.d(
                TAG,
                "Media pause while a previous pause still holds" +
                    " (${paused.size} session(s), keyEvent=$pausedByKeyEvent) - pausing what" +
                    " is playing now"
            )
        }
        // A newer pause supersedes an older verification's check of the same playback.
        pendingVerification?.cancel(false)
        pendingVerification = null

        if (!hasAccess()) {
            pauseByKeyEvent("No notification access", abandoned)
            return
        }

        val active = try {
            sessions.active()
        } catch (e: SecurityException) {
            // Access can be revoked between the check above and the call.
            Log.w(TAG, "Media session access denied", e)
            pauseByKeyEvent("Media session access denied", abandoned)
            return
        } catch (e: RuntimeException) {
            // The media-session service itself can be gone; the key event is the way out of that too,
            // and without this the whole pause would die silently inside the executor.
            Log.w(TAG, "Media sessions could not be read", e)
            pauseByKeyEvent("Media sessions could not be read", abandoned)
            return
        }

        // The packages alone: each session's state is read once, below, where a failed read can be
        // caught and reported for that session instead of ending the whole pause.
        Log.d(
            TAG,
            "Media sessions seen: " +
                if (active.isEmpty()) "none" else active.joinToString { it.packageName }
        )

        // One session at a time, and one that fails is left behind rather than taking the rest with
        // it: a stale controller in the list used to end this loop silently, so every session after
        // it — YouTube included — was never paused and no line was ever logged.
        val pausedNow = mutableListOf<MediaSessionHandle>()
        // Entries from an earlier pause of this cycle; only those are merged by package, so two
        // sessions of one app paused together (two playing browser tabs) are both played back.
        val recordedEarlier = paused.size
        var anyPausedOrStopped = false
        for (controller in active) {
            val state = try {
                controller.playbackState
            } catch (e: RuntimeException) {
                Log.w(TAG, "Media state read failed for ${controller.packageName}" +
                    " - leaving it alone", e)
                continue
            }
            if (state == null || !isPlaying(state)) {
                if (state != null && isPausedOrStopped(state)) anyPausedOrStopped = true
                Log.d(TAG, "Not playing: ${describe(controller, state)}")
                continue
            }
            try {
                controller.pause()
                Log.d(TAG, "Media pause dispatched to ${controller.packageName}" +
                    " (was ${stateName(state.state)})")
                pausedNow += controller
                // The state read above — before the pause was dispatched — is what resume restores
                // by; re-reading after the call would race the player's own state update.
                if (!abandoned) {
                    val recorded = (0 until recordedEarlier).firstOrNull {
                        paused[it].first.packageName == controller.packageName
                    } ?: -1
                    if (recorded >= 0) {
                        paused[recorded] = controller to state
                    } else {
                        paused += controller to state
                    }
                }
            } catch (e: RuntimeException) {
                Log.w(TAG, "Media pause failed for ${controller.packageName}" +
                    " - continuing with the rest", e)
            }
        }

        // A player can be playing without exposing a usable media session — Google Photos' does not
        // register one at all — so nothing above can see it. `isMusicActive` is the platform's own
        // "something is coming out of the music stream" flag; when it is set and no session was
        // pausable, send the same key a headset button would. It stays quiet when nothing plays, so
        // an overlay over silence never queues a play() for the way out.
        //
        // A paused or stopped session means the key could reach something the user paused. The pause
        // key is still sent for sessionless playback, but it is never recorded: the resume play key
        // would start the paused session.
        val musicActive = audio.isMusicActive()
        if (pausedNow.isEmpty()) {
            if (anyPausedOrStopped) {
                if (musicActive) {
                    Log.d(
                        TAG,
                        "A media session is paused or stopped - sending a pause key without" +
                            " recording it for resume"
                    )
                    dispatchKeyEvent(KeyEvent.KEYCODE_MEDIA_PAUSE)
                } else {
                    Log.d(
                        TAG,
                        "A media session is paused or stopped - nothing playing, so no media key event"
                    )
                }
            } else {
                pauseByKeyEvent("No pausable media session", abandoned, musicActive)
            }
        } else {
            pendingVerification = executor.schedule(
                { verifyPause(token, pausedNow) },
                PauseVerifyDelayMs,
                TimeUnit.MILLISECONDS
            )
        }
        Log.d(
            TAG,
            "Media pause done: paused ${pausedNow.size} of ${active.size} session(s) now" +
                ", holding ${paused.size} session(s), keyEvent=$pausedByKeyEvent" +
                ", musicActive=$musicActive" + if (abandoned) ", nothing recorded (abandoned)" else ""
        )
    }

    /**
     * Re-reads the sessions a pause just dispatched to. A player that accepted the transport call but
     * is still playing gets one media pause key when audio is still active. No-op once the pause cycle
     * has moved on, and [resume], [discard] and [release] cancel it as well.
     */
    private fun verifyPause(token: Long, controllers: List<MediaSessionHandle>) {
        if (token != generation.get()) {
            Log.d(TAG, "Media pause verification skipped - the cycle moved on")
            return
        }
        var stillPlaying = false
        for (controller in controllers) {
            val state = try {
                controller.playbackState
            } catch (e: RuntimeException) {
                Log.w(
                    TAG,
                    "Media state read failed during verification for ${controller.packageName}" +
                        " - leaving it alone",
                    e
                )
                continue
            }
            if (state != null && isPlaying(state)) {
                stillPlaying = true
                Log.d(TAG, "Media pause verification: still playing ${describe(controller, state)}")
            }
        }
        if (!stillPlaying) {
            Log.d(TAG, "Media pause verification: every paused session stopped")
            return
        }
        val musicActive = audio.isMusicActive()
        if (!musicActive) {
            Log.d(
                TAG,
                "Media pause verification: still playing but music is not active - no media key event"
            )
            return
        }
        if (token != generation.get()) {
            Log.d(TAG, "Media pause verification skipped - the cycle moved on")
            return
        }
        Log.d(
            TAG,
            "Media pause verification: still playing and music is active - sending a media pause key"
        )
        dispatchKeyEvent(KeyEvent.KEYCODE_MEDIA_PAUSE)
        if (token == generation.get()) pausedByKeyEvent = true
    }

    /**
     * The fallback for every case where no session can be paused, including while an earlier pause is
     * still held. The key is sent only when something is playing: sent unconditionally, it would be
     * recorded and the matching play key would start media the user had paused.
     */
    private fun pauseByKeyEvent(
        why: String,
        abandoned: Boolean,
        musicActive: Boolean = audio.isMusicActive()
    ) {
        if (!musicActive) {
            Log.d(TAG, "$why - nothing playing, so no media key event")
            return
        }
        Log.d(TAG, "$why - pausing with a media key event instead")
        dispatchKeyEvent(KeyEvent.KEYCODE_MEDIA_PAUSE)
        if (!abandoned) pausedByKeyEvent = true
    }

    /** Restores only this cycle's paused playback, rechecking cancellation before each player. */
    private fun resumeNow(token: Long) {
        try {
            // A discard in between dropped this pause: playing now would start a player the lookup
            // that asked for the pause no longer owns.
            if (token != generation.get()) {
                Log.d(TAG, "Media resume abandoned - the pause it belonged to was dropped")
                return
            }
            pendingVerification?.cancel(false)
            pendingVerification = null
            val keyEvent = pausedByKeyEvent
            if (keyEvent) {
                Log.d(TAG, "Media resume: sending a media play key event")
                dispatchKeyEvent(KeyEvent.KEYCODE_MEDIA_PLAY)
            }
            if (paused.isEmpty()) {
                if (!keyEvent) Log.d(TAG, "Media resume: nothing was paused by this cycle")
                return
            }
            for ((controller, state) in paused) {
                // A discard that raced the collection stops the restore here, before it plays anything.
                if (token != generation.get()) {
                    Log.d(TAG, "Media resume abandoned while restoring sessions")
                    return
                }
                try {
                    // The same predicate that let this session be paused decides whether it is played
                    // back, so the two sides can never disagree: a session the user had paused
                    // themselves was never in this list, and one we stopped while it was buffering is
                    // restored the way it was found.
                    if (isPlaying(state)) {
                        controller.play()
                        Log.d(TAG, "Media resume: played back ${controller.packageName}" +
                            " (was ${stateName(state.state)})")
                    } else {
                        Log.d(TAG, "Media resume: leaving ${controller.packageName}" +
                            " (was ${stateName(state.state)})")
                    }
                } catch (e: RuntimeException) {
                    Log.w(TAG, "Media resume failed for ${controller.packageName}", e)
                }
            }
        } finally {
            // Unconditional: a player that throws must never leave the record holding a finished
            // cycle, so the next lookup starts clean.
            forget()
        }
    }

    /**
     * The states a session is playing in — the platform's own "active", minus the seek states.
     * Some players keep STATE_NONE while playing and say it only through the speed (Google Photos'
     * does on the emulator); a paused or idle session reports speed 0, so that check cannot start
     * one the user had stopped.
     */
    private fun isPlaying(state: MediaPlayback): Boolean {
        return when (state.state) {
            PlaybackState.STATE_PLAYING,
            PlaybackState.STATE_BUFFERING,
            PlaybackState.STATE_CONNECTING -> true
            PlaybackState.STATE_NONE -> state.speed > 0f
            else -> false
        }
    }

    /** States a player reports for media that was deliberately halted. */
    private fun isPausedOrStopped(state: MediaPlayback): Boolean =
        state.state == PlaybackState.STATE_PAUSED || state.state == PlaybackState.STATE_STOPPED

    /** One session as the log shows it: package, state and speed, which is what tells them apart. */
    private fun describe(controller: MediaSessionHandle, state: MediaPlayback?): String =
        "${controller.packageName}=${
            state?.let { "${stateName(it.state)}/speed ${it.speed}" } ?: "no state"
        }"

    /** The state's name, for the log only. The constants are inlined by the compiler, so this is safe off-device. */
    private fun stateName(state: Int): String = when (state) {
        PlaybackState.STATE_NONE -> "STATE_NONE"
        PlaybackState.STATE_STOPPED -> "STATE_STOPPED"
        PlaybackState.STATE_PAUSED -> "STATE_PAUSED"
        PlaybackState.STATE_PLAYING -> "STATE_PLAYING"
        PlaybackState.STATE_FAST_FORWARDING -> "STATE_FAST_FORWARDING"
        PlaybackState.STATE_REWINDING -> "STATE_REWINDING"
        PlaybackState.STATE_BUFFERING -> "STATE_BUFFERING"
        PlaybackState.STATE_ERROR -> "STATE_ERROR"
        PlaybackState.STATE_CONNECTING -> "STATE_CONNECTING"
        PlaybackState.STATE_SKIPPING_TO_PREVIOUS -> "STATE_SKIPPING_TO_PREVIOUS"
        PlaybackState.STATE_SKIPPING_TO_NEXT -> "STATE_SKIPPING_TO_NEXT"
        PlaybackState.STATE_SKIPPING_TO_QUEUE_ITEM -> "STATE_SKIPPING_TO_QUEUE_ITEM"
        else -> state.toString()
    }

    /** Sends one media key press — a DOWN then an UP — the way a hardware media key would. */
    private fun dispatchKeyEvent(keyCode: Int) {
        audio.dispatch(keyCode)
    }
}

/** The platform's active sessions, backed by [MediaSessionManager] and the listener component. */
internal class AndroidMediaSessions(context: Context) : MediaSessions {

    private val listener = ComponentName(context, MediaNotificationListener::class.java)
    private val manager = context.getSystemService(MediaSessionManager::class.java)

    override fun active(): List<MediaSessionHandle> = manager.getActiveSessions(listener).map(::Handle)

    /** A live [MediaController]; every call goes through it, so it fails the way it really fails. */
    private class Handle(private val controller: MediaController) : MediaSessionHandle {

        override val packageName: String
            get() = controller.packageName

        override val playbackState: MediaPlayback?
            get() = controller.playbackState?.let { MediaPlayback(it.state, it.playbackSpeed) }

        override fun pause() = controller.transportControls.pause()

        override fun play() = controller.transportControls.play()
    }
}

/** The media-button/key fallback, backed by [AudioManager]. */
internal class AndroidMediaKeys(context: Context) : MediaKeys {

    private val audio = context.getSystemService(AudioManager::class.java)

    override fun dispatch(keyCode: Int) {
        audio.dispatchMediaKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, keyCode))
        audio.dispatchMediaKeyEvent(KeyEvent(KeyEvent.ACTION_UP, keyCode))
    }

    override fun isMusicActive(): Boolean = audio.isMusicActive()
}
