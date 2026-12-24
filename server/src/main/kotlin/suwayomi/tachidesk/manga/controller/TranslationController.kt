package suwayomi.tachidesk.manga.controller

/*
 * Copyright (C) Contributors to the Suwayomi project
 *
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/. */

import eu.kanade.tachiyomi.network.NetworkHelper
import io.javalin.http.HttpStatus
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import okhttp3.Request
import suwayomi.tachidesk.manga.impl.util.translation.BubbleDetectorService
import suwayomi.tachidesk.manga.impl.util.translation.ImportSeriesMemoryRequest
import suwayomi.tachidesk.manga.impl.util.translation.LiveTranslationService
import suwayomi.tachidesk.manga.impl.util.translation.LocalOcrService
import suwayomi.tachidesk.manga.impl.util.translation.OllamaModelInfo
import suwayomi.tachidesk.manga.impl.util.translation.PatchBubbleRequest
import suwayomi.tachidesk.manga.impl.util.translation.SaveProvidersRequest
import suwayomi.tachidesk.manga.impl.util.translation.SeriesMemoryStore
import suwayomi.tachidesk.manga.impl.util.translation.TranslateBatchRequest
import suwayomi.tachidesk.manga.impl.util.translation.TranslationCacheStore
import suwayomi.tachidesk.manga.impl.util.translation.TranslationProviderStore
import suwayomi.tachidesk.manga.impl.util.translation.TranslationRouter
import suwayomi.tachidesk.manga.impl.util.translation.UpsertGlossaryRequest
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get
import suwayomi.tachidesk.server.JavalinSetup.Attribute
import suwayomi.tachidesk.server.JavalinSetup.future
import suwayomi.tachidesk.server.JavalinSetup.getAttribute
import suwayomi.tachidesk.server.user.requireUser
import suwayomi.tachidesk.server.util.handler
import suwayomi.tachidesk.server.util.pathParam
import suwayomi.tachidesk.server.util.queryParam
import suwayomi.tachidesk.server.util.withOperation

object TranslationController {
    private val json =
        Json {
            ignoreUnknownKeys = true
            encodeDefaults = true
        }

    val translateBatch =
        handler(
            documentWith = {
                withOperation {
                    summary("Translate a batch of chapter pages")
                    description("Detects speech bubbles locally via ONNX and translates them via the configured Vision LLM router.")
                }
            },
            behaviorOf = { ctx ->
                ctx.getAttribute(Attribute.TachideskUser).requireUser()
                val req = json.decodeFromString<TranslateBatchRequest>(ctx.body())
                ctx.future {
                    future { LiveTranslationService.translateBatch(req) }
                        .thenApply { response ->
                            ctx.contentType("application/json")
                            ctx.result(json.encodeToString(response))
                        }
                }
            },
            withResults = {
                httpCode(HttpStatus.OK)
            },
        )

    val cancelJobs =
        handler(
            documentWith = {
                withOperation {
                    summary("Cancel pending translation jobs")
                    description("Cancels in-flight translation requests when the reader navigates away or disables translation.")
                }
            },
            behaviorOf = { ctx ->
                ctx.getAttribute(Attribute.TachideskUser).requireUser()
                LiveTranslationService.cancelPendingJobs()
                ctx.contentType("application/json")
                ctx.result("""{"cancelled":true}""")
            },
            withResults = {
                httpCode(HttpStatus.OK)
            },
        )

    val getProviders =
        handler(
            documentWith = {
                withOperation {
                    summary("List configured translation providers")
                    description("Returns translation providers with masked API keys and live health/cooldown states.")
                }
            },
            behaviorOf = { ctx ->
                ctx.getAttribute(Attribute.TachideskUser).requireUser()
                val views = TranslationRouter.default.getProviderPublicViews()
                ctx.contentType("application/json")
                ctx.result(json.encodeToString(views))
            },
            withResults = {
                httpCode(HttpStatus.OK)
            },
        )

    val saveProviders =
        handler(
            documentWith = {
                withOperation {
                    summary("Save translation provider chain")
                    description("Saves provider order, models, endpoints, and API keys on the server.")
                }
            },
            behaviorOf = { ctx ->
                ctx.getAttribute(Attribute.TachideskUser).requireUser()
                val body = json.decodeFromString<SaveProvidersRequest>(ctx.body())
                TranslationProviderStore.saveProviders(body.providers)
                TranslationRouter.default.resetHealth()
                val views = TranslationRouter.default.getProviderPublicViews()
                ctx.contentType("application/json")
                ctx.result(json.encodeToString(views))
            },
            withResults = {
                httpCode(HttpStatus.OK)
            },
        )

    val testProvider =
        handler(
            pathParam<String>("id"),
            documentWith = {
                withOperation {
                    summary("Test a translation provider")
                    description("Sends a 1-token connectivity check to the specified translation provider.")
                }
            },
            behaviorOf = { ctx, id ->
                ctx.getAttribute(Attribute.TachideskUser).requireUser()
                ctx.future {
                    future { TranslationRouter.default.testProvider(id) }
                        .thenApply { result ->
                            ctx.contentType("application/json")
                            ctx.result(json.encodeToString(result))
                        }
                }
            },
            withResults = {
                httpCode(HttpStatus.OK)
            },
        )

    val getModels =
        handler(
            documentWith = {
                withOperation {
                    summary("Get translation ONNX model statuses")
                    description("Returns installation and download status for local bubble detection models.")
                }
            },
            behaviorOf = { ctx ->
                ctx.getAttribute(Attribute.TachideskUser).requireUser()
                val models = BubbleDetectorService.getModelStatuses() + LocalOcrService.getModelStatuses()
                ctx.contentType("application/json")
                ctx.result(json.encodeToString(models))
            },
            withResults = {
                httpCode(HttpStatus.OK)
            },
        )

    val downloadModel =
        handler(
            pathParam<String>("modelId"),
            documentWith = {
                withOperation {
                    summary("Download a translation ONNX model")
                    description("Downloads and verifies the specified local ONNX model.")
                }
            },
            behaviorOf = { ctx, modelId ->
                ctx.getAttribute(Attribute.TachideskUser).requireUser()
                ctx.future {
                    future {
                        if (LocalOcrService.supportsModelId(modelId)) {
                            LocalOcrService.downloadModel(modelId)
                        } else {
                            BubbleDetectorService.downloadModel(modelId)
                        }
                    }.thenApply { status ->
                        ctx.contentType("application/json")
                        ctx.result(json.encodeToString(status))
                    }
                }
            },
            withResults = {
                httpCode(HttpStatus.OK)
            },
        )

    val deleteModel =
        handler(
            pathParam<String>("modelId"),
            documentWith = {
                withOperation {
                    summary("Delete a translation ONNX model")
                    description("Removes the specified local ONNX model from disk.")
                }
            },
            behaviorOf = { ctx, modelId ->
                ctx.getAttribute(Attribute.TachideskUser).requireUser()
                ctx.future {
                    future {
                        if (LocalOcrService.supportsModelId(modelId)) {
                            LocalOcrService.deleteModel(modelId)
                        } else {
                            BubbleDetectorService.deleteModel(modelId)
                        }
                    }.thenApply { status ->
                        ctx.contentType("application/json")
                        ctx.result(json.encodeToString(status))
                    }
                }
            },
            withResults = {
                httpCode(HttpStatus.OK)
            },
        )

    val patchCachedBubble =
        handler(
            pathParam<Int>("chapterId"),
            pathParam<Int>("pageIndex"),
            pathParam<Int>("bubbleId"),
            documentWith = {
                withOperation {
                    summary("Update a single cached bubble translation")
                    description("Updates the translated text for a bubble in the local translation cache.")
                }
            },
            behaviorOf = { ctx, chapterId, pageIndex, bubbleId ->
                ctx.getAttribute(Attribute.TachideskUser).requireUser()
                val req = json.decodeFromString<PatchBubbleRequest>(ctx.body())
                val updated =
                    TranslationCacheStore.patchBubbleTranslation(
                        chapterId = chapterId,
                        pageIndex = pageIndex,
                        bubbleId = bubbleId,
                        targetLang = req.targetLang,
                        newTranslatedText = req.translatedText,
                    )
                if (updated == null) {
                    ctx.status(HttpStatus.NOT_FOUND)
                } else {
                    ctx.contentType("application/json")
                    ctx.result(json.encodeToString(updated))
                }
            },
            withResults = {
                httpCode(HttpStatus.OK)
                httpCode(HttpStatus.NOT_FOUND)
            },
        )

    val deleteChapterCache =
        handler(
            pathParam<Int>("chapterId"),
            documentWith = {
                withOperation {
                    summary("Clear chapter translation cache")
                    description("Deletes cached page translations for a chapter so it can be re-translated.")
                }
            },
            behaviorOf = { ctx, chapterId ->
                ctx.getAttribute(Attribute.TachideskUser).requireUser()
                val deleted = TranslationCacheStore.deleteChapterCache(chapterId)
                ctx.contentType("application/json")
                ctx.result("""{"deleted":$deleted}""")
            },
            withResults = {
                httpCode(HttpStatus.OK)
            },
        )

    val getSeriesMemory =
        handler(
            pathParam<Int>("mangaId"),
            queryParam<String?>("targetLang"),
            documentWith = {
                withOperation {
                    summary("Get living series translation memory")
                    description("Returns glossary, character voice rules, and chapter/arc summaries for a series.")
                }
            },
            behaviorOf = { ctx, mangaId, targetLang ->
                ctx.getAttribute(Attribute.TachideskUser).requireUser()
                val lang = targetLang?.trim()?.ifEmpty { "tr" } ?: "tr"
                val memory = SeriesMemoryStore.default.getMemory(mangaId, lang)
                ctx.contentType("application/json")
                ctx.result(json.encodeToString(memory))
            },
            withResults = {
                httpCode(HttpStatus.OK)
            },
        )

    val upsertGlossary =
        handler(
            pathParam<Int>("mangaId"),
            documentWith = {
                withOperation {
                    summary("Add, edit, or lock a series glossary term")
                    description("Creates or updates a glossary term. Locked terms cannot be overwritten by LLMs.")
                }
            },
            behaviorOf = { ctx, mangaId ->
                ctx.getAttribute(Attribute.TachideskUser).requireUser()
                val req = json.decodeFromString<UpsertGlossaryRequest>(ctx.body())
                val entry =
                    SeriesMemoryStore.default.upsertGlossaryEntry(
                        mangaId = mangaId,
                        targetLang = req.targetLang.trim().ifEmpty { "tr" },
                        sourceTerm = req.sourceTerm,
                        translatedTerm = req.translatedTerm,
                        termType = req.termType,
                        notes = req.notes,
                        isLocked = req.isLocked,
                        fromUser = true,
                    )
                if (entry == null) {
                    ctx.status(HttpStatus.BAD_REQUEST)
                } else {
                    ctx.contentType("application/json")
                    ctx.result(json.encodeToString(entry))
                }
            },
            withResults = {
                httpCode(HttpStatus.OK)
                httpCode(HttpStatus.BAD_REQUEST)
            },
        )

    val deleteGlossary =
        handler(
            pathParam<Int>("mangaId"),
            pathParam<Long>("entryId"),
            documentWith = {
                withOperation {
                    summary("Delete a series glossary term")
                    description("Deletes a specific glossary entry from the series memory.")
                }
            },
            behaviorOf = { ctx, mangaId, entryId ->
                ctx.getAttribute(Attribute.TachideskUser).requireUser()
                val deleted = SeriesMemoryStore.default.deleteGlossaryEntry(mangaId, entryId)
                ctx.contentType("application/json")
                ctx.result("""{"deleted":$deleted}""")
            },
            withResults = {
                httpCode(HttpStatus.OK)
            },
        )

    val importSeriesMemory =
        handler(
            pathParam<Int>("mangaId"),
            documentWith = {
                withOperation {
                    summary("Import series glossary and character rules")
                    description("Bulk imports glossary terms and character voices from JSON.")
                }
            },
            behaviorOf = { ctx, mangaId ->
                ctx.getAttribute(Attribute.TachideskUser).requireUser()
                val req = json.decodeFromString<ImportSeriesMemoryRequest>(ctx.body())
                val updated =
                    SeriesMemoryStore.default.importMemory(
                        mangaId = mangaId,
                        targetLang = req.targetLang.trim().ifEmpty { "tr" },
                        payload = req,
                    )
                ctx.contentType("application/json")
                ctx.result(json.encodeToString(updated))
            },
            withResults = {
                httpCode(HttpStatus.OK)
            },
        )

    val listOllamaModels =
        handler(
            queryParam<String?>("baseUrl"),
            documentWith = {
                withOperation {
                    summary("Discover locally installed Ollama models")
                    description("Queries Ollama GET /api/tags so users can select a local model in one click.")
                }
            },
            behaviorOf = { ctx, baseUrl ->
                ctx.getAttribute(Attribute.TachideskUser).requireUser()
                val normalizedBase =
                    (baseUrl?.trim()?.ifEmpty { "http://localhost:11434" } ?: "http://localhost:11434")
                        .trimEnd('/')
                        .removeSuffix("/v1")
                ctx.future {
                    future {
                        withContext(Dispatchers.IO) {
                            val networkHelper: NetworkHelper = Injekt.get()
                            val req = Request.Builder().url("$normalizedBase/api/tags").get().build()
                            networkHelper.client.newCall(req).execute().use { resp ->
                                if (!resp.isSuccessful) {
                                    throw IllegalStateException("Ollama returned HTTP ${resp.code}")
                                }
                                val root = json.parseToJsonElement(resp.body.string()).jsonObject
                                root["models"]?.jsonArray?.mapNotNull { el ->
                                    val obj = el.jsonObject
                                    val name = obj["name"]?.jsonPrimitive?.contentOrNull ?: return@mapNotNull null
                                    val size = obj["size"]?.jsonPrimitive?.longOrNull ?: 0L
                                    OllamaModelInfo(name = name, sizeBytes = size)
                                } ?: emptyList()
                            }
                        }
                    }.thenApply { list ->
                        ctx.contentType("application/json")
                        ctx.result(json.encodeToString(list))
                    }
                }
            },
            withResults = {
                httpCode(HttpStatus.OK)
            },
        )
}
