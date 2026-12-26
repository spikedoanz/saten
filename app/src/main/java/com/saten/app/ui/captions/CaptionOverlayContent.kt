package com.saten.app.ui.captions

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.VolumeOff
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.Lock
import androidx.compose.material.icons.rounded.Pause
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.Tune
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shadow
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.layout.positionInParent
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.saten.app.captions.CaptionOutline
import com.saten.app.captions.CaptionSessionState
import com.saten.app.captions.CaptionStyleConfig
import com.saten.app.captions.CaptionUiState
import com.saten.app.ui.theme.Typography
import kotlin.math.ceil
import kotlin.math.roundToInt

internal const val CaptionLineHeightFactor = 1.38f
internal const val CaptionVerticalPaddingDp = 8
// Clears the 18dp edge-handle strip so the accent resize bars never crowd the text.
internal const val CaptionHorizontalPaddingDp = 26
internal const val CaptionMaxHeightDp = 480

private const val InterimAlpha = 0.68f
private const val StatusAlpha = 0.6f
internal const val LockPillFadeDurationMs = 250

internal enum class CaptionGesture { MOVE, RESIZE_LEFT, RESIZE_RIGHT, RESIZE_CORNER }

internal fun captionLineHeightSp(fontSizeSp: Int): Float = fontSizeSp * CaptionLineHeightFactor

internal fun captionAutoHeightDp(style: CaptionStyleConfig): Float =
    style.maxLines * captionLineHeightSp(style.fontSizeSp) + CaptionVerticalPaddingDp * 2f

private val CaptionFont: FontFamily = Typography.displaySmall.fontFamily ?: FontFamily.Default

@Composable
internal fun FixedFontScale(content: @Composable () -> Unit) {
    val density = LocalDensity.current
    CompositionLocalProvider(LocalDensity provides Density(density.density, fontScale = 1f)) {
        content()
    }
}

@Composable
internal fun CaptionBoxContent(
    uiState: CaptionUiState,
    style: CaptionStyleConfig,
    onGestureStart: (CaptionGesture) -> Unit,
    onGestureMove: () -> Unit,
    onGestureEnd: () -> Unit,
    onTapWord: (String, Int) -> Unit,
    onTextBounds: (android.graphics.Rect?) -> Unit = {},
    captureMode: Boolean = false
) {
    FixedFontScale {
        val locked = style.boxLocked
        val showChrome = !locked && !captureMode
        val shape = RoundedCornerShape(12.dp)
        val accent = MaterialTheme.colorScheme.primary
        val boxBackground = Color(style.boxColor).copy(alpha = style.boxOpacity)
        val currentStart by rememberUpdatedState(onGestureStart)
        val currentMove by rememberUpdatedState(onGestureMove)
        val currentEnd by rememberUpdatedState(onGestureEnd)

        var frame = Modifier
            .fillMaxSize()
            .clip(shape)
        frame = if ((locked || captureMode) && style.boxOpacity <= 0f) frame else frame.background(boxBackground, shape)
        if (showChrome) {
            frame = frame
                .border(BorderStroke(1.dp, accent.copy(alpha = 0.55f)), shape)
                .pointerInput(Unit) {
                    detectDragGestures(
                        onDragStart = { currentStart(CaptionGesture.MOVE) },
                        onDragEnd = { currentEnd() },
                        onDragCancel = { currentEnd() },
                        onDrag = { change, _ ->
                            change.consume()
                            currentMove()
                        }
                    )
                }
        }

        Box(modifier = frame) {
            CaptionLines(
                uiState = uiState,
                style = style,
                tapEnabled = !captureMode,
                scrollEnabled = !captureMode,
                captureMode = captureMode,
                onTapWord = onTapWord,
                onTextBounds = onTextBounds,
                modifier = Modifier
                    .fillMaxSize()
                    .padding(
                        horizontal = CaptionHorizontalPaddingDp.dp,
                        vertical = CaptionVerticalPaddingDp.dp
                    )
            )
            if (showChrome) {
                EdgeHandle(
                    modifier = Modifier.align(Alignment.CenterStart),
                    color = accent,
                    gesture = CaptionGesture.RESIZE_LEFT,
                    onGestureStart = currentStart,
                    onGestureMove = currentMove,
                    onGestureEnd = currentEnd
                )
                EdgeHandle(
                    modifier = Modifier.align(Alignment.CenterEnd),
                    color = accent,
                    gesture = CaptionGesture.RESIZE_RIGHT,
                    onGestureStart = currentStart,
                    onGestureMove = currentMove,
                    onGestureEnd = currentEnd
                )
                CornerHandle(
                    modifier = Modifier.align(Alignment.BottomEnd),
                    color = accent,
                    onGestureStart = currentStart,
                    onGestureMove = currentMove,
                    onGestureEnd = currentEnd
                )
            }
        }
    }
}

/** Keep finalized segments in separate text layouts so corrections affect only the active line.
 * Live scrolling advances by whole lines and pauses while the reader browses history. */
@Composable
private fun CaptionLines(
    uiState: CaptionUiState,
    style: CaptionStyleConfig,
    tapEnabled: Boolean,
    scrollEnabled: Boolean,
    captureMode: Boolean,
    onTapWord: (String, Int) -> Unit,
    onTextBounds: (android.graphics.Rect?) -> Unit,
    modifier: Modifier
) {
    val density = LocalDensity.current
    val scrollState = rememberScrollState()
    val paused = uiState.sessionState == CaptionSessionState.PAUSED
    val autoPin = !paused
    val finals = remember(uiState.lines) { uiState.lines.filter { it.text.isNotBlank() } }
    val interim = remember(uiState.interimText) { uiState.interimText.trim() }
    val hasContent = finals.isNotEmpty() || interim.isNotEmpty()
    val lineHeightPx = with(density) { captionLineHeightSp(style.fontSizeSp).sp.toPx() }
    val currentOnTextBounds by rememberUpdatedState(onTextBounds)

    var viewportWidthPx by remember { mutableIntStateOf(0) }
    var viewportHeightPx by remember { mutableIntStateOf(0) }
    val finalLineCounts = remember { mutableStateMapOf<Long, Int>() }
    val finalLayouts = remember { mutableStateMapOf<Long, TextLayoutResult>() }
    val finalBounds = remember { mutableStateMapOf<Long, CaptionItemBounds>() }
    var activeBounds by remember { mutableStateOf<CaptionItemBounds?>(null) }
    var interimLayout by remember { mutableStateOf<TextLayoutResult?>(null) }
    // A resize recomposes before Android measures the text at its new width.
    val validInterimLayout = interimLayout?.takeIf {
        it.layoutInput.constraints.maxWidth == viewportWidthPx &&
            it.layoutInput.style.fontSize == style.fontSizeSp.sp
    }
    val interimLineCount = validInterimLayout?.lineCount ?: 0
    val tracker = remember { CaptionLayoutTracker() }

    LaunchedEffect(finals) {
        val activeIds = finals.mapTo(HashSet()) { it.id }
        finalLineCounts.keys.retainAll(activeIds)
        finalLayouts.keys.retainAll(activeIds)
        finalBounds.keys.retainAll(activeIds)
    }
    LaunchedEffect(interim.isEmpty()) {
        if (interim.isEmpty()) interimLayout = null
    }

    val snapshot = tracker.update(
        finalIds = finals.map { it.id },
        finalLineCounts = finalLineCounts,
        hasInterim = interim.isNotEmpty(),
        interimLineCount = interimLineCount,
        viewportWidthPx = viewportWidthPx,
        viewportHeightPx = viewportHeightPx,
        lineHeightPx = lineHeightPx,
        fontSizeSp = style.fontSizeSp
    )

    val lineTops = buildList {
        finals.forEach { line ->
            val bounds = finalBounds[line.id] ?: return@forEach
            val layout = finalLayouts[line.id] ?: return@forEach
            for (i in 0 until layout.lineCount) {
                add(bounds.topPx + layout.getLineTop(i))
            }
        }
        val boxBounds = activeBounds
        if (boxBounds != null && interim.isNotEmpty() && validInterimLayout != null) {
            for (i in 0 until validInterimLayout.lineCount) {
                add(boxBounds.topPx + validInterimLayout.getLineTop(i))
            }
        }
    }
    val activeItemVisible = interim.isNotEmpty() || snapshot.reservedActiveLines > 0
    val contentBottomPx = if (activeItemVisible) {
        activeBounds?.let { it.topPx + it.heightPx } ?: 0f
    } else {
        val lastLine = finals.lastOrNull()
        val bounds = lastLine?.let { finalBounds[it.id] }
        bounds?.let { it.topPx + it.heightPx } ?: 0f
    }
    // Until every item on screen has been laid out at least once, the positions above are
    // incomplete: hold the current scroll instead of jumping to the top for a frame.
    val layoutComplete = finals.all { finalBounds[it.id] != null && finalLayouts[it.id] != null } &&
        (!activeItemVisible || activeBounds != null) &&
        (interim.isEmpty() || validInterimLayout != null)
    val pinnedScroll = computeLinePinnedScroll(
        lineTops = lineTops,
        contentBottomPx = contentBottomPx,
        viewportHeightPx = viewportHeightPx
    )
    val targetScrollPx = pinnedScroll.scrollPx.roundToInt()

    LaunchedEffect(activeItemVisible) {
        // The active box leaves the layout; its last bounds must not be reused when it returns.
        if (!activeItemVisible) activeBounds = null
    }

    LaunchedEffect(autoPin, layoutComplete, targetScrollPx, scrollState.maxValue) {
        if (autoPin && layoutComplete) {
            scrollState.scrollTo(targetScrollPx.coerceIn(0, scrollState.maxValue))
        }
    }

    val reservedActiveHeightDp = with(density) { (snapshot.reservedActiveLines * lineHeightPx).toDp() }
    val bottomSlackDp = with(density) { pinnedScroll.bottomSlackPx.toDp() }

    Box(
        modifier = modifier.onSizeChanged { size ->
            viewportWidthPx = size.width
            viewportHeightPx = size.height
        }
    ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .verticalScroll(scrollState, enabled = scrollEnabled && paused),
            verticalArrangement = Arrangement.Top
        ) {
            if (!hasContent) {
                LaunchedEffect(Unit) { currentOnTextBounds(null) }
                val status = when (uiState.sessionState) {
                    CaptionSessionState.STARTING -> "Starting captions…"
                    CaptionSessionState.PAUSED -> "Captions paused"
                    CaptionSessionState.ERROR -> uiState.errorMessage ?: "Captions stopped"
                    else -> "Listening…"
                }
                CaptionText(
                    text = status,
                    style = style,
                    alphaFactor = StatusAlpha,
                    tapEnabled = false,
                    onTap = {},
                    onTextLayout = {}
                )
            } else {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .onGloballyPositioned { coordinates ->
                            val bounds = coordinates.boundsInWindow()
                            currentOnTextBounds(
                                if (bounds.isEmpty) {
                                    null
                                } else {
                                    android.graphics.Rect(
                                        bounds.left.toInt(),
                                        bounds.top.toInt(),
                                        ceil(bounds.right).toInt(),
                                        ceil(bounds.bottom).toInt()
                                    )
                                }
                            )
                        }
                ) {
                    finals.forEach { line ->
                        key(line.id) {
                            CaptionText(
                                text = line.text,
                                style = style,
                                alphaFactor = 1f,
                                tapEnabled = tapEnabled,
                                onTap = { offset -> onTapWord(line.text, offset) },
                                onTextLayout = { result ->
                                    finalLineCounts[line.id] = result.lineCount
                                    finalLayouts[line.id] = result
                                },
                                modifier = Modifier.onGloballyPositioned { coordinates ->
                                    val bounds = CaptionItemBounds(
                                        topPx = coordinates.positionInParent().y,
                                        heightPx = coordinates.size.height.toFloat()
                                    )
                                    if (finalBounds[line.id] != bounds) {
                                        finalBounds[line.id] = bounds
                                    }
                                }
                            )
                        }
                    }
                    if (interim.isNotEmpty() || snapshot.reservedActiveLines > 0) {
                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .heightIn(min = reservedActiveHeightDp)
                                .onGloballyPositioned { coordinates ->
                                    val bounds = CaptionItemBounds(
                                        topPx = coordinates.positionInParent().y,
                                        heightPx = coordinates.size.height.toFloat()
                                    )
                                    if (activeBounds != bounds) {
                                        activeBounds = bounds
                                    }
                                }
                        ) {
                            if (interim.isNotEmpty()) {
                                CaptionText(
                                    text = interim,
                                    style = style,
                                    alphaFactor = if (captureMode) 1f else InterimAlpha,
                                    tapEnabled = tapEnabled,
                                    onTap = { offset -> onTapWord(interim, offset) },
                                    onTextLayout = { result ->
                                        interimLayout = result
                                    }
                                )
                            }
                        }
                    }
                }
                if (bottomSlackDp > 0.dp) {
                    Spacer(modifier = Modifier.height(bottomSlackDp))
                }
            }
        }
    }
}

private data class CaptionItemBounds(
    val topPx: Float,
    val heightPx: Float
)

/** Draw the optional outline behind the tappable text and map taps to this segment's offsets. */
@Composable
private fun CaptionText(
    text: String,
    style: CaptionStyleConfig,
    alphaFactor: Float,
    tapEnabled: Boolean,
    onTap: (Int) -> Unit,
    onTextLayout: (TextLayoutResult) -> Unit,
    modifier: Modifier = Modifier
) {
    val opacity = style.textOpacity * alphaFactor
    val shadow = if (style.textShadow) {
        Shadow(color = Color.Black.copy(alpha = 0.85f * opacity), offset = Offset(0f, 2f), blurRadius = 6f)
    } else {
        null
    }
    val outlined = style.textOutline != CaptionOutline.NONE
    val base = TextStyle(
        fontFamily = CaptionFont,
        fontWeight = FontWeight.Medium,
        fontSize = style.fontSizeSp.sp,
        lineHeight = captionLineHeightSp(style.fontSizeSp).sp
    )
    val fill = base.copy(
        color = Color(style.textColor).copy(alpha = opacity),
        shadow = if (outlined) null else shadow
    )
    var layout by remember { mutableStateOf<TextLayoutResult?>(null) }
    val currentOnTap by rememberUpdatedState(onTap)
    val currentOnTextLayout by rememberUpdatedState(onTextLayout)
    Box(modifier = modifier.fillMaxWidth()) {
        if (outlined) {
            val strokeWidth = if (style.textOutline == CaptionOutline.THICK) 8f else 4f
            Text(
                text = text,
                style = base.copy(
                    color = Color.Black.copy(alpha = opacity),
                    shadow = shadow,
                    drawStyle = Stroke(width = strokeWidth, join = StrokeJoin.Round)
                )
            )
        }
        Text(
            text = text,
            style = fill,
            onTextLayout = { result ->
                layout = result
                currentOnTextLayout(result)
            },
            modifier = Modifier.then(
                if (tapEnabled) {
                    Modifier.pointerInput(text) {
                        detectTapGestures { position ->
                            val result = layout ?: return@detectTapGestures
                            val offset = result.getOffsetForPosition(position)
                            currentOnTap(offset.coerceIn(0, (text.length - 1).coerceAtLeast(0)))
                        }
                    }
                } else {
                    Modifier
                }
            )
        )
    }
}

@Composable
private fun EdgeHandle(
    modifier: Modifier,
    color: Color,
    gesture: CaptionGesture,
    onGestureStart: (CaptionGesture) -> Unit,
    onGestureMove: () -> Unit,
    onGestureEnd: () -> Unit
) {
    Box(
        modifier = modifier
            .width(18.dp)
            .fillMaxHeight()
            .pointerInput(gesture) {
                detectDragGestures(
                    onDragStart = { onGestureStart(gesture) },
                    onDragEnd = { onGestureEnd() },
                    onDragCancel = { onGestureEnd() },
                    onDrag = { change, _ ->
                        change.consume()
                        onGestureMove()
                    }
                )
            },
        contentAlignment = Alignment.Center
    ) {
        Box(
            modifier = Modifier
                .width(4.dp)
                .height(22.dp)
                .background(color.copy(alpha = 0.85f), RoundedCornerShape(2.dp))
        )
    }
}

@Composable
private fun CornerHandle(
    modifier: Modifier,
    color: Color,
    onGestureStart: (CaptionGesture) -> Unit,
    onGestureMove: () -> Unit,
    onGestureEnd: () -> Unit
) {
    Box(
        modifier = modifier
            .size(22.dp)
            .pointerInput(Unit) {
                detectDragGestures(
                    onDragStart = { onGestureStart(CaptionGesture.RESIZE_CORNER) },
                    onDragEnd = { onGestureEnd() },
                    onDragCancel = { onGestureEnd() },
                    onDrag = { change, _ ->
                        change.consume()
                        onGestureMove()
                    }
                )
            },
        contentAlignment = Alignment.BottomEnd
    ) {
        Box(
            modifier = Modifier
                .padding(4.dp)
                .size(9.dp)
                .border(
                    BorderStroke(2.dp, color.copy(alpha = 0.9f)),
                    RoundedCornerShape(topStart = 0.dp, topEnd = 0.dp, bottomEnd = 3.dp, bottomStart = 0.dp)
                )
        )
    }
}

@Composable
internal fun CaptionHandleContent(
    uiState: CaptionUiState,
    style: CaptionStyleConfig,
    lockPillVisible: Boolean,
    onUnlock: () -> Unit,
    onRevealLockPill: () -> Unit,
    onPauseResume: () -> Unit,
    onLock: () -> Unit,
    onCustomize: () -> Unit,
    onClose: () -> Unit
) {
    FixedFontScale {
        Column(
            horizontalAlignment = Alignment.End,
            verticalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            if (uiState.silenceDetected) {
                CaptionSilencePill()
            }
            if (style.boxLocked) {
                if (style.showLockPill) {
                    LockPill(
                        visible = lockPillVisible,
                        onUnlock = onUnlock,
                        onReveal = onRevealLockPill
                    )
                }
            } else {
                CaptionToolbar(
                    paused = uiState.sessionState == CaptionSessionState.PAUSED,
                    onPauseResume = onPauseResume,
                    onLock = onLock,
                    onCustomize = onCustomize,
                    onClose = onClose
                )
            }
        }
    }
}

@Composable
internal fun CaptionSilencePill() {
    val colors = MaterialTheme.colorScheme
    Surface(
        color = colors.surface,
        contentColor = colors.onSurface,
        shape = RoundedCornerShape(50),
        border = BorderStroke(1.dp, colors.outlineVariant)
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 7.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            Icon(
                imageVector = Icons.AutoMirrored.Rounded.VolumeOff,
                contentDescription = null,
                tint = colors.primary,
                modifier = Modifier.size(16.dp)
            )
            Text(
                text = "No audio detected — some apps block captions",
                style = MaterialTheme.typography.labelMedium.copy(fontFamily = CaptionFont)
            )
        }
    }
}

@Composable
private fun LockPill(
    visible: Boolean,
    onUnlock: () -> Unit,
    onReveal: () -> Unit
) {
    val alpha by animateFloatAsState(
        targetValue = if (visible) 1f else 0f,
        animationSpec = tween(durationMillis = LockPillFadeDurationMs),
        label = "lockPillAlpha"
    )
    val colors = MaterialTheme.colorScheme
    Box(
        modifier = Modifier
            .alpha(alpha)
            .size(32.dp)
            .clip(CircleShape)
            .background(colors.surface.copy(alpha = 0.72f), CircleShape)
            .border(BorderStroke(1.dp, colors.outlineVariant.copy(alpha = 0.8f)), CircleShape)
            .clickable(onClick = if (visible) onUnlock else onReveal),
        contentAlignment = Alignment.Center
    ) {
        Icon(
            imageVector = Icons.Rounded.Lock,
            contentDescription = "Unlock captions",
            tint = colors.onSurface,
            modifier = Modifier.size(16.dp)
        )
    }
}

@Composable
private fun CaptionToolbar(
    paused: Boolean,
    onPauseResume: () -> Unit,
    onLock: () -> Unit,
    onCustomize: () -> Unit,
    onClose: () -> Unit
) {
    val colors = MaterialTheme.colorScheme
    Surface(
        color = colors.surface,
        contentColor = colors.onSurface,
        shape = RoundedCornerShape(13.dp),
        border = BorderStroke(1.dp, colors.outlineVariant)
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 4.dp, vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(2.dp)
        ) {
            ToolbarButton(
                icon = if (paused) Icons.Rounded.PlayArrow else Icons.Rounded.Pause,
                label = if (paused) "Resume captions" else "Pause captions",
                onClick = onPauseResume
            )
            ToolbarButton(icon = Icons.Rounded.Lock, label = "Lock captions", onClick = onLock)
            ToolbarButton(icon = Icons.Rounded.Tune, label = "Customize captions", onClick = onCustomize)
            ToolbarButton(icon = Icons.Rounded.Close, label = "Close captions", onClick = onClose)
        }
    }
}

@Composable
private fun ToolbarButton(icon: ImageVector, label: String, onClick: () -> Unit) {
    Box(
        modifier = Modifier
            .size(36.dp)
            .clip(RoundedCornerShape(10.dp))
            .clickable(onClick = onClick),
        contentAlignment = Alignment.Center
    ) {
        Icon(imageVector = icon, contentDescription = label, modifier = Modifier.size(20.dp))
    }
}
