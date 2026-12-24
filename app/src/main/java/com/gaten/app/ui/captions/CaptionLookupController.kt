package com.gaten.app.ui.captions

import android.accessibilityservice.AccessibilityService
import android.content.Context
import android.graphics.Bitmap
import android.graphics.PixelFormat
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.WindowManager
import android.view.accessibility.AccessibilityWindowInfo
import android.widget.FrameLayout
import android.widget.Toast
import android.window.OnBackInvokedCallback
import android.window.OnBackInvokedDispatcher
import androidx.activity.OnBackPressedDispatcher
import androidx.activity.OnBackPressedDispatcherOwner
import androidx.activity.compose.BackHandler
import androidx.activity.setViewTreeOnBackPressedDispatcherOwner
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.MutableTransitionState
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.Surface
import androidx.compose.runtime.DisposableEffect
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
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
import com.gaten.app.GatenAccessibilityService
import com.gaten.app.R
import com.gaten.app.anki.AnkiImageMode
import com.gaten.app.anki.AnkiPreferences
import com.gaten.app.captions.CaptionBus
import com.gaten.app.captions.CaptionSessionState
import com.gaten.app.captions.LiveCaptionService
import com.gaten.app.data.BitmapRepository
import com.gaten.app.dict.DictEntry
import com.gaten.app.dict.JmdictRepository
import com.gaten.app.dict.ScannedWord
import com.gaten.app.dict.WordScanner
import com.gaten.app.ocr.Box
import com.gaten.app.ui.lookup.LookupSheetHost
import com.gaten.app.ui.theme.GatenTheme
import com.gaten.app.ui.theme.Motion
import com.gaten.app.ui.theme.ThemePreferences
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import java.util.UUID

private const val TAG = "Gaten"
private const val FocusBounceMs = 200L
private const val ExitWindowMs = 320L

internal class CaptionLookupController(
    private val service: AccessibilityService,
    private val windowManager: WindowManager,
    private val mediaHold: CaptionMediaHold,
    screenCapturer: CaptionScreenCapturer<Bitmap> = CaptionScreenCapturer.unavailable(),
    private val captionBoxProvider: () -> Box? = { null }
) {
    private val mainHandler = Handler(Looper.getMainLooper())
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val screenshotSession = CaptionLookupScreenshotSession(
        isImageEnabled = {
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.R && AnkiPreferences.load(service).imageMode != AnkiImageMode.NONE
        },
        isScreenLookupActive = { GatenAccessibilityService.isLookupActive() },
        capturer = screenCapturer,
        getScreenshot = { BitmapRepository.getScreenshot() },
        setScreenshot = { BitmapRepository.setScreenshot(it) },
        clearScreenshot = { BitmapRepository.clear() },
        recycleBitmap = { it.recycle() },
        onUnavailable = {
            Toast.makeText(service, R.string.toast_caption_screenshot_unavailable, Toast.LENGTH_SHORT).show()
        }
    )

    private var lookupJob: Job? = null
    private var showing: Showing? = null
    private var pausedCaptions = false
    private var textEntryActive = false
    private var closing = false

    val isShowing: Boolean
        get() = showing != null || lookupJob?.isActive == true

    /** Freeze playback and collect one optional frame while scanning the tapped sentence. */
    fun openLookup(lineText: String, charOffset: Int) {
        runOnMain {
            if (lineText.isBlank() || isShowing || GatenAccessibilityService.isLookupActive()) return@runOnMain
            val shouldPauseCaptions = CaptionBus.state.value.sessionState != CaptionSessionState.PAUSED
            pausedCaptions = shouldPauseCaptions
            // [lineText] and [charOffset] are values: the scan never reads the caption box, which the
            // pause rewrites (the interim line becomes a history line). Pause before launching, since
            // the launch can run to completion (and resume on an abort) before returning here.
            if (shouldPauseCaptions) {
                LiveCaptionService.pause(service)
            }
            mediaHold.acquire(CaptionMediaHold.Owner.LOOKUP)
            lookupJob = scope.launch {
                val wordsDeferred = async(Dispatchers.IO) {
                    scanLineWords(lineText, charOffset)
                }
                screenshotSession.prepareForLookup()
                val captionBox = captionBoxProvider()
                val (words, touched) = wordsDeferred.await()
                if (GatenAccessibilityService.isLookupActive()) {
                    screenshotSession.clearOwned()
                    resumeAfterLookup()
                    return@launch
                }
                val sentenceBoxes = listOfNotNull(captionBox)
                val wordsWithBoxes = if (sentenceBoxes.isEmpty()) {
                    words
                } else {
                    words.map { it.copy(sentenceBoxes = sentenceBoxes) }
                }
                showLookupWindow(lineText, wordsWithBoxes, touched)
            }
        }
    }

    fun dismissWithoutResume() {
        runOnMain {
            lookupJob?.cancel()
            lookupJob = null
            val current = showing
            if (current != null) {
                finishClose(resume = false, target = current)
            } else {
                screenshotSession.clearOwned()
                mediaHold.release(CaptionMediaHold.Owner.LOOKUP, resume = false)
                pausedCaptions = false
            }
        }
    }

    /**
     * Closes a lookup the reader walked away from. The media is left paused (they went to another
     * window on purpose), but captions this lookup paused resume: nothing else would, and the box
     * would sit on "paused" with no lookup left to explain it.
     */
    private fun dismissAfterFocusLoss(target: Showing) {
        lookupJob?.cancel()
        lookupJob = null
        finishClose(resume = false, resumeCaptions = true, target = target)
    }

    fun destroy() {
        runOnMain {
            lookupJob?.cancel()
            lookupJob = null
            val current = showing
            if (current != null) {
                finishClose(resume = false, target = current)
            } else {
                screenshotSession.clearOwned()
                mediaHold.release(CaptionMediaHold.Owner.LOOKUP, resume = false)
                pausedCaptions = false
            }
            mainHandler.removeCallbacksAndMessages(null)
            scope.cancel()
        }
    }

    private suspend fun scanLineWords(lineText: String, charOffset: Int): Pair<List<ScannedWord>, Int?> {
        val repo = try {
            JmdictRepository.open(service)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            null
        }
        return try {
            val cache = HashMap<String, List<DictEntry>>()
            val lookup: (String) -> List<DictEntry> = { term ->
                cache.getOrPut(term) { repo?.lookup(term).orEmpty() }
            }
            val start = charOffset.coerceIn(0, (lineText.length - 1).coerceAtLeast(0))
            val end = (start + 1).coerceAtMost(lineText.length)
            val tapped = WordScanner.scanLine(lineText, start, end, lookup)
            val all = WordScanner.scan(lineText, lookup)
            val combined = if (tapped.isNotEmpty()) {
                (tapped + all).distinctBy { it.surface to it.start }
            } else {
                all
            }
            val words = combined.map { it.copy(context = lineText) }
            val touched = if (tapped.isNotEmpty()) 0 else null
            words to touched
        } finally {
            repo?.close()
        }
    }

    private fun showLookupWindow(lineText: String, words: List<ScannedWord>, touched: Int?) {
        if (showing != null) return
        val sessionId = UUID.randomUUID().toString()
        val mode = if (words.isEmpty()) LookupSheetHost.MODE_EMPTY else LookupSheetHost.MODE_SHEET
        val emptyKind = if (words.isEmpty()) LookupSheetHost.EMPTY_NO_MATCHES else null
        val actions = object : LookupSheetHost.Actions {
            override fun onClose() {
                mainHandler.post { close() }
            }

            override fun onSelectAgain() {
                mainHandler.post { close() }
            }

            override fun onTextEntryActive(active: Boolean) {
                mainHandler.post { textEntryActive = active }
            }

            override fun onReady() {}

            override fun onOpenSettingsPage(page: String) {}
        }
        val session = LookupSheetHost.open(
            service,
            LookupSheetHost.initialState(
                sessionId = sessionId,
                mode = mode,
                source = lineText,
                words = words,
                touched = touched,
                emptyKind = emptyKind,
                cropToSentence = false
            ),
            actions
        )
        if (session == null) {
            screenshotSession.clearOwned()
            resumeAfterLookup()
            return
        }
        LookupSheetHost.publish(
            sessionId = sessionId,
            mode = mode,
            source = lineText,
            words = words,
            touched = touched,
            emptyKind = emptyKind,
            cropToSentence = false
        )

        val host = CaptionLookupHost()
        val scrimState = MutableTransitionState(false).apply { targetState = true }
        val root = CaptionLookupRoot(
            context = service,
            onBack = {
                if (host.onBackPressedDispatcher.hasEnabledCallbacks()) {
                    host.onBackPressedDispatcher.onBackPressed()
                } else {
                    close()
                }
            },
            onFocusLost = { view ->
                mainHandler.post {
                    if (showing?.view === view) {
                        mainHandler.postDelayed({ closeIfFocusStayedAway(view) }, FocusBounceMs)
                    }
                }
            }
        )
        root.setViewTreeLifecycleOwner(host)
        root.setViewTreeViewModelStoreOwner(host)
        root.setViewTreeSavedStateRegistryOwner(host)
        root.setViewTreeOnBackPressedDispatcherOwner(host)

        val compose = ComposeView(service).apply {
            setContent {
                GatenTheme(
                    ThemePreferences.themeMode(service),
                    ThemePreferences.accent(service)
                ) {
                    BackHandler { close() }
                    DisposableEffect(Unit) {
                        onDispose { textEntryActive = false }
                    }
                    Surface(
                        modifier = Modifier.fillMaxSize(),
                        color = Color.Transparent,
                        tonalElevation = 0.dp
                    ) {
                        Box(modifier = Modifier.fillMaxSize()) {
                            AnimatedVisibility(
                                visibleState = scrimState,
                                enter = fadeIn(tween(Motion.SHORT, easing = Motion.emphasized)),
                                exit = fadeOut(tween(Motion.SHORT, easing = Motion.emphasized))
                            ) {
                                Box(
                                    modifier = Modifier
                                        .fillMaxSize()
                                        .background(Color.Black.copy(alpha = 0.40f))
                                )
                            }
                            AndroidView(
                                factory = { session.view },
                                modifier = Modifier.fillMaxSize()
                            )
                        }
                    }
                }
            }
        }
        root.addView(
            compose,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            )
        )

        host.onCreate()
        try {
            windowManager.addView(root, windowParams())
        } catch (e: Exception) {
            Log.w(TAG, "Could not add caption lookup window", e)
            session.stop()
            LookupSheetHost.close()
            host.onDestroy()
            screenshotSession.clearOwned()
            resumeAfterLookup()
            return
        }
        host.onResume()
        closing = false
        showing = Showing(
            view = root,
            host = host,
            session = session,
            sessionId = sessionId,
            source = lineText,
            scrimState = scrimState
        )
    }

    private fun close() {
        val current = showing ?: return
        if (closing) return
        closing = true
        current.scrimState.targetState = false
        LookupSheetHost.publish(
            sessionId = current.sessionId,
            mode = LookupSheetHost.MODE_HIDDEN,
            source = current.source
        )
        mainHandler.postDelayed({ finishClose(resume = true, target = current) }, ExitWindowMs)
    }

    private fun finishClose(resume: Boolean, target: Showing, resumeCaptions: Boolean = resume) {
        if (showing !== target) return
        showing = null
        closing = false
        textEntryActive = false
        screenshotSession.clearOwned()
        target.session.stop()
        LookupSheetHost.close()
        try {
            windowManager.removeViewImmediate(target.view)
        } catch (e: Exception) {
            Log.w(TAG, "Could not remove caption lookup window", e)
        }
        target.host.onDestroy()
        if (resume) {
            resumeAfterLookup()
        } else {
            // On focus loss, resuming a lookup-paused session must not restart background audio.
            if (pausedCaptions && resumeCaptions) mediaHold.drop()
            else mediaHold.release(CaptionMediaHold.Owner.LOOKUP, resume = false)
            resumeCaptionsIfPausedByLookup(resumeCaptions)
        }
    }

    private fun resumeAfterLookup() {
        mediaHold.release(CaptionMediaHold.Owner.LOOKUP)
        resumeCaptionsIfPausedByLookup(true)
    }

    /** Clears the "this lookup paused the captions" mark, resuming them first when [resume]. */
    private fun resumeCaptionsIfPausedByLookup(resume: Boolean) {
        if (pausedCaptions && resume) LiveCaptionService.resume(service)
        pausedCaptions = false
    }

    private fun closeIfFocusStayedAway(view: View) {
        if (showing?.view !== view || view.hasWindowFocus()) return
        if (focusWentToInputMethod()) {
            mainHandler.postDelayed({ closeIfFocusStayedAway(view) }, FocusBounceMs)
            return
        }
        showing?.let { dismissAfterFocusLoss(it) }
    }

    private fun focusWentToInputMethod(): Boolean {
        if (!textEntryActive) return false
        val focused = runCatching { service.windows }.getOrNull()
            ?.firstOrNull { it.isFocused }
            ?: return false
        return focused.type == AccessibilityWindowInfo.TYPE_INPUT_METHOD
    }

    private fun windowParams() = WindowManager.LayoutParams(
        WindowManager.LayoutParams.MATCH_PARENT,
        WindowManager.LayoutParams.MATCH_PARENT,
        WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
        WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
            WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED or
            WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
            WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
        PixelFormat.TRANSLUCENT
    ).apply {
        gravity = Gravity.TOP or Gravity.START
        layoutInDisplayCutoutMode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
        } else {
            WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) fitInsetsTypes = 0
    }

    private inline fun runOnMain(crossinline block: () -> Unit) {
        if (Looper.myLooper() == Looper.getMainLooper()) block()
        else mainHandler.post { block() }
    }

    private class Showing(
        val view: View,
        val host: CaptionLookupHost,
        val session: LookupSheetHost.Session,
        val sessionId: String,
        val source: String,
        val scrimState: MutableTransitionState<Boolean>
    )
}

private class CaptionLookupRoot(
    context: Context,
    private val onBack: () -> Unit,
    private val onFocusLost: (View) -> Unit
) : FrameLayout(context) {

    private var hadFocus = false
    private val backCallback = OnBackInvokedCallback { onBack() }

    override fun onWindowFocusChanged(hasWindowFocus: Boolean) {
        super.onWindowFocusChanged(hasWindowFocus)
        if (hasWindowFocus) hadFocus = true else if (hadFocus) onFocusLost(this)
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            findOnBackInvokedDispatcher()?.registerOnBackInvokedCallback(
                OnBackInvokedDispatcher.PRIORITY_DEFAULT,
                backCallback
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

private class CaptionLookupHost :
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
