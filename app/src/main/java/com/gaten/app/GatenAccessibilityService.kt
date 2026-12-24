/*
 * Gaten
 * Copyright (C) 2026 Anurag Raut
 * Portions derived from CircleToSearch, Copyright (C) 2025 AKS-Labs
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package com.gaten.app

import android.accessibilityservice.AccessibilityService
import android.app.ActivityOptions
import android.app.KeyguardManager
import android.app.Notification
import android.content.BroadcastReceiver
import android.content.ClipData
import android.content.ClipboardManager
import android.content.ComponentCallbacks2
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.res.Configuration
import android.graphics.Bitmap
import android.hardware.display.DisplayManager
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.provider.Settings
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.util.Log
import android.view.Display
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import android.widget.Toast
import androidx.core.content.FileProvider
import com.gaten.app.captions.CaptionProjectionActivity
import com.gaten.app.captions.LiveCaptionService
import com.gaten.app.data.BitmapRepository
import com.gaten.app.lifecycle.CaptureToken
import com.gaten.app.lifecycle.DisplayGeometry
import com.gaten.app.lifecycle.DisplayOrientation
import com.gaten.app.lifecycle.LookupDismissal
import com.gaten.app.lifecycle.NotificationEvent
import com.gaten.app.lifecycle.WindowEvent
import com.gaten.app.lifecycle.classifyNotificationEvent
import com.gaten.app.lifecycle.classifyWindowEvent
import com.gaten.app.lifecycle.displayChanged
import com.gaten.app.lifecycle.lookupAdmitted
import com.gaten.app.media.MediaPauser
import com.gaten.app.ocr.A11yCollection
import com.gaten.app.ocr.AccessibilityText
import com.gaten.app.ocr.OcrModels
import com.gaten.app.ocr.TinygradOcrEngine
import com.gaten.app.rn.AccessibilityReturn
import com.gaten.app.rn.GatenBridgeEmitter
import com.gaten.app.trigger.BottomScreenshotWidget
import com.gaten.app.trigger.FloatingTriggerButton
import com.gaten.app.trigger.TriggerPreferences
import java.io.File
import java.io.FileOutputStream
import com.gaten.app.ui.captions.CaptionScreenCapturer
import com.gaten.app.ui.captions.CaptionScreenshotResult
import com.gaten.app.ui.captions.CaptionWindowController
import com.gaten.app.ui.overlay.OverlayWindowController
import kotlinx.coroutines.CompletableDeferred
import java.util.concurrent.Executor
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors

/**
 * How long a trigger from the Quick Settings tile waits for the shade to collapse before capturing.
 *
 * The service can see the shade — `flagRetrieveInteractiveWindows` is set in
 * `accessibility_service_config.xml` — but nothing short of the pixels proves the collapse has
 * finished. The window list keeps the shade's window at full-display bounds for the whole
 * animation and only hands focus back when the dismissal starts, on the emulator at ≈125 ms into a
 * ≈185 ms collapse; SystemUI emits no completion event. Capturing on that signal froze a
 * half-collapsed shade, so the tile waits a fixed time.
 *
 * Measured on the API 34 emulator at animation scale 1.0, the shade is visually gone ≈150–200 ms
 * after the dismissal dispatch. This wait is that bound plus a safety band; every tile capture in
 * `docs/pr-evidence/overlay-startup-ticktick/` was taken with it and held no shade. If a device's
 * collapse is slower, the band absorbs it; a half-collapsed shade in a capture means this is too
 * short for that device and it must go back up.
 */
private const val ShadeCollapseMs = 300L

/**
 * Gaten' only use of the accessibility framework: screenshots the screen when a lookup is
 * triggered, stores the bitmap in [BitmapRepository] and draws the lookup overlay in a window of
 * its own — [OverlayWindowController], not an activity, so the app behind keeps playing.
 *
 * A lookup is only ever useful on the screen the user is looking at, so the service watches for the
 * ways that stops being true: the screen going off or the keyguard locking, a call, a firing alarm
 * or the power menu arriving, the display rotating under a frozen frame, and the service itself
 * being unbound or destroyed. Those dismissals end the lookup without playing the media back,
 * because the media was paused for a lookup that is over; the user's own dismissals — back, the
 * scrim, the trigger toggle — resume it as before.
 *
 * The Quick Settings tile calls the service directly after dismissing the shade, so no temporary
 * activity can expose the launcher while the delayed screenshot is being requested.
 *
 * Every capture runs under a [CaptureToken], which is also the single-flight gate: the screenshot
 * answers on an executor while the trigger, the window and the calls that end it all live on the
 * main thread, so a step that resolves after the lookup was dismissed (or replaced) is dropped and
 * cannot clear a newer trigger's state.
 */
class GatenAccessibilityService : AccessibilityService() {

    private val executor: ExecutorService = Executors.newSingleThreadExecutor()

    /**
     * Reads the accessibility tree while the screenshot is being taken. Its own thread: the pass
     * makes cross-process calls and must never queue the screenshot's copy behind it.
     */
    private val accessibilityExecutor: ExecutorService = Executors.newSingleThreadExecutor()

    /** The accessibility pass of the capture in flight, with the token it belongs to. */
    private var accessibilityPass: Pair<Long, CompletableDeferred<A11yCollection?>>? = null
    private val mainHandler = Handler(Looper.getMainLooper())
    // The platform can deliver a result after service teardown. Main-thread delivery still drains
    // and closes that result after the image-copy executor has been shut down.
    private val screenshotCallbacks = Executor { callback -> mainHandler.post(callback) }
    private lateinit var overlay: OverlayWindowController
    private lateinit var mediaPauser: MediaPauser
    private var captionController: CaptionWindowController? = null
    private var floatingButton: FloatingTriggerButton? = null
    private var bottomScreenshotWidget: BottomScreenshotWidget? = null
    /** True once the system has connected the service; only then may a window be added. */
    private var serviceConnected = false
    /** True while the screen receiver is registered, so it is unregistered exactly once. */
    private var receiverRegistered = false
    /** The service's receiver for external trigger broadcasts; see [LookupTriggerReceiver]. */
    private val lookupTriggerReceiver = LookupTriggerReceiver()
    /** True while that receiver is registered, so it is unregistered exactly once. */
    private var triggerReceiverRegistered = false
    private var displayListenerRegistered = false
    /** The capture in flight and its single-flight flag, moved on by a dismissal or a new trigger. */
    private val captureToken = CaptureToken()
    /** The display the capture was accepted on, to notice a rotation while it is still pending. */
    private var pendingGeometry: DisplayGeometry? = null
    /** The display the overlay was shown on, to notice a rotation under the frozen frame. */
    private var overlayGeometry: DisplayGeometry? = null
    /** The foreground app before a capture; SystemUI and our overlay do not replace it. */
    private var foregroundPackage: String? = null

    /**
     * The package of the input method in use, or null when the platform names none. Read once: a
     * keyboard can only be switched from a system picker, which takes the screen and ends any lookup
     * that is up through the ordinary dismissal paths, so the value cannot go stale while one is.
     */
    private val inputMethodPackage: String? by lazy {
        Settings.Secure.getString(contentResolver, Settings.Secure.DEFAULT_INPUT_METHOD)
            ?.substringBefore('/')
            ?.takeIf { it.isNotBlank() }
    }
    private var capturePackage: String? = null

    /**
     * True while the capture in flight — and then the overlay drawn from it — was started from the
     * floating button. That lookup keeps the button up above the frozen frame as its close control,
     * in the same place the reader just tapped; a lookup started any other way shows its own close
     * chip instead.
     */
    private var lookupFromBubble = false

    private val powerManager by lazy { getSystemService(PowerManager::class.java) }
    private val keyguardManager by lazy { getSystemService(KeyguardManager::class.java) }
    private val displayManager by lazy { getSystemService(DisplayManager::class.java) }
    private val windowManager by lazy { getSystemService(WindowManager::class.java) }

    private val displayListener = object : DisplayManager.DisplayListener {
        override fun onDisplayAdded(displayId: Int) {
            if (displayId != Display.DEFAULT_DISPLAY) syncBottomScreenshotWidget()
        }

        override fun onDisplayRemoved(displayId: Int) {
            if (displayId == Display.DEFAULT_DISPLAY) {
                cancelLookup()
                syncFloatingButton()
            } else if (bottomScreenshotWidget?.displayId == displayId) {
                bottomScreenshotWidget?.hide()
                bottomScreenshotWidget = null
            }
        }

        override fun onDisplayChanged(displayId: Int) {
            if (displayId == Display.DEFAULT_DISPLAY) {
                checkDisplayGeometry(resources.configuration)
            } else {
                syncBottomScreenshotWidget()
            }
        }
    }

    private val screenReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            when (intent?.action) {
                Intent.ACTION_SCREEN_OFF -> {
                    Log.d(TAG, "Screen off - ending any lookup")
                    // The token is aborted and the overlay closed before anything else, and nothing
                    // new may start while the screen is off: the button goes down with it.
                    cancelLookup()
                    floatingButton?.hide()
                    bottomScreenshotWidget?.hide()
                }

                // The screen coming back is not necessarily an unlock, so this is only a chance to
                // put the button back where the state allows it; USER_PRESENT is the reliable one.
                Intent.ACTION_SCREEN_ON -> {
                    syncFloatingButton()
                    syncBottomScreenshotWidget()
                }

                // User present means the keyguard was dismissed: that is an unlock, never a lock, so
                // it only restores the button — never the lookup that a lock took down.
                Intent.ACTION_USER_PRESENT -> {
                    syncFloatingButton()
                    syncBottomScreenshotWidget()
                }
            }
        }
    }

    /** Creates the window and media owners; windows remain unavailable until the service connects. */
    override fun onCreate() {
        super.onCreate()
        mediaPauser = MediaPauser(this)
        overlay = OverlayWindowController(
            this,
            mediaPauser,
            // onHidden: the capture is over and the overlay is down; the in-flight token ends here,
            // so the next trigger is accepted, and the button comes back where the state allows.
            onHidden = { token ->
                captureToken.complete(token)
                lookupFromBubble = false
                BitmapRepository.clear()
                overlayGeometry = null
                syncFloatingButton()
                captionController?.restoreAfterCapture()
            },
            // onAutoDismiss: the overlay closed itself, so the capture behind it must go stale even
            // if its screenshot is still on its way.
            onAutoDismiss = { captureToken.abort() }
        )
        // No window may be added here: an AccessibilityService has no valid window token until the
        // system connects it, so the floating button is shown from onServiceConnected instead.
        instance = this
    }

    /**
     * The first point at which this service may add a window: its window token only exists once the
     * system has connected it. Showing the button from onCreate threw BadTokenException and killed
     * the process before the service could ever bind, so this call must stay here.
     *
     * The screen broadcasts are registered here rather than in the manifest: they are sent to
     * registered receivers, and the service is already running whenever a lookup is.
     */
    override fun onServiceConnected() {
        super.onServiceConnected()
        serviceConnected = true
        registerScreenReceiver()
        registerTriggerReceiver()
        if (!displayListenerRegistered) {
            displayManager.registerDisplayListener(displayListener, mainHandler)
            displayListenerRegistered = true
        }
        syncFloatingButton()
        syncBottomScreenshotWidget()
        // Preload tinygrad Adreno OpenCL runtime & weights once so lookups never stall or spike CPU.
        TinygradOcrEngine.preloadAsync(this)
        if (captionController == null) {
            captionController = CaptionWindowController(
                service = this,
                windowManager = windowManager,
                onOpenSettings = { openCaptionSettings() },
                screenCapturer = CaptionScreenCapturer { onResult ->
                    captureScreenForCaptionLookup(onResult)
                }
            ).also { it.start() }
        }
        returnToGatenAfterEnable()
    }

    private fun openCaptionSettings() {
        try {
            startActivity(
                Intent(this, MainActivity::class.java).apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    putExtra(MainActivity.EXTRA_SETTINGS_PAGE, SETTINGS_PAGE_CAPTION_STYLE)
                }
            )
        } catch (e: Exception) {
            Log.w(TAG, "Could not open caption settings", e)
        }
    }

    private fun toggleCaptionsFromTrigger() {
        try {
            if (LiveCaptionService.isRunning()) {
                LiveCaptionService.stop(this)
            } else {
                CaptionProjectionActivity.launchStart(this)
            }
        } catch (e: Exception) {
            Log.w(TAG, "Could not toggle live captions", e)
        }
    }

    /**
     * Brings Gaten back after the reader enabled the service from onboarding. The bridge arms a
     * short-lived one-shot flag immediately before it opens Accessibility settings; consuming it
     * here means the first connection after that hand-off returns straight to the app instead of
     * leaving the reader to press Back through Settings. An unrelated enable later is not armed, and
     * an old request expires, so it cannot pull the reader out of what they are doing.
     *
     * Accessibility services may start activities from the background, but the start is still
     * guarded: a device that refuses it must not take down the service that is now connected.
     */
    private fun returnToGatenAfterEnable() {
        if (!AccessibilityReturn.consume(this)) return
        try {
            startActivity(
                Intent(this, MainActivity::class.java).apply {
                    addFlags(
                        Intent.FLAG_ACTIVITY_NEW_TASK or
                            Intent.FLAG_ACTIVITY_REORDER_TO_FRONT or
                            Intent.FLAG_ACTIVITY_SINGLE_TOP
                    )
                }
            )
        } catch (e: Exception) {
            Log.w(TAG, "Could not return to Gaten after the accessibility service connected", e)
        }
    }

    /**
     * A service that loses its binding must leave no window behind, and must never resume the media
     * for a lookup the user is no longer in: the dismissal is automatic, so the playback stays for
     * whatever took the screen.
     */
    override fun onUnbind(intent: Intent?): Boolean {
        // Down before anything is hidden: the overlay's own onHidden is then the teardown path, and
        // a service that is on its way out can never re-show the button.
        serviceConnected = false
        unregisterScreenReceiver()
        unregisterTriggerReceiver()
        unregisterDisplayListener()
        cancelLookup()
        floatingButton?.hide()
        bottomScreenshotWidget?.hide()
        bottomScreenshotWidget = null
        captionController?.destroy()
        captionController = null
        // A service on its way out does not need the OCR models, the largest thing the process
        // holds; they are built again from disk on the next use. The release runs off the main
        // thread, so nothing here waits for it.
        OcrModels.releaseNow()
        return super.onUnbind(intent)
    }

    /** Invalidates callbacks, removes windows and releases observers and worker threads. */
    override fun onDestroy() {
        super.onDestroy()
        // No window may be added after this point, so the flag goes first.
        serviceConnected = false
        unregisterScreenReceiver()
        unregisterTriggerReceiver()
        unregisterDisplayListener()
        cancelLookup()
        // The screenshot executor is stopped before the overlay goes: a queued or late callback must
        // not be able to reach the repository or the window of a service that is gone.
        executor.shutdown()
        accessibilityExecutor.shutdownNow()
        accessibilityPass?.second?.cancel()
        accessibilityPass = null
        floatingButton?.hide()
        bottomScreenshotWidget?.hide()
        bottomScreenshotWidget = null
        captionController?.destroy()
        captionController = null
        mediaPauser.release()
        OcrModels.releaseNow()
        instance = null
    }

    /**
     * The user took the app off recents. The service is bound by the system, so this callback only
     * arrives for reasons the platform decides and is not a guarantee — what is certain is that a
     * lookup must not stay frozen over the launcher afterwards, and that a pending capture must not
     * reopen it. Registering a foreground service or polling tasks to make this reliable is not
     * something Gaten will do.
     */
    override fun onTaskRemoved(rootIntent: Intent?) {
        Log.d(TAG, "App task removed - ending any lookup")
        dismissForAppExit()
        super.onTaskRemoved(rootIntent)
    }

    /**
     * The user left the app for good (its task was finished and it is not just rotating): the same
     * dismissal as [onTaskRemoved], from the one lifecycle callback that does arrive. Later triggers
     * are unaffected — the service stays connected and the button comes back with it.
     */
    fun dismissForAppExit() {
        cancelLookup()
        syncFloatingButton()
    }

    /**
     * A frozen capture only matches the screen it was taken from. A rotation, a fold or a real
     * display swap while a capture is pending or on screen means the frame no longer matches, so the
     * capture is dropped (or the overlay closed) instead of the window rescaling it. Ordinary layout
     * changes — the keyboard, a split screen, a font change — do not change any of the compared
     * values and are ignored.
     */
    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        checkDisplayGeometry(newConfig)
        // The bubble's position is a display coordinate, so a rotation can leave it outside the new
        // display: the window manager clips the frame it draws, but the position the next drag
        // moves on from is not clipped, and an off-display one only moves once the finger has
        // travelled back past the clipped distance. Posted, so the resources — and with them the
        // display metrics this clamps against — have already taken the new configuration.
        mainHandler.post {
            floatingButton?.reclampToDisplay()
            captionController?.onConfigurationChanged()
        }
    }

    /** Drops both pending and displayed captures when screen geometry or rotation changes. */
    private fun checkDisplayGeometry(newConfig: Configuration) {
        val next = geometryOf(newConfig)
        val pending = pendingGeometry
        val shown = overlayGeometry
        if ((pending != null && displayChanged(pending, next)) ||
            (shown != null && displayChanged(shown, next))
        ) {
            Log.d(TAG, "Display changed - ending the lookup")
            cancelLookup()
            syncFloatingButton()
        }
    }

    /**
     * The accessibility events that can take the screen: a call, a firing alarm or the power menu
     * per [classifyWindowEvent], and an incoming-call or firing-alarm notification per
     * [classifyNotificationEvent]. A notification arrives as an ordinary accessibility event, so no
     * notification-listener access is needed for this; the window-state event is the backstop for
     * the call and alarm windows themselves. Both are dispatched immediately — not only while an
     * overlay is up — so a capture that is still pending is cancelled too.
     */
    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        val event = event ?: return
        if (!serviceConnected) return
        if (!admissionAllowed()) {
            cancelLookup()
            floatingButton?.hide()
            return
        }
        when (event.eventType) {
            AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED -> {
                val interruption = classifyWindowEvent(
                    WindowEvent(
                        packageName = event.packageName?.toString(),
                        ownPackage = packageName,
                        windowClass = event.className?.toString()
                    )
                )
                dismissForInterruption(interruption, event.packageName)
                val source = event.packageName?.toString()
                // Full-screen app changes can precede the screenshot. Ignore our overlay's events
                // and the shade collapsing after a tile trigger, while tracking the app beneath it.
                if (source != null && event.isFullScreen &&
                    source != "com.android.systemui" && source != "com.oplus.systemui" &&
                    source != "com.oneplus.systemui" &&
                    (source != packageName || event.className?.toString() == MainActivity::class.java.name)
                ) {
                    // Only a capture still on its way to the screen can be invalidated by a
                    // foreground change. Once the frozen frame is up, the app beneath it is behind an
                    // opaque window: a window event from that app is the screen Gaten already froze,
                    // not a new one, so ending the lookup there would drop a lookup the reader is
                    // using - and with it the pause the overlay has already asked for.
                    if (!overlay.isShowing && captureToken.busy &&
                        capturePackage != null && capturePackage != source
                    ) {
                        Log.d(TAG, "Foreground app changed while capturing - ending the lookup")
                        cancelLookup()
                        syncFloatingButton()
                    }
                    foregroundPackage = source
                }

                // The reader left while the frozen frame was up. The overlay holds the window focus
                // itself - it is an accessibility overlay above every app window, and it has to be
                // focusable for the keyboard to reach the query field - so when the launcher or
                // another app comes forward the overlay is never told about it through a focus loss,
                // and without this the frozen screen would sit on top of whatever the reader
                // switched to.
                //
                // What counts is a full-screen window from a package that is neither ours nor the app
                // the capture froze: the app beneath emits its own window events as it settles behind
                // the overlay (a paused player raising its controls, say), and those must not end a
                // lookup the reader is still using. The keyboard's window is not full screen, so
                // typing never lands here either.
                //
                // The frozen app is unknown in one case - the service was enabled while that app was
                // already in the foreground, so no event ever named it - and there any full-screen
                // window from another package counts. The alternative is worse: a frozen screen left
                // covering whatever the reader switched to.
                //
                // The keyboard is excluded by name: it is a window of its own that reports itself as
                // full screen, and it arrives exactly when the reader starts typing in the query
                // field, so without this the lookup would close the moment they tried to search.
                val frozen = capturePackage
                if (overlay.isShowing && source != null && event.isFullScreen &&
                    source != packageName && source != inputMethodPackage &&
                    (frozen == null || frozen != source)
                ) {
                    Log.d(TAG, "Another app took the foreground while the lookup was up" +
                        " - ending it ($source)")
                    cancelLookup()
                    syncFloatingButton()
                }
            }

            AccessibilityEvent.TYPE_NOTIFICATION_STATE_CHANGED -> {
                // The event carries the posted Notification itself; only its metadata is ever read.
                val notification = event.parcelableData as? Notification ?: return
                val interruption = classifyNotificationEvent(
                    NotificationEvent(
                        packageName = event.packageName?.toString(),
                        ownPackage = packageName,
                        category = notification.category,
                        styleTemplate = notification.extras?.getString(Notification.EXTRA_TEMPLATE),
                        callType = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                            notification.extras?.getInt(
                                Notification.EXTRA_CALL_TYPE,
                                Notification.CallStyle.CALL_TYPE_UNKNOWN
                            )
                        } else {
                            null
                        },
                        hasFullScreenIntent = notification.fullScreenIntent != null
                    )
                )
                dismissForInterruption(interruption, event.packageName)
            }
        }
    }

    /** Ends a lookup for an interruption that is underway; a no-op for [LookupDismissal.None]. */
    private fun dismissForInterruption(interruption: LookupDismissal, source: CharSequence?) {
        if (interruption == LookupDismissal.None) return
        Log.d(TAG, "$interruption in the foreground - ending the lookup ($source)")
        // The token is aborted first: a capture that is still pending is cancelled even though no
        // overlay is up to close.
        cancelLookup()
        syncFloatingButton()
    }

    /** Invalidates capture callbacks and closes without resuming playback or retaining the frame. */
    private fun cancelLookup() {
        val screenLookupActive = captureToken.busy || overlay.isShowing
        captureToken.abort()
        cancelAccessibilityPass()
        lookupFromBubble = false
        pendingGeometry = null
        overlayGeometry = null
        capturePackage = null
        if (overlay.isShowing) {
            overlay.hideWithoutResume()
        } else {
            // A manual close may already have queued a resume. An interruption cancels that too,
            // even when its window has just disappeared.
            mediaPauser.discard()
        }
        // A caption lookup owns its frame and overlay visibility independently.
        if (screenLookupActive) {
            BitmapRepository.clear()
            captionController?.restoreAfterCapture()
        }
    }

    override fun onInterrupt() {}

    /**
     * Requests model cleanup on memory pressure; active recognition finishes before cleanup.
     * UI_HIDDEN alone is ignored because a service overlay may still be in use. Trim callbacks
     * vary by Android version, so the independent idle timer remains necessary.
     */
    @Suppress("DEPRECATION")
    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        val low = level == ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW ||
            level == ComponentCallbacks2.TRIM_MEMORY_RUNNING_CRITICAL ||
            level >= ComponentCallbacks2.TRIM_MEMORY_BACKGROUND
        if (!low) return
        Log.d(TAG, "Trim memory level $level: releasing the OCR models")
        OcrModels.releaseNow()
    }

    /**
     * Shows the floating trigger when the user has it enabled and it is not already up, hides it
     * otherwise. A no-op when the preference is unchanged and the button already matches it.
     *
     * Nothing is shown while the service is not connected or the screen is off or locked, and the
     * hide goes the other way: those states are exactly when the button must not sit on screen.
     */
    fun syncFloatingButton() {
        // Before onServiceConnected there is no window token: adding the button now would throw
        // BadTokenException, so the attempt is deferred to that callback.
        // Over a lookup the bubble started, it stays up as that lookup's close control; any other
        // overlay, and a capture still on its way to the screen, keep it down.
        val closeMode = overlay.isShowing && lookupFromBubble
        if (!serviceConnected || !admissionAllowed() ||
            (overlay.isShowing && !closeMode) || (captureToken.busy && !overlay.isShowing)
        ) {
            floatingButton?.hide()
            return
        }
        if (TriggerPreferences.floatingButtonEnabled(this)) {
            floatingButton?.setCloseMode(closeMode)
            if (floatingButton?.isShowing == true) return
            val button = floatingButton
                ?: FloatingTriggerButton(
                    context = this,
                    onTrigger = { triggerCapture(fromBubble = true) },
                    onDismissed = { GatenBridgeEmitter.emitFloatingButtonChanged() },
                    onToggleCaptions = { toggleCaptionsFromTrigger() }
                ).also { floatingButton = it }
            button.setCloseMode(closeMode)
            try {
                button.show()
            } catch (e: Exception) {
                // Adding a window can fail (no valid token yet); a button that cannot be shown is
                // no reason to take the whole service - and every trigger with it - down.
                Log.w(TAG, "Could not show the floating button", e)
            }
        } else {
            floatingButton?.hide()
        }
    }

    /**
     * Keeps the floating screenshot-to-paste widget attached on the secondary (bottom) display
     * whenever one is available and the device is unlocked.
     */
    private fun syncBottomScreenshotWidget() {
        if (!serviceConnected || !admissionAllowed()) {
            bottomScreenshotWidget?.hide()
            return
        }
        val secondary = displayManager.displays.firstOrNull { it.displayId != Display.DEFAULT_DISPLAY }
        if (secondary == null) {
            bottomScreenshotWidget?.hide()
            bottomScreenshotWidget = null
            return
        }
        val existing = bottomScreenshotWidget
        if (existing != null && existing.displayId == secondary.displayId) {
            if (!existing.isShowing) existing.show()
            return
        }
        existing?.hide()
        bottomScreenshotWidget = BottomScreenshotWidget(
            serviceContext = this,
            display = secondary,
            onSnap = { displayId, onDone -> captureTopScreenToPaste(displayId, onDone) }
        ).also { it.show() }
    }

    /**
     * Captures the top display (`Display.DEFAULT_DISPLAY`), writes it to a FileProvider PNG URI,
     * puts that URI on the system clipboard, grants URI read permission to the active bottom-screen
     * app (and Gemini / IME), and pastes it directly into whatever textbox is focused on
     * [bottomDisplayId].
     */
    private fun captureTopScreenToPaste(bottomDisplayId: Int, onDone: (Boolean) -> Unit) {
        if (!serviceConnected || Build.VERSION.SDK_INT < Build.VERSION_CODES.R) {
            onDone(false)
            return
        }
        val hidTopBubble = floatingButton?.isShowing == true
        if (hidTopBubble) floatingButton?.hide()

        val doShot = Runnable {
            try {
                takeScreenshot(
                    Display.DEFAULT_DISPLAY,
                    screenshotCallbacks,
                    object : TakeScreenshotCallback {
                        override fun onSuccess(screenshot: ScreenshotResult) {
                            if (hidTopBubble) syncFloatingButton()
                            executor.execute {
                                val bitmap = copyScreenshotBitmap(screenshot)
                                if (bitmap == null) {
                                    mainHandler.post { onDone(false) }
                                    return@execute
                                }
                                val uri = try {
                                    saveSharedScreenshot(bitmap)
                                } finally {
                                    bitmap.recycle()
                                }
                                mainHandler.post {
                                    if (uri == null) {
                                        onDone(false)
                                    } else {
                                        val ok = pasteScreenshotIntoDisplay(bottomDisplayId, uri)
                                        onDone(ok)
                                    }
                                }
                            }
                        }

                        override fun onFailure(errorCode: Int) {
                            Log.w(TAG, "Bottom-widget screenshot failed: errorCode=$errorCode")
                            if (hidTopBubble) syncFloatingButton()
                            onDone(false)
                        }
                    }
                )
            } catch (e: Exception) {
                Log.w(TAG, "Bottom-widget screenshot threw", e)
                if (hidTopBubble) syncFloatingButton()
                onDone(false)
            }
        }
        if (hidTopBubble) {
            mainHandler.postDelayed(doShot, 40L)
        } else {
            doShot.run()
        }
    }

    private fun saveSharedScreenshot(bitmap: Bitmap): Uri? = try {
        val dir = File(cacheDir, "shared_screenshots").apply { mkdirs() }
        // Keep cache bounded to the most recent 5 screenshots.
        dir.listFiles()?.sortedByDescending { it.lastModified() }?.drop(4)?.forEach { it.delete() }
        val file = File(dir, "snap_${System.currentTimeMillis()}.png")
        FileOutputStream(file).use { out ->
            bitmap.compress(Bitmap.CompressFormat.PNG, 100, out)
        }
        FileProvider.getUriForFile(this, "$packageName.fileprovider", file)
    } catch (e: Exception) {
        Log.w(TAG, "Failed to save shared screenshot", e)
        null
    }

    private fun pasteScreenshotIntoDisplay(bottomDisplayId: Int, contentUri: Uri): Boolean {
        // 1. Copy image URI to system clipboard so it is always available in Gboard / any app.
        val clip = ClipData.newUri(contentResolver, "Top Screen", contentUri)
        getSystemService(ClipboardManager::class.java)?.setPrimaryClip(clip)

        // 2. Locate focused editable textbox and foreground package on the bottom display.
        val (targetPkg, editNode) = findEditableTargetOnDisplay(bottomDisplayId)

        // 3. Grant URI read permission to the active app, IME, and Gemini packages.
        val grantTargets = linkedSetOf<String>()
        targetPkg?.let { grantTargets.add(it) }
        inputMethodPackage?.let { grantTargets.add(it) }
        grantTargets.add("com.google.android.apps.bard")
        grantTargets.add("com.google.android.googlequicksearchbox")
        for (pkg in grantTargets) {
            try {
                grantUriPermission(pkg, contentUri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
            } catch (_: Exception) {
            }
        }

        // 4. Attempt direct Accessibility ACTION_PASTE into the focused textbox.
        var pasted = false
        if (editNode != null) {
            try {
                if (!editNode.isFocused) {
                    editNode.performAction(AccessibilityNodeInfo.ACTION_FOCUS)
                }
                pasted = editNode.performAction(AccessibilityNodeInfo.ACTION_PASTE)
                Log.d(
                    TAG,
                    "Bottom snap paste -> pkg=$targetPkg class=${editNode.className} pasted=$pasted uri=$contentUri"
                )
            } catch (e: Exception) {
                Log.w(TAG, "ACTION_PASTE failed on $targetPkg", e)
            } finally {
                @Suppress("DEPRECATION")
                editNode.recycle()
            }
        } else {
            Log.d(TAG, "Bottom snap: no editable node found on display $bottomDisplayId (pkg=$targetPkg)")
        }

        // 5. Fallback for Gemini if ACTION_PASTE failed or no editable node had focus: share
        // directly to Gemini on the same bottom display so the image attaches into the prompt box.
        if (!pasted && (targetPkg == "com.google.android.apps.bard" || targetPkg == "com.google.android.googlequicksearchbox")) {
            return shareImageToGeminiOnDisplay(bottomDisplayId, contentUri)
        }
        return true
    }

    private fun shareImageToGeminiOnDisplay(displayId: Int, contentUri: Uri): Boolean = try {
        val intent = Intent(Intent.ACTION_SEND).apply {
            type = "image/png"
            setPackage("com.google.android.apps.bard")
            putExtra(Intent.EXTRA_STREAM, contentUri)
            clipData = ClipData.newUri(contentResolver, "Top Screen", contentUri)
            addFlags(
                Intent.FLAG_GRANT_READ_URI_PERMISSION or
                    Intent.FLAG_ACTIVITY_NEW_TASK or
                    Intent.FLAG_ACTIVITY_SINGLE_TOP
            )
        }
        val opts = ActivityOptions.makeBasic().setLaunchDisplayId(displayId).toBundle()
        startActivity(intent, opts)
        Log.d(TAG, "Bottom snap: shared image directly to Gemini on display $displayId")
        true
    } catch (e: Exception) {
        Log.w(TAG, "Failed to share screenshot to Gemini on display $displayId", e)
        false
    }

    private fun findEditableTargetOnDisplay(displayId: Int): Pair<String?, AccessibilityNodeInfo?> {
        val displayWindows: List<AccessibilityWindowInfo> = try {
            windowsOnAllDisplays.get(displayId).orEmpty()
        } catch (e: Exception) {
            Log.w(TAG, "windowsOnAllDisplays unavailable", e)
            emptyList()
        }

        var foregroundPkg: String? = null
        var fallbackEditable: AccessibilityNodeInfo? = null

        for (win in displayWindows) {
            if (win.type != AccessibilityWindowInfo.TYPE_APPLICATION) continue
            val root = win.root ?: continue
            val pkg = root.packageName?.toString()
            if (pkg == null || pkg == packageName || pkg == "com.android.systemui") {
                @Suppress("DEPRECATION")
                root.recycle()
                continue
            }
            if (foregroundPkg == null) foregroundPkg = pkg

            val focused = root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
            if (focused != null && focused.isEditable) {
                @Suppress("DEPRECATION")
                fallbackEditable?.recycle()
                @Suppress("DEPRECATION")
                root.recycle()
                return pkg to focused
            }
            @Suppress("DEPRECATION")
            focused?.recycle()

            if (fallbackEditable == null) {
                fallbackEditable = findFirstEditable(root)
            }
            @Suppress("DEPRECATION")
            root.recycle()
        }
        return foregroundPkg to fallbackEditable
    }

    private fun findFirstEditable(node: AccessibilityNodeInfo): AccessibilityNodeInfo? {
        if (node.isEditable && node.isVisibleToUser) {
            return AccessibilityNodeInfo.obtain(node)
        }
        for (i in 0 until node.childCount) {
            val child = node.getChild(i) ?: continue
            val found = findFirstEditable(child)
            @Suppress("DEPRECATION")
            child.recycle()
            if (found != null) return found
        }
        return null
    }

    /**
     * The ordered trigger pipeline: screenshot the screen, show it, and only then pause the media -
     * the overlay does that once the frozen frame is on screen, so whatever the player does when it
     * pauses - raising its controls, moving its subtitles - happens underneath and is never seen.
     * Nothing on screen needs to settle first, so the capture runs at once unless something of our
     * own is still in the way: the collapsing shade after [fromShade], or the floating button.
     */
    private fun startOrderedCapture(fromShade: Boolean, token: Long) {
        Log.d(TAG, "Starting the ordered capture pipeline (fromShade=$fromShade," +
            " +${elapsedSinceTrigger()} ms since the trigger)")
        val afterCaptionsHidden = {
            if (captureToken.isCurrent(token)) performCapture(token) else finishCapture(token)
        }
        val hideCaptionsThenCapture = {
            val captions = captionController
            if (captions != null) {
                captions.hideTemporarily(afterCaptionsHidden)
            } else {
                afterCaptionsHidden()
            }
        }
        val button = floatingButton
        when {
            fromShade -> {
                button?.hide()
                mainHandler.postDelayed({
                    if (captureToken.isCurrent(token)) hideCaptionsThenCapture() else finishCapture(token)
                }, ShadeCollapseMs)
            }
            button != null -> button.hideThen {
                if (captureToken.isCurrent(token)) hideCaptionsThenCapture() else finishCapture(token)
            }
            else -> hideCaptionsThenCapture()
        }
    }

    /**
     * Freezes the current screen and opens the lookup overlay. A capture that fails brings the
     * floating button back, since no overlay will.
     *
     * `takeScreenshot` respects content protection, so surfaces marked FLAG_SECURE (DRM video)
     * come back blank; Gaten never tries to bypass that.
     */
    private fun performCapture(token: Long) {
        Log.d(TAG, "performCapture called (+${elapsedSinceTrigger()} ms since the trigger)")

        // The token is checked before anything is cleared: a capture that was already dismissed must
        // not touch the repository a newer capture may be using.
        if (!captureToken.isCurrent(token)) {
            Log.d(TAG, "Capture is stale - not starting it")
            return
        }
        // Clear the repository at the source so a stale capture can never flash.
        BitmapRepository.clear()
        if (!admissionAllowed()) {
            finishCapture(token)
            return
        }

        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) {
            finishCapture(token)
            return
        }

        startAccessibilityPass(token)
        Log.d(TAG, "takeScreenshot requested (+${elapsedSinceTrigger()} ms since the trigger)")
        try {
            takeScreenshot(
                Display.DEFAULT_DISPLAY,
                screenshotCallbacks,
                object : TakeScreenshotCallback {
                    override fun onSuccess(screenshot: ScreenshotResult) {
                        if (!captureToken.isCurrent(token) || !admissionAllowed()) {
                            screenshot.hardwareBuffer.close()
                            finishCapture(token)
                            return
                        }
                        executor.execute { deliverScreenshot(screenshot, token) }
                    }

                    override fun onFailure(errorCode: Int) {
                        Log.e(TAG, "Screenshot failed with error code: $errorCode")
                        finishCapture(token)
                    }
                }
            )
        } catch (e: Exception) {
            Log.w(TAG, "Could not request the screenshot", e)
            finishCapture(token)
        }
    }

    /**
     * Starts reading the text the apps on screen expose, in step with the screenshot: the tree is
     * read at the moment of the trigger, so what it says is what the frozen frame shows. The result
     * is picked up in [acceptScreenshot]; any failure — retrieving window content unavailable, an
     * exception, a cancelled capture — completes it with null, which the index treats as "OCR only".
     * Cancelling the deferred (the overlay closing) stops the walk at its next node.
     */
    private fun startAccessibilityPass(token: Long) {
        val pass = CompletableDeferred<A11yCollection?>()
        // A pass nobody picked up belongs to a capture that is over: stop its walk.
        accessibilityPass?.second?.cancel()
        accessibilityPass = token to pass
        try {
            val bounds = getSystemService(android.view.WindowManager::class.java).maximumWindowMetrics.bounds
            accessibilityExecutor.execute {
                pass.complete(
                    try {
                        // Read until done; stop only when this capture is over (closed, replaced).
                        AccessibilityText.collect(this, bounds.width(), bounds.height()) { pass.isCancelled }
                    } catch (e: Exception) {
                        Log.w(TAG, "Accessibility pass failed", e)
                        null
                    }
                )
            }
        } catch (e: Exception) {
            Log.w(TAG, "Could not start the accessibility pass", e)
            pass.complete(null)
        }
    }

    /** The accessibility pass that belongs to capture [token], once; null for any other capture. */
    private fun takeAccessibilityPass(token: Long): CompletableDeferred<A11yCollection?>? {
        val pass = accessibilityPass
        accessibilityPass = null
        if (pass != null && pass.first != token) pass.second.cancel()
        return pass?.takeIf { it.first == token }?.second
    }

    /** Stops an uncollected accessibility pass — either any pass, or only [token]'s. */
    private fun cancelAccessibilityPass(token: Long? = null) {
        val pass = accessibilityPass ?: return
        if (token != null && pass.first != token) return
        accessibilityPass = null
        pass.second.cancel()
    }

    /** Copy on the worker thread and release the platform buffer even if decoding fails. */
    private fun copyScreenshotBitmap(screenshot: ScreenshotResult): Bitmap? {
        val hardwareBuffer = screenshot.hardwareBuffer
        return try {
            val hardware = Bitmap.wrapHardwareBuffer(hardwareBuffer, screenshot.colorSpace)
            if (hardware == null) {
                null
            } else {
                val software = hardware.copy(Bitmap.Config.ARGB_8888, false)
                software?.setHasAlpha(false)
                software
            }
        } catch (e: Exception) {
            Log.e(TAG, "Failed to prepare the captured screenshot", e)
            null
        } catch (e: OutOfMemoryError) {
            Log.w(TAG, "Not enough memory for the captured screenshot", e)
            null
        } finally {
            hardwareBuffer.close()
        }
    }

    /** Hide Gaten overlays for a single frame, then restore them on success, failure or cancellation.
     * The returned callback cancels delivery if the sheet closes while Android captures the screen. */
    private fun captureScreenForCaptionLookup(
        onResult: (CaptionScreenshotResult<Bitmap>) -> Unit
    ): () -> Unit {
        var cancelled = false
        var delivered = false
        var overlaysHidden = false

        fun restoreOverlays() {
            if (!overlaysHidden) return
            overlaysHidden = false
            if (!captureToken.busy && !overlay.isShowing) {
                captionController?.restoreAfterCapture()
                syncFloatingButton()
            }
        }

        fun finish(result: CaptionScreenshotResult<Bitmap>) {
            if (delivered) {
                if (result is CaptionScreenshotResult.Captured) result.bitmap.recycle()
                return
            }
            delivered = true
            restoreOverlays()
            if (cancelled) {
                if (result is CaptionScreenshotResult.Captured) result.bitmap.recycle()
                return
            }
            onResult(result)
        }

        fun canCapture(): Boolean =
            !cancelled &&
                serviceConnected &&
                admissionAllowed() &&
                Build.VERSION.SDK_INT >= Build.VERSION_CODES.R &&
                !overlay.isShowing &&
                !captureToken.busy

        fun runCapture() {
            if (!canCapture()) {
                finish(CaptionScreenshotResult.Unavailable)
                return
            }
            overlaysHidden = true
            val requestScreenshot = {
                if (!canCapture() || Build.VERSION.SDK_INT < Build.VERSION_CODES.R) {
                    finish(CaptionScreenshotResult.Unavailable)
                } else {
                    try {
                        takeScreenshot(
                            Display.DEFAULT_DISPLAY,
                            screenshotCallbacks,
                            object : TakeScreenshotCallback {
                                override fun onSuccess(screenshot: ScreenshotResult) {
                                    restoreOverlays()
                                    if (!canCapture()) {
                                        screenshot.hardwareBuffer.close()
                                        finish(CaptionScreenshotResult.Unavailable)
                                        return
                                    }
                                    try {
                                        executor.execute {
                                            val copy = copyScreenshotBitmap(screenshot)
                                            mainHandler.post {
                                                if (copy == null) {
                                                    finish(CaptionScreenshotResult.Unavailable)
                                                } else if (!canCapture()) {
                                                    copy.recycle()
                                                    finish(CaptionScreenshotResult.Unavailable)
                                                } else {
                                                    finish(CaptionScreenshotResult.Captured(copy))
                                                }
                                            }
                                        }
                                    } catch (e: Exception) {
                                        Log.w(TAG, "Could not copy caption lookup screenshot", e)
                                        screenshot.hardwareBuffer.close()
                                        finish(CaptionScreenshotResult.Unavailable)
                                    }
                                }

                                override fun onFailure(errorCode: Int) {
                                    Log.e(TAG, "Caption lookup screenshot failed with error code: $errorCode")
                                    finish(CaptionScreenshotResult.Unavailable)
                                }
                            }
                        )
                    } catch (e: Exception) {
                        Log.w(TAG, "Could not request caption lookup screenshot", e)
                        finish(CaptionScreenshotResult.Unavailable)
                    }
                }
            }
            val hideCaptionsThenCapture = {
                // hideThen removes the button after the frame commits, possibly after cancellation.
                if (cancelled && serviceConnected) syncFloatingButton()
                if (!canCapture()) {
                    finish(CaptionScreenshotResult.Unavailable)
                } else {
                    val captions = captionController
                    if (captions != null) {
                        captions.prepareForCapture(requestScreenshot)
                    } else {
                        requestScreenshot()
                    }
                }
            }
            val button = floatingButton
            if (button != null) {
                button.hideThen(hideCaptionsThenCapture)
            } else {
                hideCaptionsThenCapture()
            }
        }

        if (Looper.myLooper() == Looper.getMainLooper()) {
            runCapture()
        } else {
            mainHandler.post { runCapture() }
        }

        return {
            val cancelAction = {
                if (!cancelled) {
                    cancelled = true
                    restoreOverlays()
                }
            }
            if (Looper.myLooper() == Looper.getMainLooper()) {
                cancelAction()
            } else {
                mainHandler.post(cancelAction)
            }
        }
    }

    private fun deliverScreenshot(screenshot: ScreenshotResult, token: Long) {
        Log.d(TAG, "Screenshot delivered (+${elapsedSinceTrigger()} ms since the trigger)")
        val copy = copyScreenshotBitmap(screenshot)

        if (copy == null) {
            mainHandler.post { finishCapture(token) }
            return
        }
        mainHandler.post { acceptScreenshot(copy, token) }
    }

    /**
     * The main thread decides what happens to a prepared capture: shown when it is still the current
     * one and the screen allows it, otherwise its private copy is dropped. Nothing shared — the
     * repository, the window, the in-flight state — is touched by a stale capture.
     */
    private fun acceptScreenshot(bitmap: Bitmap, token: Long) {
        if (!captureToken.isCurrent(token) || !admissionAllowed()) {
            Log.d(TAG, "Capture is stale or the screen is gone - dropping it")
            bitmap.recycle()
            finishCapture(token)
            return
        }
        if (!overlay.show(
                bitmap, token, showCloseButton = !lookupFromBubble,
                accessibility = takeAccessibilityPass(token)
            ) {
                captureToken.isCurrent(token) && admissionAllowed()
            }
        ) {
            // The window could not be added; the capture is over and the button comes back.
            BitmapRepository.clear()
            finishCapture(token)
            return
        }
        // The overlay is on screen: it keeps the capture until it is closed, which completes the
        // token (see the controller's onHidden). The repository holds it for the lookup UI to read.
        BitmapRepository.setScreenshot(bitmap)
        overlayGeometry = geometryOf(resources.configuration)
        pendingGeometry = null
        // Now that the frozen frame is taken, a bubble-started lookup gets its bubble back — above
        // the overlay, as the close control; every other lookup keeps it down.
        syncFloatingButton()
    }

    /** Screen dimensions and actual rotation, including half-turns without a configuration change. */
    private fun geometryOf(configuration: Configuration) = DisplayGeometry(
        orientation = when (configuration.orientation) {
            Configuration.ORIENTATION_PORTRAIT -> DisplayOrientation.PORTRAIT
            Configuration.ORIENTATION_LANDSCAPE -> DisplayOrientation.LANDSCAPE
            Configuration.ORIENTATION_SQUARE -> DisplayOrientation.SQUARE
            else -> DisplayOrientation.UNDEFINED
        },
        screenWidthDp = configuration.screenWidthDp,
        screenHeightDp = configuration.screenHeightDp,
        smallestScreenWidthDp = configuration.smallestScreenWidthDp,
        densityDpi = configuration.densityDpi,
        rotation = displayManager.getDisplay(Display.DEFAULT_DISPLAY)?.rotation ?: 0
    )

    /**
     * The screen has to be on and unlocked for a lookup to start, show or come back. Read straight
     * from the platform on the main thread, which is the only thread that decides these.
     */
    private fun admissionAllowed(): Boolean = serviceConnected &&
        displayManager.getDisplay(Display.DEFAULT_DISPLAY) != null && lookupAdmitted(
        isInteractive = powerManager.isInteractive,
        isKeyguardLocked = keyguardManager.isKeyguardLocked
    )

    /**
     * Ends the capture [token] belongs to when it is still the current one, so a failure or a
     * cancelled wait does not clear a newer capture's request.
     */
    private fun finishCapture(token: Long) {
        cancelAccessibilityPass(token)
        if (!captureToken.complete(token)) return
        pendingGeometry = null
        syncFloatingButton()
        captionController?.restoreAfterCapture()
    }

    private fun registerScreenReceiver() {
        if (receiverRegistered) return
        val filter = IntentFilter().apply {
            addAction(Intent.ACTION_SCREEN_OFF)
            addAction(Intent.ACTION_SCREEN_ON)
            addAction(Intent.ACTION_USER_PRESENT)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            registerReceiver(screenReceiver, filter, Context.RECEIVER_NOT_EXPORTED)
        } else {
            @Suppress("UnspecifiedRegisterReceiverFlag")
            registerReceiver(screenReceiver, filter)
        }
        receiverRegistered = true
    }

    private fun unregisterScreenReceiver() {
        if (!receiverRegistered) return
        receiverRegistered = false
        try {
            unregisterReceiver(screenReceiver)
        } catch (e: IllegalArgumentException) {
            Log.w(TAG, "Screen receiver was not registered", e)
        }
    }

    /**
     * Registers the external trigger broadcast for as long as the service is connected, so a
     * custom, action-only broadcast — which a manifest receiver cannot receive on apps targeting
     * Android 8.0+ — reaches [LookupTriggerReceiver]. Both the canonical and the legacy action are
     * handled exactly once; an explicit component send is answered by the manifest receiver.
     */
    private fun registerTriggerReceiver() {
        if (triggerReceiverRegistered) return
        val filter = IntentFilter().apply {
            addAction(LookupTriggerReceiver.ACTION_TRIGGER_LOOKUP)
            addAction(LookupTriggerReceiver.ACTION_TRIGGER_LOOKUP_LEGACY)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            // Exported: the broadcast comes from another app (the key remapper).
            registerReceiver(lookupTriggerReceiver, filter, Context.RECEIVER_EXPORTED)
        } else {
            @Suppress("UnspecifiedRegisterReceiverFlag")
            registerReceiver(lookupTriggerReceiver, filter)
        }
        triggerReceiverRegistered = true
    }

    private fun unregisterTriggerReceiver() {
        if (!triggerReceiverRegistered) return
        triggerReceiverRegistered = false
        try {
            unregisterReceiver(lookupTriggerReceiver)
        } catch (e: IllegalArgumentException) {
            Log.w(TAG, "Trigger receiver was not registered", e)
        }
    }

    private fun unregisterDisplayListener() {
        if (!displayListenerRegistered) return
        displayManager.unregisterDisplayListener(displayListener)
        displayListenerRegistered = false
    }

    companion object {
        private const val TAG = "Gaten"
        private const val SETTINGS_PAGE_CAPTION_STYLE = "caption-style"

        var instance: GatenAccessibilityService? = null
            private set

        /** Read on the main thread before publishing a caption frame to the shared repository. */
        fun isLookupActive(): Boolean = instance?.let { it.captureToken.busy || it.overlay.isShowing } == true

        /** The app is really going away; a lookup and any pending capture go with it. */
        fun dismissForAppExit() {
            instance?.mainHandler?.post { instance?.dismissForAppExit() }
        }

        /** When the running capture pipeline was triggered, in elapsedRealtime ms; 0 between triggers. */
        @Volatile
        private var triggerAtMs = 0L

        /**
         * Milliseconds since the trigger the overlay on screen came from, or 0 when no capture is in
         * flight. One clock for the whole chain — accepted, screenshot requested, screenshot
         * delivered, frozen frame committed — so a capture that lands late can be placed in it.
         */
        fun elapsedSinceTrigger(): Long =
            if (triggerAtMs == 0L) 0L else SystemClock.elapsedRealtime() - triggerAtMs

        /**
         * Entry point for the Quick Settings tile, the trigger broadcast and the floating button.
         *
         * Acts as a toggle and is single-flight: a trigger while the panel is up closes it instead
         * of starting another lookup, and a trigger while a capture is already in flight is
         * ignored. The accepted trigger runs the ordered pipeline on the main thread. [fromShade]
         * is for the Quick Settings tile, whose shade is still collapsing when this is called.
         *
         * A trigger that cannot start a lookup — the service is not connected, the screen is off, or
         * the keyguard is locked — is refused: the capture would only be frozen for a screen the
         * user is not there to see.
         */
        fun triggerCapture(fromShade: Boolean = false, fromBubble: Boolean = false) {
            val service = instance
            if (service == null) {
                Log.d(TAG, "triggerCapture called but the accessibility service is not connected")
                return
            }
            // The toggle touches views and reads the screen state; the whole decision belongs on the
            // main thread, including the service-connected gate: the queued lambda must not run
            // after an unbind or a destroy left no window token behind.
            service.mainHandler.post {
                if (!service.serviceConnected) {
                    Log.d(TAG, "Service is not connected - ignoring the trigger")
                    return@post
                }
                // The two lookup sheets share a screenshot and must never overlap.
                if (service.captionController?.lookupActive == true) return@post
                if (service.overlay.hideIfShowing()) {
                    Log.d(TAG, "Lookup panel was open - closing it")
                    return@post
                }
                if (service.captureToken.busy) {
                    Log.d(TAG, "Capture already in flight - ignoring the new trigger")
                    return@post
                }
                if (!service.admissionAllowed()) {
                    Log.d(TAG, "Screen off or locked - ignoring the trigger")
                    service.syncFloatingButton()
                    return@post
                }
                // The token this capture runs under: it is what every callback and every delayed
                // step is checked against, so a trigger that is overtaken is dropped, not shown.
                val token = service.captureToken.start()
                service.capturePackage = service.foregroundPackage
                service.lookupFromBubble = fromBubble
                // A capture is only valid for the display it was accepted on: a rotation before the
                // screenshot lands drops it rather than freezing the wrong screen.
                service.pendingGeometry = service.geometryOf(service.resources.configuration)
                // Everything from here is timed against this instant, so logcat shows where a
                // capture spent its time when the frozen frame lands late.
                triggerAtMs = SystemClock.elapsedRealtime()
                Log.d(TAG, "Trigger accepted (+${elapsedSinceTrigger()} ms since the trigger)")
                service.startOrderedCapture(fromShade, token)
            }
        }

        /**
         * Dismisses the Quick Settings shade from the connected service, then enters the normal
         * single-flight capture pipeline. Some OEMs omit the shade-dismissal action, so a rejected
         * action falls back to Back while handling the tile click. No activity or task is launched.
         */
        fun triggerCaptureFromTile() {
            val service = instance
            if (service == null) {
                Log.d(TAG, "Tile trigger called but the accessibility service is not connected")
                return
            }
            service.mainHandler.post {
                if (!service.serviceConnected) {
                    Log.d(TAG, "Tile trigger ignored: service is not connected")
                    service.showTileToast(R.string.toast_tile_service_not_ready)
                    return@post
                }
                if (!service.admissionAllowed()) {
                    Log.d(TAG, "Tile trigger ignored: screen is off or locked")
                    service.showTileToast(R.string.toast_tile_service_not_ready)
                    service.syncFloatingButton()
                    return@post
                }
                // A second click must not send Back after the first one already closed the shade.
                if (service.captureToken.busy && !service.overlay.isShowing) {
                    Log.d(TAG, "Tile capture already in flight - ignoring the new trigger")
                    return@post
                }

                val collapsed = try {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                        val dismissed = service.performGlobalAction(
                            AccessibilityService.GLOBAL_ACTION_DISMISS_NOTIFICATION_SHADE
                        )
                        dismissed || run {
                            Log.d(TAG, "Shade-dismissal action unavailable - closing Quick Settings with Back")
                            service.performGlobalAction(AccessibilityService.GLOBAL_ACTION_BACK)
                        }
                    } else {
                        @Suppress("DEPRECATION")
                        service.sendBroadcast(Intent(Intent.ACTION_CLOSE_SYSTEM_DIALOGS))
                        true
                    }
                } catch (e: Exception) {
                    Log.w(TAG, "Could not dismiss the Quick Settings shade", e)
                    false
                }
                if (!collapsed) {
                    Log.w(TAG, "Quick Settings shade dismissal was rejected")
                    service.showTileToast(R.string.toast_tile_collapse_failed)
                    return@post
                }
                triggerCapture(fromShade = true)
            }
        }

        private fun GatenAccessibilityService.showTileToast(messageResId: Int) {
            Toast.makeText(this, messageResId, Toast.LENGTH_SHORT).show()
        }
    }
}
