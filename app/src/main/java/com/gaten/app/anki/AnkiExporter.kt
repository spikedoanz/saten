/*
 * Gaten
 * Copyright (C) 2026 Anurag Raut
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package com.gaten.app.anki

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.util.Log
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import com.ichi2.anki.FlashCardsContract
import com.ichi2.anki.api.AddContentApi
import com.ichi2.anki.api.NoteInfo
import com.gaten.app.R
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

private const val TAG = "Gaten"

/** AnkiDroid's model type for a standard note type. A cloze note type (1) carries its own markup. */
private const val STANDARD_MODEL_TYPE = 0

/** How many hex characters of a layout's fingerprint the note type it creates is named after. */
private const val NAME_FINGERPRINT_LENGTH = 16

/** Whether "Add to Anki" can do anything on this device. */
sealed interface AnkiStatus {
    /** AnkiDroid is not installed; the result sheet hides the action. */
    data object NotInstalled : AnkiStatus

    /** AnkiDroid is installed but has not been granted its database permission yet. */
    data object NeedsPermission : AnkiStatus

    /** AnkiDroid is installed and granted; adding needs no further prompt. */
    data object Ready : AnkiStatus
}

/** How one add attempt ended. */
sealed interface AddResult {
    data object Added : AddResult

    /** The note is already in the collection; nothing was written. */
    data object Duplicate : AddResult

    /** [message] is localised and meant for a toast. */
    data class Failed(val message: String) : AddResult
}

/** One note a removal would delete. */
data class RemovableNote(
    val noteId: Long,
    /** How many cards go with it. */
    val cardCount: Int
)

/** What removing a word from Anki would do, read from the collection before the reader confirms it. */
data class RemovalPlan(
    val notes: List<RemovableNote>,
    /** The decks the cards of [notes] are in now, not the configured one; empty if any can't be named. */
    val decks: List<String>,
    /** Duplicate matches that are another word's note — a different spelling or reading — and are kept. */
    val keptMatches: Int
)

/** How one removal ended. */
sealed interface RemoveResult {
    data object Removed : RemoveResult

    /** [message] is localised and meant for the screen. */
    data class Failed(val message: String) : RemoveResult
}

/** What an add attempt reports, before the exporter maps it onto a localised [AddResult]. */
internal enum class AddOutcome { DUPLICATE, ADDED, FAILED }

/** What the customise screen can offer from the AnkiDroid collection Gaten is talking to. */
data class AnkiCollection(
    /** Deck names as AnkiDroid spells them, case-insensitively sorted. */
    val decks: List<String>,
    /** Note type ids and names, standard note types only, sorted by name. */
    val models: Map<Long, String>
)

/**
 * Adds looked-up words to AnkiDroid through its instant-add API, and takes them out again.
 *
 * [AddContentApi] talks to AnkiDroid's `flashcards` ContentProvider, not to a network service: the
 * export stays on-device, and the app's INTERNET permission is only ever used for the optional WaniKani reference pages (see the README). AnkiDroid must be
 * declared in the manifest's `<queries>` for that provider to be visible at all on Android 11+, and
 * a write needs its `READ_WRITE_DATABASE` permission. The
 * overlay is drawn from the accessibility service, which can check that permission but never ask for
 * it, so [shareFallback] is what covers the ungranted case.
 *
 * Where a note goes comes from [AnkiSettings]: the deck of the configured name, its tags, and either
 * Gaten's own note type carrying the configured templates or a note type the user picked. A note
 * type Gaten creates is named after the templates it holds and its id is cached per template
 * fingerprint, so editing a layout allocates a new note type instead of rewriting one the cards
 * already in the collection were built from. Every add re-checks what it is writing to: AnkiDroid
 * renumbers ids when a deck or note type is deleted, and a note type the user edited may no longer
 * report the fields the mapping was made for.
 */
object AnkiExporter {
    /** AnkiDroid's database permission, checked before every read and write. */
    private val PERMISSION: String = AddContentApi.READ_WRITE_PERMISSION

    /** The app's settings file shared with [AnkiPreferences]. */
    private const val PREFS_NAME = "gaten_settings"

    /** Deck id cache, kept only while AnkiDroid still reports that id under the configured deck name. */
    private const val KEY_DECK_ID = "anki_deck_id"

    private const val KEY_LEGACY_MODEL_ID = "anki_model_id"

    /** Note type id cache, one entry per template fingerprint. */
    private const val KEY_MODEL_ID_PREFIX = "anki_model_id:"

    /** Sentinel for "no cached id": AnkiDroid's ids are positive. */
    private const val NO_ID = -1L

    /** The single card template every Gaten note type gets. */
    private val CARD_TEMPLATE_NAMES = arrayOf(AnkiSettings.DEFAULT_DECK_NAME)

    /** Gaten's note types are sorted by their first field, the one AnkiDroid checks duplicates on. */
    private const val SORT_FIELD_INDEX = 0

    /** AnkiDroid's package, addressed by the share fallback. */
    private const val ANKI_DROID_PACKAGE = "com.ichi2.anki"

    private const val FILE_PROVIDER_SUFFIX = ".fileprovider"

    /**
     * Serializes adds and duplicate checks, so two taps on the same word cannot both create the deck
     * or the note type, nor both write the same note.
     */
    private val addLock = Mutex()

    /**
     * Whether the result sheet should offer the action, and whether it has to ask for the database
     * permission first.
     *
     * AnkiDroid is only visible to [AddContentApi.getAnkiDroidPackageName] because the manifest
     * declares it in `<queries>`; without that this reports [AnkiStatus.NotInstalled] on Android 11+
     * even with AnkiDroid installed.
     */
    fun status(context: Context): AnkiStatus = ankiStatus(
        installed = AddContentApi.getAnkiDroidPackageName(context) != null,
        permissionGranted = granted(context)
    )

    /**
     * The decks and standard note types the customise screen offers, from two provider queries. A
     * cloze note type is left out — its text has to carry `{{c1::…}}` markup Gaten never produces.
     *
     * Reads nothing without AnkiDroid's database permission and writes nothing at all. Every
     * AnkiDroid call is a provider round-trip, so this runs on [Dispatchers.IO] and fails by result.
     */
    suspend fun collection(context: Context): Result<AnkiCollection> = withContext(Dispatchers.IO) {
        if (!granted(context)) return@withContext Result.failure(missingPermission())
        try {
            val models = standardModels(context).entries
                .sortedBy { it.value.name.lowercase() }
                .associate { it.key to it.value.name }
            // A provider that cannot list decks is reported, never presented as an empty collection.
            val decks = AddContentApi(context).deckList
                ?: error("AnkiDroid did not return its decks")
            Result.success(
                AnkiCollection(
                    decks = decks.values.filterNotNull().sortedBy { it.lowercase() },
                    models = models
                )
            )
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "Reading AnkiDroid's decks and note types failed", e)
            Result.failure(e)
        }
    }

    /**
     * The field names of note type [modelId] in Anki's order, for the mapping the customise screen
     * builds. Fails when AnkiDroid has no such note type or it is a cloze note type; writes nothing.
     */
    suspend fun modelFields(context: Context, modelId: Long): Result<List<String>> =
        withContext(Dispatchers.IO) {
            if (!granted(context)) return@withContext Result.failure(missingPermission())
            try {
                val fields = standardModels(context)[modelId]?.fields
                if (fields == null) {
                    return@withContext Result.failure(
                        IllegalStateException("AnkiDroid has no standard note type $modelId")
                    )
                }
                Result.success(fields)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "Reading the fields of AnkiDroid note type $modelId failed", e)
                Result.failure(e)
            }
        }

    /**
     * Adds [card] to the deck in [settings], creating the deck — and, for Gaten's own note type, the
     * note type — on first use.
     *
     * Every AnkiDroid call is a provider round-trip, so this runs on [Dispatchers.IO], and adds are
     * serialized so two taps cannot both write the same note. It never throws but for cancellation:
     * a missing permission, a provider error, settings that no longer match the note type and a
     * rejected note all come back as [AddResult.Failed].
     */
    suspend fun add(
        context: Context,
        card: AnkiCard,
        settings: AnkiSettings = AnkiPreferences.load(context),
        image: (suspend () -> String?)? = null
    ): AddResult = withContext(Dispatchers.IO) {
        if (!granted(context)) {
            return@withContext AddResult.Failed(context.getString(R.string.anki_error_permission))
        }
        try {
            addLock.withLock {
                // Wrong deck, tags or mapping: nothing is written, and the user is pointed at the
                // customise screen rather than at a note Gaten guessed at.
                if (settings.validationError() != null) {
                    return@withLock AddResult.Failed(context.getString(R.string.anki_error_configuration))
                }
                val api = AddContentApi(context)
                val key = duplicateKey(settings.fields(card))
                if (key.isBlank()) {
                    return@withLock AddResult.Failed(context.getString(R.string.anki_error_empty_first_field))
                }
                val models = standardModels(context)
                // The note type is resolved — and a chosen one is checked against its fields —
                // before anything is created, so a note type the user edited in AnkiDroid cannot
                // leave a freshly created deck behind on its way to a failure.
                val reusable = activeModelId(context, api, models, settings, deckId = null, create = false)
                if (reusable == null && settings.modelId != null) {
                    return@withLock AddResult.Failed(context.getString(R.string.anki_error_configuration))
                }
                val deckId = ensureDeck(context, api, settings.deckName)
                    ?: return@withLock AddResult.Failed(context.getString(R.string.anki_error_deck))
                val modelId = reusable
                    ?: activeModelId(context, api, models, settings, deckId, create = true)
                    ?: return@withLock AddResult.Failed(context.getString(R.string.anki_error_model))
                // A provider that cannot answer the duplicate query must not be read as "no duplicate".
                val duplicates = duplicatesIn(
                    api,
                    listOf(modelId) + legacyIds(context, models, settings, modelId),
                    key
                )
                    ?: return@withLock AddResult.Failed(context.getString(R.string.anki_error_failed))
                val duplicate = duplicates.isNotEmpty()
                val added = !duplicate && api.addNote(
                    modelId,
                    deckId,
                    settings.fields(withImage(card, settings, image)),
                    settings.tagSet()
                ) != null
                when (addOutcome(duplicate, added)) {
                    AddOutcome.DUPLICATE -> AddResult.Duplicate
                    AddOutcome.ADDED -> AddResult.Added
                    AddOutcome.FAILED -> AddResult.Failed(context.getString(R.string.anki_error_failed))
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "Adding a note to AnkiDroid failed", e)
            AddResult.Failed(context.getString(R.string.anki_error_failed))
        }
    }

    /**
     * Whether [card] is already in the note type an add would write to, without creating a deck or a
     * note type.
     *
     * Resolves the note type and the duplicate key exactly as [add] does, so the two can never
     * disagree about what counts as a duplicate. A provider failure, settings that no longer match
     * the note type and a vanished note type all read as false, leaving [add] as the final guard.
     */
    suspend fun isDuplicate(
        context: Context,
        card: AnkiCard,
        settings: AnkiSettings = AnkiPreferences.load(context)
    ): Boolean = withContext(Dispatchers.IO) {
        if (!granted(context)) return@withContext false
        try {
            addLock.withLock {
                if (settings.validationError() != null) return@withLock false
                val api = AddContentApi(context)
                val key = duplicateKey(settings.fields(card))
                if (key.isBlank()) return@withLock false
                val ids = noteModelIds(context, api, settings)
                duplicatesIn(api, ids, key)?.isNotEmpty() == true
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "Checking for an existing AnkiDroid note failed", e)
            false
        }
    }

    /**
     * The notes removing [card] would delete, how many cards each has and which decks those are in.
     * Writes nothing.
     *
     * Starts from exactly the notes [isDuplicate] matches — the first field of the configured note
     * type, in every deck — and keeps only those [noteIsOfWord] recognises as this word's. A word
     * AnkiDroid no longer holds is an empty plan; a note or card that cannot be read is a failure,
     * never a guess. Unreadable deck names only leave [RemovalPlan.decks] empty.
     */
    suspend fun removalPlan(
        context: Context,
        card: AnkiCard,
        settings: AnkiSettings = AnkiPreferences.load(context)
    ): Result<RemovalPlan> = withContext(Dispatchers.IO) {
        if (!granted(context)) {
            return@withContext Result.failure(failure(context, R.string.anki_error_permission))
        }
        try {
            addLock.withLock {
                if (settings.validationError() != null) {
                    return@withLock Result.failure(failure(context, R.string.anki_error_configuration))
                }
                val api = AddContentApi(context)
                val models = standardModels(context)
                val modelId = activeModelId(context, api, models, settings, deckId = null, create = false)
                if (modelId == null && settings.modelId != null) {
                    return@withLock Result.failure(failure(context, R.string.anki_error_configuration))
                }
                val ids = listOfNotNull(modelId) + legacyIds(context, models, settings, modelId)
                val matches = duplicatesIn(api, ids, duplicateKey(settings.fields(card)))
                    ?: return@withLock Result.failure(failure(context, R.string.anki_error_remove))
                val own = matches.filter { noteIsOfWord(it.fields.asList(), card, settings) }
                val deckIds = mutableListOf<Long>()
                val notes = own.map { note ->
                    val cardDecks = cardDeckIds(context, note.id)
                        ?: return@withLock Result.failure(failure(context, R.string.anki_error_remove))
                    deckIds += cardDecks
                    RemovableNote(noteId = note.id, cardCount = cardDecks.size)
                }
                Result.success(
                    RemovalPlan(
                        notes = notes,
                        decks = if (notes.isEmpty()) emptyList() else deckNamesOf(deckIds, deckListOrNull(api)),
                        keptMatches = matches.size - own.size
                    )
                )
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "Reading the notes to remove from AnkiDroid failed", e)
            Result.failure(failure(context, R.string.anki_error_remove))
        }
    }

    /**
     * Deletes the notes [noteIds] — the ones the reader confirmed from a [removalPlan] — with all
     * their cards and review history.
     *
     * The match is made again under the settings in force: unless it names exactly those notes,
     * nothing is deleted. [AddContentApi] has no delete, so each note goes through the provider's
     * `notes/<id>` URI, and the match is read once more afterwards, so a delete AnkiDroid ignored is
     * never reported as done.
     */
    suspend fun remove(
        context: Context,
        card: AnkiCard,
        noteIds: Set<Long>,
        settings: AnkiSettings = AnkiPreferences.load(context)
    ): RemoveResult = withContext(Dispatchers.IO) {
        if (!granted(context)) {
            return@withContext RemoveResult.Failed(context.getString(R.string.anki_error_permission))
        }
        try {
            addLock.withLock {
                if (settings.validationError() != null) {
                    return@withLock RemoveResult.Failed(context.getString(R.string.anki_error_configuration))
                }
                val api = AddContentApi(context)
                val ids = noteModelIds(context, api, settings)
                if (ids.isEmpty()) {
                    return@withLock RemoveResult.Failed(context.getString(R.string.anki_error_remove_changed))
                }
                val key = duplicateKey(settings.fields(card))
                val before = duplicatesIn(api, ids, key)
                    ?: return@withLock RemoveResult.Failed(context.getString(R.string.anki_error_remove))
                val own = before.filter { noteIsOfWord(it.fields.asList(), card, settings) }
                if (!sameNotes(noteIds, own.map { it.id })) {
                    return@withLock RemoveResult.Failed(context.getString(R.string.anki_error_remove_changed))
                }
                for (noteId in noteIds) {
                    context.contentResolver.delete(noteUri(noteId), null, null)
                }
                val after = duplicatesIn(api, ids, key)
                if (after == null || after.any { it.id in noteIds }) {
                    RemoveResult.Failed(context.getString(R.string.anki_error_remove))
                } else {
                    RemoveResult.Removed
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "Removing a note from AnkiDroid failed", e)
            RemoveResult.Failed(context.getString(R.string.anki_error_remove))
        }
    }

    private fun duplicatesIn(api: AddContentApi, modelIds: List<Long>, key: String): List<NoteInfo>? {
        if (key.isBlank()) return emptyList()
        val notes = LinkedHashMap<Long, NoteInfo>()
        for (modelId in modelIds) {
            val found = api.findDuplicateNotes(modelId, key) ?: return null
            found.filterNotNull().forEach { notes[it.id] = it }
        }
        return notes.values.toList()
    }

    private fun noteModelIds(context: Context, api: AddContentApi, settings: AnkiSettings): List<Long> {
        val models = standardModels(context)
        val active = activeModelId(context, api, models, settings, deckId = null, create = false)
        if (active == null && settings.modelId != null) return emptyList()
        return listOfNotNull(active) + legacyIds(context, models, settings, active)
    }

    private fun legacyIds(
        context: Context,
        models: Map<Long, StandardModel>,
        settings: AnkiSettings,
        activeId: Long?
    ): List<Long> {
        if (settings.modelId != null) return emptyList()
        val cached = cachedId(context, KEY_LEGACY_MODEL_ID)
        return models.entries
            .filter { (id, model) ->
                id != activeId &&
                    model.fields == AnkiSettings.LEGACY_NOTE_FIELDS &&
                    (id == cached || isGatenModelName(model.name))
            }
            .map { it.key }
    }

    suspend fun uploadImageBytes(
        context: Context,
        bytes: ByteArray,
        preferredName: String = "gaten"
    ): String? = withContext(Dispatchers.IO) {
        if (!granted(context)) return@withContext null
        var tempFile: java.io.File? = null
        var uri: Uri? = null
        try {
            val ankiPackage = AddContentApi.getAnkiDroidPackageName(context) ?: return@withContext null
            val file = AnkiMediaCache.writeShareTempFile(context, bytes, preferredName)
            tempFile = file
            val shared = FileProvider.getUriForFile(context, context.packageName + FILE_PROVIDER_SUFFIX, file)
            uri = shared
            context.grantUriPermission(ankiPackage, shared, Intent.FLAG_GRANT_READ_URI_PERMISSION)
            val markup = AddContentApi(context).addMediaFromUri(shared, preferredName, "image")
            val filename = markup?.let(::mediaFilename) ?: return@withContext null
            try {
                AnkiMediaCache.saveCached(context, filename, bytes)
            } catch (e: Exception) {
                Log.w(TAG, "Caching an exported image failed", e)
            }
            filename
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "Adding an image to AnkiDroid failed", e)
            null
        } finally {
            uri?.let { context.revokeUriPermission(it, Intent.FLAG_GRANT_READ_URI_PERMISSION) }
            tempFile?.let { AnkiMediaCache.deleteShareTempFile(it) }
        }
    }

    private suspend fun withImage(
        card: AnkiCard,
        settings: AnkiSettings,
        image: (suspend () -> String?)?
    ): AnkiCard {
        if (image == null || !usesImage(settings)) return card
        val filename = image() ?: return card
        return card.copy(image = imageMarkup(filename))
    }

    private fun noteUri(noteId: Long): Uri =
        Uri.withAppendedPath(FlashCardsContract.Note.CONTENT_URI, noteId.toString())

    /** AnkiDroid's deck names by id, or null when it cannot list them. */
    private fun deckListOrNull(api: AddContentApi): Map<Long, String>? = try {
        api.deckList
    } catch (e: Exception) {
        Log.w(TAG, "Reading AnkiDroid's deck names failed", e)
        null
    }

    /** The deck of every card of note [noteId], one entry per card; null without an answer. */
    private fun cardDeckIds(context: Context, noteId: Long): List<Long>? {
        val cursor = context.contentResolver.query(
            Uri.withAppendedPath(noteUri(noteId), "cards"),
            arrayOf(FlashCardsContract.Card.DECK_ID),
            null,
            null,
            null
        ) ?: return null
        return cursor.use {
            val deck = it.getColumnIndexOrThrow(FlashCardsContract.Card.DECK_ID)
            buildList { while (it.moveToNext()) add(it.getLong(deck)) }
        }
    }

    private fun failure(context: Context, message: Int): Exception =
        IllegalStateException(context.getString(message))

    /**
     * Hands [card] to AnkiDroid's own share handler: the fallback for a word that cannot be written
     * through the provider, because the user declined the database permission or because the
     * overlay's service window has no way to ask for it. AnkiDroid opens its "add note" screen with
     * the word filled in and the user confirms it there, so this needs no permission from Gaten.
     *
     * The user picks the deck and the note type there, so [AnkiSettings] does not apply. Returns
     * false when nothing can handle the intent, so the caller can say so.
     */
    fun shareFallback(context: Context, card: AnkiCard): Boolean {
        val intent = Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            setPackage(ANKI_DROID_PACKAGE)
            // Started from the accessibility service, never from an activity, so it needs a task.
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            putExtra(Intent.EXTRA_SUBJECT, card.expression)
            putExtra(Intent.EXTRA_TEXT, shareText(card))
        }
        if (context.packageManager.resolveActivity(intent, PackageManager.MATCH_DEFAULT_ONLY) == null) {
            return false
        }
        return try {
            context.startActivity(intent)
            true
        } catch (e: ActivityNotFoundException) {
            Log.w(TAG, "No activity for the AnkiDroid share intent", e)
            false
        }
    }

    /**
     * The id of the note type an add would write to, or null when this configuration cannot be used:
     * a chosen note type AnkiDroid no longer reports, one that has become cloze, or one that now
     * reports fields other than the mapping was made for.
     *
     * [create] — an add, never a duplicate check — allocates Gaten's own note type when no usable one
     * is cached or already present; that, not a duplicate check, is where a note type is created.
     */
    private fun activeModelId(
        context: Context,
        api: AddContentApi,
        models: Map<Long, StandardModel>,
        settings: AnkiSettings,
        deckId: Long?,
        create: Boolean
    ): Long? {
        val chosen = settings.modelId
        if (chosen != null) {
            // Never a fallback from here: the mapping was built for this note type's fields.
            return chosen.takeIf { models[it]?.fields == settings.modelFields }
        }
        return managedModelId(context, api, models, settings, deckId, create)
    }

    private fun managedModelId(
        context: Context,
        api: AddContentApi,
        models: Map<Long, StandardModel>,
        settings: AnkiSettings,
        deckId: Long?,
        create: Boolean
    ): Long? {
        val expected = AnkiSettings.NOTE_FIELDS
        cachedId(context, modelCacheKey(settings))?.takeIf { models[it]?.fields == expected }?.let { return it }
        if (settings.isDefaultTemplates()) {
            val names = listOf(AnkiSettings.DEFAULT_DECK_NAME, UPGRADED_MODEL_NAME)
            models.entries.sortedBy { it.key }
                .firstOrNull { it.value.name in names && it.value.fields == expected }
                ?.let { return if (create) cacheModelId(context, settings, it.key) else it.key }
        }
        if (!create) return null
        // A note type remembers the deck its cards land in, so creating one needs the deck resolved.
        val deck = deckId ?: return null
        val created = api.addNewCustomModel(
            managedModelName(settings, models.values.map { it.name }),
            expected.toTypedArray(),
            CARD_TEMPLATE_NAMES,
            arrayOf(settings.front),
            arrayOf(settings.back),
            settings.css,
            deck,
            SORT_FIELD_INDEX
        ) ?: return null
        return cacheModelId(context, settings, created)
    }

    /**
     * The id of the deck in the settings, creating it when AnkiDroid reports no deck of that exact
     * name. The configured name wins over the cache: a deck the user renamed in AnkiDroid is a deck
     * Gaten should stop writing to, not one to keep by a stale id.
     */
    private fun ensureDeck(context: Context, api: AddContentApi, deckName: String): Long? {
        // No deck list, no deck: creating one on a guess would put the word in a deck of Gaten's own.
        val decks = api.deckList ?: return null
        resolveDeckId(cachedId(context, KEY_DECK_ID), decks, deckName)?.let {
            cacheId(context, KEY_DECK_ID, it)
            return it
        }
        val created = api.addNewDeck(deckName) ?: return null
        cacheId(context, KEY_DECK_ID, created)
        return created
    }

    /**
     * Every standard note type AnkiDroid reports, keyed by id, from one provider query. It is the
     * only way to tell a cloze note type from a standard one, because [AddContentApi]'s own model
     * list reports no types.
     *
     * A provider that returns no cursor throws instead of reading as an empty collection: an empty
     * list means "nothing to reuse, create one", and creating a second note type whenever AnkiDroid
     * hiccups is worse than failing the add.
     */
    private fun standardModels(context: Context): Map<Long, StandardModel> {
        val cursor = context.contentResolver.query(
            FlashCardsContract.Model.CONTENT_URI,
            arrayOf(
                FlashCardsContract.Model._ID,
                FlashCardsContract.Model.NAME,
                FlashCardsContract.Model.TYPE,
                FlashCardsContract.Model.FIELD_NAMES
            ),
            null,
            null,
            null
        ) ?: error("AnkiDroid did not return its note types")
        try {
            val models = LinkedHashMap<Long, StandardModel>()
            val id = cursor.getColumnIndexOrThrow(FlashCardsContract.Model._ID)
            val name = cursor.getColumnIndexOrThrow(FlashCardsContract.Model.NAME)
            val type = cursor.getColumnIndexOrThrow(FlashCardsContract.Model.TYPE)
            val fields = cursor.getColumnIndexOrThrow(FlashCardsContract.Model.FIELD_NAMES)
            while (cursor.moveToNext()) {
                if (cursor.getInt(type) != STANDARD_MODEL_TYPE) continue
                models[cursor.getLong(id)] = StandardModel(
                    name = cursor.getString(name).orEmpty(),
                    fields = cursor.getString(fields).orEmpty().split(ANKI_FIELD_SEPARATOR)
                )
            }
            return models
        } finally {
            cursor.close()
        }
    }

    private fun cacheModelId(context: Context, settings: AnkiSettings, id: Long): Long {
        cacheId(context, modelCacheKey(settings), id)
        return id
    }

    /** The id cache key of [settings]'s exact templates. */
    private fun modelCacheKey(settings: AnkiSettings): String = KEY_MODEL_ID_PREFIX + settings.templateKey()

    private fun cachedId(context: Context, key: String): Long? =
        prefs(context).getLong(key, NO_ID).takeIf { it != NO_ID }

    private fun cacheId(context: Context, key: String, id: Long) {
        prefs(context).edit().putLong(key, id).apply()
    }

    private fun granted(context: Context): Boolean =
        ContextCompat.checkSelfPermission(context, PERMISSION) == PackageManager.PERMISSION_GRANTED

    private fun prefs(context: Context) =
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    /** A note type AnkiDroid can be written to: its name, and the field names it reports, in order. */
    private data class StandardModel(val name: String, val fields: List<String>)
}

/** The failure [AnkiExporter.collection] and [AnkiExporter.modelFields] report without the permission. */
private fun missingPermission(): Exception =
    IllegalStateException("AnkiDroid's database permission is not granted")

/**
 * What [AnkiExporter.status] reports for a device, given what the platform said. Pure, so all three
 * branches are unit-tested without one.
 */
internal fun ankiStatus(installed: Boolean, permissionGranted: Boolean): AnkiStatus = when {
    !installed -> AnkiStatus.NotInstalled
    !permissionGranted -> AnkiStatus.NeedsPermission
    else -> AnkiStatus.Ready
}

/** What one add attempt reports, before the exporter maps it onto a localised [AddResult]. Pure. */
internal fun addOutcome(duplicate: Boolean, added: Boolean): AddOutcome = when {
    duplicate -> AddOutcome.DUPLICATE
    added -> AddOutcome.ADDED
    else -> AddOutcome.FAILED
}

/**
 * The deck id to keep using: the cached one while AnkiDroid still reports it under [deckName], else
 * the first deck it lists under that exact name, else null so the caller creates the deck. Pure.
 */
internal fun resolveDeckId(cachedId: Long?, decks: Map<Long, String>, deckName: String): Long? =
    cachedId?.takeIf { decks[it] == deckName }
        ?: decks.entries.firstOrNull { it.value == deckName }?.key

/**
 * The unique names of the decks [deckIds], in order of appearance. Empty when any of them has no
 * name in [names], so a partial list is never shown as the whole. Pure.
 */
internal fun deckNamesOf(deckIds: List<Long>, names: Map<Long, String>?): List<String> {
    val found = deckIds.distinct().map { names?.get(it)?.takeIf(String::isNotBlank) ?: return emptyList() }
    return found.distinct()
}

/**
 * The value AnkiDroid matches a duplicate note against: the first field of the note
 * (`AddContentApi.findDuplicateNotes`). [AnkiSettings.fields] puts the first mapped field first, so
 * whichever source the user mapped there is the duplicate key of a chosen note type. Pure, and shared
 * by an add and a duplicate check so the two cannot disagree.
 */
internal fun duplicateKey(fields: Array<String>): String = fields.firstOrNull().orEmpty()

/**
 * Whether a duplicate match is really [card]'s note, and so may be deleted with it.
 *
 * The duplicate check compares the first field alone, which two different words can share: a
 * homograph read another way, or — when a chosen note type starts with the reading or the meaning —
 * any homophone or synonym. A note is this word's only if every field mapped to the expression
 * holds its spelling, and no field mapped to the reading holds a different one. Markup and escaping
 * are ignored; an empty reading contradicts nothing. Pure.
 */
internal fun noteIsOfWord(noteFields: List<String>, card: AnkiCard, settings: AnkiSettings): Boolean {
    val sources = fieldSourcesOf(settings, noteFields.size)
    if (noteFields.size != sources.size) return false
    val expression = plainText(card.expression)
    val reading = plainText(card.reading)
    val expressionFields = sources.indices.filter { sources[it] == AnkiField.EXPRESSION }
    if (expression.isEmpty() || expressionFields.isEmpty()) return false
    if (expressionFields.any { plainText(noteFields[it]) != expression }) return false
    if (reading.isEmpty()) return true
    return sources.indices
        .filter { sources[it] == AnkiField.READING }
        .map { plainText(noteFields[it]) }
        .all { it.isEmpty() || it == reading }
}

/** Whether the notes matched now are exactly the ones the reader confirmed. Pure. */
internal fun sameNotes(confirmed: Set<Long>, matched: List<Long>): Boolean =
    confirmed.isNotEmpty() && matched.toSet() == confirmed

private fun fieldSourcesOf(settings: AnkiSettings, noteSize: Int): List<AnkiField> {
    if (settings.modelId != null) return settings.fieldSources
    val word = listOf(AnkiField.EXPRESSION, AnkiField.READING, AnkiField.MEANING)
    return if (noteSize == AnkiSettings.LEGACY_NOTE_FIELDS.size) {
        word
    } else {
        word + listOf(AnkiField.SENTENCE, AnkiField.IMAGE, AnkiField.EMPTY)
    }
}

internal fun usesImage(settings: AnkiSettings): Boolean =
    settings.modelId == null || AnkiField.IMAGE in settings.fieldSources

private val IMAGE_SOURCE = Regex("src=\"([^\"]+)\"")

internal fun mediaFilename(markup: String): String? {
    val value = IMAGE_SOURCE.find(markup)?.groupValues?.get(1) ?: markup
    val name = value.trim().trimStart('/')
    return name.takeIf { it.isNotEmpty() && '/' !in it && '<' !in it }
}

internal fun imageMarkup(filename: String): String = "<img src=\"$filename\">"

private const val UPGRADED_MODEL_NAME = "Gaten v2"

private val FINGERPRINT_MODEL_NAME = Regex("Gaten [0-9a-f]{16}\\+*")

internal fun isGatenModelName(name: String): Boolean =
    name.trimEnd('+') == AnkiSettings.DEFAULT_DECK_NAME || FINGERPRINT_MODEL_NAME.matches(name)

/** A field value as the reader sees it: no markup, escaping undone, `&amp;` last so only once. */
private fun plainText(value: String): String = value
    .replace(Regex("<[^>]+>"), "")
    .replace("&nbsp;", " ")
    .replace("&lt;", "<")
    .replace("&gt;", ">")
    .replace("&amp;", "&")
    .trim()

/**
 * [card] as AnkiDroid's share sheet takes it: the fields the card carries, one per line, without the
 * HTML Anki renders them with.
 *
 * The share sheet is plain text, so the inline markup comes off and the escaping Anki fields need is
 * undone — `&lt;` in a gloss is a printed "<", which is exactly what this text has to show. `&amp;`
 * is decoded last so that decoding happens once: turning it into `&` first would make a literal
 * "&lt;" in the dictionary text come out as "<". Empty fields are left out, as with the note itself.
 */
internal fun shareText(card: AnkiCard): String =
    listOf(card.reading, card.meaning)
        .filter { it.isNotEmpty() }
        .joinToString("\n")
        .replace("<br>", "\n")
        .replace(Regex("<[^>]+>"), "")
        .replace("&lt;", "<")
        .replace("&gt;", ">")
        .replace("&amp;", "&")

internal fun managedModelName(settings: AnkiSettings, existingNames: Collection<String> = emptyList()): String =
    if (!settings.isDefaultTemplates()) {
        AnkiSettings.DEFAULT_DECK_NAME + " " + settings.templateKey().take(NAME_FINGERPRINT_LENGTH)
    } else if (AnkiSettings.DEFAULT_DECK_NAME in existingNames) {
        UPGRADED_MODEL_NAME
    } else {
        AnkiSettings.DEFAULT_DECK_NAME
    }
