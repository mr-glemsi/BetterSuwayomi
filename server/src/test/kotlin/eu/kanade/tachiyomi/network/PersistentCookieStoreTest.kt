package eu.kanade.tachiyomi.network

/*
 * Copyright (C) Contributors to the Suwayomi project
 *
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/. */

import android.app.Application
import okhttp3.Cookie
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.TestInstance
import suwayomi.tachidesk.test.ApplicationTest
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get
import java.net.URI
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class PersistentCookieStoreTest : ApplicationTest() {
    private val testDomains =
        listOf(
            "path-test.example.org",
            "secure-test.example.org",
            "cf-test.example.org",
            "www.cf-test.example.org",
            "expiry-test.example.org",
            "prefix-test.co",
            "prefix-test.co.uk",
        )

    private fun store(): PersistentCookieStore = PersistentCookieStore(Injekt.get<Application>())

    @AfterEach
    fun cleanup() {
        val cookieStore = store()
        testDomains.forEach { domain ->
            cookieStore.remove(URI("https://$domain"))
        }
    }

    @Test
    fun `filters cookies by path boundary`() {
        val cookieStore = store()
        val future = System.currentTimeMillis() + 60_000
        cookieStore.addAllBatch(
            listOf(
                Cookie
                    .Builder()
                    .name("__cf_ob")
                    .value("challenge")
                    .domain("path-test.example.org")
                    .path("/cdn-cgi/challenge-platform")
                    .expiresAt(future)
                    .build(),
            ),
            synchronous = true,
        )

        assertTrue(cookieStore.get("https://path-test.example.org/".toHttpUrl()).isEmpty())
        assertTrue(cookieStore.get("https://path-test.example.org/cdn-cgi/challenge-platform-other".toHttpUrl()).isEmpty())
        assertEquals(
            1,
            cookieStore.get("https://path-test.example.org/cdn-cgi/challenge-platform".toHttpUrl()).size,
        )
        assertEquals(
            1,
            cookieStore.get("https://path-test.example.org/cdn-cgi/challenge-platform/foo".toHttpUrl()).size,
        )
    }

    @Test
    fun `omits secure cookies on plain http requests`() {
        val cookieStore = store()
        val future = System.currentTimeMillis() + 60_000
        cookieStore.addAllBatch(
            listOf(
                Cookie
                    .Builder()
                    .name("cf_clearance")
                    .value("sec_tok")
                    .domain("secure-test.example.org")
                    .path("/")
                    .secure()
                    .expiresAt(future)
                    .build(),
            ),
            synchronous = true,
        )

        assertTrue(cookieStore.get("http://secure-test.example.org/".toHttpUrl()).isEmpty())
        assertEquals(
            listOf("sec_tok"),
            cookieStore.get("https://secure-test.example.org/".toHttpUrl()).map { it.value },
        )
    }

    @Test
    fun `adding cf_clearance clears stale www alias cookie and deduplicates`() {
        val cookieStore = store()
        val future = System.currentTimeMillis() + 60_000

        cookieStore.addAllBatch(
            listOf(
                Cookie
                    .Builder()
                    .name("cf_clearance")
                    .value("old_www")
                    .domain("www.cf-test.example.org")
                    .path("/")
                    .secure()
                    .expiresAt(future)
                    .build(),
            ),
            synchronous = true,
        )
        cookieStore.addAllBatch(
            listOf(
                Cookie
                    .Builder()
                    .name("cf_clearance")
                    .value("fresh_apex")
                    .domain("cf-test.example.org")
                    .path("/")
                    .secure()
                    .expiresAt(future)
                    .build(),
            ),
            synchronous = true,
        )

        val wwwCookies = cookieStore.get("https://www.cf-test.example.org/".toHttpUrl())
        assertEquals(listOf("fresh_apex"), wwwCookies.filter { it.name == "cf_clearance" }.map { it.value })

        cookieStore.addAllBatch(
            listOf(
                Cookie
                    .Builder()
                    .name("cf_clearance")
                    .value("newer_www")
                    .domain("www.cf-test.example.org")
                    .path("/")
                    .secure()
                    .expiresAt(future + 10_000)
                    .build(),
            ),
            synchronous = true,
        )

        val apexCookies = cookieStore.get("https://cf-test.example.org/".toHttpUrl())
        assertEquals(listOf("newer_www"), apexCookies.filter { it.name == "cf_clearance" }.map { it.value })
    }

    @Test
    fun `getStoredCookies omits expired cookies`() {
        val cookieStore = store()
        val now = System.currentTimeMillis()
        cookieStore.addAllBatch(
            listOf(
                Cookie
                    .Builder()
                    .name("expired_cf")
                    .value("dead")
                    .domain("expiry-test.example.org")
                    .path("/")
                    .expiresAt(now - 5_000)
                    .build(),
                Cookie
                    .Builder()
                    .name("active_cf")
                    .value("alive")
                    .domain("expiry-test.example.org")
                    .path("/")
                    .expiresAt(now + 60_000)
                    .build(),
            ),
            synchronous = true,
        )

        val storedNames =
            cookieStore
                .getStoredCookies()
                .filter { it.domain == "expiry-test.example.org" }
                .map { it.name }
        assertFalse("expired_cf" in storedNames)
        assertTrue("active_cf" in storedNames)
    }

    @Test
    fun `updating a domain does not wipe sibling domains sharing the same prefix on disk`() {
        val cookieStore = store()
        val future = System.currentTimeMillis() + 60_000
        cookieStore.addAllBatch(
            listOf(
                Cookie
                    .Builder()
                    .name("cf_clearance")
                    .value("uk_token")
                    .domain("prefix-test.co.uk")
                    .path("/")
                    .secure()
                    .expiresAt(future)
                    .build(),
                Cookie
                    .Builder()
                    .name("cf_clearance")
                    .value("co_token_1")
                    .domain("prefix-test.co")
                    .path("/")
                    .secure()
                    .expiresAt(future)
                    .build(),
            ),
            synchronous = true,
        )

        cookieStore.addAllBatch(
            listOf(
                Cookie
                    .Builder()
                    .name("cf_clearance")
                    .value("co_token_2")
                    .domain("prefix-test.co")
                    .path("/")
                    .secure()
                    .expiresAt(future + 10_000)
                    .build(),
            ),
            synchronous = true,
        )

        val reloaded = store()
        assertEquals(
            listOf("uk_token"),
            reloaded.get("https://prefix-test.co.uk/".toHttpUrl()).filter { it.name == "cf_clearance" }.map { it.value },
        )
        assertEquals(
            listOf("co_token_2"),
            reloaded.get("https://prefix-test.co/".toHttpUrl()).filter { it.name == "cf_clearance" }.map { it.value },
        )
    }
}
