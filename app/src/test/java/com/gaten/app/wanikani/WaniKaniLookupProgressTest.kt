/*
 * Gaten
 * Copyright (C) 2026 Anurag Raut
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package com.gaten.app.wanikani

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.time.Instant

/**
 * Colouring lookups from the local copy: the character/word -> subject index that sync fills, the
 * stage buckets, matching of kanji / vocabulary / kana-only / unknown text, account isolation,
 * disconnect, and that the lookup path itself never makes a request.
 */
class WaniKaniLookupProgressTest {

    @get:Rule
    val folder = TemporaryFolder()

    private val dir by lazy { File(folder.root, "wanikani") }
    private var clock = NOW

    private fun client(api: WaniKaniApi, credentials: WaniKaniCredentials = Credentials(TOKEN)) =
        WaniKaniClient(dir, credentials, api) { clock }

    // ------------------------------------------------------------------------------- buckets

    @Test
    fun `stages fall into the Analytics buckets`() {
        fun bucket(stage: Int, unlocked: Boolean = true, burned: Boolean = false) =
            progressOf(WaniKaniSubjectStatus(1, true, stage, unlocked, stage > 0, false, burned))
        assertEquals(WaniKaniProgress.LOCKED, bucket(0, unlocked = false))
        assertEquals(WaniKaniProgress.LESSON, bucket(0))
        assertEquals(listOf(1, 2, 3, 4).map { WaniKaniProgress.APPRENTICE }, listOf(1, 2, 3, 4).map { bucket(it) })
        assertEquals(WaniKaniProgress.GURU, bucket(5))
        assertEquals(WaniKaniProgress.GURU, bucket(6))
        assertEquals(WaniKaniProgress.MASTER, bucket(7))
        assertEquals(WaniKaniProgress.ENLIGHTENED, bucket(8))
        assertEquals(WaniKaniProgress.BURNED, bucket(9))
        assertEquals(WaniKaniProgress.BURNED, bucket(9, burned = true))
        assertEquals(WaniKaniProgress.NOT_ON_WANIKANI, progressOf(null))
        assertEquals(WaniKaniProgress.NOT_ON_WANIKANI, progressOf(WaniKaniSubjectStatus(1, false, 0, false, false, false, false)))
    }

    // ------------------------------------------------------------------------------- index

    @Test
    fun `a subject page decodes to kind, level and characters, and drops what cannot be matched`() {
        val page = collection(
            subject(1, "kanji", "一", 1), subject(2, "vocabulary", "一つ", 2), subject(3, "radical", null, 1),
            subject(4, "kana_vocabulary", "ある", 3), subject(5, "kanji", "", 1)
        )
        val decoded = decodeIndexedSubjects(page)!!.associateBy { it.id }
        assertEquals(IndexedSubject(1, IndexedKind.KANJI, 1, "一"), decoded.getValue(1))
        assertEquals(IndexedSubject(2, IndexedKind.VOCABULARY, 2, "一つ"), decoded.getValue(2))
        assertEquals(IndexedKind.OTHER, decoded.getValue(3).kind)
        assertEquals("", decoded.getValue(4).characters)
        assertFalse(5 in decoded)
        assertNull(decodeIndexedSubjects("not json"))
    }

    @Test
    fun `the index file round trips and an unknown version reads as empty`() {
        val file = File(folder.root, "idx.tsv")
        val index = SubjectIndex.EMPTY.plus(
            listOf(IndexedSubject(1, IndexedKind.KANJI, 1, "一"), IndexedSubject(2, IndexedKind.OTHER, 0, ""))
        )
        assertTrue(SubjectIndexStore(file).write(index))
        val read = SubjectIndexStore(file).read()
        assertEquals(1, read.kanjiId("一"))
        assertEquals(2, read.size)
        file.writeText("something else\n1\tk\t1\t一\n")
        assertEquals(0, SubjectIndexStore(file).read().size)
    }

    // ------------------------------------------------------------------------------- sync + resolution

    @Test
    fun `sync fills the index and a lookup resolves kanji, vocabulary, kana-only and unknown text`() = runBlocking {
        val api = world()
        val client = client(api)
        client.connect(TOKEN)

        val sync = client.syncLookupProgress(0)
        assertEquals(WaniKaniLookupSync.Outcome.SYNCED, sync.outcome)
        assertEquals(0, sync.remaining)

        val before = api.requests.size
        val result = client.lookupProgress(
            listOf(
                LookupProgressRequest(LookupSubjectKind.KANJI, "一"),
                LookupProgressRequest(LookupSubjectKind.WORD, "一つ"),
                LookupProgressRequest(LookupSubjectKind.WORD, "ある"),
                LookupProgressRequest(LookupSubjectKind.KANJI, "龍"),
                LookupProgressRequest(LookupSubjectKind.KANJI, "二"),
                LookupProgressRequest(LookupSubjectKind.WORD, "一")
            )
        )
        // Nothing on the lookup path touches the network.
        assertEquals(before, api.requests.size)
        assertEquals(
            listOf("guru", "burned", "none", "none", "lesson", "none"),
            result.items.map { it.progress.wire }
        )
        assertEquals(NOW, result.syncedAt)
        assertEquals(1, result.items[0].subjectId)
        assertNull(result.items[3].subjectId)
    }

    @Test
    fun `a kanji and a one-character word are different subjects`() = runBlocking {
        val client = client(world())
        client.connect(TOKEN)
        client.syncLookupProgress(0)
        val kanji = client.lookupProgress(listOf(LookupProgressRequest(LookupSubjectKind.KANJI, "一"))).items.single()
        val word = client.lookupProgress(listOf(LookupProgressRequest(LookupSubjectKind.WORD, "一"))).items.single()
        assertEquals(WaniKaniProgress.GURU, kanji.progress)
        assertEquals(WaniKaniProgress.NOT_ON_WANIKANI, word.progress)
    }

    @Test
    fun `requests carry at most one hundred ids and a second sync reads only what is new`() = runBlocking {
        val api = world(extra = 250)
        val client = client(api)
        client.connect(TOKEN)

        client.syncLookupProgress(0)
        assertTrue(api.subjectRequests.all { it.size <= SUBJECT_CHUNK })
        val first = api.subjectRequests.flatten().toSet()
        assertEquals(api.assignmentSubjects().toSet(), first)

        api.subjectRequests.clear()
        client.syncLookupProgress(0)
        assertTrue("an index that is full reads no subject again", api.subjectRequests.isEmpty())
    }

    @Test
    fun `a delta sync brings a new subject in and moves a stage`() = runBlocking {
        val api = world()
        val client = client(api)
        client.connect(TOKEN)
        client.syncLookupProgress(0)

        api.addAssignment(10, 100, "kanji", "三", 3, stage = 8)
        api.setStage(1, 9)
        clock += 2 * HOUR
        val sync = client.syncLookupProgress(HOUR)
        assertEquals(WaniKaniLookupSync.Outcome.SYNCED, sync.outcome)
        assertTrue(api.assignmentQueries.last().any { it.first == "updated_after" })
        assertEquals(listOf(100), api.subjectRequests.last())

        val items = client.lookupProgress(
            listOf(LookupProgressRequest(LookupSubjectKind.KANJI, "三"), LookupProgressRequest(LookupSubjectKind.KANJI, "一"))
        ).items
        assertEquals(WaniKaniProgress.ENLIGHTENED, items[0].progress)
        assertEquals(WaniKaniProgress.BURNED, items[1].progress)
    }

    @Test
    fun `a copy younger than the age asked for is not synced again`() = runBlocking {
        val api = world()
        val client = client(api)
        client.connect(TOKEN)
        client.syncLookupProgress(0)
        val requests = api.requests.size
        clock += 5 * 60_000L
        assertEquals(WaniKaniLookupSync.Outcome.UP_TO_DATE, client.syncLookupProgress(HOUR).outcome)
        assertEquals(requests, api.requests.size)
    }

    @Test
    fun `a pass is capped, keeps what it read, and the next pass finishes`() = runBlocking {
        val api = world(extra = 100 * (INDEX_FILL_CHUNKS + 2))
        val client = client(api)
        client.connect(TOKEN)

        val first = client.syncLookupProgress(0)
        assertEquals(WaniKaniLookupSync.Outcome.PARTIAL, first.outcome)
        assertTrue(first.remaining > 0)
        assertTrue(api.subjectRequests.size <= INDEX_FILL_CHUNKS)

        val second = client.syncLookupProgress(Long.MAX_VALUE)
        assertEquals(0, second.remaining)
    }

    @Test
    fun `a rate limit mid fill keeps the chunks that arrived`() = runBlocking {
        val api = world(extra = 450)
        val client = client(api)
        client.connect(TOKEN)
        api.failSubjectsAfter = 2

        val sync = client.syncLookupProgress(0)
        assertEquals(WaniKaniLookupSync.Outcome.FAILED, sync.outcome)
        assertEquals(WaniKaniFailure.RATE_LIMITED, sync.failure)
        assertEquals(200, sync.indexed)
        assertTrue(sync.remaining > 0)

        api.failSubjectsAfter = Int.MAX_VALUE
        assertEquals(0, client.syncLookupProgress(Long.MAX_VALUE).remaining)
    }

    @Test
    fun `offline lookups still answer from the stored copy`() = runBlocking {
        val api = world()
        val client = client(api)
        client.connect(TOKEN)
        client.syncLookupProgress(0)
        api.offline = true
        clock += 48 * HOUR

        val sync = client.syncLookupProgress(HOUR)
        assertEquals(WaniKaniLookupSync.Outcome.FAILED, sync.outcome)
        val item = client.lookupProgress(listOf(LookupProgressRequest(LookupSubjectKind.KANJI, "一"))).items.single()
        assertEquals(WaniKaniProgress.GURU, item.progress)
        // The copy says how old it is, so the kanji page can say "as of".
        assertEquals(NOW, client.lookupProgress(listOf(LookupProgressRequest(LookupSubjectKind.KANJI, "一"))).syncedAt)
    }

    @Test
    fun `without a token or a sync every text reads as not on WaniKani`() = runBlocking {
        val api = world()
        val anonymous = client(api, Credentials(null))
        assertEquals(
            WaniKaniProgress.NOT_ON_WANIKANI,
            anonymous.lookupProgress(listOf(LookupProgressRequest(LookupSubjectKind.KANJI, "一"))).items.single().progress
        )
        val unsynced = client(api)
        val result = unsynced.lookupProgress(listOf(LookupProgressRequest(LookupSubjectKind.KANJI, "一")))
        assertEquals(WaniKaniProgress.NOT_ON_WANIKANI, result.items.single().progress)
        assertNull(result.syncedAt)
        assertEquals(WaniKaniLookupSync.Outcome.NEEDS_TOKEN, anonymous.syncLookupProgress(0).outcome)
    }

    @Test
    fun `another account never reads this account's index`() = runBlocking {
        val api = world()
        val alice = client(api, Credentials(TOKEN))
        alice.connect(TOKEN)
        alice.syncLookupProgress(0)

        val bob = client(api, Credentials(OTHER_TOKEN))
        val seen = bob.lookupProgress(listOf(LookupProgressRequest(LookupSubjectKind.KANJI, "一"))).items.single()
        assertEquals(WaniKaniProgress.NOT_ON_WANIKANI, seen.progress)
        assertNull(seen.subjectId)
    }

    @Test
    fun `disconnect clears the index and the progress with it`() = runBlocking {
        val api = world()
        val credentials = Credentials(TOKEN)
        val client = client(api, credentials)
        client.connect(TOKEN)
        client.syncLookupProgress(0)
        assertEquals(
            WaniKaniProgress.GURU,
            client.lookupProgress(listOf(LookupProgressRequest(LookupSubjectKind.KANJI, "一"))).items.single().progress
        )

        assertTrue(client.disconnect())
        assertFalse(dir.exists())

        // Reconnecting the same token finds nothing left behind.
        credentials.save(TOKEN)
        val result = client.lookupProgress(listOf(LookupProgressRequest(LookupSubjectKind.KANJI, "一")))
        assertEquals(WaniKaniProgress.NOT_ON_WANIKANI, result.items.single().progress)
        assertNull(result.syncedAt)
    }

    @Test
    fun `a restricted entitlement does not colour a subject above its level`() = runBlocking {
        val api = world()
        api.user = WaniKaniJson.user(type = "free", maxLevelGranted = 3, periodEndsAt = null)
        api.addAssignment(20, 20, "vocabulary", "高い", 5, stage = 3)
        val client = client(api)
        client.connect(TOKEN)
        client.syncLookupProgress(0)
        val items = client.lookupProgress(
            listOf(LookupProgressRequest(LookupSubjectKind.KANJI, "一"), LookupProgressRequest(LookupSubjectKind.WORD, "高い"))
        ).items
        // 一 is level 1 (granted); 高い is level 5 (not, on a free account).
        assertEquals(WaniKaniProgress.GURU, items[0].progress)
        assertEquals(WaniKaniProgress.NOT_ON_WANIKANI, items[1].progress)
    }

    @Test
    fun `resolving a lookup on a full account is local and quick`() {
        val account = File(dir, "account/x")
        val assignments = LinkedHashMap<Int, StoredAssignment>()
        val subjects = ArrayList<IndexedSubject>()
        for (n in 1..9000) {
            assignments[n] = StoredAssignment(n, n, n % 10, 0, 1, 1, 0, 0, false, 1)
            subjects.add(IndexedSubject(n, if (n % 2 == 0) IndexedKind.KANJI else IndexedKind.VOCABULARY, 1, "字$n"))
        }
        val assignmentFile = File(account, "assignments.json")
        val indexFile = File(account, "subject-index.tsv")
        WaniKaniAssignmentStore(assignmentFile).write(AssignmentSnapshot("2026-01-01T00:00:00.000000Z", NOW, assignments))
        SubjectIndexStore(indexFile).write(SubjectIndex(subjects.associateBy { it.id }))
        val requests = listOf(
            LookupProgressRequest(LookupSubjectKind.WORD, "字1"),
            LookupProgressRequest(LookupSubjectKind.KANJI, "字2"),
            LookupProgressRequest(LookupSubjectKind.KANJI, "字4"),
            LookupProgressRequest(LookupSubjectKind.KANJI, "字6")
        )
        LookupProgressResolver.forget()
        val cold = LookupProgressResolver.resolve(account, assignmentFile, indexFile, WaniKaniEntitlement.MAX_LEVEL, requests)
        val warm = LookupProgressResolver.resolve(account, assignmentFile, indexFile, WaniKaniEntitlement.MAX_LEVEL, requests)
        println("lookup-latency: cold=${cold.resolveNanos / 1000}us warm=${warm.resolveNanos / 1000}us (9000 assignments, 9000 index rows)")
        assertEquals(WaniKaniProgress.APPRENTICE, warm.items[0].progress)
        assertTrue("a warm lookup stays far below a frame", warm.resolveNanos < 5_000_000)
    }

    @Test
    fun `the setting is on by default and stores what is written`() {
        val values = HashMap<String, Boolean>()
        val storage = object : WaniKaniReviewStorage {
            override fun getInt(key: String, default: Int) = default
            override fun getBoolean(key: String, default: Boolean) = values[key] ?: default
            override fun putInt(key: String, value: Int) = true
            override fun putBoolean(key: String, value: Boolean): Boolean {
                values[key] = value
                return true
            }
        }
        val preferences = WaniKaniLookupPreferences(storage)
        assertTrue(preferences.showProgress())
        assertFalse(preferences.setShowProgress(false))
        assertTrue(preferences.setShowProgress(true))
    }

    // ------------------------------------------------------------------------------- doubles

    private fun world(extra: Int = 0): LookupApi = LookupApi().apply {
        addAssignment(1, 1, "kanji", "一", 1, stage = 5)
        addAssignment(2, 2, "vocabulary", "一つ", 2, stage = 9, burned = true)
        addAssignment(3, 3, "kana_vocabulary", "ある", 3, stage = 4)
        addAssignment(4, 4, "kanji", "二", 1, stage = 0)
        addAssignment(5, 5, "radical", null, 1, stage = 3)
        for (n in 0 until extra) addAssignment(1000 + n, 1000 + n, "kanji", "字${n}x", 1, stage = 1)
    }

    private class Row(val assignmentId: Int, val subjectId: Int, val type: String, val characters: String?, val level: Int,
                      var stage: Int, val burned: Boolean, var updated: String)

    private inner class LookupApi : WaniKaniApi() {
        private val rows = LinkedHashMap<Int, Row>()
        var user: String? = WaniKaniJson.user(type = "recurring", maxLevelGranted = 60, periodEndsAt = "2099-01-01T00:00:00.000000Z")
        var offline = false
        var failSubjectsAfter = Int.MAX_VALUE
        val requests = mutableListOf<String>()
        val subjectRequests = mutableListOf<List<Int>>()
        val assignmentQueries = mutableListOf<List<Pair<String, String>>>()
        private var stamp = 0

        fun assignmentSubjects() = rows.values.map { it.subjectId }

        fun addAssignment(id: Int, subjectId: Int, type: String, characters: String?, level: Int, stage: Int, burned: Boolean = false) {
            rows[id] = Row(id, subjectId, type, characters, level, stage, burned, nextStamp())
        }

        fun setStage(assignmentId: Int, stage: Int) {
            rows.getValue(assignmentId).let { it.stage = stage; it.updated = nextStamp() }
        }

        private fun nextStamp(): String = Instant.parse("2026-01-02T04:00:00Z").plusSeconds(60L * ++stamp).toString()

        override suspend fun get(path: String, query: List<Pair<String, String>>, token: String): WaniKaniFetch {
            requests += path
            if (offline && path != "user") return WaniKaniFetch.Failed(WaniKaniFailure.OFFLINE)
            return when (path) {
                "user" -> user?.let { WaniKaniFetch.Body(it) } ?: WaniKaniFetch.Failed(WaniKaniFailure.OFFLINE)
                "assignments" -> {
                    assignmentQueries += query
                    val after = query.firstOrNull { it.first == "updated_after" }?.second
                    val shown = rows.values.filter { after == null || Instant.parse(it.updated) > Instant.parse(after) }
                    WaniKaniFetch.Body(assignmentsPage(shown))
                }
                "subjects" -> {
                    val ids = query.first { it.first == "ids" }.second.split(",").map { it.toInt() }
                    if (subjectRequests.size >= failSubjectsAfter) {
                        return WaniKaniFetch.Failed(WaniKaniFailure.RATE_LIMITED, 30L)
                    }
                    subjectRequests += ids
                    val bySubject = rows.values.associateBy { it.subjectId }
                    WaniKaniFetch.Body(collection(*ids.mapNotNull { bySubject[it] }.map { subject(it.subjectId, it.type, it.characters, it.level) }.toTypedArray()))
                }
                else -> WaniKaniFetch.Failed(WaniKaniFailure.OFFLINE)
            }
        }

        private fun assignmentsPage(shown: List<Row>): String {
            val items = shown.joinToString(",") {
                """{"id":${it.assignmentId},"object":"assignment","data_updated_at":"${it.updated}","data":{
                  "subject_id":${it.subjectId},"subject_type":"${it.type}","srs_stage":${it.stage},
                  "unlocked_at":${if (it.stage == 0 && it.subjectId == 99) "null" else "\"2025-01-01T00:00:00.000000Z\""},
                  "started_at":${if (it.stage > 0) "\"2025-01-01T00:00:00.000000Z\"" else "null"},
                  "passed_at":null,"burned_at":${if (it.burned) "\"2025-06-01T00:00:00.000000Z\"" else "null"},
                  "available_at":null,"hidden":false}}"""
            }
            return """{"object":"collection","url":"$API/assignments","pages":{"per_page":500,"next_url":null,"previous_url":null},
                "total_count":${shown.size},"data_updated_at":"2026-01-02T03:04:05.000000Z","data":[$items]}"""
        }

        override suspend fun getUrl(url: String, token: String): WaniKaniFetch = WaniKaniFetch.Failed(WaniKaniFailure.MALFORMED)
    }

    private fun subject(id: Int, type: String, characters: String?, level: Int): String =
        """{"id":$id,"object":"$type","data":{"level":$level,"characters":${characters?.let { "\"$it\"" } ?: "null"}}}"""

    private fun collection(vararg items: String): String =
        """{"object":"collection","pages":{"next_url":null},"data":[${items.joinToString(",")}]}"""

    private class Credentials(private var stored: String? = null) : WaniKaniCredentials {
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

    private companion object {
        const val API = "https://api.wanikani.com/v2"
        const val TOKEN = "0123456789abcdef0123456789abcdef"
        const val OTHER_TOKEN = "fedcba9876543210fedcba9876543210"
        const val HOUR = 60 * 60_000L
        val NOW: Long = Instant.parse("2026-01-03T00:00:00Z").toEpochMilli()
    }
}
