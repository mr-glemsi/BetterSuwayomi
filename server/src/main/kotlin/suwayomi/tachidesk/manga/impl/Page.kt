package suwayomi.tachidesk.manga.impl

/*
 * Copyright (C) Contributors to the Suwayomi project
 *
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/. */

import eu.kanade.tachiyomi.source.local.LocalSource
import eu.kanade.tachiyomi.source.model.Page
import eu.kanade.tachiyomi.source.online.HttpSource
import io.github.oshai.kotlinlogging.KotlinLogging
import io.github.reactivecircus.cache4k.Cache
import kotlinx.coroutines.flow.StateFlow
import libcore.net.MimeUtils
import org.jetbrains.exposed.v1.core.SortOrder
import org.jetbrains.exposed.v1.core.and
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.jdbc.select
import org.jetbrains.exposed.v1.jdbc.selectAll
import org.jetbrains.exposed.v1.jdbc.transactions.transaction
import org.jetbrains.exposed.v1.jdbc.update
import suwayomi.tachidesk.graphql.types.DownloadConversion
import suwayomi.tachidesk.manga.impl.util.getChapterCachePath
import suwayomi.tachidesk.manga.impl.util.source.GetSource.getSourceOrNull
import suwayomi.tachidesk.manga.impl.util.source.SourceGate
import suwayomi.tachidesk.manga.impl.util.storage.AiColorizeService
import suwayomi.tachidesk.manga.impl.util.storage.AiColorizeStrength
import suwayomi.tachidesk.manga.impl.util.storage.AiUpscaleMode
import suwayomi.tachidesk.manga.impl.util.storage.AiUpscaleService
import suwayomi.tachidesk.manga.impl.util.storage.ImageResponse.getImageResponse
import suwayomi.tachidesk.manga.impl.util.storage.ImageUtil
import suwayomi.tachidesk.manga.impl.util.storage.StorageManager
import suwayomi.tachidesk.manga.model.table.ChapterTable
import suwayomi.tachidesk.manga.model.table.MangaTable
import suwayomi.tachidesk.manga.model.table.PageTable
import suwayomi.tachidesk.server.serverConfig
import suwayomi.tachidesk.server.settings.userConfig
import suwayomi.tachidesk.server.settings.value
import suwayomi.tachidesk.util.ConversionUtil
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream
import java.util.concurrent.ConcurrentHashMap
import javax.imageio.IIOImage
import javax.imageio.ImageIO
import javax.imageio.ImageWriteParam
import javax.imageio.ImageWriter
import kotlin.time.Duration.Companion.minutes

object Page {
    private val logger = KotlinLogging.logger {}

    private data class CachedPageRow(
        val index: Int,
        val url: String,
        @Volatile var imageUrl: String?,
    )

    private data class CachedChapterPageMeta(
        val mangaId: Int,
        val chapterId: Int,
        val sourceOrder: Int,
        val sourceReference: Long,
        val chapterUrl: String,
        val isDownloaded: Boolean,
        val pageCount: Int,
        val pages: List<CachedPageRow>,
    )

    private val chapterMetaCache =
        Cache
            .Builder<Int, CachedChapterPageMeta>()
            .maximumCacheSize(100)
            .expireAfterWrite(5.minutes)
            .build()

    private val chapterIndexLookup = ConcurrentHashMap<Pair<Int, Int>, Int>()

    fun invalidateChapterCache(chapterId: Int) {
        val previous = chapterMetaCache.get(chapterId)
        chapterMetaCache.invalidate(chapterId)
        if (previous != null) {
            chapterIndexLookup.remove(previous.mangaId to previous.sourceOrder)
            StorageManager.invalidateMemoryChapter(previous.mangaId, chapterId)
        }
    }

    fun invalidateMangaCache(mangaId: Int) {
        val matchingChapterIds =
            chapterIndexLookup.entries
                .filter { it.key.first == mangaId }
                .map { it.value }
        matchingChapterIds.forEach { chapterMetaCache.invalidate(it) }
        chapterIndexLookup.keys.removeIf { it.first == mangaId }
        StorageManager.invalidateMemoryManga(mangaId)
    }

    private fun loadChapterPageMeta(
        mangaId: Int,
        chapterId: Int?,
        chapterIndex: Int?,
    ): CachedChapterPageMeta {
        val resolvedChapterId =
            chapterId
                ?: chapterIndex?.let { chapterIndexLookup[mangaId to it] }

        if (resolvedChapterId != null) {
            chapterMetaCache.get(resolvedChapterId)?.let { cached ->
                if (cached.mangaId == mangaId && (chapterIndex == null || cached.sourceOrder == chapterIndex)) {
                    return cached
                }
            }
        }

        // Single transaction fetching manga source, chapter metadata, and ordered page list together.
        val loaded =
            transaction {
                val joinedRow =
                    (ChapterTable innerJoin MangaTable)
                        .select(
                            MangaTable.sourceReference,
                            ChapterTable.id,
                            ChapterTable.sourceOrder,
                            ChapterTable.url,
                            ChapterTable.isDownloaded,
                            ChapterTable.pageCount,
                        ).where {
                            if (chapterId != null) {
                                (ChapterTable.id eq chapterId) and (MangaTable.id eq mangaId)
                            } else {
                                (ChapterTable.manga eq mangaId) and (ChapterTable.sourceOrder eq chapterIndex!!)
                            }
                        }.first()

                val dbChapterId = joinedRow[ChapterTable.id].value
                val pages =
                    PageTable
                        .select(PageTable.index, PageTable.url, PageTable.imageUrl)
                        .where { PageTable.chapter eq dbChapterId }
                        .orderBy(PageTable.index to SortOrder.ASC)
                        .map { row ->
                            CachedPageRow(
                                index = row[PageTable.index],
                                url = row[PageTable.url],
                                imageUrl = row[PageTable.imageUrl],
                            )
                        }

                CachedChapterPageMeta(
                    mangaId = mangaId,
                    chapterId = dbChapterId,
                    sourceOrder = joinedRow[ChapterTable.sourceOrder],
                    sourceReference = joinedRow[MangaTable.sourceReference],
                    chapterUrl = joinedRow[ChapterTable.url],
                    isDownloaded = joinedRow[ChapterTable.isDownloaded],
                    pageCount = joinedRow[ChapterTable.pageCount],
                    pages = pages,
                )
            }

        chapterMetaCache.put(loaded.chapterId, loaded)
        chapterIndexLookup[loaded.mangaId to loaded.sourceOrder] = loaded.chapterId
        return loaded
    }

    /**
     * A page might have a imageUrl ready from the get go, or we might need to
     * go an extra step and call fetchImageUrl to get it.
     */
    suspend fun getTrueImageUrl(
        page: Page,
        source: HttpSource,
    ): String {
        if (page.imageUrl == null) {
            page.imageUrl = source.getImageUrl(page)
        }
        return page.imageUrl!!
    }

    suspend fun getPageImage(
        mangaId: Int,
        chapterId: Int? = null,
        chapterIndex: Int? = null,
        index: Int,
        progressFlow: ((StateFlow<Int>) -> Unit)? = null,
        allowMemoryCacheOnly: Boolean = false,
    ): Pair<InputStream, String> {
        var meta = loadChapterPageMeta(mangaId, chapterId, chapterIndex)
        if (index < 0 || index >= meta.pages.size) {
            // Re-fetch once in case pages were just populated concurrently.
            invalidateChapterCache(meta.chapterId)
            meta = loadChapterPageMeta(mangaId, chapterId, chapterIndex)
        }
        val resolvedChapterId = meta.chapterId

        try {
            if (meta.isDownloaded) {
                return ChapterDownloadHelper.getImage(mangaId, resolvedChapterId, index)
            }
        } catch (_: Exception) {
            // ignore and fetch again
        }

        val pageEntry = meta.pages[index]
        val tachiyomiPage =
            Page(
                pageEntry.index,
                pageEntry.url,
                pageEntry.imageUrl,
            )
        progressFlow?.invoke(tachiyomiPage.progress)

        // we treat Local source differently
        if (meta.sourceReference == LocalSource.ID) {
            // is of archive format
            if (LocalSource.pageCache.containsKey(meta.chapterUrl)) {
                val pageStream = LocalSource.pageCache[meta.chapterUrl]!![index]
                return pageStream() to (ImageUtil.findImageType { pageStream() }?.mime ?: "image/jpeg")
            }

            // is of directory format
            val imageFile = File(tachiyomiPage.imageUrl!!)
            return imageFile.inputStream() to (ImageUtil.findImageType { imageFile.inputStream() }?.mime ?: "image/jpeg")
        }

        val source = getSourceOrNull(meta.sourceReference)!!
        source as HttpSource

        if (pageEntry.imageUrl == null) {
            val trueImageUrl = getTrueImageUrl(tachiyomiPage, source)
            pageEntry.imageUrl = trueImageUrl
            transaction {
                PageTable.update({ (PageTable.chapter eq resolvedChapterId) and (PageTable.index eq index) }) {
                    it[imageUrl] = trueImageUrl
                }
            }
        }

        if (allowMemoryCacheOnly && serverConfig.streamOnlinePagesInMemory.value) {
            return StorageManager.getOrFetchMemoryPage(
                mangaId = mangaId,
                chapterId = resolvedChapterId,
                pageIndex = index,
            ) {
                source.getImage(tachiyomiPage)
            }
        }

        val fileName = getPageName(index, meta.pageCount)

        val cacheSaveDir = getChapterCachePath(mangaId, resolvedChapterId)

        // Note: temporary online page cache is bounded by StorageManager LRU cleanup
        return getImageResponse(cacheSaveDir, fileName) {
            source.getImage(tachiyomiPage)
        }
    }

    suspend fun prewarmUpscaleBatch(
        mangaId: Int,
        chapterIndex: Int,
        pageIndices: List<Int>,
        upscale: String?,
        upscaleModel: String? = null,
    ): Int {
        val upscaleMode = AiUpscaleMode.fromApiValue(upscale) ?: return 0
        if (!AiUpscaleService.isInstalled()) return 0
        val meta = loadChapterPageMeta(mangaId = mangaId, chapterId = null, chapterIndex = chapterIndex)
        val validPages = pageIndices.filter { it >= 0 && it < meta.pages.size }
        if (validPages.isEmpty()) return 0
        val sourceId = meta.sourceReference.takeIf { it != LocalSource.ID }

        return AiUpscaleService.prewarmUpscaleBatch(
            mangaId = mangaId,
            chapterId = meta.chapterId,
            pageIndices = validPages,
            mode = upscaleMode,
            modelId = upscaleModel,
        ) { pageIdx ->
            if (sourceId != null) {
                SourceGate.withForeground(sourceId) {
                    getPageImage(
                        mangaId = mangaId,
                        chapterId = meta.chapterId,
                        chapterIndex = chapterIndex,
                        index = pageIdx,
                        allowMemoryCacheOnly = true,
                    )
                }
            } else {
                getPageImage(
                    mangaId = mangaId,
                    chapterId = meta.chapterId,
                    chapterIndex = chapterIndex,
                    index = pageIdx,
                    allowMemoryCacheOnly = true,
                )
            }
        }
    }

    data class ServedPageResult(
        val stream: InputStream,
        val mime: String,
        val upscaleStatus: String? = null,
    )

    suspend fun getPageImageServeWithMeta(
        userId: Int,
        mangaId: Int,
        chapterIndex: Int,
        index: Int,
        format: String? = null,
        upscale: String? = null,
        upscaleModel: String? = null,
        colorize: String? = null,
        colorizeModel: String? = null,
    ): ServedPageResult {
        val meta = loadChapterPageMeta(mangaId = mangaId, chapterId = null, chapterIndex = chapterIndex)
        val sourceId = meta.sourceReference.takeIf { it != LocalSource.ID }

        suspend fun fetchPage(): Pair<InputStream, String> =
            if (sourceId != null) {
                SourceGate.withForeground(sourceId) {
                    getPageImage(
                        mangaId = mangaId,
                        chapterId = meta.chapterId,
                        chapterIndex = chapterIndex,
                        index = index,
                        allowMemoryCacheOnly = true,
                    )
                }
            } else {
                getPageImage(
                    mangaId = mangaId,
                    chapterId = meta.chapterId,
                    chapterIndex = chapterIndex,
                    index = index,
                    allowMemoryCacheOnly = true,
                )
            }

        val (rawInputStream, rawMime) = fetchPage()
        val upscaleMode = AiUpscaleMode.fromApiValue(upscale)
        val upscaleRes =
            if (upscaleMode != null && AiUpscaleService.isInstalled()) {
                AiUpscaleService.upscalePageStream(
                    mangaId = mangaId,
                    chapterId = meta.chapterId,
                    pageIndex = index,
                    mode = upscaleMode,
                    sourceStream = rawInputStream,
                    sourceMime = rawMime,
                    modelId = upscaleModel,
                )
            } else {
                AiUpscaleService.AiUpscalePageResult(rawInputStream, rawMime, "")
            }
        val upscaleStatus = upscaleRes.status.takeIf { it.isNotEmpty() }
        val colorizeStrength = AiColorizeStrength.fromApiValue(colorize)
        val (inputStream, mime) =
            if (colorizeStrength != null) {
                val upscaleKey =
                    if (upscaleMode != null && upscaleStatus == "applied") {
                        "${upscaleModel ?: AiUpscaleService.getActiveUpscaleModelId()}:${upscaleMode.apiValue}"
                    } else {
                        "orig"
                    }
                AiColorizeService.colorizePageStream(
                    mangaId = mangaId,
                    chapterId = meta.chapterId,
                    pageIndex = index,
                    strength = colorizeStrength,
                    sourceStream = upscaleRes.stream,
                    sourceMime = upscaleRes.mime,
                    modelId = colorizeModel,
                    upscaleKeyPart = upscaleKey,
                )
            } else {
                upscaleRes.stream to upscaleRes.mime
            }
        val conversions = userConfig.serveConversions.value(userId)
        val defaultConversion = conversions["default"]
        val formatConversion = format?.let { DownloadConversion(target = it) }
        val conversion =
            formatConversion
                ?: conversions[mime]
                ?: defaultConversion
                ?: return ServedPageResult(inputStream, mime, upscaleStatus)

        val converted =
            try {
                convertImageResponse(
                    image = inputStream,
                    mime = mime,
                    conversion = conversion,
                )
            } catch (e: Exception) {
                logger.error(e) { "Error while post-processing image" }
                fetchPage()
            }
        val finalPair = converted?.also { inputStream.close() } ?: (inputStream to mime)
        return ServedPageResult(finalPair.first, finalPair.second, upscaleStatus)
    }

    suspend fun getPageImageServe(
        userId: Int,
        mangaId: Int,
        chapterIndex: Int,
        index: Int,
        format: String? = null,
        upscale: String? = null,
        upscaleModel: String? = null,
        colorize: String? = null,
        colorizeModel: String? = null,
    ): Pair<InputStream, String> {
        val res =
            getPageImageServeWithMeta(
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
        return res.stream to res.mime
    }

    suspend fun getPageImageDownload(
        mangaId: Int,
        chapterId: Int,
        index: Int,
        downloadCacheFolder: File,
        fileName: String,
        progressFlow: (StateFlow<Int>) -> Unit,
    ) {
        val (inputStream, mime) =
            getPageImage(
                mangaId = mangaId,
                chapterId = chapterId,
                index = index,
                progressFlow = progressFlow,
            )
        val conversions = serverConfig.downloadConversions.value
        if (conversions.isEmpty() || !downloadCacheFolder.exists()) {
            inputStream.close()
            return
        }
        val defaultConversion = conversions["default"]
        val conversion =
            conversions[mime]
                ?: defaultConversion
        if (conversion == null) {
            inputStream.close()
            return
        }

        try {
            val converted =
                try {
                    convertImageResponse(
                        image = inputStream,
                        mime = mime,
                        conversion = conversion,
                    )
                } catch (e: Exception) {
                    throw e
                } finally {
                    inputStream.close()
                }

            if (converted != null) {
                val (convertedStream, convertedMime) = converted
                val convertedExtension =
                    MimeUtils.guessExtensionFromMimeType(convertedMime)
                        ?: convertedMime.substringAfter('/')
                val convertedPage =
                    File(
                        downloadCacheFolder,
                        "$fileName.$convertedExtension",
                    )

                convertedPage.outputStream().use { outputStream ->
                    convertedStream.use { it.copyTo(outputStream) }
                }

                val extension =
                    MimeUtils.guessExtensionFromMimeType(mime)
                        ?: mime.substringAfter('/')
                if (extension != convertedExtension) {
                    File(
                        downloadCacheFolder,
                        "$fileName.$extension",
                    ).delete()
                }
            }
        } catch (e: Exception) {
            logger.warn(e) { "Error while post-processing image" }
        }
    }

    private suspend fun convertImageResponse(
        image: InputStream,
        mime: String,
        conversion: DownloadConversion,
    ): Pair<InputStream, String>? {
        // Apply HTTP post-process if configured (complementary with format conversion)
        if (ConversionUtil.isHttpPostProcess(conversion)) {
            try {
                val processedStream =
                    ConversionUtil
                        .imageHttpPostProcess(
                            inputStream = image,
                            mimeType = mime,
                            conversion = conversion,
                        )?.buffered()
                if (processedStream != null) {
                    val mime =
                        ImageUtil.findImageType(processedStream)?.mime
                            ?: "image/jpeg"

                    return processedStream to mime
                }
                throw Exception("HTTP-service did not return a usable stream")
            } catch (e: Exception) {
                // HTTP post-processing failed, continue with original image
                logger.warn(e) { "Error while post-processing image" }
                throw e
            }
        } else {
            if (mime == conversion.target) {
                return null
            }

            return convertToFormat(image, mime, conversion)
        }
    }

    private fun convertToFormat(
        inputStream: InputStream,
        sourceMimeType: String,
        target: DownloadConversion,
    ): Pair<InputStream, String>? {
        val outStream = ByteArrayOutputStream()
        val conversionWriter =
            getConversionWriter(
                target.target,
                target.compressionLevel,
            )
        if (conversionWriter == null) {
            logger.warn { "Conversion aborted: No reader for target format ${target.target}" }
            return null
        }

        val (writer, writerParams) = conversionWriter
        try {
            ImageIO.createImageOutputStream(outStream).use { o ->
                writer.setOutput(o)

                val inImage =
                    ConversionUtil.readImage(inputStream, sourceMimeType)
                        ?: throw NoSuchElementException("No conversion to ${target.target} possible")
                writer.write(null, IIOImage(inImage, null, null), writerParams)
            }
        } catch (e: Exception) {
            logger.warn(e) { "Conversion aborted ($sourceMimeType -> ${target.target})" }
            throw e
        } finally {
            writer.dispose()
        }
        val inStream = ByteArrayInputStream(outStream.toByteArray())
        return inStream.buffered() to target.target
    }

    private fun getConversionWriter(
        targetMime: String,
        compressionLevel: Double?,
    ): Pair<ImageWriter, ImageWriteParam>? {
        val writers = ImageIO.getImageWritersByMIMEType(targetMime)
        val writer =
            try {
                writers.next()
            } catch (_: NoSuchElementException) {
                return null
            }

        val writerParams = writer.defaultWriteParam
        compressionLevel?.let {
            writerParams.compressionMode = ImageWriteParam.MODE_EXPLICIT
            writerParams.compressionQuality = it.toFloat()
        }

        return writer to writerParams
    }

    /** converts 0 to "001" */
    fun getPageName(
        index: Int,
        pageCount: Int,
    ): String = String.format("%0${pageCount.toString().length.coerceAtLeast(3)}d", index + 1)
}
