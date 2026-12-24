/*
 * Gaten
 * Copyright (C) 2026 Anurag Raut
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package com.gaten.app.anki

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AnkiExporterTest {

    private val defaults = AnkiSettings()

    @Test
    fun ankiDroidMissingHidesTheAction() {
        assertEquals(
            AnkiStatus.NotInstalled,
            ankiStatus(installed = false, permissionGranted = true)
        )
        assertEquals(
            AnkiStatus.NotInstalled,
            ankiStatus(installed = false, permissionGranted = false)
        )
    }

    @Test
    fun ankiDroidWithoutItsPermissionAsksForIt() {
        assertEquals(
            AnkiStatus.NeedsPermission,
            ankiStatus(installed = true, permissionGranted = false)
        )
    }

    @Test
    fun ankiDroidWithItsPermissionIsReady() {
        assertEquals(AnkiStatus.Ready, ankiStatus(installed = true, permissionGranted = true))
    }

    @Test
    fun existingNoteWinsOverTheAdd() {
        assertEquals(AddOutcome.DUPLICATE, addOutcome(duplicate = true, added = true))
        assertEquals(AddOutcome.DUPLICATE, addOutcome(duplicate = true, added = false))
    }

    @Test
    fun acceptedNoteReportsAdded() {
        assertEquals(AddOutcome.ADDED, addOutcome(duplicate = false, added = true))
    }

    @Test
    fun rejectedNoteReportsFailure() {
        assertEquals(AddOutcome.FAILED, addOutcome(duplicate = false, added = false))
    }

    @Test
    fun cachedDeckIsKeptWhileItStillCarriesTheConfiguredName() {
        val decks = mapOf(1L to "Default", 7L to "Gaten")
        assertEquals(7L, resolveDeckId(cachedId = 7L, decks = decks, deckName = "Gaten"))
    }

    @Test
    fun deckRenamedInAnkiDroidIsNotKeptByItsCachedId() {
        val decks = mapOf(1L to "Default", 7L to "Japanese")
        assertNull(resolveDeckId(cachedId = 7L, decks = decks, deckName = "Gaten"))
    }

    @Test
    fun deckIsFoundByItsExactName() {
        val decks = mapOf(1L to "Default", 3L to "Gaten", 4L to "Gaten::JLPT")
        assertEquals(3L, resolveDeckId(cachedId = null, decks = decks, deckName = "Gaten"))
        assertEquals(4L, resolveDeckId(cachedId = 1L, decks = decks, deckName = "Gaten::JLPT"))
        // A deck the settings no longer name is not a match, however similar.
        assertNull(resolveDeckId(cachedId = 1L, decks = decks, deckName = "Gaten::JLPT N5"))
    }

    @Test
    fun missingDeckIsCreated() {
        assertNull(resolveDeckId(cachedId = null, decks = emptyMap(), deckName = "Gaten"))
        assertNull(resolveDeckId(cachedId = 9L, decks = mapOf(1L to "Default"), deckName = "Gaten"))
    }

    @Test
    fun duplicateKeyIsTheFirstField() {
        assertEquals("食べる", duplicateKey(arrayOf("食べる", "たべる")))
        assertEquals("", duplicateKey(emptyArray()))
        assertEquals("", duplicateKey(arrayOf("", "たべる")))
    }

    @Test
    fun defaultLayoutKeepsTheNoteTypeNameOlderGatenCreated() {
        assertEquals("Gaten", managedModelName(defaults))
    }

    @Test
    fun eachLayoutGetsItsOwnNoteTypeName() {
        val custom = defaults.copy(front = "{{Expression}}<br>{{Reading}}")
        val other = defaults.copy(css = ".card { text-align: left; }")

        val name = managedModelName(custom)
        assertTrue(name.startsWith("Gaten "))
        assertNotEquals("Gaten", name)
        // Enough of the digest to recognise, and all of it hex.
        assertEquals(16, name.removePrefix("Gaten ").length)
        assertTrue(name.removePrefix("Gaten ").all { it in "0123456789abcdef" })
        // Same templates, same name; a different layout, a different one.
        assertEquals(name, managedModelName(custom.copy(deckName = "JLPT", tags = "n5")))
        assertNotEquals(name, managedModelName(other))
    }

    @Test
    fun sharedTextCarriesTheCardsFieldsWithoutTheirMarkup() {
        val card = AnkiCard(
            expression = "食べる",
            reading = "たべる",
            meaning = "to eat<br><small>Ichidan verb</small>"
        )

        assertEquals("たべる\nto eat\nIchidan verb", shareText(card))
    }

    @Test
    fun sharedTextDecodesTheFieldsEscapingExactlyOnce() {
        val card = AnkiCard(
            expression = "猫",
            reading = "",
            meaning = "a&lt;b &amp; c&gt;d &amp;lt;"
        )

        // "<", ">" and "&" reach the sheet as themselves; a literal "&lt;" in the dictionary text
        // stays "&lt;", which is what decoding the ampersand last is for.
        assertEquals("a<b & c>d &lt;", shareText(card))
    }

    @Test
    fun sharedTextLeavesOutTheFieldsTheCardDoesNotHave() {
        assertEquals(
            "cat",
            shareText(AnkiCard(expression = "猫", reading = "", meaning = "cat"))
        )
        assertEquals(
            "",
            shareText(AnkiCard(expression = "猫", reading = "", meaning = ""))
        )
    }

    private val taberu = AnkiCard(expression = "食べる", reading = "たべる", meaning = "to eat")

    @Test
    fun gatensOwnNoteOfTheWordMayBeRemoved() {
        assertTrue(noteIsOfWord(listOf("食べる", "たべる", "to eat"), taberu, defaults))
        // Edits in AnkiDroid to the meaning, markup around a value and an emptied reading keep it.
        assertTrue(noteIsOfWord(listOf("<b>食べる</b>", "たべる<br>", "my own gloss"), taberu, defaults))
        assertTrue(noteIsOfWord(listOf("食べる", "", ""), taberu, defaults))
    }

    @Test
    fun aHomographReadAnotherWayIsKept() {
        val karai = AnkiCard(expression = "辛い", reading = "つらい", meaning = "painful")
        assertFalse(noteIsOfWord(listOf("辛い", "からい", "spicy"), karai, defaults))
    }

    @Test
    fun aChosenNoteTypeMatchedOnItsReadingKeepsOtherWords() {
        val settings = defaults.copy(
            modelId = 5L,
            modelFields = listOf("Kana", "Kanji", "Notes"),
            fieldSources = listOf(AnkiField.READING, AnkiField.EXPRESSION, AnkiField.EMPTY)
        )
        assertTrue(noteIsOfWord(listOf("たべる", "食べる", "hand written"), taberu, settings))
        // Same reading, another word's spelling: the duplicate check matches it, removal must not.
        assertFalse(noteIsOfWord(listOf("たべる", "喰べる", ""), taberu, settings))
        assertFalse(noteIsOfWord(listOf("たべる", "", ""), taberu, settings))
        // A note whose shape no longer fits the mapping is never judged to be the word's.
        assertFalse(noteIsOfWord(listOf("たべる", "食べる"), taberu, settings))
    }

    @Test
    fun escapedSpellingsCompareAsTheyRead() {
        val card = AnkiCard(expression = "Q&amp;A", reading = "", meaning = "")
        assertTrue(noteIsOfWord(listOf("Q&amp;A", "きゅうあんどえい", ""), card, defaults))
    }

    @Test
    fun onlyExactlyTheConfirmedNotesAreDeleted() {
        assertTrue(sameNotes(setOf(1L, 2L), listOf(2L, 1L)))
        assertFalse(sameNotes(setOf(1L), listOf(1L, 2L)))
        assertFalse(sameNotes(setOf(1L, 2L), listOf(1L)))
        assertFalse(sameNotes(setOf(1L), emptyList()))
        assertFalse(sameNotes(emptySet(), emptyList()))
    }

    @Test
    fun `deck names are the unique decks of the cards`() {
        val names = mapOf(1L to "Gaten", 2L to "Japanese::Core")
        assertEquals(listOf("Japanese::Core", "Gaten"), deckNamesOf(listOf(2L, 1L, 2L), names))
    }

    @Test
    fun `a deck that cannot be named leaves the whole list out`() {
        assertEquals(emptyList<String>(), deckNamesOf(listOf(1L, 9L), mapOf(1L to "Gaten")))
        assertEquals(emptyList<String>(), deckNamesOf(listOf(1L), mapOf(1L to "")))
        assertEquals(emptyList<String>(), deckNamesOf(listOf(1L), null))
    }

    @Test
    fun aLegacyGatenNoteKeepsTheDefaultsUnderANewName() {
        assertEquals("Gaten v2", managedModelName(defaults, listOf("Basic", "Gaten")))
        assertEquals("Gaten", managedModelName(defaults, listOf("Basic", "Gaten v2")))
    }

    @Test
    fun onlyGatensOwnNoteTypeNamesCountAsLegacy() {
        assertTrue(isGatenModelName("Gaten"))
        assertTrue(isGatenModelName("Gaten+"))
        assertTrue(isGatenModelName("Gaten 0123456789abcdef"))
        assertFalse(isGatenModelName("Gaten v2"))
        assertFalse(isGatenModelName("Gaten mining"))
        assertFalse(isGatenModelName("Basic"))
    }

    @Test
    fun theSixFieldNoteOfTheWordMayBeRemoved() {
        val note = listOf("食べる", "たべる", "to eat", "<b>食べる</b>", "<img src=\"a.jpg\">", "1")

        assertTrue(noteIsOfWord(note, taberu, defaults))
        assertFalse(noteIsOfWord(note.dropLast(1), taberu, defaults))
    }

    @Test
    fun mediaFilenameIsReadFromAnkiDroidsMarkup() {
        assertEquals("gaten_12.jpg", mediaFilename("<img src=\"gaten_12.jpg\" />"))
        assertEquals("gaten_12.jpg", mediaFilename("gaten_12.jpg"))
        assertEquals("gaten_12.jpg", mediaFilename("/gaten_12.jpg"))
        assertNull(mediaFilename(""))
        assertNull(mediaFilename("<img src=\"../gaten.jpg\" />"))
        assertEquals("<img src=\"gaten_12.jpg\">", imageMarkup("gaten_12.jpg"))
    }

    @Test
    fun anImageIsOnlyPreparedWhenTheNoteTypeCanHoldIt() {
        assertTrue(usesImage(defaults))
        val mapped = defaults.copy(
            modelId = 5L,
            modelFields = listOf("Word", "Picture"),
            fieldSources = listOf(AnkiField.EXPRESSION, AnkiField.EMPTY)
        )
        assertFalse(usesImage(mapped))
        assertTrue(usesImage(mapped.copy(fieldSources = listOf(AnkiField.EXPRESSION, AnkiField.IMAGE))))
    }
}
