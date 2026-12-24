/*
 * Gaten
 * Copyright (C) 2026 Anurag Raut
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package com.gaten.app.wanikani

import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.net.URI

/**
 * Lesson batches, the Apprentice pause, resuming a batch, and vocabulary audio: the rules, checked
 * on a plain JVM with the API stood in for.
 */
class WaniKaniWave2Test {

    @get:Rule
    val folder = TemporaryFolder()

    private val dir by lazy { File(folder.root, "wanikani") }

    private fun client(api: WaniKaniApi) = WaniKaniClient(dir, Creds(), api) { 0L }

    // --- batch size ---------------------------------------------------------------------------

    @Test
    fun `the account's lessons batch size is decoded from the user preferences`() {
        assertEquals(10, decodeEntitlement(WaniKaniJson.user(lessonsBatchSize = 10))!!.lessonsBatchSize)
        assertEquals(3, decodeEntitlement(WaniKaniJson.user(lessonsBatchSize = 3))!!.lessonsBatchSize)
        assertNull(decodeEntitlement(WaniKaniJson.user(lessonsBatchSize = null))!!.lessonsBatchSize)
        // A number WaniKani could not have sent is no preference.
        assertNull(decodeEntitlement(WaniKaniJson.user(lessonsBatchSize = 99))!!.lessonsBatchSize)
        // It survives the cache round trip.
        val cached = decodeCachedEntitlement(decodeEntitlement(WaniKaniJson.user(lessonsBatchSize = 7))!!.toJson())!!
        assertEquals(7, cached.lessonsBatchSize)
    }

    @Test
    fun `the batch is the account's size, defaulting to five, capped by the daily budget`() {
        assertEquals(8, lessonBatchSize(8, 15))
        assertEquals(DEFAULT_LESSON_BATCH, lessonBatchSize(null, 15))
        assertEquals(DEFAULT_LESSON_BATCH, lessonBatchSize(0, 15))
        assertEquals(DEFAULT_LESSON_BATCH, lessonBatchSize(40, 15))
        assertEquals(3, lessonBatchSize(8, 3))
        assertEquals(0, lessonBatchSize(8, 0))
        assertEquals(8, lessonBatchSize(8, NO_LESSON_BUDGET))
    }

    @Test
    fun `the queue cuts the batch from the account's preference and the daily budget`() = runBlocking {
        val api = lessonApi(user = WaniKaniJson.user(lessonsBatchSize = 8), vocabularyCount = 12)
        val c = client(api)
        c.connect(TOKEN)
        val full = c.lessonsQueue(NO_LESSON_BUDGET) as WaniKaniLessonQueue.Available
        assertEquals(8, full.batchSize)
        val capped = c.lessonsQueue(dailyBudget = 3) as WaniKaniLessonQueue.Available
        assertEquals(3, capped.batchSize)
    }

    @Test
    fun `an unreadable user falls back to the last stored size and then to five`() = runBlocking {
        val api = lessonApi(user = WaniKaniJson.user(lessonsBatchSize = null), vocabularyCount = 12)
        val c = client(api)
        c.connect(TOKEN)
        assertEquals(5, (c.lessonsQueue() as WaniKaniLessonQueue.Available).batchSize)
        // The user read now fails: the size stored with the entitlement is used, which here is none.
        api.userFails = true
        assertEquals(5, (c.lessonsQueue() as WaniKaniLessonQueue.Available).batchSize)
    }

    // --- radical / kanji guarantee ------------------------------------------------------------

    @Test
    fun `a batch of only vocabulary gets the first radical or kanji from further down`() {
        val queue = listOf(
            item(1, "vocabulary"), item(2, "vocabulary"), item(3, "kana_vocabulary"),
            item(4, "vocabulary"), item(5, "kanji"), item(6, "radical"), item(7, "vocabulary")
        )
        val arranged = arrangeLessonBatch(queue, 4)
        // The kanji comes to the front; everything else keeps WaniKani's order.
        assertEquals(listOf(5, 1, 2, 3, 4, 6, 7), arranged.map { it.subjectId })
        assertTrue(arranged.take(4).any { it.type == "kanji" || it.type == "radical" })
    }

    @Test
    fun `the order is untouched when the batch has a radical or kanji, or the queue has none`() {
        val withKanji = listOf(item(1, "vocabulary"), item(2, "kanji"), item(3, "vocabulary"), item(4, "radical"))
        assertEquals(withKanji, arrangeLessonBatch(withKanji, 2))
        val onlyVocab = listOf(item(1, "vocabulary"), item(2, "vocabulary"), item(3, "vocabulary"))
        assertEquals(onlyVocab, arrangeLessonBatch(onlyVocab, 2))
        // A batch that is the whole queue has nothing to bring forward.
        assertEquals(onlyVocab, arrangeLessonBatch(onlyVocab, 5))
        assertEquals(withKanji, arrangeLessonBatch(withKanji, 0))
    }

    @Test
    fun `the queue the client returns carries the guarantee`() = runBlocking {
        val api = lessonApi(
            user = WaniKaniJson.user(lessonsBatchSize = 3), vocabularyCount = 5, trailingKanji = true
        )
        val c = client(api)
        c.connect(TOKEN)
        val queue = c.lessonsQueue() as WaniKaniLessonQueue.Available
        assertEquals(3, queue.batchSize)
        assertTrue(queue.items.take(3).any { it.type == "kanji" })
    }

    // --- Apprentice gate ----------------------------------------------------------------------

    @Test
    fun `apprentice counts stages one to four, unhidden`() {
        fun a(id: Int, stage: Int, hidden: Boolean = false) =
            StoredAssignment(id, id, stage, 0, 1, 1, 0, 0, hidden)
        val all = listOf(a(1, 0), a(2, 1), a(3, 4), a(4, 5), a(5, 2, hidden = true), a(6, 9), a(7, 3))
        assertEquals(3, apprenticeCount(all))
    }

    @Test
    fun `the gate pauses only above the limit and never when off`() {
        assertFalse(WaniKaniLessonGate(500, 0).paused)
        assertFalse(WaniKaniLessonGate(150, 150).paused)
        assertTrue(WaniKaniLessonGate(212, 150).paused)
    }

    @Test
    fun `the gate is computed from the local assignment store without a request`() = runBlocking {
        val api = lessonApi(user = WaniKaniJson.user(), vocabularyCount = 2, apprentice = 7)
        val c = client(api)
        c.connect(TOKEN)
        c.lessonsQueue() // syncs the assignments into the store
        val requests = api.requests.size
        val overview = c.lessonOverview(apprenticeLimit = 5)!!
        assertEquals(7, overview.gate.apprentice)
        assertTrue(overview.gate.paused)
        assertFalse(c.lessonOverview(apprenticeLimit = 0)!!.gate.paused)
        assertFalse(c.lessonOverview(apprenticeLimit = 50)!!.gate.paused)
        assertEquals(requests, api.requests.size)
    }

    @Test
    fun `the apprentice setting accepts off or 50 to 300 in steps of 25`() {
        assertTrue(isValidApprenticePause(0))
        assertTrue(isValidApprenticePause(50))
        assertTrue(isValidApprenticePause(175))
        assertTrue(isValidApprenticePause(300))
        assertFalse(isValidApprenticePause(25))
        assertFalse(isValidApprenticePause(60))
        assertFalse(isValidApprenticePause(325))
        val storage = MapStorage()
        val prefs = WaniKaniLessonPreferences(storage)
        assertEquals(WaniKaniLessonPreferences.Snapshot(0, WaniKaniVoice.FEMALE, false), prefs.read())
        assertEquals(150, prefs.setApprenticePause(150).apprenticePause)
        assertEquals(WaniKaniVoice.ALTERNATE, prefs.setVoice(WaniKaniVoice.ALTERNATE).voice)
        assertTrue(prefs.setAutoplay(true).autoplay)
        runCatching { prefs.setApprenticePause(60) }.let { assertTrue(it.isFailure) }
        storage.ints["apprentice_pause"] = 61
        assertEquals(0, prefs.read().apprenticePause)
    }

    // --- resume -------------------------------------------------------------------------------

    @Test
    fun `a saved batch round trips and rejects what it cannot trust`() {
        val saved = WaniKaniSavedLesson(listOf(4, 5, 6), "quizzing", 0, 0, 1, "reading", 1, 2, true)
        assertEquals(saved, decodeSavedLesson(saved.toJson()))
        assertNull(decodeSavedLesson("{}"))
        assertNull(decodeSavedLesson("""{"v":1,"subjects":[],"phase":"teaching"}"""))
        assertNull(decodeSavedLesson("""{"v":1,"subjects":[1,1],"phase":"teaching"}"""))
        assertNull(decodeSavedLesson("""{"v":1,"subjects":[1],"phase":"nope"}"""))
    }

    @Test
    fun `a saved quiz queue round trips and loses only what no longer waits`() {
        fun prompt(id: Int, part: String) = WaniKaniSavedPrompt(id, part)
        val saved = WaniKaniSavedLesson(
            listOf(10, 20, 30), "quizzing", 0, 0, 2, "reading", 1, 0, false,
            queue = listOf(prompt(30, "reading"), prompt(20, "reading"), prompt(10, "meaning")),
            done = listOf(prompt(20, "meaning"), prompt(30, "meaning"))
        )
        assertEquals(saved, decodeSavedLesson(saved.toJson()))

        val resumed = reviseSavedLesson(saved, listOf(item(10, "kanji"), item(30, "vocabulary")))!!.saved
        assertEquals(listOf(prompt(30, "reading"), prompt(10, "meaning")), resumed.queue)
        assertEquals(listOf(prompt(30, "meaning")), resumed.done)
        assertEquals(1, resumed.quizIndex)

        // A record from before the queue has neither, and damaged entries are dropped one by one.
        val old = decodeSavedLesson("""{"v":1,"subjects":[1],"phase":"quizzing"}""")!!
        assertEquals(emptyList<WaniKaniSavedPrompt>(), old.queue)
        assertEquals(emptyList<WaniKaniSavedPrompt>(), old.done)
        val damaged = decodeSavedLesson(
            """{"v":1,"subjects":[1],"phase":"quizzing","queue":[{"subject":9,"part":"meaning"},""" +
                """{"subject":1,"part":"nope"},3,{"subject":1,"part":"meaning"},{"subject":1,"part":"meaning"}]}"""
        )!!
        assertEquals(listOf(prompt(1, "meaning")), damaged.queue)
    }

    @Test
    fun `resume drops what was started elsewhere and keeps the reader's place`() {
        val queue = listOf(item(10, "kanji"), item(30, "vocabulary"), item(40, "vocabulary"), item(50, "radical"))
        // 20 was started elsewhere; the reader is on 30 (index 2 of [10, 20, 30, 40]).
        val saved = WaniKaniSavedLesson(listOf(10, 20, 30, 40), "quizzing", 0, 0, 2, "reading", 1, 0, false)
        val resumed = reviseSavedLesson(saved, queue)!!
        assertEquals(listOf(10, 30, 40), resumed.items.map { it.subjectId })
        assertEquals(1, resumed.saved.quizIndex)
        assertEquals("reading", resumed.saved.part)
        assertEquals(1, resumed.saved.incorrectMeaning)
        assertEquals(listOf(10, 30, 40), resumed.saved.subjectIds)
    }

    @Test
    fun `a dropped subject under the reader sends them to the start of the next one`() {
        val queue = listOf(item(10, "kanji"), item(40, "vocabulary"))
        val quiz = WaniKaniSavedLesson(listOf(10, 20, 40), "quizzing", 0, 0, 1, "reading", 2, 1, true)
        val resumedQuiz = reviseSavedLesson(quiz, queue)!!
        assertEquals(1, resumedQuiz.saved.quizIndex)
        assertEquals("meaning", resumedQuiz.saved.part)
        assertEquals(0, resumedQuiz.saved.incorrectMeaning)
        assertFalse(resumedQuiz.saved.startPending)

        val teach = WaniKaniSavedLesson(listOf(10, 20, 40), "teaching", 1, 2, 0, "meaning", 0, 0, false)
        val resumedTeach = reviseSavedLesson(teach, queue)!!
        assertEquals(1, resumedTeach.saved.teachIndex)
        assertEquals(0, resumedTeach.saved.teachStep)
    }

    @Test
    fun `a pending start that is still waiting is kept and sent again`() {
        val queue = listOf(item(10, "kanji"), item(20, "vocabulary"))
        val saved = WaniKaniSavedLesson(listOf(10, 20), "quizzing", 0, 0, 1, "reading", 0, 0, true)
        val resumed = reviseSavedLesson(saved, queue)!!
        assertTrue(resumed.saved.startPending)
        assertEquals(1, resumed.saved.quizIndex)
        // Once its start landed it is no longer waiting and is dropped like any other.
        val landed = reviseSavedLesson(saved, listOf(item(10, "kanji")))!!
        assertEquals(listOf(10), landed.items.map { it.subjectId })
        assertNull(reviseSavedLesson(saved, emptyList()))
        // Teaching past the last surviving subject goes to the quiz; quizzing past it has nothing left.
        assertEquals("quizzing", reviseSavedLesson(
            WaniKaniSavedLesson(listOf(10, 20), "teaching", 1, 0, 0, "meaning", 0, 0, false),
            listOf(item(10, "kanji"))
        )!!.saved.phase)
        // Quizzing past the last survivor starts what still waits from the top.
        assertEquals(0, reviseSavedLesson(
            WaniKaniSavedLesson(listOf(10, 20), "quizzing", 0, 0, 1, "meaning", 0, 0, false),
            listOf(item(10, "kanji"))
        )!!.saved.quizIndex)
    }

    @Test
    fun `a saved batch is revalidated against the live queue through the client`() = runBlocking {
        val api = lessonApi(user = WaniKaniJson.user(), vocabularyCount = 4)
        val c = client(api)
        c.connect(TOKEN)
        assertEquals(WaniKaniLessonResume.Gone, c.resumeLesson())
        // The batch was 1000..1003; 1001 has since been started elsewhere (the queue no longer has it).
        assertTrue(c.saveLessonProgress(
            WaniKaniSavedLesson(listOf(1000, 1001, 1002), "quizzing", 0, 0, 2, "meaning", 0, 0, false)
        ))
        api.omitSubjects = setOf(1001)
        val ready = c.resumeLesson() as WaniKaniLessonResume.Ready
        assertEquals(listOf(1000, 1002), ready.resumed.items.map { it.subjectId })
        assertEquals(1, ready.resumed.saved.quizIndex)
        assertEquals(1, ready.remaining)
        // The batch is still saved; once nothing of it waits it is cleared and reported gone.
        api.omitSubjects = setOf(1000, 1001, 1002)
        assertEquals(WaniKaniLessonResume.Gone, c.resumeLesson())
        assertNull(c.lessonOverview(0)!!.saved)
    }

    @Test
    fun `an unreachable queue keeps the saved batch`() = runBlocking {
        val api = lessonApi(user = WaniKaniJson.user(), vocabularyCount = 2)
        val c = client(api)
        c.connect(TOKEN)
        assertTrue(c.saveLessonProgress(WaniKaniSavedLesson(listOf(1000), "teaching", 0, 0, 0, "meaning", 0, 0, false)))
        api.subjectsFail = true
        assertTrue(c.resumeLesson() is WaniKaniLessonResume.Unreachable)
        assertNotNull(c.lessonOverview(0)!!.saved)
        assertTrue(c.clearLessonProgress())
        assertNull(c.lessonOverview(0)!!.saved)
    }

    // --- audio --------------------------------------------------------------------------------

    private val female = "https://files.wanikani.com/aaa"
    private val male = "https://files.wanikani.com/bbb"

    @Test
    fun `pronunciation audios decode with their voice and reading, dropping unsafe ones`() {
        val json = JSONArray(
            "[" + listOf(
                WaniKaniJson.audio(female, "audio/webm"),
                WaniKaniJson.audio(female, "audio/mpeg"),
                WaniKaniJson.audio(male, "audio/ogg", gender = "male"),
                WaniKaniJson.audio("http://files.wanikani.com/plain"),
                WaniKaniJson.audio("https://evil.example/x.mp3"),
                WaniKaniJson.audio("https://files.wanikani.com/x", "text/html")
            ).joinToString(",") + "]"
        )
        val audios = decodePronunciationAudios(json)
        assertEquals(3, audios.size)
        assertEquals("female", audios[1].gender)
        assertEquals("いち", audios[1].pronunciation)
        assertEquals("male", audios[2].gender)
    }

    @Test
    fun `audio is decoded for vocabulary and carried on the lesson item`() {
        val items = decodeLessonSubjectCollection(
            WaniKaniJson.collection(
                WaniKaniJson.vocabulary(id = 7, audiosJson = "[${WaniKaniJson.audio(female)}]")
            ),
            mapOf(7 to 1)
        )!!
        assertEquals(listOf(female), items.single().audios.map { it.url })
        val review = decodeReviewSubjectCollection(
            WaniKaniJson.collection(
                WaniKaniJson.vocabulary(id = 7, audiosJson = "[${WaniKaniJson.audio(female)}]")
            )
        )!!
        assertEquals(listOf(female), review.single().audios.map { it.url })
        // A kanji never carries one.
        val kanji = decodeLessonSubjectCollection(WaniKaniJson.collection(WaniKaniJson.kanji(id = 8)), mapOf(8 to 2))!!
        assertTrue(kanji.single().audios.isEmpty())
    }

    @Test
    fun `the voice picks the recording, mpeg first, with fallbacks`() {
        val fMp3 = WaniKaniAudio(female, "audio/mpeg", "female", "いち")
        val fOgg = WaniKaniAudio("https://files.wanikani.com/ccc", "audio/ogg", "female", "いち")
        val mMp3 = WaniKaniAudio(male, "audio/mpeg", "male", "いち")
        val all = listOf(fOgg, mMp3, fMp3)
        assertEquals(fMp3, selectAudio(all, WaniKaniVoice.FEMALE, 1, "いち"))
        assertEquals(mMp3, selectAudio(all, WaniKaniVoice.MALE, 1, "いち"))
        // Alternate: women for even subject ids, men for odd ones.
        assertEquals(fMp3, selectAudio(all, WaniKaniVoice.ALTERNATE, 2, null))
        assertEquals(mMp3, selectAudio(all, WaniKaniVoice.ALTERNATE, 3, null))
        // A word with only one voice plays it whatever was asked.
        assertEquals(fMp3, selectAudio(listOf(fMp3), WaniKaniVoice.MALE, 1, null))
        // The reading asked wins over the voice's other readings.
        val other = WaniKaniAudio("https://files.wanikani.com/ddd", "audio/mpeg", "female", "ひとつ")
        assertEquals(other, selectAudio(listOf(fMp3, other), WaniKaniVoice.FEMALE, 1, "ヒトツ"))
        assertNull(selectAudio(emptyList(), WaniKaniVoice.FEMALE, 1, null))
        // A url off the allow-list is never chosen, even when handed in directly.
        assertNull(selectAudio(listOf(WaniKaniAudio("https://evil.example/a", "audio/mpeg", "female", null)), WaniKaniVoice.FEMALE, 1, null))
        assertEquals(WaniKaniVoice.FEMALE, WaniKaniVoice.fromKey("garbage"))
    }

    @Test
    fun `the audio host is allow-listed over https only, with no token path`() {
        assertTrue(WaniKaniPolicy.isAllowedAudio("https://files.wanikani.com/mi3j5sr7mqyyrnefuqmrvgevjuxv"))
        assertTrue(WaniKaniPolicy.isAllowedAudio("https://cdn.wanikani.com/audios/1.mp3"))
        assertFalse(WaniKaniPolicy.isAllowedAudio("http://files.wanikani.com/x"))
        assertFalse(WaniKaniPolicy.isAllowedAudio("https://files.wanikani.com.evil.example/x"))
        assertFalse(WaniKaniPolicy.isAllowedAudio("https://user@files.wanikani.com/x"))
        assertFalse(WaniKaniPolicy.isAllowedAudio("https://files.wanikani.com:8443/x"))
        assertFalse(WaniKaniPolicy.isAllowedAudio("https://files.wanikani.com/x?token=1"))
        assertFalse(WaniKaniPolicy.isAllowedAudio("https://files.wanikani.com/"))
        assertFalse(WaniKaniPolicy.isAllowedAudio("https://api.wanikani.com/v2/user"))
        assertFalse(WaniKaniPolicy.isAllowedAudio(null))
        // The audio host is not a host the token-carrying paths admit.
        assertFalse(WaniKaniPolicy.isAllowed(URI("https://files.wanikani.com/x")))
        assertFalse(WaniKaniPolicy.isAllowedApiUrl(URI("https://files.wanikani.com/v2/user")))
        // And the fetch refuses a url off the list before any socket is touched.
        val fetched = runBlocking { WaniKaniApi().getAudio("https://evil.example/a.mp3") }
        assertEquals(WaniKaniAudioFetch.Failed(WaniKaniFailure.MALFORMED), fetched)
    }

    @Test
    fun `the cache evicts the least recently used file over its budget`() {
        var now = 1_000L
        val cache = WaniKaniAudioCache(File(folder.root, "audio"), budgetBytes = 30, clock = { now++ })
        val a = "https://files.wanikani.com/a"
        val b = "https://files.wanikani.com/b"
        val c = "https://files.wanikani.com/c"
        assertNotNull(cache.put(a, ByteArray(10)))
        assertNotNull(cache.put(b, ByteArray(10)))
        assertNotNull(cache.put(c, ByteArray(10)))
        assertEquals(30, cache.size())
        // a is used again, so b is now the oldest.
        assertNotNull(cache.get(a))
        assertNotNull(cache.put("https://files.wanikani.com/d", ByteArray(10)))
        assertEquals(30, cache.size())
        assertNull(cache.get(b))
        assertNotNull(cache.get(a))
        assertNotNull(cache.get(c))
        assertNull(cache.get("https://files.wanikani.com/never"))
        assertNull(cache.put(a, ByteArray(0)))
        assertTrue(cache.clear())
        assertEquals(0, cache.size())
    }

    // --- fixtures -----------------------------------------------------------------------------

    private fun item(id: Int, type: String) = WaniKaniLessonItem(
        assignmentId = id + 5000, subjectId = id, type = type, characters = "字", level = 1, lessonPosition = id,
        meanings = listOf("m"), primaryMeaning = "m", readings = emptyList(), primaryReading = null,
        readingMnemonic = "", meaningMnemonic = "", components = emptyList(),
        contextSentences = emptyList(), documentUrl = null
    )

    /**
     * An account with [vocabularyCount] vocabulary lessons waiting (subject ids from 1000), optionally
     * a kanji lesson last in line, and [apprentice] started assignments at stage 2.
     */
    private fun lessonApi(
        user: String,
        vocabularyCount: Int,
        trailingKanji: Boolean = false,
        apprentice: Int = 0
    ): FakeApi = FakeApi(user, vocabularyCount, trailingKanji, apprentice)

    private inner class FakeApi(
        private val user: String,
        private val vocabularyCount: Int,
        private val trailingKanji: Boolean,
        private val apprentice: Int
    ) : WaniKaniApi() {
        var userFails = false
        var subjectsFail = false
        var omitSubjects: Set<Int> = emptySet()
        val requests = mutableListOf<String>()

        override suspend fun get(path: String, query: List<Pair<String, String>>, token: String): WaniKaniFetch {
            requests += path
            return when (path) {
                "user" -> if (userFails) WaniKaniFetch.Failed(WaniKaniFailure.OFFLINE) else WaniKaniFetch.Body(user)
                "assignments" -> WaniKaniFetch.Body(assignments())
                "subjects" -> if (subjectsFail) WaniKaniFetch.Failed(WaniKaniFailure.OFFLINE) else {
                    val wanted = query.first { it.first == "ids" }.second.split(",").map { it.toInt() }.toSet()
                    WaniKaniFetch.Body(WaniKaniJson.collection(*subjects().filter { (id, _) -> id in wanted }.map { it.second }.toTypedArray()))
                }
                else -> WaniKaniFetch.Failed(WaniKaniFailure.OFFLINE)
            }
        }

        private fun vocabIds() = (0 until vocabularyCount).map { 1000 + it }.filter { it !in omitSubjects }

        private fun assignments(): String {
            val lessons = vocabIds().map { WaniKaniJson.assignment(it + 5000, it, "vocabulary", AVAILABLE, lesson = true) }
            val kanji = if (trailingKanji && 9000 !in omitSubjects) {
                listOf(WaniKaniJson.assignment(14000, 9000, "kanji", AVAILABLE, lesson = true))
            } else {
                emptyList()
            }
            val started = (0 until apprentice).map {
                WaniKaniJson.assignment(20000 + it, 30000 + it, "vocabulary", AVAILABLE, srsStage = 2)
            }
            return WaniKaniJson.collection(*(lessons + kanji + started).toTypedArray())
        }

        private fun subjects(): List<Pair<Int, String>> {
            val vocab = vocabIds().mapIndexed { index, id ->
                id to WaniKaniJson.vocabulary(id = id, character = "語", level = 1, lessonPosition = index, componentIds = emptyList())
            }
            val kanji = if (trailingKanji && 9000 !in omitSubjects) {
                listOf(9000 to WaniKaniJson.kanji(id = 9000, character = "山", level = 1, lessonPosition = 99, componentIds = emptyList()))
            } else {
                emptyList()
            }
            return vocab + kanji
        }
    }

    private class Creds : WaniKaniCredentials {
        private var stored: String? = TOKEN
        override fun hasToken(): Boolean = stored != null
        override fun read(): String? = stored
        override fun save(token: String): Boolean {
            stored = token
            return true
        }

        override fun clear(): Boolean {
            stored = null
            return true
        }
    }

    private class MapStorage : WaniKaniLessonStorage {
        val ints = HashMap<String, Int>()
        val strings = HashMap<String, String>()
        val booleans = HashMap<String, Boolean>()
        override fun getInt(key: String, default: Int) = ints[key] ?: default
        override fun getString(key: String, default: String) = strings[key] ?: default
        override fun getBoolean(key: String, default: Boolean) = booleans[key] ?: default
        override fun putInt(key: String, value: Int): Boolean { ints[key] = value; return true }
        override fun putString(key: String, value: String): Boolean { strings[key] = value; return true }
        override fun putBoolean(key: String, value: Boolean): Boolean { booleans[key] = value; return true }
    }

    private companion object {
        const val TOKEN = "0123456789abcdef0123456789abcdef"
        const val AVAILABLE = "2018-02-27T00:00:00.000000Z"
    }
}
