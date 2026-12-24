/*
 * Gaten
 * Copyright (C) 2026 Anurag Raut
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package com.gaten.app.wanikani

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.time.ZoneId

class WaniKaniStateMigrationTest {

    @get:Rule
    val folder = TemporaryFolder()

    private class MemoryCredentials(private var stored: String? = TOKEN) : WaniKaniCredentials {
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

    private class StubApi : WaniKaniApi()

    @Test
    fun `migrateFileIfNeeded moves legacy file and is idempotent`() {
        val legacy = File(folder.root, "old/outbox.json").apply {
            parentFile!!.mkdirs()
            writeText("""{"pending":[]}""")
        }
        val target = File(folder.root, "new/outbox.json")

        assertTrue(WaniKaniFiles.migrateFileIfNeeded(legacy, target))
        assertFalse(legacy.exists())
        assertTrue(target.isFile)
        assertEquals("""{"pending":[]}""", target.readText())

        assertFalse(WaniKaniFiles.migrateFileIfNeeded(legacy, target))
    }

    @Test
    fun `migrateFileIfNeeded keeps the existing target and drops the stale legacy copy`() {
        val legacy = File(folder.root, "old/ledger.jsonl").apply {
            parentFile!!.mkdirs()
            writeText("legacy-content")
        }
        val target = File(folder.root, "new/ledger.jsonl").apply {
            parentFile!!.mkdirs()
            writeText("new-content")
        }

        assertFalse(WaniKaniFiles.migrateFileIfNeeded(legacy, target))
        assertEquals("new-content", target.readText())
        assertFalse(legacy.exists())
    }

    @Test
    fun `client writes user state to stateDir and migrates legacy files from cacheDir`() = runBlocking {
        val cacheDir = File(folder.root, "no_backup/wanikani/cache")
        val stateDir = File(folder.root, "files/wanikani")
        val legacyAccount = WaniKaniFiles.accountDir(cacheDir, TOKEN)
        val stateAccount = WaniKaniFiles.accountDir(stateDir, TOKEN)

        WaniKaniLedger(File(legacyAccount, "ledger.jsonl")).append(
            LedgerEntry(1, 10, 100, 1, 2, 0, 0, NOW)
        )
        File(legacyAccount, "ledger.jsonl.meta").writeText("""{"through":123,"dropped":2}""")
        WaniKaniLessonResumeStore(File(legacyAccount, "lesson-resume.json")).write(
            WaniKaniSavedLesson(
                subjectIds = listOf(100),
                phase = "teaching",
                teachIndex = 0,
                teachStep = 0,
                quizIndex = 0,
                part = "meaning",
                incorrectMeaning = 0,
                incorrectReading = 0,
                startPending = false
            )
        )

        val client = WaniKaniClient(
            dir = cacheDir,
            credentials = MemoryCredentials(TOKEN),
            api = StubApi(),
            stateDir = stateDir,
            now = { NOW }
        )

        val ledgerSummary = client.reviewLedger(ZoneId.of("UTC"))
        assertNotNull(ledgerSummary)
        assertEquals(1, ledgerSummary!!.total)
        assertEquals(2L, ledgerSummary.dropped)
        assertTrue(File(stateAccount, "ledger.jsonl").isFile)
        assertTrue(File(stateAccount, "ledger.jsonl.meta").isFile)
        assertTrue(File(stateAccount, "lesson-resume.json").isFile)
        assertFalse(File(legacyAccount, "ledger.jsonl").exists())
        assertFalse(File(legacyAccount, "ledger.jsonl.meta").exists())
        assertFalse(File(legacyAccount, "lesson-resume.json").exists())

        client.queueReview(7, 70, 0, 0, NOW, NOW - 1000L)
        assertTrue(File(stateAccount, "outbox.json").isFile)
        assertFalse(File(legacyAccount, "outbox.json").exists())

        val overview = client.lessonOverview(apprenticeLimit = 0)
        assertNotNull(overview?.saved)
    }

    @Test
    fun `disconnect deletes both cacheDir and stateDir`() = runBlocking {
        val cacheDir = File(folder.root, "no_backup/wanikani/cache")
        val stateDir = File(folder.root, "files/wanikani")
        val creds = MemoryCredentials(TOKEN)
        val client = WaniKaniClient(
            dir = cacheDir,
            credentials = creds,
            api = StubApi(),
            stateDir = stateDir,
            now = { NOW }
        )

        client.queueReview(7, 70, 0, 0, NOW, NOW - 1000L)
        File(cacheDir, "entitlement.json").apply {
            parentFile!!.mkdirs()
            writeText("{}")
        }

        assertTrue(client.disconnect())
        assertFalse(creds.hasToken())
        assertFalse(cacheDir.exists())
        assertFalse(stateDir.exists())
    }

    private companion object {
        const val TOKEN = "11111111-2222-3333-4444-555555555555"
        const val NOW = 1_700_000_000_000L
    }
}
