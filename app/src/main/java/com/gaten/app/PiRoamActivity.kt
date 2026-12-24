/*
 * Saten — borderless fullscreen Pi Roam wrapper activity for AYN Thor bottom screen.
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package com.gaten.app

import android.annotation.SuppressLint
import android.graphics.Color
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.WindowInsets
import android.view.WindowInsetsController
import android.webkit.CookieManager
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.FrameLayout
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.activity.OnBackPressedCallback
import androidx.core.view.WindowCompat
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.Executors

/**
 * Dedicated borderless, immersive fullscreen client for on-device Pi Roam (`http://127.0.0.1:8799`).
 *
 * Strips all browser top/bottom toolbars and Android system bars so ~92% of the AYN Thor bottom
 * screen is pure scrollable chat. Automatically signs in via `saten.snap`'s loopback owner-url
 * endpoint when the WebView has no stored Pi Roam sign-in token yet.
 */
class PiRoamActivity : ComponentActivity() {

    private lateinit var webView: WebView
    private lateinit var statusLabel: TextView
    private val mainHandler = Handler(Looper.getMainLooper())
    private val io = Executors.newSingleThreadExecutor()
    private var autoSignedIn = false
    private var destroyed = false

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        WindowCompat.setDecorFitsSystemWindows(window, false)
        window.statusBarColor = Color.TRANSPARENT
        window.navigationBarColor = Color.TRANSPARENT

        val root = FrameLayout(this).apply {
            setBackgroundColor(BG_COLOR)
            layoutParams = ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        }

        webView = WebView(this).apply {
            setBackgroundColor(BG_COLOR)
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            )
            overScrollMode = View.OVER_SCROLL_NEVER
            isVerticalScrollBarEnabled = false
            isHorizontalScrollBarEnabled = false

            settings.apply {
                javaScriptEnabled = true
                domStorageEnabled = true
                databaseEnabled = true
                useWideViewPort = true
                loadWithOverviewMode = true
                builtInZoomControls = false
                displayZoomControls = false
                mediaPlaybackRequiresUserGesture = false
                mixedContentMode = WebSettings.MIXED_CONTENT_ALWAYS_ALLOW
                cacheMode = WebSettings.LOAD_DEFAULT
                textZoom = 100
            }

            CookieManager.getInstance().setAcceptCookie(true)
            CookieManager.getInstance().setAcceptThirdPartyCookies(this, true)

            webChromeClient = WebChromeClient()
            webViewClient = object : WebViewClient() {
                override fun onPageFinished(view: WebView, url: String?) {
                    statusLabel.visibility = View.GONE
                    // If Pi Roam landed on signed-out / home without a stored token, auto-sign-in once.
                    if (!autoSignedIn && url != null && url.startsWith(BASE_URL) && !url.contains("/sign-in/")) {
                        view.evaluateJavascript(
                            "(function(){ try { return localStorage.getItem('pi.sign-in') ? 'ok' : 'none'; } catch(e){ return 'err'; } })()"
                        ) { raw ->
                            val clean = raw?.trim('"')
                            if (clean == "none") {
                                autoSignedIn = true
                                fetchOwnerLoginAndLoad()
                            } else if (url == "$BASE_URL/" || url.contains("app=pi.home.app")) {
                                // Jump straight into the Coding app so the latest session opens immediately.
                                view.loadUrl(CODING_URL)
                            }
                        }
                    }
                }

                override fun onReceivedError(
                    view: WebView,
                    request: WebResourceRequest,
                    error: WebResourceError
                ) {
                    if (!request.isForMainFrame) return
                    Log.w(TAG, "PiRoam WebView error: ${error.errorCode} ${error.description}")
                    statusLabel.text = "Waiting for Pi Roam on 127.0.0.1:8799…"
                    statusLabel.visibility = View.VISIBLE
                    mainHandler.postDelayed({
                        if (!destroyed) bootIntoPiRoam()
                    }, 1500L)
                }
            }
        }

        statusLabel = TextView(this).apply {
            text = "Connecting to Pi Roam…"
            setTextColor(Color.parseColor("#9BA3B0"))
            textSize = 14f
            gravity = Gravity.CENTER
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT,
                FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.CENTER
            )
        }

        root.addView(webView)
        root.addView(statusLabel)
        setContentView(root)

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (webView.canGoBack()) {
                    webView.goBack()
                } else {
                    moveTaskToBack(true)
                }
            }
        })

        applyImmersiveMode()
        bootIntoPiRoam()
    }

    override fun onResume() {
        super.onResume()
        applyImmersiveMode()
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) applyImmersiveMode()
    }

    override fun onDestroy() {
        destroyed = true
        mainHandler.removeCallbacksAndMessages(null)
        io.shutdownNow()
        webView.destroy()
        super.onDestroy()
    }

    private fun applyImmersiveMode() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            window.insetsController?.let { controller ->
                controller.hide(WindowInsets.Type.statusBars() or WindowInsets.Type.navigationBars())
                controller.systemBarsBehavior =
                    WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            }
        }
    }

    private fun bootIntoPiRoam() {
        webView.loadUrl(CODING_URL)
    }

    private fun fetchOwnerLoginAndLoad() {
        io.execute {
            var conn: HttpURLConnection? = null
            try {
                conn = (URL(OWNER_URL_ENDPOINT).openConnection() as HttpURLConnection).apply {
                    requestMethod = "GET"
                    connectTimeout = 3000
                    readTimeout = 5000
                    setRequestProperty("X-Saten-Snap", "1")
                }
                if (conn.responseCode in 200..299) {
                    val body = conn.inputStream.bufferedReader().use { it.readText() }
                    val loginUrl = JSONObject(body).optString("url")
                    if (loginUrl.startsWith(BASE_URL)) {
                        Log.d(TAG, "PiRoam auto-signing in via saten.snap owner-url")
                        mainHandler.post {
                            if (!destroyed) webView.loadUrl(loginUrl)
                        }
                        return@execute
                    }
                }
            } catch (e: Exception) {
                Log.w(TAG, "Could not fetch Pi Roam owner-url", e)
            } finally {
                conn?.disconnect()
            }
        }
    }

    companion object {
        private const val TAG = "Gaten"
        private const val BASE_URL = "http://127.0.0.1:8799"
        private const val CODING_URL = "$BASE_URL/?app=pi.coding.app"
        private const val OWNER_URL_ENDPOINT = "$BASE_URL/x/saten.snap/owner-url"
        private const val BG_COLOR = 0xFF1B1B1B.toInt()
    }
}
