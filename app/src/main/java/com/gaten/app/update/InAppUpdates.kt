/*
 * Gaten
 * Copyright (C) 2026 Anurag Raut
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package com.gaten.app.update

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.SystemClock
import android.util.Log
import androidx.activity.ComponentActivity
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import com.gaten.app.PlayInstall
import com.gaten.app.rn.GatenBridgeEmitter
import com.google.android.play.core.appupdate.AppUpdateInfo
import com.google.android.play.core.appupdate.AppUpdateManager
import com.google.android.play.core.appupdate.AppUpdateManagerFactory
import com.google.android.play.core.install.model.UpdateAvailability

private const val TAG = "InAppUpdates"
internal const val PLAY_STORE_PACKAGE = "com.android.vending"

enum class UpdatePrompt(val key: String?) {
    NONE(null),
    AVAILABLE("available"),
    OPEN_FAILED("open_failed"),
    PLAY_HANDOFF("play_handoff"),
}

internal class UpdateSession {
    @Volatile
    var prompt = UpdatePrompt.NONE
    var lastCheckAt: Long? = null
    var offeredVersionCode: Int? = null
    var openedVersionCode: Int? = null
}

private val processUpdateSession = UpdateSession()

internal data class UpdateCandidate(
    val availability: UpdateAvailabilityState,
    val versionCode: Int,
)

internal interface UpdatePlatform {
    fun requestCandidate(onCandidate: (UpdateCandidate) -> Unit)
    fun openStoreListing(): Boolean
    fun promptChanged()
    fun warn(message: String, error: Throwable? = null)
}

internal fun openPlayStoreListing(
    packageName: String,
    openUri: (uri: String, targetPackage: String?) -> Boolean,
): Boolean =
    openUri("market://details?id=$packageName", PLAY_STORE_PACKAGE) ||
        openUri("https://play.google.com/store/apps/details?id=$packageName", null)

internal class UpdateController(
    private val session: UpdateSession,
    private val store: UpdateStore,
    private val platform: UpdatePlatform,
    private val wallClock: () -> Long,
    private val monotonicClock: () -> Long,
) {
    val prompt: UpdatePrompt
        get() = session.prompt

    fun onResume() {
        val now = monotonicClock()
        if (!UpdateCheckThrottle.shouldCheck(session.lastCheckAt, now)) return
        platform.requestCandidate { candidate ->
            session.lastCheckAt = monotonicClock()
            act(candidate)
        }
    }

    /** Keep the banner available for retry if neither Play nor a browser can open the listing. */
    fun accept(): Boolean {
        if (session.prompt == UpdatePrompt.NONE) {
            return false
        }
        return if (platform.openStoreListing()) {
            session.openedVersionCode = session.offeredVersionCode
            show(UpdatePrompt.PLAY_HANDOFF)
            true
        } else {
            platform.warn("Could not open Google Play listing")
            show(UpdatePrompt.OPEN_FAILED)
            false
        }
    }

    fun dismiss() {
        if (session.prompt == UpdatePrompt.NONE) {
            return
        }
        recordOfferDismissal()
        show(UpdatePrompt.NONE)
    }

    private fun act(candidate: UpdateCandidate) {
        when (UpdateDecider.decide(inputs(candidate))) {
            UpdateAction.None -> show(UpdatePrompt.NONE)
            UpdateAction.PromptUpdate -> {
                // Returning from Play does not tell us whether the user started the download.
                if (session.prompt != UpdatePrompt.NONE && candidate.versionCode == session.openedVersionCode) return
                session.offeredVersionCode = candidate.versionCode
                show(UpdatePrompt.AVAILABLE)
            }
        }
    }

    private fun inputs(candidate: UpdateCandidate) = UpdateInputs(
        isPlayInstall = true,
        availability = candidate.availability,
        availableVersionCode = candidate.versionCode,
        lastDismissedVersionCode = store.dismissedVersionCode,
        lastDismissedAt = store.dismissedAt,
        now = wallClock(),
    )

    private fun recordOfferDismissal() {
        session.offeredVersionCode?.let { store.recordDismissal(it, wallClock()) }
    }

    private fun show(prompt: UpdatePrompt) {
        if (session.prompt == prompt) return
        session.prompt = prompt
        platform.promptChanged()
    }
}

private object ProcessAppUpdates {
    private var manager: AppUpdateManager? = null
    private var controller: UpdateController? = null
    private var activeActivity: ComponentActivity? = null

    private val platform: UpdatePlatform = object : UpdatePlatform {
        override fun requestCandidate(onCandidate: (UpdateCandidate) -> Unit) {
            quietly {
                manager?.appUpdateInfo
                    ?.addOnSuccessListener { info ->
                        quietly { onCandidate(candidate(info)) }
                    }
                    ?.addOnFailureListener { error ->
                        warn("appUpdateInfo failed", error)
                    }
            }
        }

        override fun openStoreListing(): Boolean {
            val activity = activeActivity ?: return false
            return openPlayStoreListing(activity.packageName) { uri, targetPackage ->
                view(activity, uri, targetPackage)
            }
        }

        override fun promptChanged() {
            GatenBridgeEmitter.emitUpdatePromptChanged()
        }

        override fun warn(message: String, error: Throwable?) {
            Log.w(TAG, message, error)
        }
    }

    /** Reuse the process-wide Play manager across activity recreation and skip sideloaded builds. */
    fun attach(activity: ComponentActivity): Boolean {
        val resolved = quietly {
            debugAppUpdateManager(activity)
                ?: manager
                ?: if (PlayInstall.isPlayInstall(activity)) {
                    AppUpdateManagerFactory.create(activity.applicationContext)
                } else {
                    null
                }
        } ?: return false

        if (resolved !== manager) {
            manager = resolved
            controller = UpdateController(
                session = processUpdateSession,
                store = UpdatePreferences(activity.applicationContext),
                platform = platform,
                wallClock = System::currentTimeMillis,
                monotonicClock = SystemClock::elapsedRealtime,
            )
        }

        activeActivity = activity
        return true
    }

    fun detach(activity: ComponentActivity) {
        if (activeActivity !== activity) return
        activeActivity = null
    }

    fun onResume() {
        controller?.onResume()
    }

    fun accept(): Boolean = controller?.accept() == true

    fun dismiss() {
        controller?.dismiss()
    }

    val prompt: UpdatePrompt
        get() = controller?.prompt ?: UpdatePrompt.NONE

    fun currentPrompt(context: Context): UpdatePrompt =
        if (isEnabled(context)) processUpdateSession.prompt else UpdatePrompt.NONE

    private fun isEnabled(context: Context): Boolean =
        manager != null || hasDebugAppUpdateManager() || PlayInstall.isPlayInstall(context)

    private fun candidate(info: AppUpdateInfo) = UpdateCandidate(
        availability = if (info.updateAvailability() == UpdateAvailability.UPDATE_AVAILABLE) {
            UpdateAvailabilityState.AVAILABLE
        } else {
            UpdateAvailabilityState.NONE
        },
        versionCode = info.availableVersionCode(),
    )

    private fun view(activity: Activity, uri: String, targetPackage: String? = null): Boolean = quietly {
        val intent = Intent(Intent.ACTION_VIEW, Uri.parse(uri))
        if (targetPackage != null) intent.setPackage(targetPackage)
        activity.startActivity(intent)
        true
    } == true

    private inline fun <T> quietly(block: () -> T): T? = try {
        block()
    } catch (_: Exception) {
        null
    }
}

class InAppUpdates(private val activity: ComponentActivity) : DefaultLifecycleObserver {
    private val enabled: Boolean = ProcessAppUpdates.attach(activity)

    init {
        if (enabled) {
            activity.lifecycle.addObserver(this)
        }
    }

    val prompt: UpdatePrompt
        get() = if (enabled) ProcessAppUpdates.prompt else UpdatePrompt.NONE

    override fun onResume(owner: LifecycleOwner) {
        ProcessAppUpdates.onResume()
    }

    override fun onDestroy(owner: LifecycleOwner) {
        ProcessAppUpdates.detach(activity)
    }

    fun accept(): Boolean = if (enabled) ProcessAppUpdates.accept() else false

    fun dismiss() {
        if (enabled) ProcessAppUpdates.dismiss()
    }

    companion object {
        fun currentPrompt(context: Context): UpdatePrompt = ProcessAppUpdates.currentPrompt(context)
    }
}
