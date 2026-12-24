package suwayomi.tachidesk.manga.impl.util.translation

/*
 * Copyright (C) Contributors to the Suwayomi project
 *
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/. */

import eu.kanade.tachiyomi.network.NetworkHelper
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get
import java.util.concurrent.TimeUnit

/**
 * Official DeepL API v2 translation provider (`/v2/translate`).
 * - Automatically routes `:fx` keys to `https://api-free.deepl.com/v2` and Pro keys to `https://api.deepl.com/v2`.
 * - Passes previous bubbles / lookback dialogue via DeepL's `context` parameter for natural continuity.
 * - Requires [LocalOcrService] since DeepL is text-only.
 */
object DeepLTranslationProvider : TranslationProviderClient {
    private val networkHelper: NetworkHelper by lazy { Injekt.get() }
    private val json = Json { ignoreUnknownKeys = true }
    private val jsonMediaType = "application/json; charset=utf-8".toMediaType()

    private fun httpClient() =
        networkHelper.client
            .newBuilder()
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(45, TimeUnit.SECONDS)
            .build()

    internal fun resolveBaseUrl(config: TranslationProviderConfig): String {
        val explicit = config.baseUrl.trim().trimEnd('/')
        if (explicit.isNotEmpty() && !explicit.contains("api-free.deepl.com") && !explicit.contains("api.deepl.com")) {
            return explicit
        }
        return if (config.apiKey.trim().endsWith(":fx")) {
            "https://api-free.deepl.com/v2"
        } else {
            "https://api.deepl.com/v2"
        }
    }

    internal fun mapTargetLang(lang: String): String =
        when (lang.trim().lowercase()) {
            "tr" -> "TR"
            "en" -> "EN-US"
            "es" -> "ES"
            "pt-br" -> "PT-BR"
            "fr" -> "FR"
            "de" -> "DE"
            "it" -> "IT"
            "ru" -> "RU"
            "ar" -> "AR"
            "id" -> "ID"
            "pl" -> "PL"
            "uk" -> "UK"
            "zh-hans" -> "ZH-HANS"
            "zh-hant" -> "ZH-HANT"
            "ja" -> "JA"
            "ko" -> "KO"
            "nl" -> "NL"
            else -> lang.trim().uppercase()
        }

    internal fun mapSourceLang(lang: String): String? =
        when (lang.trim().lowercase()) {
            "", "auto" -> null
            "ko" -> "KO"
            "ja" -> "JA"
            "en" -> "EN"
            "es" -> "ES"
            "zh" -> "ZH"
            else -> lang.trim().uppercase()
        }

    override suspend fun translateBubbles(
        config: TranslationProviderConfig,
        request: VisionTranslationRequest,
    ): List<LlmBubbleTranslation> {
        throw ProviderCallException(
            httpCode = 400,
            message = "DeepL is text-only and requires Local OCR",
        )
    }

    override suspend fun translateTextBubbles(
        config: TranslationProviderConfig,
        request: TextTranslationRequest,
    ): LlmTranslationPayload =
        withContext(Dispatchers.IO) {
            if (config.apiKey.isBlank()) {
                throw ProviderCallException(401, isAuthError = true, message = "DeepL API key is missing")
            }
            val orderedEntries = request.bubbleTexts.entries.toList()
            if (orderedEntries.isEmpty()) {
                return@withContext LlmTranslationPayload()
            }

            val baseUrl = resolveBaseUrl(config)
            val url = "$baseUrl/translate"
            val contextStr =
                buildString {
                    if (request.lookbackLines.isNotEmpty()) {
                        append(request.lookbackLines.takeLast(4).joinToString(" "))
                    }
                    val lockedGlossary = request.seriesContext.glossary.filter { it.isLocked }.take(15)
                    if (lockedGlossary.isNotEmpty()) {
                        if (isNotEmpty()) append(" | ")
                        append("Glossary: ")
                        append(lockedGlossary.joinToString(", ") { "${it.sourceTerm}=${it.translatedTerm}" })
                    }
                }.trim()

            val payload =
                buildJsonObject {
                    put(
                        "text",
                        buildJsonArray {
                            orderedEntries.forEach { (_, orig) ->
                                add(kotlinx.serialization.json.JsonPrimitive(orig))
                            }
                        },
                    )
                    put("target_lang", mapTargetLang(request.targetLang))
                    mapSourceLang(request.sourceLang)?.let { put("source_lang", it) }
                    if (contextStr.isNotEmpty()) {
                        put("context", contextStr)
                    }
                }

            val req =
                Request
                    .Builder()
                    .url(url)
                    .header("Authorization", "DeepL-Auth-Key ${config.apiKey.trim()}")
                    .post(payload.toString().toRequestBody(jsonMediaType))
                    .build()

            httpClient().newCall(req).execute().use { resp ->
                val bodyStr = resp.body.string()
                if (!resp.isSuccessful) {
                    val isQuota = resp.code == 456
                    val exc = classifyHttpError(resp.code, resp.header("Retry-After"), bodyStr, "DeepL")
                    throw ProviderCallException(
                        httpCode = resp.code,
                        retryAfterSec = exc.retryAfterSec,
                        isDailyQuotaExhausted = isQuota || exc.isDailyQuotaExhausted,
                        isAuthError = exc.isAuthError,
                        message = if (isQuota) "DeepL monthly character quota exceeded (HTTP 456)" else exc.message,
                    )
                }
                val root = json.parseToJsonElement(bodyStr).jsonObject
                val translations = root["translations"]?.jsonArray ?: emptyList()
                val bubbles =
                    orderedEntries.mapIndexed { idx, (bubbleId, origText) ->
                        val translated =
                            translations
                                .getOrNull(idx)
                                ?.jsonObject
                                ?.get("text")
                                ?.jsonPrimitive
                                ?.contentOrNull
                                ?.trim()
                                .orEmpty()
                        LlmBubbleTranslation(
                            id = bubbleId,
                            orig = origText,
                            tr = translated,
                            tone = "normal",
                        )
                    }
                LlmTranslationPayload(bubbles = bubbles)
            }
        }

    override suspend fun testConnection(config: TranslationProviderConfig): String =
        withContext(Dispatchers.IO) {
            if (config.apiKey.isBlank()) {
                throw ProviderCallException(401, isAuthError = true, message = "DeepL API key is missing")
            }
            val baseUrl = resolveBaseUrl(config)
            val req =
                Request
                    .Builder()
                    .url("$baseUrl/usage")
                    .header("Authorization", "DeepL-Auth-Key ${config.apiKey.trim()}")
                    .get()
                    .build()

            httpClient().newCall(req).execute().use { resp ->
                val bodyStr = resp.body.string()
                if (!resp.isSuccessful) {
                    throw classifyHttpError(resp.code, resp.header("Retry-After"), bodyStr, "DeepL")
                }
                val root = json.parseToJsonElement(bodyStr).jsonObject
                val used = root["character_count"]?.jsonPrimitive?.contentOrNull ?: "?"
                val limit = root["character_limit"]?.jsonPrimitive?.contentOrNull ?: "?"
                val tier = if (config.apiKey.trim().endsWith(":fx")) "Free" else "Pro"
                "DeepL $tier connected ($used / $limit chars used)"
            }
        }
}
