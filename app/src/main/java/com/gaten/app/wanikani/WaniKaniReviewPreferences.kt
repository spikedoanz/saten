/*
 * Gaten
 * Copyright (C) 2026 Anurag Raut
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package com.gaten.app.wanikani

import android.content.Context
import android.content.SharedPreferences
import java.security.MessageDigest

/** Where the small review and lookup settings are kept; an interface so the rules run on a plain JVM. */
internal interface WaniKaniReviewStorage {
    fun getInt(key: String, default: Int): Int
    fun getBoolean(key: String, default: Boolean): Boolean

    /** Stores the value; false when it is not on disk afterwards. */
    fun putInt(key: String, value: Int): Boolean
    fun putBoolean(key: String, value: Boolean): Boolean
}

/**
 * The review session's own setting, device-local:
 *
 * - **Reviews per session** - [ALL_SESSION_SIZE] (0, the default) or 10..100 in steps of ten. The
 *   session takes that many subjects from the front of the due queue. Account-scoped: the key
 *   carries a short digest of the stored token (the digest, never the token, and it never reaches
 *   JS), so another account on the same device starts from "All". With no token stored the value is
 *   kept under a scope of its own that no account reads.
 *
 * It is never sent to WaniKani.
 */
internal class WaniKaniReviewPreferences(
    private val credentials: WaniKaniCredentials,
    private val storage: WaniKaniReviewStorage,
) {

    constructor(context: Context) : this(
        KeystoreCredentials(context.applicationContext),
        PreferenceReviewStorage(
            context.applicationContext.getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE)
        ),
    )

    data class Snapshot(val sessionSize: Int)

    @Synchronized
    fun read(): Snapshot {
        val stored = storage.getInt(sizeKey(), ALL_SESSION_SIZE)
        return Snapshot(
            // A value outside the offered steps (an older or hand-edited file) reads as "All" rather
            // than as a session of an odd length.
            sessionSize = if (isValidSessionSize(stored)) stored else ALL_SESSION_SIZE,
        )
    }

    @Synchronized
    fun setSessionSize(size: Int): Snapshot {
        require(isValidSessionSize(size)) { "Reviews per session must be All or 10 to 100 in tens." }
        check(storage.putInt(sizeKey(), size)) { "The session size could not be saved." }
        return read()
    }

    private fun sizeKey(): String {
        val scope = credentials.read()?.let { token ->
            MessageDigest.getInstance("SHA-256").digest(token.toByteArray())
                .joinToString("") { "%02x".format(it) }
                .take(DIGEST_CHARS)
        } ?: NO_ACCOUNT
        return "$KEY_SESSION_SIZE:$scope"
    }

    private companion object {
        const val PREFERENCES = "wanikani_review_preferences"
        const val KEY_SESSION_SIZE = "session_size"
        const val NO_ACCOUNT = "none"
        const val DIGEST_CHARS = 16
    }
}

/** 0 means every due subject. */
internal const val ALL_SESSION_SIZE = 0
internal const val MIN_SESSION_SIZE = 10
internal const val MAX_SESSION_SIZE = 100

/** Whether [size] is one the picker offers: All, or 10 through 100 in steps of ten. */
internal fun isValidSessionSize(size: Int): Boolean =
    size == ALL_SESSION_SIZE || (size in MIN_SESSION_SIZE..MAX_SESSION_SIZE && size % 10 == 0)

private class PreferenceReviewStorage(private val preferences: SharedPreferences) : WaniKaniReviewStorage {
    override fun getInt(key: String, default: Int): Int = preferences.getInt(key, default)
    override fun getBoolean(key: String, default: Boolean): Boolean = preferences.getBoolean(key, default)
    override fun putInt(key: String, value: Int): Boolean = preferences.edit().putInt(key, value).commit()
    override fun putBoolean(key: String, value: Boolean): Boolean =
        preferences.edit().putBoolean(key, value).commit()
}
