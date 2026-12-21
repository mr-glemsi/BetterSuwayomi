package suwayomi.tachidesk.manga.controller

/*
 * Copyright (C) Contributors to the Suwayomi project
 *
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/. */

import io.javalin.http.HandlerType
import io.javalin.http.HttpStatus
import kotlinx.serialization.json.Json
import suwayomi.tachidesk.manga.impl.Chapter
import suwayomi.tachidesk.manga.impl.ChapterDownloadHelper
import suwayomi.tachidesk.manga.impl.Manga
import suwayomi.tachidesk.manga.impl.Page
import suwayomi.tachidesk.manga.impl.sync.KoreaderSyncService
import suwayomi.tachidesk.manga.impl.util.storage.AiColorizeService
import suwayomi.tachidesk.manga.impl.util.storage.AiOverloadException
import suwayomi.tachidesk.manga.impl.util.storage.AiUpscaleService
import java.io.FileInputStream
import suwayomi.tachidesk.server.JavalinSetup.Attribute
import suwayomi.tachidesk.server.JavalinSetup.future
import suwayomi.tachidesk.server.JavalinSetup.getAttribute
import suwayomi.tachidesk.server.settings.userConfig
import suwayomi.tachidesk.server.settings.value
import suwayomi.tachidesk.server.user.requireUser
import suwayomi.tachidesk.server.user.requireUserWithBasicFallback
import suwayomi.tachidesk.server.util.handler
import suwayomi.tachidesk.server.util.pathParam
import suwayomi.tachidesk.server.util.queryParam
import suwayomi.tachidesk.server.util.withOperation
import uy.kohesive.injekt.injectLazy
import kotlin.time.Duration.Companion.days

object MangaController {
    private val json: Json by injectLazy()

    /** manga thumbnail */
    val thumbnail =
        handler(
            pathParam<Int>("mangaId"),
            queryParam<Boolean?>("opds"),
            documentWith = {
                withOperation {
                    summary("Get a manga thumbnail")
                    description("Get a manga thumbnail from the source or the cache.")
                }
            },
            behaviorOf = { ctx, mangaId, opds ->
                if (opds == true) {
                    ctx.getAttribute(Attribute.TachideskUser).requireUserWithBasicFallback(ctx)
                } else {
                    ctx.getAttribute(Attribute.TachideskUser).requireUser()
                }
                ctx.future {
                    future { Manga.getMangaThumbnail(mangaId) }
                        .thenApply {
                            ctx.header("content-type", it.second)
                            val httpCacheSeconds = 1.days.inWholeSeconds
                            ctx.header("cache-control", "max-age=$httpCacheSeconds")
                            ctx.result(it.first)
                        }
                }
            },
            withResults = {
                image(HttpStatus.OK)
                httpCode(HttpStatus.NOT_FOUND)
            },
        )

    /** get page at index "index" */
    val pageRetrieve =
        handler(
            pathParam<Int>("mangaId"),
            pathParam<Int>("chapterIndex"),
            pathParam<Int>("index"),
            queryParam<Boolean?>("updateProgress"),
            queryParam<String?>("format"),
            queryParam<Boolean?>("opds"),
            queryParam<String?>("upscale"),
            queryParam<String?>("upscaleModel"),
            queryParam<String?>("colorize"),
            queryParam<String?>("colorizeModel"),
            documentWith = {
                withOperation {
                    summary("Get a chapter page")
                    description(
                        "Get a chapter page for a given index. Cache use can be disabled so it only retrieves it directly from the source.",
                    )
                }
            },
            behaviorOf = {
                ctx,
                mangaId,
                chapterIndex,
                index,
                updateProgress,
                format,
                opds,
                upscale,
                upscaleModel,
                colorize,
                colorizeModel,
                ->
                val userId =
                    if (opds == true) {
                        ctx.getAttribute(Attribute.TachideskUser).requireUserWithBasicFallback(ctx)
                    } else {
                        ctx.getAttribute(Attribute.TachideskUser).requireUser()
                    }
                ctx.future {
                    future {
                        Page.getPageImageServeWithMeta(
                            userId = userId,
                            mangaId = mangaId,
                            chapterIndex = chapterIndex,
                            index = index,
                            format = format,
                            upscale = upscale,
                            upscaleModel = upscaleModel,
                            colorize = colorize,
                            colorizeModel = colorizeModel,
                        )
                    }.thenApply { served ->
                        ctx.header("content-type", served.mime)
                        served.upscaleStatus?.let { status ->
                            ctx.header("X-AI-Upscale", status)
                        }
                        val httpCacheSeconds = if (served.upscaleStatus == "failed") 0L else 1.days.inWholeSeconds
                        ctx.header("cache-control", if (httpCacheSeconds == 0L) "no-store" else "max-age=$httpCacheSeconds")
                        ctx.result(served.stream)

                        if (updateProgress == true) {
                            val chapterId = Chapter.updateChapterProgress(userId, mangaId, chapterIndex, pageNo = index)
                            // Sync progress with KoreaderSync if chapter update was successful
                            if (chapterId != -1) {
                                KoreaderSyncService.schedulePushProgress(userId, chapterId)
                            }
                        }
                    }.exceptionally { throwable ->
                        val overload =
                            (throwable as? AiOverloadException)
                                ?: (throwable.cause as? AiOverloadException)
                        if (overload != null) {
                            ctx.status(HttpStatus.SERVICE_UNAVAILABLE)
                            ctx.header("X-AI-Overload", "true")
                            ctx.header("X-AI-Overload-Ms", overload.elapsedMs.toString())
                            ctx.contentType("application/json")
                            ctx.result("""{"overload":true,"modelId":"${overload.modelId}","elapsedMs":${overload.elapsedMs}}""")
                        } else {
                            throw (throwable as? RuntimeException) ?: RuntimeException(throwable)
                        }
                    }
                }
            },
            withResults = {
                image(HttpStatus.OK)
                httpCode(HttpStatus.NOT_FOUND)
            },
        )

    val downloadChapter =
        handler(
            pathParam<Int>("chapterId"),
            queryParam<Boolean?>("markAsRead"),
            queryParam<Boolean?>("opds"),
            documentWith = {
                withOperation {
                    summary("Download chapter as CBZ")
                    description("Get the CBZ file of the specified chapter, or its metadata via a HEAD request.")
                }
            },
            behaviorOf = { ctx, chapterId, markAsRead, opds ->
                val userId =
                    if (opds == true) {
                        ctx.getAttribute(Attribute.TachideskUser).requireUserWithBasicFallback(ctx)
                    } else {
                        ctx.getAttribute(Attribute.TachideskUser).requireUser()
                    }
                ctx.disableCompression()
                val contentType = userConfig.opdsCbzMimetype.value(userId).mediaType
                if (ctx.method() == HandlerType.HEAD) {
                    ctx.future {
                        future { ChapterDownloadHelper.getCbzMetadataForDownload(chapterId) }
                            .thenApply { (fileName, fileSize) ->
                                ctx.header("Content-Type", contentType)
                                ctx.header("Content-Disposition", "attachment; filename=\"$fileName\"")
                                ctx.header("Content-Length", fileSize.toString())
                                ctx.status(HttpStatus.OK)
                            }
                    }
                } else {
                    val shouldMarkAsRead = markAsRead ?: false
                    ctx.future {
                        future { ChapterDownloadHelper.getCbzForDownload(userId, chapterId, shouldMarkAsRead) }
                            .thenApply { (inputStream, fileName, fileSize) ->
                                ctx.header("Content-Type", contentType)
                                ctx.header("Content-Disposition", "attachment; filename=\"$fileName\"")
                                ctx.header("Content-Length", fileSize.toString())
                                ctx.result(inputStream)
                            }
                    }
                }
            },
            withResults = {
                httpCode(HttpStatus.OK)
                httpCode(HttpStatus.NOT_FOUND)
            },
        )

    /** pre-warm a micro-batch of chapter pages in one Vulkan process */
    val upscaleBatch =
        handler(
            pathParam<Int>("mangaId"),
            pathParam<Int>("chapterIndex"),
            queryParam<String?>("pages"),
            queryParam<String?>("mode"),
            queryParam<String?>("model"),
            documentWith = {
                withOperation {
                    summary("Pre-warm AI upscale batch")
                    description("Upscale up to 6 chapter pages in a single native GPU batch into cache.")
                }
            },
            behaviorOf = { ctx, mangaId, chapterIndex, pages, mode, model ->
                ctx.getAttribute(Attribute.TachideskUser).requireUser()
                val indices =
                    pages
                        .orEmpty()
                        .split(",")
                        .mapNotNull { it.trim().toIntOrNull() }
                        .distinct()
                        .take(10)
                ctx.future {
                    future {
                        Page.prewarmUpscaleBatch(
                            mangaId = mangaId,
                            chapterIndex = chapterIndex,
                            pageIndices = indices,
                            upscale = mode ?: "balanced",
                            upscaleModel = model,
                        )
                    }.thenApply { count ->
                        ctx.contentType("application/json")
                        ctx.result("""{"processed":$count}""")
                    }
                }
            },
            withResults = {
                httpCode(HttpStatus.OK)
            },
        )

    /** serve a locally downloaded ONNX AI model file */
    val aiModelAsset =
        handler(
            pathParam<String>("modelId"),
            pathParam<String>("fileName"),
            documentWith = {
                withOperation {
                    summary("Get local AI model file")
                    description("Stream a downloaded ONNX/binary AI model asset from server storage.")
                }
            },
            behaviorOf = { ctx, modelId, fileName ->
                ctx.getAttribute(Attribute.TachideskUser).requireUser()
                val file = AiUpscaleService.resolveOnnxModelFile(modelId, fileName)
                if (file == null) {
                    ctx.status(HttpStatus.NOT_FOUND)
                } else {
                    ctx.disableCompression()
                    ctx.header("content-type", "application/octet-stream")
                    ctx.header("content-length", file.length().toString())
                    ctx.header("cache-control", "public, max-age=31536000, immutable")
                    ctx.result(FileInputStream(file).buffered())
                }
            },
            withResults = {
                httpCode(HttpStatus.OK)
                httpCode(HttpStatus.NOT_FOUND)
            },
        )

    /** serve a locally cached onnxruntime-web runtime file (.mjs / .wasm) */
    val aiRuntimeAsset =
        handler(
            pathParam<String>("fileName"),
            documentWith = {
                withOperation {
                    summary("Get local AI runtime file")
                    description("Stream a downloaded onnxruntime-web WASM/MJS file from server storage.")
                }
            },
            behaviorOf = { ctx, fileName ->
                ctx.getAttribute(Attribute.TachideskUser).requireUser()
                ctx.future {
                    future { AiUpscaleService.resolveOrFetchOnnxRuntimeFile(fileName) }
                        .thenApply { file ->
                            if (file == null) {
                                ctx.status(HttpStatus.NOT_FOUND)
                            } else {
                                ctx.disableCompression()
                                val mime =
                                    when {
                                        fileName.endsWith(".wasm") -> "application/wasm"
                                        fileName.endsWith(".mjs") || fileName.endsWith(".js") -> "text/javascript"
                                        else -> "application/octet-stream"
                                    }
                                ctx.header("content-type", mime)
                                ctx.header("content-length", file.length().toString())
                                ctx.header("cache-control", "public, max-age=31536000, immutable")
                                ctx.result(FileInputStream(file).buffered())
                            }
                        }
                }
            },
            withResults = {
                httpCode(HttpStatus.OK)
                httpCode(HttpStatus.NOT_FOUND)
            },
        )

    /** immediately kill active AI jobs on the server (optionally scoped to upscale or colorize) */
    val aiCancelJobs =
        handler(
            queryParam<String?>("scope"),
            documentWith = {
                withOperation {
                    summary("Cancel active AI GPU jobs")
                    description("Forcibly terminates running native GPU AI jobs immediately.")
                }
            },
            behaviorOf = { ctx, scope ->
                ctx.getAttribute(Attribute.TachideskUser).requireUser()
                val killed =
                    when (scope?.trim()?.lowercase()) {
                        "upscale" -> AiUpscaleService.cancelActiveJobs(includeColorize = false)
                        "colorize" -> {
                            AiColorizeService.cancelActiveJobs()
                            0
                        }
                        else -> AiUpscaleService.cancelActiveJobs(includeColorize = true)
                    }
                ctx.contentType("application/json")
                ctx.result("""{"killed":$killed}""")
            },
            withResults = {
                httpCode(HttpStatus.OK)
            },
        )

    /** evict cached upscaled pages for a finished chapter from RAM and disk */
    val aiEvictChapter =
        handler(
            pathParam<Int>("chapterId"),
            documentWith = {
                withOperation {
                    summary("Evict chapter AI cache")
                    description("Frees RAM and disk AI upscale cache for a finished chapter.")
                }
            },
            behaviorOf = { ctx, chapterId ->
                ctx.getAttribute(Attribute.TachideskUser).requireUser()
                val removed = AiUpscaleService.evictChapterCache(chapterId)
                ctx.contentType("application/json")
                ctx.result("""{"removed":$removed}""")
            },
            withResults = {
                httpCode(HttpStatus.OK)
            },
        )
}
