package com.duckchess.live.engine

import android.annotation.SuppressLint
import android.content.Context
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.webkit.JavascriptInterface
import android.webkit.RenderProcessGoneDetail
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import org.json.JSONObject
import java.io.ByteArrayInputStream
import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

/**
 * Headless WebView Stockfish (WASM with automatic ASM.js fallback).
 * Lazily initialized ONLY when native ARM libstockfish.so cannot run (e.g. x86_64 PC emulators like BlueStacks).
 */
class WebViewStockfishEngine(private val context: Context) {
    private val mainHandler = Handler(Looper.getMainLooper())
    private val lineQueue = LinkedBlockingQueue<String>()

    @Volatile
    private var webView: WebView? = null

    @Volatile
    private var started = false

    @Volatile
    private var permanentlyFailed = false

    @Volatile
    private var bootFailures = 0

    val isReady: Boolean
        get() = started && webView != null

    fun ensureStarted(): Boolean {
        if (started && webView != null) return true
        if (permanentlyFailed) return false

        val mainLooper = Looper.getMainLooper() ?: run {
            permanentlyFailed = true
            return false
        }
        if (Thread.currentThread() == mainLooper.thread) {
            return false
        }

        lineQueue.clear()
        val initLatch = CountDownLatch(1)
        var createErr: Throwable? = null

        mainHandler.post {
            try {
                createWebViewInternal()
            } catch (t: Throwable) {
                createErr = t
            } finally {
                initLatch.countDown()
            }
        }

        if (!initLatch.await(5, TimeUnit.SECONDS) || createErr != null || webView == null) {
            bootFailures++
            if (bootFailures >= 3) permanentlyFailed = true
            destroy()
            return false
        }

        // Stage 1: Wait for __booted__ from engine-worker.html (5500ms)
        val bootDeadline = System.currentTimeMillis() + 5500L
        var booted = false
        while (System.currentTimeMillis() < bootDeadline) {
            val waitMs = (bootDeadline - System.currentTimeMillis()).coerceIn(1L, 250L)
            val line = pollLine(waitMs) ?: continue
            if (line.startsWith("__error__:")) break
            if (line == "__booted__") {
                booted = true
                break
            }
        }
        if (!booted) {
            bootFailures++
            if (bootFailures >= 3) permanentlyFailed = true
            destroy()
            return false
        }

        // Stage 2: Wait for uciok (4000ms)
        sendCommand("uci")
        val uciDeadline = System.currentTimeMillis() + 4000L
        var gotUciOk = false
        while (System.currentTimeMillis() < uciDeadline) {
            val waitMs = (uciDeadline - System.currentTimeMillis()).coerceIn(1L, 250L)
            val line = pollLine(waitMs) ?: continue
            if (line.startsWith("__error__:")) break
            if (line.trim() == "uciok") {
                gotUciOk = true
                break
            }
        }
        if (!gotUciOk) {
            bootFailures++
            if (bootFailures >= 3) permanentlyFailed = true
            destroy()
            return false
        }

        // Stage 3: Configure Hash and wait for readyok (3000ms)
        sendCommand("setoption name Hash value 16")
        sendCommand("isready")
        val readyDeadline = System.currentTimeMillis() + 3000L
        var gotReadyOk = false
        while (System.currentTimeMillis() < readyDeadline) {
            val waitMs = (readyDeadline - System.currentTimeMillis()).coerceIn(1L, 250L)
            val line = pollLine(waitMs) ?: continue
            if (line.startsWith("__error__:")) break
            if (line.trim() == "readyok") {
                gotReadyOk = true
                break
            }
        }
        if (!gotReadyOk) {
            bootFailures++
            if (bootFailures >= 3) permanentlyFailed = true
            destroy()
            return false
        }
        bootFailures = 0
        started = true
        return true
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun createWebViewInternal() {
        WebView.setWebContentsDebuggingEnabled(false)
        val wv = WebView(context.applicationContext)
        wv.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = false
            saveFormData = false
            @Suppress("DEPRECATION")
            savePassword = false
            cacheMode = WebSettings.LOAD_NO_CACHE
            allowFileAccess = false
            allowContentAccess = false
            @Suppress("DEPRECATION")
            allowFileAccessFromFileURLs = false
            @Suppress("DEPRECATION")
            allowUniversalAccessFromFileURLs = false
        }
        wv.addJavascriptInterface(object {
            @JavascriptInterface
            fun onUciLine(line: String?) {
                if (line != null) {
                    lineQueue.offer(line)
                }
            }

            @JavascriptInterface
            fun onEngineError(msg: String?) {
                if (msg != null) {
                    lineQueue.offer("__error__:$msg")
                }
            }
        }, "DuckEngineBridge")

        wv.webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?): Boolean {
                // Air-gapped Stockfish worker: block all external navigation
                return true
            }

            override fun shouldInterceptRequest(view: WebView?, request: WebResourceRequest?): WebResourceResponse? {
                val forbidden = WebResourceResponse(
                    "text/plain",
                    "UTF-8",
                    403,
                    "Forbidden",
                    emptyMap(),
                    ByteArrayInputStream(ByteArray(0))
                )
                val url = request?.url ?: return forbidden
                if (url.scheme != "https" || url.host != "duckchess.local") return forbidden
                val name = url.lastPathSegment ?: "engine-worker.html"
                val allowed = setOf("engine-worker.html", "stockfish.wasm.js", "stockfish.wasm", "stockfish.js")
                if (name !in allowed) return forbidden

                return try {
                    val stream = context.assets.open("engine/$name")
                    val mime = when {
                        name.endsWith(".html") -> "text/html"
                        name.endsWith(".wasm") -> "application/wasm"
                        else -> "application/javascript"
                    }
                    val encoding = if (name.endsWith(".wasm")) null else "UTF-8"
                    WebResourceResponse(
                        mime,
                        encoding,
                        200,
                        "OK",
                        mapOf("Access-Control-Allow-Origin" to "*"),
                        stream
                    )
                } catch (_: IOException) {
                    null
                }
            }

            override fun onRenderProcessGone(view: WebView?, detail: RenderProcessGoneDetail?): Boolean {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    started = false
                    webView = null
                    lineQueue.offer("__error__:renderer_gone")
                    try {
                        view?.destroy()
                    } catch (_: Throwable) {
                    }
                    return true
                }
                return super.onRenderProcessGone(view, detail)
            }
        }
        wv.loadUrl("https://duckchess.local/engine-worker.html")
        webView = wv
    }

    fun clearPendingLines() {
        lineQueue.clear()
    }

    fun sendCommand(cmd: String) {
        val quoted = JSONObject.quote(cmd)
        mainHandler.post {
            try {
                webView?.evaluateJavascript("window.sendUci && window.sendUci($quoted);", null)
            } catch (_: Throwable) {
            }
        }
    }

    fun pollLine(timeoutMs: Long): String? {
        return try {
            lineQueue.poll(timeoutMs, TimeUnit.MILLISECONDS)
        } catch (_: InterruptedException) {
            null
        }
    }

    fun destroy() {
        started = false
        val old = webView
        webView = null
        lineQueue.clear()
        if (old != null) {
            mainHandler.post {
                try {
                    old.loadUrl("about:blank")
                    old.destroy()
                } catch (_: Throwable) {
                }
            }
        }
    }
}
