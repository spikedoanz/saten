/*
 * Gaten
 * Copyright (C) 2026 Anurag Raut
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package com.gaten.app.anki

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class AnkiMediaStoreTest {

    @get:Rule
    val folder = TemporaryFolder()

    private class FakeTranscoder(
        var failInitial: Boolean = false,
        var initialTransform: (ByteArray) -> ByteArray = { bytes -> "RIFF0000WEBP".toByteArray() + bytes },
        var agedTransform: (ByteArray) -> MediaReencodeResult = { bytes ->
            MediaReencodeResult.Encoded("RIFF0000WEBP480".toByteArray() + bytes.take(4).toByteArray(), MEDIA_LEVEL_480)
        }
    ) : MediaTranscoder {
        var initialCalls = 0
        var agedCalls = 0

        override fun encodeInitial(originalBytes: ByteArray, maxEdgePx: Int, quality: Int): ByteArray? {
            initialCalls++
            if (failInitial) return null
            return initialTransform(originalBytes)
        }

        override fun reencodeAged(blobBytes: ByteArray, maxEdgePx: Int, quality: Int): MediaReencodeResult {
            agedCalls++
            return agedTransform(blobBytes)
        }
    }

    private fun engine(
        transcoder: MediaTranscoder = FakeTranscoder(),
        clock: () -> Long = { 1_000_000L },
        budget: Long = MEDIA_BACKUP_BUDGET_BYTES,
        agingMs: Long = MEDIA_AGING_THRESHOLD_MS,
        cap: Long = MEDIA_SAFETY_CAP_BYTES,
        onCapEvicted: (Int, Long, Long) -> Unit = { _, _, _ -> }
    ): AnkiMediaEngine = AnkiMediaEngine(
        backedUpDir = File(folder.root, "files/anki_media"),
        localOnlyDir = File(folder.root, "no_backup/anki_media"),
        legacyDir = File(folder.root, "files/anki_media_cache"),
        transcoder = transcoder,
        clock = clock,
        backupBudgetBytes = budget,
        agingThresholdMs = agingMs,
        safetyCapBytes = cap,
        onCapEvicted = onCapEvicted
    )

    @Test
    fun `dedup maps two filenames to one blob and updates newest timestamp`() {
        val transcoder = FakeTranscoder()
        var now = 1000L
        val store = engine(transcoder = transcoder, clock = { now })
        val raw = "same-image-bytes".toByteArray()

        val first = store.save("card_a.jpg", raw)
        now = 5000L
        val second = store.save("card_b.jpg", raw)

        assertEquals(1, transcoder.initialCalls)
        assertEquals(first.absolutePath, second.absolutePath)
        assertEquals(first.absolutePath, store.lookup("card_a.jpg")?.absolutePath)
        assertEquals(first.absolutePath, store.lookup("card_b.jpg")?.absolutePath)
        assertTrue(store.hasAll(listOf("card_a.jpg", "card_b.jpg")))

        val index = decodeMediaIndex(File(folder.root, "files/anki_media/index.json").readText())
        assertEquals(2, index.names.size)
        assertEquals(1, index.blobs.size)
        assertEquals(5000L, index.blobs.values.single().createdAt)
    }

    @Test
    fun `falls back to original bytes when initial transcode fails`() {
        val transcoder = FakeTranscoder(failInitial = true)
        val store = engine(transcoder = transcoder)
        val raw = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 1, 2, 3)

        val saved = store.save("broken.jpg", raw)

        assertArrayEquals(raw, saved.readBytes())
        val index = decodeMediaIndex(File(folder.root, "files/anki_media/index.json").readText())
        assertEquals(MEDIA_LEVEL_480, index.blobs.values.single().level)
    }

    @Test
    fun `tier planning splits strictly at budget boundary keeping newest backed up`() {
        val blobs = mapOf(
            "h1" to MediaBlobEntry(size = 60, level = MEDIA_LEVEL_720, createdAt = 100L),
            "h2" to MediaBlobEntry(size = 60, level = MEDIA_LEVEL_720, createdAt = 200L),
            "h3" to MediaBlobEntry(size = 40, level = MEDIA_LEVEL_720, createdAt = 300L),
            "h4" to MediaBlobEntry(size = 30, level = MEDIA_LEVEL_720, createdAt = 50L)
        )

        val plan = planTiers(blobs, budgetBytes = 100L)

        assertEquals(setOf("h3", "h2"), plan.backedUp)
        assertEquals(setOf("h1", "h4"), plan.localOnly)
    }

    @Test
    fun `maintenance moves overflow blobs to local only tier and still resolves them`() {
        val transcoder = FakeTranscoder(initialTransform = { ByteArray(60) { i -> (i + it[0]).toByte() } })
        var now = 100L
        val store = engine(transcoder = transcoder, clock = { now }, budget = 100L)

        store.save("old.jpg", byteArrayOf(1))
        now = 200L
        store.save("new.jpg", byteArrayOf(2))
        store.runMaintenance()

        val oldFile = store.lookup("old.jpg")
        val newFile = store.lookup("new.jpg")
        assertNotNull(oldFile)
        assertNotNull(newFile)
        assertEquals(File(folder.root, "no_backup/anki_media"), oldFile!!.parentFile)
        assertEquals(File(folder.root, "files/anki_media"), newFile!!.parentFile)
        assertTrue(store.hasAll(listOf("old.jpg", "new.jpg")))
    }

    @Test
    fun `aging selects only level 720 blobs strictly older than threshold`() {
        val day = 24L * 60L * 60L * 1000L
        val now = 200L * day
        val blobs = mapOf(
            "too_new" to MediaBlobEntry(100, MEDIA_LEVEL_720, now - 90L * day),
            "old_720_a" to MediaBlobEntry(100, MEDIA_LEVEL_720, now - 91L * day),
            "old_720_b" to MediaBlobEntry(100, MEDIA_LEVEL_720, now - 120L * day),
            "old_480" to MediaBlobEntry(100, MEDIA_LEVEL_480, now - 120L * day)
        )

        val candidates = selectAgingCandidates(blobs, nowMs = now, maxAgeMs = 90L * day)

        assertEquals(listOf("old_720_b", "old_720_a"), candidates)
    }

    @Test
    fun `maintenance ages old blobs once and skips already small ones`() {
        val transcoder = FakeTranscoder(
            initialTransform = { ByteArray(100) { 7 } },
            agedTransform = { MediaReencodeResult.Encoded(ByteArray(40) { 3 }, MEDIA_LEVEL_480) }
        )
        var now = 1_000L
        val store = engine(transcoder = transcoder, clock = { now }, agingMs = 1_000L)

        store.save("a.jpg", "alpha".toByteArray())
        now = 5_000L
        store.runMaintenance()
        assertEquals(1, transcoder.agedCalls)

        val file = store.lookup("a.jpg")!!
        assertEquals(40L, file.length())

        store.runMaintenance()
        assertEquals(1, transcoder.agedCalls)
    }

    @Test
    fun `cap eviction selects oldest blobs first until under cap`() {
        val blobs = mapOf(
            "oldest" to MediaBlobEntry(size = 50, level = MEDIA_LEVEL_480, createdAt = 10L),
            "middle" to MediaBlobEntry(size = 50, level = MEDIA_LEVEL_480, createdAt = 20L),
            "newest" to MediaBlobEntry(size = 50, level = MEDIA_LEVEL_720, createdAt = 30L)
        )

        assertEquals(emptyList<String>(), selectCapEvictions(blobs, capBytes = 150L))
        assertEquals(listOf("oldest"), selectCapEvictions(blobs, capBytes = 100L))
        assertEquals(listOf("oldest", "middle"), selectCapEvictions(blobs, capBytes = 60L))
    }

    @Test
    fun `maintenance enforces safety cap and deletes oldest blobs and names`() {
        val transcoder = FakeTranscoder(initialTransform = { bytes -> ByteArray(60) { bytes[0] } })
        var now = 10L
        var evictedReported = 0
        val store = engine(
            transcoder = transcoder,
            clock = { now },
            budget = 1000L,
            cap = 100L,
            onCapEvicted = { count, _, _ -> evictedReported = count }
        )

        store.save("first.jpg", byteArrayOf(1))
        now = 20L
        store.save("second.jpg", byteArrayOf(2))
        store.runMaintenance()

        assertEquals(1, evictedReported)
        assertNull(store.lookup("first.jpg"))
        assertNotNull(store.lookup("second.jpg"))
    }

    @Test
    fun `index JSON round trips and tolerates corrupt or missing input`() {
        val original = MediaIndex(
            names = mapOf(
                "a.jpg" to MediaNameEntry("h1", 100L),
                "b.jpg" to MediaNameEntry("h1", 200L)
            ),
            blobs = mapOf(
                "h1" to MediaBlobEntry(1234L, MEDIA_LEVEL_720, 200L)
            )
        )
        val encoded = encodeMediaIndex(original)
        assertEquals(original, decodeMediaIndex(encoded))

        assertEquals(MediaIndex(), decodeMediaIndex(null))
        assertEquals(MediaIndex(), decodeMediaIndex(""))
        assertEquals(MediaIndex(), decodeMediaIndex("{not valid json"))

        val partial = """{"version":1,"names":{"good.jpg":{"hash":"h1","createdAt":10},"bad.jpg":{"hash":"","createdAt":10}},"blobs":{"h1":{"size":50,"level":720,"createdAt":10},"h2":{"size":50,"level":999,"createdAt":10}}}"""
        val decodedPartial = decodeMediaIndex(partial)
        assertEquals(setOf("good.jpg"), decodedPartial.names.keys)
        assertEquals(setOf("h1"), decodedPartial.blobs.keys)
    }

    @Test
    fun `migration plan filters existing names and orders oldest first`() {
        val planned = planMigration(
            legacyFiles = listOf(
                LegacyMediaFile("newer.jpg", 200L),
                LegacyMediaFile("already.jpg", 50L),
                LegacyMediaFile("older.jpg", 100L),
                LegacyMediaFile("..", 10L)
            ),
            existingNames = setOf("already.jpg")
        )
        assertEquals(listOf("older.jpg", "newer.jpg"), planned.map { it.name })
    }

    @Test
    fun `migrates legacy cache directory in maintenance and serves old files meanwhile`() {
        val legacyDir = File(folder.root, "files/anki_media_cache").apply { mkdirs() }
        val f1 = File(legacyDir, "one.jpg").apply {
            writeBytes("img-one".toByteArray())
            setLastModified(1000L)
        }
        val f2 = File(legacyDir, "two.jpg").apply {
            writeBytes("img-two".toByteArray())
            setLastModified(2000L)
        }

        val store = engine()
        assertEquals(f1.absolutePath, store.lookup("one.jpg")?.absolutePath)
        store.runMaintenance()
        assertFalse(f1.exists())
        assertFalse(f2.exists())
        assertFalse(legacyDir.exists())
        assertEquals(File(folder.root, "files/anki_media"), store.lookup("one.jpg")!!.parentFile)

        val index = decodeMediaIndex(File(folder.root, "files/anki_media/index.json").readText())
        assertEquals(1000L, index.names.getValue("one.jpg").createdAt)
        assertEquals(2000L, index.names.getValue("two.jpg").createdAt)

        val reopened = engine()
        reopened.runMaintenance()
        assertNotNull(reopened.lookup("one.jpg"))
        assertNotNull(reopened.lookup("two.jpg"))
    }

    @Test
    fun `migration interrupted after the index was written only removes the old file`() {
        val transcoder = FakeTranscoder()
        val store = engine(transcoder = transcoder)
        store.save("one.jpg", "img-one".toByteArray())
        val legacyDir = File(folder.root, "files/anki_media_cache").apply { mkdirs() }
        val stale = File(legacyDir, "one.jpg").apply { writeBytes("img-one".toByteArray()) }

        store.runMaintenance()

        assertEquals(1, transcoder.initialCalls)
        assertFalse(stale.exists())
        assertFalse(legacyDir.exists())
        assertNotNull(store.lookup("one.jpg"))
    }

    @Test
    fun `maintenance deletes orphan blobs but not when the index is unreadable`() {
        val store = engine()
        val kept = store.save("kept.jpg", "kept".toByteArray())
        val orphan = File(kept.parentFile, "deadbeef").apply { writeText("x") }
        store.runMaintenance()
        assertTrue(kept.isFile)
        assertFalse(orphan.exists())

        File(kept.parentFile, MEDIA_INDEX_FILENAME).writeText("{not json")
        val reopened = engine()
        reopened.runMaintenance()
        assertTrue(kept.isFile)
    }

    @Test
    fun `missing blob after restore returns null and lazily prunes index`() {
        val store = engine()
        val saved = store.save("restored.jpg", "data".toByteArray())
        assertTrue(saved.delete())

        val reloaded = engine()
        assertNull(reloaded.lookup("restored.jpg"))
        val index = decodeMediaIndex(File(folder.root, "files/anki_media/index.json").readText())
        assertTrue(index.names.isEmpty())
        assertTrue(index.blobs.isEmpty())
    }

    @Test
    fun `mime sniffing detects webp jpeg png gif and falls back`() {
        val webp = "RIFF\u0010\u0000\u0000\u0000WEBP".toByteArray()
        assertEquals("image/webp", sniffImageMimeType(webp, webp.size, "foo.jpg"))

        val jpeg = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xE0.toByte())
        assertEquals("image/jpeg", sniffImageMimeType(jpeg, jpeg.size, "foo.bin"))

        val png = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D)
        assertEquals("image/png", sniffImageMimeType(png, png.size, "foo.jpg"))

        val unknown = byteArrayOf(1, 2, 3, 4)
        assertEquals("image/jpeg", sniffImageMimeType(unknown, unknown.size, "foo.jpg"))
    }

    @Test
    fun `save enforces backup budget immediately without waiting for maintenance`() {
        val transcoder = FakeTranscoder(initialTransform = { bytes -> ByteArray(60) { bytes[0] } })
        var now = 100L
        val store = engine(transcoder = transcoder, clock = { now }, budget = 100L)

        store.save("old.jpg", byteArrayOf(1))
        now = 200L
        val newest = store.save("new.jpg", byteArrayOf(2))
        now = 50L
        val older = store.save("oldest.jpg", byteArrayOf(3))

        assertEquals(File(folder.root, "files/anki_media"), newest.parentFile)
        assertEquals(File(folder.root, "no_backup/anki_media"), older.parentFile)
        assertEquals(File(folder.root, "no_backup/anki_media"), store.lookup("old.jpg")?.parentFile)
        assertEquals(File(folder.root, "files/anki_media"), store.lookup("new.jpg")?.parentFile)
        assertEquals(File(folder.root, "no_backup/anki_media"), store.lookup("oldest.jpg")?.parentFile)
    }

    @Test
    fun `legacy migration keeps backed up tier within budget during migration`() {
        val legacyDir = File(folder.root, "files/anki_media_cache").apply { mkdirs() }
        File(legacyDir, "one.jpg").apply {
            writeBytes(byteArrayOf(1))
            setLastModified(1000L)
        }
        File(legacyDir, "two.jpg").apply {
            writeBytes(byteArrayOf(2))
            setLastModified(2000L)
        }
        File(legacyDir, "three.jpg").apply {
            writeBytes(byteArrayOf(3))
            setLastModified(3000L)
        }
        val transcoder = FakeTranscoder(initialTransform = { bytes -> ByteArray(60) { bytes[0] } })
        val store = engine(transcoder = transcoder, budget = 100L)

        store.runMaintenance()

        val backedDir = File(folder.root, "files/anki_media")
        val backedBlobBytes = backedDir.listFiles()
            ?.filter { it.isFile && it.name != MEDIA_INDEX_FILENAME }
            ?.sumOf { it.length() }
            ?: 0L
        assertTrue(backedBlobBytes <= 100L)
        assertEquals(backedDir, store.lookup("three.jpg")?.parentFile)
        assertEquals(File(folder.root, "no_backup/anki_media"), store.lookup("two.jpg")?.parentFile)
        assertEquals(File(folder.root, "no_backup/anki_media"), store.lookup("one.jpg")?.parentFile)
    }
}
