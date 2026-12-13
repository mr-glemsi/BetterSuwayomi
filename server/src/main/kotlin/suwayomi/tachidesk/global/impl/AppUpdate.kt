package suwayomi.tachidesk.global.impl

import eu.kanade.tachiyomi.network.GET
import eu.kanade.tachiyomi.network.NetworkHelper
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import suwayomi.tachidesk.manga.impl.util.network.await
import uy.kohesive.injekt.injectLazy

/*
 * Copyright (C) Contributors to the Suwayomi project
 *
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/. */

data class UpdateDataClass(
    /** [channel] mirrors [suwayomi.tachidesk.server.BuildConfig.BUILD_TYPE] */
    val channel: String,
    val tag: String,
    val url: String,
)

object AppUpdate {
    private const val LATEST_RELEASE_URL = "https://api.github.com/repos/mr-glemsi/Suwayomi-Server/releases/latest"
    private const val FALLBACK_RELEASE_URL = "https://github.com/mr-glemsi/Suwayomi-Server/releases/latest"

    private val json: Json by injectLazy()
    private val network: NetworkHelper by injectLazy()

    internal fun parseLatestRelease(jsonBody: String): List<UpdateDataClass> {
        val releaseJson = runCatching { json.parseToJsonElement(jsonBody).jsonObject }.getOrNull() ?: return emptyList()
        val tag =
            releaseJson["tag_name"]
                ?.jsonPrimitive
                ?.content
                ?.trim()
                ?.takeIf { it.isNotEmpty() }
                ?: return emptyList()
        val url =
            releaseJson["html_url"]
                ?.jsonPrimitive
                ?.content
                ?.trim()
                ?.takeIf { it.isNotEmpty() }
                ?: FALLBACK_RELEASE_URL

        return listOf(
            UpdateDataClass("Stable", tag, url),
            UpdateDataClass("Preview", tag, url),
        )
    }

    suspend fun checkUpdate(): List<UpdateDataClass> =
        network.client
            .newCall(GET(LATEST_RELEASE_URL))
            .await()
            .use { response ->
                if (!response.isSuccessful) {
                    return emptyList()
                }
                parseLatestRelease(response.body.string())
            }
}
