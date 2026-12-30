package suwayomi.tachidesk.manga.impl.util.storage

/*
 * Copyright (C) Contributors to the Suwayomi project
 *
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/. */

import io.github.reactivecircus.cache4k.Cache
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import libcore.net.MimeUtils
import okhttp3.Response
import okhttp3.internal.closeQuietly
import java.io.File
import java.io.FileInputStream
import java.io.IOException
import java.io.InputStream
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.concurrent.atomic.AtomicLong
import kotlin.coroutines.cancellation.CancellationException
import kotlin.time.Duration.Companion.minutes

object ImageResponse {
    private const val STREAM_BUFFER_SIZE = 64 * 1024
    private const val LOCK_STRIPE_COUNT = 128

    private val lockStripes = Array(LOCK_STRIPE_COUNT) { Mutex() }
    private val tmpFileSeq = AtomicLong(0L)

    private fun lockForKey(cacheKey: String): Mutex =
        lockStripes[(cacheKey.hashCode() and 0x7fffffff) % LOCK_STRIPE_COUNT]

    private fun pathToInputStream(path: String): InputStream = FileInputStream(path).buffered(STREAM_BUFFER_SIZE)

    private val knownExtensions = ImageUtil.ImageType.entries.map { it.extension } + listOf("jpeg", "tmp")

    private val resolvedFilePathCache =
        Cache
            .Builder<String, String>()
            .maximumCacheSize(2000)
            .expireAfterAccess(10.minutes)
            .build()

    private fun pathCacheKey(
        directoryPath: String,
        fileName: String,
    ): String = "$directoryPath/$fileName"

    /** find file with name when file extension is not known */
    fun findFileNameStartingWith(
        directoryPath: String,
        fileName: String,
    ): String? {
        val cacheKey = pathCacheKey(directoryPath, fileName)
        resolvedFilePathCache.get(cacheKey)?.let { cachedPath ->
            if (File(cachedPath).isFile) {
                return cachedPath
            }
            resolvedFilePathCache.invalidate(cacheKey)
        }

        // avoids listing the whole directory when possible
        knownExtensions.firstOrNull { File(directoryPath, "$fileName.$it").isFile }?.let {
            val found = "$directoryPath/$fileName.$it"
            if (it != "tmp") {
                resolvedFilePathCache.put(cacheKey, found)
            }
            return found
        }

        val target = "$fileName."
        var tmpFallback: String? = null
        File(directoryPath).listFiles().orEmpty().forEach { file ->
            if (file.name.startsWith(target)) {
                val found = "$directoryPath/${file.name}"
                if (!found.endsWith(".tmp")) {
                    resolvedFilePathCache.put(cacheKey, found)
                    return found
                }
                if (tmpFallback == null) {
                    tmpFallback = found
                }
            }
        }
        return tmpFallback
    }

    fun getCachedImageResponse(
        cachedFile: String,
        filePath: String,
    ): Pair<InputStream, String> {
        val fileType = cachedFile.substringAfter("$filePath.")
        return Pair(
            pathToInputStream(cachedFile),
            "image/$fileType",
        )
    }

    /**
     * Get a cached image response
     *
     * Note: The caller should also call [ImageResponse.clearCachedImage] when appropriate
     *
     * @param cacheSavePath where to save the cached image. Caller should decide to use perma cache or temp cache (OS temp dir)
     * @param fileName what the saved cache file should be named
     */
    suspend fun getImageResponse(
        saveDir: String,
        fileName: String,
        staleBefore: Long = 0,
        fetcher: suspend () -> Response,
    ): Pair<InputStream, String> {
        val filePath = "$saveDir/$fileName"

        // Fast-path lock-free read when a valid, non-stale cached image already exists on disk.
        val fastCached = findFileNameStartingWith(saveDir, fileName)?.takeUnless { it.endsWith(".tmp") }
        if (fastCached != null && File(fastCached).lastModified() >= staleBefore) {
            return getCachedImageResponse(fastCached, filePath)
        }

        // Single-flight per-file lock prevents concurrent browser <img> + OCR/AI requests for the same
        // uncached page from colliding on Windows .tmp -> .jpg moves or double-downloading from sources.
        return lockForKey(pathCacheKey(saveDir, fileName)).withLock {
            val cachedFile = findFileNameStartingWith(saveDir, fileName)
            val reusableCachedFile = cachedFile?.takeUnless { it.endsWith(".tmp") }

            if (reusableCachedFile == null) {
                return@withLock fetchAndSaveImage(saveDir, fileName, fetcher)
            }

            if (File(reusableCachedFile).lastModified() >= staleBefore) {
                return@withLock getCachedImageResponse(reusableCachedFile, filePath)
            }

            try {
                refreshCachedImage(reusableCachedFile, filePath, fetcher)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                getCachedImageResponse(reusableCachedFile, filePath)
            }
        }
    }

    private suspend fun fetchAndSaveImage(
        saveDir: String,
        fileName: String,
        fetcher: suspend () -> Response,
    ): Pair<InputStream, String> {
        File(saveDir).mkdirs()
        val filePath = "$saveDir/$fileName"
        val response = fetcher()

        try {
            if (response.code == 200) {
                val (actualSavePath, imageType) =
                    saveImage(
                        filePath,
                        response.body.byteStream(),
                        response.header("Content-Type"),
                    )
                return pathToInputStream(actualSavePath) to imageType
            } else {
                throw Exception("request error! ${response.code}")
            }
        } catch (e: IOException) {
            // make sure no partial download remains
            clearCachedImage(saveDir, fileName)
            throw e
        } finally {
            response.closeQuietly()
        }
    }

    private suspend fun refreshCachedImage(
        cachedFile: String,
        filePath: String,
        fetcher: suspend () -> Response,
    ): Pair<InputStream, String> {
        val response = fetcher()

        try {
            if (response.code != 200) {
                throw Exception("request error! ${response.code}")
            }

            val newImage = response.body.bytes()
            val currentImage = File(cachedFile)

            if (currentImage.readBytes().contentEquals(newImage)) {
                currentImage.setLastModified(System.currentTimeMillis())
                return getCachedImageResponse(cachedFile, filePath)
            }

            val (actualSavePath, imageType) =
                saveImage(
                    filePath,
                    newImage.inputStream(),
                    response.header("Content-Type"),
                )
            if (actualSavePath != cachedFile) {
                currentImage.delete()
            }
            return pathToInputStream(actualSavePath) to imageType
        } catch (e: IOException) {
            File("$filePath.tmp").delete()
            throw e
        } finally {
            response.closeQuietly()
        }
    }

    /** Save image safely using a unique temp file so concurrent callers never clash on Windows */
    fun saveImage(
        filePath: String,
        image: InputStream,
        mimeType: String?,
    ): Pair<String, String> {
        val normalizedMime = mimeType?.takeIf { it.startsWith("image/") }?.lowercase()
        val tmpSavePath = "$filePath.${tmpFileSeq.incrementAndGet()}.tmp"
        val tmpSaveFile = File(tmpSavePath)
        try {
            image.use { input ->
                tmpSaveFile.outputStream().buffered(STREAM_BUFFER_SIZE).use { output ->
                    input.copyTo(output, STREAM_BUFFER_SIZE)
                }
            }

            // find image type
            val imageType =
                ImageUtil.findImageType { tmpSaveFile.inputStream() }
                    ?: ImageUtil.ImageType.entries.find {
                        it.mime == normalizedMime
                    }
            val extension =
                imageType?.extension ?: normalizedMime?.let {
                    MimeUtils.guessExtensionFromMimeType(it)
                } ?: "jpg"

            val actualSavePath = "$filePath.$extension"
            val targetFile = File(actualSavePath)

            var moved = false
            var lastMoveErr: IOException? = null
            for (attempt in 0 until 4) {
                try {
                    Files.move(tmpSaveFile.toPath(), targetFile.toPath(), StandardCopyOption.REPLACE_EXISTING)
                    moved = true
                    break
                } catch (e: IOException) {
                    lastMoveErr = e
                    if (attempt < 3) {
                        Thread.sleep(35L * (attempt + 1))
                    }
                }
            }
            if (!moved) {
                if (targetFile.isFile && targetFile.length() > 0L) {
                    tmpSaveFile.delete()
                } else {
                    throw lastMoveErr ?: IOException("Failed to move $tmpSavePath to $actualSavePath")
                }
            }

            resolvedFilePathCache.put(filePath, actualSavePath)
            return Pair(actualSavePath, imageType?.mime ?: normalizedMime ?: "image/jpeg")
        } catch (e: Exception) {
            tmpSaveFile.delete()
            throw e
        }
    }

    fun clearCachedImage(
        saveDir: String,
        fileName: String,
    ) {
        val cacheKey = pathCacheKey(saveDir, fileName)
        val cachedFile = findFileNameStartingWith(saveDir, fileName)
        resolvedFilePathCache.invalidate(cacheKey)
        cachedFile?.also {
            File(it).delete()
        }
    }

    fun invalidatePathCache() {
        resolvedFilePathCache.invalidateAll()
    }

    fun clearImages(saveDir: String): Boolean {
        resolvedFilePathCache.invalidateAll()
        return File(saveDir).deleteRecursively()
    }
}
