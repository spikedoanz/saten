/*
 * Saten
 * Copyright (C) 2026 Anurag Raut
 * Portions derived from CircleToSearch, Copyright (C) 2025 AKS-Labs
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package com.saten.app.ui.overlay

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Matrix
import android.graphics.PixelFormat
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import android.view.Choreographer
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.WindowInsets
import android.view.WindowInsetsController
import android.view.WindowManager
import android.view.accessibility.AccessibilityWindowInfo
import android.window.OnBackInvokedCallback
import android.window.OnBackInvokedDispatcher
import android.widget.FrameLayout
import android.widget.ImageView
import androidx.activity.OnBackPressedDispatcher
import androidx.activity.OnBackPressedDispatcherOwner
import androidx.activity.setViewTreeOnBackPressedDispatcherOwner
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.Surface
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.ViewModelStoreOwner
import androidx.lifecycle.setViewTreeLifecycleOwner
import androidx.lifecycle.setViewTreeViewModelStoreOwner
import androidx.savedstate.SavedStateRegistry
import androidx.savedstate.SavedStateRegistryController
import androidx.savedstate.SavedStateRegistryOwner
import androidx.savedstate.setViewTreeSavedStateRegistryOwner
import com.saten.app.SatenAccessibilityService
import com.saten.app.dict.JmdictRepository
import com.saten.app.media.MediaPauser
import com.saten.app.ocr.A11yCollection
import com.saten.app.ocr.AccessibilityLines
import com.saten.app.ocr.JapaneseOcr
import com.saten.app.ocr.JapaneseText
import com.saten.app.ocr.OcrLinePolicy
import com.saten.app.ocr.RecognitionMode
import com.saten.app.ocr.RecognitionPreference
import com.saten.app.ocr.ScreenText
import com.saten.app.ocr.ScreenTextScanner
import com.saten.app.ocr.TinygradOcrEngine
import com.saten.app.ocr.withReading
import com.saten.app.ui.lookup.LineAnnotationCache
import com.saten.app.ui.lookup.LookupOverlay
import com.saten.app.ui.lookup.ScreenAnnotations
import com.saten.app.ui.lookup.buildScreenAnnotations
import com.saten.app.ui.theme.SatenTheme
import com.saten.app.ui.theme.ThemePreferences
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

private const val TAG = "Saten"

/** How long the frozen frame is on screen before the media behind it is paused. */
private const val PauseAfterFreezeMs = 100L

/** Longest the overlay waits for its frozen first frame to reach the display. */
private const val FreezeTimeoutMs = 250L

/** How long a lost window focus has to stay away before the overlay treats it as the user leaving. */
private const val FocusBounceMs = 200L

/**
 * The lookup overlay, drawn in a window owned by the accessibility service.
 *
 * An activity used to do this, and an activity takes the foreground: the app the user was looking
 * at stopped, and Android answered a video player that stops while playing with picture-in-picture.
 * A [WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY] window never touches the activity
 * stack, so the app behind stays foreground and keeps playing fullscreen.
 *
 * The window holds a [ComposeView] and is not an activity: [OverlayHost] supplies the owners
 * the composition reads from the view tree, and [show]/[hide] drive that host's lifecycle. Every
 * [show] builds a fresh window from the capture it is handed — that, not a composition key, is what
 * resets the overlay to selection mode on a re-trigger.
 *
 * Everything here belongs on the main thread: it adds and removes views.
 */
class OverlayWindowController(
    private val context: Context,
    private val mediaPauser: MediaPauser,
    /** The overlay is down and the capture behind it is over. */
    private val onHidden: (Long) -> Unit,
    /**
     * Runs on the main thread when the overlay took itself down and the media must stay paused. The
     * service drops the capture it was drawn from here, so a dismissal that raced the screenshot's
     * delivery can never put that lookup back up. Never runs for a dismissal the user asked for.
     */
    private val onAutoDismiss: () -> Unit
) {

    private val windowManager = context.getSystemService(WindowManager::class.java)
    private val mainHandler = Handler(Looper.getMainLooper())
    private val scanScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    /** The overlay on screen, if any. */
    private var showing: Showing? = null

    /**
     * Whether the reader is typing in the overlay's own query field right now. Set from the
     * composition, read on the main thread when a focus loss has to be attributed.
     */
    private var textEntryActive = false

    /** The accepted capture's headless pipeline starts on the worker before window/Compose attach. */
    private var pendingPipeline: EarlyPipeline? = null

    /**
     * Headless capture -> det -> strip-packed GPU OCR -> JMdict/Kuromoji annotation pipeline that
     * starts immediately on the worker thread as soon as the screenshot bitmap is copied,
     * overlapping 100% with main-thread window creation and Compose mounting.
     */
    internal class EarlyPipeline(
        val token: Long,
        val earlyScan: Deferred<ScreenText?>,
        val exactScan: Deferred<ScreenText?>?,
        val screenFlow: StateFlow<ScreenText?>,
        val annotationsFlow: StateFlow<ScreenAnnotations?>,
        val batchHandled: StateFlow<Boolean>,
        private val accessibility: Deferred<A11yCollection?>?,
        private val job: Job
    ) {
        fun cancel() {
            job.cancel()
            accessibility?.cancel()
        }
    }

    /**
     * Thread-safe entry point called from the screenshot worker thread right after
     * `copyScreenshotBitmap()` finishes so detection, GPU OCR, and dictionary annotation run
     * headlessly in parallel with `windowManager.addView()` and `ComposeView` creation.
     */
    internal fun startEarlyPipeline(
        bitmap: Bitmap,
        token: Long,
        accessibility: Deferred<A11yCollection?>?
    ): EarlyPipeline {
        val earlyDeferred = CompletableDeferred<ScreenText?>()
        val exactDeferred = accessibility?.let { CompletableDeferred<ScreenText?>() }
        val screenFlow = MutableStateFlow<ScreenText?>(null)
        val annotationsFlow = MutableStateFlow<ScreenAnnotations?>(null)
        val expectBatch = RecognitionPreference.mode(context) == RecognitionMode.PP_MEDIUM &&
            TinygradOcrEngine.isBundlePresent(context)
        val batchHandled = MutableStateFlow(expectBatch)

        val job = scanScope.launch {
            try {
                val tDet0 = SystemClock.elapsedRealtime()
                Log.d(
                    TAG,
                    "Early pipeline started (+${SatenAccessibilityService.elapsedSinceTrigger()} ms since the trigger)"
                )
                // Warm shared JMdict handle concurrently with ML Kit box detection (usually 0 ms hit).
                val repoDeferred = async(Dispatchers.IO) {
                    runCatching { JmdictRepository.shared(context) }.getOrNull()
                }
                val ocr = ScreenTextScanner.scan(context, bitmap)
                val tDet1 = SystemClock.elapsedRealtime()
                earlyDeferred.complete(ocr)
                if (ocr == null) {
                    exactDeferred?.complete(null)
                    return@launch
                }
                screenFlow.value = ocr

                val lineCache = LineAnnotationCache()
                var currentScreen: ScreenText = ocr

                // Run strip-packed Adreno GPU OCR on ALL non-exact lines in 1-2 GPU passes right
                // away without waiting for Compose or the accessibility tree walk.
                val tOcr0 = SystemClock.elapsedRealtime()
                val batchReadings = JapaneseOcr.readLinesBatch(context, bitmap, ocr)
                val tOcr1 = SystemClock.elapsedRealtime()

                if (batchReadings == null) {
                    batchHandled.value = false
                } else {
                    batchHandled.value = true
                    val updatedLines = ocr.lines.mapIndexed { idx, line ->
                        if (line.isExact) {
                            line
                        } else {
                            val reading = batchReadings[idx]?.takeIf {
                                OcrLinePolicy.acceptsEngineText(line.text, it.text) &&
                                    JapaneseText.isJapaneseLine(it.text)
                            }
                            when {
                                reading != null -> line.withReading(reading)
                                JapaneseText.isJapaneseLine(line.text) -> line
                                else -> line.copy(text = "", charBoxes = emptyList())
                            }
                        }
                    }
                    currentScreen = ocr.copy(lines = updatedLines)
                    screenFlow.value = currentScreen

                    val repo = repoDeferred.await()
                    if (repo != null) {
                        val tAnn0 = SystemClock.elapsedRealtime()
                        val ann = runCatching {
                            buildScreenAnnotations(currentScreen, repo, lineCache)
                        }.onFailure { Log.w(TAG, "Early annotation failed", it) }.getOrNull()
                        val tAnn1 = SystemClock.elapsedRealtime()
                        if (ann != null) {
                            annotationsFlow.value = ann
                            val activeLines = currentScreen.lines.count { it.text.isNotEmpty() }
                            Log.i(
                                TAG,
                                "SatenProfile: det=${tDet1 - tDet0}ms ocr=${tOcr1 - tOcr0}ms " +
                                    "ann=${tAnn1 - tAnn0}ms total=${SatenAccessibilityService.elapsedSinceTrigger()}ms " +
                                    "lines=$activeLines words=${ann.words.size} furi=${ann.furigana.size}"
                            )
                        }
                    }
                }

                // Merge accessibility text if any app exposed exact strings (usually 0 for games).
                if (accessibility != null && exactDeferred != null) {
                    val merged = mergeAccessibilityText(currentScreen, bitmap, accessibility)
                    exactDeferred.complete(merged)
                    if (merged != null && merged !== currentScreen) {
                        val exactCount = merged.lines.count { it.isExact }
                        if (exactCount > 0) {
                            currentScreen = merged
                            screenFlow.value = merged
                            if (batchHandled.value) {
                                val repo = repoDeferred.await()
                                if (repo != null) {
                                    runCatching {
                                        buildScreenAnnotations(merged, repo, lineCache)
                                    }.getOrNull()?.let { annotationsFlow.value = it }
                                }
                            }
                        }
                    }
                }
            } catch (e: CancellationException) {
                earlyDeferred.cancel(e)
                exactDeferred?.cancel(e)
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "Early pipeline failed", e)
                if (!earlyDeferred.isCompleted) earlyDeferred.complete(null)
                if (exactDeferred != null && !exactDeferred.isCompleted) exactDeferred.complete(null)
            }
        }

        return EarlyPipeline(
            token = token,
            earlyScan = earlyDeferred,
            exactScan = exactDeferred,
            screenFlow = screenFlow.asStateFlow(),
            annotationsFlow = annotationsFlow.asStateFlow(),
            batchHandled = batchHandled.asStateFlow(),
            accessibility = accessibility,
            job = job
        )
    }

    /**
     * Puts [bitmap]'s capture on screen, replacing any overlay already up, and pauses the media
     * behind it once the frozen frame is really showing. False when nothing could be shown, so the
     * caller can release the capture it prepared.
     *
     * Attaches the lightweight [ComposeView] immediately alongside the frozen capture so the UI
     * receives headless [EarlyPipeline] results on the very first frame (eliminating the ~107 ms
     * double-vsync wait before Compose mount), while keeping [MediaPauser.pause] gated on frame
     * commit so video players still pause underneath the frozen frame.
     */
    internal fun show(
        bitmap: Bitmap,
        token: Long,
        /** Whether the overlay draws its own close chip: false when the floating button is the close. */
        showCloseButton: Boolean = true,
        /**
         * The accessibility pass started with the capture (see the service), or null when none ran.
         */
        accessibility: Deferred<A11yCollection?>? = null,
        /** Optional headless pipeline already started on the worker thread. */
        earlyPipeline: EarlyPipeline? = null,
        admission: () -> Boolean
    ): Boolean {
        hide()
        if (!admission()) {
            Log.d(TAG, "Screen off or locked - not showing the captured overlay")
            earlyPipeline?.cancel()
            accessibility?.cancel()
            return false
        }

        val pipeline = earlyPipeline ?: startEarlyPipeline(bitmap, token, accessibility)
        pendingPipeline = pipeline

        val host = OverlayHost()
        val root = OverlayRoot(
            context,
            onBack = {
                // The lookup UI closes itself with a fade; before it is composed there is none.
                if (host.onBackPressedDispatcher.hasEnabledCallbacks()) {
                    host.onBackPressedDispatcher.onBackPressed()
                } else {
                    hide()
                }
            },
            onFocusLost = { view ->
                mainHandler.post {
                    if (showing?.view === view) {
                        mainHandler.postDelayed({ closeIfFocusStayedAway(view) }, FocusBounceMs)
                    }
                }
            }
        ).apply {
            setBackgroundColor(android.graphics.Color.BLACK)
        }
        root.setViewTreeLifecycleOwner(host)
        root.setViewTreeViewModelStoreOwner(host)
        root.setViewTreeSavedStateRegistryOwner(host)
        root.setViewTreeOnBackPressedDispatcherOwner(host)
        bitmap.setHasAlpha(false)
        val image = ImageView(context).apply {
            scaleType = ImageView.ScaleType.MATRIX
            setImageBitmap(bitmap)
        }
        root.addView(image, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))

        // Live mapping state updated in layout pass so immediately-attached ComposeView stays
        // pixel-aligned even if insets or window origin adjust on first layout.
        val mappingState = mutableStateOf(ViewMapping.IDENTITY)
        root.addView(
            lookupView(bitmap, mappingState, pipeline, showCloseButton),
            FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT)
        )

        host.onCreate()
        try {
            windowManager.addView(root, windowParams())
        } catch (e: Exception) {
            Log.w(TAG, "Could not add the overlay window", e)
            host.onDestroy()
            pipeline.cancel()
            pendingPipeline = null
            return false
        }
        host.onResume()
        val current = Showing(root, host, token, pipeline)
        showing = current
        Log.d(TAG, "Overlay window added for a ${bitmap.width}x${bitmap.height} capture" +
            " (+${SatenAccessibilityService.elapsedSinceTrigger()} ms since the trigger)")

        var logged = false
        root.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ ->
            val origin = IntArray(2)
            root.getLocationOnScreen(origin)
            val fixed = ViewMapping.between(
                bitmapWidth = bitmap.width,
                bitmapHeight = bitmap.height,
                viewWidth = root.width,
                viewHeight = root.height,
                originX = origin[0],
                originY = origin[1]
            )
            image.imageMatrix = Matrix().apply {
                setScale(fixed.scaleX, fixed.scaleY)
                postTranslate(-fixed.offsetX, -fixed.offsetY)
            }
            if (!logged || fixed != mappingState.value) {
                logged = true
                Log.d(TAG, "Mapping: bitmap ${bitmap.width}x${bitmap.height}," +
                    " view ${root.width}x${root.height}," +
                    " origin (${origin[0]}, ${origin[1]})," +
                    " scale ${fixed.scaleX}x${fixed.scaleY}")
            }
            mappingState.value = fixed
        }

        var frozen = false
        val onFrozen = Runnable {
            if (frozen || showing !== current) return@Runnable
            if (!admission()) {
                Log.d(TAG, "Screen off or locked before the frozen frame - closing without resuming")
                dismissAutomatically()
                return@Runnable
            }
            frozen = true
            Log.d(TAG, "Frozen frame on screen" +
                " (+${SatenAccessibilityService.elapsedSinceTrigger()} ms since the trigger)")
            mediaPauser.pause(PauseAfterFreezeMs)
        }
        root.viewTreeObserver.registerFrameCommitCallback {
            mainHandler.post(onFrozen)
        }
        mainHandler.postDelayed(onFrozen, FreezeTimeoutMs)
        return true
    }

    /**
     * [ocr] with the accessibility text in it: the app's own strings for every screen area that has
     * them and that the frozen frame agrees with ([AccessibilityLines.matchingFrame]), OCR for the
     * rest. [ocr] itself when the pass delivered nothing usable or failed — the lookup then behaves
     * exactly as it did before accessibility text existed. Waits for the pass to finish.
     */
    private suspend fun mergeAccessibilityText(
        ocr: ScreenText?,
        bitmap: Bitmap,
        accessibility: Deferred<A11yCollection?>?
    ): ScreenText? {
        if (accessibility == null) return ocr
        return try {
            val collection = accessibility.await() ?: return ocr
            val lines = AccessibilityLines.linesFor(collection.nodes) { ScreenTextScanner.tightenedLine(bitmap, it) }
            val shown = AccessibilityLines.matchingFrame(lines, ocr)
            val merged = AccessibilityLines.merge(ocr, shown, bitmap.width, bitmap.height)
            val kept = merged?.lines?.count { it.isExact } ?: 0
            Log.d(TAG, "Accessibility text: $kept exact lines, ${lines.size - shown.size} not on the frozen frame," +
                " ${(ocr?.lines?.size ?: 0) - ((merged?.lines?.size ?: 0) - kept)} OCR lines dropped as covered")
            merged
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "Could not merge the accessibility text; OCR only", e)
            ocr
        }
    }

    /** The lookup UI, transparent apart from what it draws over the capture beneath it. */
    private fun lookupView(
        bitmap: Bitmap,
        mappingState: MutableState<ViewMapping>,
        pipeline: EarlyPipeline,
        showCloseButton: Boolean
    ) = ComposeView(context).apply {
        setContent {
            SatenTheme(
                ThemePreferences.themeMode(context),
                ThemePreferences.accent(context)
            ) {
                Surface(
                    modifier = Modifier.fillMaxSize(),
                    color = Color.Transparent,
                    tonalElevation = 0.dp
                ) {
                    LookupOverlay(
                        screenshot = bitmap,
                        mapping = mappingState.value,
                        earlyScan = pipeline.earlyScan,
                        exactScan = pipeline.exactScan,
                        earlyScreenFlow = pipeline.screenFlow,
                        earlyAnnotationsFlow = pipeline.annotationsFlow,
                        earlyBatchHandled = pipeline.batchHandled,
                        onTextEntryActive = ::setTextEntryActive,
                        showCloseButton = showCloseButton,
                        onDismiss = ::hide
                    )
                }
            }
        }
    }

    /**
     * Closes the overlay for a focus loss that was not handed back within [FocusBounceMs]. Checked
     * again here rather than acted on at once, so the transient focus changes that a window sees
     * while it is coming up cannot dismiss a lookup the reader just opened.
     *
     * A loss that went to this session's own keyboard is not a departure (see
     * [focusWentToInputMethod]): while the reader is typing, the check re-arms instead of closing,
     * so the search they are in the middle of survives the keyboard opening and closing. Any other
     * recipient - home, recents, another app, the shade - still closes the lookup, keyboard up or
     * not.
     */
    private fun closeIfFocusStayedAway(view: View) {
        if (showing?.view !== view || view.hasWindowFocus()) return
        if (focusWentToInputMethod()) {
            mainHandler.postDelayed({ closeIfFocusStayedAway(view) }, FocusBounceMs)
            return
        }
        Log.d(TAG, "Overlay lost window focus - the user went elsewhere, closing it")
        dismissAutomatically()
    }

    /** Called from the composition as the query field takes and loses the reader's text entry. */
    private fun setTextEntryActive(active: Boolean) {
        textEntryActive = active
    }

    /**
     * Whether the focus the overlay just lost belongs to this session's input method.
     *
     * The window's own `onWindowFocusChanged(false)` says only that the focus went *somewhere*, and
     * a view's own focus flag says nothing about where: the keyboard is a window of its own and
     * takes the window focus while the editor keeps the input connection. So the recipient is named
     * positively, from the service's own window list - the focused window's type - rather than
     * inferred from keyboard visibility or from a field being focused. That is also why an
     * IME-visible check is not enough: a query field left focused while another app came forward
     * must still end the lookup, and there the focused window is that app, not the keyboard.
     *
     * Only while the reader is actually typing in the overlay: the keyboard may be up for somebody
     * else's field, and this overlay must not be kept alive by it.
     */
    private fun focusWentToInputMethod(): Boolean {
        if (!textEntryActive) return false
        val service = SatenAccessibilityService.instance ?: return false
        val focused = runCatching { service.windows }.getOrNull()
            ?.firstOrNull { it.isFocused }
            ?: return false
        // The IME's own window only: a keyboard's candidate and decoration popups are not focusable
        // windows in their own right, so the focus the editor hands over lands here. A keyboard that
        // reports itself as something else reads as a departure and takes the 200 ms bounce — the
        // honest failure, rather than a rule loose enough to keep the overlay alive over an app the
        // reader has actually switched to.
        return focused.type == AccessibilityWindowInfo.TYPE_INPUT_METHOD
    }

    /** Takes the overlay down when it is up; true when there was one to take down. */
    fun hideIfShowing(): Boolean {
        if (showing == null) return false
        hide()
        return true
    }

    /** True while an overlay is on screen; the service uses it to drop work a dismissal made stale. */
    val isShowing: Boolean
        get() = showing != null

    /**
     * Takes the overlay down and drops the capture it was drawn from, playing back what the overlay
     * paused. The path for every dismissal the user made: back, the scrim, the trigger toggle.
     */
    fun hide() = close(resume = true, notifyService = false)

    /**
     * Takes the overlay down without playing anything back. The path for a dismissal nobody asked
     * for - the screen going off, a call, an alarm, the power menu, the app going away - so the
     * media it paused is left for whatever interrupted to deal with.
     */
    fun hideWithoutResume() = close(resume = false, notifyService = true)

    /** The overlay closing itself because the screen or a window outside it changed. */
    private fun dismissAutomatically() = close(resume = false, notifyService = true)

    /**
     * Takes the overlay down and drops the capture it was drawn from. [resume] plays back what the
     * overlay paused; [notifyService] tells the service the dismissal was not the user's, so the
     * capture token moves on and a late screenshot cannot reopen the lookup.
     *
     * show() starts by calling this with no overlay up, so every branch is a no-op then: nothing is
     * resumed, no callback fires and the capture the new show is about to use is never touched.
     */
    private fun close(resume: Boolean, notifyService: Boolean) {
        val current = showing
        // Only when an overlay is really coming down: show() starts by calling hide(), and one
        // closed before its delayed pause fired has nothing to resume or discard.
        if (current != null) {
            if (resume) mediaPauser.resume() else mediaPauser.discard()
        }
        showing = null
        pendingPipeline?.cancel()
        pendingPipeline = null
        current?.pipeline?.cancel()
        if (current != null) {
            try {
                // The lifecycle goes even if the window refuses to leave, the way the floating
                // button clears its state before it tries to remove.
                windowManager.removeViewImmediate(current.view)
            } catch (e: Exception) {
                Log.w(TAG, "Could not remove the overlay window", e)
            }
            current.host.onDestroy()
        }
        if (current == null) return
        Log.d(TAG, "Overlay window removed (resumed=$resume)")
        // A dismissal the user did not make: the service drops the capture this was drawn from, so
        // the screenshot that may still be on its way can never bring the lookup back.
        if (notifyService) onAutoDismiss()
        // The overlay - and with it this capture - is over. The token ends only if it is still the
        // current one, so a capture that replaced this overlay keeps its in-flight state.
        onHidden(current.token)
    }

    /**
     * Full-screen and opaque, so the overlay sits exactly where the capture was taken: the
     * lasso and the recognised boxes are in screenshot pixels, and those are only the same as view
     * pixels when the window covers the whole display from its origin. By default the system keeps
     * a window out of the cutout band while the status bar is hidden - over fullscreen video - and
     * shrinks it for a visible navigation bar, so both are switched off.
     *
     * OPAQUE rather than TRANSLUCENT, and the frozen frame is the whole display: the lookup UI is
     * composed into this same window, over the capture, so there is nothing left to see through it —
     * while a translucent window would let the app behind show wherever the capture is not opaque.
     * Keeps the screen bright while the lookup window is visible; removing it restores normal
     * screen timeout behavior.
     */
    private fun windowParams() = WindowManager.LayoutParams(
        WindowManager.LayoutParams.MATCH_PARENT,
        WindowManager.LayoutParams.MATCH_PARENT,
        WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
        WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
            // Windows added via addView do not inherit the manifest's hardware acceleration
            // (activities get it through PhoneWindow); without this flag the whole overlay
            // renders on the software renderer.
            WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED or
            WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON or
            WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
            WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
        PixelFormat.OPAQUE
    ).apply {
        gravity = Gravity.TOP or Gravity.START
        layoutInDisplayCutoutMode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
        } else {
            WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) fitInsetsTypes = 0
    }

    /** The overlay on screen: the view to detach, the host its lifecycle runs on, its capture token. */
    private class Showing(
        val view: View,
        val host: OverlayHost,
        val token: Long,
        val pipeline: EarlyPipeline
    )
}

/**
 * The overlay's root view, which also hears what the window is told.
 *
 * The overlay is a focusable window, so it holds window focus until the user goes somewhere else:
 * home, recents, another app, the notification shade or a share sheet all take it. [onFocusLost]
 * reports that - and only after the window has had focus, so a window that never got it (the
 * system was busy with something else as it came up) is never closed for it. It needs no
 * accessibility event, which the service is not set up to receive.
 *
 * [onBack] gets the back gesture. The manifest opts in to predictive back, which routes the gesture
 * past the key event to a registered callback, so both are listened for.
 */
private class OverlayRoot(
    context: Context,
    private val onBack: () -> Unit,
    private val onFocusLost: (View) -> Unit
) : FrameLayout(context) {

    private var hadFocus = false

    private val backCallback = OnBackInvokedCallback { onBack() }

    private fun hideSystemBars() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            windowInsetsController?.apply {
                systemBarsBehavior = WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
                hide(WindowInsets.Type.systemBars())
            }
        }
    }

    override fun onWindowFocusChanged(hasWindowFocus: Boolean) {
        super.onWindowFocusChanged(hasWindowFocus)
        if (hasWindowFocus) {
            hadFocus = true
            hideSystemBars()
        } else if (hadFocus) {
            onFocusLost(this)
        }
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        hideSystemBars()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            findOnBackInvokedDispatcher()?.registerOnBackInvokedCallback(
                OnBackInvokedDispatcher.PRIORITY_DEFAULT, backCallback
            )
        }
    }

    override fun onDetachedFromWindow() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            findOnBackInvokedDispatcher()?.unregisterOnBackInvokedCallback(backCallback)
        }
        super.onDetachedFromWindow()
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (event.keyCode == KeyEvent.KEYCODE_BACK) {
            if (event.action == KeyEvent.ACTION_UP && !event.isCanceled) onBack()
            return true
        }
        return super.dispatchKeyEvent(event)
    }
}

/**
 * The owners a [ComposeView] reads from the view tree when no activity hosts it.
 *
 * `ComposeView` throws on attach without a lifecycle, a saved-state owner and a view-model owner,
 * and `BackHandler` throws without a back dispatcher; a service has none of the four, so this
 * stands in for the activity. [onCreate] restores the (always empty) saved state before the view is
 * attached — the registry refuses a restore once the owner is started — [onResume] starts the
 * composition's recomposer, and [onDestroy] destroys the lifecycle, which cancels it.
 */
private class OverlayHost :
    LifecycleOwner,
    ViewModelStoreOwner,
    SavedStateRegistryOwner,
    OnBackPressedDispatcherOwner {

    private val registry = LifecycleRegistry(this)
    private val savedState = SavedStateRegistryController.create(this)
    private val store = ViewModelStore()

    override val lifecycle: Lifecycle get() = registry
    override val viewModelStore: ViewModelStore get() = store
    override val savedStateRegistry: SavedStateRegistry get() = savedState.savedStateRegistry
    override val onBackPressedDispatcher = OnBackPressedDispatcher()

    fun onCreate() {
        savedState.performRestore(null)
    }

    fun onResume() {
        registry.currentState = Lifecycle.State.RESUMED
    }

    fun onDestroy() {
        registry.currentState = Lifecycle.State.DESTROYED
        store.clear()
    }
}
