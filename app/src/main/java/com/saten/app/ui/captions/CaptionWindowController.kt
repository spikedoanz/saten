package com.saten.app.ui.captions

import android.accessibilityservice.AccessibilityService
import android.content.Context
import android.graphics.Bitmap
import android.graphics.PixelFormat
import android.graphics.Rect
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.Choreographer
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowInsets
import android.view.WindowManager
import android.view.accessibility.AccessibilityManager
import android.widget.FrameLayout
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.Surface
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
import com.saten.app.captions.CaptionBoxLayout
import com.saten.app.captions.CaptionBus
import com.saten.app.captions.CaptionFailure
import com.saten.app.captions.CaptionPreferences
import com.saten.app.captions.CaptionSessionState
import com.saten.app.captions.CaptionStyleConfig
import com.saten.app.captions.CaptionUiState
import com.saten.app.captions.LiveCaptionService
import com.saten.app.media.MediaPauser
import com.saten.app.ocr.Box
import com.saten.app.ui.theme.AccentColor
import com.saten.app.ui.theme.SatenTheme
import com.saten.app.ui.theme.ThemeMode
import com.saten.app.ui.theme.ThemePreferences
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch
import kotlin.math.roundToInt

private const val TAG = "Saten"
private const val HideTimeoutMs = 150L
private const val HandleGapDp = 8
private const val MinWidthDp = 180
private const val MinHeightDp = 40
private const val HiddenHandleSizePx = 1
private const val HiddenHandleOffsetPx = 0

class CaptionWindowController(
    private val service: AccessibilityService,
    private val windowManager: WindowManager,
    private val onOpenSettings: () -> Unit,
    screenCapturer: CaptionScreenCapturer<Bitmap> = CaptionScreenCapturer.unavailable()
) {
    private val mainHandler = Handler(Looper.getMainLooper())
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    // The caption overlay keeps its own pauser, separate from the screen lookup's: a caption pause
    // can last minutes, and a screen lookup opened or interrupted meanwhile must neither resume nor
    // forget the video the caption pause stopped.
    private val mediaPauser = MediaPauser(service)
    private val mediaHold = CaptionMediaHold(
        pause = { mediaPauser.pause() },
        resume = { mediaPauser.resume() },
        discard = { mediaPauser.discard() }
    )
    private val lookupController = CaptionLookupController(
        service,
        windowManager,
        mediaHold,
        screenCapturer,
        captionBoxProvider = { currentCaptionBox() }
    )
    val lookupActive: Boolean get() = lookupController.isShowing
    private val accessibilityManager = service.getSystemService(AccessibilityManager::class.java)

    private val uiStateHolder = mutableStateOf(CaptionBus.state.value)
    private val styleStateHolder = mutableStateOf(CaptionPreferences.styleFlow.value)
    private val themeModeHolder = mutableStateOf(ThemeMode.Light)
    private val accentHolder = mutableStateOf(AccentColor.Indigo)
    private val lockPillVisibleHolder = mutableStateOf(false)
    private val captureModeHolder = mutableStateOf(false)

    private var started = false
    private var destroyed = false
    private var observeJob: Job? = null
    private var temporarilyHidden = false
    private var overlayFailed = false
    private var lastSessionState = CaptionSessionState.IDLE
    private var mediaSessionState = CaptionSessionState.IDLE
    private var textBounds: Rect? = null
    private var appliedTouchRegion: Rect? = null
    private var touchRegionApplied = false
    private var hideFinishRunnable: Runnable? = null
    private var parkHandleRunnable: Runnable? = null
    private var handleParkedAtCorner = false
    private var touchExplorationEnabled = accessibilityManager?.isTouchExplorationEnabled == true

    private val lockPillController = LockPillVisibilityController(
        timer = object : LockPillTimer {
            override fun schedule(delayMs: Long, action: () -> Unit): LockPillTimer.Cancellable {
                val runnable = Runnable { action() }
                mainHandler.postDelayed(runnable, delayMs)
                return LockPillTimer.Cancellable { mainHandler.removeCallbacks(runnable) }
            }
        },
        onVisibilityChanged = { visible -> onLockPillVisibilityChanged(visible) }
    )

    private val touchExplorationListener =
        AccessibilityManager.TouchExplorationStateChangeListener { enabled ->
            runOnMain {
                if (destroyed || !started) return@runOnMain
                touchExplorationEnabled = enabled
                syncLockPillPolicy(uiStateHolder.value, styleStateHolder.value)
            }
        }

    private var boxWindow: AttachedWindow? = null
    private var handleWindow: AttachedWindow? = null

    private var activeGesture: CaptionGesture? = null
    private var gestureStartRawX = 0f
    private var gestureStartRawY = 0f
    private var gestureStartRect = Rect()
    private var liveBoxRect: Rect? = null

    fun start() {
        runOnMain {
            if (destroyed || started) return@runOnMain
            started = true
            refreshTheme()
            touchExplorationEnabled = accessibilityManager?.isTouchExplorationEnabled == true
            accessibilityManager?.addTouchExplorationStateChangeListener(touchExplorationListener)
            styleStateHolder.value = CaptionPreferences.read(service)
            uiStateHolder.value = CaptionBus.state.value
            observeJob = scope.launch {
                combine(CaptionBus.state, CaptionPreferences.styleFlow) { ui, style -> ui to style }
                    .collect { (ui, style) ->
                        uiStateHolder.value = ui
                        styleStateHolder.value = style
                        syncWindows(ui, style)
                    }
            }
        }
    }

    fun onConfigurationChanged() {
        runOnMain {
            if (destroyed || !started) return@runOnMain
            refreshTheme()
            activeGesture = null
            liveBoxRect = null
            syncWindows(uiStateHolder.value, styleStateHolder.value)
        }
    }

    fun hideTemporarily(afterHidden: () -> Unit) {
        prepareOverlayForCapture(hideBox = true, afterReady = afterHidden)
    }

    fun prepareForCapture(onReady: () -> Unit) {
        prepareOverlayForCapture(hideBox = false, afterReady = onReady)
    }

    private fun prepareOverlayForCapture(hideBox: Boolean, afterReady: () -> Unit) {
        runOnMain {
            if (destroyed) {
                afterReady()
                return@runOnMain
            }
            temporarilyHidden = true
            captureModeHolder.value = !hideBox
            cancelPendingHide()
            val box = boxWindow?.view
            val handle = handleWindow?.view
            if (box == null && handle == null) {
                afterReady()
                return@runOnMain
            }
            var finished = false
            val finish = object : Runnable {
                override fun run() {
                    if (finished || hideFinishRunnable !== this) return
                    finished = true
                    hideFinishRunnable = null
                    mainHandler.removeCallbacks(this)
                    afterReady()
                }
            }
            hideFinishRunnable = finish
            val target = box ?: handle!!
            target.viewTreeObserver.registerFrameCommitCallback {
                mainHandler.post { Choreographer.getInstance().postFrameCallback { finish.run() } }
            }
            box?.alpha = if (hideBox) 0f else 1f
            box?.invalidate()
            handle?.alpha = 0f
            handle?.invalidate()
            handleWindow?.let { attached ->
                attached.params.flags = attached.params.flags or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
                updateWindowLayout(attached.view, attached.params)
            }
            mainHandler.postDelayed(finish, HideTimeoutMs)
        }
    }

    fun restoreAfterCapture() {
        runOnMain {
            if (destroyed || (!temporarilyHidden && !captureModeHolder.value)) return@runOnMain
            temporarilyHidden = false
            captureModeHolder.value = false
            cancelPendingHide()
            boxWindow?.view?.alpha = 1f
            handleWindow?.let { attached ->
                attached.view.alpha = 1f
                attached.params.flags = attached.params.flags and
                    WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE.inv()
                updateWindowLayout(attached.view, attached.params)
            }
            syncWindows(uiStateHolder.value, styleStateHolder.value)
        }
    }

    fun currentCaptionBox(): Box? {
        val rect = currentBoxRect() ?: return null
        val bounds = displayBounds()
        return clampCaptionBoxToDisplay(
            left = rect.left,
            top = rect.top,
            right = rect.right,
            bottom = rect.bottom,
            displayWidth = bounds.width(),
            displayHeight = bounds.height()
        )
    }

    fun destroy() {
        runOnMain {
            if (destroyed) return@runOnMain
            destroyed = true
            started = false
            temporarilyHidden = false
            captureModeHolder.value = false
            accessibilityManager?.removeTouchExplorationStateChangeListener(touchExplorationListener)
            cancelPendingHide()
            cancelPendingPark()
            handleParkedAtCorner = false
            lockPillController.reset()
            observeJob?.cancel()
            observeJob = null
            activeGesture = null
            liveBoxRect = null
            lookupController.destroy()
            mediaHold.drop()
            mediaPauser.release()
            detachAll()
            mainHandler.removeCallbacksAndMessages(null)
            scope.cancel()
        }
    }

    private fun refreshTheme() {
        themeModeHolder.value = ThemePreferences.themeMode(service)
        accentHolder.value = ThemePreferences.accent(service)
    }

    // The overlay runs inside the caption state collector, which the service drives synchronously
    // from its own start command. A failure here must not take the app down: drop the windows,
    // tell the user, and stop the session that has nothing to show.
    private fun syncWindows(ui: CaptionUiState, style: CaptionStyleConfig) {
        if (destroyed) return
        val previousState = lastSessionState
        lastSessionState = ui.sessionState
        syncMediaHold(ui.sessionState)
        if (overlayFailed) {
            val restarted = ui.sessionState == CaptionSessionState.STARTING &&
                previousState != CaptionSessionState.STARTING
            if (ui.sessionState == CaptionSessionState.IDLE || restarted) overlayFailed = false else return
        }
        try {
            syncWindowsUnchecked(ui, style)
        } catch (e: Exception) {
            Log.e(TAG, "Caption overlay failed", e)
            overlayFailed = true
            activeGesture = null
            liveBoxRect = null
            cancelPendingPark()
            handleParkedAtCorner = false
            lockPillController.reset()
            runCatching { detachAll() }
            LiveCaptionService.stopWithError(service, CaptionFailure.OVERLAY_MESSAGE)
        }
    }

    private fun syncWindowsUnchecked(ui: CaptionUiState, style: CaptionStyleConfig) {
        if (ui.sessionState == CaptionSessionState.IDLE) {
            activeGesture = null
            liveBoxRect = null
            cancelPendingPark()
            handleParkedAtCorner = false
            lockPillController.reset()
            lookupController.dismissWithoutResume()
            detachAll()
            return
        }
        if (temporarilyHidden) return

        refreshTheme()
        syncLockPillPolicy(ui, style)
        val usable = usableDisplayBounds()
        val isLandscape = usable.width() > usable.height()
        val boxRect = if (activeGesture != null && liveBoxRect != null) {
            Rect(liveBoxRect)
        } else {
            computeBoxRect(usable, style, isLandscape)
        }

        val currentBox = boxWindow
        if (currentBox == null) {
            // A failed attach throws; syncWindows turns that into the overlay failure path.
            boxWindow = attachBoxWindow(boxRect)
        } else {
            // Locked or not, the box stays touchable so caption words can be tapped; locking only
            // turns off the move and resize gestures. See applyBoxTouchRegion for pass-through.
            val nextFlags = baseWindowFlags()
            val p = currentBox.params
            val changed = p.x != boxRect.left ||
                p.y != boxRect.top ||
                p.width != boxRect.width() ||
                p.height != boxRect.height() ||
                p.flags != nextFlags
            if (changed) {
                p.x = boxRect.left
                p.y = boxRect.top
                p.width = boxRect.width()
                p.height = boxRect.height()
                p.flags = nextFlags
                updateWindowLayout(currentBox.view, p)
            }
        }
        applyBoxTouchRegion()

        val handleNeeded = !style.boxLocked || style.showLockPill || ui.silenceDetected
        if (!handleNeeded) {
            detachHandle()
        } else {
            val currentHandle = handleWindow
            if (currentHandle == null) {
                handleWindow = attachHandleWindow(boxRect, usable)
            } else {
                updateHandleWindowLayout(boxRect, usable)
            }
        }
    }

    private fun attachBoxWindow(boxRect: Rect): AttachedWindow {
        val host = CaptionOverlayHost()
        val root = CaptionTouchRoot(service)
        root.setViewTreeLifecycleOwner(host)
        root.setViewTreeViewModelStoreOwner(host)
        root.setViewTreeSavedStateRegistryOwner(host)

        val compose = ComposeView(service).apply {
            setContent {
                SatenTheme(themeModeHolder.value, accentHolder.value) {
                    Surface(
                        modifier = Modifier.fillMaxSize(),
                        color = Color.Transparent,
                        tonalElevation = 0.dp
                    ) {
                        CaptionBoxContent(
                            uiState = uiStateHolder.value,
                            style = styleStateHolder.value,
                            onGestureStart = { gesture -> onGestureStart(root, gesture) },
                            onGestureMove = { onGestureMove(root) },
                            onGestureEnd = { onGestureEnd() },
                            onTapWord = { lineText, charOffset ->
                                lookupController.openLookup(lineText, charOffset)
                            },
                            onTextBounds = { bounds -> onTextBoundsChanged(bounds) },
                            captureMode = captureModeHolder.value
                        )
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

        val params = createLayoutParams(
            width = boxRect.width(),
            height = boxRect.height(),
            x = boxRect.left,
            y = boxRect.top,
            flags = baseWindowFlags()
        )
        host.onCreate()
        try {
            windowManager.addView(root, params)
        } catch (e: Exception) {
            Log.w(TAG, "Could not add caption box window", e)
            host.onDestroy()
            throw e
        }
        host.onResume()
        return AttachedWindow(root, params, host)
    }

    private fun attachHandleWindow(boxRect: Rect, usable: Rect): AttachedWindow {
        val host = CaptionOverlayHost()
        val root = CaptionHandleRoot(service) {
            lockPillController.onScreenTap()
        }
        root.setViewTreeLifecycleOwner(host)
        root.setViewTreeViewModelStoreOwner(host)
        root.setViewTreeSavedStateRegistryOwner(host)

        val compose = ComposeView(service).apply {
            setContent {
                SatenTheme(themeModeHolder.value, accentHolder.value) {
                    CaptionHandleContent(
                        uiState = uiStateHolder.value,
                        style = styleStateHolder.value,
                        lockPillVisible = lockPillVisibleHolder.value,
                        onUnlock = {
                            CaptionPreferences.update(service) { it.copy(boxLocked = false) }
                        },
                        onRevealLockPill = {
                            lockPillController.onScreenTap()
                        },
                        onPauseResume = {
                            if (uiStateHolder.value.sessionState == CaptionSessionState.PAUSED) {
                                LiveCaptionService.resume(service)
                            } else {
                                LiveCaptionService.pause(service)
                            }
                        },
                        onLock = {
                            CaptionPreferences.update(service) { it.copy(boxLocked = true) }
                        },
                        onCustomize = onOpenSettings,
                        onClose = { LiveCaptionService.stop(service) }
                    )
                }
            }
        }
        root.addView(
            compose,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT,
                FrameLayout.LayoutParams.WRAP_CONTENT
            )
        )
        val style = styleStateHolder.value
        val (width, height, x, y) = if (handleParkedAtCorner) {
            HandleBounds(HiddenHandleSizePx, HiddenHandleSizePx, HiddenHandleOffsetPx, HiddenHandleOffsetPx)
        } else {
            val (estWidth, estHeight) = estimatedHandleSize()
            val initialPos = computeHandlePosition(
                boxRect = boxRect,
                usable = usable,
                handleWidth = estWidth,
                handleHeight = estHeight
            )
            HandleBounds(
                WindowManager.LayoutParams.WRAP_CONTENT,
                WindowManager.LayoutParams.WRAP_CONTENT,
                initialPos.first,
                initialPos.second
            )
        }
        val params = createLayoutParams(
            width = width,
            height = height,
            x = x,
            y = y,
            flags = handleWindowFlags(style)
        )
        root.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ ->
            mainHandler.post {
                if (!destroyed && handleWindow?.view === root && !handleParkedAtCorner) {
                    val currentUsable = usableDisplayBounds()
                    val currentBox = currentBoxRect() ?: return@post
                    updateHandleWindowLayout(currentBox, currentUsable)
                }
            }
        }

        host.onCreate()
        try {
            windowManager.addView(root, params)
        } catch (e: Exception) {
            Log.w(TAG, "Could not add caption handle window", e)
            host.onDestroy()
            throw e
        }
        host.onResume()
        return AttachedWindow(root, params, host)
    }

    private fun estimatedHandleSize(): Pair<Int, Int> {
        val density = service.resources.displayMetrics.density
        val style = styleStateHolder.value
        val ui = uiStateHolder.value
        val baseWidthDp = if (style.boxLocked) 36 else 160
        val baseHeightDp = if (style.boxLocked) {
            if (style.showLockPill) 36 else 0
        } else {
            44
        }
        val silenceExtraHeightDp = if (ui.silenceDetected) {
            if (baseHeightDp > 0) 38 else 32
        } else {
            0
        }
        val widthDp = if (ui.silenceDetected) maxOf(baseWidthDp, 220) else baseWidthDp
        val heightDp = (baseHeightDp + silenceExtraHeightDp).coerceAtLeast(36)
        return (widthDp * density).roundToInt() to (heightDp * density).roundToInt()
    }

    private fun updateHandleWindowLayout(boxRect: Rect?, usable: Rect) {
        val handle = handleWindow ?: return
        val style = styleStateHolder.value
        val flags = handleWindowFlags(style)
        val nextWidth: Int
        val nextHeight: Int
        val nextX: Int
        val nextY: Int
        if (handleParkedAtCorner) {
            nextWidth = HiddenHandleSizePx
            nextHeight = HiddenHandleSizePx
            nextX = HiddenHandleOffsetPx
            nextY = HiddenHandleOffsetPx
        } else {
            val rect = boxRect ?: return
            val (estWidth, estHeight) = estimatedHandleSize()
            val hw = if (handle.view.width > HiddenHandleSizePx) handle.view.width else estWidth
            val hh = if (handle.view.height > HiddenHandleSizePx) handle.view.height else estHeight
            val (hx, hy) = computeHandlePosition(rect, usable, hw, hh)
            nextWidth = WindowManager.LayoutParams.WRAP_CONTENT
            nextHeight = WindowManager.LayoutParams.WRAP_CONTENT
            nextX = hx
            nextY = hy
        }
        val p = handle.params
        val changed = p.width != nextWidth ||
            p.height != nextHeight ||
            p.x != nextX ||
            p.y != nextY ||
            p.flags != flags
        if (changed) {
            p.width = nextWidth
            p.height = nextHeight
            p.x = nextX
            p.y = nextY
            p.flags = flags
            updateWindowLayout(handle.view, p)
        }
    }

    /** Pauses or resumes the background media as the caption session pauses and resumes. */
    private fun syncMediaHold(next: CaptionSessionState) {
        val previous = mediaSessionState
        mediaSessionState = next
        when (captionMediaActionFor(previous, next)) {
            CaptionMediaAction.ACQUIRE_SESSION -> mediaHold.acquire(CaptionMediaHold.Owner.SESSION)
            CaptionMediaAction.RELEASE_SESSION -> mediaHold.release(CaptionMediaHold.Owner.SESSION)
            CaptionMediaAction.DROP -> mediaHold.drop()
            CaptionMediaAction.NONE -> Unit
        }
    }

    private fun onTextBoundsChanged(bounds: Rect?) {
        if (destroyed || textBounds == bounds) return
        textBounds = bounds
        applyBoxTouchRegion()
    }

    /**
     * Where the box takes touches. Unlocked, the whole box does (drag, resize, taps). Locked, only
     * the caption text does on Android 14+, so taps on the empty rest of the box still reach the
     * video below; older releases cannot shape a window's touch area, so the whole locked box takes
     * touches there, which still leaves everything outside it alone.
     */
    private fun applyBoxTouchRegion() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.UPSIDE_DOWN_CAKE) return
        val box = boxWindow ?: return
        val region = if (styleStateHolder.value.boxLocked) textBounds ?: Rect() else null
        if (touchRegionApplied && region == appliedTouchRegion) return
        val surface = box.view.rootSurfaceControl ?: return
        try {
            surface.setTouchableRegion(region?.let { android.graphics.Region(it) })
            appliedTouchRegion = region
            touchRegionApplied = true
        } catch (e: RuntimeException) {
            Log.w(TAG, "Could not set the caption box touch region", e)
        }
    }

    private fun syncLockPillPolicy(ui: CaptionUiState, style: CaptionStyleConfig) {
        lockPillController.update(
            LockPillPolicyInput(
                activeSession = ui.sessionState != CaptionSessionState.IDLE,
                boxLocked = style.boxLocked,
                showLockPill = style.showLockPill,
                silenceDetected = ui.silenceDetected,
                touchExplorationEnabled = touchExplorationEnabled
            )
        )
        val shouldPark = shouldParkHandleWindow(ui, style, lockPillVisibleHolder.value)
        if (!shouldPark) {
            cancelPendingPark()
            if (handleParkedAtCorner) {
                handleParkedAtCorner = false
                updateHandleWindowLayout(currentBoxRect(), usableDisplayBounds())
            }
        } else if (!handleParkedAtCorner && parkHandleRunnable == null) {
            handleParkedAtCorner = true
            updateHandleWindowLayout(currentBoxRect(), usableDisplayBounds())
        }
    }

    private fun onLockPillVisibilityChanged(visible: Boolean) {
        lockPillVisibleHolder.value = visible
        cancelPendingPark()
        if (destroyed || temporarilyHidden) return
        val ui = uiStateHolder.value
        val style = styleStateHolder.value
        if (shouldParkHandleWindow(ui, style, visible)) {
            val runnable = Runnable {
                parkHandleRunnable = null
                if (!destroyed && !temporarilyHidden &&
                    shouldParkHandleWindow(
                        uiStateHolder.value,
                        styleStateHolder.value,
                        lockPillVisibleHolder.value
                    )
                ) {
                    handleParkedAtCorner = true
                    updateHandleWindowLayout(currentBoxRect(), usableDisplayBounds())
                }
            }
            parkHandleRunnable = runnable
            mainHandler.postDelayed(runnable, LockPillFadeDurationMs.toLong())
        } else {
            handleParkedAtCorner = false
            updateHandleWindowLayout(currentBoxRect(), usableDisplayBounds())
        }
    }

    private fun shouldParkHandleWindow(
        ui: CaptionUiState,
        style: CaptionStyleConfig,
        lockPillVisible: Boolean
    ): Boolean =
        ui.sessionState != CaptionSessionState.IDLE &&
            style.boxLocked &&
            style.showLockPill &&
            !ui.silenceDetected &&
            !lockPillVisible

    private fun handleWindowFlags(style: CaptionStyleConfig): Int =
        if (style.boxLocked && style.showLockPill) {
            baseWindowFlags() or WindowManager.LayoutParams.FLAG_WATCH_OUTSIDE_TOUCH
        } else {
            baseWindowFlags()
        }

    private fun computeHandlePosition(
        boxRect: Rect,
        usable: Rect,
        handleWidth: Int,
        handleHeight: Int
    ): Pair<Int, Int> {
        val density = service.resources.displayMetrics.density
        val gapPx = (HandleGapDp * density).roundToInt()
        val maxX = (usable.right - handleWidth).coerceAtLeast(usable.left)
        val hx = (boxRect.right - handleWidth).coerceIn(usable.left, maxX)
        val aboveY = boxRect.top - handleHeight - gapPx
        val belowY = boxRect.bottom + gapPx
        val hy = when {
            aboveY >= usable.top -> aboveY
            belowY + handleHeight <= usable.bottom -> belowY
            else -> aboveY.coerceIn(usable.top, (usable.bottom - handleHeight).coerceAtLeast(usable.top))
        }
        return hx to hy
    }

    private fun onGestureStart(root: CaptionTouchRoot, gesture: CaptionGesture) {
        val box = boxWindow ?: return
        if (styleStateHolder.value.boxLocked) return
        activeGesture = gesture
        gestureStartRawX = root.latestRawX
        gestureStartRawY = root.latestRawY
        gestureStartRect = Rect(
            box.params.x,
            box.params.y,
            box.params.x + box.params.width,
            box.params.y + box.params.height
        )
        liveBoxRect = Rect(gestureStartRect)
    }

    private fun onGestureMove(root: CaptionTouchRoot) {
        val gesture = activeGesture ?: return
        val box = boxWindow ?: return
        val usable = usableDisplayBounds()
        val density = service.resources.displayMetrics.density
        val minW = minBoxWidthPx(usable, density)
        val minH = minBoxHeightPx(usable, density)
        val maxH = maxBoxHeightPx(usable, density)
        val dx = (root.latestRawX - gestureStartRawX).roundToInt()
        val dy = (root.latestRawY - gestureStartRawY).roundToInt()

        val nextRect = when (gesture) {
            CaptionGesture.MOVE -> {
                val w = gestureStartRect.width()
                val h = gestureStartRect.height()
                val maxX = (usable.right - w).coerceAtLeast(usable.left)
                val maxY = (usable.bottom - h).coerceAtLeast(usable.top)
                val nx = (gestureStartRect.left + dx).coerceIn(usable.left, maxX)
                val ny = (gestureStartRect.top + dy).coerceIn(usable.top, maxY)
                Rect(nx, ny, nx + w, ny + h)
            }
            CaptionGesture.RESIZE_RIGHT -> {
                val maxW = (usable.right - gestureStartRect.left).coerceAtLeast(minW)
                val nw = (gestureStartRect.width() + dx).coerceIn(minW, maxW)
                Rect(gestureStartRect.left, gestureStartRect.top, gestureStartRect.left + nw, gestureStartRect.bottom)
            }
            CaptionGesture.RESIZE_LEFT -> {
                val right = gestureStartRect.right
                val maxLeft = (right - minW).coerceAtLeast(usable.left)
                val nl = (gestureStartRect.left + dx).coerceIn(usable.left, maxLeft)
                Rect(nl, gestureStartRect.top, right, gestureStartRect.bottom)
            }
            CaptionGesture.RESIZE_CORNER -> {
                val maxW = (usable.right - gestureStartRect.left).coerceAtLeast(minW)
                val maxAllowedH = minOf(maxH, (usable.bottom - gestureStartRect.top).coerceAtLeast(minH))
                val nw = (gestureStartRect.width() + dx).coerceIn(minW, maxW)
                val nh = (gestureStartRect.height() + dy).coerceIn(minH, maxAllowedH)
                Rect(gestureStartRect.left, gestureStartRect.top, gestureStartRect.left + nw, gestureStartRect.top + nh)
            }
        }

        liveBoxRect = nextRect
        box.params.x = nextRect.left
        box.params.y = nextRect.top
        box.params.width = nextRect.width()
        box.params.height = nextRect.height()
        updateWindowLayout(box.view, box.params)
        updateHandleWindowLayout(nextRect, usable)
    }

    private fun onGestureEnd() {
        val gesture = activeGesture ?: return
        val rect = liveBoxRect ?: currentBoxRect()
        activeGesture = null
        liveBoxRect = null
        if (rect == null) return

        val usable = usableDisplayBounds()
        val isLandscape = usable.width() > usable.height()
        val density = service.resources.displayMetrics.density
        val usableW = usable.width().coerceAtLeast(1).toFloat()
        val usableH = usable.height().coerceAtLeast(1).toFloat()
        val xRatio = ((rect.left - usable.left) / usableW).coerceIn(0f, 1f)
        val yRatio = ((rect.top - usable.top) / usableH).coerceIn(0f, 1f)
        val widthRatio = (rect.width() / usableW).coerceIn(0.35f, 1f)
        val currentStyle = styleStateHolder.value
        val existingHeightDp = if (isLandscape) currentStyle.landscapeLayout.heightDp else currentStyle.portraitLayout.heightDp
        val nextHeightDp = if (gesture == CaptionGesture.RESIZE_CORNER || existingHeightDp > 0) {
            (rect.height() / density).roundToInt().coerceIn(1, CaptionMaxHeightDp)
        } else {
            0
        }
        val nextLayout = CaptionBoxLayout(
            xRatio = xRatio,
            yRatio = yRatio,
            widthRatio = widthRatio,
            heightDp = nextHeightDp
        )
        CaptionPreferences.update(service) { current ->
            if (isLandscape) current.copy(landscapeLayout = nextLayout)
            else current.copy(portraitLayout = nextLayout)
        }
    }

    private fun computeBoxRect(
        usable: Rect,
        style: CaptionStyleConfig,
        isLandscape: Boolean
    ): Rect {
        val layout = if (isLandscape) style.landscapeLayout else style.portraitLayout
        val density = service.resources.displayMetrics.density
        val minW = minBoxWidthPx(usable, density)
        val minH = minBoxHeightPx(usable, density)
        val maxH = maxBoxHeightPx(usable, density)
        val widthPx = (usable.width() * layout.widthRatio).roundToInt().coerceIn(minW, usable.width().coerceAtLeast(minW))
        val targetHeightPx = if (layout.heightDp == 0) {
            (captionAutoHeightDp(style) * density).roundToInt()
        } else {
            (layout.heightDp * density).roundToInt()
        }
        val heightPx = targetHeightPx.coerceIn(minH, maxH)
        val maxX = (usable.right - widthPx).coerceAtLeast(usable.left)
        val maxY = (usable.bottom - heightPx).coerceAtLeast(usable.top)
        val x = (usable.left + (usable.width() * layout.xRatio).roundToInt()).coerceIn(usable.left, maxX)
        val y = (usable.top + (usable.height() * layout.yRatio).roundToInt()).coerceIn(usable.top, maxY)
        return Rect(x, y, x + widthPx, y + heightPx)
    }

    private fun minBoxWidthPx(usable: Rect, density: Float): Int {
        val ratioMin = (usable.width() * 0.35f).roundToInt()
        val dpMin = (MinWidthDp * density).roundToInt()
        return maxOf(ratioMin, dpMin).coerceAtMost(usable.width().coerceAtLeast(1))
    }

    private fun minBoxHeightPx(usable: Rect, density: Float): Int =
        (MinHeightDp * density).roundToInt().coerceAtMost(usable.height().coerceAtLeast(1))

    private fun maxBoxHeightPx(usable: Rect, density: Float): Int =
        minOf((CaptionMaxHeightDp * density).roundToInt(), usable.height().coerceAtLeast(1))

    private fun currentBoxRect(): Rect? {
        val box = boxWindow ?: return null
        return Rect(box.params.x, box.params.y, box.params.x + box.params.width, box.params.y + box.params.height)
    }

    private fun displayBounds(): Rect {
        val metrics = service.resources.displayMetrics
        val fallback = Rect(0, 0, metrics.widthPixels, metrics.heightPixels)
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return fallback
        return try {
            windowManager.maximumWindowMetrics.bounds
        } catch (_: RuntimeException) {
            fallback
        }
    }

    private fun usableDisplayBounds(): Rect {
        val metrics = service.resources.displayMetrics
        val fallback = Rect(0, 0, metrics.widthPixels, metrics.heightPixels)
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return fallback
        return try {
            val current = windowManager.currentWindowMetrics
            val insets = current.windowInsets.getInsetsIgnoringVisibility(
                WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout()
            )
            val bounds = current.bounds
            Rect(
                bounds.left + insets.left,
                bounds.top + insets.top,
                bounds.right - insets.right,
                bounds.bottom - insets.bottom
            )
        } catch (_: RuntimeException) {
            fallback
        }
    }

    private fun baseWindowFlags(): Int =
        WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
            WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
            WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
            WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS or
            WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED

    private fun createLayoutParams(
        width: Int,
        height: Int,
        x: Int,
        y: Int,
        flags: Int
    ) = WindowManager.LayoutParams(
        width,
        height,
        WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
        flags,
        PixelFormat.TRANSLUCENT
    ).apply {
        gravity = Gravity.TOP or Gravity.START
        this.x = x
        this.y = y
        layoutInDisplayCutoutMode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
        } else {
            WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) fitInsetsTypes = 0
    }

    private fun updateWindowLayout(view: View, params: WindowManager.LayoutParams) {
        try {
            windowManager.updateViewLayout(view, params)
        } catch (e: RuntimeException) {
            Log.w(TAG, "Could not update caption window layout", e)
        }
    }

    private fun detachAll() {
        detachHandle()
        detachBox()
    }

    private fun detachBox() {
        val current = boxWindow ?: return
        boxWindow = null
        textBounds = null
        appliedTouchRegion = null
        touchRegionApplied = false
        detachWindow(current)
    }

    private fun detachHandle() {
        cancelPendingPark()
        handleParkedAtCorner = false
        val current = handleWindow ?: return
        handleWindow = null
        detachWindow(current)
    }

    private fun detachWindow(window: AttachedWindow) {
        try {
            windowManager.removeViewImmediate(window.view)
        } catch (e: RuntimeException) {
            Log.w(TAG, "Could not remove caption window", e)
        }
        window.host.onDestroy()
    }

    private fun cancelPendingHide() {
        hideFinishRunnable?.let { mainHandler.removeCallbacks(it) }
        hideFinishRunnable = null
    }

    private fun cancelPendingPark() {
        parkHandleRunnable?.let { mainHandler.removeCallbacks(it) }
        parkHandleRunnable = null
    }

    private inline fun runOnMain(crossinline block: () -> Unit) {
        if (Looper.myLooper() == Looper.getMainLooper()) block()
        else mainHandler.post { block() }
    }

    private data class HandleBounds(
        val width: Int,
        val height: Int,
        val x: Int,
        val y: Int
    )

    private class AttachedWindow(
        val view: View,
        val params: WindowManager.LayoutParams,
        val host: CaptionOverlayHost
    )
}

internal fun clampCaptionBoxToDisplay(
    left: Int,
    top: Int,
    right: Int,
    bottom: Int,
    displayWidth: Int,
    displayHeight: Int
): Box? {
    if (displayWidth <= 0 || displayHeight <= 0) return null
    val clampedLeft = left.coerceIn(0, displayWidth)
    val clampedTop = top.coerceIn(0, displayHeight)
    val clampedRight = right.coerceIn(0, displayWidth)
    val clampedBottom = bottom.coerceIn(0, displayHeight)
    return if (clampedRight > clampedLeft && clampedBottom > clampedTop) {
        Box(clampedLeft, clampedTop, clampedRight, clampedBottom)
    } else {
        null
    }
}

private class CaptionHandleRoot(
    context: Context,
    private val onOutsideTouch: () -> Unit
) : FrameLayout(context) {
    override fun dispatchTouchEvent(ev: MotionEvent): Boolean {
        if (ev.actionMasked == MotionEvent.ACTION_OUTSIDE) {
            onOutsideTouch()
            return false
        }
        return super.dispatchTouchEvent(ev)
    }
}

private class CaptionTouchRoot(context: Context) : FrameLayout(context) {
    var latestRawX = 0f
        private set
    var latestRawY = 0f
        private set

    override fun dispatchTouchEvent(ev: MotionEvent): Boolean {
        when (ev.actionMasked) {
            MotionEvent.ACTION_DOWN,
            MotionEvent.ACTION_MOVE,
            MotionEvent.ACTION_UP -> {
                latestRawX = ev.rawX
                latestRawY = ev.rawY
            }
        }
        return super.dispatchTouchEvent(ev)
    }
}

private class CaptionOverlayHost :
    LifecycleOwner,
    ViewModelStoreOwner,
    SavedStateRegistryOwner {

    private val registry = LifecycleRegistry(this)
    private val savedState = SavedStateRegistryController.create(this)
    private val store = ViewModelStore()

    override val lifecycle: Lifecycle get() = registry
    override val viewModelStore: ViewModelStore get() = store
    override val savedStateRegistry: SavedStateRegistry get() = savedState.savedStateRegistry

    fun onCreate() {
        savedState.performRestore(null)
        registry.currentState = Lifecycle.State.CREATED
    }

    fun onResume() {
        registry.currentState = Lifecycle.State.RESUMED
    }

    fun onDestroy() {
        if (registry.currentState.isAtLeast(Lifecycle.State.CREATED)) {
            registry.currentState = Lifecycle.State.DESTROYED
        }
        store.clear()
    }
}
