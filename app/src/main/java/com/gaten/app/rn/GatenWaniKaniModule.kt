/*
 * Gaten
 * Copyright (C) 2026 Anurag Raut
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package com.gaten.app.rn

import android.util.Log
import com.facebook.react.bridge.Arguments
import com.facebook.react.bridge.Promise
import com.facebook.react.bridge.ReadableArray
import com.facebook.react.bridge.WritableArray
import com.facebook.react.bridge.ReactContextBaseJavaModule
import com.facebook.react.bridge.ReactMethod
import com.facebook.react.bridge.WritableMap
import com.gaten.app.wanikani.MAX_DAILY_LESSONS
import com.gaten.app.wanikani.NO_LESSON_BUDGET
import com.gaten.app.wanikani.WaniKaniAudio
import com.gaten.app.wanikani.WaniKaniAudioPlayer
import com.gaten.app.wanikani.WaniKaniLessonPreferences
import com.gaten.app.wanikani.WaniKaniLessonResume
import com.gaten.app.wanikani.WaniKaniReadingHint
import com.gaten.app.wanikani.WaniKaniPlayback
import com.gaten.app.wanikani.WaniKaniSavedLesson
import com.gaten.app.wanikani.WaniKaniSavedPrompt
import com.gaten.app.wanikani.WaniKaniVoice
import com.gaten.app.wanikani.decodeSavedLesson
import com.gaten.app.wanikani.isValidApprenticePause
import com.gaten.app.wanikani.toJson
import com.gaten.app.wanikani.MIN_DAILY_LESSONS
import com.gaten.app.wanikani.WaniKaniConnection
import com.gaten.app.wanikani.WaniKaniDrainResult
import com.gaten.app.wanikani.WaniKaniFailure
import com.gaten.app.wanikani.WaniKaniLessonItem
import com.gaten.app.wanikani.WaniKaniLessonQueue
import com.gaten.app.wanikani.WaniKaniLessonStart
import com.gaten.app.wanikani.WaniKaniLearningPreferences
import com.gaten.app.wanikani.WaniKaniLookup
import com.gaten.app.wanikani.WaniKaniLookupPreferences
import com.gaten.app.wanikani.LookupProgressRequest
import com.gaten.app.wanikani.LookupSubjectKind
import com.gaten.app.wanikani.WaniKaniRecall
import com.gaten.app.wanikani.WaniKaniRecallSide
import com.gaten.app.wanikani.WaniKaniRepository
import com.gaten.app.wanikani.WaniKaniReviewItem
import com.gaten.app.wanikani.WaniKaniReviewPreferences
import com.gaten.app.wanikani.isValidSessionSize
import com.gaten.app.wanikani.WaniKaniReviewQueue
import com.gaten.app.wanikani.WaniKaniReviewQueued
import com.gaten.app.wanikani.WaniKaniReviewSubmission
import com.gaten.app.wanikani.WaniKaniStatsResult
import com.gaten.app.wanikani.WaniKaniSubject
import com.gaten.app.wanikani.WaniKaniTarget
import com.gaten.app.wanikani.readingAnswerHiragana
import com.gaten.app.wanikani.waniKaniStats
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * The WaniKani reference, for the RN screens.
 *
 * Everything delegates to [WaniKaniRepository] — the token lives where it always has
 * (`noBackupFilesDir/wanikani/token`), the cache beside it, and the entitlement check stays inside
 * `connect`. The surface is exactly what the Compose screens consumed: the token's state and the
 * three ways to change it, and the lookup behind a tapped character — a kanji by its character, a
 * radical by its subject id, the same targets [com.gaten.app.ui.wanikani.WaniKaniDetail] offers.
 * Vocabulary is not a target the repository knows, so there is no vocabulary lookup here either.
 * Beside that are the dashboard's numbers (`stats`, `refreshStats`) and the review screen's pieces:
 * the two live queues (`reviewQueue`, `lessonsQueue`), the fold an answer is compared with
 * (`readingAnswer`), the finished review that goes back (`submitReview`) and the lesson that is
 * started (`startLesson`). Only the ids and the counts of wrong answers
 * ever cross to WaniKani; the reader's typed answers never leave the device, and the token never
 * reaches JS.
 *
 * Failures follow the wrapped shapes: a lookup's `Unreachable` rejects with `WK_<failure>`
 * (OFFLINE, TIMEOUT, RATE_LIMITED, SERVER, TOO_LARGE, MALFORMED, STORAGE), and the states that are
 * answers rather than errors — no entry, restricted by the subscription, no token, a rejected
 * token — resolve as the lookup's `status`. The stats read and the two review calls instead resolve
 * *every* outcome as a `status`, a failure included (`{ status: "failed", failure }` with the
 * seconds to wait when WaniKani asked for one), because a rejected promise cannot carry that wait.
 */
class GatenWaniKaniModule(
    reactContext: com.facebook.react.bridge.ReactApplicationContext,
) : ReactContextBaseJavaModule(reactContext) {
    private val scope = bridgeScope()
    private val learningPreferences = WaniKaniLearningPreferences(reactContext)
    private val reviewPreferences = WaniKaniReviewPreferences(reactContext)
    private val lessonPreferences = WaniKaniLessonPreferences(reactContext)
    private val lookupPreferences = WaniKaniLookupPreferences(reactContext)
    private val audioPlayer by lazy { WaniKaniAudioPlayer(reactContext) }
    private val lessonStartMutex = Mutex()

    init {
        GatenBridgeEmitter.attach(reactContext)
    }

    override fun getName(): String = NAME

    override fun invalidate() {
        scope.cancel()
        audioPlayer.stop()
    }

    /** True when a token is stored; cheap enough to call while a screen renders. */
    @ReactMethod
    fun isConfigured(promise: Promise) {
        promise.resolve(WaniKaniRepository.isConfigured(reactApplicationContext))
    }

    /**
     * Reads the optional daily lesson goal, today's count of successful lesson starts, and today's
     * count of distinct subjects whose review WaniKani accepted - the day's own activity for the
     * account the stored token belongs to. The account itself is a digest the Kotlin side keeps, and
     * it never appears in this answer.
     */
    @ReactMethod
    fun getLearningPreferences(promise: Promise) {
        try {
            promise.resolve(learningPreferences.read().toJsMap())
        } catch (e: Exception) {
            promise.reject(CODE_REPOSITORY, e.message ?: "Could not read WaniKani preferences", e)
        }
    }

    /**
     * Saves a daily lesson goal. The goal is always a number: there is no unlimited setting, and the
     * range is enforced here and again in the preferences layer, so nothing outside it is stored even
     * if a caller asks.
     */
    @ReactMethod
    fun setDailyLessonLimit(limit: Double, promise: Promise) {
        try {
            require(
                limit.isFinite() &&
                    limit % 1.0 == 0.0 &&
                    limit in MIN_DAILY_LESSONS.toDouble()..MAX_DAILY_LESSONS.toDouble()
            ) {
                "Daily lesson limit must be a whole number from $MIN_DAILY_LESSONS to $MAX_DAILY_LESSONS."
            }
            promise.resolve(learningPreferences.setDailyLimit(limit.toInt()).toJsMap())
        } catch (e: IllegalArgumentException) {
            promise.reject("WK_INVALID_DAILY_LIMIT", e.message, e)
        } catch (e: Exception) {
            promise.reject(CODE_REPOSITORY, e.message ?: "Could not save WaniKani preferences", e)
        }
    }

    /** The lesson and audio settings: Apprentice pause (0 is off), voice, and autoplay. */
    @ReactMethod
    fun getLessonPreferences(promise: Promise) {
        try {
            promise.resolve(lessonPreferences.read().toJsMap())
        } catch (e: Exception) {
            promise.reject(CODE_REPOSITORY, e.message ?: "Could not read WaniKani lesson settings", e)
        }
    }

    /** Saves the lesson and audio settings; a pause or voice outside the offered values is refused. */
    @ReactMethod
    fun setLessonPreferences(apprenticePause: Double, voice: String, autoplay: Boolean, promise: Promise) {
        try {
            require(
                apprenticePause.isFinite() && apprenticePause % 1.0 == 0.0 &&
                    isValidApprenticePause(apprenticePause.toInt())
            ) { "Apprentice pause must be off or 50 to 300 in steps of 25." }
            require(WaniKaniVoice.entries.any { it.key == voice }) { "Voice must be female, male or alternate." }
            lessonPreferences.setApprenticePause(apprenticePause.toInt())
            lessonPreferences.setVoice(WaniKaniVoice.fromKey(voice))
            promise.resolve(lessonPreferences.setAutoplay(autoplay).toJsMap())
        } catch (e: IllegalArgumentException) {
            promise.reject("WK_INVALID_LESSON_PREFERENCES", e.message, e)
        } catch (e: Exception) {
            promise.reject(CODE_REPOSITORY, e.message ?: "Could not save WaniKani lesson settings", e)
        }
    }

    private fun WaniKaniLessonPreferences.Snapshot.toJsMap(): WritableMap =
        Arguments.createMap().apply {
            putInt("apprenticePause", apprenticePause)
            putString("voice", voice.key)
            putBoolean("autoplay", autoplay)
        }

    /**
     * What the hub's lessons row needs without a request: the Apprentice count in the local assignment
     * copy against the pause setting, the account's batch size as last read, and the unfinished batch
     * (its progress only). Resolves null when no token is configured.
     */
    @ReactMethod
    fun lessonOverview(promise: Promise) {
        try {
            val overview = WaniKaniRepository.lessonOverview(
                reactApplicationContext, lessonPreferences.read().apprenticePause
            )
            if (overview == null) {
                promise.resolve(null)
                return
            }
            promise.resolve(
                Arguments.createMap().apply {
                    putInt("apprentice", overview.gate.apprentice)
                    putInt("apprenticeLimit", overview.gate.limit)
                    putBoolean("paused", overview.gate.paused)
                    putInt("batchSize", overview.batchSize)
                    val saved = overview.saved
                    if (saved == null) putNull("saved") else putMap("saved", saved.toJsMap())
                }
            )
        } catch (e: Exception) {
            promise.reject(CODE_REPOSITORY, e.message ?: "Could not read the lesson state", e)
        }
    }

    private fun WaniKaniSavedLesson.toJsMap(): WritableMap = Arguments.createMap().apply {
        putArray("subjectIds", Arguments.createArray().apply { subjectIds.forEach { pushInt(it) } })
        putString("phase", phase)
        putInt("teachIndex", teachIndex)
        putInt("teachStep", teachStep)
        putInt("quizIndex", quizIndex)
        putString("part", part)
        putInt("incorrectMeaning", incorrectMeaning)
        putInt("incorrectReading", incorrectReading)
        putBoolean("startPending", startPending)
        putArray("queue", queue.toJsPrompts())
        putArray("done", done.toJsPrompts())
    }

    private fun List<WaniKaniSavedPrompt>.toJsPrompts(): WritableArray = Arguments.createArray().apply {
        this@toJsPrompts.forEach { prompt ->
            pushMap(
                Arguments.createMap().apply {
                    putInt("subjectId", prompt.subjectId)
                    putString("part", prompt.part)
                }
            )
        }
    }

    private fun ReadableArray.toSavedPrompts(): List<WaniKaniSavedPrompt> = (0 until size()).mapNotNull {
        val prompt = getMap(it) ?: return@mapNotNull null
        WaniKaniSavedPrompt(prompt.getInt("subjectId"), prompt.getString("part") ?: return@mapNotNull null)
    }

    /**
     * Keeps the unfinished lesson batch on the device (ids and place only, never typed text), so it
     * survives the process being killed. Resolves whether it was written.
     */
    @ReactMethod
    fun saveLessonProgress(
        subjectIds: ReadableArray, phase: String, teachIndex: Double, teachStep: Double,
        quizIndex: Double, part: String, incorrectMeaning: Double, incorrectReading: Double,
        startPending: Boolean, queue: ReadableArray, done: ReadableArray, promise: Promise
    ) {
        scope.launch {
            try {
                val ids = (0 until subjectIds.size()).map { subjectIds.getInt(it) }
                val saved = decodeSavedLesson(
                    WaniKaniSavedLesson(
                        ids, phase, teachIndex.toInt(), teachStep.toInt(), quizIndex.toInt(), part,
                        incorrectMeaning.toInt(), incorrectReading.toInt(), startPending,
                        queue.toSavedPrompts(), done.toSavedPrompts()
                    ).toJson()
                )
                promise.resolve(saved != null && WaniKaniRepository.saveLessonProgress(reactApplicationContext, saved))
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                promise.reject(CODE_REPOSITORY, e.message ?: "Could not save the lesson", e)
            }
        }
    }

    /** Forgets the unfinished lesson batch. */
    @ReactMethod
    fun clearLessonProgress(promise: Promise) {
        scope.launch {
            try {
                promise.resolve(WaniKaniRepository.clearLessonProgress(reactApplicationContext))
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                promise.reject(CODE_REPOSITORY, e.message ?: "Could not clear the lesson", e)
            }
        }
    }

    /**
     * Brings the unfinished batch back, revalidated against the live lesson queue: `{status: "ready",
     * items, progress, remaining}`, `gone` when nothing of it is still waiting (and it is cleared), or
     * the queue's own failure statuses with the saved batch kept.
     */
    @ReactMethod
    fun resumeLesson(promise: Promise) {
        scope.launch {
            try {
                when (val resume = WaniKaniRepository.resumeLesson(reactApplicationContext)) {
                    is WaniKaniLessonResume.Ready -> promise.resolve(
                        Arguments.createMap().apply {
                            putString("status", "ready")
                            putArray(
                                "items",
                                Arguments.createArray().apply {
                                    resume.resumed.items.forEach { pushMap(it.toJsMap()) }
                                }
                            )
                            putMap("progress", resume.resumed.saved.toJsMap())
                            putInt("remaining", resume.remaining)
                            putBoolean("offline", resume.offline)
                        }
                    )
                    WaniKaniLessonResume.Gone -> promise.resolve(status("gone"))
                    WaniKaniLessonResume.NeedsToken -> promise.resolve(status("needsToken"))
                    WaniKaniLessonResume.AuthRejected -> promise.resolve(status("authRejected"))
                    is WaniKaniLessonResume.Unreachable ->
                        promise.resolve(unreachable(resume.failure, resume.retryAfterSeconds))
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                promise.reject(CODE_REPOSITORY, e.message ?: "WaniKani failed", e)
            }
        }
    }

    /**
     * Plays a vocabulary word's recording in the reader's voice. [audios] are the candidates the item
     * carried (each is checked against the audio allow-list again here), [reading] the reading being
     * asked so a recording of that reading wins. Resolves `playing`, `noAudio`, or `failed`.
     */
    @ReactMethod
    fun playPronunciation(subjectId: Double, reading: String?, audios: ReadableArray, promise: Promise) {
        scope.launch {
            try {
                val candidates = (0 until audios.size()).mapNotNull { index ->
                    val entry = audios.getMap(index) ?: return@mapNotNull null
                    val url = entry.getString("url") ?: return@mapNotNull null
                    val type = entry.getString("contentType") ?: return@mapNotNull null
                    WaniKaniAudio(
                        url, type.lowercase(),
                        if (entry.hasKey("gender")) entry.getString("gender") else null,
                        if (entry.hasKey("pronunciation")) entry.getString("pronunciation") else null
                    )
                }
                val result = audioPlayer.play(
                    candidates, lessonPreferences.read().voice, subjectId.toInt(), reading
                )
                promise.resolve(
                    when (result) {
                        WaniKaniPlayback.Playing -> status("playing")
                        WaniKaniPlayback.NoAudio -> status("noAudio")
                        is WaniKaniPlayback.Failed -> unreachable(result.failure, null)
                    }
                )
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                promise.reject(CODE_REPOSITORY, e.message ?: "Could not play the recording", e)
            }
        }
    }

    /** Stops a recording that is playing. */
    @ReactMethod
    fun stopPronunciation() {
        audioPlayer.stop()
    }

    /** The review session's settings: its size (0 is All) and whether the prompt's font varies. */
    @ReactMethod
    fun getReviewPreferences(promise: Promise) {
        try {
            promise.resolve(reviewPreferences.read().toJsMap())
        } catch (e: Exception) {
            promise.reject(CODE_REPOSITORY, e.message ?: "Could not read WaniKani review settings", e)
        }
    }

    /** Saves the review session size; a size outside All / 10..100 in tens is refused, never stored. */
    @ReactMethod
    fun setReviewPreferences(sessionSize: Double, promise: Promise) {
        try {
            require(sessionSize.isFinite() && sessionSize % 1.0 == 0.0 && isValidSessionSize(sessionSize.toInt())) {
                "Reviews per session must be All or 10 to 100 in tens."
            }
            promise.resolve(reviewPreferences.setSessionSize(sessionSize.toInt()).toJsMap())
        } catch (e: IllegalArgumentException) {
            promise.reject("WK_INVALID_SESSION_SIZE", e.message, e)
        } catch (e: Exception) {
            promise.reject(CODE_REPOSITORY, e.message ?: "Could not save WaniKani review settings", e)
        }
    }

    private fun WaniKaniReviewPreferences.Snapshot.toJsMap(): WritableMap =
        Arguments.createMap().apply {
            putInt("sessionSize", sessionSize)
        }

    /**
     * Checks [token] with WaniKani and stores it when it works — the check also refreshes the
     * subscription's entitlement.
     *
     * Resolves `{ status: "connected", maxLevelGranted }` or `{ status: "invalidToken" }`; a token
     * that could not be checked at all rejects with the connection's failure. A rejected or
     * unreachable token is not stored, exactly as the Compose settings screen left it.
     */
    @ReactMethod
    fun connect(token: String, promise: Promise) {
        scope.launch {
            try {
                when (val connection = WaniKaniRepository.connect(reactApplicationContext, token)) {
                    is WaniKaniConnection.Unavailable -> rejectFailure(promise, connection.failure)
                    else -> promise.resolve(connection.toJsMap())
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                promise.reject(CODE_REPOSITORY, e.message ?: "WaniKani failed", e)
            }
        }
    }

    /** Checks the stored token again — the "recheck subscription" action. As [connect]. */
    @ReactMethod
    fun reconnect(promise: Promise) {
        scope.launch {
            try {
                when (val connection = WaniKaniRepository.reconnect(reactApplicationContext)) {
                    is WaniKaniConnection.Unavailable -> rejectFailure(promise, connection.failure)
                    else -> promise.resolve(connection.toJsMap())
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                promise.reject(CODE_REPOSITORY, e.message ?: "WaniKani failed", e)
            }
        }
    }

    /**
     * Forgets the token and every cached subject, image and entitlement. False when something could
     * not be cleared, so the screen can say so instead of promising a clean device.
     */
    @ReactMethod
    fun disconnect(promise: Promise) {
        scope.launch {
            try {
                promise.resolve(WaniKaniRepository.disconnect(reactApplicationContext))
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                promise.reject(CODE_REPOSITORY, e.message ?: "WaniKani failed", e)
            }
        }
    }

    /**
     * The content behind the kanji [character] — one code point, possibly outside the basic plane.
     * [refresh] skips the cache, exactly as the detail screen's retry does.
     */
    @ReactMethod
    fun lookupKanji(character: String, refresh: Boolean, promise: Promise) {
        lookup(WaniKaniTarget.Kanji(character), refresh, promise)
    }

    /** The content behind the radical whose WaniKani subject id is [id]; a kanji component tapped. */
    @ReactMethod
    fun lookupRadical(id: Double, refresh: Boolean, promise: Promise) {
        lookup(WaniKaniTarget.Radical(id.toInt()), refresh, promise)
    }

    /** The WaniKani vocabulary (or kana vocabulary) whose characters are [word]. */
    @ReactMethod
    fun lookupVocabulary(word: String, refresh: Boolean, promise: Promise) {
        lookup(WaniKaniTarget.Vocabulary(word), refresh, promise)
    }

    private fun lookup(target: WaniKaniTarget, refresh: Boolean, promise: Promise) {
        scope.launch {
            try {
                when (
                    val answer = WaniKaniRepository.lookup(reactApplicationContext, target, refresh)
                ) {
                    is WaniKaniLookup.Available -> promise.resolve(
                        Arguments.createMap().apply {
                            putString("status", "available")
                            putMap("subject", answer.subject.toJsMap())
                            putBoolean("cached", answer.cached)
                            putBoolean("stale", answer.stale)
                            answer.cacheFailure?.let { putString("cacheFailure", it.name) }
                        }
                    )

                    is WaniKaniLookup.NoEntry -> promise.resolve(status("noEntry"))
                    is WaniKaniLookup.Restricted -> promise.resolve(status("restricted"))
                    is WaniKaniLookup.NeedsToken -> promise.resolve(status("needsToken"))
                    is WaniKaniLookup.AuthRejected -> promise.resolve(status("authRejected"))
                    is WaniKaniLookup.Unreachable -> rejectFailure(promise, answer.failure)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                promise.reject(CODE_REPOSITORY, e.message ?: "WaniKani failed", e)
            }
        }
    }

    /**
     * The review queue: the subjects due right now, for the review screen to ask one after another.
     *
     * Resolves `{ status: "available", items: [...] }` — one entry per due subject, the earliest
     * first, in the shape [submitReview] and [readingAnswer] work with: `characters` absent for an
     * image-only radical, `readings` empty (and `primaryReading` absent) for a subject that is not
     * quizzed on its reading. The states that are answers rather than errors resolve too:
     * `{ status: "empty" }`, `{ status: "needsToken" }`, `{ status: "authRejected" }`.
     *
     * A queue that could not be read *resolves* as `{ status: "failed", failure }`, with
     * `retryAfterSeconds` when WaniKani asked for a wait: a rejected promise cannot carry that wait,
     * and the screen shows the failure beside its own retry action.
     */
    @ReactMethod
    fun reviewQueue(promise: Promise) {
        scope.launch {
            try {
                when (val queue = WaniKaniRepository.reviewQueue(reactApplicationContext)) {
                    is WaniKaniReviewQueue.Available -> promise.resolve(
                        Arguments.createMap().apply {
                            putString("status", "available")
                            putArray(
                                "items",
                                Arguments.createArray().apply {
                                    queue.items.forEach { pushMap(it.toJsMap()) }
                                }
                            )
                            // True when the sync could not be made and the stored copy answered.
                            putBoolean("offline", queue.offline)
                        }
                    )

                    WaniKaniReviewQueue.Empty -> promise.resolve(status("empty"))
                    WaniKaniReviewQueue.NeedsToken -> promise.resolve(status("needsToken"))
                    WaniKaniReviewQueue.AuthRejected -> promise.resolve(status("authRejected"))
                    is WaniKaniReviewQueue.Unreachable -> promise.resolve(
                        unreachable(queue.failure, queue.retryAfterSeconds)
                    )
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                promise.reject(CODE_REPOSITORY, e.message ?: "WaniKani failed", e)
            }
        }
    }

    /**
     * [text] as an answer to compare with an item's `readings`: NFKC-composed, every whitespace
     * removed, katakana folded to hiragana, and a fully-ASCII romaji answer transliterated — the same
     * fold the queue's own readings were built with, so the screen can compare the two directly.
     * Pure and synchronous: no network, no dispatcher.
     */
    @ReactMethod
    fun readingAnswer(text: String, promise: Promise) {
        promise.resolve(readingAnswerHiragana(text))
    }

    /**
     * Sends one finished review back: the subject, and how many times its meaning and its reading
     * were answered incorrectly — 0 and 0 for an item answered right first time. The typed answers
     * themselves never leave the device.
     *
     * Resolves `{ status: "accepted" }`, `{ status: "needsToken" }` or `{ status: "authRejected" }`,
     * and a submission that did not go through resolves as `{ status: "failed", failure }` with
     * `retryAfterSeconds` when there is one — whether WaniKani refused the request or never answered
     * it — exactly as [reviewQueue] does.
     *
     * A review WaniKani accepted is counted once for its subject today, and the cached stats are
     * marked outdated so the next dashboard read is a fresh one. Neither is allowed to fail the
     * answer: the remote write happened and is never sent again, and a counter that could not be
     * written is reported by the next [getLearningPreferences] read instead.
     */
    @ReactMethod
    fun submitReview(
        subjectId: Double,
        incorrectMeaningAnswers: Double,
        incorrectReadingAnswers: Double,
        promise: Promise
    ) {
        scope.launch {
            try {
                // The account this review belongs to, taken before the request: the counters are
                // scoped to it, and an answer landing after the credential was replaced must not be
                // counted for the account that replaced it.
                val account = learningPreferences.currentAccount()
                when (
                    val submission = WaniKaniRepository.submitReview(
                        reactApplicationContext,
                        subjectId.toInt(),
                        incorrectMeaningAnswers.toInt(),
                        incorrectReadingAnswers.toInt()
                    )
                ) {
                    WaniKaniReviewSubmission.Submitted -> {
                        // Best-effort: the review is WaniKani's already, and no local counter may
                        // turn that into a rejected promise. A counter that could not be kept is
                        // reported by the next getLearningPreferences read.
                        try {
                            learningPreferences.recordReviewedSubject(subjectId.toInt(), account)
                        } catch (e: Exception) {
                            // Nothing to do about it here; the answer is accepted either way.
                        }
                        waniKaniStats(reactApplicationContext).markDirty(account)
                        promise.resolve(status("accepted"))
                    }
                    WaniKaniReviewSubmission.NeedsToken -> promise.resolve(status("needsToken"))
                    WaniKaniReviewSubmission.AuthRejected -> promise.resolve(status("authRejected"))
                    is WaniKaniReviewSubmission.Unreachable -> promise.resolve(
                        unreachable(submission.failure, submission.retryAfterSeconds)
                    )
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                promise.reject(CODE_REPOSITORY, e.message ?: "WaniKani failed", e)
            }
        }
    }

    /**
     * Writes one finished review to the on-device outbox and resolves as soon as it is on the disk -
     * the screen may move on without waiting for the network. `completedAt` is when the subject was
     * really finished and `availableAt` the assignment's own time from the queue (0 when unknown).
     *
     * Resolves `{ status: "queued", pending }`, `{ status: "needsToken" }` or
     * `{ status: "failed", failure }` (MALFORMED for a bad id or count, STORAGE for a disk that
     * refused it). The review is counted for today's review total here, once per subject, because it
     * is done the moment it is kept; the stats are marked outdated when it is later accepted.
     */
    @ReactMethod
    fun queueReview(
        assignmentId: Double,
        subjectId: Double,
        incorrectMeaningAnswers: Double,
        incorrectReadingAnswers: Double,
        completedAt: Double,
        availableAt: Double,
        promise: Promise
    ) {
        scope.launch {
            try {
                val account = learningPreferences.currentAccount()
                when (
                    val queued = WaniKaniRepository.queueReview(
                        reactApplicationContext,
                        assignmentId.toInt(),
                        subjectId.toInt(),
                        incorrectMeaningAnswers.toInt(),
                        incorrectReadingAnswers.toInt(),
                        completedAt.toLong(),
                        availableAt.toLong()
                    )
                ) {
                    is WaniKaniReviewQueued.Queued -> {
                        try {
                            learningPreferences.recordReviewedSubject(subjectId.toInt(), account)
                        } catch (e: Exception) {
                            // Best-effort, as in submitReview: a counter must not fail a kept answer.
                        }
                        promise.resolve(
                            Arguments.createMap().apply {
                                putString("status", "queued")
                                putInt("pending", queued.pending)
                            }
                        )
                    }
                    WaniKaniReviewQueued.NeedsToken -> promise.resolve(status("needsToken"))
                    is WaniKaniReviewQueued.Failed -> promise.resolve(unreachable(queued.failure, null))
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                promise.reject(CODE_REPOSITORY, e.message ?: "WaniKani failed", e)
            }
        }
    }

    /**
     * Sends the answers waiting in the outbox: on app foreground, when the hub opens, before a new
     * review session starts, and from "Send again" (`force`, which ignores the backoff). Resolves
     * `{ status, sent, pending, rejected, failure?, retryAfterSeconds? }` where `status` is `idle`,
     * `drained`, `waiting`, `authRejected`, `failed` or `needsToken`. When anything was accepted the
     * cached stats are marked outdated, so the next dashboard read is a fresh one.
     */
    @ReactMethod
    fun drainReviewOutbox(force: Boolean, promise: Promise) {
        scope.launch {
            try {
                val account = learningPreferences.currentAccount()
                val result = WaniKaniRepository.drainReviewOutbox(reactApplicationContext, force)
                if (result.sent > 0) waniKaniStats(reactApplicationContext).markDirty(account)
                promise.resolve(
                    Arguments.createMap().apply {
                        putString(
                            "status",
                            when (result.outcome) {
                                WaniKaniDrainResult.Outcome.IDLE -> "idle"
                                WaniKaniDrainResult.Outcome.DRAINED -> "drained"
                                WaniKaniDrainResult.Outcome.WAITING -> "waiting"
                                WaniKaniDrainResult.Outcome.AUTH_REJECTED -> "authRejected"
                                WaniKaniDrainResult.Outcome.FAILED -> "failed"
                                WaniKaniDrainResult.Outcome.NEEDS_TOKEN -> "needsToken"
                            }
                        )
                        putInt("sent", result.sent)
                        putInt("pending", result.pending)
                        putInt("rejected", result.rejected)
                        result.failure?.let { putString("failure", it.name) }
                        result.retryAfterSeconds?.let { putDouble("retryAfterSeconds", it.toDouble()) }
                    }
                )
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                promise.reject(CODE_REPOSITORY, e.message ?: "WaniKani failed", e)
            }
        }
    }

    /**
     * What the outbox holds: `pending` answers waiting, `authRejected` when the token was refused and
     * the reader has to reconnect, `lastError` (a failure name) and the `rejected` list - reviews
     * WaniKani refused for good, each with its `assignmentId`, `subjectId`, `completedAt` and
     * `message` - until [clearRejectedReviews]. A device with no token resolves all-empty.
     */
    @ReactMethod
    fun reviewOutbox(promise: Promise) {
        scope.launch {
            try {
                val outbox = WaniKaniRepository.reviewOutbox(reactApplicationContext)
                promise.resolve(
                    Arguments.createMap().apply {
                        putInt("pending", outbox?.pending ?: 0)
                        putBoolean("authRejected", outbox?.authRejected ?: false)
                        outbox?.lastError?.let { putString("lastError", it) } ?: putNull("lastError")
                        putArray(
                            "rejected",
                            Arguments.createArray().apply {
                                outbox?.rejected?.forEach {
                                    pushMap(
                                        Arguments.createMap().apply {
                                            putInt("assignmentId", it.assignmentId)
                                            putInt("subjectId", it.subjectId)
                                            putDouble("completedAt", it.completedAt.toDouble())
                                            putString("message", it.message)
                                        }
                                    )
                                }
                            }
                        )
                    }
                )
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                promise.reject(CODE_REPOSITORY, e.message ?: "WaniKani failed", e)
            }
        }
    }

    /** Clears the refused-reviews list once the reader has seen it. Resolves true when it is empty. */
    @ReactMethod
    fun clearRejectedReviews(promise: Promise) {
        scope.launch {
            try {
                promise.resolve(WaniKaniRepository.clearRejectedReviews(reactApplicationContext))
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                promise.reject(CODE_REPOSITORY, e.message ?: "WaniKani failed", e)
            }
        }
    }

    /** Whether lookups are marked with WaniKani progress ("Show WaniKani progress in lookups"); on by default. */
    @ReactMethod
    fun getLookupProgressEnabled(promise: Promise) {
        promise.resolve(lookupPreferences.showProgress())
    }

    /** Stores the setting and resolves what is on disk afterwards. */
    @ReactMethod
    fun setLookupProgressEnabled(enabled: Boolean, promise: Promise) {
        promise.resolve(lookupPreferences.setShowProgress(enabled))
    }

    /**
     * Where each `{ kind: "kanji" | "word", text }` stands on the account, from the on-device copy -
     * no request is made, so a lookup never waits on the network. Resolves `{ enabled, syncedAt,
     * items: [{ kind, text, subjectId, progress, label, srsStage }] }`; `progress` is one of `none`,
     * `locked`, `lesson`, `apprentice`, `guru`, `master`, `enlightened`, `burned`. With the setting off
     * or no token connected `enabled` is false and every item reads `none`.
     */
    @ReactMethod
    fun lookupProgress(requests: ReadableArray, promise: Promise) {
        scope.launch {
            try {
                val asked = (0 until requests.size()).mapNotNull { index ->
                    val item = requests.getMap(index) ?: return@mapNotNull null
                    val text = item.getString("text") ?: return@mapNotNull null
                    val kind = if (item.getString("kind") == "kanji") LookupSubjectKind.KANJI else LookupSubjectKind.WORD
                    LookupProgressRequest(kind, text)
                }
                val enabled = lookupPreferences.showProgress() && WaniKaniRepository.isConfigured(reactApplicationContext)
                val result = if (enabled) {
                    WaniKaniRepository.lookupProgress(reactApplicationContext, asked)
                } else {
                    null
                }
                if (result != null) {
                    Log.d(TAG, "lookup progress: ${asked.size} items in ${result.resolveNanos / 1000} us")
                }
                promise.resolve(
                    Arguments.createMap().apply {
                        putBoolean("enabled", enabled)
                        result?.syncedAt?.let { putDouble("syncedAt", it.toDouble()) } ?: putNull("syncedAt")
                        putArray(
                            "items",
                            Arguments.createArray().apply {
                                asked.forEachIndexed { index, request ->
                                    val item = result?.items?.get(index)
                                    pushMap(
                                        Arguments.createMap().apply {
                                            putString("kind", if (request.kind == LookupSubjectKind.KANJI) "kanji" else "word")
                                            putString("text", request.text)
                                            if (item?.subjectId != null) putInt("subjectId", item.subjectId) else putNull("subjectId")
                                            putString("progress", item?.progress?.wire ?: "none")
                                            putString("label", item?.progress?.label ?: "Not on WaniKani")
                                            putInt("srsStage", item?.srsStage ?: 0)
                                        }
                                    )
                                }
                            }
                        )
                    }
                )
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                promise.reject(CODE_REPOSITORY, e.message ?: "WaniKani failed", e)
            }
        }
    }

    /**
     * Brings the copy lookups are marked from up to date - a delta sync and the subject index - when
     * it is older than [maxAgeMs]. Resolves `{ outcome, indexed, remaining, syncedAt }`. The app calls
     * it when it comes to the foreground; the lookup overlay never does.
     */
    @ReactMethod
    fun syncLookupProgress(maxAgeMs: Double, promise: Promise) {
        scope.launch {
            try {
                val sync = WaniKaniRepository.syncLookupProgress(reactApplicationContext, maxAgeMs.toLong().coerceAtLeast(0L))
                promise.resolve(
                    Arguments.createMap().apply {
                        putString("outcome", sync.outcome.name)
                        putInt("indexed", sync.indexed)
                        putInt("remaining", sync.remaining)
                        sync.syncedAt?.let { putDouble("syncedAt", it.toDouble()) } ?: putNull("syncedAt")
                    }
                )
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                promise.reject(CODE_REPOSITORY, e.message ?: "WaniKani failed", e)
            }
        }
    }

    /**
     * How each of [subjectIds] stands on the account, from the on-device assignment copy - no request
     * is made. Resolves `{ syncedAt, statuses: [{ subjectId, tracked, srsStage, unlocked, started,
     * passed, burned }] }`; `syncedAt` is epoch milliseconds or null when the copy was never synced
     * (open the review or lesson page once to fill it). A subject the account has no assignment for
     * is `tracked: false`.
     */
    @ReactMethod
    fun subjectStatuses(subjectIds: ReadableArray, promise: Promise) {
        scope.launch {
            try {
                val ids = (0 until subjectIds.size()).map { subjectIds.getDouble(it).toInt() }
                val result = WaniKaniRepository.subjectStatuses(reactApplicationContext, ids)
                promise.resolve(
                    Arguments.createMap().apply {
                        result.syncedAt?.let { putDouble("syncedAt", it.toDouble()) } ?: putNull("syncedAt")
                        putArray(
                            "statuses",
                            Arguments.createArray().apply {
                                result.statuses.forEach {
                                    pushMap(
                                        Arguments.createMap().apply {
                                            putInt("subjectId", it.subjectId)
                                            putBoolean("tracked", it.tracked)
                                            putInt("srsStage", it.srsStage)
                                            putBoolean("unlocked", it.unlocked)
                                            putBoolean("started", it.started)
                                            putBoolean("passed", it.passed)
                                            putBoolean("burned", it.burned)
                                        }
                                    )
                                }
                            }
                        )
                    }
                )
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                promise.reject(CODE_REPOSITORY, e.message ?: "WaniKani failed", e)
            }
        }
    }

    /**
     * The on-device ledger of reviews WaniKani accepted: `total`, `perDay` (`[{ date: "YYYY-MM-DD",
     * count }]` in the device's local time zone, oldest first), and where the cap cut it -
     * `truncatedThrough` (epoch milliseconds, or null) and `dropped`. All-empty with no token.
     */
    @ReactMethod
    fun reviewLedger(promise: Promise) {
        scope.launch {
            try {
                val ledger = WaniKaniRepository.reviewLedger(reactApplicationContext)
                promise.resolve(
                    Arguments.createMap().apply {
                        putInt("total", ledger?.total ?: 0)
                        putArray(
                            "perDay",
                            Arguments.createArray().apply {
                                ledger?.perDay?.forEach { (date, count) ->
                                    pushMap(
                                        Arguments.createMap().apply {
                                            putString("date", date)
                                            putInt("count", count)
                                        }
                                    )
                                }
                            }
                        )
                        ledger?.truncatedThrough?.let { putDouble("truncatedThrough", it.toDouble()) } ?: putNull("truncatedThrough")
                        putDouble("dropped", (ledger?.dropped ?: 0L).toDouble())
                    }
                )
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                promise.reject(CODE_REPOSITORY, e.message ?: "WaniKani failed", e)
            }
        }
    }

    /**
     * The lesson queue: the subjects waiting to be learned, for the lesson screen to teach and quiz
     * one after another. Same shape and same states as [reviewQueue], against the lessons filter.
     */
    @ReactMethod
    fun lessonsQueue(dailyBudget: Double, promise: Promise) {
        scope.launch {
            try {
                val budget = if (dailyBudget.isFinite() && dailyBudget in 0.0..Int.MAX_VALUE.toDouble()) {
                    dailyBudget.toInt()
                } else {
                    NO_LESSON_BUDGET
                }
                when (val queue = WaniKaniRepository.lessonsQueue(reactApplicationContext, budget)) {
                    is WaniKaniLessonQueue.Available -> promise.resolve(
                        Arguments.createMap().apply {
                            putString("status", "available")
                            putArray(
                                "items",
                                Arguments.createArray().apply {
                                    queue.items.forEach { pushMap(it.toJsMap()) }
                                }
                            )
                            putBoolean("offline", queue.offline)
                            putInt("batchSize", queue.batchSize)
                        }
                    )

                    WaniKaniLessonQueue.Empty -> promise.resolve(status("empty"))
                    WaniKaniLessonQueue.Locked -> promise.resolve(status("locked"))
                    WaniKaniLessonQueue.NeedsToken -> promise.resolve(status("needsToken"))
                    WaniKaniLessonQueue.AuthRejected -> promise.resolve(status("authRejected"))
                    is WaniKaniLessonQueue.Unreachable -> promise.resolve(
                        unreachable(queue.failure, queue.retryAfterSeconds)
                    )
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                promise.reject(CODE_REPOSITORY, e.message ?: "WaniKani failed", e)
            }
        }
    }

    /**
     * Starts one lesson with `PUT /assignments/<id>/start`, which moves it into the review queue.
     * Enforces the device-local daily limit before starting a new assignment. Same-day successful
     * assignment retries resolve as started without another request. Other outcomes are started,
     * dailyLimitReached (with the limit and count), needsToken, authRejected or failed.
     *
     * A lesson WaniKani started is counted once for its assignment today, and the cached stats are
     * marked outdated so the next dashboard read is a fresh one — both best-effort, as in
     * [submitReview].
     */
    @ReactMethod
    fun startLesson(assignmentId: Double, promise: Promise) {
        if (!assignmentId.isFinite() || assignmentId % 1.0 != 0.0 ||
            assignmentId !in 1.0..Int.MAX_VALUE.toDouble()
        ) {
            promise.reject("WK_INVALID_ASSIGNMENT_ID", "Assignment id must be a positive whole number.")
            return
        }
        val id = assignmentId.toInt()
        scope.launch {
            try {
                lessonStartMutex.withLock {
                    if (!WaniKaniRepository.isConfigured(reactApplicationContext)) {
                        promise.resolve(status("needsToken"))
                        return@withLock
                    }
                    // The account today's counts and this start belong to, taken before the request:
                    // an answer landing after the credential was replaced is not counted for the
                    // account that replaced it.
                    val account = learningPreferences.currentAccount()
                    if (learningPreferences.wasStartedToday(id, account)) {
                        promise.resolve(status("started"))
                        return@withLock
                    }
                    val preferences = learningPreferences.read()
                    if (preferences.learnedToday >= preferences.dailyLimit) {
                        promise.resolve(
                            dailyLimitReached(preferences.dailyLimit, preferences.learnedToday)
                        )
                        return@withLock
                    }
                    when (val result = WaniKaniRepository.startLesson(reactApplicationContext, id)) {
                        WaniKaniLessonStart.Started -> {
                            // Best-effort, as in submitReview: the lesson is WaniKani's already, and
                            // a counter that could not be kept is reported by the next preferences
                            // read rather than failing this answer.
                            try {
                                learningPreferences.recordStartedAssignment(id, account)
                            } catch (e: Exception) {
                                // The answer is started either way.
                            }
                            waniKaniStats(reactApplicationContext).markDirty(account)
                            promise.resolve(status("started"))
                        }
                        WaniKaniLessonStart.NeedsToken -> promise.resolve(status("needsToken"))
                        WaniKaniLessonStart.AuthRejected -> promise.resolve(status("authRejected"))
                        is WaniKaniLessonStart.Unreachable -> promise.resolve(
                            unreachable(result.failure, result.retryAfterSeconds)
                        )
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                promise.reject(CODE_REPOSITORY, e.message ?: "WaniKani failed", e)
            }
        }
    }

    /**
     * The account's own numbers for the dashboard: the level, what is due now, the next review time,
     * the next 24 hours by the hour, the SRS spread of everything the account has started, the
     * cumulative accuracy of its reviews, and the account's own level history. The last two are the
     * parts that may be `null` while everything else is there: they are optional data, and the absence
     * of either says nothing about the rest.
     *
     * Resolves the cached snapshot while it is younger than five minutes and a fresh read otherwise.
     * [refreshStats] is the same read with the cache ignored — the dashboard's refresh action — and a
     * refresh that lands moments after another run answers from that run instead of spending a second
     * run of requests.
     *
     * A read that fails *resolves* rather than rejecting (`status: "failed"` with the failure's name
     * and, for a rate limit, the seconds to wait), because a failure here is an answer the dashboard
     * shows beside the numbers it already has, and a rejected promise cannot carry the wait.
     */
    @ReactMethod
    fun stats(promise: Promise) {
        readStats(promise) { waniKaniStats(reactApplicationContext).read() }
    }

    /** Asks WaniKani again whatever the cache says — the dashboard's refresh action. As [stats]. */
    @ReactMethod
    fun refreshStats(promise: Promise) {
        readStats(promise) { waniKaniStats(reactApplicationContext).refresh() }
    }

    private fun readStats(promise: Promise, read: suspend () -> WaniKaniStatsResult) {
        scope.launch {
            try {
                when (val result = read()) {
                    is WaniKaniStatsResult.Available -> promise.resolve(result.toJsMap())
                    WaniKaniStatsResult.NeedsToken -> promise.resolve(status("needsToken"))
                    WaniKaniStatsResult.AuthRejected -> promise.resolve(status("authRejected"))
                    is WaniKaniStatsResult.Unreachable -> promise.resolve(
                        unreachable(result.failure, result.retryAfterSeconds)
                    )
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                promise.reject(CODE_REPOSITORY, e.message ?: "WaniKani failed", e)
            }
        }
    }

    private fun WaniKaniStatsResult.Available.toJsMap(): WritableMap = Arguments.createMap().apply {
        putString("status", "available")
        putBoolean("cached", cached)
        putBoolean("stale", stale)
        failure?.let { putString("failure", it.name) }
        retryAfterSeconds?.let { putDouble("retryAfterSeconds", it.toDouble()) }
        cacheFailure?.let { putString("cacheFailure", it.name) }
        putMap(
            "snapshot",
            Arguments.createMap().apply {
                putString("username", snapshot.username)
                putInt("level", snapshot.level)
                putInt("maxLevelGranted", snapshot.maxLevelGranted)
                putString("subscriptionType", snapshot.subscriptionType)
                putInt("dueNow", snapshot.dueNow)
                putInt("lessonsNow", snapshot.lessonsNow)
                snapshot.nextReviewAt?.let { putDouble("nextReviewAt", it.toDouble()) }
                putArray(
                    "forecast",
                    Arguments.createArray().apply {
                        snapshot.forecast.forEach { bucket ->
                            pushMap(
                                Arguments.createMap().apply {
                                    putDouble("availableAt", bucket.availableAt.toDouble())
                                    putInt("count", bucket.count)
                                }
                            )
                        }
                    }
                )
                putArray(
                    "stages",
                    Arguments.createArray().apply {
                        snapshot.stages.forEach { stage ->
                            pushMap(
                                Arguments.createMap().apply {
                                    putString("key", stage.key)
                                    putString("label", stage.label)
                                    putInt("count", stage.count)
                                }
                            )
                        }
                    }
                )
                val recall = snapshot.recall
                if (recall == null) putNull("recall") else putMap("recall", recall.toJsMap())
                val levelHistory = snapshot.levelHistory
                if (levelHistory == null) {
                    putNull("levelHistory")
                } else {
                    putArray(
                        "levelHistory",
                        Arguments.createArray().apply {
                            levelHistory.forEach { progression ->
                                pushMap(
                                    Arguments.createMap().apply {
                                        putInt("id", progression.id)
                                        putInt("level", progression.level)
                                        progression.startedAt?.let { putDouble("startedAt", it.toDouble()) }
                                            ?: putNull("startedAt")
                                        progression.passedAt?.let { putDouble("passedAt", it.toDouble()) }
                                            ?: putNull("passedAt")
                                        progression.abandonedAt?.let {
                                            putDouble("abandonedAt", it.toDouble())
                                        } ?: putNull("abandonedAt")
                                    }
                                )
                            }
                        }
                    )
                }
                putDouble("fetchedAt", snapshot.fetchedAt.toDouble())
            }
        )
    }

    /**
     * The recall section: the account's cumulative reading and meaning accuracy, the same accuracy
     * per kind of subject, and the subjects it gets wrong most often. Every percentage here is over
     * every answer the account has ever given — WaniKani keeps running totals rather than a log — and
     * each row's `attempts` is the sample its percentage came from, so a subject answered five times
     * is never read like one answered five hundred. `bySubject` is one row per kind of subject —
     * `radical`, `kanji`, `vocabulary`, with kana vocabulary folded into the last — always all three
     * and always in that order, so a kind the account has never answered reads as a zero row; it is
     * null only when the stored section carries no such rows.
     */
    private fun WaniKaniRecall.toJsMap(): WritableMap = Arguments.createMap().apply {
        putRecallSide("reading", reading)
        putRecallSide("meaning", meaning)
        val bySubject = bySubject
        if (bySubject == null) {
            putNull("bySubject")
        } else {
            putArray(
                "bySubject",
                Arguments.createArray().apply {
                    bySubject.forEach { row ->
                        pushMap(
                            Arguments.createMap().apply {
                                putString("key", row.key)
                                putString("label", row.label)
                                putInt("correct", row.correct)
                                putInt("total", row.total)
                            }
                        )
                    }
                }
            )
        }
        putArray(
            "difficult",
            Arguments.createArray().apply {
                difficult.forEach { subject ->
                    pushMap(
                        Arguments.createMap().apply {
                            putInt("subjectId", subject.subjectId)
                            subject.characters?.let { putString("characters", it) } ?: putNull("characters")
                            putInt("percentage", subject.percentage)
                            putInt("attempts", subject.attempts)
                        }
                    )
                }
            }
        )
    }

    /** One side of the recall section, or an explicit null when the account has never been asked it. */
    private fun WritableMap.putRecallSide(name: String, side: WaniKaniRecallSide?) {
        if (side == null) {
            putNull(name)
            return
        }
        putMap(
            name,
            Arguments.createMap().apply {
                putInt("correct", side.correct)
                putInt("total", side.total)
            }
        )
    }

    private fun status(value: String): WritableMap =
        Arguments.createMap().apply { putString("status", value) }

    private fun dailyLimitReached(limit: Int, learnedToday: Int): WritableMap =
        Arguments.createMap().apply {
            putString("status", "dailyLimitReached")
            putInt("dailyLimit", limit)
            putInt("learnedToday", learnedToday)
        }

    /**
     * The day's counters as JS reads them. Everything is written, nulls included, so the screen can
     * tell "nothing done" from "nothing to read": `learnedToday` stays a number because the daily
     * goal is checked against it, while `reviewedToday` is null exactly when a counter could not be
     * read or written. The account the counters are scoped to is a digest the Kotlin side keeps and
     * neither its value nor anything it was derived from is written here.
     */
    private fun WaniKaniLearningPreferences.Snapshot.toJsMap(): WritableMap =
        Arguments.createMap().apply {
            putInt("dailyLimit", dailyLimit)
            putInt("learnedToday", learnedToday)
            reviewedToday?.let { putInt("reviewedToday", it) } ?: putNull("reviewedToday")
            putString("activityDate", activityDate)
            if (activityFailure) putString("activityFailure", "STORAGE") else putNull("activityFailure")
        }

    /**
     * A request that did not go through: the failure's name, and the wait WaniKani asked for when
     * there is one.
     */
    private fun unreachable(failure: WaniKaniFailure, retryAfterSeconds: Long?): WritableMap =
        Arguments.createMap().apply {
            putString("status", "failed")
            putString("failure", failure.name)
            retryAfterSeconds?.let { putDouble("retryAfterSeconds", it.toDouble()) }
        }

    private fun List<WaniKaniReadingHint>.toJsHints(): WritableArray = Arguments.createArray().apply {
        this@toJsHints.forEach { hint ->
            pushMap(
                Arguments.createMap().apply {
                    putString("reading", hint.reading)
                    putString("type", hint.type)
                }
            )
        }
    }

    private fun WaniKaniReviewItem.toJsMap(): WritableMap = Arguments.createMap().apply {
        putInt("subjectId", subjectId)
        putString("type", type)
        // Both are written even when they are null: the screen reads `characters` and
        // `primaryReading` as nullable rather than as possibly absent.
        putString("characters", characters)
        putArray("meanings", meanings.toJsArray())
        putString("primaryMeaning", primaryMeaning)
        putArray("readings", readings.toJsArray())
        putString("primaryReading", primaryReading)
        putString("readingType", readingType)
        putArray("audios", audios.toJsAudios())
        putArray("otherReadings", otherReadings.toJsHints())
        putInt("level", level)
        putString("meaningMnemonic", meaningMnemonic)
        putString("readingMnemonic", readingMnemonic)
        putInt("assignmentId", assignmentId)
        // Epoch milliseconds as a double (an Int would overflow); 0 when the assignment had no time.
        putDouble("availableAt", availableAt.toDouble())
        putArray(
            "contextSentences",
            Arguments.createArray().apply {
                contextSentences.forEach { sentence ->
                    pushMap(
                        Arguments.createMap().apply {
                            putString("japanese", sentence.japanese)
                            putString("english", sentence.english)
                        }
                    )
                }
            }
        )
    }

    private fun WaniKaniLessonItem.toJsMap(): WritableMap = Arguments.createMap().apply {
        putInt("assignmentId", assignmentId)
        putInt("subjectId", subjectId)
        putString("type", type)
        // Written even when null: the screen reads `characters` and `primaryReading` as nullable
        // rather than as possibly absent, exactly as the review item does.
        putString("characters", characters)
        putInt("level", level)
        putArray("meanings", meanings.toJsArray())
        putString("primaryMeaning", primaryMeaning)
        putArray("readings", readings.toJsArray())
        putString("primaryReading", primaryReading)
        putString("readingType", readingType)
        putArray("otherReadings", otherReadings.toJsHints())
        putString("readingMnemonic", readingMnemonic)
        putString("meaningMnemonic", meaningMnemonic)
        putArray("audios", audios.toJsAudios())
        putArray(
            "components",
            Arguments.createArray().apply {
                components.forEach { component ->
                    pushMap(
                        Arguments.createMap().apply {
                            putInt("id", component.id)
                            component.character?.let { putString("character", it) }
                            component.name?.let { putString("name", it) }
                        }
                    )
                }
            }
        )
        putArray(
            "contextSentences",
            Arguments.createArray().apply {
                contextSentences.forEach { sentence ->
                    pushMap(
                        Arguments.createMap().apply {
                            putString("japanese", sentence.japanese)
                            putString("english", sentence.english)
                        }
                    )
                }
            }
        )
        // The words a kanji is shown as being used in. `reading` is left out when it is null, as a
        // component's `name` is, because JS reads it as optional; `amalgamationIds` never crosses:
        // it is how these words were resolved, not something the screen draws.
        putArray(
            "relatedWords",
            Arguments.createArray().apply {
                relatedWords.forEach { word ->
                    pushMap(
                        Arguments.createMap().apply {
                            putString("characters", word.characters)
                            word.reading?.let { putString("reading", it) }
                            putString("meaning", word.meaning)
                        }
                    )
                }
            }
        )
        documentUrl?.let { putString("documentUrl", it) }
    }

    private fun WaniKaniConnection.toJsMap(): WritableMap = Arguments.createMap().apply {
        when (this@toJsMap) {
            is WaniKaniConnection.Connected -> {
                putString("status", "connected")
                putInt("maxLevelGranted", maxLevelGranted)
            }

            is WaniKaniConnection.InvalidToken -> putString("status", "invalidToken")
            is WaniKaniConnection.Unavailable -> putString("status", "unreachable")
        }
    }

    private fun WaniKaniSubject.toJsMap(): WritableMap = Arguments.createMap().apply {
        when (val subject = this@toJsMap) {
            is WaniKaniSubject.Kanji -> {
                putString("kind", "kanji")
                putInt("id", subject.id)
                putString("character", subject.character)
                putInt("level", subject.level)
                putArray("onyomi", subject.onyomi.toJsArray())
                putArray("kunyomi", subject.kunyomi.toJsArray())
                putArray(
                    "components",
                    Arguments.createArray().apply {
                        subject.components.forEach { component ->
                            pushMap(
                                Arguments.createMap().apply {
                                    putInt("id", component.id)
                                    component.character?.let { putString("character", it) }
                                    component.name?.let { putString("name", it) }
                                }
                            )
                        }
                    }
                )
                putString("readingMnemonic", subject.readingMnemonic)
            }

            is WaniKaniSubject.Radical -> {
                putString("kind", "radical")
                putInt("id", subject.id)
                subject.character?.let { putString("character", it) }
                putInt("level", subject.level)
                subject.svg?.let { putString("svg", it) }
            }

            is WaniKaniSubject.Vocabulary -> {
                putString("kind", "vocabulary")
                putInt("id", subject.id)
                putString("type", subject.type)
                putString("characters", subject.characters)
                putInt("level", subject.level)
                putArray("readings", subject.readings.toJsArray())
                putArray("partsOfSpeech", subject.partsOfSpeech.toJsArray())
                putArray(
                    "components",
                    Arguments.createArray().apply {
                        subject.components.forEach { component ->
                            pushMap(
                                Arguments.createMap().apply {
                                    putInt("id", component.id)
                                    component.character?.let { putString("character", it) }
                                    component.name?.let { putString("name", it) }
                                }
                            )
                        }
                    }
                )
                putString("readingMnemonic", subject.readingMnemonic)
                putArray(
                    "contextSentences",
                    Arguments.createArray().apply {
                        subject.contextSentences.forEach { sentence ->
                            pushMap(
                                Arguments.createMap().apply {
                                    putString("japanese", sentence.japanese)
                                    putString("english", sentence.english)
                                }
                            )
                        }
                    }
                )
                putArray("audios", subject.audios.toJsAudios())
            }
        }
        putArray("meanings", meanings.toJsArray())
        putString("primaryMeaning", primaryMeaning)
        putString("meaningMnemonic", meaningMnemonic)
        documentUrl?.let { putString("documentUrl", it) }
    }

    private fun List<WaniKaniAudio>.toJsAudios() = Arguments.createArray().apply {
        forEach { audio ->
            pushMap(
                Arguments.createMap().apply {
                    putString("url", audio.url)
                    putString("contentType", audio.contentType)
                    audio.gender?.let { putString("gender", it) }
                    audio.pronunciation?.let { putString("pronunciation", it) }
                }
            )
        }
    }

    private fun List<String>.toJsArray() = Arguments.createArray().apply {
        forEach { pushString(it) }
    }

    private fun rejectFailure(promise: Promise, failure: WaniKaniFailure) {
        promise.reject("WK_${failure.name}", failure.name)
    }

    companion object {
        const val NAME = "GatenWaniKani"

        private const val CODE_REPOSITORY = "E_WANIKANI"
        private const val TAG = "GatenWKLookup"
    }
}
