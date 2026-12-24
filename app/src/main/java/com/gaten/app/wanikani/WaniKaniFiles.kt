/*
 * Gaten
 * Copyright (C) 2026 Anurag Raut
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package com.gaten.app.wanikani

import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.security.MessageDigest

/**
 * What the account-scoped files share: where they live, how they are written, and the one lock that
 * orders them.
 *
 * Everything the account owns on this device sits in `<root>/account/<fingerprint>/`, where the
 * fingerprint is the SHA-256 digest of the token (never the token), so two tokens never share a file.
 * There are two roots. What WaniKani can serve again - assignments, subjects, statistics, audio - is
 * under the cache in `noBackupFilesDir`, beside the token. What only this phone knows - the answers
 * waiting to be sent, the ledger of accepted reviews, an unfinished lesson batch - is under
 * `filesDir/wanikani`, which Android Auto Backup restores after a reinstall; the same token gives the
 * same fingerprint, so reconnecting finds that history again. **Disconnect** deletes both.
 */
internal object WaniKaniFiles {

    /**
     * One lock for every read-modify-write of an account file in the process. The repository builds a
     * client per call, so the lock cannot live on one; it is held only around file work, never around
     * a request, which is what lets an answer be queued while an earlier one is still being sent.
     */
    val lock = Any()

    /** The folder of the account behind [token]. */
    fun accountDir(cache: File, token: String): File = File(File(cache, ACCOUNT), fingerprint(token))

    /** The SHA-256 digest of [token] as hex, shortened to a file name; a digest, never the token. */
    fun fingerprint(token: String): String =
        MessageDigest.getInstance("SHA-256").digest(token.toByteArray())
            .joinToString("") { "%02x".format(it) }
            .take(FINGERPRINT_CHARS)

    fun read(file: File): String? = try {
        if (file.isFile) file.readText().takeIf { it.isNotBlank() } else null
    } catch (e: IOException) {
        null
    }

    /** Writes through a unique temp file and a rename, so a reader never sees a half-written file. */
    fun write(file: File, text: String): Boolean = try {
        file.parentFile?.mkdirs()
        val temp = File.createTempFile(file.name, PART, file.parentFile)
        try {
            temp.writeText(text)
            if (temp.renameTo(file)) {
                true
            } else {
                file.delete()
                temp.renameTo(file)
            }
        } finally {
            temp.delete()
        }
    } catch (e: IOException) {
        false
    }

    /**
     * Moves each of [filenames] from where older builds kept it (inside the cache, so outside the
     * backup) to [stateAccountDir]. Idempotent: a file already moved is skipped, and a copy left
     * behind by an interrupted move is dropped once the new one exists.
     */
    fun migrateAccountState(legacyAccountDir: File, stateAccountDir: File, filenames: List<String>) {
        if (legacyAccountDir.absolutePath == stateAccountDir.absolutePath) return
        if (!legacyAccountDir.isDirectory) return
        synchronized(lock) {
            for (name in filenames) {
                migrateFileLocked(File(legacyAccountDir, name), File(stateAccountDir, name))
            }
        }
    }

    /** Moves [legacyFile] to [targetFile]; true only when this call moved it. */
    fun migrateFileIfNeeded(legacyFile: File, targetFile: File): Boolean {
        if (legacyFile.absolutePath == targetFile.absolutePath) return false
        return synchronized(lock) {
            migrateFileLocked(legacyFile, targetFile)
        }
    }

    /**
     * Copy, fsync, rename, then delete the old file: an interruption before the rename leaves the old
     * file as the only copy, and one after it leaves the new file, which wins. The leftover old copy
     * is deleted then rather than kept, or a later clear of the new file (an outbox drained, a lesson
     * finished) would let the stale one be moved back in.
     */
    private fun migrateFileLocked(legacyFile: File, targetFile: File): Boolean {
        if (!legacyFile.isFile) return false
        if (targetFile.isFile) {
            legacyFile.delete()
            return false
        }
        return try {
            targetFile.parentFile?.mkdirs()
            val temp = File.createTempFile(targetFile.name, PART, targetFile.parentFile)
            try {
                legacyFile.inputStream().use { input ->
                    FileOutputStream(temp).use { out ->
                        input.copyTo(out)
                        out.fd.sync()
                    }
                }
                if (!temp.renameTo(targetFile)) {
                    return false
                }
                legacyFile.delete()
                true
            } finally {
                if (temp.exists()) temp.delete()
            }
        } catch (_: IOException) {
            false
        }
    }

    private const val ACCOUNT = "account"
    private const val FINGERPRINT_CHARS = 32
    private const val PART = ".part"
}
