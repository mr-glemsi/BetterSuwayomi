package suwayomi.tachidesk.global.impl

import eu.kanade.tachiyomi.network.ClearanceAgents
import eu.kanade.tachiyomi.network.NetworkHelper
import eu.kanade.tachiyomi.network.interceptor.CloudflareInterceptor
import suwayomi.tachidesk.server.serverConfig
import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelChildren
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.encodeToJsonElement
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import okhttp3.Cookie
import okhttp3.HttpUrl
import org.cef.CefClient
import org.cef.CefSettings
import org.cef.browser.CefBrowser
import org.cef.browser.CefFrame
import org.cef.browser.CefRendering
import org.cef.callback.CefJSDialogCallback
import org.cef.handler.CefDisplayHandlerAdapter
import org.cef.handler.CefJSDialogHandler
import org.cef.handler.CefJSDialogHandlerAdapter
import org.cef.handler.CefLifeSpanHandlerAdapter
import org.cef.handler.CefLoadHandler
import org.cef.handler.CefLoadHandlerAdapter
import org.cef.handler.CefRenderHandlerAdapter
import org.cef.handler.CefRequestHandlerAdapter
import org.cef.handler.CefResourceRequestHandler
import org.cef.handler.CefResourceRequestHandlerAdapter
import org.cef.input.CefTouchEvent
import org.cef.misc.BoolRef
import org.cef.network.CefCookie
import org.cef.network.CefCookieManager
import org.cef.network.CefRequest
import uy.kohesive.injekt.injectLazy
import xyz.nulldev.androidcompat.webkit.CefHelper
import xyz.nulldev.androidcompat.webkit.KcefWebSettings
import xyz.nulldev.androidcompat.webkit.dispose
import xyz.nulldev.androidcompat.webkit.evaluateJavaScript
import xyz.nulldev.androidcompat.webkit.evaluateJavaScriptDecoded
import java.awt.Component
import java.awt.HeadlessException
import java.awt.Rectangle
import java.awt.Toolkit
import java.awt.datatransfer.DataFlavor
import java.awt.event.InputEvent
import java.awt.event.KeyEvent
import java.awt.event.MouseEvent
import java.awt.event.MouseWheelEvent
import java.awt.image.BufferedImage
import java.awt.image.DataBufferInt
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Collections
import java.util.Date
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import javax.imageio.IIOImage
import javax.imageio.ImageIO
import javax.imageio.ImageWriteParam
import javax.imageio.stream.MemoryCacheImageOutputStream
import javax.swing.JPanel
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.TimeSource

private val FRAME_INTERVAL = 50.milliseconds
private const val JPEG_QUALITY = 0.8f

class KcefWebView {
    private val logger = KotlinLogging.logger {}
    private val renderHandler = RenderHandler()
    private val frameScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val frameRequests = Channel<Unit>(Channel.CONFLATED)
    private val kcefClient: CefClient
    private val browser: CefBrowser
    private val initLock = Any()
    private var width = 1000
    private var height = 1000
    private var initialized = false
    private var initialUrl: String? = null
    private val sessionDisabledHosts = ConcurrentHashMap.newKeySet<String>()

    @Volatile
    private var currentUrl: String = ""

    @Volatile
    private var currentHost: String = ""

    @Volatile
    private var webViewUserAgent: String? = null
    private val blockedCount = AtomicInteger(0)

    @Volatile
    private var antiAdblockDetected = false

    @Volatile
    private var adBlockCheckJob: Job? = null

    @Volatile
    private var cosmeticRetryJob: Job? = null

    companion object {
        private val networkHelper: NetworkHelper by injectLazy()

        fun Cookie.toCefCookie(): CefCookie {
            val cookie = this
            return CefCookie(
                cookie.name,
                cookie.value,
                if (cookie.hostOnly) {
                    cookie.domain
                } else {
                    "." + cookie.domain
                },
                cookie.path,
                cookie.secure,
                cookie.httpOnly,
                Date(),
                null,
                cookie.expiresAt < 253402300799999L, // okhttp3.internal.http.MAX_DATE
                Date(cookie.expiresAt),
            )
        }

        internal fun syncFlushedCookies(
            cookies: List<Cookie>,
            activeHost: String,
            userAgent: String,
            synchronous: Boolean,
            networkHelper: NetworkHelper = this.networkHelper,
            solvedAtMs: Long = System.currentTimeMillis(),
        ) {
            val previousClearance =
                networkHelper.cookieStore
                    .getStoredCookies()
                    .filter { cookie -> cookie.name in CloudflareInterceptor.COOKIE_NAMES }
                    .associate { cookie -> ClearanceAgents.normalizeDomain(cookie.domain) to cookie.value }
            val updatedClearance =
                cookies.filter { cookie ->
                    cookie.name in CloudflareInterceptor.COOKIE_NAMES &&
                        cookie.value.isNotBlank() &&
                        previousClearance[ClearanceAgents.normalizeDomain(cookie.domain)] != cookie.value
                }
            if (updatedClearance.isNotEmpty()) {
                val normalizedActiveHost = ClearanceAgents.normalizeDomain(activeHost)
                updatedClearance.forEach { cookie ->
                    val normCookieDomain = ClearanceAgents.normalizeDomain(cookie.domain)
                    networkHelper.clearanceAgents.record(normCookieDomain, userAgent, solvedAtMs)
                    KcefCloudflareSolver.markSolved(normCookieDomain, solvedAtMs)
                    if (normalizedActiveHost.isNotEmpty() &&
                        (
                            normalizedActiveHost == normCookieDomain ||
                                normalizedActiveHost.endsWith(".$normCookieDomain") ||
                                (normCookieDomain.startsWith("www.") && normalizedActiveHost == normCookieDomain.removePrefix("www."))
                        )
                    ) {
                        networkHelper.clearanceAgents.record(normalizedActiveHost, userAgent, solvedAtMs)
                        KcefCloudflareSolver.markSolved(normalizedActiveHost, solvedAtMs)
                    }
                }
            }
            networkHelper.cookieStore.addAllBatch(cookies, synchronous = synchronous || updatedClearance.isNotEmpty())
        }
    }

    @Serializable
    sealed class Event

    @Serializable
    @SerialName("consoleMessage")
    private data class ConsoleEvent(
        val severity: Int,
        val message: String,
        val source: String,
        val line: Int,
    ) : Event()

    @Serializable
    @SerialName("addressChange")
    private data class AddressEvent(
        val url: String,
        val title: String,
    ) : Event()

    @Serializable
    @SerialName("statusChange")
    private data class StatusEvent(
        val message: String,
    ) : Event()

    @Serializable
    @SerialName("load")
    private data class LoadEvent(
        val url: String,
        val title: String,
        val status: Int = 0,
        val error: String? = null,
    ) : Event()

    @Serializable
    @SerialName("copy")
    private data class CopyEvent(
        val content: String,
    ) : Event()

    @Serializable
    @SerialName("adBlockState")
    private data class AdBlockStateEvent(
        val host: String,
        val enabled: Boolean,
        val permanentDisabled: Boolean,
        val blockedCount: Int,
        val antiAdblockDetected: Boolean,
    ) : Event()

    private inner class LifeSpanHandler : CefLifeSpanHandlerAdapter() {
        override fun onBeforePopup(
            browser: CefBrowser?,
            frame: CefFrame?,
            targetUrl: String?,
            targetFrameName: String?,
        ): Boolean {
            logger.debug { "Blocked WebView popup: $targetUrl" }
            if (currentHost.isNotEmpty()) {
                blockedCount.incrementAndGet()
                notifyAdBlockState()
            }
            return true
        }

        override fun onAfterCreated(browser: CefBrowser) {
            if (synchronized(initLock) { initialized }) {
                return
            }
            val finishInit = {
                val urlToLoad =
                    synchronized(initLock) {
                        initialized = true
                        initialUrl.also { initialUrl = null }
                    }
                urlToLoad?.let {
                    logger.info { "Late-load URL $it" }
                    browser.loadURL(it)
                }
            }
            browser.devToolsClient.executeDevToolsMethod("Browser.getVersion", "{}").whenComplete { res, ex ->
                if (ex != null || res.isNullOrBlank()) {
                    logger.warn(ex) { "Failed to query browser version for User-Agent sync" }
                    finishInit()
                } else {
                    try {
                        val rawUa =
                            Json
                                .parseToJsonElement(res)
                                .jsonObject["userAgent"]
                                ?.jsonPrimitive
                                ?.content
                        if (!rawUa.isNullOrBlank()) {
                            val realUa = rawUa.replace("HeadlessChrome/", "Chrome/")
                            webViewUserAgent = realUa
                            logger.info { "Syncing Chromium User-Agent: $realUa" }
                            networkHelper.setUserAgent(realUa)
                            if (rawUa != realUa) {
                                val overrideArgs =
                                    buildJsonObject {
                                        put("userAgent", realUa)
                                        KcefWebSettings.navigatorPlatformFor(realUa)?.let { put("platform", it) }
                                        KcefWebSettings.buildUserAgentMetadata(realUa)?.let {
                                            put("userAgentMetadata", Json.encodeToJsonElement(it))
                                        }
                                    }
                                browser.devToolsClient
                                    .executeDevToolsMethod(
                                        "Emulation.setUserAgentOverride",
                                        overrideArgs.toString(),
                                    ).whenComplete { _, overrideEx ->
                                        if (overrideEx != null) {
                                            logger.warn(overrideEx) { "Failed to override WebView User-Agent" }
                                        }
                                        finishInit()
                                    }
                                return@whenComplete
                            }
                        }
                    } catch (e: Exception) {
                        logger.warn(e) { "Failed to parse Browser.getVersion response" }
                    }
                    finishInit()
                }
            }
        }
    }

    private inner class DisplayHandler : CefDisplayHandlerAdapter() {
        override fun onConsoleMessage(
            browser: CefBrowser,
            level: CefSettings.LogSeverity,
            message: String,
            source: String,
            line: Int,
        ): Boolean {
            WebView.notifyAllClients(
                Json.encodeToString<Event>(
                    ConsoleEvent(level.ordinal, message, source, line),
                ),
            )
            logger.trace { "$source:$line: $message" }
            return true
        }

        override fun onAddressChange(
            browser: CefBrowser,
            frame: CefFrame,
            url: String,
        ) {
            if (!frame.isMain) return
            updateCurrentPage(url, forceReset = false)
            this@KcefWebView.browser.evaluateJavaScriptDecoded("document.title") {
                WebView.notifyAllClients(
                    Json.encodeToString<Event>(
                        AddressEvent(url, it ?: ""),
                    ),
                )
            }
            flush()
        }

        override fun onStatusMessage(
            browser: CefBrowser,
            value: String,
        ) {
            WebView.notifyAllClients(
                Json.encodeToString<Event>(
                    StatusEvent(value),
                ),
            )
        }
    }

    private inner class LoadHandler : CefLoadHandlerAdapter() {
        override fun onLoadEnd(
            browser: CefBrowser,
            frame: CefFrame,
            httpStatusCode: Int,
        ) {
            logger.trace { "Load event: ${frame.name} - ${frame.url}" }
            if (httpStatusCode > 0 && frame.isMain) {
                updateCurrentPage(frame.url, forceReset = false)
                handleLoad(frame.url, httpStatusCode)
                if (httpStatusCode in 200..399) {
                    if (isAdBlockEnabled(currentHost) && !WebViewAdBlocker.isChallengeUrl(frame.url)) {
                        injectCosmeticCss()
                        scheduleCosmeticRetry()
                    }
                    scheduleAntiAdblockCheck()
                }
            }
            flush()
        }

        override fun onLoadError(
            browser: CefBrowser,
            frame: CefFrame,
            errorCode: CefLoadHandler.ErrorCode,
            errorText: String,
            failedUrl: String,
        ) {
            if (frame.isMain) handleLoad(failedUrl, 0, errorText)
        }
    }

    private inner class ResourceRequestHandler : CefResourceRequestHandlerAdapter() {
        override fun onBeforeResourceLoad(
            browser: CefBrowser?,
            frame: CefFrame?,
            request: CefRequest?,
        ): Boolean {
            val req = request ?: return false
            val url = req.url ?: return false
            val pageUrl = currentUrl.ifBlank { frame?.url }
            val resourceType = req.resourceType
            val isMainDocument =
                resourceType == CefRequest.ResourceType.RT_MAIN_FRAME ||
                    resourceType == CefRequest.ResourceType.RT_NAVIGATION_PRELOAD_MAIN_FRAME
            if (WebViewAdBlocker.shouldBlockResource(url, pageUrl, isMainDocument, sessionDisabledHosts)) {
                blockedCount.incrementAndGet()
                notifyAdBlockState()
                return true
            }
            return false
        }
    }

    private inner class RequestHandler : CefRequestHandlerAdapter() {
        private val resourceHandler = ResourceRequestHandler()

        override fun getResourceRequestHandler(
            browser: CefBrowser?,
            frame: CefFrame?,
            request: CefRequest?,
            isNavigation: Boolean,
            isDownload: Boolean,
            requestInitiator: String?,
            disableDefaultHandling: BoolRef?,
        ): CefResourceRequestHandler? {
            val resourceType = request?.resourceType
            if (isNavigation &&
                (resourceType == CefRequest.ResourceType.RT_MAIN_FRAME ||
                    resourceType == CefRequest.ResourceType.RT_NAVIGATION_PRELOAD_MAIN_FRAME)
            ) {
                return null
            }
            return resourceHandler
        }
    }

    private inner class JSDialogHandler : CefJSDialogHandlerAdapter() {
        override fun onJSDialog(
            browser: CefBrowser?,
            originUrl: String?,
            dialogType: CefJSDialogHandler.JSDialogType?,
            messageText: String?,
            defaultPromptText: String?,
            callback: CefJSDialogCallback?,
            suppressMessage: BoolRef?,
        ): Boolean {
            logger.debug { "Blocked WebView JS dialog ($dialogType) from $originUrl: $messageText" }
            suppressMessage?.set(true)
            callback?.Continue(false, "")
            if (currentHost.isNotEmpty()) {
                blockedCount.incrementAndGet()
                notifyAdBlockState()
            }
            return true
        }

        override fun onBeforeUnloadDialog(
            browser: CefBrowser?,
            messageText: String?,
            isReload: Boolean,
            callback: CefJSDialogCallback?,
        ): Boolean {
            logger.debug { "Auto-accepted WebView beforeunload dialog: $messageText" }
            callback?.Continue(true, "")
            return true
        }
    }

    // Loosely based on
    // https://github.com/JetBrains/jcef/blob/main/java/org/cef/browser/CefBrowserOsr.java
    private inner class RenderHandler : CefRenderHandlerAdapter() {
        private val lock = Any()
        private val encodeLock = Any()
        private var disposed = false
        private var pixels = IntArray(0)
        private var pixelsWidth = 0
        private var pixelsHeight = 0
        private var hasNewPixels = false
        private var image: BufferedImage? = null
        private val encodeBuffer = ByteArrayOutputStream(65536)
        private val jpegWriter = ImageIO.getImageWritersByFormatName("jpeg").next()
        private val jpegParams =
            jpegWriter.defaultWriteParam.apply {
                compressionMode = ImageWriteParam.MODE_EXPLICIT
                compressionQuality = JPEG_QUALITY
            }

        override fun getViewRect(browser: CefBrowser): Rectangle = Rectangle(0, 0, width, height)

        override fun onPaint(
            browser: CefBrowser,
            popup: Boolean,
            dirtyRects: Array<Rectangle>,
            buffer: ByteBuffer,
            width: Int,
            height: Int,
        ) {
            if (width <= 0 || height <= 0) return
            synchronized(lock) {
                if (disposed) return
                if (pixels.size != width * height) {
                    pixels = IntArray(width * height)
                }
                buffer.order(ByteOrder.LITTLE_ENDIAN).asIntBuffer().get(pixels)
                pixelsWidth = width
                pixelsHeight = height
                hasNewPixels = true
            }
            frameRequests.trySend(Unit)
        }

        // Paints that arrive while a frame is being encoded or sent are coalesced, only the latest one is sent
        fun sendFrame() {
            val bytes =
                synchronized(encodeLock) {
                    val frame =
                        synchronized(lock) {
                            if (disposed || !hasNewPixels) return
                            if (!WebView.canSendFrame) {
                                // the client hasn't received the previous frames yet, retry with the newest pixels later
                                frameRequests.trySend(Unit)
                                return
                            }
                            hasNewPixels = false
                            val current =
                                image?.takeIf { it.width == pixelsWidth && it.height == pixelsHeight }
                                    ?: BufferedImage(pixelsWidth, pixelsHeight, BufferedImage.TYPE_INT_RGB).also { image = it }
                            pixels.copyInto((current.raster.dataBuffer as DataBufferInt).data)
                            current
                        }

                    // JPEG has no transparency: blend transparent areas onto white, like a browser shows a page without background.
                    // CEF's pixels are premultiplied, so blending onto white is color + (255 - alpha).
                    val data = (frame.raster.dataBuffer as DataBufferInt).data
                    for (i in data.indices) {
                        val pixel = data[i]
                        val inverseAlpha = 255 - (pixel ushr 24)
                        if (inverseAlpha != 0) {
                            val red = ((pixel shr 16) and 0xFF) + inverseAlpha
                            val green = ((pixel shr 8) and 0xFF) + inverseAlpha
                            val blue = (pixel and 0xFF) + inverseAlpha
                            data[i] = (red shl 16) or (green shl 8) or blue
                        }
                    }

                    encodeBuffer.reset()
                    MemoryCacheImageOutputStream(encodeBuffer).use {
                        jpegWriter.output = it
                        try {
                            jpegWriter.write(null, IIOImage(frame, null, null), jpegParams)
                        } finally {
                            jpegWriter.output = null
                        }
                    }
                    encodeBuffer.toByteArray()
                }
            WebView.sendFrame(bytes, this@KcefWebView)
        }

        fun dispose() {
            synchronized(encodeLock) {
                synchronized(lock) {
                    if (disposed) return
                    disposed = true
                    hasNewPixels = false
                    pixels = IntArray(0)
                    pixelsWidth = 0
                    pixelsHeight = 0
                    image = null
                }
                encodeBuffer.reset()
                jpegWriter.output = null
                jpegWriter.dispose()
            }
        }
    }

    init {
        kcefClient =
            runBlocking {
                CefHelper.createClient().apply {
                    addLifeSpanHandler(LifeSpanHandler())
                    addDisplayHandler(DisplayHandler())
                    addLoadHandler(LoadHandler())
                    addRequestHandler(RequestHandler())
                    addJSDialogHandler(JSDialogHandler())
                }
            }

        logger.debug { "Start loading cookies" }
        val syncClearanceToCef = serverConfig.flareSolverrEnabled.value
        CefHelper.getGlobalCookieManager().apply {
            val cookies = networkHelper.cookieStore.getStoredCookies()
            for (cookie in cookies) {
                if (!syncClearanceToCef && cookie.name in CloudflareInterceptor.COOKIE_NAMES) {
                    continue
                }
                try {
                    if (!setCookie(
                            "https://" + cookie.domain,
                            cookie.toCefCookie(),
                        )
                    ) {
                        throw Exception()
                    }
                } catch (e: Exception) {
                    logger.warn(e) { "Loading cookie ${cookie.name} failed" }
                }
            }
        }

        logger.debug { "Creating browser" }
        browser =
            kcefClient
                .createBrowser(
                    "about:blank",
                    CefRendering.CefRenderingWithHandler(renderHandler, JPanel()),
                    false,
                    // NOTE: with a context, we don't seem to be getting any cookies
                ).apply {
                    // NOTE: Without this, we don't seem to be receiving any events
                    createImmediately()
                }

        frameScope.launch {
            for (request in frameRequests) {
                val started = TimeSource.Monotonic.markNow()
                try {
                    renderHandler.sendFrame()
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    logger.warn(e) { "Failed to send WebView frame" }
                }
                delay(FRAME_INTERVAL - started.elapsedNow())
            }
        }
    }

    fun destroy() {
        adBlockCheckJob?.cancel()
        adBlockCheckJob = null
        cosmeticRetryJob?.cancel()
        cosmeticRetryJob = null
        sessionDisabledHosts.clear()
        frameScope.coroutineContext.cancelChildren()
        flush(wait = true)
        renderHandler.dispose()
        browser.dispose()
        kcefClient.dispose()
    }

    fun loadUrl(url: String) {
        updateCurrentPage(url, forceReset = true)
        val shouldLoadNow =
            synchronized(initLock) {
                if (initialized) {
                    true
                } else {
                    initialUrl = url
                    false
                }
            }
        if (shouldLoadNow) {
            browser.loadURL(url)
        }
    }

    private fun isAdBlockEnabled(host: String): Boolean =
        host.isNotEmpty() && host !in sessionDisabledHosts && !WebViewAdBlocker.isPermanentlyDisabled(host)

    private fun notifyAdBlockState() {
        val host = currentHost
        val permanentDisabled = host.isNotEmpty() && WebViewAdBlocker.isPermanentlyDisabled(host)
        val enabled = host.isNotEmpty() && host !in sessionDisabledHosts && !permanentDisabled
        WebView.notifyAllClients(
            Json.encodeToString<Event>(
                AdBlockStateEvent(
                    host = host,
                    enabled = enabled,
                    permanentDisabled = permanentDisabled,
                    blockedCount = blockedCount.get(),
                    antiAdblockDetected = antiAdblockDetected,
                ),
            ),
        )
    }

    private fun updateCurrentPage(
        url: String,
        forceReset: Boolean,
    ) {
        if (url.isBlank() || url == "about:blank") return
        val prevUrl = currentUrl
        val prevHost = currentHost
        val nextHost = WebViewAdBlocker.normalizeHost(url)
        currentUrl = url

        if (forceReset || nextHost != prevHost) {
            currentHost = nextHost
            blockedCount.set(0)
            antiAdblockDetected = false
            adBlockCheckJob?.cancel()
            adBlockCheckJob = null
            cosmeticRetryJob?.cancel()
            cosmeticRetryJob = null
            notifyAdBlockState()
        } else if (prevUrl != url && antiAdblockDetected) {
            antiAdblockDetected = false
            adBlockCheckJob?.cancel()
            adBlockCheckJob = null
            cosmeticRetryJob?.cancel()
            cosmeticRetryJob = null
            notifyAdBlockState()
        }
    }

    private fun injectCosmeticCss() {
        val cssJson = JsonPrimitive(WebViewAdBlocker.COSMETIC_HIDE_CSS).toString()
        val script =
            """
            (function(){
              var t = (document.title || '').toLowerCase();
              if (!document.head || t.indexOf('just a moment') >= 0 || t.indexOf('attention required') >= 0 || t.indexOf('bir dakika') >= 0) return;
              if (!document.getElementById('bs-adblock-style')) {
                var s = document.createElement('style');
                s.id = 'bs-adblock-style';
                s.textContent = $cssJson;
                document.head.appendChild(s);
              }
              var adRe = /\b(?:undress|faceswap|stripchat|chaturbate|bongacams|crakrevenue|exoclick|juicyads|magsrv|realsrv|tsyndicate|strpst|rmhfrtnd|bngpt|jerkmate|1xbet|mostbet|pin-up)\b/i;
              var links = document.querySelectorAll('a[target="_blank"]:not([data-bs-hidden])');
              for (var i = 0; i < links.length; i++) {
                var a = links[i];
                var img = a.querySelector('img');
                var hay = (a.getAttribute('href') || '') + ' ' + (a.innerText || '') + ' ' + (img ? ((img.getAttribute('alt') || '') + ' ' + (img.getAttribute('src') || '')) : '');
                if (!adRe.test(hay)) continue;
                a.setAttribute('data-bs-hidden', '1');
                a.style.setProperty('display', 'none', 'important');
                var p = a.parentElement;
                if (p && p !== document.body && p !== document.documentElement && p.querySelectorAll('a').length === 1 && (p.innerText || '').trim().length < 180) {
                  p.style.setProperty('display', 'none', 'important');
                }
              }
            })();
            """.trimIndent()
        browser.evaluateJavaScript(script) {}
    }

    private fun scheduleCosmeticRetry() {
        val hostSnapshot = currentHost
        if (!isAdBlockEnabled(hostSnapshot)) return
        cosmeticRetryJob?.cancel()
        cosmeticRetryJob =
            frameScope.launch {
                delay(900L)
                if (currentHost == hostSnapshot &&
                    isAdBlockEnabled(hostSnapshot) &&
                    !WebViewAdBlocker.isChallengeUrl(currentUrl)
                ) {
                    injectCosmeticCss()
                }
            }
    }

    private suspend fun readVisiblePageText(): String? {
        val deferred = CompletableDeferred<String?>()
        browser.evaluateJavaScriptDecoded(
            "(document.body && document.body.innerText ? document.body.innerText.slice(0, 6000) : '')",
        ) { result ->
            deferred.complete(result)
        }
        return withTimeoutOrNull(2000L) { deferred.await() }
    }

    private fun scheduleAntiAdblockCheck() {
        val hostSnapshot = currentHost
        if (!isAdBlockEnabled(hostSnapshot)) return
        adBlockCheckJob?.cancel()
        adBlockCheckJob =
            frameScope.launch {
                for (waitMs in longArrayOf(350L, 1200L)) {
                    delay(waitMs)
                    if (antiAdblockDetected || currentHost != hostSnapshot || !isAdBlockEnabled(hostSnapshot)) {
                        return@launch
                    }
                    if (blockedCount.get() <= 0) {
                        continue
                    }
                    val text = readVisiblePageText() ?: continue
                    if (currentHost == hostSnapshot &&
                        isAdBlockEnabled(hostSnapshot) &&
                        WebViewAdBlocker.detectAntiAdblockNotice(text)
                    ) {
                        antiAdblockDetected = true
                        notifyAdBlockState()
                        return@launch
                    }
                }
            }
    }

    fun setAdBlockForCurrentHost(
        enabled: Boolean,
        permanent: Boolean,
    ) {
        val host = currentHost
        if (host.isEmpty()) return
        if (enabled) {
            sessionDisabledHosts.remove(host)
            WebViewAdBlocker.setPermanentlyDisabled(host, false)
        } else if (permanent) {
            sessionDisabledHosts.remove(host)
            WebViewAdBlocker.setPermanentlyDisabled(host, true)
        } else {
            sessionDisabledHosts.add(host)
        }
        blockedCount.set(0)
        antiAdblockDetected = false
        adBlockCheckJob?.cancel()
        adBlockCheckJob = null
        cosmeticRetryJob?.cancel()
        cosmeticRetryJob = null
        notifyAdBlockState()
        browser.reloadIgnoreCache()
    }

    fun resize(
        width: Int,
        height: Int,
    ) {
        this.width = width
        this.height = height
        browser.wasResized(width, height)
    }

    private fun flush(wait: Boolean = false) {
        logger.trace { "Start cookie flush" }
        if (!flushWithManager(CefHelper.getGlobalCookieManager(), wait)) {
            logger.warn { "CEF visitAllCookies returned false during WebView flush; refreshing global cookie manager handle" }
            if (!flushWithManager(CefHelper.getGlobalCookieManager(forceRefresh = true), wait)) {
                logger.warn { "CEF visitAllCookies failed again after refreshing global cookie manager handle" }
            }
        }
    }

    private fun flushWithManager(
        cookieManager: CefCookieManager,
        wait: Boolean,
    ): Boolean {
        val latch = if (wait) CountDownLatch(1) else null
        val collected = Collections.synchronizedList(mutableListOf<Cookie>())
        val visited =
            cookieManager.visitAllCookies { it, count, total, _ ->
                try {
                    collected.add(
                        Cookie
                            .Builder()
                            .name(it.name)
                            .value(it.value)
                            .path(if (it.path.startsWith('/')) it.path else "/" + it.path)
                            .domain(it.domain.removePrefix("."))
                            .apply {
                                if (it.hasExpires) {
                                    expiresAt(it.expires.time)
                                } else {
                                    expiresAt(Long.MAX_VALUE)
                                }
                                if (it.httponly) {
                                    httpOnly()
                                }
                                if (it.secure) {
                                    secure()
                                }
                                if (!it.domain.startsWith('.')) {
                                    hostOnlyDomain(it.domain.removePrefix("."))
                                }
                            }.build(),
                    )
                } catch (e: Exception) {
                    logger.warn(e) { "Parsing cookie ${it.name} failed" }
                } finally {
                    if (count >= total - 1) {
                        try {
                            val ua = webViewUserAgent ?: networkHelper.defaultUserAgentProvider()
                            val snapshot = synchronized(collected) { collected.toList() }
                            syncFlushedCookies(
                                cookies = snapshot,
                                activeHost = currentHost,
                                userAgent = ua,
                                synchronous = wait,
                            )
                        } catch (e: Exception) {
                            logger.warn(e) { "Persisting flushed cookies failed" }
                        } finally {
                            latch?.countDown()
                        }
                    }
                }
                return@visitAllCookies true
            }
        if (!visited) {
            return false
        }
        cookieManager.flushStore(null)
        if (wait) {
            try {
                latch?.await(2500, TimeUnit.MILLISECONDS)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
            }
        }
        return true
    }

    private fun keyEvent(
        msg: WebView.JsEventMessage,
        component: Component,
        id: Int,
        modifier: Int,
    ): KeyEvent? {
        val char = if (msg.key?.length == 1) msg.key[0] else KeyEvent.CHAR_UNDEFINED
        return keyEvent(char, component, id, modifier, msg.key)
    }

    private fun keyEvent(
        char: Char,
        component: Component,
        id: Int,
        modifier: Int,
        strKey: String? = null,
    ): KeyEvent? {
        val code =
            when (char.uppercaseChar()) {
                in 'A'..'Z', in '0'..'9' -> {
                    char.uppercaseChar().code
                }

                '&' -> {
                    KeyEvent.VK_AMPERSAND
                }

                '*' -> {
                    KeyEvent.VK_ASTERISK
                }

                '@' -> {
                    KeyEvent.VK_AT
                }

                '\\' -> {
                    KeyEvent.VK_BACK_SLASH
                }

                '{' -> {
                    KeyEvent.VK_BRACELEFT
                }

                '}' -> {
                    KeyEvent.VK_BRACERIGHT
                }

                '^' -> {
                    KeyEvent.VK_CIRCUMFLEX
                }

                ']' -> {
                    KeyEvent.VK_CLOSE_BRACKET
                }

                ':' -> {
                    KeyEvent.VK_COLON
                }

                ',' -> {
                    KeyEvent.VK_COMMA
                }

                '$' -> {
                    KeyEvent.VK_DOLLAR
                }

                '=' -> {
                    KeyEvent.VK_EQUALS
                }

                '€' -> {
                    KeyEvent.VK_EURO_SIGN
                }

                '!' -> {
                    KeyEvent.VK_EXCLAMATION_MARK
                }

                '>' -> {
                    KeyEvent.VK_GREATER
                }

                '(' -> {
                    KeyEvent.VK_LEFT_PARENTHESIS
                }

                '<' -> {
                    KeyEvent.VK_LESS
                }

                '-' -> {
                    KeyEvent.VK_MINUS
                }

                '#' -> {
                    KeyEvent.VK_NUMBER_SIGN
                }

                '[' -> {
                    KeyEvent.VK_OPEN_BRACKET
                }

                '.' -> {
                    KeyEvent.VK_PERIOD
                }

                '+' -> {
                    KeyEvent.VK_PLUS
                }

                '\'' -> {
                    KeyEvent.VK_QUOTE
                }

                '"' -> {
                    KeyEvent.VK_QUOTEDBL
                }

                ')' -> {
                    KeyEvent.VK_RIGHT_PARENTHESIS
                }

                ';' -> {
                    KeyEvent.VK_SEMICOLON
                }

                '/' -> {
                    KeyEvent.VK_SLASH
                }

                ' ' -> {
                    KeyEvent.VK_SPACE
                }

                '_' -> {
                    KeyEvent.VK_UNDERSCORE
                }

                else -> {
                    when (strKey) {
                        "Alt" -> KeyEvent.VK_ALT
                        "Backspace" -> KeyEvent.VK_BACK_SPACE
                        "Delete" -> KeyEvent.VK_DELETE
                        "CapsLock" -> KeyEvent.VK_CAPS_LOCK
                        "Control" -> KeyEvent.VK_CONTROL
                        "ArrowDown" -> KeyEvent.VK_DOWN
                        "End" -> KeyEvent.VK_END
                        "Enter" -> KeyEvent.VK_ENTER
                        "Escape" -> KeyEvent.VK_ESCAPE
                        "F1" -> KeyEvent.VK_F1
                        "F2" -> KeyEvent.VK_F2
                        "F3" -> KeyEvent.VK_F3
                        "F4" -> KeyEvent.VK_F4
                        "F5" -> KeyEvent.VK_F5
                        "F6" -> KeyEvent.VK_F6
                        "F7" -> KeyEvent.VK_F7
                        "F8" -> KeyEvent.VK_F8
                        "F9" -> KeyEvent.VK_F9
                        "F10" -> KeyEvent.VK_F10
                        "F11" -> KeyEvent.VK_F11
                        "F12" -> KeyEvent.VK_F12
                        "Home" -> KeyEvent.VK_HOME
                        "Insert" -> KeyEvent.VK_INSERT
                        "ArrowLeft" -> KeyEvent.VK_LEFT
                        "Meta" -> KeyEvent.VK_META
                        "NumLock" -> KeyEvent.VK_NUM_LOCK
                        "PageDown" -> KeyEvent.VK_PAGE_DOWN
                        "PageUp" -> KeyEvent.VK_PAGE_UP
                        "Pause" -> KeyEvent.VK_PAUSE
                        "ArrowRight" -> KeyEvent.VK_RIGHT
                        "ScrollLock" -> KeyEvent.VK_SCROLL_LOCK
                        "Shift" -> KeyEvent.VK_SHIFT
                        "Tab" -> KeyEvent.VK_TAB
                        "ArrowUp" -> KeyEvent.VK_UP
                        else -> KeyEvent.VK_UNDEFINED
                    }
                }
            }
        if (id == KeyEvent.KEY_TYPED) {
            if (char == KeyEvent.CHAR_UNDEFINED && code != KeyEvent.VK_ENTER) return null
            return KeyEvent(
                component,
                id,
                0L,
                modifier,
                KeyEvent.VK_UNDEFINED,
                if (code == KeyEvent.VK_ENTER) code.toChar() else char,
                KeyEvent.KEY_LOCATION_UNKNOWN,
            )
        }
        return KeyEvent(
            component,
            id,
            0L,
            modifier,
            code,
            if (code == KeyEvent.VK_ENTER) code.toChar() else char,
            KeyEvent.KEY_LOCATION_STANDARD,
        )
    }

    fun event(msg: WebView.JsEventMessage) {
        val component = browser?.uiComponent ?: return
        val type = msg.eventType
        val clickX = msg.clickX
        val clickY = msg.clickY
        val modifier =
            (
                // Alt support is removed, since browsers already translate, so this messes with translation, see #1575
                // (if (msg.altKey == true) InputEvent.ALT_DOWN_MASK else 0) or
                (if (msg.ctrlKey == true) InputEvent.CTRL_DOWN_MASK else 0) or
                    (if (msg.shiftKey == true) InputEvent.SHIFT_DOWN_MASK else 0) or
                    (if (msg.metaKey == true) InputEvent.META_DOWN_MASK else 0)
            )

        if (type == "wheel") {
            val d = msg.deltaY?.toInt() ?: 1
            val ev =
                MouseWheelEvent(
                    component,
                    0,
                    0L,
                    modifier,
                    clickX.toInt(),
                    clickY.toInt(),
                    0,
                    false,
                    MouseWheelEvent.WHEEL_UNIT_SCROLL,
                    -d,
                    1,
                )
            browser.sendMouseWheelEvent(ev)
            return
        }
        if (type == "keydown") {
            browser.sendKeyEvent(keyEvent(msg, component, KeyEvent.KEY_PRESSED, modifier)!!)
            keyEvent(msg, component, KeyEvent.KEY_TYPED, modifier)?.let { browser.sendKeyEvent(it) }
            return
        }
        if (type == "keyup") {
            browser.sendKeyEvent(keyEvent(msg, component, KeyEvent.KEY_RELEASED, modifier)!!)
            return
        }
        if (type == "mousedown" || type == "mouseup" || type == "click") {
            val id =
                when (type) {
                    "mousedown" -> MouseEvent.MOUSE_PRESSED
                    "mouseup" -> MouseEvent.MOUSE_RELEASED
                    "click" -> MouseEvent.MOUSE_CLICKED
                    else -> 0
                }
            val mouseModifier =
                if (type == "mousedown") {
                    when (msg.button ?: 0) {
                        0 -> MouseEvent.BUTTON1_DOWN_MASK
                        1 -> MouseEvent.BUTTON2_DOWN_MASK
                        2 -> MouseEvent.BUTTON3_DOWN_MASK
                        else -> 0
                    }
                } else {
                    0
                }
            val button =
                when (msg.button ?: 0) {
                    0 -> MouseEvent.BUTTON1
                    1 -> MouseEvent.BUTTON2
                    2 -> MouseEvent.BUTTON3
                    else -> 0
                }
            val ev =
                MouseEvent(
                    component,
                    id,
                    0L,
                    modifier or mouseModifier,
                    clickX.toInt(),
                    clickY.toInt(),
                    msg.clientX?.toInt() ?: 0,
                    msg.clientY?.toInt() ?: 0,
                    1,
                    true,
                    button,
                )
            browser.sendMouseEvent(ev)
            val evType =
                when (type) {
                    "mousedown" -> CefTouchEvent.EventType.PRESSED
                    "mouseup" -> CefTouchEvent.EventType.RELEASED
                    else -> CefTouchEvent.EventType.MOVED
                }
            val ev2 =
                CefTouchEvent(
                    0,
                    clickX,
                    clickY,
                    10.0f,
                    10.0f,
                    0.0f,
                    1.0f,
                    evType,
                    modifier,
                    CefTouchEvent.PointerType.MOUSE,
                )
            browser.sendTouchEvent(ev2)
            return
        }
        if (type == "mousemove") {
            val ev =
                MouseEvent(
                    component,
                    MouseEvent.MOUSE_MOVED,
                    0L,
                    modifier,
                    clickX.toInt(),
                    clickY.toInt(),
                    msg.clientX?.toInt() ?: 0,
                    msg.clientY?.toInt() ?: 0,
                    0,
                    true,
                    0,
                )
            browser.sendMouseEvent(ev)
            return
        }
    }

    fun paste(msg: String) {
        val component = browser?.uiComponent ?: return
        for (c in msg) {
            browser.sendKeyEvent(keyEvent(c, component, KeyEvent.KEY_PRESSED, 0)!!)
            keyEvent(c, component, KeyEvent.KEY_TYPED, 0)?.let { browser.sendKeyEvent(it) }
            browser.sendKeyEvent(keyEvent(c, component, KeyEvent.KEY_RELEASED, 0)!!)
        }
    }

    fun copy() {
        val frame = browser?.focusedFrame ?: return
        frame.copy()
        val clip =
            try {
                Toolkit.getDefaultToolkit().getSystemClipboard()
            } catch (e: HeadlessException) {
                logger.warn(e) { "Failed to get clipboard" }
                return
            }
        val text =
            try {
                clip.getData(DataFlavor.stringFlavor) as String
            } catch (e: Exception) {
                logger.warn(e) { "Failed to get clipboard contents" }
                return
            }
        WebView.notifyAllClients(
            Json.encodeToString<Event>(
                CopyEvent(text),
            ),
        )
    }

    fun canGoBack(): Boolean = browser.canGoBack()

    fun goBack() {
        browser.goBack()
    }

    fun canGoForward(): Boolean = browser.canGoForward()

    fun goForward() {
        browser.goForward()
    }

    private fun handleLoad(
        url: String,
        status: Int = 0,
        error: String? = null,
    ) {
        browser.evaluateJavaScriptDecoded("document.title") {
            logger.trace { "Load finished with title $it" }
            WebView.notifyAllClients(
                Json.encodeToString<Event>(
                    LoadEvent(url, it ?: "", status, error),
                ),
            )
        }
    }
}
