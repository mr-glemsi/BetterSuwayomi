package eu.kanade.tachiyomi.network

/*
 * Copyright (C) Contributors to the Suwayomi project
 *
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/. */

import android.app.Application
import android.content.Context
import eu.kanade.tachiyomi.network.interceptor.CloudflareChallengeException
import eu.kanade.tachiyomi.network.interceptor.CloudflareInterceptor
import okhttp3.Cookie
import okhttp3.Interceptor
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.TestInstance
import suwayomi.tachidesk.global.impl.KcefCloudflareSolver
import suwayomi.tachidesk.server.serverConfig
import suwayomi.tachidesk.test.ApplicationTest
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get
import java.lang.reflect.Proxy
import java.net.URI
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertSame
import kotlin.test.assertTrue

@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class CloudflareInterceptorTest : ApplicationTest() {
    private var originalFlareSolverrEnabled = false

    @BeforeAll
    fun saveConfig() {
        originalFlareSolverrEnabled = serverConfig.flareSolverrEnabled.value
    }

    @AfterAll
    fun restoreConfig() {
        serverConfig.flareSolverrEnabled.value = originalFlareSolverrEnabled
    }

    private fun fakeChain(
        request: Request,
        response: Response,
    ): Interceptor.Chain =
        Proxy.newProxyInstance(
            Interceptor.Chain::class.java.classLoader,
            arrayOf(Interceptor.Chain::class.java),
        ) { _, method, _ ->
            when (method.name) {
                "request" -> request
                "proceed" -> response
                else -> throw UnsupportedOperationException("Unexpected call: ${method.name}")
            }
        } as Interceptor.Chain

    @Test
    fun `passes through non-Cloudflare 200 response untouched`() {
        val interceptor = CloudflareInterceptor {}
        val request = Request.Builder().url("https://example.org/manga").build()
        val expected =
            Response
                .Builder()
                .request(request)
                .protocol(Protocol.HTTP_1_1)
                .code(200)
                .message("OK")
                .body("ok".toResponseBody())
                .build()

        val actual = interceptor.intercept(fakeChain(request, expected))
        assertSame(expected, actual)
    }

    @Test
    fun `throws CloudflareChallengeException with WebView URL when FlareSolverr is disabled`() {
        serverConfig.flareSolverrEnabled.value = false
        val interceptor = CloudflareInterceptor {}
        val url = "https://example.org/manga?page=1"
        val request = Request.Builder().url(url).build()
        val cfResponse =
            Response
                .Builder()
                .request(request)
                .protocol(Protocol.HTTP_1_1)
                .code(403)
                .message("Forbidden")
                .header("Server", "cloudflare")
                .body("cf challenge".toResponseBody())
                .build()

        val ex =
            assertFailsWith<CloudflareChallengeException> {
                interceptor.intercept(fakeChain(request, cfResponse))
            }
        assertEquals(url, ex.url)
        assertTrue(ex.message.orEmpty().contains("Open in WebView: $url"))
    }

    @Test
    fun `isCloudflareChallenge detects Cloudflare challenge headers and codes`() {
        assertTrue(CloudflareInterceptor.isCloudflareChallenge(403, "cloudflare", null))
        assertTrue(CloudflareInterceptor.isCloudflareChallenge(503, "cloudflare-nginx", null))
        assertTrue(CloudflareInterceptor.isCloudflareChallenge(403, "Cloudflare", null))
        assertTrue(CloudflareInterceptor.isCloudflareChallenge(403, "nginx", "challenge"))
        assertFalse(CloudflareInterceptor.isCloudflareChallenge(200, "cloudflare", null))
        assertFalse(CloudflareInterceptor.isCloudflareChallenge(403, "nginx", null))
    }

    @Test
    fun `NetworkHelper persists updated user agent across instances`() {
        val context = Injekt.get<Application>()
        val prefs = context.getSharedPreferences("network_prefs", Context.MODE_PRIVATE)
        val previous = prefs.getString("user_agent", null)
        val customUa = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) Chrome/147.0.0.0"

        try {
            val writer = NetworkHelper(context)
            writer.setUserAgent(customUa)

            val reloaded = NetworkHelper(context)
            assertEquals(customUa, reloaded.defaultUserAgentProvider())
        } finally {
            prefs.edit().apply {
                if (previous != null) {
                    putString("user_agent", previous)
                } else {
                    remove("user_agent")
                }
            }.commit()
        }
    }

    @Test
    fun `retries once with synced Chromium User-Agent when clearance cookie is present`() {
        val network = Injekt.get<NetworkHelper>()
        val previousUa = network.defaultUserAgentProvider()
        val syncedUa = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 Chrome/147.0.0.0 Safari/537.36"
        val host = "ua-retry.example.org"

        try {
            serverConfig.flareSolverrEnabled.value = false
            network.setUserAgent(syncedUa)
            network.cookieStore.addAllBatch(
                listOf(
                    Cookie
                        .Builder()
                        .name("cf_clearance")
                        .value("valid_clearance")
                        .domain(host)
                        .path("/")
                        .secure()
                        .expiresAt(System.currentTimeMillis() + 60_000)
                        .build(),
                ),
                synchronous = true,
            )

            val interceptor = CloudflareInterceptor {}
            val initialRequest =
                Request
                    .Builder()
                    .url("https://$host/manga")
                    .header("User-Agent", "CustomOldAgent/1.0")
                    .build()
            val seenUserAgents = mutableListOf<String?>()
            val chain =
                Proxy.newProxyInstance(
                    Interceptor.Chain::class.java.classLoader,
                    arrayOf(Interceptor.Chain::class.java),
                ) { _, method, args ->
                    when (method.name) {
                        "request" -> {
                            initialRequest
                        }

                        "proceed" -> {
                            val req = args[0] as Request
                            val ua = req.header("User-Agent")
                            seenUserAgents.add(ua)
                            if (ua == syncedUa) {
                                Response
                                    .Builder()
                                    .request(req)
                                    .protocol(Protocol.HTTP_1_1)
                                    .code(200)
                                    .message("OK")
                                    .body("ok".toResponseBody())
                                    .build()
                            } else {
                                Response
                                    .Builder()
                                    .request(req)
                                    .protocol(Protocol.HTTP_1_1)
                                    .code(403)
                                    .message("Forbidden")
                                    .header("Server", "cloudflare")
                                    .body("cf challenge".toResponseBody())
                                    .build()
                            }
                        }

                        else -> {
                            throw UnsupportedOperationException("Unexpected call: ${method.name}")
                        }
                    }
                } as Interceptor.Chain

            val response = interceptor.intercept(chain)
            assertEquals(200, response.code)
            assertEquals(listOf<String?>("CustomOldAgent/1.0", syncedUa), seenUserAgents)
        } finally {
            network.cookieStore.remove(URI("https://$host"))
            network.setUserAgent(previousUa)
        }
    }

    @Test
    fun `auto-solves Cloudflare silently via embedded KCEF and retries with fresh cookie`() {
        val network = Injekt.get<NetworkHelper>()
        val host = "silent-kcef-ok.example.org"
        val solvedUa = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) Chrome/147.0.0.0 Safari/537.36"

        try {
            serverConfig.flareSolverrEnabled.value = false
            KcefCloudflareSolver.resetStateForTests()
            KcefCloudflareSolver.testSolverOverride = { url, _ ->
                network.cookieStore.addAllBatch(
                    listOf(
                        Cookie
                            .Builder()
                            .name("cf_clearance")
                            .value("fresh_silent_token")
                            .domain(url.host)
                            .path("/")
                            .secure()
                            .expiresAt(System.currentTimeMillis() + 60_000)
                            .build(),
                    ),
                    synchronous = true,
                )
                KcefCloudflareSolver.SolveResult.Success(solvedUa)
            }

            val interceptor = CloudflareInterceptor {}
            val initialRequest = Request.Builder().url("https://$host/chapter/1").build()
            var attempts = 0
            val chain =
                Proxy.newProxyInstance(
                    Interceptor.Chain::class.java.classLoader,
                    arrayOf(Interceptor.Chain::class.java),
                ) { _, method, args ->
                    when (method.name) {
                        "request" -> initialRequest

                        "proceed" -> {
                            attempts++
                            val req = args[0] as Request
                            if (attempts == 1) {
                                Response
                                    .Builder()
                                    .request(req)
                                    .protocol(Protocol.HTTP_1_1)
                                    .code(403)
                                    .message("Forbidden")
                                    .header("Server", "cloudflare")
                                    .body("cf challenge".toResponseBody())
                                    .build()
                            } else {
                                assertEquals(solvedUa, req.header("User-Agent"))
                                assertTrue(req.header("Cookie").orEmpty().contains("cf_clearance=fresh_silent_token"))
                                Response
                                    .Builder()
                                    .request(req)
                                    .protocol(Protocol.HTTP_1_1)
                                    .code(200)
                                    .message("OK")
                                    .body("chapter-ok".toResponseBody())
                                    .build()
                            }
                        }

                        else -> throw UnsupportedOperationException("Unexpected call: ${method.name}")
                    }
                } as Interceptor.Chain

            val response = interceptor.intercept(chain)
            assertEquals(200, response.code)
            assertEquals(2, attempts)
        } finally {
            KcefCloudflareSolver.resetStateForTests()
            network.cookieStore.remove(URI("https://$host"))
        }
    }

    @Test
    fun `falls back to CloudflareChallengeException when silent KCEF cannot clear interactive challenge`() {
        val host = "silent-kcef-fail.example.org"
        val url = "https://$host/chapter/2"
        try {
            serverConfig.flareSolverrEnabled.value = false
            KcefCloudflareSolver.resetStateForTests()
            KcefCloudflareSolver.testSolverOverride = { _, _ ->
                KcefCloudflareSolver.SolveResult.Failed("interactive turnstile required")
            }

            val interceptor = CloudflareInterceptor {}
            val request = Request.Builder().url(url).build()
            val cfResponse =
                Response
                    .Builder()
                    .request(request)
                    .protocol(Protocol.HTTP_1_1)
                    .code(403)
                    .message("Forbidden")
                    .header("Server", "cloudflare")
                    .body("cf challenge".toResponseBody())
                    .build()

            val ex =
                assertFailsWith<CloudflareChallengeException> {
                    interceptor.intercept(fakeChain(request, cfResponse))
                }
            assertEquals(url, ex.url)
            assertTrue(ex.message.orEmpty().contains("Open in WebView: $url"))
        } finally {
            KcefCloudflareSolver.resetStateForTests()
        }
    }
}
