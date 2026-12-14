package suwayomi.tachidesk.global.impl

/*
 * Copyright (C) Contributors to the Suwayomi project
 *
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/. */

import eu.kanade.tachiyomi.AppInfo
import org.junit.jupiter.api.TestInstance
import suwayomi.tachidesk.server.generated.BuildConfig
import suwayomi.tachidesk.test.ApplicationTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class AppUpdateTest : ApplicationTest() {
    @Test
    fun `parseLatestRelease parses tag and url for both channels`() {
        val payload =
            """
            {
              "tag_name": "v1.0.1",
              "html_url": "https://github.com/mr-glemsi/Suwayomi-Server/releases/tag/v1.0.1"
            }
            """.trimIndent()

        val result = AppUpdate.parseLatestRelease(payload)
        assertEquals(2, result.size)
        assertEquals(
            UpdateDataClass("Stable", "v1.0.1", "https://github.com/mr-glemsi/Suwayomi-Server/releases/tag/v1.0.1"),
            result[0],
        )
        assertEquals(
            UpdateDataClass("Preview", "v1.0.1", "https://github.com/mr-glemsi/Suwayomi-Server/releases/tag/v1.0.1"),
            result[1],
        )
    }

    @Test
    fun `parseLatestRelease returns empty list on rate limit or malformed json`() {
        assertTrue(AppUpdate.parseLatestRelease("""{"message":"API rate limit exceeded"}""").isEmpty())
        assertTrue(AppUpdate.parseLatestRelease("not-json").isEmpty())
    }

    @Test
    fun `AppInfo keeps valid extension version format`() {
        val expectedName = BuildConfig.VERSION.removePrefix("v")
        assertTrue(Regex("""\d+\.\d+\.\d+""").matches(expectedName))
        assertEquals(expectedName, AppInfo.getVersionName())
        assertEquals(expectedName.replace(".", "").toInt(), AppInfo.getVersionCode())
    }
}
