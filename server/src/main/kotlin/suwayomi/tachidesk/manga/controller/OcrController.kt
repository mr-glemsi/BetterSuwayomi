package suwayomi.tachidesk.manga.controller

/*
 * Copyright (C) Contributors to the Suwayomi project
 *
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/. */

import io.javalin.http.HttpStatus
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.future.future
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import suwayomi.tachidesk.manga.impl.util.translation.BubbleDetectorService
import suwayomi.tachidesk.manga.impl.util.translation.LocalOcrService
import suwayomi.tachidesk.manga.impl.util.translation.OcrBatchRequest
import suwayomi.tachidesk.manga.impl.util.translation.OcrCacheStore
import suwayomi.tachidesk.manga.impl.util.translation.SelectableOcrService
import suwayomi.tachidesk.server.JavalinSetup.future
import suwayomi.tachidesk.server.util.handler
import suwayomi.tachidesk.server.util.pathParam
import suwayomi.tachidesk.server.util.withOperation

object OcrController {
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private fun writeJsonError(
        ctx: io.javalin.http.Context,
        status: HttpStatus,
        message: String,
    ) {
        val body = buildJsonObject { put("error", message) }.toString()
        ctx.status(status).contentType("application/json").result(body)
    }

    val ocrBatch =
        handler(
            documentWith = {
                withOperation {
                    summary("Run local selectable OCR on a batch of chapter pages")
                    description("Detects speech bubbles and recognizes line-by-line text locally for selectable overlays.")
                }
            },
            behaviorOf = { ctx ->
                val rawBody = ctx.body()
                val req =
                    runCatching { json.decodeFromString<OcrBatchRequest>(rawBody) }
                        .getOrElse {
                            writeJsonError(ctx, HttpStatus.BAD_REQUEST, "Invalid OCR batch request: ${it.message}")
                            return@handler
                        }
                ctx.future {
                    scope.future {
                        try {
                            val response = SelectableOcrService.processBatch(req)
                            ctx.contentType("application/json").result(json.encodeToString(response))
                        } catch (_: CancellationException) {
                            writeJsonError(ctx, HttpStatus.SERVICE_UNAVAILABLE, "OCR job cancelled")
                        } catch (e: Exception) {
                            writeJsonError(ctx, HttpStatus.INTERNAL_SERVER_ERROR, e.message ?: "OCR failed")
                        }
                    }
                }
            },
            withResults = {},
        )

    val cancelJobs =
        handler(
            documentWith = {
                withOperation { summary("Cancel pending local OCR jobs") }
            },
            behaviorOf = { ctx ->
                SelectableOcrService.cancelPendingJobs()
                ctx.contentType("application/json").result("""{"ok":true}""")
            },
            withResults = {},
        )

    val getModels =
        handler(
            documentWith = {
                withOperation { summary("Get local OCR and bubble detector model statuses") }
            },
            behaviorOf = { ctx ->
                val models = BubbleDetectorService.getModelStatuses() + LocalOcrService.getModelStatuses()
                ctx.contentType("application/json").result(json.encodeToString(models))
            },
            withResults = {},
        )

    val downloadModel =
        handler(
            pathParam<String>("modelId"),
            documentWith = {
                withOperation { summary("Download a local OCR or bubble detector model") }
            },
            behaviorOf = { ctx, modelId ->
                ctx.future {
                    scope.future {
                        try {
                            val status =
                                if (LocalOcrService.supportsModelId(modelId)) {
                                    LocalOcrService.downloadModel(modelId)
                                } else {
                                    BubbleDetectorService.downloadModel(modelId)
                                }
                            ctx.contentType("application/json").result(json.encodeToString(status))
                        } catch (e: Exception) {
                            writeJsonError(ctx, HttpStatus.INTERNAL_SERVER_ERROR, e.message ?: "Download failed")
                        }
                    }
                }
            },
            withResults = {},
        )

    val deleteModel =
        handler(
            pathParam<String>("modelId"),
            documentWith = {
                withOperation { summary("Delete a local OCR or bubble detector model") }
            },
            behaviorOf = { ctx, modelId ->
                ctx.future {
                    scope.future {
                        try {
                            val status =
                                if (LocalOcrService.supportsModelId(modelId)) {
                                    LocalOcrService.deleteModel(modelId)
                                } else {
                                    BubbleDetectorService.deleteModel(modelId)
                                }
                            ctx.contentType("application/json").result(json.encodeToString(status))
                        } catch (e: Exception) {
                            writeJsonError(ctx, HttpStatus.INTERNAL_SERVER_ERROR, e.message ?: "Delete failed")
                        }
                    }
                }
            },
            withResults = {},
        )

    val deleteChapterCache =
        handler(
            pathParam<Int>("chapterId"),
            documentWith = {
                withOperation { summary("Clear cached OCR text for a chapter") }
            },
            behaviorOf = { ctx, chapterId ->
                val deleted = OcrCacheStore.deleteChapterCache(chapterId)
                ctx.contentType("application/json").result("""{"deleted":$deleted}""")
            },
            withResults = {},
        )

    val clearAllCache =
        handler(
            documentWith = {
                withOperation { summary("Clear all cached OCR text") }
            },
            behaviorOf = { ctx ->
                val deleted = OcrCacheStore.clearAllCache()
                ctx.contentType("application/json").result("""{"deleted":$deleted}""")
            },
            withResults = {},
        )
}
