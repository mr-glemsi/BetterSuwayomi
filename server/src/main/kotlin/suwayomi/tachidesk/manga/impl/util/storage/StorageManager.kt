package suwayomi.tachidesk.manga.impl.util.storage

/*
 * Copyright (C) Contributors to the Suwayomi project
 *
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/. */

import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import okhttp3.Response
import okhttp3.internal.closeQuietly
import org.jetbrains.exposed.v1.jdbc.transactions.transaction
import suwayomi.tachidesk.graphql.types.DatabaseType
import suwayomi.tachidesk.manga.impl.download.DownloadManager
import suwayomi.tachidesk.manga.impl.util.getChapterCachePath
import suwayomi.tachidesk.server.ApplicationDirs
import suwayomi.tachidesk.server.serverConfig
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get
import java.io.ByteArrayInputStream
import java.io.File
import java.io.InputStream
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.minutes

object StorageManager {
    private val logger = KotlinLogging.logger {}
    private val applicationDirs: ApplicationDirs by lazy { Injekt.get() }
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val cleanupMutex = Mutex()
    private val compactMutex = Mutex()

    private const val MAX_MEMORY_CACHE_BYTES = 64L * 1024L * 1024L
    private const val MAX_SINGLE_MEMORY_ENTRY_BYTES = 16L * 1024L * 1024L
    private const val RECENT_PROTECT_MS = 10L * 60L * 1000L

    data class StorageStats(
        val databaseType: DatabaseType,
        val databaseSizeBytes: Long,
        val pageCacheSizeBytes: Long,
        val pageCacheFileCount: Int,
        val thumbnailCacheSizeBytes: Long,
        val thumbnailCacheFileCount: Int,
        val downloadsSizeBytes: Long,
        val memoryPageCacheSizeBytes: Long,
        val memoryPageCacheEntryCount: Int,
    )

    data class CacheCleanupResult(
        val freedBytes: Long,
        val deletedFiles: Int,
        val deletedDirectories: Int,
    )

    data class DatabaseCompactResult(
        val compacted: Boolean,
        val sizeBeforeBytes: Long,
        val sizeAfterBytes: Long,
        val message: String,
    )

    internal class BoundedMemoryPageCache(
        private val maxBytes: Long = MAX_MEMORY_CACHE_BYTES,
        private val maxSingleEntryBytes: Long = MAX_SINGLE_MEMORY_ENTRY_BYTES,
    ) {
        data class Entry(
            val bytes: ByteArray,
            val mimeType: String,
        )

        private val lock = Any()
        private val map = LinkedHashMap<String, Entry>(64, 0.75f, true)
        private var currentBytes: Long = 0L

        fun get(key: String): Entry? =
            synchronized(lock) {
                map[key]
            }

        fun put(
            key: String,
            bytes: ByteArray,
            mimeType: String,
        ): Boolean {
            val size = bytes.size.toLong()
            if (size <= 0L || size > maxSingleEntryBytes || size > maxBytes) {
                return false
            }
            synchronized(lock) {
                map.remove(key)?.let { previous ->
                    currentBytes -= previous.bytes.size.toLong()
                }
                while (currentBytes + size > maxBytes && map.isNotEmpty()) {
                    val eldestKey = map.entries.iterator().next().key
                    val removed = map.remove(eldestKey)
                    if (removed != null) {
                        currentBytes -= removed.bytes.size.toLong()
                    }
                }
                map[key] = Entry(bytes, mimeType)
                currentBytes += size
            }
            return true
        }

        fun invalidatePrefix(prefix: String) {
            synchronized(lock) {
                val iterator = map.entries.iterator()
                while (iterator.hasNext()) {
                    val entry = iterator.next()
                    if (entry.key.startsWith(prefix)) {
                        currentBytes -= entry.value.bytes.size.toLong()
                        iterator.remove()
                    }
                }
            }
        }

        fun clear(): Pair<Long, Int> =
            synchronized(lock) {
                val bytes = currentBytes
                val count = map.size
                map.clear()
                currentBytes = 0L
                bytes to count
            }

        fun stats(): Pair<Long, Int> =
            synchronized(lock) {
                currentBytes to map.size
            }
    }

    internal val memoryPageCache = BoundedMemoryPageCache()

    private var cleanupJob: Job? = null

    fun scheduleCacheCleanup() {
        cleanupJob?.cancel()
        cleanupJob =
            scope.launch {
                // One-time delay so startup I/O stays clean, then run every 6 hours.
                delay(2.minutes)
                while (isActive) {
                    runCatching {
                        cleanupPageCache(
                            maxSizeMb = serverConfig.pageCacheMaxSizeMb.value,
                            maxAgeDays = serverConfig.pageCacheMaxAgeDays.value,
                        )
                        AiUpscaleService.cleanupUpscaleCacheLru()
                    }.onFailure { e ->
                        logger.warn(e) { "Scheduled page cache cleanup failed" }
                    }
                    delay(6.hours)
                }
            }
    }

    fun invalidateMemoryChapter(
        mangaId: Int,
        chapterId: Int,
    ) {
        memoryPageCache.invalidatePrefix("$mangaId:$chapterId:")
    }

    fun invalidateMemoryManga(mangaId: Int) {
        memoryPageCache.invalidatePrefix("$mangaId:")
    }

    suspend fun getOrFetchMemoryPage(
        mangaId: Int,
        chapterId: Int,
        pageIndex: Int,
        fetcher: suspend () -> Response,
    ): Pair<InputStream, String> {
        val key = "$mangaId:$chapterId:$pageIndex"
        memoryPageCache.get(key)?.let { cached ->
            return ByteArrayInputStream(cached.bytes) to cached.mimeType
        }

        val response = fetcher()
        try {
            if (response.code != 200) {
                throw Exception("request error! ${response.code}")
            }
            val bytes = response.body.bytes()
            val headerMime = response.header("Content-Type")?.takeIf { it.startsWith("image/") }?.lowercase()
            val detectedMime =
                ImageUtil.findImageType { ByteArrayInputStream(bytes) }?.mime
                    ?: headerMime
                    ?: "image/jpeg"
            memoryPageCache.put(key, bytes, detectedMime)
            return ByteArrayInputStream(bytes) to detectedMime
        } finally {
            response.closeQuietly()
        }
    }

    private suspend fun collectProtectedDownloadDirs(): Set<String> {
        val status = runCatching { DownloadManager.getStatus() }.getOrNull() ?: return emptySet()
        val protectedPaths = HashSet<String>()
        for (item in status.queue) {
            runCatching {
                val path = getChapterCachePath(item.mangaId, item.chapterId)
                protectedPaths.add(File(path).canonicalPath)
            }
        }
        return protectedPaths
    }

    private data class DirEntry(
        val dir: File,
        val sizeBytes: Long,
        val fileCount: Int,
        val lastModified: Long,
    )

    internal fun cleanupDirectoryLru(
        rootDir: File,
        maxSizeBytes: Long?,
        maxAgeMs: Long?,
        protectedCanonicalPaths: Set<String>,
        recentProtectMs: Long = RECENT_PROTECT_MS,
        nowMs: Long = System.currentTimeMillis(),
        deleteAllNonProtected: Boolean = false,
    ): CacheCleanupResult {
        if (!rootDir.exists() || !rootDir.isDirectory) {
            return CacheCleanupResult(0L, 0, 0)
        }

        val leafChapterDirs = mutableListOf<DirEntry>()

        fun scanDir(dir: File) {
            val children = dir.listFiles().orEmpty()
            if (children.isEmpty()) {
                return
            }
            val subDirs = children.filter { it.isDirectory }
            val files = children.filter { it.isFile }
            if (files.isNotEmpty() && dir != rootDir) {
                var size = 0L
                var newest = dir.lastModified()
                for (f in files) {
                    size += f.length()
                    val lm = f.lastModified()
                    if (lm > newest) newest = lm
                }
                leafChapterDirs.add(DirEntry(dir, size, files.size, newest))
            }
            for (sub in subDirs) {
                scanDir(sub)
            }
        }

        scanDir(rootDir)

        var freedBytes = 0L
        var deletedFiles = 0
        var deletedDirs = 0

        val remaining = mutableListOf<DirEntry>()

        for (entry in leafChapterDirs) {
            val canonical = runCatching { entry.dir.canonicalPath }.getOrDefault(entry.dir.absolutePath)
            val isProtected =
                canonical in protectedCanonicalPaths ||
                    (recentProtectMs > 0L && (nowMs - entry.lastModified) < recentProtectMs)

            val isExpired =
                !isProtected &&
                    (
                        deleteAllNonProtected ||
                            (maxAgeMs != null && maxAgeMs > 0L && (nowMs - entry.lastModified) > maxAgeMs)
                    )

            if (isExpired) {
                if (entry.dir.deleteRecursively()) {
                    freedBytes += entry.sizeBytes
                    deletedFiles += entry.fileCount
                    deletedDirs += 1
                }
            } else {
                remaining.add(entry)
            }
        }

        if (maxSizeBytes != null && maxSizeBytes > 0L) {
            var totalSize = remaining.sumOf { it.sizeBytes }
            if (totalSize > maxSizeBytes) {
                val candidates =
                    remaining
                        .filter { entry ->
                            val canonical = runCatching { entry.dir.canonicalPath }.getOrDefault(entry.dir.absolutePath)
                            canonical !in protectedCanonicalPaths &&
                                (recentProtectMs <= 0L || (nowMs - entry.lastModified) >= recentProtectMs)
                        }.sortedBy { it.lastModified }

                for (entry in candidates) {
                    if (totalSize <= maxSizeBytes) break
                    if (entry.dir.deleteRecursively()) {
                        totalSize -= entry.sizeBytes
                        freedBytes += entry.sizeBytes
                        deletedFiles += entry.fileCount
                        deletedDirs += 1
                    }
                }
            }
        }

        pruneEmptyDirectories(rootDir)
        return CacheCleanupResult(freedBytes, deletedFiles, deletedDirs)
    }

    private fun pruneEmptyDirectories(rootDir: File) {
        fun prune(dir: File): Boolean {
            val children = dir.listFiles().orEmpty()
            var allRemoved = true
            for (child in children) {
                if (child.isDirectory) {
                    if (!prune(child)) {
                        allRemoved = false
                    }
                } else {
                    allRemoved = false
                }
            }
            if (allRemoved && dir != rootDir) {
                return dir.delete()
            }
            return allRemoved
        }

        if (rootDir.exists() && rootDir.isDirectory) {
            prune(rootDir)
        }
    }

    suspend fun cleanupPageCache(
        maxSizeMb: Int,
        maxAgeDays: Int,
    ): CacheCleanupResult =
        cleanupMutex.withLock {
            withContext(Dispatchers.IO) {
                if (maxSizeMb <= 0 && maxAgeDays <= 0) {
                    return@withContext CacheCleanupResult(0L, 0, 0)
                }
                val protectedPaths = collectProtectedDownloadDirs()
                val maxSizeBytes = if (maxSizeMb > 0) maxSizeMb.toLong() * 1024L * 1024L else null
                val maxAgeMs = if (maxAgeDays > 0) maxAgeDays.toLong() * 24L * 60L * 60L * 1000L else null
                val result =
                    cleanupDirectoryLru(
                        rootDir = File(applicationDirs.tempMangaCacheRoot),
                        maxSizeBytes = maxSizeBytes,
                        maxAgeMs = maxAgeMs,
                        protectedCanonicalPaths = protectedPaths,
                    )
                if (result.freedBytes > 0L) {
                    logger.info {
                        "Page cache LRU cleanup freed ${result.freedBytes / (1024 * 1024)} MB " +
                            "(${result.deletedFiles} files, ${result.deletedDirectories} chapter folders)"
                    }
                }
                result
            }
        }

    suspend fun clearPageCache(): CacheCleanupResult =
        cleanupMutex.withLock {
            withContext(Dispatchers.IO) {
                val (memFreed, memCount) = memoryPageCache.clear()
                val protectedPaths = collectProtectedDownloadDirs()
                val diskResult =
                    cleanupDirectoryLru(
                        rootDir = File(applicationDirs.tempMangaCacheRoot),
                        maxSizeBytes = null,
                        maxAgeMs = null,
                        protectedCanonicalPaths = protectedPaths,
                        recentProtectMs = 0L,
                        deleteAllNonProtected = true,
                    )
                val upscaleCleared = AiUpscaleService.clearCache()
                ImageResponse.invalidatePathCache()
                CacheCleanupResult(
                    freedBytes = diskResult.freedBytes + memFreed + upscaleCleared.freedBytes,
                    deletedFiles = diskResult.deletedFiles + memCount + upscaleCleared.deletedFiles,
                    deletedDirectories = diskResult.deletedDirectories,
                )
            }
        }

    suspend fun clearThumbnailCache(): CacheCleanupResult =
        cleanupMutex.withLock {
            withContext(Dispatchers.IO) {
                val dir = File(applicationDirs.tempThumbnailCacheRoot)
                val (size, count) = measureDirectory(dir)
                if (dir.exists()) {
                    dir.listFiles().orEmpty().forEach { it.deleteRecursively() }
                }
                ImageResponse.invalidatePathCache()
                CacheCleanupResult(
                    freedBytes = size,
                    deletedFiles = count,
                    deletedDirectories = 0,
                )
            }
        }

    private fun measureDirectory(dir: File): Pair<Long, Int> {
        if (!dir.exists() || !dir.isDirectory) return 0L to 0
        var totalBytes = 0L
        var fileCount = 0
        val stack = ArrayDeque<File>()
        stack.add(dir)
        while (stack.isNotEmpty()) {
            val current = stack.removeLast()
            val files = current.listFiles() ?: continue
            for (file in files) {
                if (file.isDirectory) {
                    stack.add(file)
                } else if (file.isFile) {
                    totalBytes += file.length()
                    fileCount += 1
                }
            }
        }
        return totalBytes to fileCount
    }

    private fun measureH2DatabaseBytes(): Long {
        if (serverConfig.databaseType.value != DatabaseType.H2) return 0L
        val dataRoot = File(applicationDirs.dataRoot)
        val dbFiles = listOf("database.mv.db", "database.trace.db")
        return dbFiles.sumOf { name ->
            val file = File(dataRoot, name)
            if (file.isFile) file.length() else 0L
        }
    }

    suspend fun getStorageStats(): StorageStats =
        withContext(Dispatchers.IO) {
            val (pageBytes, pageFiles) = measureDirectory(File(applicationDirs.tempMangaCacheRoot))
            val (thumbBytes, thumbFiles) = measureDirectory(File(applicationDirs.tempThumbnailCacheRoot))
            val (downloadsBytes, _) = measureDirectory(File(applicationDirs.downloadsRoot))
            val (memBytes, memCount) = memoryPageCache.stats()
            StorageStats(
                databaseType = serverConfig.databaseType.value,
                databaseSizeBytes = measureH2DatabaseBytes(),
                pageCacheSizeBytes = pageBytes,
                pageCacheFileCount = pageFiles,
                thumbnailCacheSizeBytes = thumbBytes,
                thumbnailCacheFileCount = thumbFiles,
                downloadsSizeBytes = downloadsBytes,
                memoryPageCacheSizeBytes = memBytes,
                memoryPageCacheEntryCount = memCount,
            )
        }

    suspend fun compactDatabase(): DatabaseCompactResult =
        compactMutex.withLock {
            withContext(Dispatchers.IO) {
                if (serverConfig.databaseType.value != DatabaseType.H2) {
                    return@withContext DatabaseCompactResult(
                        compacted = false,
                        sizeBeforeBytes = 0L,
                        sizeAfterBytes = 0L,
                        message = "Database compaction is only supported for embedded H2 databases",
                    )
                }

                val sizeBefore = measureH2DatabaseBytes()
                transaction {
                    // Online MVStore compaction: safely reclaims unused chunks without closing connections.
                    exec("SET RETENTION_TIME 0")
                    exec("CHECKPOINT SYNC")
                    exec("CHECKPOINT SYNC")
                    exec("SET RETENTION_TIME 45000")
                }
                val sizeAfter = measureH2DatabaseBytes()
                logger.info {
                    "H2 database online compaction complete: ${sizeBefore / 1024} KB -> ${sizeAfter / 1024} KB"
                }
                DatabaseCompactResult(
                    compacted = true,
                    sizeBeforeBytes = sizeBefore,
                    sizeAfterBytes = sizeAfter,
                    message = "OK",
                )
            }
        }
}
