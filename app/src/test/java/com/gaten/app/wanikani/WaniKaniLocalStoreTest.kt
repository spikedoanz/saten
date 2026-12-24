/*
 * Gaten
 * Copyright (C) 2026 Anurag Raut
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package com.gaten.app.wanikani

import kotlinx.coroutines.runBlocking
import org.json.JSONObject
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
import java.time.Instant
import java.time.ZoneId

/**
 * What the device now keeps of the account - an assignment copy, the answers waiting to be sent, and a
 * ledger of accepted reviews - against WaniKani's documented payloads, with the API stood in for.
 *
 * Every "process death" here is a second [WaniKaniClient] built over the same directory: nothing is
 * carried between two clients but the files, which is exactly what survives Android killing the app.
 */
class WaniKaniLocalStoreTest {

    @get:Rule
    val folder = TemporaryFolder()

    private val dir by lazy { File(folder.root, "wanikani") }

    private var clock = NOW

    private fun client(
        api: WaniKaniApi,
        credentials: WaniKaniCredentials = Credentials(TOKEN)
    ) = WaniKaniClient(dir, credentials, api) { clock }

    // ---------------------------------------------------------------------------------- paging

    @Test
    fun `an assignment read follows next_url across pages`() = runBlocking {
        val api = LocalApi()
        api.assignments = { url ->
            when (url) {
                null -> page(next = "$API/assignments?page_after_id=2", assignment(1, 11), assignment(2, 12))
                else -> page(next = null, assignment(3, 13))
            }
        }
        api.subjects = { ids -> subjectsFor(ids) }

        val queue = client(api).reviewQueue() as WaniKaniReviewQueue.Available

        assertEquals(listOf(11, 12, 13), queue.items.map { it.subjectId })
        assertEquals(listOf("$API/assignments?page_after_id=2"), api.urlRequests)
        assertFalse(queue.offline)
    }

    @Test
    fun `a next_url that is not the API is never followed and fails the read`() = runBlocking {
        val api = LocalApi()
        api.assignments = { url ->
            if (url == null) page(next = "https://evil.example/v2/assignments?x=1", assignment(1, 11))
            else page(next = null, assignment(2, 12))
        }
        api.subjects = { ids -> subjectsFor(ids) }

        val queue = client(api).reviewQueue()

        // The policy refuses it before a socket is touched, so a truncated read cannot look complete.
        assertEquals(WaniKaniReviewQueue.Unreachable(WaniKaniFailure.MALFORMED), queue)
        assertEquals(emptyList<String>(), api.subjectRequests)
    }

    @Test
    fun `the url policy admits only the API host under v2`() {
        fun allowed(url: String) = WaniKaniPolicy.isAllowedApiUrl(URI(url))
        assertTrue(allowed("https://api.wanikani.com/v2/assignments?page_after_id=5"))
        assertFalse(allowed("http://api.wanikani.com/v2/assignments"))
        assertFalse(allowed("https://cdn.wanikani.com/v2/assignments"))
        assertFalse(allowed("https://api.wanikani.com.evil.example/v2/assignments"))
        assertFalse(allowed("https://user:pw@api.wanikani.com/v2/assignments"))
        assertFalse(allowed("https://api.wanikani.com:8443/v2/assignments"))
        assertFalse(allowed("https://api.wanikani.com/other"))
    }

    @Test
    fun `a collection with more pages than the cap fails closed and keeps nothing`() = runBlocking {
        val api = LocalApi()
        // Every page promises another one: the cap is the only thing that stops it.
        api.assignments = { url ->
            val n = url?.substringAfter("n=")?.toInt() ?: 0
            page(next = "$API/assignments?n=${n + 1}", assignment(n + 1, 100 + n))
        }
        val client = client(api)

        val queue = client.reviewQueue()

        assertEquals(WaniKaniReviewQueue.Unreachable(WaniKaniFailure.TOO_LARGE), queue)
        assertEquals(MAX_PAGES - 1, api.urlRequests.size)
        // No partial copy was kept: the status read finds nothing synced.
        assertNull(client.subjectStatuses(listOf(100)).syncedAt)
    }

    @Test
    fun `subjects are fetched at most 100 ids at a time`() = runBlocking {
        val api = LocalApi()
        api.assignments = { page(next = null, *(1..250).map { assignment(it, 1000 + it) }.toTypedArray()) }
        api.subjects = { ids -> subjectsFor(ids) }

        val queue = client(api).reviewQueue() as WaniKaniReviewQueue.Available

        assertEquals(250, queue.items.size)
        assertEquals(listOf(100, 100, 50), api.subjectRequests.map { it.size })
        assertEquals((1001..1250).toList(), api.subjectRequests.flatten().sorted())
    }

    // ---------------------------------------------------------------------------------- sync

    @Test
    fun `a later sync asks only for what changed and merges it by assignment id`() = runBlocking {
        val api = LocalApi()
        api.subjects = { ids -> subjectsFor(ids) }
        api.assignments = { page(next = null, assignment(1, 11, updated = "2026-01-02T10:00:00.000000Z"), assignment(2, 12, updated = "2026-01-02T11:00:00.000000Z")) }
        val client = client(api)

        assertEquals(listOf(11, 12), (client.reviewQueue() as WaniKaniReviewQueue.Available).items.map { it.subjectId })
        assertEquals(listOf<List<Pair<String, String>>>(emptyList()), api.assignmentQueries)

        // Assignment 1 was reviewed elsewhere: it comes back changed, its next review a day away.
        api.assignments = {
            page(next = null, assignment(1, 11, availableAt = "2026-02-01T00:00:00.000000Z", updated = "2026-01-02T12:00:00.000000Z"))
        }
        val next = client.reviewQueue() as WaniKaniReviewQueue.Available

        // The marker is the newest data_updated_at of the first read, as WaniKani wrote it.
        assertEquals(listOf("updated_after" to "2026-01-02T11:00:00.000000Z"), api.assignmentQueries.last())
        assertEquals(listOf(12), next.items.map { it.subjectId })
        // The unchanged assignment came from the copy, not from a second full read.
        assertEquals(2, api.assignmentQueries.size)
    }

    @Test
    fun `when the sync fails the stored copy answers and says so`() = runBlocking {
        val api = LocalApi()
        api.subjects = { ids -> subjectsFor(ids) }
        api.assignments = { page(next = null, assignment(1, 11)) }
        val client = client(api)
        assertFalse((client.reviewQueue() as WaniKaniReviewQueue.Available).offline)

        api.assignmentFailure = WaniKaniFetch.Failed(WaniKaniFailure.RATE_LIMITED, 30)
        val queue = client.reviewQueue() as WaniKaniReviewQueue.Available

        assertTrue(queue.offline)
        assertEquals(listOf(11), queue.items.map { it.subjectId })
    }

    @Test
    fun `an empty stored copy is not proof of an empty queue when the sync failed`() = runBlocking {
        val api = LocalApi()
        api.assignments = { page(next = null) }
        val client = client(api)
        assertEquals(WaniKaniReviewQueue.Empty, client.reviewQueue())

        api.assignmentFailure = WaniKaniFetch.Failed(WaniKaniFailure.OFFLINE)
        assertEquals(WaniKaniReviewQueue.Unreachable(WaniKaniFailure.OFFLINE), client.reviewQueue())
    }

    @Test
    fun `a rejected token during a sync is an auth rejection`() = runBlocking {
        val api = LocalApi()
        api.assignmentFailure = WaniKaniFetch.Unauthorized
        assertEquals(WaniKaniReviewQueue.AuthRejected, client(api).reviewQueue())
    }

    @Test
    fun `subject statuses come from the local copy with no request`() = runBlocking {
        val api = LocalApi()
        api.subjects = { ids -> subjectsFor(ids, level = 2) }
        api.user = WaniKaniJson.user(type = "recurring", maxLevelGranted = 60, periodEndsAt = "2099-01-01T00:00:00.000000Z")
        api.assignments = {
            page(
                next = null,
                assignment(1, 11, srsStage = 5),
                assignment(2, 12, srsStage = 9, burnedAt = "2025-01-01T00:00:00.000000Z", passedAt = "2024-01-01T00:00:00.000000Z"),
                assignment(3, 13, lesson = true)
            )
        }
        val client = client(api)
        client.connect(TOKEN)
        client.reviewQueue()
        val requests = api.requests

        val result = client.subjectStatuses(listOf(11, 12, 13, 99))

        assertEquals(requests, api.requests)
        assertEquals(NOW, result.syncedAt)
        val byId = result.statuses.associateBy { it.subjectId }
        assertEquals(WaniKaniSubjectStatus(11, true, 5, true, true, false, false), byId.getValue(11))
        assertEquals(WaniKaniSubjectStatus(12, true, 9, true, true, true, true), byId.getValue(12))
        assertEquals(WaniKaniSubjectStatus(13, true, 0, true, false, false, false), byId.getValue(13))
        assertEquals(WaniKaniSubjectStatus(99, false, 0, false, false, false, false), byId.getValue(99))
    }

    @Test
    fun `a restricted entitlement does not hand out a status above its level`() = runBlocking {
        val api = LocalApi()
        api.subjects = { ids -> subjectsFor(ids).replace("\"level\": 1", "\"level\": 9") }
        api.user = WaniKaniJson.user(type = "free", maxLevelGranted = 3, periodEndsAt = null)
        api.assignments = { page(next = null, assignment(1, 11)) }
        val client = client(api)
        client.connect(TOKEN)
        client.reviewQueue()

        // The level is 9 and the grant is 3: untracked, as if the copy did not know it.
        assertFalse(client.subjectStatuses(listOf(11)).statuses.single().tracked)
    }

    @Test
    fun `a review waiting in the outbox is not offered again by a fresh queue`() = runBlocking {
        val api = LocalApi()
        api.subjects = { ids -> subjectsFor(ids) }
        api.assignments = { page(next = null, assignment(1, 11), assignment(2, 12)) }
        val client = client(api)
        client.reviewQueue()

        client.queueReview(1, 11, 0, 0, NOW, NOW - 1000)

        assertEquals(listOf(12), (client.reviewQueue() as WaniKaniReviewQueue.Available).items.map { it.subjectId })
    }

    // ---------------------------------------------------------------------------------- outbox

    @Test
    fun `a queued review survives the process dying and is sent by the next client`() = runBlocking {
        val api = LocalApi()
        assertEquals(WaniKaniReviewQueued.Queued(1), client(api).queueReview(7, 70, 1, 2, NOW - HOUR, NOW - 3 * HOUR))
        // Nothing was sent: queueing never waits for the network.
        assertEquals(emptyList<String>(), api.posts)

        val reborn = client(api)
        assertEquals(1, reborn.reviewOutbox()!!.pending)
        val drain = reborn.drainReviewOutbox(force = false)

        assertEquals(WaniKaniDrainResult.Outcome.DRAINED, drain.outcome)
        assertEquals(1, drain.sent)
        assertEquals(0, reborn.reviewOutbox()!!.pending)
        val sent = JSONObject(api.posts.single()).getJSONObject("review")
        assertEquals(7, sent.getInt("assignment_id"))
        assertEquals(1, sent.getInt("incorrect_meaning_answers"))
        assertEquals(2, sent.getInt("incorrect_reading_answers"))
    }

    @Test
    fun `finishing an assignment again replaces its row`() = runBlocking {
        val client = client(LocalApi())
        client.queueReview(7, 70, 1, 0, NOW - HOUR, 0)
        client.queueReview(7, 70, 0, 3, NOW - HOUR, 0)
        client.queueReview(8, 80, 0, 0, NOW - HOUR, 0)

        assertEquals(2, client.reviewOutbox()!!.pending)
    }

    @Test
    fun `a replacement queued while the first is in flight survives the first being accepted`() = runBlocking {
        val api = LocalApi()
        val client = client(api)
        client.queueReview(7, 70, 1, 0, NOW - HOUR, NOW - 3 * HOUR)
        api.onPost = { client(api).queueReview(7, 70, 0, 2, NOW - 1000, NOW - 3 * HOUR) }

        val drain = client.drainReviewOutbox(force = false)

        assertEquals(1, drain.sent)
        // The accepted row is gone; the replacement - a different row for the same assignment - stays.
        assertEquals(1, client.reviewOutbox()!!.pending)
        api.onPost = {}
        client.drainReviewOutbox(force = true)
        assertEquals(2, JSONObject(api.posts.last()).getJSONObject("review").getInt("incorrect_reading_answers"))
    }

    @Test
    fun `created_at is sent only when strictly after available_at and old enough`() = runBlocking {
        val api = LocalApi()
        val client = client(api)
        val availableAt = NOW - 5 * HOUR
        // 1: fine. 2: completed exactly at available_at. 3: completed before it. 4: only 5 minutes old.
        // 5: available_at unknown.
        client.queueReview(1, 10, 0, 0, NOW - HOUR, availableAt)
        client.queueReview(2, 20, 0, 0, availableAt, availableAt)
        client.queueReview(3, 30, 0, 0, availableAt - 1000, availableAt)
        client.queueReview(4, 40, 0, 0, NOW - 5 * MINUTE, availableAt)
        client.queueReview(5, 50, 0, 0, NOW - HOUR, 0)

        client.drainReviewOutbox(force = true)

        val byAssignment = api.posts.map { JSONObject(it).getJSONObject("review") }.associateBy { it.getInt("assignment_id") }
        assertEquals(Instant.ofEpochMilli(NOW - HOUR).toString(), byAssignment.getValue(1).getString("created_at"))
        for (id in listOf(2, 3, 4, 5)) assertFalse("assignment $id", byAssignment.getValue(id).has("created_at"))
        // The boundary itself: exactly 15 minutes old is old enough.
        client.queueReview(6, 60, 0, 0, NOW - 15 * MINUTE, availableAt)
        client.drainReviewOutbox(force = true)
        assertTrue(JSONObject(api.posts.last()).getJSONObject("review").has("created_at"))
    }

    @Test
    fun `a 422 about created_at is retried once without it`() = runBlocking {
        val api = LocalApi()
        api.reviewWrite = { body ->
            if (JSONObject(body).getJSONObject("review").has("created_at")) {
                WaniKaniReviewWrite.Rejected(422, """{"error":"created_at must be after available_at","code":422}""")
            } else {
                created(body)
            }
        }
        val client = client(api)
        client.queueReview(1, 10, 0, 0, NOW - HOUR, NOW - 5 * HOUR)

        val drain = client.drainReviewOutbox(force = false)

        assertEquals(1, drain.sent)
        assertEquals(2, api.posts.size)
        assertTrue(JSONObject(api.posts[0]).getJSONObject("review").has("created_at"))
        assertFalse(JSONObject(api.posts[1]).getJSONObject("review").has("created_at"))
        assertEquals(0, client.reviewOutbox()!!.pending)
    }

    @Test
    fun `a 401 keeps the row and flags the outbox for a reconnect`() = runBlocking {
        val api = LocalApi()
        api.reviewWrite = { WaniKaniReviewWrite.Unauthorized }
        val client = client(api)
        client.queueReview(1, 10, 0, 0, NOW - HOUR, 0)

        val drain = client.drainReviewOutbox(force = false)

        assertEquals(WaniKaniDrainResult.Outcome.AUTH_REJECTED, drain.outcome)
        val outbox = client.reviewOutbox()!!
        assertEquals(1, outbox.pending)
        assertTrue(outbox.authRejected)
        // A later success clears the flag.
        api.reviewWrite = { created(it) }
        client.drainReviewOutbox(force = true)
        assertFalse(client.reviewOutbox()!!.authRejected)
    }

    @Test
    fun `a rate limit keeps the row with a backoff that Send again overrides`() = runBlocking {
        val api = LocalApi()
        api.reviewWrite = { WaniKaniReviewWrite.Failed(WaniKaniFailure.RATE_LIMITED, 120) }
        val client = client(api)
        client.queueReview(1, 10, 0, 0, NOW - HOUR, 0)

        val first = client.drainReviewOutbox(force = false)
        assertEquals(WaniKaniDrainResult.Outcome.FAILED, first.outcome)
        assertEquals(WaniKaniFailure.RATE_LIMITED, first.failure)
        assertEquals(120L, first.retryAfterSeconds)
        assertEquals(1, client.reviewOutbox()!!.pending)
        assertEquals("RATE_LIMITED", client.reviewOutbox()!!.lastError)

        // Inside the backoff nothing is sent...
        clock += 60_000
        assertEquals(WaniKaniDrainResult.Outcome.WAITING, client.drainReviewOutbox(force = false).outcome)
        assertEquals(1, api.posts.size)
        // ...unless the reader asks, and after the wait it goes again by itself.
        client.drainReviewOutbox(force = true)
        assertEquals(2, api.posts.size)
        clock += 10 * MINUTE
        api.reviewWrite = { created(it) }
        assertEquals(1, client.drainReviewOutbox(force = false).sent)
    }

    @Test
    fun `a network failure stops the pass after the first row`() = runBlocking {
        val api = LocalApi()
        api.reviewWrite = { WaniKaniReviewWrite.Failed(WaniKaniFailure.OFFLINE) }
        val client = client(api)
        client.queueReview(1, 10, 0, 0, NOW - HOUR, 0)
        client.queueReview(2, 20, 0, 0, NOW - HOUR, 0)

        client.drainReviewOutbox(force = false)

        assertEquals(1, api.posts.size)
        assertEquals(2, client.reviewOutbox()!!.pending)
    }

    @Test
    fun `any other 422 moves the review to the rejected list instead of dropping it`() = runBlocking {
        val api = LocalApi()
        api.reviewWrite = { WaniKaniReviewWrite.Rejected(422, """{"error":"Assignment is not available for review","code":422}""") }
        val client = client(api)
        client.queueReview(1, 10, 1, 0, NOW - HOUR, 0)

        val drain = client.drainReviewOutbox(force = false)

        assertEquals(WaniKaniDrainResult.Outcome.DRAINED, drain.outcome)
        assertEquals(0, drain.sent)
        val outbox = client.reviewOutbox()!!
        assertEquals(0, outbox.pending)
        val rejected = outbox.rejected.single()
        assertEquals(1, rejected.assignmentId)
        assertEquals("Assignment is not available for review", rejected.message)
        // Once, and not retried.
        assertEquals(1, api.posts.size)

        assertTrue(client.clearRejectedReviews())
        assertEquals(emptyList<WaniKaniRejectedReview>(), client.reviewOutbox()!!.rejected)
    }

    @Test
    fun `two accounts never see each other's outbox, copy or ledger`() = runBlocking {
        val api = LocalApi()
        api.subjects = { ids -> subjectsFor(ids) }
        api.assignments = { page(next = null, assignment(1, 11)) }
        val alice = client(api, Credentials(TOKEN))
        val bob = client(api, Credentials(OTHER_TOKEN))
        alice.reviewQueue()
        alice.queueReview(1, 11, 0, 0, NOW - HOUR, 0)
        alice.drainReviewOutbox(force = false)
        alice.queueReview(2, 12, 0, 0, NOW - HOUR, 0)

        assertEquals(0, bob.reviewOutbox()!!.pending)
        assertEquals(0, bob.reviewLedger()!!.total)
        assertFalse(bob.subjectStatuses(listOf(11)).statuses.single().tracked)
        assertEquals(1, alice.reviewOutbox()!!.pending)
        assertEquals(1, alice.reviewLedger()!!.total)
    }

    @Test
    fun `disconnecting deletes the copy, the outbox and the ledger`() = runBlocking {
        val api = LocalApi()
        api.subjects = { ids -> subjectsFor(ids) }
        api.assignments = { page(next = null, assignment(1, 11)) }
        val credentials = Credentials(TOKEN)
        val client = client(api, credentials)
        client.reviewQueue()
        client.queueReview(1, 11, 0, 0, NOW - HOUR, 0)
        client.drainReviewOutbox(force = false)
        client.queueReview(2, 12, 0, 0, NOW - HOUR, 0)

        assertTrue(client.disconnect())

        assertFalse(File(dir, "account").exists())
        credentials.save(TOKEN)
        assertEquals(0, client.reviewOutbox()!!.pending)
        assertEquals(0, client.reviewLedger()!!.total)
        assertNull(client.subjectStatuses(listOf(11)).syncedAt)
    }

    @Test
    fun `queueing refuses a bad id or no token without touching the disk`() {
        val client = client(LocalApi())
        assertEquals(WaniKaniReviewQueued.Failed(WaniKaniFailure.MALFORMED), client.queueReview(0, 1, 0, 0, NOW, 0))
        assertEquals(WaniKaniReviewQueued.Failed(WaniKaniFailure.MALFORMED), client.queueReview(1, 1, -1, 0, NOW, 0))
        assertEquals(WaniKaniReviewQueued.NeedsToken, client(LocalApi(), Credentials()).queueReview(1, 1, 0, 0, NOW, 0))
        assertFalse(File(dir, "account").exists())
    }

    // ---------------------------------------------------------------------------------- ledger

    @Test
    fun `an accepted review is recorded from the response`() = runBlocking {
        val api = LocalApi()
        val client = client(api)
        client.queueReview(7, 70, 1, 2, NOW - HOUR, NOW - 5 * HOUR)

        client.drainReviewOutbox(force = false)

        val ledger = client.reviewLedger(ZoneId.of("UTC"))!!
        assertEquals(1, ledger.total)
        val entry = WaniKaniLedger(File(File(dir, "account").listFiles()!!.single(), "ledger.jsonl")).read().entries.single()
        assertEquals(LedgerEntry(900, 7, 70, 3, 4, 1, 2, NOW - HOUR), entry)
    }

    @Test
    fun `the ledger drops the oldest entries past its cap and records where it cut`() {
        val ledger = WaniKaniLedger(File(folder.root, "ledger.jsonl"), cap = 5, slack = 0)
        for (i in 1..8) ledger.append(entry(i, createdAt = i * 1000L))

        val snapshot = ledger.read()

        assertEquals(listOf(4, 5, 6, 7, 8), snapshot.entries.map { it.assignmentId })
        assertEquals(5, snapshot.entries.size)
        assertEquals(3000L, snapshot.truncatedThrough)
        assertEquals(3L, snapshot.dropped)
    }

    @Test
    fun `with slack the file may overshoot the cap but a read never shows more than the cap`() {
        val ledger = WaniKaniLedger(File(folder.root, "ledger.jsonl"), cap = 5, slack = 3)
        for (i in 1..7) ledger.append(entry(i, createdAt = i * 1000L))

        val snapshot = ledger.read()

        assertEquals(listOf(3, 4, 5, 6, 7), snapshot.entries.map { it.assignmentId })
        assertEquals(2000L, snapshot.truncatedThrough)
    }

    @Test
    fun `a ledger that has not been cut says so`() {
        val ledger = WaniKaniLedger(File(folder.root, "ledger.jsonl"), cap = 5, slack = 0)
        ledger.append(entry(1, 1000L))
        assertNull(ledger.read().truncatedThrough)
        assertEquals(0L, ledger.read().dropped)
    }

    @Test
    fun `reviews are bucketed by local calendar day`() {
        val ledger = WaniKaniLedger(File(folder.root, "ledger.jsonl"))
        fun at(text: String) = Instant.parse(text).toEpochMilli()
        // 23:30 UTC on the 1st is already the 2nd in Tokyo, and still the 1st in UTC.
        ledger.append(entry(1, at("2026-12-01T09:00:00Z")))
        ledger.append(entry(2, at("2026-12-01T23:30:00Z")))
        ledger.append(entry(3, at("2026-12-02T01:00:00Z")))

        assertEquals(
            listOf("2026-12-01" to 2, "2026-12-02" to 1),
            ledger.perDay(ZoneId.of("UTC"))
        )
        assertEquals(
            listOf("2026-12-01" to 1, "2026-12-02" to 2),
            ledger.perDay(ZoneId.of("Asia/Tokyo"))
        )
    }

    @Test
    fun `a ledger line cut short by a crash is skipped, not fatal`() {
        val file = File(folder.root, "ledger.jsonl")
        val ledger = WaniKaniLedger(file)
        ledger.append(entry(1, 1000L))
        file.appendText("[900,2,20,1")
        assertEquals(1, ledger.read().entries.size)
    }

    // ---------------------------------------------------------------------------------- fixtures

    private fun entry(assignmentId: Int, createdAt: Long) =
        LedgerEntry(null, assignmentId, assignmentId * 10, 1, 2, 0, 0, createdAt)

    private fun created(body: String): WaniKaniReviewWrite {
        val review = JSONObject(body).getJSONObject("review")
        val assignmentId = review.getInt("assignment_id")
        return WaniKaniReviewWrite.Created(
            """
            {"id":900,"object":"review","data_updated_at":"2026-01-03T00:00:00.000000Z","data":{
              "created_at":"${review.optString("created_at", Instant.ofEpochMilli(NOW).toString())}",
              "assignment_id":$assignmentId,"subject_id":${assignmentId * 10},
              "starting_srs_stage":3,"ending_srs_stage":4,
              "incorrect_meaning_answers":${review.getInt("incorrect_meaning_answers")},
              "incorrect_reading_answers":${review.getInt("incorrect_reading_answers")}},
              "resources_updated":{"assignment":{"id":$assignmentId,"object":"assignment","data":{"srs_stage":4}}}}
            """.trimIndent()
        )
    }

    private fun assignment(
        id: Int,
        subjectId: Int,
        availableAt: String = "2026-01-02T03:04:05.000000Z",
        updated: String = "2026-01-02T03:04:05.000000Z",
        lesson: Boolean = false,
        srsStage: Int? = null,
        burnedAt: String? = null,
        passedAt: String? = null
    ): String = """
        {"id":$id,"object":"assignment","data_updated_at":"$updated","data":{
          "subject_id":$subjectId,"subject_type":"radical",
          "srs_stage":${srsStage ?: if (lesson) 0 else 1},
          "unlocked_at":"2025-01-01T00:00:00.000000Z",
          "started_at":${if (lesson) "null" else "\"2025-01-01T00:00:00.000000Z\""},
          "passed_at":${passedAt?.let { "\"$it\"" } ?: "null"},
          "burned_at":${burnedAt?.let { "\"$it\"" } ?: "null"},
          "available_at":${if (lesson) "null" else "\"$availableAt\""},
          "hidden":false}}
    """.trimIndent()

    private fun page(next: String?, vararg resources: String): String = """
        {"object":"collection","url":"$API/assignments",
         "pages":{"per_page":500,"next_url":${next?.let { "\"$it\"" } ?: "null"},"previous_url":null},
         "total_count":${resources.size},"data_updated_at":"2026-01-02T03:04:05.000000Z",
         "data":[${resources.joinToString(",")}]}
    """.trimIndent()

    private fun subjectsFor(ids: List<Int>, level: Int = 1): String =
        WaniKaniJson.collection(*ids.map { WaniKaniJson.radical(id = it, character = null, level = level) }.toTypedArray())

    /**
     * A WaniKani that answers `assignments` through [assignments] (given the `next_url` it is asked
     * for, null for the first page), `subjects` through [subjects], and `POST /reviews` through
     * [reviewWrite]; and enforces [WaniKaniPolicy] on `getUrl` as the real one does.
     */
    private class LocalApi : WaniKaniApi() {
        var assignments: (String?) -> String = { "{}" }
        var assignmentFailure: WaniKaniFetch? = null
        var subjects: (List<Int>) -> String = { WaniKaniJson.collection() }
        var user: String? = null
        var reviewWrite: (String) -> WaniKaniReviewWrite = { body -> created(body) }
        var onPost: () -> Unit = {}

        val requests = mutableListOf<String>()
        val assignmentQueries = mutableListOf<List<Pair<String, String>>>()
        val urlRequests = mutableListOf<String>()
        val subjectRequests = mutableListOf<List<Int>>()
        val posts = mutableListOf<String>()

        override suspend fun get(path: String, query: List<Pair<String, String>>, token: String): WaniKaniFetch {
            requests += path + query.joinToString("&", "?") { "${it.first}=${it.second}" }
            return when (path) {
                "user" -> user?.let { WaniKaniFetch.Body(it) } ?: WaniKaniFetch.Failed(WaniKaniFailure.OFFLINE)
                "assignments" -> {
                    assignmentQueries += query
                    assignmentFailure ?: WaniKaniFetch.Body(assignments(null))
                }
                "subjects" -> {
                    val ids = query.first { it.first == "ids" }.second.split(",").map { it.toInt() }
                    subjectRequests += ids
                    WaniKaniFetch.Body(subjects(ids))
                }
                else -> WaniKaniFetch.Failed(WaniKaniFailure.OFFLINE)
            }
        }

        override suspend fun getUrl(url: String, token: String): WaniKaniFetch {
            if (!WaniKaniPolicy.isAllowedApiUrl(URI(url))) return WaniKaniFetch.Failed(WaniKaniFailure.MALFORMED)
            urlRequests += url
            return WaniKaniFetch.Body(assignments(url))
        }

        override suspend fun postReview(body: String, token: String): WaniKaniReviewWrite {
            posts += body
            onPost()
            return reviewWrite(body)
        }

        private fun created(body: String): WaniKaniReviewWrite = WaniKaniReviewWrite.Created(
            body.let {
                val review = JSONObject(it).getJSONObject("review")
                val id = review.getInt("assignment_id")
                """{"id":900,"data":{"created_at":"${review.optString("created_at", "2026-01-03T00:00:00.000000Z")}",
                "assignment_id":$id,"subject_id":${id * 10},"starting_srs_stage":3,"ending_srs_stage":4,
                "incorrect_meaning_answers":${review.getInt("incorrect_meaning_answers")},
                "incorrect_reading_answers":${review.getInt("incorrect_reading_answers")}}}"""
            }
        )
    }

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
        const val MINUTE = 60_000L
        const val HOUR = 60 * MINUTE
        val NOW: Long = Instant.parse("2026-01-03T00:00:00Z").toEpochMilli()
    }
}
