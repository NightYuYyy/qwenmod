package me.rerere.rikkahub.browser

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Bitmap
import android.view.View
import android.view.ViewGroup
import android.webkit.CookieManager
import android.webkit.JsPromptResult
import android.webkit.JsResult
import android.webkit.RenderProcessGoneDetail
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebStorage
import android.webkit.WebView
import android.webkit.WebViewClient
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.delay
import kotlinx.coroutines.suspendCancellableCoroutine
import java.io.ByteArrayInputStream
import java.nio.charset.StandardCharsets
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.resume

internal sealed class NavigationOutcome {
    data class Loaded(val url: String) : NavigationOutcome()
    data class Blocked(val reason: String) : NavigationOutcome()
    data class Failed(val error: String) : NavigationOutcome()
}

internal interface OffscreenWebViewCallbacks {
    /**
     * Invoked on navigation / redirect (`WebViewClient.shouldOverrideUrlLoading`).
     * Returns `true` when navigation MUST be blocked.
     */
    fun onShouldOverrideUrlLoading(url: String): Boolean

    /**
     * Invoked on subresource and frame requests (`WebViewClient.shouldInterceptRequest`).
     * Returns [BrowserUrlCheckResult.Blocked] when the request MUST be blocked with HTTP 403,
     * or `null` when allowed.
     */
    fun onShouldInterceptRequest(url: String, isForMainFrame: Boolean): BrowserUrlCheckResult.Blocked?

    /**
     * Invoked when a modal JS dialog (`alert`, `confirm`, `prompt`, `beforeunload`) is intercepted
     * and auto-dismissed.
     */
    fun onJsDialog(dialog: CapturedJsDialog)
}

/**
 * Main-thread offscreen WebView session contract.
 *
 * All UI-bound methods are invoked on `mainDispatcher` by [OffscreenWebViewBrowserEngine].
 */
internal interface OffscreenWebViewSession {
    val currentUrl: String
    val currentTitle: String
    val isBroken: Boolean

    fun clearPendingNavigation()
    suspend fun navigate(url: String): NavigationOutcome
    suspend fun awaitPendingNavigationIfAny(settleDelayMillis: Long): NavigationOutcome?
    suspend fun evaluateJs(script: String): String?
    fun canGoBack(): Boolean
    suspend fun goBack(): NavigationOutcome
    suspend fun clearSessionData()

    // Explicit safe teardown primitives executed on the main thread in strict sequence
    fun stopLoading()
    fun loadAboutBlank()
    fun clearHistory()
    fun removeAllViews()
    fun destroy()
}

internal fun interface OffscreenWebViewSessionFactory {
    fun create(callbacks: OffscreenWebViewCallbacks): OffscreenWebViewSession
}

internal fun interface BrowserPersistentDataCleaner {
    suspend fun clearPersistentData()
}

internal class AndroidBrowserPersistentDataCleaner : BrowserPersistentDataCleaner {
    override suspend fun clearPersistentData() {
        runCatching {
            val cookieManager = CookieManager.getInstance()
            suspendCancellableCoroutine { cont ->
                cookieManager.removeAllCookies {
                    if (cont.isActive) cont.resume(Unit)
                }
            }
            cookieManager.flush()
        }
        runCatching {
            WebStorage.getInstance().deleteAllData()
        }
    }
}

/**
 * Production Android offscreen [WebView] factory.
 *
 * Uses `context.applicationContext` exclusively, never attaches the [WebView] to any Activity
 * Window or `WindowManager` (preventing foreground focus theft and UI jank), requires neither
 * Shizuku nor `MediaProjection`, applies hardened SSRF-safe [WebSettings], and auto-dismisses
 * modal JS dialogs.
 */
internal class AndroidOffscreenWebViewSessionFactory(
    context: Context,
    private val viewportWidthCss: Int = BrowserDefaults.DEFAULT_VIEWPORT_WIDTH,
    private val viewportHeightCss: Int = BrowserDefaults.DEFAULT_VIEWPORT_HEIGHT,
) : OffscreenWebViewSessionFactory {
    private val appContext: Context = context.applicationContext

    override fun create(callbacks: OffscreenWebViewCallbacks): OffscreenWebViewSession {
        return AndroidOffscreenWebViewSession(
            appContext = appContext,
            callbacks = callbacks,
            viewportWidthCss = viewportWidthCss,
            viewportHeightCss = viewportHeightCss,
        )
    }
}

@SuppressLint("SetJavaScriptEnabled")
private class AndroidOffscreenWebViewSession(
    appContext: Context,
    private val callbacks: OffscreenWebViewCallbacks,
    viewportWidthCss: Int,
    viewportHeightCss: Int,
) : OffscreenWebViewSession {
    private val webView = WebView(appContext)
    private val broken = AtomicBoolean(false)
    private val destroyed = AtomicBoolean(false)

    @Volatile
    private var activeNavigation: CompletableDeferred<NavigationOutcome>? = null

    @Volatile
    private var lastObservedUrl: String = ""

    @Volatile
    private var lastObservedTitle: String = ""

    override val currentUrl: String
        get() = if (destroyed.get()) "" else (webView.url ?: lastObservedUrl)

    override val currentTitle: String
        get() = if (destroyed.get()) "" else (webView.title ?: lastObservedTitle)

    override val isBroken: Boolean
        get() = broken.get() || destroyed.get()

    init {
        configureOffscreenViewport(viewportWidthCss, viewportHeightCss)
        configureHardenedSettings()
        configureClients()
    }

    private fun configureOffscreenViewport(cssWidth: Int, cssHeight: Int) {
        val density = webView.resources.displayMetrics.density.coerceAtLeast(1f)
        val widthPx = (cssWidth * density).toInt().coerceAtLeast(1)
        val heightPx = (cssHeight * density).toInt().coerceAtLeast(1)
        webView.setLayerType(View.LAYER_TYPE_SOFTWARE, null)
        webView.measure(
            View.MeasureSpec.makeMeasureSpec(widthPx, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(heightPx, View.MeasureSpec.EXACTLY),
        )
        webView.layout(0, 0, widthPx, heightPx)
    }

    private fun configureHardenedSettings() {
        webView.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            databaseEnabled = false
            allowFileAccess = false
            allowContentAccess = false
            javaScriptCanOpenWindowsAutomatically = false
            @Suppress("DEPRECATION")
            allowFileAccessFromFileURLs = false
            @Suppress("DEPRECATION")
            allowUniversalAccessFromFileURLs = false
            setSupportMultipleWindows(false)
            setGeolocationEnabled(false)
            mediaPlaybackRequiresUserGesture = true
            @Suppress("DEPRECATION")
            saveFormData = false
            @Suppress("DEPRECATION")
            savePassword = false
            builtInZoomControls = false
            displayZoomControls = false
            loadWithOverviewMode = true
            useWideViewPort = true
            mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
            cacheMode = WebSettings.LOAD_DEFAULT
        }
        runCatching {
            val cm = CookieManager.getInstance()
            cm.setAcceptCookie(true)
            cm.setAcceptThirdPartyCookies(webView, false)
        }
    }

    private fun configureClients() {
        webView.webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(
                view: WebView,
                request: WebResourceRequest,
            ): Boolean {
                val targetUrl = request.url?.toString().orEmpty()
                val shouldBlock = callbacks.onShouldOverrideUrlLoading(targetUrl)
                if (shouldBlock) {
                    if (request.isForMainFrame) {
                        runCatching { view.stopLoading() }
                        completeActiveNavigation(
                            NavigationOutcome.Blocked("Navigation blocked by URL policy: $targetUrl"),
                        )
                    }
                    return true
                }
                if (request.isForMainFrame) {
                    ensurePendingNavigation()
                }
                return false
            }

            @Deprecated("Deprecated in Java")
            override fun shouldOverrideUrlLoading(view: WebView, url: String?): Boolean {
                val targetUrl = url.orEmpty()
                val shouldBlock = callbacks.onShouldOverrideUrlLoading(targetUrl)
                if (shouldBlock) {
                    runCatching { view.stopLoading() }
                    completeActiveNavigation(
                        NavigationOutcome.Blocked("Navigation blocked by URL policy: $targetUrl"),
                    )
                    return true
                }
                ensurePendingNavigation()
                return false
            }

            override fun shouldInterceptRequest(
                view: WebView,
                request: WebResourceRequest,
            ): WebResourceResponse? {
                val targetUrl = request.url?.toString().orEmpty()
                val blocked = callbacks.onShouldInterceptRequest(targetUrl, request.isForMainFrame)
                if (blocked != null) {
                    if (request.isForMainFrame) {
                        completeActiveNavigation(NavigationOutcome.Blocked(blocked.reason))
                    }
                    return blockedResponse()
                }
                return null
            }

            override fun onPageStarted(view: WebView, url: String?, favicon: Bitmap?) {
                if (!url.isNullOrBlank() && url != "about:blank") {
                    lastObservedUrl = url
                    ensurePendingNavigation()
                }
            }

            override fun onPageFinished(view: WebView, url: String?) {
                if (!url.isNullOrBlank()) {
                    lastObservedUrl = url
                }
                view.title?.let { lastObservedTitle = it }
                completeActiveNavigation(NavigationOutcome.Loaded(url ?: lastObservedUrl))
            }

            override fun onReceivedError(
                view: WebView,
                request: WebResourceRequest,
                error: WebResourceError,
            ) {
                if (request.isForMainFrame) {
                    val desc = error.description?.toString()?.takeIf { it.isNotBlank() }
                        ?: "errorCode=${error.errorCode}"
                    completeActiveNavigation(
                        NavigationOutcome.Failed("Failed to load ${request.url}: $desc"),
                    )
                }
            }

            override fun onRenderProcessGone(
                view: WebView,
                detail: RenderProcessGoneDetail,
            ): Boolean {
                broken.set(true)
                completeActiveNavigation(
                    NavigationOutcome.Failed("WebView renderer process terminated unexpectedly"),
                )
                return true
            }
        }

        webView.webChromeClient = object : WebChromeClient() {
            override fun onReceivedTitle(view: WebView, title: String?) {
                if (!title.isNullOrBlank()) {
                    lastObservedTitle = title
                }
            }

            override fun onJsAlert(
                view: WebView?,
                url: String?,
                message: String?,
                result: JsResult?,
            ): Boolean {
                callbacks.onJsDialog(CapturedJsDialog("alert", message.orEmpty(), url))
                result?.cancel()
                return true
            }

            override fun onJsConfirm(
                view: WebView?,
                url: String?,
                message: String?,
                result: JsResult?,
            ): Boolean {
                callbacks.onJsDialog(CapturedJsDialog("confirm", message.orEmpty(), url))
                result?.cancel()
                return true
            }

            override fun onJsPrompt(
                view: WebView?,
                url: String?,
                message: String?,
                defaultValue: String?,
                result: JsPromptResult?,
            ): Boolean {
                callbacks.onJsDialog(CapturedJsDialog("prompt", message.orEmpty(), url))
                result?.cancel()
                return true
            }

            override fun onJsBeforeUnload(
                view: WebView?,
                url: String?,
                message: String?,
                result: JsResult?,
            ): Boolean {
                callbacks.onJsDialog(CapturedJsDialog("beforeunload", message.orEmpty(), url))
                result?.confirm()
                return true
            }
        }
    }

    private fun startFreshNavigation(): CompletableDeferred<NavigationOutcome> {
        val deferred = CompletableDeferred<NavigationOutcome>()
        activeNavigation = deferred
        return deferred
    }

    private fun ensurePendingNavigation(): CompletableDeferred<NavigationOutcome> {
        val current = activeNavigation
        if (current != null && !current.isCompleted) return current
        return startFreshNavigation()
    }

    private fun completeActiveNavigation(outcome: NavigationOutcome) {
        // The engine tracks blocked interactions even if the WebView never starts a load.
        activeNavigation?.complete(outcome)
    }

    override fun clearPendingNavigation() {
        activeNavigation?.cancel()
        activeNavigation = null
    }

    override suspend fun navigate(url: String): NavigationOutcome {
        if (isBroken) return NavigationOutcome.Failed("WebView session is no longer valid")
        val deferred = startFreshNavigation()
        lastObservedUrl = url
        webView.loadUrl(url)
        val outcome = try {
            deferred.await()
        } finally {
            if (activeNavigation === deferred) {
                activeNavigation = null
            }
        }
        if (outcome is NavigationOutcome.Loaded) {
            awaitDomReadyBounded()
        }
        return outcome
    }

    override suspend fun awaitPendingNavigationIfAny(settleDelayMillis: Long): NavigationOutcome? {
        if (settleDelayMillis > 0) {
            delay(settleDelayMillis)
        }
        val pending = activeNavigation ?: return null
        val outcome = try {
            pending.await()
        } finally {
            if (activeNavigation === pending) {
                activeNavigation = null
            }
        }
        if (outcome is NavigationOutcome.Loaded) {
            awaitDomReadyBounded()
        }
        return outcome
    }

    private suspend fun awaitDomReadyBounded() {
        repeat(20) {
            val state = evaluateJs(BrowserScripts.readyStateScript())
            if (state == "complete" || state == "interactive") return
            delay(50)
        }
    }

    override suspend fun evaluateJs(script: String): String? {
        if (isBroken) return null
        return suspendCancellableCoroutine { cont ->
            webView.evaluateJavascript(script) { rawResult ->
                if (cont.isActive) {
                    cont.resume(BrowserScripts.decodeEvaluateJavascriptResult(rawResult))
                }
            }
        }
    }

    override fun canGoBack(): Boolean = !isBroken && webView.canGoBack()

    override suspend fun goBack(): NavigationOutcome {
        if (isBroken) return NavigationOutcome.Failed("WebView session is no longer valid")
        if (!webView.canGoBack()) {
            return NavigationOutcome.Failed("Cannot go back: no previous page in browser history")
        }
        val deferred = startFreshNavigation()
        webView.goBack()
        val outcome = try {
            deferred.await()
        } finally {
            if (activeNavigation === deferred) {
                activeNavigation = null
            }
        }
        if (outcome is NavigationOutcome.Loaded) {
            awaitDomReadyBounded()
        }
        return outcome
    }

    override suspend fun clearSessionData() {
        if (destroyed.get()) return
        runCatching {
            evaluateJs("try{localStorage.clear();sessionStorage.clear();}catch(_){}")
        }
        webView.stopLoading()
        webView.loadUrl("about:blank")
        webView.clearCache(true)
        webView.clearHistory()
        webView.clearFormData()
        lastObservedUrl = "about:blank"
        lastObservedTitle = ""
        clearPendingNavigation()
    }

    override fun stopLoading() {
        if (destroyed.get()) return
        clearPendingNavigation()
        runCatching { webView.stopLoading() }
    }

    override fun loadAboutBlank() {
        if (destroyed.get()) return
        runCatching { webView.loadUrl("about:blank") }
    }

    override fun clearHistory() {
        if (destroyed.get()) return
        runCatching { webView.clearHistory() }
    }

    override fun removeAllViews() {
        if (destroyed.get()) return
        runCatching {
            webView.removeAllViews()
            (webView.parent as? ViewGroup)?.removeView(webView)
        }
    }

    override fun destroy() {
        if (!destroyed.compareAndSet(false, true)) return
        clearPendingNavigation()
        runCatching {
            webView.webChromeClient = null
            webView.webViewClient = WebViewClient()
            webView.destroy()
        }
    }

    companion object {
        private fun blockedResponse(): WebResourceResponse = WebResourceResponse(
            "text/plain",
            StandardCharsets.UTF_8.name(),
            403,
            "Blocked by URL policy",
            mapOf("Cache-Control" to "no-store"),
            ByteArrayInputStream(ByteArray(0)),
        )
    }
}
