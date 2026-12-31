package suwayomi.tachidesk.global.impl

/*
 * Copyright (C) Contributors to the Suwayomi project
 *
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/. */

import eu.kanade.tachiyomi.network.ClearanceAgents
import eu.kanade.tachiyomi.network.NetworkHelper
import eu.kanade.tachiyomi.network.interceptor.CloudflareInterceptor
import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.encodeToJsonElement
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import okhttp3.Cookie
import okhttp3.HttpUrl
import org.cef.CefClient
import org.cef.browser.CefBrowser
import org.cef.browser.CefFrame
import org.cef.browser.CefRendering
import org.cef.handler.CefLifeSpanHandlerAdapter
import org.cef.handler.CefLoadHandlerAdapter
import org.cef.handler.CefRenderHandlerAdapter
import org.cef.network.CefCookieManager
import suwayomi.tachidesk.global.impl.KcefWebView.Companion.toCefCookie
import suwayomi.tachidesk.server.util.CEFManager
import uy.kohesive.injekt.injectLazy
import xyz.nulldev.androidcompat.webkit.CefHelper
import xyz.nulldev.androidcompat.webkit.KcefWebSettings
import xyz.nulldev.androidcompat.webkit.dispose
import java.awt.Rectangle
import java.util.Collections
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import javax.swing.JPanel

/**
 * Built-in, zero-setup silent Cloudflare solver backed by BetterSuwayomi's embedded KCEF (Chromium).
 *
 * - Runs completely off-screen without opening any WebView window.
 * - Deduplicates concurrent challenges per host so only one hidden browser tab opens at a time.
 * - Tracks clearance timestamps and proactively refreshes `cf_clearance` in the background around
 *   minute 24 (before Cloudflare's default 30-minute Challenge Passage TTL expires).
 * - Applies a short negative cooldown if a site requires an interactive Turnstile click, falling
 *   back cleanly to the manual "Open in WebView" flow.
 */
object KcefCloudflareSolver {
    private val logger = KotlinLogging.logger {}
    private val networkHelper: NetworkHelper by injectLazy()
    private val backgroundScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val solveMutex = Mutex()
    private val inflightSolves = ConcurrentHashMap<String, CompletableFuture<SolveResult>>()
    private val lastClearedAt = ConcurrentHashMap<String, Long>()
    private val failedCooldownUntil = ConcurrentHashMap<String, Long>()
    private val proactiveCooldownUntil = ConcurrentHashMap<String, Long>()
    private val proactiveInflight = ConcurrentHashMap.newKeySet<String>()

    /** Default reactive timeout: fast enough to fall back to manual WebView if interactive Turnstile appears. */
    private const val REACTIVE_SOLVE_TIMEOUT_MS = 15_000L

    /** Slightly longer timeout when refreshing proactively in the background while user is reading. */
    private const val PROACTIVE_SOLVE_TIMEOUT_MS = 16_000L

    /** Wait up to 15s for KCEF engine startup on first use. */
    private const val CEF_START_TIMEOUT_MS = 15_000L

    /** Refresh proactively after 14 minutes so both 15-minute and 30-minute Cloudflare Challenge Passage windows stay warm. */
    private const val PROACTIVE_REFRESH_AGE_MS = 14L * 60L * 1000L

    /** Cooldown after a failed silent attempt (e.g. interactive CAPTCHA required) to avoid thrashing. */
    private const val FAILURE_COOLDOWN_MS = 30_000L

    /** Cooldown after a failed proactive refresh so interactive-only sites are not retried on every request. */
    private const val PROACTIVE_FAILURE_COOLDOWN_MS = 5L * 60L * 1000L

    private const val POLL_INTERVAL_MS = 600L

    sealed class SolveResult {
        data class Success(
            val userAgent: String,
        ) : SolveResult()

        data class Failed(
            val reason: String,
        ) : SolveResult()
    }

    /** Optional hook for deterministic unit tests without starting real Chromium. */
    @Volatile
    internal var testSolverOverride: ((HttpUrl, Boolean) -> SolveResult)? = null

    fun isAvailable(): Boolean = testSolverOverride != null || CEFManager.isAvailableForSilentSolve()

    /**
     * Records that [domain] just received a valid `cf_clearance` (e.g. from manual WebView or silent solve),
     * resetting any failure cooldown and starting the proactive refresh clock.
     */
    fun markSolved(
        domain: String,
        solvedAtMs: Long = System.currentTimeMillis(),
    ) {
        val host = ClearanceAgents.normalizeDomain(domain)
        if (host.isEmpty()) return
        lastClearedAt[host] = solvedAtMs
        failedCooldownUntil.remove(host)
        proactiveCooldownUntil.remove(host)
    }

    internal fun resetStateForTests() {
        inflightSolves.clear()
        lastClearedAt.clear()
        failedCooldownUntil.clear()
        proactiveCooldownUntil.clear()
        proactiveInflight.clear()
        testSolverOverride = null
    }

    /**
     * Synchronously attempts a silent KCEF Cloudflare solve for [url], deduplicating concurrent
     * callers for the same host.
     */
    fun solveForRequest(
        url: HttpUrl,
        proactive: Boolean = false,
    ): SolveResult {
        if (!isAvailable()) {
            return SolveResult.Failed("Embedded KCEF is not available")
        }
        val host = ClearanceAgents.normalizeDomain(url.host)
        if (host.isEmpty()) {
            return SolveResult.Failed("Empty host")
        }

        val now = System.currentTimeMillis()
        val cooldownUntil = failedCooldownUntil[host]
        if (cooldownUntil != null && now < cooldownUntil) {
            return SolveResult.Failed("Host $host is in silent-solve cooldown")
        }

        val newFuture = CompletableFuture<SolveResult>()
        val existing = inflightSolves.putIfAbsent(host, newFuture)
        if (existing != null) {
            logger.debug { "Waiting on in-flight silent KCEF Cloudflare solve for $host" }
            return runCatching {
                existing.get(REACTIVE_SOLVE_TIMEOUT_MS + CEF_START_TIMEOUT_MS, TimeUnit.MILLISECONDS)
            }.getOrElse { SolveResult.Failed(it.message ?: "In-flight wait failed") }
        }

        return try {
            val result =
                testSolverOverride?.invoke(url, proactive)
                    ?: runBlocking {
                        solveWithEmbeddedKcef(url, host, proactive)
                    }
            when (result) {
                is SolveResult.Success -> {
                    markSolved(host)
                    logger.info { "Silent KCEF Cloudflare solve succeeded for $host (proactive=$proactive)" }
                }

                is SolveResult.Failed -> {
                    if (proactive) {
                        proactiveCooldownUntil[host] = System.currentTimeMillis() + PROACTIVE_FAILURE_COOLDOWN_MS
                    } else {
                        failedCooldownUntil[host] = System.currentTimeMillis() + FAILURE_COOLDOWN_MS
                    }
                    logger.debug { "Silent KCEF Cloudflare solve did not clear $host: ${result.reason}" }
                }
            }
            newFuture.complete(result)
            result
        } catch (e: Exception) {
            val failed = SolveResult.Failed(e.message ?: e::class.simpleName.orEmpty())
            if (proactive) {
                proactiveCooldownUntil[host] = System.currentTimeMillis() + PROACTIVE_FAILURE_COOLDOWN_MS
            } else {
                failedCooldownUntil[host] = System.currentTimeMillis() + FAILURE_COOLDOWN_MS
            }
            newFuture.complete(failed)
            failed
        } finally {
            inflightSolves.remove(host, newFuture)
        }
    }

    /**
     * Non-blocking check called on successful responses for Cloudflare-cleared hosts.
     * If `cf_clearance` is older than [PROACTIVE_REFRESH_AGE_MS], refreshes it quietly in the background
     * before Cloudflare's Challenge Passage window expires.
     */
    fun maybeScheduleProactiveRefresh(url: HttpUrl) {
        if (!isAvailable()) return
        if (WebView.isInteractiveSessionActive()) return

        val host = ClearanceAgents.normalizeDomain(url.host)
        if (host.isEmpty()) return

        val clearedAt = findLastClearedAt(host) ?: return
        val now = System.currentTimeMillis()
        if (now - clearedAt < PROACTIVE_REFRESH_AGE_MS) return

        val cooldownUntil = failedCooldownUntil[host]
        if (cooldownUntil != null && now < cooldownUntil) return
        val proactiveUntil = proactiveCooldownUntil[host]
        if (proactiveUntil != null && now < proactiveUntil) return
        if (inflightSolves.containsKey(host)) return
        if (!proactiveInflight.add(host)) return

        backgroundScope.launch {
            try {
                logger.info { "Scheduling proactive silent KCEF Cloudflare refresh for $host" }
                solveForRequest(url, proactive = true)
            } finally {
                proactiveInflight.remove(host)
            }
        }
    }

    internal fun findLastClearedAt(host: String): Long? {
        val normalized = ClearanceAgents.normalizeDomain(host)
        if (normalized.isEmpty()) return null
        var current = normalized
        while (current.isNotEmpty()) {
            lastClearedAt[current]?.let { return it }
            val dotIdx = current.indexOf('.')
            if (dotIdx < 0) break
            val parent = current.substring(dotIdx + 1)
            if ('.' !in parent) break
            current = parent
        }
        if (!normalized.startsWith("www.")) {
            lastClearedAt["www.$normalized"]?.let { return it }
        }
        return networkHelper.clearanceAgents.findClearedAt(normalized)
    }

    private fun chooseTargetUrl(url: HttpUrl): String {
        val path = url.encodedPath.lowercase()
        val looksLikeApiOrAsset =
            path.startsWith("/api/") ||
                path.contains("/trpc/") ||
                path.endsWith(".jpg") ||
                path.endsWith(".jpeg") ||
                path.endsWith(".png") ||
                path.endsWith(".webp") ||
                path.endsWith(".avif") ||
                path.endsWith(".gif") ||
                path.endsWith(".json")
        return if (looksLikeApiOrAsset) {
            "${url.scheme}://${url.host}/"
        } else {
            url.toString()
        }
    }

    private fun hostMatchesCookieDomain(
        host: String,
        cookieDomain: String,
    ): Boolean {
        val normCookie = ClearanceAgents.normalizeDomain(cookieDomain)
        if (normCookie.isEmpty()) return false
        return host == normCookie ||
            host.endsWith(".$normCookie") ||
            (normCookie.startsWith("www.") && host == normCookie.removePrefix("www."))
    }

    private suspend fun solveWithEmbeddedKcef(
        url: HttpUrl,
        host: String,
        proactive: Boolean,
    ): SolveResult =
        solveMutex.withLock {
            val previousClearance =
                networkHelper.cookieStore
                    .get(url)
                    .firstOrNull { it.name in CloudflareInterceptor.COOKIE_NAMES }
                    ?.value

            val targetUrl = chooseTargetUrl(url)
            val solveTimeoutMs = if (proactive) PROACTIVE_SOLVE_TIMEOUT_MS else REACTIVE_SOLVE_TIMEOUT_MS

            val client: CefClient =
                withTimeoutOrNull(CEF_START_TIMEOUT_MS) {
                    CefHelper.createClient()
                } ?: return@withLock SolveResult.Failed("Timed out waiting for embedded KCEF startup")

            var browser: CefBrowser? = null
            try {
                val cookieManager = CefHelper.getGlobalCookieManager()
                // Remove stale cf_clearance for this host inside CEF so Cloudflare issues a brand-new token
                runCatching {
                    cookieManager.deleteCookies("${url.scheme}://$host/", "cf_clearance")
                    if (host.startsWith("www.")) {
                        cookieManager.deleteCookies("${url.scheme}://${host.removePrefix("www.")}/", "cf_clearance")
                    }
                }

                // Sync non-clearance cookies for this host so login/session cookies remain intact
                for (cookie in networkHelper.cookieStore.get(url)) {
                    if (cookie.name in CloudflareInterceptor.COOKIE_NAMES) continue
                    runCatching {
                        cookieManager.setCookie("https://" + cookie.domain, cookie.toCefCookie())
                    }
                }

                val solvedSignal = AtomicBoolean(false)
                val loadPulse = CountDownLatch(1)
                val resolvedUa = AtomicReference(networkHelper.defaultUserAgentProvider())

                val renderHandler =
                    object : CefRenderHandlerAdapter() {
                        override fun getViewRect(cefBrowser: CefBrowser): Rectangle = Rectangle(0, 0, 1280, 720)
                    }

                client.addLifeSpanHandler(
                    object : CefLifeSpanHandlerAdapter() {
                        override fun onBeforePopup(
                            cefBrowser: CefBrowser?,
                            frame: CefFrame?,
                            popupUrl: String?,
                            targetFrameName: String?,
                        ): Boolean = true

                        override fun onAfterCreated(cefBrowser: CefBrowser) {
                            cefBrowser.devToolsClient
                                .executeDevToolsMethod("Browser.getVersion", "{}")
                                .whenComplete { res, ex ->
                                    if (ex == null && !res.isNullOrBlank()) {
                                        runCatching {
                                            val rawUa =
                                                Json
                                                    .parseToJsonElement(res)
                                                    .jsonObject["userAgent"]
                                                    ?.jsonPrimitive
                                                    ?.content
                                            if (!rawUa.isNullOrBlank()) {
                                                val realUa = rawUa.replace("HeadlessChrome/", "Chrome/")
                                                resolvedUa.set(realUa)
                                                networkHelper.setUserAgent(realUa)
                                                if (rawUa != realUa) {
                                                    val overrideArgs =
                                                        buildJsonObject {
                                                            put("userAgent", realUa)
                                                            KcefWebSettings.navigatorPlatformFor(realUa)?.let {
                                                                put("platform", it)
                                                            }
                                                            KcefWebSettings.buildUserAgentMetadata(realUa)?.let {
                                                                put("userAgentMetadata", Json.encodeToJsonElement(it))
                                                            }
                                                        }
                                                    cefBrowser.devToolsClient
                                                        .executeDevToolsMethod(
                                                            "Emulation.setUserAgentOverride",
                                                            overrideArgs.toString(),
                                                        ).whenComplete { _, _ ->
                                                            cefBrowser.loadURL(targetUrl)
                                                        }
                                                    return@whenComplete
                                                }
                                            }
                                        }
                                    }
                                    cefBrowser.loadURL(targetUrl)
                                }
                        }
                    },
                )

                client.addLoadHandler(
                    object : CefLoadHandlerAdapter() {
                        override fun onLoadEnd(
                            cefBrowser: CefBrowser,
                            frame: CefFrame,
                            httpStatusCode: Int,
                        ) {
                            if (frame.isMain) {
                                loadPulse.countDown()
                            }
                        }
                    },
                )

                browser =
                    client
                        .createBrowser(
                            "about:blank",
                            CefRendering.CefRenderingWithHandler(renderHandler, JPanel()),
                            false,
                        ).apply {
                            createImmediately()
                        }

                val deadline = System.currentTimeMillis() + solveTimeoutMs
                while (System.currentTimeMillis() < deadline && !solvedSignal.get()) {
                    val foundCookies = readHostCookiesFromCef(host)
                    val freshClearance =
                        foundCookies.firstOrNull { c ->
                            c.name in CloudflareInterceptor.COOKIE_NAMES &&
                                c.value.isNotBlank() &&
                                c.value != previousClearance
                        }
                    if (freshClearance != null) {
                        solvedSignal.set(true)
                        val ua = resolvedUa.get().ifBlank { networkHelper.defaultUserAgentProvider() }
                        val solvedAt = System.currentTimeMillis()
                        networkHelper.clearanceAgents.record(host, ua, solvedAt)
                        networkHelper.clearanceAgents.record(freshClearance.domain, ua, solvedAt)
                        markSolved(host, solvedAt)
                        markSolved(freshClearance.domain, solvedAt)
                        networkHelper.cookieStore.addAllBatch(foundCookies, synchronous = true)
                        CefHelper.getGlobalCookieManager().flushStore(null)
                        return@withLock SolveResult.Success(userAgent = ua)
                    }
                    Thread.sleep(POLL_INTERVAL_MS)
                }

                SolveResult.Failed("Timed out after ${solveTimeoutMs}ms without new cf_clearance (interactive challenge likely required)")
            } finally {
                runCatching { browser?.dispose() }
                runCatching { client.dispose() }
            }
        }

    private fun readHostCookiesFromCef(host: String): List<Cookie> {
        val first = readHostCookiesOnce(CefHelper.getGlobalCookieManager(), host)
        if (first != null) return first
        logger.warn { "CEF visitAllCookies returned false for $host; refreshing global cookie manager handle" }
        return readHostCookiesOnce(CefHelper.getGlobalCookieManager(forceRefresh = true), host).orEmpty()
    }

    private fun readHostCookiesOnce(
        cookieManager: CefCookieManager,
        host: String,
    ): List<Cookie>? {
        val collected = Collections.synchronizedList(mutableListOf<Cookie>())
        val latch = CountDownLatch(1)
        val visited =
            cookieManager.visitAllCookies { cefCookie, count, total, _ ->
                try {
                    if (hostMatchesCookieDomain(host, cefCookie.domain)) {
                        collected.add(
                            Cookie
                                .Builder()
                                .name(cefCookie.name)
                                .value(cefCookie.value)
                                .path(if (cefCookie.path.startsWith('/')) cefCookie.path else "/" + cefCookie.path)
                                .domain(cefCookie.domain.removePrefix("."))
                                .apply {
                                    if (cefCookie.hasExpires) {
                                        expiresAt(cefCookie.expires.time)
                                    } else {
                                        expiresAt(Long.MAX_VALUE)
                                    }
                                    if (cefCookie.httponly) {
                                        httpOnly()
                                    }
                                    if (cefCookie.secure) {
                                        secure()
                                    }
                                    if (!cefCookie.domain.startsWith('.')) {
                                        hostOnlyDomain(cefCookie.domain.removePrefix("."))
                                    }
                                }.build(),
                        )
                    }
                } catch (_: Exception) {
                    // Skip malformed cookies
                } finally {
                    if (count >= total - 1) {
                        latch.countDown()
                    }
                }
                true
            }
        if (!visited) {
            return null
        }
        runCatching { latch.await(1500, TimeUnit.MILLISECONDS) }
        return synchronized(collected) { collected.toList() }
    }
}
