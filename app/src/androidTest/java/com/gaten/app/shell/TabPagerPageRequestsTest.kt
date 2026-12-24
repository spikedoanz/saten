/*
 * Gaten
 * Copyright (C) 2026 Anurag Raut
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package com.gaten.app.shell

import android.graphics.Rect
import android.os.SystemClock
import android.util.Log
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.widget.EditText
import android.widget.FrameLayout
import androidx.activity.ComponentActivity
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.facebook.react.bridge.ReactApplicationContext
import com.facebook.react.uimanager.ThemedReactContext
import com.reactnativepagerview.ComposePagerView
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/**
 * The app's three tabs sit in react-native-pager-view's ComposePagerView, with swiping disabled.
 * Its pages must never move it: a tab changes only by a tab press (setCurrentItem). A WaniKani
 * review once jumped to Analytics on its own because the answer field's rectangle request, passed
 * up out of the Home page, scrolled the pager. These tests host the real ComposePagerView with three
 * pages, at page 0, and check that neither a rectangle request nor focus from a page moves it, while
 * setCurrentItem still does.
 */
@RunWith(AndroidJUnit4::class)
class TabPagerPageRequestsTest {

    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private lateinit var scenario: ActivityScenario<ComponentActivity>
    private lateinit var reactContext: ReactApplicationContext
    private lateinit var pager: ComposePagerView
    private lateinit var pages: List<FrameLayout>
    private lateinit var requester: View
    private lateinit var neighbourInput: EditText

    @Before
    fun setUp() {
        scenario = ActivityScenario.launch(ComponentActivity::class.java)
        scenario.onActivity { activity ->
            reactContext = PagerTestReactContexts.create(activity)
            val themed = ThemedReactContext(reactContext, activity, null, -1)
            pages = List(3) { FrameLayout(themed) }
            requester = View(themed)
            pages[0].addView(requester, FrameLayout.LayoutParams(100, 100))
            neighbourInput = EditText(themed).apply { isFocusableInTouchMode = true }
            pages[1].addView(neighbourInput, FrameLayout.LayoutParams(MATCH_PARENT, 200))
            pager = ComposePagerView(themed).apply {
                setScrollEnabled(false)
                pages.forEachIndexed { index, page -> addView(page, index) }
            }
            activity.setContentView(pager)
        }
        awaitFrames()
        assertOnPage(0)
    }

    @After
    fun tearDown() {
        scenario.close()
    }

    @Test
    fun rectangleRequestFromAPageDoesNotMoveThePager() {
        val pageWidth = onMain { pager.width }
        assertTrue("pager is laid out", pageWidth > 0)

        onMain { requester.requestRectangleOnScreen(Rect(pageWidth + 10, 0, pageWidth + 50, 40), true) }

        assertStaysOnPage0()
    }

    @Test
    fun focusInTheNeighbouringPageDoesNotMoveThePager() {
        val granted = onMain { neighbourInput.requestFocus() }
        // The field may or may not keep focus; either way the pager must not scroll to it.
        assertStaysOnPage0("focus granted=$granted")
        Log.i(TAG, "neighbour focus granted=$granted, focused now=${onMain { neighbourInput.isFocused }}")
    }

    @Test
    fun setCurrentItemStillMovesThePager() {
        onMain { pager.setCurrentItem(1, false) }
        awaitFrames()
        assertOnPage(1)
        assertEquals(listOf(0, 1), PagerTestReactContexts.selectedPages(reactContext))
    }

    /** Samples the pages for a while, so a scroll that starts and settles back also fails. */
    private fun assertStaysOnPage0(detail: String = "") {
        val until = SystemClock.uptimeMillis() + SETTLE_MS
        while (SystemClock.uptimeMillis() < until) {
            instrumentation.waitForIdleSync()
            val offset = onMain { screenX(pages[0]) - screenX(pager) }
            assertEquals("page 0 moved off screen $detail", 0, offset)
            SystemClock.sleep(16)
        }
        assertOnPage(0)
        assertEquals(
            "page-selected events $detail",
            listOf(0),
            PagerTestReactContexts.selectedPages(reactContext),
        )
    }

    private fun assertOnPage(index: Int) {
        val (pageX, pagerX) = onMain { screenX(pages[index]) to screenX(pager) }
        assertEquals("page $index is on screen", pagerX, pageX)
    }

    private fun screenX(view: View): Int {
        val location = IntArray(2)
        view.getLocationOnScreen(location)
        return location[0]
    }

    private fun awaitFrames() {
        repeat(10) {
            instrumentation.waitForIdleSync()
            SystemClock.sleep(50)
        }
    }

    private fun <T> onMain(block: () -> T): T {
        var result: Result<T>? = null
        instrumentation.runOnMainSync { result = runCatching(block) }
        return result!!.getOrThrow()
    }

    private companion object {
        const val SETTLE_MS = 1_500L
        const val TAG = "TabPagerPageRequestsTest"
    }
}
