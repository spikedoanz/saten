/*
 * Gaten
 * Copyright (C) 2026 Anurag Raut
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package com.gaten.app.rn

import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.ImageDecoder
import android.net.Uri
import android.util.Base64
import android.util.Log
import com.facebook.react.bridge.ActivityEventListener
import com.facebook.react.bridge.BaseActivityEventListener
import com.facebook.react.bridge.Arguments
import com.facebook.react.bridge.LifecycleEventListener
import com.facebook.react.bridge.Promise
import com.facebook.react.bridge.ReactContextBaseJavaModule
import com.facebook.react.bridge.ReactMethod
import com.facebook.react.bridge.ReadableArray
import com.facebook.react.bridge.ReadableMap
import com.facebook.react.bridge.ReadableType
import com.facebook.react.bridge.WritableArray
import com.facebook.react.bridge.WritableMap
import com.facebook.react.modules.core.PermissionAwareActivity
import com.facebook.react.modules.core.PermissionListener
import com.gaten.app.anki.AnkiActed
import com.gaten.app.anki.AnkiCard
import com.gaten.app.anki.AnkiCardAction
import com.gaten.app.anki.AnkiDeck
import com.gaten.app.anki.AnkiDecks
import com.gaten.app.anki.AnkiExporter
import com.gaten.app.anki.AnkiField
import com.gaten.app.anki.AnkiFlush
import com.gaten.app.anki.AnkiGrade
import com.gaten.app.anki.AnkiMediaCache
import com.gaten.app.anki.AnkiPreferences
import com.gaten.app.anki.AddResult
import com.gaten.app.anki.AnkiQueue
import com.gaten.app.anki.AnkiReview
import com.gaten.app.anki.AnkiReviewCard
import com.gaten.app.anki.AnkiReviewFailure
import com.gaten.app.anki.AnkiSettings
import com.gaten.app.anki.AnkiStats
import com.gaten.app.anki.AnkiStatus
import com.gaten.app.anki.AnkiUndo
import com.gaten.app.anki.RemovalPlan
import com.gaten.app.anki.RemoveResult
import com.gaten.app.anki.SentenceScreenshot
import com.gaten.app.anki.parseCardStyle
import com.gaten.app.anki.parseImageMode
import com.gaten.app.anki.parseReviewButtons
import com.gaten.app.data.BitmapRepository
import com.gaten.app.dict.DictEntry
import com.gaten.app.ocr.Box
import com.gaten.app.ui.lookup.LookupSheetHost
import com.ichi2.anki.api.AddContentApi
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

/**
 * The AnkiDroid half of the app, for the RN screens.
 *
 * Every method delegates to [AnkiReview], [AnkiExporter] or [AnkiPreferences] — the same calls
 * [com.gaten.app.ui.anki.AnkiReviewViewModel] makes — and maps the wrapped classes' fail-by-result
 * values onto promise rejections: an [AnkiReviewFailure] becomes the JS error code `ANKI_<NAME>`
 * (NOT_INSTALLED, PERMISSION, NOT_SET_UP, NOT_FOUND, PROVIDER, MALFORMED) with the wrapped detail
 * as the message, and a failed add carries its localised message under `E_ANKI_ADD`.
 *
 * [nextCard] answers the next card to rate (with the answer token only it accepts), [card] renders
 * it, and [grade] holds a rating for that token — a token is spent by the first grade that reaches
 * it, so a stale screen gets `ignored` rather than an error. Held ratings are sent by [flush] (and by
 * [nextCard] when it has to), and until then [undo] takes the newest one back. Every answer carries
 * `flushedThrough`: ratings numbered up to it have left the buffer.
 */
class GatenAnkiModule(
    reactContext: com.facebook.react.bridge.ReactApplicationContext,
) : ReactContextBaseJavaModule(reactContext) {
    private val scope = bridgeScope()

    /** The safety net under the screen's own flushes: the app leaving the foreground sends. */
    private val lifecycle = object : LifecycleEventListener {
        override fun onHostResume() = Unit

        override fun onHostPause() = AnkiReview.flushInBackground(reactApplicationContext)

        override fun onHostDestroy() = AnkiReview.flushInBackground(reactApplicationContext)
    }

    private var pendingPick: Promise? = null

    private val activityListener: ActivityEventListener = object : BaseActivityEventListener() {
        override fun onActivityResult(activity: Activity, requestCode: Int, resultCode: Int, data: Intent?) {
            if (requestCode != PICK_IMAGE_REQUEST_CODE) return
            val promise = pendingPick ?: return
            pendingPick = null
            promise.resolve(data?.data?.takeIf { resultCode == Activity.RESULT_OK }?.toString())
        }
    }

    init {
        reactContext.addActivityEventListener(activityListener)
        GatenBridgeEmitter.attach(reactContext)
        reactContext.addLifecycleEventListener(lifecycle)
        // Ratings an earlier process was killed before sending go out as soon as the app is up.
        AnkiReview.flushInBackground(reactContext)
    }

    override fun getName(): String = NAME

    override fun invalidate() {
        reactApplicationContext.removeLifecycleEventListener(lifecycle)
        reactApplicationContext.removeActivityEventListener(activityListener)
        pendingPick?.resolve(null)
        pendingPick = null
        AnkiReview.flushInBackground(reactApplicationContext)
        scope.cancel()
    }

    /** Whether review can run here: `notInstalled`, `needsPermission` or `ready`. */
    @ReactMethod
    fun status(promise: Promise) {
        promise.resolve(
            when (AnkiReview.status(reactApplicationContext)) {
                AnkiStatus.NotInstalled -> "notInstalled"
                AnkiStatus.NeedsPermission -> "needsPermission"
                AnkiStatus.Ready -> "ready"
            }
        )
    }

    /** The deck "Add to Anki" exports into, the deck picker's default selection. */
    @ReactMethod
    fun getConfiguredDeckName(promise: Promise) {
        promise.resolve(AnkiReview.configuredDeckName(reactApplicationContext))
    }

    /**
     * Opens AnkiDroid itself — the Blocked screen's action for a collection that is not set up, the
     * media-files note and a refused answer alike. Resolves `true` when the launch intent was
     * started, `false` when AnkiDroid is invisible (`<queries>`, Android 11+) or launches nothing:
     * the same silent failure [com.gaten.app.ui.anki.AnkiReviewScreen.openAnkiDroid] has, so the
     * screen can hide the action rather than report an error.
     */
    @ReactMethod
    fun openAnkiDroid(promise: Promise) {
        val packageName = AddContentApi.getAnkiDroidPackageName(reactApplicationContext)
        val intent = packageName?.let {
            reactApplicationContext.packageManager.getLaunchIntentForPackage(it)
        }
        if (intent == null) {
            promise.resolve(false)
            return
        }
        // From the activity the intent lands on its own task stack, the way the Compose screen
        // opened it; from the application context a new task is required at all.
        val activity = getCurrentActivity()
        intent.addFlags(if (activity == null) Intent.FLAG_ACTIVITY_NEW_TASK else 0)
        try {
            if (activity != null) activity.startActivity(intent) else {
                reactApplicationContext.startActivity(intent)
            }
            promise.resolve(true)
        } catch (e: ActivityNotFoundException) {
            promise.resolve(false)
        }
    }

    /** Every deck AnkiDroid has, sorted the way the wrapped class sorts them; rejects on failure. */
    @ReactMethod
    fun decks(promise: Promise) {
        scope.launch {
            try {
                when (val result = AnkiReview.decks(reactApplicationContext)) {
                    is AnkiDecks.Available -> promise.resolve(result.decks.toDecksArray())
                    is AnkiDecks.Failed -> rejectFailure(promise, result.failure, result.detail)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                promise.reject(CODE_PROVIDER, e.message ?: "Anki failed", e)
            }
        }
    }

    /**
     * One count per Anki browser search, in order, with `null` for a search this AnkiDroid refuses.
     *
     * Read-only by construction: each search is answered from the provider's card search with an
     * `_id`-only projection, so nothing is rendered and nothing is written — no card is fetched, no
     * template is migrated, no queue token is armed and no answer is sent. A blank search, more
     * than [AnkiStats.MAX_QUERIES] searches, or one longer than [AnkiStats.MAX_QUERY_LENGTH] is
     * rejected as `E_ANKI_STATS` before AnkiDroid is asked at all.
     */
    @ReactMethod
    fun counts(queries: ReadableArray?, promise: Promise) {
        val searches = try {
            requireNotNull(queries) { "a list of searches is required" }
                .toArrayList()
                .map { element ->
                    element as? String ?: throw IllegalArgumentException("a search must be a string")
                }
        } catch (e: IllegalArgumentException) {
            promise.reject(CODE_STATS, e.message ?: "bad searches", e)
            return
        }
        scope.launch {
            try {
                when (val result = AnkiStats.counts(reactApplicationContext, searches)) {
                    is AnkiStats.Counts.Available ->
                        promise.resolve(
                            Arguments.createArray().apply {
                                result.counts.forEach { count ->
                                    if (count == null) pushNull() else pushInt(count)
                                }
                            }
                        )

                    is AnkiStats.Counts.Failed ->
                        rejectFailure(promise, result.failure, result.detail)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: IllegalArgumentException) {
                promise.reject(CODE_STATS, e.message ?: "bad searches", e)
            } catch (e: Exception) {
                promise.reject(CODE_PROVIDER, e.message ?: "Anki failed", e)
            }
        }
    }

    /**
     * The next card to rate in [deckId].
     *
     * Resolves `{ kind: "due", token, noteId, ord, buttonLabels, mediaFiles }` — the token is the
     * only thing [grade] may answer with — or `{ kind: "empty" }` when nothing is due. Anything
     * else rejects with the queue's own failure.
     */
    @ReactMethod
    fun nextCard(deckId: Double, promise: Promise) {
        scope.launch {
            try {
                when (val queue = AnkiReview.nextCard(reactApplicationContext, deckId.toLong())) {
                    is AnkiQueue.Due -> promise.resolve(
                        Arguments.createMap().apply {
                            putString("kind", "due")
                            putDouble("token", queue.token.toDouble())
                            putDouble("noteId", queue.noteId.toDouble())
                            putInt("ord", queue.ord)
                            putArray("buttonLabels", queue.buttonLabels.toJsArray())
                            putArray("mediaFiles", queue.mediaFiles.toJsArray())
                            putDouble("flushedThrough", queue.flushedThrough.toDouble())
                            if (queue.remaining != null) {
                                putInt("remaining", queue.remaining)
                            } else {
                                putNull("remaining")
                            }
                        }
                    )

                    is AnkiQueue.Empty -> promise.resolve(
                        Arguments.createMap().apply {
                            putString("kind", "empty")
                            putDouble("flushedThrough", queue.flushedThrough.toDouble())
                        }
                    )

                    is AnkiQueue.Failed -> rejectHeld(
                        promise, queue.failure, queue.detail, queue.unsent, queue.flushedThrough
                    )
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                promise.reject(CODE_PROVIDER, e.message ?: "Anki failed", e)
            }
        }
    }

    /**
     * One card of the collection as AnkiDroid renders it: question and answer HTML, the note type's
     * CSS to place around them, and the note's fields in the note type's own order.
     */
    @ReactMethod
    fun card(noteId: Double, ord: Int, promise: Promise) {
        scope.launch {
            try {
                when (val card = AnkiReview.card(reactApplicationContext, noteId.toLong(), ord)) {
                    is AnkiReviewCard.Available -> promise.resolve(card.toJsMap())
                    is AnkiReviewCard.Failed -> rejectFailure(promise, card.failure, card.detail)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                promise.reject(CODE_PROVIDER, e.message ?: "Anki failed", e)
            }
        }
    }

    /**
     * Holds a rating of the card [token] was issued for: [ease] (1..the card's own button count),
     * after [timeTakenMs] spent on it. Nothing is sent to AnkiDroid yet.
     *
     * Resolves `{ result: "held", seq, flushedThrough }`, or `{ result: "ignored", flushedThrough }`
     * for a stale screen or a second tap. Rejects when the rating could not be written down.
     */
    @ReactMethod
    fun grade(token: Double, ease: Int, timeTakenMs: Double, promise: Promise) {
        scope.launch {
            try {
                when (
                    val result = AnkiReview.grade(
                        reactApplicationContext,
                        token.toLong(),
                        ease,
                        timeTakenMs.toLong()
                    )
                ) {
                    is AnkiGrade.Held -> promise.resolve(
                        Arguments.createMap().apply {
                            putString("result", "held")
                            putDouble("seq", result.seq.toDouble())
                            putDouble("flushedThrough", result.flushedThrough.toDouble())
                        }
                    )

                    is AnkiGrade.Ignored -> promise.resolve(
                        Arguments.createMap().apply {
                            putString("result", "ignored")
                            putDouble("flushedThrough", result.flushedThrough.toDouble())
                        }
                    )

                    is AnkiGrade.Failed -> rejectFailure(promise, result.failure, result.detail)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                promise.reject(CODE_PROVIDER, e.message ?: "Anki failed", e)
            }
        }
    }

    /**
     * Takes the newest held rating back. Resolves `{ kind: "undone", seq, token, noteId, ord,
     * buttonLabels, mediaFiles, flushedThrough }`, or `{ kind: "nothing", flushedThrough }`.
     */
    @ReactMethod
    fun undo(promise: Promise) {
        scope.launch {
            try {
                when (val result = AnkiReview.undo(reactApplicationContext)) {
                    is AnkiUndo.Undone -> promise.resolve(
                        Arguments.createMap().apply {
                            putString("kind", "undone")
                            putDouble("seq", result.seq.toDouble())
                            putDouble("token", result.token.toDouble())
                            putDouble("noteId", result.noteId.toDouble())
                            putInt("ord", result.ord)
                            putArray("buttonLabels", result.buttonLabels.toJsArray())
                            putArray("mediaFiles", result.mediaFiles.toJsArray())
                            putDouble("flushedThrough", result.flushedThrough.toDouble())
                            if (result.remaining != null) {
                                putInt("remaining", result.remaining)
                            } else {
                                putNull("remaining")
                            }
                        }
                    )

                    is AnkiUndo.Nothing -> promise.resolve(
                        Arguments.createMap().apply {
                            putString("kind", "nothing")
                            putDouble("flushedThrough", result.flushedThrough.toDouble())
                        }
                    )

                    is AnkiUndo.Failed -> rejectFailure(promise, result.failure, result.detail)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                promise.reject(CODE_PROVIDER, e.message ?: "Anki failed", e)
            }
        }
    }

    /**
     * Buries, suspends or deletes the card [token] was issued for: [action] is `bury`, `suspend` or
     * `delete`. Resolves `{ result: "done", flushedThrough }`, or `{ result: "ignored",
     * flushedThrough }` for a stale screen.
     */
    @ReactMethod
    fun cardAction(token: Double, action: String, promise: Promise) {
        val chosen = AnkiCardAction.entries.firstOrNull { it.name.equals(action, ignoreCase = true) }
        if (chosen == null) {
            promise.reject(CODE_PROVIDER, "Unknown card action: $action")
            return
        }
        scope.launch {
            try {
                when (val result = AnkiReview.act(reactApplicationContext, token.toLong(), chosen)) {
                    is AnkiActed.Done -> promise.resolve(
                        Arguments.createMap().apply {
                            putString("result", "done")
                            putDouble("flushedThrough", result.flushedThrough.toDouble())
                        }
                    )

                    is AnkiActed.Ignored -> promise.resolve(
                        Arguments.createMap().apply {
                            putString("result", "ignored")
                            putDouble("flushedThrough", result.flushedThrough.toDouble())
                        }
                    )

                    is AnkiActed.Failed -> rejectFailure(promise, result.failure, result.detail)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                promise.reject(CODE_PROVIDER, e.message ?: "Anki failed", e)
            }
        }
    }

    /**
     * Sends every held rating, oldest first. Resolves `{ flushedThrough }`; rejects with the failure
     * and `userInfo { unsent, flushedThrough }`, the unsent ratings staying held.
     */
    @ReactMethod
    fun flush(promise: Promise) {
        scope.launch {
            try {
                when (val result = AnkiReview.flush(reactApplicationContext)) {
                    is AnkiFlush.Flushed -> promise.resolve(
                        Arguments.createMap().apply {
                            putDouble("flushedThrough", result.flushedThrough.toDouble())
                        }
                    )

                    is AnkiFlush.Failed -> rejectHeld(
                        promise, result.failure, result.detail, result.unsent, result.flushedThrough
                    )
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                promise.reject(CODE_PROVIDER, e.message ?: "Anki failed", e)
            }
        }
    }

    /** [rejectFailure], saying how many ratings are still held. */
    private fun rejectHeld(
        promise: Promise,
        failure: AnkiReviewFailure,
        detail: String?,
        unsent: Int,
        flushedThrough: Long
    ) {
        promise.reject(
            "ANKI_${failure.name}",
            detail ?: failure.name,
            Arguments.createMap().apply {
                putInt("unsent", unsent)
                putDouble("flushedThrough", flushedThrough.toDouble())
            }
        )
    }

    /**
     * What the customise screen can offer: every deck name and every standard note type, as
     * `{ decks: string[], models: { [id: string]: string } }`.
     */
    @ReactMethod
    fun collection(promise: Promise) {
        scope.launch {
            try {
                AnkiExporter.collection(reactApplicationContext).fold(
                    onSuccess = { collection ->
                        val models = Arguments.createMap()
                        for ((id, name) in collection.models) {
                            models.putString(id.toString(), name)
                        }
                        promise.resolve(
                            Arguments.createMap().apply {
                                putArray("decks", collection.decks.toJsArray())
                                putMap("models", models)
                            }
                        )
                    },
                    onFailure = { promise.reject(CODE_EXPORT, it.message ?: "Anki failed", it) }
                )
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                promise.reject(CODE_EXPORT, e.message ?: "Anki failed", e)
            }
        }
    }

    /** The field names of the standard note type [modelId] names, in Anki's order. */
    @ReactMethod
    fun modelFields(modelId: Double, promise: Promise) {
        scope.launch {
            try {
                AnkiExporter.modelFields(reactApplicationContext, modelId.toLong()).fold(
                    onSuccess = { promise.resolve(it.toJsArray()) },
                    onFailure = { promise.reject(CODE_EXPORT, it.message ?: "Anki failed", it) }
                )
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                promise.reject(CODE_EXPORT, e.message ?: "Anki failed", e)
            }
        }
    }

    @ReactMethod
    fun addNote(card: ReadableMap, promise: Promise) {
        val ankiCard = card.toAnkiCard()
        val imageMode = card.optionalString("imageMode").orEmpty()
        val imageUri = card.optionalString("imageUri").orEmpty()
        val boxes = boxesOf(
            if (card.hasKey("sentenceBoxes") && !card.isNull("sentenceBoxes")) {
                card.getArray("sentenceBoxes")
            } else {
                null
            }
        )
        val cropToSentence = if (card.hasKey("cropToSentence") && !card.isNull("cropToSentence")) {
            card.getBoolean("cropToSentence")
        } else {
            true
        }
        val screenshot = BitmapRepository.getScreenshot()
        scope.launch {
            try {
                val result = AnkiExporter.add(
                    reactApplicationContext,
                    ankiCard,
                    image = { uploadImage(imageMode, imageUri, screenshot, boxes, cropToSentence) }
                )
                when (result) {
                    is AddResult.Added -> promise.resolve("added")
                    is AddResult.Duplicate -> promise.resolve("duplicate")
                    is AddResult.Failed -> promise.reject(CODE_ADD, result.message)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                promise.reject(CODE_ADD, e.message ?: "Adding the note failed", e)
            }
        }
    }

    private suspend fun uploadImage(
        imageMode: String,
        imageUri: String,
        screenshot: Bitmap?,
        boxes: List<Box>,
        cropToSentence: Boolean
    ): String? {
        val bytes = try {
            when (imageMode) {
                IMAGE_SPOTLIGHT, IMAGE_FULL -> screenshot?.let {
                    SentenceScreenshot.compressJpeg(
                        SentenceScreenshot.render(
                            it,
                            boxes,
                            spotlight = imageMode == IMAGE_SPOTLIGHT,
                            cropToSentence = cropToSentence
                        )
                    )
                }

                IMAGE_URI -> decodeImage(imageUri)?.let {
                    SentenceScreenshot.compressJpeg(
                        SentenceScreenshot.render(it, emptyList(), spotlight = false)
                    )
                }

                else -> null
            }
        } catch (e: Exception) {
            Log.w(TAG, "Preparing the card image failed", e)
            null
        } catch (e: OutOfMemoryError) {
            Log.w(TAG, "The card image is too large", e)
            null
        } ?: return null
        return AnkiExporter.uploadImageBytes(reactApplicationContext, bytes)
    }

    private fun decodeImage(imageUri: String): Bitmap? {
        if (imageUri.isEmpty()) return null
        val source = ImageDecoder.createSource(reactApplicationContext.contentResolver, Uri.parse(imageUri))
        return ImageDecoder.decodeBitmap(source) { decoder, info, _ ->
            decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
            val longEdge = maxOf(info.size.width, info.size.height)
            var sampleSize = 1
            while (longEdge / (sampleSize * 2) >= MAX_DECODE_DIMENSION) {
                sampleSize *= 2
            }
            decoder.setTargetSampleSize(sampleSize)
        }
    }

    @ReactMethod
    fun generateImagePreview(
        imageMode: String,
        sentenceBoxes: ReadableArray?,
        cropToSentence: Boolean,
        promise: Promise
    ) {
        val boxes = boxesOf(sentenceBoxes)
        val screenshot = BitmapRepository.getScreenshot()
        scope.launch {
            val uri = if (screenshot != null && (imageMode == IMAGE_SPOTLIGHT || imageMode == IMAGE_FULL)) {
                try {
                    val rendered = SentenceScreenshot.render(
                        screenshot,
                        boxes,
                        spotlight = imageMode == IMAGE_SPOTLIGHT,
                        maxDimension = PREVIEW_DIMENSION,
                        cropToSentence = cropToSentence
                    )
                    "data:image/jpeg;base64," +
                        Base64.encodeToString(SentenceScreenshot.compressJpeg(rendered), Base64.NO_WRAP)
                } catch (e: Exception) {
                    Log.w(TAG, "Rendering the image preview failed", e)
                    null
                } catch (e: OutOfMemoryError) {
                    Log.w(TAG, "The image preview is too large", e)
                    null
                }
            } else {
                null
            }
            promise.resolve(
                Arguments.createMap().apply {
                    putString("uri", uri)
                    putBoolean("hasScreenshot", screenshot != null)
                }
            )
        }
    }

    @ReactMethod
    fun hasScreenshot(promise: Promise) {
        promise.resolve(BitmapRepository.getScreenshot() != null)
    }

    @ReactMethod
    fun pickGalleryImage(promise: Promise) {
        val activity = getCurrentActivity()
        if (activity == null || LookupSheetHost.currentView() != null) {
            promise.resolve(null)
            return
        }
        activity.runOnUiThread {
            pendingPick?.resolve(null)
            pendingPick = promise
            val intent = Intent(Intent.ACTION_GET_CONTENT)
                .setType("image/*")
                .addCategory(Intent.CATEGORY_OPENABLE)
            try {
                activity.startActivityForResult(intent, PICK_IMAGE_REQUEST_CODE)
            } catch (e: ActivityNotFoundException) {
                pendingPick = null
                promise.resolve(null)
            }
        }
    }

    @ReactMethod
    fun hasAllCachedMedia(mediaFiles: ReadableArray, promise: Promise) {
        val filenames = stringsOf(mediaFiles)
        scope.launch {
            try {
                promise.resolve(AnkiMediaCache.hasAllCached(reactApplicationContext, filenames))
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "Checking the cached media failed", e)
                promise.resolve(false)
            }
        }
    }

    /**
     * What removing [card] from Anki would delete, for the confirmation. Writes nothing.
     * Rejects with `E_ANKI_REMOVE` and a localised message when the collection cannot be read.
     */
    @ReactMethod
    fun removalPlan(card: ReadableMap, promise: Promise) {
        scope.launch {
            try {
                AnkiExporter.removalPlan(reactApplicationContext, card.toAnkiCard()).fold(
                    onSuccess = { promise.resolve(it.toJsMap()) },
                    onFailure = { promise.reject(CODE_REMOVE, it.message, it) }
                )
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                promise.reject(CODE_REMOVE, e.message ?: "Removing the note failed", e)
            }
        }
    }

    /** Deletes the confirmed notes [noteIds] of [card]; rejects with `E_ANKI_REMOVE`. */
    @ReactMethod
    fun removeNotes(card: ReadableMap, noteIds: ReadableArray, promise: Promise) {
        val ids = (0 until noteIds.size()).mapTo(LinkedHashSet()) { noteIds.getDouble(it).toLong() }
        val ankiCard = card.toAnkiCard()
        scope.launch {
            try {
                when (val result = AnkiExporter.remove(reactApplicationContext, ankiCard, ids)) {
                    is RemoveResult.Removed -> promise.resolve(null)
                    is RemoveResult.Failed -> promise.reject(CODE_REMOVE, result.message)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                promise.reject(CODE_REMOVE, e.message ?: "Removing the note failed", e)
            }
        }
    }

    private fun ReadableMap.toAnkiCard() = AnkiCard(
        expression = getString("expression").orEmpty(),
        reading = getString("reading").orEmpty(),
        meaning = getString("meaning").orEmpty(),
        sentence = optionalString("sentence").orEmpty(),
        sentenceFront = hasKey("sentenceFront") && !isNull("sentenceFront") && getBoolean("sentenceFront")
    )

    private fun ReadableMap.optionalString(key: String): String? =
        if (hasKey(key) && !isNull(key)) getString(key) else null

    private fun boxesOf(array: ReadableArray?): List<Box> {
        if (array == null) return emptyList()
        return (0 until array.size()).mapNotNull { index ->
            val map = if (array.getType(index) == ReadableType.Map) array.getMap(index) else null
            map?.let {
                val edges = listOf("left", "top", "right", "bottom").map { key ->
                    if (it.hasKey(key) && it.getType(key) == ReadableType.Number) it.getDouble(key).toInt() else null
                }
                val (left, top, right, bottom) = edges.filterNotNull().takeIf { found -> found.size == 4 }
                    ?: return@mapNotNull null
                Box(left, top, right, bottom)
            }
        }
    }

    private fun RemovalPlan.toJsMap(): WritableMap = Arguments.createMap().apply {
        putArray("notes", Arguments.createArray().apply {
            notes.forEach { note ->
                pushMap(Arguments.createMap().apply {
                    putDouble("noteId", note.noteId.toDouble())
                    putInt("cardCount", note.cardCount)
                })
            }
        })
        putArray("decks", decks.toJsArray())
        putInt("keptMatches", keptMatches)
    }

    /**
     * Hands one entry to AnkiDroid's own add screen — the fallback for a word that cannot be
     * written through the provider, because the database permission is not granted.
     *
     * `entry` is `{ primary, kana, glosses, pos }`; the shared note is built exactly the way
     * [AnkiCard.from] builds it from a dictionary entry. Resolves `true` when AnkiDroid took the
     * share, `false` when nothing on the device can handle it (the caller says so).
     */
    @ReactMethod
    fun shareToAnkiDroid(entry: ReadableMap, promise: Promise) {
        val dictEntry = DictEntry(
            id = 0,
            primary = entry.getString("primary").orEmpty(),
            kanji = emptyList(),
            kana = stringsOf(entry.getArray("kana")),
            glosses = stringsOf(entry.getArray("glosses")),
            pos = stringsOf(entry.getArray("pos")),
            common = false
        )
        promise.resolve(AnkiExporter.shareFallback(reactApplicationContext, AnkiCard.from(dictEntry)))
    }

    /**
     * Whether [card] (`{ expression, reading, meaning }`) is already in the deck an add would
     * write to, judged against the saved settings — the duplicate check `addNote` would make,
     * offered on its own so the button can open saying "already in Anki". Resolves `false` on a
     * provider failure, a broken configuration or a vanished note type, never rejects.
     */
    @ReactMethod
    fun isDuplicate(card: ReadableMap, promise: Promise) {
        val ankiCard = card.toAnkiCard()
        scope.launch {
            promise.resolve(AnkiExporter.isDuplicate(reactApplicationContext, ankiCard))
        }
    }

    /**
     * Asks the reader for AnkiDroid's database permission, the way the Compose screens did when
     * their "Add to Anki" button was tapped under `needsPermission`. Resolves `true` when the
     * reader granted it, `false` when they did not or there is no permission-aware activity to ask
     * through. Nothing is exported on a grant — exporting stays the button's next tap.
     */
    @ReactMethod
    fun requestPermission(promise: Promise) {
        val activity = getCurrentActivity() as? PermissionAwareActivity
        if (activity == null) {
            promise.resolve(false)
            return
        }
        activity.requestPermissions(
            arrayOf(AddContentApi.READ_WRITE_PERMISSION),
            PERMISSION_REQUEST_CODE,
            object : PermissionListener {
                override fun onRequestPermissionsResult(
                    requestCode: Int,
                    permissions: Array<String>,
                    grantResults: IntArray
                ): Boolean {
                    promise.resolve(
                        grantResults.isNotEmpty() &&
                            grantResults[0] == PackageManager.PERMISSION_GRANTED
                    )
                    return true
                }
            }
        )
    }

    /** The saved export settings, plus [AnkiSettings.validationError]'s verdict on them. */
    @ReactMethod
    fun getPreferences(promise: Promise) {
        promise.resolve(AnkiPreferences.load(reactApplicationContext).toJsMap())
    }

    /** The selected review decks; null means all decks for existing installs. */
    @ReactMethod
    fun getStudyDeckIds(promise: Promise) {
        scope.launch {
            try {
                val ids = AnkiPreferences.loadStudyDeckIds(reactApplicationContext)
                if (ids == null) {
                    promise.resolve(null)
                } else {
                    promise.resolve(Arguments.createArray().apply { ids.forEach { pushDouble(it.toDouble()) } })
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                promise.reject(CODE_SETTINGS, e.message ?: "Could not read Anki study decks", e)
            }
        }
    }

    /** Saves selected review deck ids independently of the export destination. */
    @ReactMethod
    fun saveStudyDeckIds(ids: ReadableArray?, promise: Promise) {
        scope.launch {
            try {
                val selected = ids?.let { array ->
                    (0 until array.size()).map { index ->
                        require(!array.isNull(index) && array.getType(index) == ReadableType.Number) {
                            "Anki deck ids must be numbers"
                        }
                        val value = array.getDouble(index)
                        require(
                            value.isFinite() && value > 0.0 && value <= MAX_SAFE_JS_DECK_ID.toDouble() &&
                                value % 1.0 == 0.0
                        ) { "Anki deck ids must be positive safe integers" }
                        value.toLong()
                    }
                }
                AnkiPreferences.saveStudyDeckIds(reactApplicationContext, selected)
                promise.resolve(null)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                promise.reject(CODE_SETTINGS, e.message ?: "Could not save Anki study decks", e)
            }
        }
    }

    /**
     * Saves [settings], the same shape [getPreferences] answers with; the wrapped class normalises
     * the deck name and the tags on the way in. The stored values are judged by
     * [AnkiSettings.validationError] rather than replaced: an invalid configuration is saved as it
     * is and its error reported here, the way the customise screen behaves.
     */
    @ReactMethod
    fun savePreferences(settings: ReadableMap, promise: Promise) {
        val stored = AnkiPreferences.load(reactApplicationContext)
        val saved = AnkiSettings(
            deckName = settings.getString("deckName") ?: AnkiSettings.DEFAULT_DECK_NAME,
            tags = settings.getString("tags").orEmpty(),
            modelId = readable(settings, "modelId")?.toDouble()?.toLong(),
            modelFields = stringsOf(settings.getArray("modelFields")),
            fieldSources = stringsOf(settings.getArray("fieldSources"))
                .mapNotNull { source -> AnkiField.entries.firstOrNull { it.name == source } },
            front = settings.getString("front") ?: AnkiSettings.DEFAULT_FRONT,
            back = settings.getString("back") ?: AnkiSettings.DEFAULT_BACK,
            css = settings.getString("css") ?: AnkiSettings.DEFAULT_CSS,
            cardStyle = settings.optionalString("cardStyle")?.let(::parseCardStyle) ?: stored.cardStyle,
            imageMode = settings.optionalString("imageMode")?.let(::parseImageMode) ?: stored.imageMode,
            reviewButtons = settings.optionalString("reviewButtons")?.let(::parseReviewButtons) ?: stored.reviewButtons
        )
        AnkiPreferences.save(reactApplicationContext, saved)
        promise.resolve(saved.validationError()?.name)
    }

    private fun AnkiSettings.toJsMap(): WritableMap = Arguments.createMap().apply {
        putString("deckName", deckName)
        putString("tags", tags)
        if (modelId != null) putDouble("modelId", modelId.toDouble()) else putNull("modelId")
        putArray("modelFields", modelFields.toJsArray())
        putArray("fieldSources", fieldSources.map { it.name }.toJsArray())
        putString("front", front)
        putString("back", back)
        putString("css", css)
        putString("cardStyle", cardStyle.name)
        putString("imageMode", imageMode.name)
        putString("reviewButtons", reviewButtons.name)
        putString("validationError", validationError()?.name)
    }

    private fun AnkiDeck.toJsMap(): WritableMap = Arguments.createMap().apply {
        putDouble("id", id.toDouble())
        putString("name", name)
        putInt("newCount", newCount)
        putInt("learnCount", learnCount)
        putInt("reviewCount", reviewCount)
        putBoolean("filtered", filtered)
    }

    private fun List<AnkiDeck>.toDecksArray(): WritableArray =
        Arguments.createArray().apply { forEach { pushMap(it.toJsMap()) } }

    private fun AnkiReviewCard.Available.toJsMap(): WritableMap = Arguments.createMap().apply {
        putDouble("noteId", noteId.toDouble())
        putDouble("modelId", modelId.toDouble())
        putInt("ord", ord)
        putString("deckName", deckName)
        putString("question", question)
        putString("answer", answer)
        putString("css", css)
        putArray("fieldNames", fieldNames.toJsArray())
        putArray("fields", fields.toJsArray())
        putBoolean("typedAnswer", typedAnswer)
    }

    private fun List<String>.toJsArray(): WritableArray =
        Arguments.createArray().apply { forEach { pushString(it) } }

    /** The value at [key] when it is present and not null; JS `null` and absence are the same. */
    private fun readable(map: ReadableMap, key: String): Double? =
        if (map.hasKey(key) && !map.isNull(key)) map.getDouble(key) else null

    /** The strings of a JS array; a missing array is no strings. */
    private fun stringsOf(array: com.facebook.react.bridge.ReadableArray?): List<String> =
        array?.toArrayList()?.filterIsInstance<String>().orEmpty()

    companion object {
        const val NAME = "GatenAnki"

        private const val CODE_PROVIDER = "E_ANKI_PROVIDER"
        private const val CODE_STATS = "E_ANKI_STATS"
        private const val CODE_EXPORT = "E_ANKI_EXPORT"
        private const val CODE_ADD = "E_ANKI_ADD"
        private const val CODE_REMOVE = "E_ANKI_REMOVE"
        private const val CODE_SETTINGS = "E_ANKI_SETTINGS"
        private const val PERMISSION_REQUEST_CODE = 5417
        private const val PICK_IMAGE_REQUEST_CODE = 5418
        private const val IMAGE_SPOTLIGHT = "spotlight"
        private const val IMAGE_FULL = "full"
        private const val IMAGE_URI = "uri"
        private const val PREVIEW_DIMENSION = 640
        private const val MAX_DECODE_DIMENSION = 1080
        private const val TAG = "Gaten"
        private const val MAX_SAFE_JS_DECK_ID = 9_007_199_254_740_991L
    }
}
