/*
 * Saten
 * Copyright (C) 2026 Anurag Raut
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package com.saten.app.rn

import android.content.Context
import android.graphics.Canvas
import android.util.Log
import android.view.ViewGroup
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.FrameLayout
import com.facebook.react.bridge.Arguments
import com.facebook.react.bridge.ReactContext
import com.facebook.react.uimanager.UIManagerHelper
import com.facebook.react.uimanager.events.Event
import com.saten.app.R
import com.saten.app.anki.AnkiMediaCache
import java.io.ByteArrayInputStream
import java.io.IOException
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * The review card's WebView, as a plain Android view under a classic view manager.
 *
 * react-native-webview can neither size itself to its content (an undefined style height lands at
 * 0px, and measuring from injected JavaScript would need the one thing the spec bans here) nor
 * block network loads from props, so the card renders in this own view instead: a WebView
 * configured exactly like [com.saten.app.ui.anki.AnkiReviewScreen]'s CardHtml — JavaScript off,
 * every form of storage and content access off, network loads blocked — wrapped in a frame whose
 * measure answers the document's own height, so the screen needs no fixed height to show a card.
 *
 * The document is loaded once and kept: an update whose document equals the loaded one re-paints
 * only the background, so a theme change (or any other prop churn) never reloads the page. The
 * loaded document is held in a field, not in the view's [android.view.View.setTag] — React Native
 * keeps its own bookkeeping on the shared tag slot.
 */
class SatenCardWebView(context: Context) : FrameLayout(context) {
    /** What the view is showing: `card` (review card, reports its height) or `svg` (fixed height). */
    enum class Mode { CARD, SVG }

    private var loadedDocument: String? = null

    private var lastColor: Int = 0

    private val heightTracker = CardHeightTracker()

    private var released = false

    private var heightCheckPosted = false

    private var webViewReady = false

    var mode: Mode = Mode.CARD

    private val heightCheckRunnable = Runnable {
        heightCheckPosted = false
        reportContentHeight(webView)
    }

    private val webView = object : WebView(context) {
        override fun invalidate() {
            super.invalidate()
            if (webViewReady) scheduleHeightCheck()
        }

        override fun postInvalidateOnAnimation() {
            super.postInvalidateOnAnimation()
            if (webViewReady) scheduleHeightCheck()
        }

        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            if (webViewReady) scheduleHeightCheck()
        }

        override fun onSizeChanged(w: Int, h: Int, ow: Int, oh: Int) {
            super.onSizeChanged(w, h, ow, oh)
            if (webViewReady && w > 0 && w != ow) {
                postHeightCheck()
            }
        }
    }.apply {
        settings.apply {
            javaScriptEnabled = false
            allowFileAccess = false
            allowContentAccess = false
            domStorageEnabled = false
            blockNetworkLoads = true
            setSupportZoom(false)
            useWideViewPort = true
        }
        // The card is AnkiDroid's HTML on the reader's page: it is read, not touched, and a tap on
        // it is the screen's business.
        isVerticalScrollBarEnabled = false
        isHorizontalScrollBarEnabled = false
        isClickable = false
        isFocusable = false
        isEnabled = false
        contentDescription = CONTENT_DESCRIPTION
        layoutParams = LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT)
        webViewClient = object : WebViewClient() {
            // Nothing on a card is a link the reader follows from here: every navigation is
            // refused, whatever it claims to be.
            override fun shouldOverrideUrlLoading(
                view: WebView,
                request: WebResourceRequest
            ): Boolean = true

            @Deprecated("Deprecated in Java")
            override fun shouldOverrideUrlLoading(view: WebView, url: String): Boolean = true

            /**
             * The card is drawn in the app's own face, so the injected `@font-face` rules ask for it
             * over the reserved [FONT_HOST], and this is the only thing that answers: a request whose
             * scheme, host and path name one of [FONT_RESOURCES] is served from that bundled face,
             * and every other request is left to the WebView, whose network loads are off. A card
             * therefore cannot reach the network through a font, and no host or path it writes is
             * ever read — the map is a closed list, not a lookup into the APK.
             *
             * The URL is built on the JS side (`cardDocument` in ReviewScreen.tsx), which carries
             * the same host and file names.
             */
            override fun shouldInterceptRequest(
                view: WebView,
                request: WebResourceRequest
            ): WebResourceResponse? {
                val url = request.url ?: return null
                if (url.scheme != "https") return null
                if (url.host == MEDIA_HOST) return mediaResponse(url.pathSegments.singleOrNull())
                if (url.host != FONT_HOST) return null
                val resource = FONT_RESOURCES[url.path] ?: return null
                return WebResourceResponse(
                    "font/ttf",
                    null,
                    200,
                    "OK",
                    mapOf("Access-Control-Allow-Origin" to "*"),
                    resources.openRawResource(resource)
                )
            }

            override fun onPageCommitVisible(view: WebView, url: String?) {
                heightTracker.onDocumentCommitted()
                reportContentHeight(view)
            }

            override fun onPageFinished(view: WebView, url: String?) {
                heightTracker.onDocumentCommitted()
                reportContentHeight(view)
                val generation = heightTracker.loadGeneration
                view.postVisualStateCallback(
                    generation,
                    object : WebView.VisualStateCallback() {
                        override fun onComplete(requestId: Long) {
                            if (heightTracker.isCurrentGeneration(requestId, released)) {
                                reportContentHeight(view)
                            }
                        }
                    }
                )
            }

            override fun onScaleChanged(view: WebView, oldScale: Float, newScale: Float) {
                scheduleHeightCheck()
            }
        }
    }

    private fun mediaResponse(filename: String?): WebResourceResponse {
        val file = filename
            ?.takeIf { '/' !in it && it != ".." }
            ?.let { AnkiMediaCache.cachedFile(context, it) }
        val stream = try {
            file?.inputStream()
        } catch (e: IOException) {
            Log.w(TAG, "Could not open a cached card image", e)
            null
        }
        return if (file == null || stream == null) {
            WebResourceResponse("text/plain", "utf-8", 404, "Not Found", emptyMap(), ByteArrayInputStream(ByteArray(0)))
        } else {
            val mimeType = AnkiMediaCache.sniffMimeType(file, filename)
            WebResourceResponse(mimeType, null, stream)
        }
    }

    init {
        webViewReady = true
        addView(webView)
    }

    fun setDocument(document: String) {
        if (document == loadedDocument) return
        loadedDocument = document
        heightTracker.onDocumentChanged()
        removeCallbacks(heightCheckRunnable)
        heightCheckPosted = false
        webView.setBackgroundColor(lastColor)
        webView.loadDataWithBaseURL(MEDIA_BASE_URL, document, "text/html", "utf-8", null)
    }

    /**
     * Paints the background alone: a theme change re-colours the loaded card. Both layers take it
     * — the frame, and the WebView whose own white default would otherwise win.
     */
    override fun setBackgroundColor(backgroundColor: Int) {
        lastColor = backgroundColor
        super.setBackgroundColor(backgroundColor)
        webView.setBackgroundColor(backgroundColor)
    }

    fun release() {
        released = true
        removeCallbacks(heightCheckRunnable)
        heightCheckPosted = false
        webView.stopLoading()
        webView.webViewClient = WebViewClient()
        removeView(webView)
        webView.destroy()
    }

    /**
     * The width passes through unchanged; the height is the cached content height, honoured as an
     * exact size when the style fixed one (an `svg` at a known height, a card once JS has applied
     * the reported height) and as the content's own height otherwise.
     */
    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val width = MeasureSpec.getSize(widthMeasureSpec)
        val contentPx = contentHeightPx()
        val height = when (MeasureSpec.getMode(heightMeasureSpec)) {
            MeasureSpec.EXACTLY -> MeasureSpec.getSize(heightMeasureSpec)
            MeasureSpec.AT_MOST ->
                if (contentPx == 0) 0 else contentPx.coerceAtMost(MeasureSpec.getSize(heightMeasureSpec))

            else -> contentPx
        }
        // The frame measures the WebView itself: a FrameLayout's own measure would hand the child
        // the parent's unresolved specs, and the WebView's wrap-content answer is the one this
        // view exists to make authoritative.
        webView.measure(
            MeasureSpec.makeMeasureSpec(width, MeasureSpec.EXACTLY),
            MeasureSpec.makeMeasureSpec(height, MeasureSpec.EXACTLY)
        )
        setMeasuredDimension(width, height)
    }

    private fun scheduleHeightCheck() {
        val contentDp = contentHeightDp(webView)
        if (!heightTracker.shouldScheduleCheck(contentDp, mode == Mode.CARD, released, heightCheckPosted)) {
            return
        }
        postHeightCheck()
    }

    private fun postHeightCheck() {
        if (released || mode != Mode.CARD || !heightTracker.documentCommitted || heightCheckPosted) {
            return
        }
        heightCheckPosted = true
        post(heightCheckRunnable)
    }

    private fun reportContentHeight(view: WebView) {
        val contentDp = heightTracker.consumeHeight(
            contentHeightDp(view),
            mode == Mode.CARD,
            released
        ) ?: return
        emitCardHeight(contentDp)
        view.requestLayout()
    }

    /** The content height in RN dp, 0 before the first page has finished. */
    @Suppress("DEPRECATION")
    private fun contentHeightDp(view: WebView = webView): Float {
        val density = resources.displayMetrics.density
        if (density <= 0f) return 0f
        return view.contentHeight * view.scale / density
    }

    /** The cached content height in physical pixels, 0 before the first page has finished. */
    private fun contentHeightPx(): Int {
        val contentDp = contentHeightDp()
        if (contentDp <= 0f) return 0
        return (contentDp * resources.displayMetrics.density).roundToInt()
    }

    /** Sends one measured height in RN dp to JS through the Fabric-compatible event dispatcher. */
    private fun emitCardHeight(contentDp: Float) {
        if (mode != Mode.CARD) return
        val reactContext = context as? ReactContext ?: return
        try {
            val surfaceId = UIManagerHelper.getSurfaceId(this)
            UIManagerHelper.getEventDispatcher(reactContext)
                ?.dispatchEvent(CardHeightEvent(surfaceId, id, contentDp))
        } catch (e: Exception) {
            Log.w(TAG, "Could not report the card height; JS not ready", e)
        }
    }

    companion object {
        private const val TAG = "SatenCardWebView"

        /** What the accessibility layer reads the card as; one string for every card. */
        const val CONTENT_DESCRIPTION = "Card"

        /** The native event name; the JS prop is `onCardHeight`. */
        const val EVENT_TOP_CARD_HEIGHT = "topCardHeight"

        /**
         * The reserved host the card's `@font-face` rules name. It is never resolved: the WebView's
         * network loads are off, and [WebViewClient.shouldInterceptRequest] answers it from
         * [FONT_RESOURCES]. `.invalid` is reserved by RFC 2606 and can never be a real host.
         */
        private const val FONT_HOST = "fonts.saten.invalid"

        private const val MEDIA_HOST = "media.saten.invalid"

        private const val MEDIA_BASE_URL = "https://$MEDIA_HOST/"

        /**
         * The face each path the card asks for is: the four bundled IBM Plex Sans JP weights, in the
         * same 400/500/600/700 steps the app's own type scale uses. Anything else is not answered.
         */
        private val FONT_RESOURCES = mapOf(
            "/plex-400.ttf" to R.font.ibm_plex_sans_jp_regular,
            "/plex-500.ttf" to R.font.ibm_plex_sans_jp_medium,
            "/plex-600.ttf" to R.font.ibm_plex_sans_jp_semibold,
            "/plex-700.ttf" to R.font.ibm_plex_sans_jp_bold,
        )
    }
}

private class CardHeightEvent(
    surfaceId: Int,
    viewTag: Int,
    private val heightDp: Float,
) : Event<CardHeightEvent>(surfaceId, viewTag) {
    override fun getEventName(): String = SatenCardWebView.EVENT_TOP_CARD_HEIGHT

    override fun getEventData() = Arguments.createMap().apply {
        putDouble("height", heightDp.toDouble())
    }
}

internal class CardHeightTracker {
    var loadGeneration: Long = 0L
        private set

    var documentCommitted: Boolean = false
        private set

    private var reportedDp: Float = 0f

    fun onDocumentChanged() {
        loadGeneration += 1L
        documentCommitted = false
        reportedDp = 0f
    }

    fun onDocumentCommitted() {
        documentCommitted = true
    }

    fun isCurrentGeneration(generation: Long, released: Boolean): Boolean =
        !released && generation == loadGeneration

    fun shouldScheduleCheck(
        contentDp: Float,
        isCardMode: Boolean,
        released: Boolean,
        checkPosted: Boolean
    ): Boolean {
        if (released || !isCardMode || !documentCommitted || checkPosted) return false
        return isMeaningfulChange(contentDp)
    }

    fun consumeHeight(contentDp: Float, isCardMode: Boolean, released: Boolean): Float? {
        if (released || !isCardMode || !documentCommitted) return null
        if (!isMeaningfulChange(contentDp)) return null
        reportedDp = contentDp
        return contentDp
    }

    private fun isMeaningfulChange(contentDp: Float): Boolean {
        if (contentDp <= 0f) return false
        return reportedDp == 0f || abs(contentDp - reportedDp) > 1f
    }
}
