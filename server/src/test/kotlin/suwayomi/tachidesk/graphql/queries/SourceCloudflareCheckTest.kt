package suwayomi.tachidesk.graphql.queries

/*
 * Copyright (C) Contributors to the Suwayomi project
 *
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/. */

import eu.kanade.tachiyomi.network.NetworkHelper
import eu.kanade.tachiyomi.source.model.FilterList
import eu.kanade.tachiyomi.source.model.MangasPage
import eu.kanade.tachiyomi.source.model.Page
import eu.kanade.tachiyomi.source.model.SChapter
import eu.kanade.tachiyomi.source.model.SManga
import eu.kanade.tachiyomi.source.online.HttpSource
import okhttp3.Cookie
import okhttp3.Headers
import okhttp3.Request
import okhttp3.Response
import org.junit.jupiter.api.TestInstance
import suwayomi.tachidesk.global.impl.KcefCloudflareSolver
import suwayomi.tachidesk.manga.impl.util.source.GetSource
import suwayomi.tachidesk.test.ApplicationTest
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get
import java.io.BufferedReader
import java.io.EOFException
import java.io.InputStreamReader
import java.net.InetAddress
import java.net.ServerSocket
import java.net.SocketException
import java.net.SocketTimeoutException
import java.net.URI
import java.net.UnknownHostException
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import javax.net.ssl.SSLException
import javax.net.ssl.SSLPeerUnverifiedException
import kotlin.concurrent.thread
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class SourceCloudflareCheckTest : ApplicationTest() {
    private class LocalProbeHttpSource(
        override val id: Long,
        override val baseUrl: String,
        private val customHeaders: Headers = Headers.Builder().build(),
    ) : HttpSource() {
        override val name: String = "LocalProbeTestSource"
        override val lang: String = "en"
        override val supportsLatest: Boolean = false

        override fun headersBuilder(): Headers.Builder = customHeaders.newBuilder()

        @Suppress("OVERRIDE_DEPRECATION")
        override fun popularMangaRequest(page: Int): Request = throw UnsupportedOperationException()

        @Suppress("OVERRIDE_DEPRECATION")
        override fun popularMangaParse(response: Response): MangasPage = throw UnsupportedOperationException()

        @Suppress("OVERRIDE_DEPRECATION")
        override fun searchMangaRequest(
            page: Int,
            query: String,
            filters: FilterList,
        ): Request = throw UnsupportedOperationException()

        @Suppress("OVERRIDE_DEPRECATION")
        override fun searchMangaParse(response: Response): MangasPage = throw UnsupportedOperationException()

        @Suppress("OVERRIDE_DEPRECATION")
        override fun latestUpdatesRequest(page: Int): Request = throw UnsupportedOperationException()

        @Suppress("OVERRIDE_DEPRECATION")
        override fun latestUpdatesParse(response: Response): MangasPage = throw UnsupportedOperationException()

        @Suppress("OVERRIDE_DEPRECATION")
        override fun mangaDetailsParse(response: Response): SManga = throw UnsupportedOperationException()

        @Suppress("OVERRIDE_DEPRECATION")
        override fun chapterListParse(response: Response): List<SChapter> = throw UnsupportedOperationException()

        @Suppress("OVERRIDE_DEPRECATION")
        override fun pageListParse(response: Response): List<Page> = throw UnsupportedOperationException()

        @Suppress("OVERRIDE_DEPRECATION")
        override fun imageUrlParse(response: Response): String = throw UnsupportedOperationException()
    }

    private fun startRawServer(handler: (attempt: Int, socket: java.net.Socket) -> Unit): Pair<ServerSocket, Thread> {
        val server = ServerSocket(0, 16, InetAddress.getByName("127.0.0.1"))
        val attempts = AtomicInteger(0)
        val worker =
            thread(isDaemon = true) {
                while (!server.isClosed) {
                    val socket =
                        try {
                            server.accept()
                        } catch (_: Exception) {
                            break
                        }
                    val attempt = attempts.incrementAndGet()
                    try {
                        handler(attempt, socket)
                    } catch (_: Exception) {
                        runCatching { socket.close() }
                    }
                }
            }
        return server to worker
    }

    private fun readRequestHeaders(socket: java.net.Socket): Map<String, String> {
        val reader = BufferedReader(InputStreamReader(socket.getInputStream()))
        val headers = LinkedHashMap<String, String>()
        reader.readLine() // request line
        while (true) {
            val line = reader.readLine() ?: break
            if (line.isEmpty()) break
            val idx = line.indexOf(':')
            if (idx > 0) {
                headers[line.substring(0, idx).trim().lowercase()] = line.substring(idx + 1).trim()
            }
        }
        return headers
    }

    @Test
    fun `retries transient Connection reset responses and recovers on a later attempt`() {
        val sourceId = 99_100_001L
        val seenAttempts = AtomicInteger(0)
        val (server, _) =
            startRawServer { attempt, socket ->
                seenAttempts.set(attempt)
                if (attempt <= 3) {
                    // Read request headers then send a real TCP RST (SO_LINGER=0) to produce Connection reset
                    runCatching { readRequestHeaders(socket) }
                    socket.setSoLinger(true, 0)
                    socket.close()
                } else {
                    readRequestHeaders(socket)
                    val body = "ok"
                    val response =
                        "HTTP/1.1 200 OK\r\n" +
                            "Content-Length: ${body.length}\r\n" +
                            "Connection: close\r\n\r\n$body"
                    socket.getOutputStream().write(response.toByteArray())
                    socket.getOutputStream().flush()
                    socket.close()
                }
            }

        try {
            val baseUrl = "http://127.0.0.1:${server.localPort}"
            GetSource.registerSource(sourceId to LocalProbeHttpSource(sourceId, baseUrl))

            val result = SourceQuery().checkSourceCloudflareStatus(sourceId).get(30, TimeUnit.SECONDS)
            assertEquals(SourceCloudflareStatus.OK, result.status, "Expected OK after transient resets, got: $result")
            assertEquals(200, result.httpCode)
            assertEquals(4, seenAttempts.get())
        } finally {
            GetSource.unregisterSource(sourceId)
            runCatching { server.close() }
        }
    }

    @Test
    fun `does not retry non-transient HTTP 404 responses`() {
        val sourceId = 99_100_002L
        val seenAttempts = AtomicInteger(0)
        val (server, _) =
            startRawServer { attempt, socket ->
                seenAttempts.set(attempt)
                readRequestHeaders(socket)
                val body = "missing"
                val response =
                    "HTTP/1.1 404 Not Found\r\n" +
                        "Content-Length: ${body.length}\r\n" +
                        "Connection: close\r\n\r\n$body"
                socket.getOutputStream().write(response.toByteArray())
                socket.getOutputStream().flush()
                socket.close()
            }

        try {
            val baseUrl = "http://127.0.0.1:${server.localPort}"
            GetSource.registerSource(sourceId to LocalProbeHttpSource(sourceId, baseUrl))

            val result = SourceQuery().checkSourceCloudflareStatus(sourceId).get(15, TimeUnit.SECONDS)
            assertEquals(SourceCloudflareStatus.ERROR, result.status)
            assertEquals(404, result.httpCode)
            assertEquals(1, seenAttempts.get())
        } finally {
            GetSource.unregisterSource(sourceId)
            runCatching { server.close() }
        }
    }

    @Test
    fun `uses domain clearance User-Agent when retrying already-cleared source`() {
        val sourceId = 99_100_003L
        val network = Injekt.get<NetworkHelper>()
        val previousUa = network.defaultUserAgentProvider()
        val domainUa = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) DomainClearanceChrome/147.0"
        val otherDefaultUa = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) OtherDefaultChrome/140.0"
        val seenUserAgents = mutableListOf<String?>()

        val (server, _) =
            startRawServer { _, socket ->
                val headers = readRequestHeaders(socket)
                val ua = headers["user-agent"]
                synchronized(seenUserAgents) { seenUserAgents.add(ua) }
                val response =
                    if (ua == domainUa) {
                        "HTTP/1.1 200 OK\r\nContent-Length: 2\r\nConnection: close\r\n\r\nok"
                    } else {
                        "HTTP/1.1 403 Forbidden\r\nServer: cloudflare\r\nContent-Length: 2\r\nConnection: close\r\n\r\ncf"
                    }
                socket.getOutputStream().write(response.toByteArray())
                socket.getOutputStream().flush()
                socket.close()
            }

        try {
            KcefCloudflareSolver.resetStateForTests()
            KcefCloudflareSolver.testSolverOverride = { _, _ ->
                KcefCloudflareSolver.SolveResult.Failed("disabled in test")
            }
            network.setUserAgent(otherDefaultUa)
            network.clearanceAgents.record("127.0.0.1", domainUa)
            network.cookieStore.addAllBatch(
                listOf(
                    Cookie
                        .Builder()
                        .name("cf_clearance")
                        .value("existing_user_clearance")
                        .domain("127.0.0.1")
                        .path("/")
                        .expiresAt(System.currentTimeMillis() + 60_000)
                        .build(),
                ),
                synchronous = true,
            )

            val baseUrl = "http://127.0.0.1:${server.localPort}"
            val source =
                LocalProbeHttpSource(
                    id = sourceId,
                    baseUrl = baseUrl,
                    customHeaders = Headers.Builder().add("User-Agent", "StaleExtensionAgent/1.0").build(),
                )
            GetSource.registerSource(sourceId to source)

            val result = SourceQuery().checkSourceCloudflareStatus(sourceId).get(15, TimeUnit.SECONDS)
            assertEquals(SourceCloudflareStatus.OK, result.status, "Expected OK with domain clearance UA, saw UAs=$seenUserAgents, result=$result")
            assertEquals(true, result.hasClearanceCookie)
        } finally {
            GetSource.unregisterSource(sourceId)
            KcefCloudflareSolver.resetStateForTests()
            network.clearanceAgents.clear("127.0.0.1")
            network.cookieStore.remove(URI("http://127.0.0.1"))
            network.setUserAgent(previousUa)
            runCatching { server.close() }
        }
    }

    @Test
    fun `classifies transient vs permanent probe exceptions accurately`() {
        assertTrue(SourceQuery.isTransientProbeException(SocketException("Connection reset")))
        assertTrue(SourceQuery.isTransientProbeException(SocketTimeoutException("timeout")))
        assertTrue(SourceQuery.isTransientProbeException(EOFException("unexpected end of stream")))
        assertTrue(SourceQuery.isTransientProbeException(SSLException("Connection reset")))
        assertFalse(SourceQuery.isTransientProbeException(SSLPeerUnverifiedException("bad cert")))
        assertFalse(SourceQuery.isTransientProbeException(UnknownHostException("no-such-host.invalid")))
    }
}
