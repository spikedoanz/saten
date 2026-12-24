/*
 * Gaten
 * Copyright (C) 2026 Anurag Raut
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package com.gaten.app.ocr

/**
 * A node of the accessibility tree seen through the few questions the collector asks of it.
 *
 * [AccessibilityText] adapts `AccessibilityNodeInfo` to this; the unit tests use plain fakes, so the
 * traversal, the filters, the limits and the budget are all exercised on the JVM.
 */
interface A11yNodeView {
    val packageName: String?

    /** The node's own `text` — not its content description, not its hint — or null. */
    val text: String?

    /** The node's box in display pixels. */
    val bounds: Box

    /** Whether the node is visible to the user inside its own window. */
    val isVisible: Boolean

    /** A password field, or a field currently showing its hint instead of text: never read. */
    val isSensitive: Boolean

    /** Whether the node can report one rectangle per character. */
    val hasCharacterLocations: Boolean

    val childCount: Int
    fun child(index: Int): A11yNodeView?

    /** Rectangles of characters `start until start + length`, or null when the node cannot say. */
    fun characterRects(start: Int, length: Int): List<Box?>?

    /** Called once the collector is done with the node (recycling on old platforms). */
    fun release() {}
}

/** What one accessibility pass found, and what it cost. */
data class A11yCollection(
    val nodes: List<A11yTextNode>,
    val visited: Int,
    val withCharRects: Int,
    val elapsedMs: Long
)

/**
 * Walks accessibility trees for the text the screen shows.
 *
 * Phase one is the traversal: every node with non-blank [A11yNodeView.text] that is visible, not
 * sensitive, not Gaten's own, not mostly under a window above it ([A11yNodeView.bounds] against
 * [occluders]), on the display and holding Japanese is kept. Phase two asks the kept nodes that can
 * for per-character rectangles, [maxCharsPerNode] characters at most each; a node whose answer is
 * missing or malformed keeps its box and gets the fallback geometry — the text is exact either way.
 *
 * No clock decides the result. Every node is a binder call into the app, and how long that takes
 * depends on the phone and the page, so the pass runs until it is done and the caller waits for it
 * to finish. It stops early only when [isCancelled] says nobody wants it any more (the overlay
 * closed, a new capture started) or the tree passes [maxNodes], a size no screen of text reaches;
 * both mean null, and the caller uses OCR alone. [clock] only measures the pass for the log.
 */
class AccessibilityCollector(
    private val ownPackage: String,
    private val width: Int,
    private val height: Int,
    private val clock: () -> Long,
    private val maxCharsPerNode: Int = MAX_CHARS_PER_NODE,
    private val maxNodes: Int = MAX_NODES,
    /** True once the capture this pass belongs to is gone; checked before every binder call. */
    private val isCancelled: () -> Boolean = { false },
    /** Told why a pass gave nothing back, for the log. */
    private val report: (String) -> Unit = {}
) {

    private class Candidate(val view: A11yNodeView, val text: String, val bounds: Box)

    /**
     * Collects from [roots] (the top window's first). [occludersFor] gives, for the root at an
     * index, the boxes of windows drawn above it. Returns null when nothing usable came back, the
     * pass was cancelled, the tree passed [maxNodes], or anything threw — all of which mean "use OCR".
     */
    fun collect(
        roots: List<A11yNodeView>,
        occludersFor: (Int) -> List<Box> = { emptyList() }
    ): A11yCollection? {
        val started = clock()
        val candidates = ArrayList<Candidate>()
        // Every node handed out is released once, whatever way the pass ends.
        val handedOut = ArrayList<A11yNodeView>()
        var visited = 0
        var stopped: String? = null
        try {
            for ((rootIndex, root) in roots.withIndex()) {
                if (isOwn(root.packageName)) continue
                val occluders = occludersFor(rootIndex)
                val stack = ArrayList<A11yNodeView>()
                stack.add(root)
                handedOut.add(root)
                while (stack.isNotEmpty()) {
                    if (isCancelled()) {
                        stopped = "cancelled"
                        break
                    }
                    if (visited >= maxNodes) {
                        stopped = "tree passed $maxNodes nodes"
                        break
                    }
                    val node = stack.removeAt(stack.size - 1)
                    visited++
                    if (!node.isVisible || isOwn(node.packageName)) continue
                    take(node, occluders)?.let { candidates.add(it) }
                    // Children pushed in reverse so they pop in tree order.
                    for (i in node.childCount - 1 downTo 0) {
                        node.child(i)?.let {
                            handedOut.add(it)
                            stack.add(it)
                        }
                    }
                }
                if (stopped != null) break
            }
            val nodes = ArrayList<A11yTextNode>(candidates.size)
            var withRects = 0
            if (stopped == null) {
                for (candidate in candidates) {
                    if (isCancelled()) {
                        stopped = "cancelled"
                        break
                    }
                    var rects: List<Box?>? = null
                    val view = candidate.view
                    val text = candidate.text
                    if (view.hasCharacterLocations && text.length <= maxCharsPerNode) {
                        rects = view.characterRects(0, text.length)
                            ?.takeIf { it.size == text.length }
                            ?.map { rect -> rect?.let { AccessibilityLines.clip(it, width, height) } }
                        if (rects != null) withRects++
                    }
                    nodes.add(A11yTextNode(text, candidate.bounds, rects))
                }
            }
            if (stopped != null) {
                report("stopped after $visited nodes in ${clock() - started} ms: $stopped")
                return null
            }
            if (nodes.isEmpty()) {
                report("no visible Japanese text among $visited nodes")
                return null
            }
            return A11yCollection(nodes, visited, withRects, clock() - started)
        } catch (e: Exception) {
            report("traversal threw ${e.javaClass.simpleName} after $visited nodes")
            return null
        } finally {
            handedOut.forEach { runCatching { it.release() } }
        }
    }

    /** Gaten's own package, or one of its sub-packages (a debug build's suffix, say). */
    private fun isOwn(packageName: String?): Boolean =
        packageName != null && (packageName == ownPackage || packageName.startsWith("$ownPackage."))

    /** The node as a candidate, or null when it is not text worth indexing. */
    private fun take(node: A11yNodeView, occluders: List<Box>): Candidate? {
        val text = node.text ?: return null
        if (text.isBlank() || node.isSensitive) return null
        if (!JapaneseText.isJapaneseLine(text)) return null
        val bounds = AccessibilityLines.clip(node.bounds, width, height) ?: return null
        if (AccessibilityLines.isOccluded(bounds, occluders)) return null
        return Candidate(node, text, bounds)
    }

    companion object {
        /** Characters per node asked for rectangles; longer texts use the node's box. */
        const val MAX_CHARS_PER_NODE = 2_000

        /** Nodes looked at per pass: a tree this large is not a screen of text. */
        const val MAX_NODES = 4_000
    }
}
