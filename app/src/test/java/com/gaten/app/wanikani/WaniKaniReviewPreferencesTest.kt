/*
 * Gaten
 * Copyright (C) 2026 Anurag Raut
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package com.gaten.app.wanikani

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/** The review setting's rules: the allowed sizes, the default, and that a size belongs to one account. */
class WaniKaniReviewPreferencesTest {

    private class Credentials(var token: String?) : WaniKaniCredentials {
        override fun hasToken() = token != null
        override fun read() = token
        override fun save(token: String): Boolean { this.token = token; return true }
        override fun clear(): Boolean { token = null; return true }
    }

    private class Storage(var accepts: Boolean = true) : WaniKaniReviewStorage {
        val values = HashMap<String, Any>()
        override fun getInt(key: String, default: Int) = values[key] as? Int ?: default
        override fun getBoolean(key: String, default: Boolean) = values[key] as? Boolean ?: default
        override fun putInt(key: String, value: Int): Boolean { if (accepts) values[key] = value; return accepts }
        override fun putBoolean(key: String, value: Boolean): Boolean { if (accepts) values[key] = value; return accepts }
    }

    @Test
    fun `the default is all subjects`() {
        val snapshot = WaniKaniReviewPreferences(Credentials("a"), Storage()).read()
        assertEquals(ALL_SESSION_SIZE, snapshot.sessionSize)
    }

    @Test
    fun `only All and tens from 10 to 100 are accepted`() {
        val valid = listOf(0) + (10..100 step 10)
        valid.forEach { assertTrue("$it", isValidSessionSize(it)) }
        listOf(-10, 5, 15, 101, 110, 99).forEach { assertFalse("$it", isValidSessionSize(it)) }
        val preferences = WaniKaniReviewPreferences(Credentials("a"), Storage())
        assertThrows(IllegalArgumentException::class.java) { preferences.setSessionSize(25) }
        assertEquals(40, preferences.setSessionSize(40).sessionSize)
    }

    @Test
    fun `a session size belongs to the account that chose it`() {
        val credentials = Credentials("first-token")
        val storage = Storage()
        val preferences = WaniKaniReviewPreferences(credentials, storage)
        preferences.setSessionSize(30)
        credentials.token = "second-token"
        assertEquals(ALL_SESSION_SIZE, preferences.read().sessionSize)
        preferences.setSessionSize(70)
        credentials.token = "first-token"
        assertEquals(30, preferences.read().sessionSize)
        assertFalse(storage.values.keys.any { it.contains("token") })
    }

    @Test
    fun `an unreadable stored size reads as All and a failed write is reported`() {
        val storage = Storage()
        val preferences = WaniKaniReviewPreferences(Credentials(null), storage)
        storage.values["session_size:none"] = 37
        assertEquals(ALL_SESSION_SIZE, preferences.read().sessionSize)
        storage.accepts = false
        assertThrows(IllegalStateException::class.java) { preferences.setSessionSize(20) }
    }
}
