/*
 * Saten
 * Copyright (C) 2026 Anurag Raut
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package com.saten.app.ui.lookup

import android.animation.ValueAnimator
import android.graphics.Bitmap
import android.os.SystemClock
import android.util.Log
import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.animate
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.MutableTransitionState
import androidx.compose.animation.core.tween
import androidx.compose.animation.EnterTransition
import androidx.compose.animation.ExitTransition
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.displayCutout
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsIgnoringVisibility
import androidx.compose.foundation.layout.navigationBarsIgnoringVisibility
import androidx.compose.foundation.layout.union
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.material3.MaterialTheme
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.layout.Box as LayoutBox
import androidx.compose.foundation.layout.offset
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.unit.IntOffset
import kotlin.math.roundToInt
import com.saten.app.trigger.TriggerPreferences
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material3.Icon
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.role
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.RoundRect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Outline
import androidx.compose.ui.graphics.RectangleShape
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.hideFromAccessibility
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.zIndex
import com.saten.app.R
import com.saten.app.dict.DictEntry
import com.saten.app.dict.JmdictRepository
import com.saten.app.ocr.Box
import com.saten.app.ocr.JapaneseOcr
import com.saten.app.ocr.OcrJobPriority
import com.saten.app.ocr.ScanState
import com.saten.app.ocr.ScreenHits
import com.saten.app.ocr.ScreenLineReader
import com.saten.app.ocr.ScreenText
import com.saten.app.ocr.ScreenTextScanner
import com.saten.app.ocr.prefetchOrder
import com.saten.app.ui.FeedbackHaptic
import com.saten.app.ui.FeedbackPattern
import com.saten.app.ui.FeedbackSound
import com.saten.app.ui.rememberFeedback
import com.saten.app.ui.overlay.ViewMapping
import com.saten.app.ui.theme.Motion
import com.saten.app.ui.theme.SheetShape
import com.saten.app.ui.theme.Spacing
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.math.roundToInt

private const val TAG = "Saten"

/** How far from a visible text box a tap may land and still hit it, converted to bitmap px. */
private val TapTolerance = 24.dp



/**
 * How long the RN sheet surface stays mounted after it is told to hide, so the panel's own
 * Reanimated exit can play before the touch-consuming root view is taken down.
 */
private const val EXIT_WINDOW_MS = 180L

/**
 * How long a settled rail message stays up before the next one replaces it, or the rail goes. The
 * first message takes the longer dwell: an instruction that vanishes after two seconds is not
 * enough time to read it and act on it.
 */
private const val NOTICE_MS = 3000L

/**
 * How long the message that follows one in the same sequence stays — the instruction behind a tap
 * miss, the recovery hint behind an empty scan. Shorter than the first, so a miss and its
 * instruction cannot hold the rail for six seconds while the reader is already drawing.
 */
private const val FOLLOW_UP_MS = 2000L

/**
 * The tap miss's own answer to the touch. The rail's "No text here" shakes in place with the same
 * 10 dp travel and 50/100/50 ms steps as the wrong-answer field (`AnswerShake`), so a miss is felt
 * as well as read. A tap miss is the only notice that moves; the frozen frame and the instruction
 * that follows do not.
 */
private val SHAKE_TRAVEL = 10.dp
private const val SHAKE_STEP_MS = 50

/** Lifecycle of the offline dictionary handle. */
private sealed interface RepoState {
    object Loading : RepoState
    data class Ready(val repo: JmdictRepository) : RepoState
    /**
     * The dictionary could not be opened. [message] is whatever the failure itself can say; null
     * when it can say nothing usable, in which case the sheet shows the failure without inventing a
     * cause for it — an exception class name is not a reason a reader can act on.
     */
    data class Failed(val message: String?) : RepoState
}

/** The three states of one overlay session. */
private enum class Phase { Selecting, Scanning, Result }

/**
 * A settled message for the floating rail, and the instruction that replaces it two seconds later:
 * a miss says "No text here" and then how to try again; an index that came back empty names the zero
 * it really found before naming the one path that can still recover text.
 */
private data class RailNotice(val text: Int, val glyph: RailGlyph? = null, val then: RailNotice? = null)

/**
 * Full-screen lasso selector plus the result sheet, shown over a frozen screenshot.
 *
 * On open the whole capture is detected and read once by ML Kit, in the background; the overlay is
 * usable the moment that index exists, and the selected engine then reads its lines behind it
 * ([ScreenLineReader]), replacing each one's text as it lands. Both gestures read
 * their crop with the selected engine: the whole tapped line or the circle's selection. Only that
 * reading supplies lookup text and words; the index supplies selection geometry. Words are
 * tokenised against the offline JMdict and shown in a bottom sheet. The dictionary is opened once
 * and kept warm for the whole overlay lifetime.
 */
@Composable
@OptIn(ExperimentalLayoutApi::class)
internal fun LookupOverlay(
    screenshot: Bitmap?,
    /**
     * The capture's pixels -> this window's pixels. The frozen frame is drawn through it, and so is
     * every box and gesture: it is identity while the window is the capture's own size and origin.
     */
    mapping: ViewMapping,
    earlyScan: Deferred<ScreenText?>,
    /**
     * The same index with the app's own text merged in (the accessibility pass), or null when there
     * is none. It lands when both readings are done, with no timer: until then [earlyScan] is drawn
     * and taps and lassos wait for this one.
     */
    exactScan: Deferred<ScreenText?>? = null,
    /** Live screen index from [OverlayWindowController.EarlyPipeline] (strip-packed GPU batch). */
    earlyScreenFlow: StateFlow<ScreenText?>? = null,
    /** Pre-computed annotations from [OverlayWindowController.EarlyPipeline] (zero Compose delay). */
    earlyAnnotationsFlow: StateFlow<ScreenAnnotations?>? = null,
    /** True when the headless pipeline ran batch tinygrad OCR so [ScreenLineReader] is unneeded. */
    earlyBatchHandled: StateFlow<Boolean>? = null,
    /**
     * Whether the reader is typing in the overlay's own query field. The window keeps its focus while
     * they type and the keyboard takes the window focus instead, so the controller has to know that a
     * focus loss belongs to this session's IME rather than to another app.
     */
    onTextEntryActive: (Boolean) -> Unit,
    /**
     * Whether to draw the overlay's own close chip. False when the lookup was started from the
     * floating button, which then stays above the overlay as the close control in its place.
     */
    showCloseButton: Boolean = true,
    onDismiss: () -> Unit
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val feedback = rememberFeedback()
    // The hit tests are in the capture's pixels, so the tolerance is too: one view pixel is worth
    // mapping.minScale of them, and the same physical slack has to follow the window's scale.
    val tapTolerancePx = with(LocalDensity.current) {
        (TapTolerance.toPx() / mapping.minScale).roundToInt()
    }
    val tapOutlinePaddingPx = with(LocalDensity.current) { 6.dp.toPx() }
    // The overlay's fade and the sheet's slide are coordinated through these two transition
    // states: dismissals await the real transitions (a MutableTransitionState's currentState only
    // settles once every nested enter/exit child — the sheet's animateEnterExit slide included —
    // has finished) instead of a fixed delay. The sheet's AnimatedVisibility animates nothing
    // itself; its Surface carries the slide.
    // Start visible on frame 0 (no 1-frame LaunchedEffect hop or 150 ms fade-in). Closing still
    // animates overlayState -> false and awaits settlement before calling onDismiss().
    val overlayState = remember { MutableTransitionState(true) }
    val sheetState = remember { MutableTransitionState(false) }
    var closing by remember { mutableStateOf(false) }
    var phase by remember { mutableStateOf(Phase.Selecting) }
    var points by remember { mutableStateOf(emptyList<Offset>()) }
    // A tap that lands before the screen index exists: the latest one is kept and replayed through
    // the ordinary indexed path once the index arrives, so the reader's first touch is not dropped.
    var pendingTap by remember { mutableStateOf<Offset?>(null) }
    var frozenBox by remember { mutableStateOf<Rect?>(null) }
    // The characters a released lasso selected, one block per line, in view px; empty for a tap.
    var textHighlights by remember { mutableStateOf(emptyList<Rect>()) }
    var result by remember { mutableStateOf<LookupResult?>(null) }
    // The lookup session the displayed result belongs to, and the anchor box (view px) its dock
    // was chosen from. Both change only when a result is published, so the exiting sheet keeps
    // its layout even after selectAgain clears the frozen selection, and the sheet instance
    // survives the primary->final publication of one lookup.
    var displayedResultSession by remember { mutableStateOf<Any?>(null) }
    var feedbackSession by remember { mutableStateOf<Any?>(null) }
    // Whether the RN sheet surface is in the composition. The RN root consumes every touch while
    // it is attached, so it is present only while a result is showing — plus a short window so the
    // panel can play its slide out — and never during selection or a running crop, where the lasso
    // must keep the screen. A fresh lookup opens its own surface on its own result session.
    var sheetPresent by remember { mutableStateOf(false) }
    LaunchedEffect(displayedResultSession, phase) {
        if (displayedResultSession == null) {
            sheetPresent = false
        } else if (phase == Phase.Result) {
            sheetPresent = true
        } else {
            delay(EXIT_WINDOW_MS)
            sheetPresent = false
        }
    }
    LaunchedEffect(displayedResultSession, result?.words?.isNotEmpty()) {
        val session = displayedResultSession
        if (session != null && result?.words?.isNotEmpty() == true && feedbackSession !== session) {
            feedbackSession = session
            feedback.haptic(FeedbackHaptic.Lookup)
            feedback.sound(FeedbackSound.Match)
        }
    }
    var resultAnchor by remember { mutableStateOf<Rect?>(null) }
    var lookupJob by remember { mutableStateOf<Job?>(null) }
    val cropCache = remember(screenshot) { ExactCropOcrCache() }
    DisposableEffect(cropCache) { onDispose { cropCache.clear() } }

    // The controller starts one scan as soon as it accepts the screenshot. Await that same pass;
    // the overlay's first-frame drawing and outline reveal never gate detector submission.
    val scanState by produceState<ScanState>(ScanState.Scanning, screenshot, earlyScan, exactScan) {
        val bmp = screenshot
        if (bmp == null) {
            value = ScanState.Unavailable
            return@produceState
        }
        Log.d(TAG, "Awaiting capture's early screen scan")
        val startedAt = SystemClock.elapsedRealtime()
        val ocr = earlyScan.await()
        val exact = exactScan
        val elapsed = SystemClock.elapsedRealtime() - startedAt
        if (exact == null || exact.isCompleted) {
            val screen = exact?.let { runCatching { it.await() }.getOrNull() ?: ocr } ?: ocr
            value = screen?.let { ScanState.Ready(it) } ?: ScanState.Unavailable
            Log.d(TAG, "Screen scan ${if (screen == null) "unavailable" else "ready"} in $elapsed ms" +
                " (${screen?.lines?.size ?: 0} lines)")
            return@produceState
        }
        // OCR is in and the app's text is still being read: draw OCR, hold taps for the exact index.
        if (ocr != null) value = ScanState.Ready(ocr, refining = true)
        Log.d(TAG, "OCR index ready in $elapsed ms (${ocr?.lines?.size ?: 0} lines); awaiting the app's text")
        val screen = try {
            exact.await() ?: ocr
        } catch (e: CancellationException) {
            currentCoroutineContext().ensureActive()
            Log.w(TAG, "Exact index cancelled; OCR only", e)
            ocr
        } catch (e: Exception) {
            Log.w(TAG, "Exact index failed; OCR only", e)
            ocr
        }
        value = screen?.let { ScanState.Ready(it) } ?: ScanState.Unavailable
        Log.d(TAG, "Exact index ready in ${SystemClock.elapsedRealtime() - startedAt} ms" +
            " (${screen?.lines?.size ?: 0} lines)")
    }
    val refining = (scanState as? ScanState.Ready)?.refining == true

    // The floating rail names the work that is really running — the full-screen index, then the
    // committed crop — and otherwise reads out one settled message for two seconds before it goes.
    // [railText] holds the text last shown so the rail still has something to draw while it fades.
    var railText by remember { mutableStateOf(R.string.lookup_reading_screen) }
    var railGlyph by remember { mutableStateOf<RailGlyph?>(null) }
    var noticeUp by remember { mutableStateOf(false) }
    // Re-keyed on every request: the next notice has to outlive whatever countdown the last one
    // left running, whether that is a second miss or "Select again" after an answer.
    var notice by remember { mutableStateOf<RailNotice?>(null) }
    var noticeSerial by remember { mutableStateOf(0) }
    // The notice's own shake, re-keyed on every tap miss and only on a miss: a recomposition, the
    // notice's own fade or the instruction that replaces it all leave [shakeSerial] unchanged, so
    // exactly one shake plays per miss. The offset is read inside the rail's own layer
    // block — never hoisted into composition — so only the rail node moves; the frozen frame, the
    // dim and the instruction stay still. Motion is a courtesy: when the system has animation off the
    // notice still appears and the buzz still plays, it just does not move.
    var shakeSerial by remember { mutableStateOf(0) }
    val shakeOffset = remember { Animatable(0f) }
    val shakeTravelPx = with(LocalDensity.current) { SHAKE_TRAVEL.toPx() }
    LaunchedEffect(shakeSerial) {
        if (shakeSerial == 0) return@LaunchedEffect
        if (!ValueAnimator.areAnimatorsEnabled()) {
            shakeOffset.snapTo(0f)
            return@LaunchedEffect
        }
        shakeOffset.snapTo(0f)
        shakeOffset.animateTo(-shakeTravelPx, tween(SHAKE_STEP_MS, easing = Motion.emphasized))
        shakeOffset.animateTo(shakeTravelPx, tween(SHAKE_STEP_MS * 2, easing = Motion.emphasized))
        shakeOffset.animateTo(0f, tween(SHAKE_STEP_MS, easing = Motion.emphasized))
    }
    // Work outranks any notice: a status that names what is happening is never hidden by a message
    // about what already happened.
    val busyText = when {
        scanState == ScanState.Scanning -> R.string.lookup_reading_screen
        // A tap is waiting for the app's text: say so rather than look unresponsive.
        refining && pendingTap != null -> R.string.lookup_reading_screen
        phase == Phase.Scanning -> R.string.lookup_reading_selection
        else -> null
    }
    val railUp = busyText != null || noticeUp

    // A confirmed zero-line index opens the no-text sheet once per lookup: asking for another
    // selection must not immediately put the same empty shell back in front of the reader.
    var zeroShellSpent by remember { mutableStateOf(false) }

    // The keyboard takes the window focus while the RN sheet's own field is editing; the controller
    // attributes the loss through this flag so a lookup being typed into is never dismissed by its
    // own IME.
    DisposableEffect(Unit) { onDispose { onTextEntryActive(false) } }

    fun showNotice(next: RailNotice) {
        notice = next
        noticeSerial++
    }

    /**
     * The confirmed zero-line index, shown as the sheet's no-text body rather than as a timed notice.
     *
     * Once per lookup: after the reader has asked to select again, the empty shell does not come back
     * by itself — the circle-only instruction does, and a fresh selection can still recover text.
     * No selection is fabricated: there is no anchor, so the dock is the default one (bottom in
     * portrait, the reading edge in landscape).
     */
    fun openZeroShell() {
        if (zeroShellSpent || closing || result != null) return
        if (phase != Phase.Selecting || frozenBox != null || points.isNotEmpty()) return
        zeroShellSpent = true
        val session = Any()
        result = LookupResult(ocrText = "", words = emptyList(), error = null)
        displayedResultSession = session
        resultAnchor = null
        phase = Phase.Result
        sheetState.targetState = true
    }

    // The rail's whole life, in one place: the running work, then the last settled message and its
    // follow-up — two seconds each — and then away. Text replacement is deliberately immediate
    // rather than animated: the rail relayouts its own height, and a height animation over clipped
    // text is the one thing a status line must not do.
    LaunchedEffect(busyText, noticeSerial) {
        // Work first: while something is really running, its message takes the rail and whatever was
        // settling is dropped — a notice about the last state must never outlive the new one.
        if (busyText != null) {
            railText = busyText
            railGlyph = null
            notice = null
            return@LaunchedEffect
        }
        val scheduled = notice
        if (scheduled != null) {
            railText = scheduled.text
            railGlyph = scheduled.glyph
            noticeUp = true
            delay(NOTICE_MS)
            val followUp = scheduled.then
            if (followUp != null) {
                railText = followUp.text
                railGlyph = followUp.glyph
                delay(FOLLOW_UP_MS)
            }
        }
        noticeUp = false
        // Read once, then gone: a result the reader is already looking at never gets a message from
        // the state before it replayed over the top.
        notice = null
    }

    // A drag takes the instruction away at once — it must not sit over the mark being drawn — and
    // restarts nothing: the request is dropped so the countdown cannot bring it back mid-gesture.
    fun hideInstruction() {
        notice = null
        noticeUp = false
        noticeSerial++
    }

    /**
     * What the rail asks for once the screen has settled: the instruction when there is an index to
     * use, and the circle alone when there is not. An index that never arrived and one that came
     * back with no lines are both only recoverable by hand, and neither is an instruction to tap.
     */
    fun instruction(state: ScanState): RailNotice =
        if (state is ScanState.Ready && state.screen.lines.isNotEmpty()) {
            RailNotice(R.string.lookup_hint, RailGlyph.Gesture)
        } else {
            RailNotice(R.string.lookup_circle_hint)
        }

    // A scan that settled says what it settled on, once: the instruction it can honour, or — for an
    // index that never arrived — the circle, because a missing index is not the same fact as an
    // empty screen and must never be reported as one.
    //
    // A *confirmed* zero is not a message at all: the screen really holds no Japanese, so the sheet
    // opens with the no-text body, where the reader can search the dictionary by hand or go back to
    // selecting. That only happens while the overlay is idle and has shown nothing yet — never over
    // a gesture in progress, a crop being read, an existing result or an open search.
    // Keyed on what the reader is told, not on every index: the exact index replacing the OCR one
    // must not replay the instruction, and an OCR index that is empty while the app's text is still
    // coming is not yet a confirmed zero.
    val settledForNotice: ScanState? = when (val state = scanState) {
        ScanState.Scanning -> null
        is ScanState.Ready -> if (state.screen.lines.isEmpty() && state.refining) null else state
        ScanState.Unavailable -> state
    }
    val noticeKey = when (val state = settledForNotice) {
        null -> 0
        is ScanState.Ready -> if (state.screen.lines.isEmpty()) 1 else 2
        else -> 3
    }
    LaunchedEffect(noticeKey) {
        val settled = settledForNotice ?: return@LaunchedEffect
        when {
            settled is ScanState.Ready && settled.screen.lines.isEmpty() -> openZeroShell()
            // When Japanese lines were found, live [word] chips + furigana are drawn immediately;
            // no nagging "Tap or circle text" banner needed.
            settled is ScanState.Ready -> Unit
            else -> showNotice(instruction(settled))
        }
    }

    // Collect headless strip-packed GPU pipeline outputs if provided.
    val batchHandled by (earlyBatchHandled ?: remember { MutableStateFlow(false) }).collectAsState()
    val pipelineScreen by (earlyScreenFlow ?: remember { MutableStateFlow<ScreenText?>(null) }).collectAsState()
    val pipelineAnnotations by (earlyAnnotationsFlow ?: remember { MutableStateFlow<ScreenAnnotations?>(null) }).collectAsState()

    // Fallback line-by-line reader ONLY when the headless tinygrad batch path is not active
    // (e.g. ML Kit or ONNX CPU mode).
    val scannedScreen = (scanState as? ScanState.Ready)?.screen
    val reader = remember(scannedScreen, screenshot, batchHandled) {
        if (batchHandled || scannedScreen == null || screenshot == null) {
            null
        } else {
            ScreenLineReader(
                screen = scannedScreen,
                readLine = { line ->
                    JapaneseOcr.readLine(context, screenshot, line.bounds)
                },
                readLineBackground = { line ->
                    JapaneseOcr.readLine(
                        context, screenshot, line.bounds, OcrJobPriority.BACKGROUND
                    )
                },
                readLineDetailed = { line ->
                    JapaneseOcr.readLineDetailed(context, screenshot, line.bounds, line.vertical)
                },
                readLineDetailedBackground = { line ->
                    JapaneseOcr.readLineDetailed(
                        context, screenshot, line.bounds, line.vertical, OcrJobPriority.BACKGROUND
                    )
                },
                onLog = { message -> Log.d(TAG, message) }
            )
        }
    }
    // Dropped when the overlay closes or a new screenshot replaces the index.
    DisposableEffect(reader) { onDispose { reader?.close() } }

    val readFlow: StateFlow<ScreenText?> = remember(reader) { reader?.text ?: MutableStateFlow(null) }
    val readScreen by key(reader) { readFlow.collectAsState() }
    val screen = if (batchHandled) (pipelineScreen ?: scannedScreen) else (readScreen ?: scannedScreen)

    // Read every detected line in the background ONLY when fallback ScreenLineReader is active.
    LaunchedEffect(reader, refining, batchHandled) {
        if (batchHandled || refining) return@LaunchedEffect
        val current = screen ?: return@LaunchedEffect
        reader?.prefetch(
            prefetchOrder(current).filter { !current.lines[it].isExact }
        )
    }

    // Reuse the process-wide warm offline dictionary (persistent SQLite + Bloom + LRU cache).
    val repoState by produceState<RepoState>(RepoState.Loading, context) {
        value = try {
            RepoState.Ready(withContext(Dispatchers.IO) { JmdictRepository.shared(context) })
        } catch (e: Exception) {
            Log.e(TAG, "Dictionary open failed", e)
            RepoState.Failed(e.message)
        }
    }
    val readyRepo = (repoState as? RepoState.Ready)?.repo

    // Prefer annotations already built by the headless pipeline; fall back to incremental cached
    // build only when running without tinygrad batch mode.
    val lineCache = remember(screenshot) { LineAnnotationCache() }
    val fallbackAnnotations by produceState<ScreenAnnotations?>(null, screen, readyRepo, batchHandled) {
        if (batchHandled) {
            value = null
            return@produceState
        }
        val currentScreen = screen
        val currentRepo = readyRepo
        if (currentScreen == null || currentRepo == null) {
            value = null
            return@produceState
        }
        value = withContext(Dispatchers.Default) {
            runCatching { buildScreenAnnotations(currentScreen, currentRepo, lineCache) }
                .onFailure { Log.w(TAG, "Screen annotation failed", it) }
                .getOrNull()
        }
    }
    val annotations = if (batchHandled) pipelineAnnotations else fallbackAnnotations
    var selectedWord by remember { mutableStateOf<AnnotatedWord?>(null) }
    val wordTapTolerancePx = with(LocalDensity.current) {
        (12.dp.toPx() / mapping.minScale).roundToInt()
    }

    // Closing runs both exits at once — the sheet leaves toward its dock while the dim and the rail
    // fade — and hands control back once they have both finished, so teardown never waits out a
    // decorative animation any longer than the longest of them. (The sheet's AnimatedVisibility
    // animates nothing itself; its transition still waits for the Surface's animateEnterExit slide
    // to finish before currentState settles on false, which is why both are awaited here.)
    LaunchedEffect(closing) {
        if (!closing) return@LaunchedEffect
        sheetState.targetState = false
        overlayState.targetState = false
        snapshotFlow {
            overlayState.isIdle && !overlayState.currentState &&
                sheetState.isIdle && !sheetState.currentState
        }.first { it }
        onDismiss()
    }

    fun close() {
        lookupJob?.cancel()
        pendingTap = null
        if (closing) return
        closing = true
    }

    /** Dismiss the word popup and return to the active Saten scan frame. */
    fun selectAgain() {
        if (closing) return
        lookupJob?.cancel()
        selectedWord = null
        frozenBox = null
        textHighlights = emptyList()
        pendingTap = null
        phase = Phase.Selecting
        sheetState.targetState = false
        if (annotations == null || annotations?.words?.isEmpty() == true) {
            showNotice(instruction(scanState))
        }
    }

    // Suspend until the dictionary has finished opening (or failed).
    suspend fun awaitRepo(): JmdictRepository? {
        val current = repoState
        val settled = if (current is RepoState.Loading) {
            snapshotFlow { repoState }.first { it !is RepoState.Loading }
        } else {
            current
        }
        return (settled as? RepoState.Ready)?.repo
    }

    BackHandler {
        if (phase == Phase.Result) selectAgain() else close()
    }

    /** Turn a finished lasso into a lookup; degenerate gestures are ignored. */
    fun startLookup() {
        if (closing) return
        val drawn = points
        points = emptyList()
        val box = boundingBoxOf(drawn)
        val bmp = screenshot
        if (bmp == null || box == null ||
            box.width < MIN_SELECTION_PX || box.height < MIN_SELECTION_PX
        ) {
            // Nothing was selected: the reader is back where they started, so the instruction the
            // drag took away comes back instead of leaving the screen silently without one.
            showNotice(instruction(scanState))
            return
        }
        // The trail is drawn in view pixels; the index, the hit tests and the selection crop are all in
        // the capture's pixels, so the selection is converted on the way in.
        val bitmapBox = mapping.toBitmap(box)
        frozenBox = box
        // Mark the text the loop enclosed instead of the loop's bounding box, when the screen index
        // has it; with no index or no enclosed character the box stays as the fallback.
        val loop = drawn.map { mapping.toBitmap(it.x, it.y) }
        textHighlights = screen?.let { lassoTextBoxes(it.lines, loop).map { b -> mapping.toView(b) } }.orEmpty()
        lookupJob?.cancel()
        phase = Phase.Scanning
        sheetState.targetState = false
        val startedAt = SystemClock.elapsedRealtime()
        lookupJob = scope.launch {
            // Keep the sheet state tied to this lookup session.
            val session = Any()
            // A lasso drawn while the app's text is still coming resolves against the exact index.
            var index = screen
            if ((scanState as? ScanState.Ready)?.refining == true) {
                val settled = snapshotFlow { scanState }.first { !(it is ScanState.Ready && it.refining) }
                index = (settled as? ScanState.Ready)?.screen
                textHighlights = index?.let { lassoTextBoxes(it.lines, loop).map { b -> mapping.toView(b) } }.orEmpty()
            }
            val outcome = try {
                val repo = awaitRepo()
                val lookup = runLookup(context, bmp, bitmapBox, repo, cache = cropCache, screen = index)
                val failure = (repoState as? RepoState.Failed)?.message
                if (failure != null) lookup.copy(error = failure) else lookup
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // Dismissing mid-lookup closes the dictionary under the blocking query, which
                // cannot be interrupted; the overlay is already going away, so just report it.
                Log.w(TAG, "Lookup failed", e)
                LookupResult(ocrText = "", words = emptyList(), error = e.message)
            }
            currentCoroutineContext().ensureActive()
            result = outcome
            displayedResultSession = session
            resultAnchor = box
            phase = Phase.Result
            sheetState.targetState = true
            Log.d(TAG, "Circle complete in ${SystemClock.elapsedRealtime() - startedAt} ms")
        }
    }

    /** Select the tapped text box, keeping the overlay open with a retry hint on a miss. */
    fun onTap(at: Offset) {
        if (closing) return
        val live = screen
        val bmp = screenshot
        if (bmp == null || live == null) {
            // No index yet: keep the latest tap while the screen is still being read, and spend it
            // when the index never arrives, where the circle is the only way in.
            if (scanState == ScanState.Scanning || refining) {
                pendingTap = at
                Log.d(TAG, "Tap queued while the screen index is still building")
            } else {
                pendingTap = null
                showNotice(instruction(scanState))
            }
            return
        }
        // Yomitan-style fast path: if we already segmented the screen into [word] chips + furigana,
        // tapping a word immediately opens the dictionary popup for that word without waiting on
        // slow accessibility tree walks, while tapping empty space dismisses cleanly.
        val tapped = mapping.toBitmap(at.x, at.y)
        val x = tapped.x.toInt()
        val y = tapped.y.toInt()
        val currentAnnotations = annotations
        if (currentAnnotations != null && currentAnnotations.words.isNotEmpty()) {
            pendingTap = null
            val hit = hitTestAnnotatedWord(currentAnnotations, x, y, wordTapTolerancePx)
            if (hit == null) {
                Log.d(TAG, "Tap outside segmented words — closing annotation overlay")
                close()
                return
            }
            Log.d(TAG, "Tap hit segmented word '${hit.word.surface}' on line ${hit.lineIndex}")
            selectedWord = hit
            frozenBox = null
            val viewBox = mapping.toView(hit.box)
            textHighlights = listOf(viewBox)
            lookupJob?.cancel()
            val session = Any()
            lookupJob = scope.launch {
                val outcome = withContext(Dispatchers.Default) {
                    buildResultForAnnotatedWord(live, currentAnnotations, hit)
                }
                currentCoroutineContext().ensureActive()
                result = outcome
                displayedResultSession = session
                resultAnchor = viewBox
                phase = Phase.Result
                sheetState.targetState = true
            }
            return
        }
        if (refining) {
            // The app's own text for this screen is still on its way: the tap resolves against it.
            pendingTap = at
            Log.d(TAG, "Tap queued until the app's text is merged in")
            return
        }
        // Any tap that really ran supersedes a buffered one.
        pendingTap = null

        val tolerance = tapTolerancePx
        // Hit-test the indexed line bounds without drawing screen-wide box outlines.
        val lineIndex = ScreenHits.hitTestLine(live, x, y, tolerance)
        if (lineIndex == null) {
            Log.d(TAG, "Tap missed: no text box within $tolerance px")
            // The miss answers the touch on both channels: the rail says "No text here" and shakes,
            // and the app's own "that did not go through" waveform plays — the same cue a refused
            // WaniKani answer carries, so a miss and a refusal are told apart the same way.
            feedback.pattern(FeedbackPattern.Wrong)
            shakeSerial++
            // Absence, then the way to try again: a miss never dismisses the overlay, so the reader
            // is told what happened and how to recover, in that order.
            showNotice(RailNotice(R.string.lookup_tap_miss, then = instruction(scanState)))
            return
        }
        Log.d(TAG, "Tap hit line $lineIndex")
        // Select the entire visible box immediately, including while OCR is running.
        val line = live.lines[lineIndex]
        val selection = line.bounds
        val anchorBox = mapping.toView(selection)
        // Give the outline and clear region breathing room without changing the OCR crop.
        frozenBox = anchorBox.inflate(tapOutlinePaddingPx)
        textHighlights = emptyList()
        lookupJob?.cancel()
        phase = Phase.Scanning
        sheetState.targetState = false
        val startedAt = SystemClock.elapsedRealtime()
        lookupJob = scope.launch {
            // One identity per lookup, as in the circle path above.
            val session = Any()
            val outcome = try {
                val repo = awaitRepo()
                // Freeze geometry for ranking while the engine reads the selected line (and wrap if any).
                val lookup = runTapLookup(context, bmp, live, lineIndex, x, y, repo, cropCache)
                val failure = (repoState as? RepoState.Failed)?.message
                if (failure != null) lookup.copy(error = failure) else lookup
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "Tap lookup failed", e)
                LookupResult(ocrText = "", words = emptyList(), error = e.message)
            }
            currentCoroutineContext().ensureActive()
            val highlights = outcome.highlightBoxes.map { mapping.toView(it) }
            textHighlights = highlights
            result = outcome
            displayedResultSession = session
            resultAnchor = unionRect(highlights) ?: anchorBox
            phase = Phase.Result
            sheetState.targetState = true
            Log.d(TAG, "Tap complete in ${SystemClock.elapsedRealtime() - startedAt} ms")
        }
    }

    // Replays the tap buffered before the index existed, through the same indexed `onTap`, so its
    // line and phrase resolve identically; consumes it once, and only for an index that holds lines
    // while the overlay is still selecting. A still-scanning index is left untouched.
    LaunchedEffect(scanState) {
        val settled = scanState
        if (settled == ScanState.Scanning) return@LaunchedEffect
        if (settled is ScanState.Ready && settled.refining) return@LaunchedEffect
        val at = pendingTap ?: return@LaunchedEffect
        pendingTap = null
        if (settled !is ScanState.Ready || settled.screen.lines.isEmpty()) return@LaunchedEffect
        if (phase != Phase.Selecting || closing) return@LaunchedEffect
        Log.d(TAG, "Replaying the queued tap")
        onTap(at)
    }

    // Instant 0 ms reveal on open (no 150 ms fade delay), crisp 80 ms fade out on close.
    AnimatedVisibility(
        visibleState = overlayState,
        enter = EnterTransition.None,
        exit = fadeOut(tween(80, easing = Motion.emphasized)),
        modifier = Modifier.zIndex(3000f)
    ) {
        // The constraints are the full-screen overlay in view pixels — the same space the selection
        // and the highlight boxes are placed in — so the panel can be placed against the word it
        // explains.
        BoxWithConstraints(modifier = Modifier.fillMaxSize()) {
            val overlayStyle by remember(context) { OverlayStylePreferences.flow(context) }
                .collectAsState()
            val hasLiveAnnotations = annotations != null &&
                (annotations!!.words.isNotEmpty() || annotations!!.furigana.isNotEmpty())
            LassoLayer(
                screenshot = screenshot,
                points = points,
                frozenBox = frozenBox,
                textHighlights = textHighlights,
                interactive = phase == Phase.Selecting && !closing,
                showingResult = phase == Phase.Result,
                hasAnnotations = hasLiveAnnotations,
                screenDimAlpha = overlayStyle.screenDimAlpha,
                // A drag takes the instruction away at once; a lasso that produced nothing puts it
                // back, so the rail is never left blank just because a gesture ended.
                onLassoStart = {
                    hideInstruction()
                    // A lasso takes over the gesture: a tap buffered before this must not fire later.
                    pendingTap = null
                    selectedWord = null
                    points = listOf(it)
                },
                onLassoUpdate = { points = points + it },
                onLassoEnd = { startLookup() },
                onLassoCancel = {
                    points = emptyList()
                    if (!hasLiveAnnotations) showNotice(instruction(scanState))
                },
                onTap = { onTap(it) }
            )

            val liveAnnotations = annotations
            if (liveAnnotations != null && points.isEmpty() && !closing) {
                ScreenAnnotationsLayer(
                    annotations = liveAnnotations,
                    mapping = mapping,
                    selectedWord = if (phase == Phase.Result) selectedWord else null,
                    style = overlayStyle,
                    modifier = Modifier.fillMaxSize()
                )
            }

            // Low-key mode: outer EdgeOutline bars and "Reading screen..." status rail removed.

            // The way out that needs no Back button, for a lookup the floating button did not start
            // (that one keeps the button itself up as its close): a round close disk at the bottom
            // centre, just above the navigation bar — where a thumb already is, and where readers
            // look for a floating close. Only its own disk takes touches, so a lasso started
            // anywhere else, or one drawn across it, behaves exactly as before. Gone while a result
            // is up — the sheet has its own close, and its surface takes every touch while attached.
            AnimatedVisibility(
                visible = showCloseButton && phase != Phase.Result && !closing,
                enter = fadeIn(tween(Motion.SHORT, easing = Motion.emphasized)),
                exit = fadeOut(tween(Motion.SHORT, easing = Motion.emphasized)),
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .windowInsetsPadding(
                        WindowInsets.navigationBarsIgnoringVisibility
                            .union(WindowInsets.displayCutout)
                            .only(WindowInsetsSides.Bottom + WindowInsetsSides.Horizontal)
                    )
                    .padding(bottom = Spacing.xxl)
            ) {
                OverlayCloseButton(
                    onClick = {
                        feedback.haptic(FeedbackHaptic.Tick)
                        close()
                    }
                )
            }

            // Compact, strictly square native Compose word popup — instant open/close, single-word
            // only, and dismissing it returns to the Saten scan frame instead of closing the overlay.
            CompactWordPopup(
                visible = phase == Phase.Result && !closing,
                result = result,
                screenshot = screenshot,
                onDismissPopup = { selectAgain() },
                modifier = Modifier.fillMaxSize()
            )
        }
    }
}

/**
 * The overlay's close disk: the floating button's own size and shadow, in the theme's paper with the
 * rail's hairline and a ✕ in the theme's red ink, so it reads over any frozen frame without
 * borrowing an accent. Only its own circle takes touches; everything around it still belongs to
 * the lasso.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun OverlayCloseButton(onClick: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    val label = stringResource(R.string.lookup_close)
    val context = LocalContext.current
    val density = LocalDensity.current
    val configuration = LocalConfiguration.current
    // The disk starts at the bottom centre and the reader can drag it anywhere on the screen; where
    // it is left is kept, like the floating button's own position. The offset is from that default
    // spot, clamped so the whole touch target stays on the display.
    val screenWidthPx = with(density) { configuration.screenWidthDp.dp.toPx() }
    val screenHeightPx = with(density) { configuration.screenHeightDp.dp.toPx() }
    val targetPx = with(density) { CloseTouchTarget.toPx() }
    val bottomMarginPx = with(density) { Spacing.xxl.toPx() }
    // Docked like the floating button: let go anywhere and the disk glides to the nearer side edge at
    // the height it was released at, so it never rests mid-screen. The status bar stays clear.
    val edgeMarginPx = with(density) { 2.dp.toPx() }
    val maxDx = ((screenWidthPx - targetPx) / 2f).coerceAtLeast(0f)
    val dockDx = (maxDx - edgeMarginPx).coerceAtLeast(0f)
    val topInsetPx = WindowInsets.statusBarsIgnoringVisibility.getTop(density).toFloat()
    val minDy = -(screenHeightPx - targetPx - bottomMarginPx - topInsetPx).coerceAtLeast(0f)
    val maxDy = bottomMarginPx
    val scope = rememberCoroutineScope()
    var glide by remember { mutableStateOf<Job?>(null) }
    var offset by remember(dockDx, minDy, maxDy) {
        val (dx, dy) = TriggerPreferences.lookupCloseButtonOffset(context)
        // Never moved: the default bottom-centre spot. Otherwise re-docked for this display, so a
        // position saved at another orientation still rests against an edge.
        mutableStateOf(
            if (dx == 0 && dy == 0) Offset.Zero
            else Offset(if (dx < 0) -dockDx else dockDx, dy.toFloat().coerceIn(minDy, maxDy))
        )
    }
    fun dock() {
        if (offset == Offset.Zero) return
        val from = offset
        val toX = if (from.x < 0f) -dockDx else dockDx
        glide?.cancel()
        glide = scope.launch {
            animate(
                initialValue = from.x,
                targetValue = toX,
                animationSpec = spring(dampingRatio = 0.78f, stiffness = 420f)
            ) { x, _ -> offset = Offset(x, offset.y) }
            TriggerPreferences.setLookupCloseButtonOffset(
                context, offset.x.roundToInt(), offset.y.roundToInt()
            )
        }
    }
    LayoutBox(
        contentAlignment = Alignment.Center,
        modifier = Modifier
            .offset { IntOffset(offset.x.roundToInt(), offset.y.roundToInt()) }
            .size(CloseTouchTarget)
            .pointerInput(maxDx, minDy, maxDy) {
                detectDragGestures(
                    onDragStart = { glide?.cancel() },
                    onDragEnd = { dock() },
                    onDragCancel = { dock() }
                ) { change, drag ->
                    change.consume()
                    offset = Offset(
                        (offset.x + drag.x).coerceIn(-maxDx, maxDx),
                        (offset.y + drag.y).coerceIn(minDy, maxDy)
                    )
                }
            }
            .clip(RectangleShape)
            .semantics { role = Role.Button }
            .clickable(onClickLabel = label, onClick = onClick)
    ) {
        LayoutBox(
            contentAlignment = Alignment.Center,
            modifier = Modifier
                .size(CloseDiskSize)
                .shadow(6.dp, RectangleShape)
                .background(colors.surface, RectangleShape)
                .border(1.dp, colors.outlineVariant, RectangleShape)
        ) {
            Icon(
                imageVector = Icons.Rounded.Close,
                contentDescription = label,
                // The theme's red ink on its own paper: a close, written the way the theme
                // writes errors and destructive actions, never a filled accent.
                tint = colors.error,
                modifier = Modifier.size(24.dp)
            )
        }
    }
}

/** The close chip's touch target and its visible disk. */
private val CloseTouchTarget = 56.dp
private val CloseDiskSize = 48.dp

private fun unionRect(rects: List<Rect>): Rect? {
    if (rects.isEmpty()) return null
    var left = rects[0].left
    var top = rects[0].top
    var right = rects[0].right
    var bottom = rects[0].bottom
    for (i in 1 until rects.size) {
        val r = rects[i]
        if (r.left < left) left = r.left
        if (r.top < top) top = r.top
        if (r.right > right) right = r.right
        if (r.bottom > bottom) bottom = r.bottom
    }
    return Rect(left, top, right, bottom)
}
