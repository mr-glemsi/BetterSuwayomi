package suwayomi.tachidesk.manga.impl.util.translation

/*
 * Copyright (C) Contributors to the Suwayomi project
 *
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/. */

import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.jetbrains.exposed.v1.core.and
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.jdbc.select
import org.jetbrains.exposed.v1.jdbc.transactions.transaction
import suwayomi.tachidesk.manga.impl.Page
import suwayomi.tachidesk.manga.model.table.ChapterTable
import java.io.ByteArrayInputStream
import java.security.MessageDigest
import java.util.concurrent.atomic.AtomicLong
import javax.imageio.ImageIO

/**
 * Orchestrates local selectable OCR overlays:
 * - Instant H2 cache hits (0 ms)
 * - `BubbleDetectorService` bounding boxes (without expensive mask PNG generation)
 * - `LocalOcrService` line-aligned text recognition
 */
object SelectableOcrService {
    private val logger = KotlinLogging.logger {}
    private val cancelGeneration = AtomicLong(0L)
    private const val MAX_BATCH_PAGES = 4

    fun cancelPendingJobs() {
        cancelGeneration.incrementAndGet()
    }

    private fun resolveChapterId(
        mangaId: Int,
        chapterId: Int?,
        chapterIndex: Int?,
    ): Int {
        if (chapterId != null && chapterId > 0) return chapterId
        require(chapterIndex != null) { "Either chapterId or chapterIndex must be provided" }
        return transaction {
            ChapterTable
                .select(ChapterTable.id)
                .where { (ChapterTable.manga eq mangaId) and (ChapterTable.sourceOrder eq chapterIndex) }
                .first()[ChapterTable.id]
                .value
        }
    }

    private fun sha256Hex(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    suspend fun processBatch(request: OcrBatchRequest): OcrBatchResponse {
        val genAtStart = cancelGeneration.get()
        val resolvedChapterId = resolveChapterId(request.mangaId, request.chapterId, request.chapterIndex)
        val ocrLang = request.ocrLang.trim().lowercase().ifEmpty { "en" }
        val readingMode = request.readingMode.trim().uppercase().ifEmpty { "WEBTOON" }
        val orderedIndices = request.pageIndices.distinct().sorted().take(MAX_BATCH_PAGES)

        val pages = ArrayList<OcrPageResult>(orderedIndices.size)
        var lastModelUsed: String? = null

        for (pageIndex in orderedIndices) {
            if (cancelGeneration.get() != genAtStart) {
                throw CancellationException("OCR cancelled")
            }

            if (!request.forceRefresh) {
                val cached = OcrCacheStore.getPageCache(resolvedChapterId, pageIndex, ocrLang)
                if (cached != null) {
                    pages.add(cached)
                    if (cached.modelUsed != null) lastModelUsed = cached.modelUsed
                    continue
                }
            }

            val pageResult =
                try {
                    processSinglePage(
                        mangaId = request.mangaId,
                        chapterId = resolvedChapterId,
                        pageIndex = pageIndex,
                        ocrLang = ocrLang,
                        readingMode = readingMode,
                        genAtStart = genAtStart,
                    )
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    logger.warn(e) { "Selectable OCR failed for ch=$resolvedChapterId page=$pageIndex" }
                    OcrPageResult(
                        pageIndex = pageIndex,
                        imageWidth = 0,
                        imageHeight = 0,
                        bubbles = emptyList(),
                        error = e.message ?: "OCR failed",
                    )
                }

            if (pageResult.modelUsed != null) lastModelUsed = pageResult.modelUsed
            pages.add(pageResult)
        }

        return OcrBatchResponse(
            chapterId = resolvedChapterId,
            ocrLang = ocrLang,
            pages = pages,
            modelUsed = lastModelUsed,
        )
    }

    private suspend fun processSinglePage(
        mangaId: Int,
        chapterId: Int,
        pageIndex: Int,
        ocrLang: String,
        readingMode: String,
        genAtStart: Long,
    ): OcrPageResult {
        val (pageStream, _) =
            withContext(Dispatchers.IO) {
                Page.getPageImage(
                    mangaId = mangaId,
                    chapterId = chapterId,
                    index = pageIndex,
                    allowMemoryCacheOnly = true,
                )
            }
        val imageBytes = withContext(Dispatchers.IO) { pageStream.use { it.readBytes() } }
        val imageHash = sha256Hex(imageBytes)

        val image =
            withContext(Dispatchers.IO) {
                ImageIO.read(ByteArrayInputStream(imageBytes))
            } ?: throw IllegalStateException("Could not decode image bytes for page $pageIndex")

        if (cancelGeneration.get() != genAtStart) {
            throw CancellationException("OCR cancelled")
        }

        val detected =
            BubbleDetectorService.detectBubbles(
                image = image,
                readingMode = readingMode,
                includeMasks = false,
            )

        if (cancelGeneration.get() != genAtStart) {
            throw CancellationException("OCR cancelled")
        }

        val (bubbles, modelUsed) =
            LocalOcrService.recognizePageBubbles(
                image = image,
                bubbles = detected,
                ocrLang = ocrLang,
            )

        val result =
            OcrPageResult(
                pageIndex = pageIndex,
                imageWidth = image.width,
                imageHeight = image.height,
                bubbles = bubbles,
                modelUsed = modelUsed,
                cached = false,
            )

        OcrCacheStore.putPageCache(
            mangaId = mangaId,
            chapterId = chapterId,
            pageIndex = pageIndex,
            ocrLang = ocrLang,
            imageHash = imageHash,
            result = result,
        )
        return result
    }

    /**
     * Produces (or serves from disk cache) a text-erased JPEG copy of a page for clean browser-translated
     * reading: flat bubbles use fast outline-safe erasure, while stamped/textured regions use LaMa ONNX
     * (or boundary diffusion fallback when LaMa is not installed).
     */
    suspend fun getCleanPageImage(
        mangaId: Int,
        chapterId: Int?,
        chapterIndex: Int?,
        pageIndex: Int,
        ocrLang: String,
    ): Pair<ByteArray, String> {
        val resolvedChapterId = resolveChapterId(mangaId, chapterId, chapterIndex)
        val normLang = ocrLang.trim().lowercase().ifEmpty { "en" }

        val (pageStream, mimeType) =
            withContext(Dispatchers.IO) {
                Page.getPageImage(
                    mangaId = mangaId,
                    chapterId = resolvedChapterId,
                    index = pageIndex,
                    allowMemoryCacheOnly = true,
                )
            }
        val imageBytes = withContext(Dispatchers.IO) { pageStream.use { it.readBytes() } }
        val imageHash = sha256Hex(imageBytes)
        val hashPrefix = imageHash.take(12)

        LocalInpaintService.getCachedCleanPageBytes(resolvedChapterId, pageIndex, normLang, hashPrefix)?.let { cached ->
            return cached to "image/jpeg"
        }

        val genAtStart = cancelGeneration.get()
        val ocrResult =
            OcrCacheStore.getPageCache(resolvedChapterId, pageIndex, normLang, expectedImageHash = imageHash)
                ?: processSinglePage(
                    mangaId = mangaId,
                    chapterId = resolvedChapterId,
                    pageIndex = pageIndex,
                    ocrLang = normLang,
                    readingMode = "WEBTOON",
                    genAtStart = genAtStart,
                )

        if (ocrResult.bubbles.isEmpty()) {
            return imageBytes to mimeType
        }

        val decoded =
            withContext(Dispatchers.IO) {
                ImageIO.read(ByteArrayInputStream(imageBytes))
            } ?: return imageBytes to mimeType

        val cleaned = LocalInpaintService.cleanPage(decoded, ocrResult.bubbles)
        val encoded = withContext(Dispatchers.Default) { LocalInpaintService.encodeJpeg(cleaned) }
        LocalInpaintService.putCachedCleanPageBytes(resolvedChapterId, pageIndex, normLang, hashPrefix, encoded)
        return encoded to "image/jpeg"
    }
}
