package com.gaten.app.captions

import android.content.Context
import android.util.Log
import com.google.android.play.core.assetpacks.AssetPackManagerFactory
import java.io.File

/**
 * One-time cleanup after the Enhanced (ReazonSpeech) live-captions engine was removed.
 *
 * Earlier builds could fetch a ~160 MB `speech` Play asset pack. This build no longer declares it,
 * so on the first launch after the update the stored "enhanced" mode is rewritten to Standard and
 * the pack is asked to be removed to free the storage. Everything here is best effort: a failure is
 * logged and never surfaces, and the removal is not retried once attempted.
 */
object LegacySpeechCleanup {
    private const val TAG = "GatenSpeechCleanup"
    private const val PREFS = "speech_recognition"
    private const val KEY_DONE = "legacy_speech_pack_cleanup_done"

    /** The Play asset pack name the removed engine was delivered in. */
    internal const val LEGACY_PACK_NAME = "speech"

    /** Directories under filesDir an older build could have written speech model files to. */
    internal val LEGACY_FILE_DIRS = listOf("speech", "reazonspeech")

    /** Runs [run] on a background thread; never throws. */
    fun start(context: Context) {
        val appContext = context.applicationContext
        try {
            Thread({ run(appContext) }, TAG).apply { isDaemon = true }.start()
        } catch (t: Throwable) {
            Log.w(TAG, "Could not start the legacy speech cleanup", t)
        }
    }

    fun run(context: Context) {
        val appContext = context.applicationContext
        try {
            SpeechPreference.migrateLegacy(appContext)
        } catch (t: Throwable) {
            Log.w(TAG, "Could not migrate the stored speech mode", t)
        }
        val prefs = try {
            appContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        } catch (t: Throwable) {
            Log.w(TAG, "Could not read the speech preferences", t)
            return
        }
        if (prefs.getBoolean(KEY_DONE, false)) return
        // Marked first: a removal that crashes the process must not run again on every launch.
        prefs.edit().putBoolean(KEY_DONE, true).apply()
        for (name in LEGACY_FILE_DIRS) {
            try {
                File(appContext.filesDir, name).takeIf { it.exists() }?.deleteRecursively()
            } catch (t: Throwable) {
                Log.w(TAG, "Could not delete $name", t)
            }
        }
        try {
            val manager = AssetPackManagerFactory.getInstance(appContext)
            if (manager.getPackLocation(LEGACY_PACK_NAME) == null) return
            manager.removePack(LEGACY_PACK_NAME)
                .addOnFailureListener { e -> Log.w(TAG, "Play could not remove the speech pack", e) }
        } catch (t: Throwable) {
            Log.w(TAG, "Could not remove the legacy speech pack", t)
        }
    }
}
