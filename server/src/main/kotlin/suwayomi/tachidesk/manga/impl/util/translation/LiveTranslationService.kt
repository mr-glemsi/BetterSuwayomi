package suwayomi.tachidesk.manga.impl.util.translation

/*
 * Copyright (C) Contributors to the Suwayomi project
 *
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/. */

import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.jetbrains.exposed.v1.core.and
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.jdbc.select
import org.jetbrains.exposed.v1.jdbc.transactions.transaction
import suwayomi.tachidesk.manga.impl.Page
import suwayomi.tachidesk.manga.model.table.ChapterTable
import java.awt.image.BufferedImage
import java.io.ByteArrayInputStream
import java.security.MessageDigest
import java.util.concurrent.atomic.AtomicLong
import javax.imageio.ImageIO

/**
 * Orchestrates Phase 2 live translation:
 * - Instant SQL cache hits
 * - [N-2, N-1] lookback dialogue context injection (~150 tokens)
 * - 4-page mini-batch Vision LLM calls (~7-8 API calls per 30-page chapter)
 * - Webtoon vertical 15% strip-stitching for seam-split speech bubbles
 * - Automatic Safety Filter tight-crop + per-page isolation fallback
 */
object LiveTranslationService {
    private val logger = KotlinLogging.logger {}
    private val cancelGeneration = AtomicLong(0L)
    private val memoryScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private const val MAX_BATCH_PAGES = 4
    private const val MAX_LOOKBACK_LINES = 10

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

    private fun sha256Hex(bytes: ByteArray): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(bytes)
        return digest.joinToString("") { "%02x".format(it) }
    }

    private fun collectLookbackLines(
        chapterId: Int,
        firstPageIndex: Int,
        targetLang: String,
    ): List<String> {
        val lines = ArrayList<String>(MAX_LOOKBACK_LINES)
        for (prevPage in listOf(firstPageIndex - 2, firstPageIndex - 1)) {
            if (prevPage < 0) continue
            val cached = TranslationCacheStore.getPageCache(chapterId, prevPage, targetLang) ?: continue
            for (b in cached.bubbles) {
                val tr = b.translatedText.trim()
                if (tr.isNotEmpty()) {
                    val speakerPrefix = b.speaker?.takeIf { it.isNotBlank() }?.let { "$it: " }.orEmpty()
                    lines.add("[P$prevPage] $speakerPrefix$tr")
                }
            }
        }
        return if (lines.size > MAX_LOOKBACK_LINES) lines.takeLast(MAX_LOOKBACK_LINES) else lines
    }

    private data class PreparedPage(
        val pageIndex: Int,
        val imageHash: String,
        val image: BufferedImage,
        var bubbles: List<DetectedBubble>,
        val customCrops: MutableMap<Int, BufferedImage> = HashMap(),
        val maskOnlyBubbles: MutableList<TranslatedBubble> = ArrayList(),
    )

    suspend fun translateBatch(request: TranslateBatchRequest): TranslateBatchResponse {
        val genAtStart = cancelGeneration.get()
        val resolvedChapterId = resolveChapterId(request.mangaId, request.chapterId, request.chapterIndex)
        val targetLang = request.targetLang.trim().ifEmpty { "tr" }
        val sourceLang = request.sourceLang.trim().ifEmpty { "auto" }
        val readingMode = request.readingMode.trim().ifEmpty { "RTL" }
        val orderedIndices = request.pageIndices.distinct().sorted().take(MAX_BATCH_PAGES)

        val resultsByPage = LinkedHashMap<Int, PageTranslationResult>()
        val uncachedIndices = ArrayList<Int>(orderedIndices.size)
        var lastProviderUsed: String? = null

        // 1. Serve cached pages immediately (0 ms)
        for (pageIndex in orderedIndices) {
            if (cancelGeneration.get() != genAtStart) throw CancellationException("Translation cancelled")
            if (!request.forceRetranslate) {
                val cached = TranslationCacheStore.getPageCache(resolvedChapterId, pageIndex, targetLang)
                if (cached != null) {
                    resultsByPage[pageIndex] = cached
                    if (cached.providerUsed != null) lastProviderUsed = cached.providerUsed
                    continue
                }
            }
            uncachedIndices.add(pageIndex)
        }

        if (uncachedIndices.isEmpty()) {
            return TranslateBatchResponse(
                chapterId = resolvedChapterId,
                targetLang = targetLang,
                pages = orderedIndices.mapNotNull { resultsByPage[it] },
                providerUsed = lastProviderUsed,
            )
        }

        // 2. Load images & run local ONNX bubble detection on each uncached page
        val preparedPages = ArrayList<PreparedPage>(uncachedIndices.size)
        for (pageIndex in uncachedIndices) {
            if (cancelGeneration.get() != genAtStart) throw CancellationException("Translation cancelled")
            try {
                val imageBytes =
                    withContext(Dispatchers.IO) {
                        val (stream, _) =
                            Page.getPageImage(
                                mangaId = request.mangaId,
                                chapterId = resolvedChapterId,
                                chapterIndex = request.chapterIndex,
                                index = pageIndex,
                                allowMemoryCacheOnly = true,
                            )
                        stream.use { it.readBytes() }
                    }
                val imageHash = sha256Hex(imageBytes)
                val bufferedImage =
                    withContext(Dispatchers.IO) {
                        ImageIO.read(ByteArrayInputStream(imageBytes))
                    } ?: throw IllegalStateException("Could not decode page $pageIndex image")

                val detected = BubbleDetectorService.detectBubbles(bufferedImage, readingMode)
                preparedPages.add(
                    PreparedPage(
                        pageIndex = pageIndex,
                        imageHash = imageHash,
                        image = bufferedImage,
                        bubbles = detected,
                    ),
                )
            } catch (ce: CancellationException) {
                throw ce
            } catch (e: Exception) {
                logger.warn(e) { "Failed to prepare page=$pageIndex for manga=${request.mangaId} chapter=$resolvedChapterId" }
                resultsByPage[pageIndex] =
                    PageTranslationResult(
                        pageIndex = pageIndex,
                        imageWidth = 0,
                        imageHeight = 0,
                        bubbles = emptyList(),
                        error = e.message ?: "Page preparation failed",
                    )
            }
        }

        // 3. Webtoon vertical seam-stitching — only run ONNX seam check when a bubble actually touches the boundary
        if (readingMode.equals("WEBTOON", ignoreCase = true) && preparedPages.size >= 2) {
            for (i in 0 until preparedPages.size - 1) {
                val upper = preparedPages[i]
                val lower = preparedPages[i + 1]
                if (lower.pageIndex != upper.pageIndex + 1) continue
                val upperNearBottom = upper.bubbles.any { (it.y + it.height) >= 0.85f }
                val lowerNearTop = lower.bubbles.any { it.y <= 0.15f }
                if (!upperNearBottom && !lowerNearTop) continue
                runCatching {
                    val seamStrip = WebtoonStitcher.buildSeamStrip(upper.image, lower.image)
                    val seamDetections = BubbleDetectorService.detectBubbles(seamStrip.image, "WEBTOON")
                    val merged = WebtoonStitcher.mergeSeamBubbles(upper.bubbles, lower.bubbles, seamStrip, seamDetections)
                    upper.bubbles = merged.upperBubbles
                    lower.bubbles = merged.lowerBubbles
                    upper.customCrops.putAll(merged.upperCustomCrops)
                    lower.maskOnlyBubbles.addAll(merged.lowerMaskOnlyBubbles)
                }.onFailure { e ->
                    logger.warn(e) { "Webtoon seam stitching failed between pages ${upper.pageIndex} and ${lower.pageIndex}" }
                }
            }
        }

        // 4. Separate empty-bubble pages (cache immediately without LLM call) from pages needing translation
        val pagesNeedingLlm = ArrayList<PreparedPage>()
        for (prep in preparedPages) {
            if (prep.bubbles.isEmpty()) {
                val onlyMasks = prep.maskOnlyBubbles.toList()
                TranslationCacheStore.putPageCache(
                    mangaId = request.mangaId,
                    chapterId = resolvedChapterId,
                    pageIndex = prep.pageIndex,
                    targetLang = targetLang,
                    imageHash = prep.imageHash,
                    imageWidth = prep.image.width,
                    imageHeight = prep.image.height,
                    providerUsed = null,
                    bubbles = onlyMasks,
                )
                resultsByPage[prep.pageIndex] =
                    PageTranslationResult(
                        pageIndex = prep.pageIndex,
                        imageWidth = prep.image.width,
                        imageHeight = prep.image.height,
                        bubbles = onlyMasks,
                        providerUsed = null,
                        cached = false,
                    )
            } else {
                pagesNeedingLlm.add(prep)
            }
        }

        if (pagesNeedingLlm.isNotEmpty()) {
            val lookbackLines = collectLookbackLines(resolvedChapterId, pagesNeedingLlm.first().pageIndex, targetLang)
            try {
                // Single mini-batch Vision LLM call for all uncached pages (N..N+3)
                val batchProvider =
                    translatePreparedPagesInOneCall(
                        mangaId = request.mangaId,
                        chapterId = resolvedChapterId,
                        pages = pagesNeedingLlm,
                        sourceLang = sourceLang,
                        targetLang = targetLang,
                        lookbackLines = lookbackLines,
                        genAtStart = genAtStart,
                        resultsOut = resultsByPage,
                    )
                if (batchProvider != null) lastProviderUsed = batchProvider
            } catch (ce: CancellationException) {
                throw ce
            } catch (batchErr: Exception) {
                // If multi-page batch fails (e.g. a single page triggered safety), isolate per-page so clean pages succeed
                if (pagesNeedingLlm.size > 1) {
                    logger.warn(batchErr) { "Mini-batch translation failed; falling back to per-page isolation" }
                    for (single in pagesNeedingLlm) {
                        if (cancelGeneration.get() != genAtStart) throw CancellationException("Translation cancelled")
                        try {
                            val singleLookback = collectLookbackLines(resolvedChapterId, single.pageIndex, targetLang)
                            val prov =
                                translatePreparedPagesInOneCall(
                                    mangaId = request.mangaId,
                                    chapterId = resolvedChapterId,
                                    pages = listOf(single),
                                    sourceLang = sourceLang,
                                    targetLang = targetLang,
                                    lookbackLines = singleLookback,
                                    genAtStart = genAtStart,
                                    resultsOut = resultsByPage,
                                )
                            if (prov != null) lastProviderUsed = prov
                        } catch (ce: CancellationException) {
                            throw ce
                        } catch (singleErr: Exception) {
                            resultsByPage[single.pageIndex] =
                                PageTranslationResult(
                                    pageIndex = single.pageIndex,
                                    imageWidth = single.image.width,
                                    imageHeight = single.image.height,
                                    bubbles = emptyList(),
                                    error = singleErr.message ?: "Translation failed",
                                )
                        }
                    }
                } else {
                    val only = pagesNeedingLlm.first()
                    resultsByPage[only.pageIndex] =
                        PageTranslationResult(
                            pageIndex = only.pageIndex,
                            imageWidth = only.image.width,
                            imageHeight = only.image.height,
                            bubbles = emptyList(),
                            error = batchErr.message ?: "Translation failed",
                        )
                }
            }
        }

        return TranslateBatchResponse(
            chapterId = resolvedChapterId,
            targetLang = targetLang,
            pages = orderedIndices.mapNotNull { resultsByPage[it] },
            providerUsed = lastProviderUsed,
        )
    }

    private suspend fun translatePreparedPagesInOneCall(
        mangaId: Int,
        chapterId: Int,
        pages: List<PreparedPage>,
        sourceLang: String,
        targetLang: String,
        lookbackLines: List<String>,
        genAtStart: Long,
        resultsOut: MutableMap<Int, PageTranslationResult>,
    ): String? {
        if (cancelGeneration.get() != genAtStart) throw CancellationException("Translation cancelled")

        // Assign sequential global IDs across the mini-batch
        val collageItems = ArrayList<CollageBubbleItem>()
        val globalIdToPageAndBubble = HashMap<Int, Pair<PreparedPage, DetectedBubble>>()
        var nextGlobalId = 1

        for (prep in pages) {
            for (bubble in prep.bubbles) {
                val gid = nextGlobalId++
                collageItems.add(
                    CollageBubbleItem(
                        globalId = gid,
                        pageImage = prep.image,
                        bubble = bubble,
                        customCrop = prep.customCrops[bubble.id],
                    ),
                )
                globalIdToPageAndBubble[gid] = prep to bubble
            }
        }

        val collageJpeg =
            withContext(Dispatchers.IO) {
                BubbleCollageBuilder.buildBatchCollageJpeg(collageItems, tightCrop = false)
            }

        if (cancelGeneration.get() != genAtStart) throw CancellationException("Translation cancelled")

        val syntheticBubbles =
            collageItems.map { item -> item.bubble.copy(id = item.globalId) }
        val seriesContext = SeriesMemoryStore.default.buildPromptContext(mangaId, targetLang)

        val (providerName, llmPayload) =
            TranslationRouter.default.translateHybrid(
                visionRequest =
                    VisionTranslationRequest(
                        collageJpegBytes = collageJpeg,
                        bubbles = syntheticBubbles,
                        sourceLang = sourceLang,
                        targetLang = targetLang,
                        lookbackLines = lookbackLines,
                        seriesContext = seriesContext,
                    ),
                ocrSupplier = { LocalOcrService.recognizeBubbles(collageItems, sourceLang) },
                tightCollageSupplier = {
                    BubbleCollageBuilder.buildBatchCollageJpeg(collageItems, tightCrop = true)
                },
            )

        val llmByGlobalId = llmPayload.bubbles.associateBy { it.id }

        val chapterMeta = fetchChapterMetaForMemory(chapterId)
        val chapterNum = chapterMeta?.first ?: 0.0
        for (g in llmPayload.new_glossary) {
            SeriesMemoryStore.default.upsertGlossaryEntry(
                mangaId = mangaId,
                targetLang = targetLang,
                sourceTerm = g.src,
                translatedTerm = g.tr,
                termType = g.type,
                isLocked = false,
                chapterNumber = chapterNum,
                fromUser = false,
            )
        }
        for (c in llmPayload.character_updates) {
            SeriesMemoryStore.default.upsertCharacterVoice(
                mangaId = mangaId,
                targetLang = targetLang,
                speakerName = c.name,
                gender = c.gender,
                speechStyle = c.speechStyle,
                relations = c.addresses,
                isLocked = false,
                fromUser = false,
            )
        }

        // Reconstruct per-page translated bubbles & persist to SQL cache
        val bubblesByPageIndex = HashMap<Int, MutableList<TranslatedBubble>>()
        for (prep in pages) {
            bubblesByPageIndex[prep.pageIndex] = ArrayList(prep.maskOnlyBubbles)
        }

        for (item in collageItems) {
            val (prep, det) = globalIdToPageAndBubble[item.globalId] ?: continue
            val tr = llmByGlobalId[item.globalId]
            val translatedText = tr?.tr?.trim().orEmpty()
            if (translatedText.isEmpty()) continue
            val llmColor =
                tr?.color?.trim()?.takeIf { Regex("^#[0-9a-fA-F]{6}$").matches(it) }
            bubblesByPageIndex[prep.pageIndex]?.add(
                TranslatedBubble(
                    id = det.id,
                    x = det.x,
                    y = det.y,
                    width = det.width,
                    height = det.height,
                    originalText = tr?.orig?.trim().orEmpty(),
                    translatedText = translatedText,
                    speaker = tr?.speaker?.trim()?.takeIf { it.isNotEmpty() },
                    tone = tr?.tone?.trim()?.lowercase()?.ifEmpty { "normal" } ?: "normal",
                    fontStyle = tr?.style?.trim()?.lowercase()?.ifEmpty { "comic" } ?: "comic",
                    isUppercase = tr?.uppercase ?: false,
                    bgColorHex = det.bgColorHex,
                    bgGradientEndHex = det.bgGradientEndHex,
                    textColorHex = llmColor ?: det.textColorHex,
                    bgVariance = det.bgVariance,
                    isDarkBg = det.isDarkBg,
                    eraseRects = det.eraseRects,
                    maskDataUrl = det.maskDataUrl,
                ),
            )
        }

        for (prep in pages) {
            val finalBubbles = bubblesByPageIndex[prep.pageIndex].orEmpty()
            TranslationCacheStore.putPageCache(
                mangaId = mangaId,
                chapterId = chapterId,
                pageIndex = prep.pageIndex,
                targetLang = targetLang,
                imageHash = prep.imageHash,
                imageWidth = prep.image.width,
                imageHeight = prep.image.height,
                providerUsed = providerName,
                bubbles = finalBubbles,
            )
            resultsOut[prep.pageIndex] =
                PageTranslationResult(
                    pageIndex = prep.pageIndex,
                    imageWidth = prep.image.width,
                    imageHeight = prep.image.height,
                    bubbles = finalBubbles,
                    providerUsed = providerName,
                    cached = false,
                )
        }

        val totalChapterPages = chapterMeta?.second ?: 0
        val maxPageInBatch = pages.maxOfOrNull { it.pageIndex } ?: -1
        if (totalChapterPages > 0 && maxPageInBatch >= totalChapterPages - 2) {
            scheduleChapterSummary(mangaId, chapterId, chapterNum, targetLang, totalChapterPages)
        }

        return providerName
    }

    private fun fetchChapterMetaForMemory(chapterId: Int): Pair<Double, Int>? =
        runCatching {
            transaction {
                ChapterTable
                    .select(ChapterTable.chapter_number, ChapterTable.pageCount)
                    .where { ChapterTable.id eq chapterId }
                    .firstOrNull()
                    ?.let { it[ChapterTable.chapter_number].toDouble() to it[ChapterTable.pageCount] }
            }
        }.getOrNull()

    private fun scheduleChapterSummary(
        mangaId: Int,
        chapterId: Int,
        chapterNumber: Double,
        targetLang: String,
        totalPages: Int,
    ) {
        memoryScope.launch {
            runCatching {
                val allLines = ArrayList<String>()
                for (p in 0 until totalPages) {
                    val cached = TranslationCacheStore.getPageCache(chapterId, p, targetLang) ?: continue
                    cached.bubbles.forEach { b ->
                        val tr = b.translatedText.trim()
                        if (tr.isNotEmpty()) allLines.add(tr)
                    }
                }
                if (allLines.size < 4) return@launch
                val dialogueSample = allLines.take(80).joinToString("\n")
                val prompt =
                    """
                    Summarize this comic chapter in 2-3 concise sentences (in $targetLang) focusing on key plot events, character names, and relationships. Return plain text only.
                    Dialogue:
                    $dialogueSample
                    """.trimIndent()
                val (_, summary) = TranslationRouter.default.completeTextTask(prompt)
                SeriesMemoryStore.default.upsertChapterSummary(
                    mangaId = mangaId,
                    chapterId = chapterId,
                    chapterNumber = chapterNumber,
                    summaryText = summary,
                    isArcCompressed = false,
                )
                SeriesMemoryStore.default.compressArcIfNeeded(mangaId) { existingArc, toMerge ->
                    val combined =
                        buildString {
                            if (!existingArc.isNullOrBlank()) append("Previous Arc: $existingArc\n")
                            toMerge.forEach { append("Ch.${it.chapterNumber}: ${it.summaryText}\n") }
                        }
                    val arcPrompt =
                        """
                        Merge the following comic chapter summaries into ONE tight 5-sentence Arc Summary (in $targetLang) preserving key characters, factions, locations, and major plot turns. Plain text only:
                        $combined
                        """.trimIndent()
                    TranslationRouter.default.completeTextTask(arcPrompt).second
                }
            }.onFailure { e ->
                logger.debug(e) { "Background chapter summary skipped for chapter=$chapterId" }
            }
        }
    }
}
