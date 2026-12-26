package com.saten.app.ui.captions

import kotlin.math.floor

internal data class CaptionLayoutSnapshot(
    val finalVisualLines: Int = 0,
    val interimVisualLines: Int = 0,
    val reservedActiveLines: Int = 0,
    val visibleWholeLines: Int = 1,
    val targetTopLine: Int = 0
) {
    val activeVisualLines: Int
        get() = maxOf(interimVisualLines, reservedActiveLines)

    val totalVisualLines: Int
        get() = finalVisualLines + activeVisualLines
}

internal class CaptionLayoutTracker {
    private var reservedActiveLines: Int = 0
    private var layoutKey: LayoutKey? = null
    private val measuredFinalLines = LinkedHashMap<Long, Int>()
    private val accountedFinalIds = HashSet<Long>()

    private data class LayoutKey(
        val widthPx: Int,
        val fontSizeSp: Int
    )

    fun reset() {
        reservedActiveLines = 0
        measuredFinalLines.clear()
        accountedFinalIds.clear()
    }

    /** Keep space for the longest interim revision until newly finalized lines take its place.
     * Use IDs because the history drops the oldest line when it reaches its limit. */
    fun update(
        finalIds: List<Long>,
        finalLineCounts: Map<Long, Int>,
        hasInterim: Boolean,
        interimLineCount: Int,
        viewportWidthPx: Int,
        viewportHeightPx: Int,
        lineHeightPx: Float,
        fontSizeSp: Int
    ): CaptionLayoutSnapshot {
        val visibleWholeLines = computeVisibleWholeLines(viewportHeightPx, lineHeightPx)
        val clampedInterim = if (hasInterim) interimLineCount.coerceAtLeast(0) else 0

        if (finalIds.isEmpty() && !hasInterim) {
            reset()
            return CaptionLayoutSnapshot(visibleWholeLines = visibleWholeLines)
        }

        val currentKey = if (viewportWidthPx > 0) LayoutKey(viewportWidthPx, fontSizeSp) else null
        if (currentKey != null && layoutKey != null && layoutKey != currentKey) {
            reservedActiveLines = clampedInterim
            measuredFinalLines.clear()
            accountedFinalIds.clear()
            accountedFinalIds.addAll(finalIds)
        }
        if (currentKey != null) {
            layoutKey = currentKey
        }

        val activeIdSet = finalIds.toHashSet()
        measuredFinalLines.keys.retainAll(activeIdSet)
        accountedFinalIds.retainAll(activeIdSet)

        var addedMeasuredFinalLines = 0
        for (id in finalIds) {
            val count = finalLineCounts[id]?.coerceAtLeast(1) ?: continue
            measuredFinalLines[id] = count
            if (accountedFinalIds.add(id)) {
                addedMeasuredFinalLines += count
            }
        }

        val absorbedReserved = (reservedActiveLines - addedMeasuredFinalLines).coerceAtLeast(0)
        reservedActiveLines = maxOf(absorbedReserved, clampedInterim)

        val finalVisualLines = finalIds.sumOf { id -> measuredFinalLines[id] ?: 0 }
        val activeVisualLines = maxOf(clampedInterim, reservedActiveLines)
        val totalVisualLines = finalVisualLines + activeVisualLines
        val targetTopLine = (totalVisualLines - visibleWholeLines).coerceAtLeast(0)

        return CaptionLayoutSnapshot(
            finalVisualLines = finalVisualLines,
            interimVisualLines = clampedInterim,
            reservedActiveLines = reservedActiveLines,
            visibleWholeLines = visibleWholeLines,
            targetTopLine = targetTopLine
        )
    }
}

internal fun computeVisibleWholeLines(viewportHeightPx: Int, lineHeightPx: Float): Int {
    if (viewportHeightPx <= 0 || lineHeightPx <= 0f) return 1
    return floor((viewportHeightPx + 0.5f) / lineHeightPx).toInt().coerceAtLeast(1)
}

internal data class LinePinnedScroll(
    val scrollPx: Float,
    val bottomSlackPx: Float
)

/** Pick the smallest laid-out line top that keeps the content bottom inside the viewport.
 * Falls back to bottom alignment when a single line is taller than the viewport. */
internal fun computeLinePinnedScroll(
    lineTops: List<Float>,
    contentBottomPx: Float,
    viewportHeightPx: Int
): LinePinnedScroll {
    if (viewportHeightPx <= 0 || contentBottomPx <= 0f) {
        return LinePinnedScroll(0f, 0f)
    }
    val tolerancePx = viewportHeightPx + 0.5f
    if (contentBottomPx <= tolerancePx) {
        val slack = (viewportHeightPx - contentBottomPx).coerceAtLeast(0f)
        return LinePinnedScroll(0f, slack)
    }
    val targetTop = lineTops
        .sorted()
        .firstOrNull { top -> contentBottomPx - top <= tolerancePx }
        ?.coerceAtLeast(0f)
    val target = targetTop ?: (contentBottomPx - viewportHeightPx).coerceAtLeast(0f)
    val slack = (target + viewportHeightPx - contentBottomPx).coerceAtLeast(0f)
    return LinePinnedScroll(target, slack)
}
