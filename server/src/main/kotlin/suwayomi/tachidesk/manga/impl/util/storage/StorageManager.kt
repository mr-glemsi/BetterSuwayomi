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
import org.jetbrains.exposed.v1.core.and
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.core.inList
import org.jetbrains.exposed.v1.core.isNull
import org.jetbrains.exposed.v1.core.neq
import org.jetbrains.exposed.v1.core.or
import org.jetbrains.exposed.v1.jdbc.deleteWhere
import org.jetbrains.exposed.v1.jdbc.select
import org.jetbrains.exposed.v1.jdbc.selectAll
import org.jetbrains.exposed.v1.jdbc.transactions.transaction
import org.jetbrains.exposed.v1.jdbc.update
import suwayomi.tachidesk.graphql.types.DatabaseType
import suwayomi.tachidesk.manga.impl.MangaList.proxyThumbnailUrl
import suwayomi.tachidesk.manga.impl.download.DownloadManager
import suwayomi.tachidesk.manga.impl.util.getChapterCachePath
import suwayomi.tachidesk.manga.impl.util.getMangaCacheDir
import suwayomi.tachidesk.manga.impl.util.getMangaDownloadDir
import suwayomi.tachidesk.manga.impl.util.source.GetSource
import suwayomi.tachidesk.manga.impl.util.translation.OcrCacheStore
import suwayomi.tachidesk.manga.model.table.CategoryMangaTable
import suwayomi.tachidesk.manga.model.table.ChapterMetaTable
import suwayomi.tachidesk.manga.model.table.ChapterTable
import suwayomi.tachidesk.manga.model.table.ChapterUserTable
import suwayomi.tachidesk.manga.model.table.MangaMetaTable
import suwayomi.tachidesk.manga.model.table.MangaTable
import suwayomi.tachidesk.manga.model.table.MangaUserTable
import suwayomi.tachidesk.manga.model.table.TrackRecordTable
import suwayomi.tachidesk.manga.model.table.getWithUserData
import suwayomi.tachidesk.server.ApplicationDirs
import suwayomi.tachidesk.server.serverConfig
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get
import xyz.nulldev.androidcompat.util.SafePath
import java.io.ByteArrayInputStream
import java.io.File
import java.io.FileOutputStream
import java.io.InputStream
import java.time.Instant
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.minutes

enum class ResidualMangaStatus {
    IN_HISTORY,
    HIDDEN_FROM_HISTORY,
    VISITED_ONLY,
}

enum class NonLibraryDataFilter {
    HAS_DATA_NEVER_IN_LIBRARY,
    HIDDEN_FROM_HISTORY,
    IN_HISTORY,
    REMOVED_FROM_LIBRARY,
    VISITED_ONLY,
    ALL,
}

object StorageManager {
    private val logger = KotlinLogging.logger {}
    private val applicationDirs: ApplicationDirs by lazy { Injekt.get() }
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val cleanupMutex = Mutex()
    private val compactMutex = Mutex()

    private const val MAX_MEMORY_CACHE_BYTES = 64L * 1024L * 1024L
    private const val MAX_SINGLE_MEMORY_ENTRY_BYTES = 16L * 1024L * 1024L
    private const val RECENT_PROTECT_MS = 10L * 60L * 1000L
    internal const val BROWSE_CLEANUP_RECENT_PROTECT_MS = 6L * 60L * 60L * 1000L
    internal const val BROWSE_DB_ROW_RETENTION_MS = 14L * 24L * 60L * 60L * 1000L
    private const val LAST_BROWSE_CLEANUP_MARKER = ".last_browse_data_cleanup"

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

    data class ResidualMangaDataItem(
        val mangaId: Int,
        val title: String,
        val sourceId: Long,
        val sourceName: String,
        val thumbnailUrl: String?,
        val status: ResidualMangaStatus,
        val neverInLibrary: Boolean,
        val hasData: Boolean,
        val chapterCount: Int,
        val readChapterCount: Int,
        val lastReadAt: Long,
        val cacheSizeBytes: Long,
        val downloadsSizeBytes: Long,
        val totalSizeBytes: Long,
    )

    data class NonLibraryMangaDataSummary(
        val items: List<ResidualMangaDataItem>,
        val totalCount: Int,
        val filteredCount: Int,
        val hasMore: Boolean,
        val hasDataNeverInLibraryCount: Int,
        val hasDataNeverInLibrarySizeBytes: Long,
        val hiddenFromHistoryCount: Int,
        val inHistoryCount: Int,
        val removedFromLibraryCount: Int,
        val visitedOnlyCount: Int,
        val totalSizeBytes: Long,
        val filteredSizeBytes: Long,
        val logsSizeBytes: Long,
        val logsFileCount: Int,
        val backupsSizeBytes: Long,
        val backupsFileCount: Int,
        val databaseType: DatabaseType,
        val databaseSizeBytes: Long,
    )

    data class PurgeMangaDataResult(
        val deletedMangaCount: Int,
        val resetLibraryMangaCount: Int,
        val freedBytes: Long,
        val deletedFiles: Int,
        val purgedMangaIds: List<Int>,
    )

    data class UnusedBrowseCleanupResult(
        val deletedMangaCount: Int,
        val freedBytes: Long,
        val deletedFiles: Int,
        val deletedMangaIds: List<Int>,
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
                    runCatching {
                        runScheduledUnusedBrowseCleanupIfDue()
                    }.onFailure { e ->
                        logger.warn(e) { "Scheduled unused browse data cleanup failed" }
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

    private fun indexThumbnailFilesByMangaId(): Map<Int, MutableList<File>> {
        val byId = HashMap<Int, MutableList<File>>()
        for (rootPath in listOf(applicationDirs.tempThumbnailCacheRoot, applicationDirs.thumbnailDownloadsRoot)) {
            val dir = File(rootPath)
            if (!dir.exists() || !dir.isDirectory) continue
            for (file in dir.listFiles().orEmpty()) {
                if (!file.isFile) continue
                val baseName = file.name.substringBefore('.')
                val mangaId = baseName.toIntOrNull() ?: continue
                byId.getOrPut(mangaId) { mutableListOf() }.add(file)
            }
        }
        return byId
    }

    private fun measureThumbnailSizesByMangaId(): Map<Int, Long> {
        val sizes = HashMap<Int, Long>()
        for ((mangaId, files) in indexThumbnailFilesByMangaId()) {
            sizes[mangaId] = files.sumOf { it.length() }
        }
        return sizes
    }

    private fun deleteThumbnailFiles(mangaId: Int): Pair<Long, Int> {
        var freedBytes = 0L
        var deletedFiles = 0
        val prefix = "$mangaId."
        val exact = mangaId.toString()
        for (rootPath in listOf(applicationDirs.tempThumbnailCacheRoot, applicationDirs.thumbnailDownloadsRoot)) {
            val dir = File(rootPath)
            if (!dir.exists() || !dir.isDirectory) continue
            for (file in dir.listFiles().orEmpty()) {
                if (!file.isFile) continue
                if (file.name == exact || file.name.startsWith(prefix)) {
                    val len = file.length()
                    if (file.delete()) {
                        freedBytes += len
                        deletedFiles += 1
                    }
                }
            }
        }
        return freedBytes to deletedFiles
    }

    private fun deleteDirAndPruneParent(
        dir: File,
        stopAt: File,
    ): Pair<Long, Int> {
        if (!dir.exists()) return 0L to 0
        val (size, count) =
            if (dir.isDirectory) {
                measureDirectory(dir)
            } else {
                dir.length() to 1
            }
        if (!dir.deleteRecursively()) {
            return 0L to 0
        }
        val stopCanonical = runCatching { stopAt.canonicalPath }.getOrNull()
        var parent = dir.parentFile
        while (parent != null) {
            val parentCanonical = runCatching { parent.canonicalPath }.getOrNull()
            if (parentCanonical == null || parentCanonical == stopCanonical) break
            if (!parent.listFiles().isNullOrEmpty()) break
            if (!parent.delete()) break
            parent = parent.parentFile
        }
        return size to count
    }

    private data class MangaRowSnapshot(
        val mangaId: Int,
        val title: String,
        val sourceId: Long,
        val inLibrary: Boolean,
        val otherUsersInLibrary: Boolean,
        val chapterIds: List<Int>,
    )

    private data class ChapterStatsAcc(
        var chapterCount: Int = 0,
        var readCount: Int = 0,
        var maxLastReadAt: Long = 0L,
        var hasProgressOrBookmarkOrDownload: Boolean = false,
    )

    private fun mangaDirKey(
        sourceName: String,
        title: String,
    ): String = "${SafePath.buildValidFilename(sourceName)}/${SafePath.buildValidFilename(title)}"

    private fun measureMangaDirsByKey(rootDir: File): Map<String, Long> {
        if (!rootDir.exists() || !rootDir.isDirectory) return emptyMap()
        val totals = HashMap<String, Long>()
        for (sourceDir in rootDir.listFiles().orEmpty()) {
            if (!sourceDir.isDirectory) continue
            val sourceKey = sourceDir.name
            for (mangaDir in sourceDir.listFiles().orEmpty()) {
                if (!mangaDir.isDirectory) continue
                val (size, _) = measureDirectory(mangaDir)
                if (size > 0L) {
                    totals["$sourceKey/${mangaDir.name}"] = size
                }
            }
        }
        return totals
    }

    private fun matchesNonLibraryFilter(
        item: ResidualMangaDataItem,
        filter: NonLibraryDataFilter,
    ): Boolean =
        when (filter) {
            NonLibraryDataFilter.HAS_DATA_NEVER_IN_LIBRARY -> item.neverInLibrary && item.hasData
            NonLibraryDataFilter.HIDDEN_FROM_HISTORY -> item.status == ResidualMangaStatus.HIDDEN_FROM_HISTORY
            NonLibraryDataFilter.IN_HISTORY -> item.status == ResidualMangaStatus.IN_HISTORY
            NonLibraryDataFilter.REMOVED_FROM_LIBRARY -> !item.neverInLibrary
            NonLibraryDataFilter.VISITED_ONLY -> item.status == ResidualMangaStatus.VISITED_ONLY
            NonLibraryDataFilter.ALL -> true
        }

    private suspend fun collectAllNonLibraryItems(userId: Int): List<ResidualMangaDataItem> {
        data class RawManga(
            val id: Int,
            val title: String,
            val sourceId: Long,
            val neverInLibrary: Boolean,
        )

        val (nonLibraryMangas, chapterStatsByManga, libraryMangas) =
            transaction {
                val trackedIds =
                    TrackRecordTable
                        .select(TrackRecordTable.mangaId)
                        .where { TrackRecordTable.user eq userId }
                        .map { it[TrackRecordTable.mangaId].value }
                        .toHashSet()

                val libMangas =
                    MangaTable
                        .getWithUserData(userId)
                        .select(MangaTable.title, MangaTable.sourceReference)
                        .where { MangaUserTable.inLibrary eq true }
                        .map { it[MangaTable.title] to it[MangaTable.sourceReference] }

                val mangas =
                    MangaTable
                        .getWithUserData(userId)
                        .selectAll()
                        .where {
                            MangaUserTable.inLibrary.isNull() or (MangaUserTable.inLibrary eq false)
                        }.map { row ->
                            val mangaId = row[MangaTable.id].value
                            val hasMangaUserRow = row.getOrNull(MangaUserTable.id) != null
                            val inLibAt = row.getOrNull(MangaUserTable.inLibraryAt) ?: 0L
                            val neverInLib = !hasMangaUserRow && inLibAt <= 0L && mangaId !in trackedIds
                            RawManga(
                                id = mangaId,
                                title = row[MangaTable.title],
                                sourceId = row[MangaTable.sourceReference],
                                neverInLibrary = neverInLib,
                            )
                        }

                val statsMap = HashMap<Int, ChapterStatsAcc>()
                if (mangas.isNotEmpty()) {
                    val ids = mangas.map { it.id }
                    ids.chunked(500).forEach { chunk ->
                        ChapterTable
                            .getWithUserData(userId)
                            .selectAll()
                            .where { ChapterTable.manga inList chunk }
                            .forEach { row ->
                                val mangaId = row[ChapterTable.manga].value
                                val acc = statsMap.getOrPut(mangaId) { ChapterStatsAcc() }
                                acc.chapterCount += 1
                                val isRead = row.getOrNull(ChapterUserTable.isRead) == true
                                if (isRead) acc.readCount += 1
                                val lastRead = row.getOrNull(ChapterUserTable.lastReadAt) ?: 0L
                                if (lastRead > acc.maxLastReadAt) acc.maxLastReadAt = lastRead
                                val lastPage = row.getOrNull(ChapterUserTable.lastPageRead) ?: 0
                                val isBookmarked = row.getOrNull(ChapterUserTable.isBookmarked) == true
                                val isDownloaded =
                                    row[ChapterTable.isDownloaded] ||
                                        row.getOrNull(ChapterUserTable.isDownloaded) == true
                                if (lastPage > 0 || isBookmarked || isDownloaded) {
                                    acc.hasProgressOrBookmarkOrDownload = true
                                }
                            }
                    }
                }
                Triple(mangas, statsMap, libMangas)
            }

        // Single-pass disk index: O(existing folders on disk) instead of O(N DB rows) syscalls
        val thumbSizes = measureThumbnailSizesByMangaId()
        val aiSizes = AiUpscaleService.measureMangaCacheSizesBytes()
        val ocrSizes = OcrCacheStore.getMangaCacheSizesBytes()
        val pageDirSizes = measureMangaDirsByKey(File(applicationDirs.tempMangaCacheRoot))
        val dlDirSizes = measureMangaDirsByKey(File(applicationDirs.mangaDownloadsRoot))
        val sourceNameCache = HashMap<Long, String>()

        val protectedLibraryDirKeys = HashSet<String>()
        if (pageDirSizes.isNotEmpty() || dlDirSizes.isNotEmpty()) {
            for ((libTitle, libSourceId) in libraryMangas) {
                val srcName =
                    sourceNameCache.getOrPut(libSourceId) {
                        runCatching { GetSource.getSourceOrStub(libSourceId).toString() }
                            .getOrDefault("Source $libSourceId")
                    }
                protectedLibraryDirKeys.add(mangaDirKey(srcName, libTitle))
            }
        }

        return nonLibraryMangas
            .map { manga ->
                val sourceName =
                    sourceNameCache.getOrPut(manga.sourceId) {
                        runCatching { GetSource.getSourceOrStub(manga.sourceId).toString() }
                            .getOrDefault("Source ${manga.sourceId}")
                    }
                val stats = chapterStatsByManga[manga.id]
                val thumbBytes = thumbSizes[manga.id] ?: 0L
                val aiBytes = aiSizes[manga.id] ?: 0L
                val ocrBytes = ocrSizes[manga.id] ?: 0L
                val dirKey =
                    if (pageDirSizes.isNotEmpty() || dlDirSizes.isNotEmpty()) {
                        mangaDirKey(sourceName, manga.title)
                    } else {
                        ""
                    }
                val sharesProtectedLibraryFolder = dirKey.isNotEmpty() && dirKey in protectedLibraryDirKeys
                val pageBytes =
                    if (dirKey.isNotEmpty() && !sharesProtectedLibraryFolder) pageDirSizes[dirKey] ?: 0L else 0L
                val dlBytes =
                    if (dirKey.isNotEmpty() && !sharesProtectedLibraryFolder) dlDirSizes[dirKey] ?: 0L else 0L
                val cacheBytes = thumbBytes + pageBytes + aiBytes + ocrBytes
                val totalBytes = cacheBytes + dlBytes

                val maxLastReadAt = stats?.maxLastReadAt ?: 0L
                val readCount = stats?.readCount ?: 0
                val hasReadingFootprint =
                    readCount > 0 ||
                        (stats?.hasProgressOrBookmarkOrDownload == true) ||
                        pageBytes > 0L ||
                        aiBytes > 0L ||
                        ocrBytes > 0L ||
                        dlBytes > 0L
                val hasData = totalBytes > 0L || hasReadingFootprint

                val status =
                    when {
                        maxLastReadAt > 0L -> ResidualMangaStatus.IN_HISTORY
                        hasReadingFootprint -> ResidualMangaStatus.HIDDEN_FROM_HISTORY
                        else -> ResidualMangaStatus.VISITED_ONLY
                    }

                ResidualMangaDataItem(
                    mangaId = manga.id,
                    title = manga.title,
                    sourceId = manga.sourceId,
                    sourceName = sourceName,
                    thumbnailUrl = if (thumbBytes > 0L) proxyThumbnailUrl(manga.id) else null,
                    status = status,
                    neverInLibrary = manga.neverInLibrary,
                    hasData = hasData,
                    chapterCount = stats?.chapterCount ?: 0,
                    readChapterCount = readCount,
                    lastReadAt = maxLastReadAt,
                    cacheSizeBytes = cacheBytes,
                    downloadsSizeBytes = dlBytes,
                    totalSizeBytes = totalBytes,
                )
            }.sortedWith(
                compareBy<ResidualMangaDataItem>(
                    { -it.totalSizeBytes },
                    {
                        when (it.status) {
                            ResidualMangaStatus.HIDDEN_FROM_HISTORY -> 0
                            ResidualMangaStatus.IN_HISTORY -> 1
                            ResidualMangaStatus.VISITED_ONLY -> 2
                        }
                    },
                    { -it.lastReadAt },
                    { -it.mangaId },
                ),
            )
    }

    suspend fun getNonLibraryMangaData(
        userId: Int,
        filter: NonLibraryDataFilter = NonLibraryDataFilter.HAS_DATA_NEVER_IN_LIBRARY,
        search: String? = null,
        offset: Int = 0,
        limit: Int = 80,
    ): NonLibraryMangaDataSummary =
        withContext(Dispatchers.IO) {
            val allItems = collectAllNonLibraryItems(userId)

            var hasDataNeverInLibraryCount = 0
            var hasDataNeverInLibrarySizeBytes = 0L
            var hiddenFromHistoryCount = 0
            var inHistoryCount = 0
            var removedFromLibraryCount = 0
            var visitedOnlyCount = 0
            var totalSizeBytes = 0L

            for (item in allItems) {
                totalSizeBytes += item.totalSizeBytes
                if (item.neverInLibrary && item.hasData) {
                    hasDataNeverInLibraryCount += 1
                    hasDataNeverInLibrarySizeBytes += item.totalSizeBytes
                }
                if (!item.neverInLibrary) {
                    removedFromLibraryCount += 1
                }
                when (item.status) {
                    ResidualMangaStatus.HIDDEN_FROM_HISTORY -> hiddenFromHistoryCount += 1
                    ResidualMangaStatus.IN_HISTORY -> inHistoryCount += 1
                    ResidualMangaStatus.VISITED_ONLY -> visitedOnlyCount += 1
                }
            }

            val query = search?.trim()?.lowercase().orEmpty()
            val filtered =
                allItems.filter { item ->
                    if (!matchesNonLibraryFilter(item, filter)) return@filter false
                    if (query.isEmpty()) return@filter true
                    item.title.lowercase().contains(query) || item.sourceName.lowercase().contains(query)
                }

            val safeOffset = offset.coerceAtLeast(0)
            val safeLimit = limit.coerceIn(1, 200)
            val pageSlice =
                if (safeOffset < filtered.size) {
                    filtered.subList(safeOffset, minOf(safeOffset + safeLimit, filtered.size))
                } else {
                    emptyList()
                }

            val (logsBytes, logsFiles) = measureDirectory(File(applicationDirs.dataRoot, "logs"))
            val (backupsBytes, backupsFiles) = measureDirectory(File(applicationDirs.automatedBackupRoot))

            NonLibraryMangaDataSummary(
                items = pageSlice,
                totalCount = allItems.size,
                filteredCount = filtered.size,
                hasMore = safeOffset + pageSlice.size < filtered.size,
                hasDataNeverInLibraryCount = hasDataNeverInLibraryCount,
                hasDataNeverInLibrarySizeBytes = hasDataNeverInLibrarySizeBytes,
                hiddenFromHistoryCount = hiddenFromHistoryCount,
                inHistoryCount = inHistoryCount,
                removedFromLibraryCount = removedFromLibraryCount,
                visitedOnlyCount = visitedOnlyCount,
                totalSizeBytes = totalSizeBytes,
                filteredSizeBytes = filtered.sumOf { it.totalSizeBytes },
                logsSizeBytes = logsBytes,
                logsFileCount = logsFiles,
                backupsSizeBytes = backupsBytes,
                backupsFileCount = backupsFiles,
                databaseType = serverConfig.databaseType.value,
                databaseSizeBytes = measureH2DatabaseBytes(),
            )
        }

    suspend fun purgeMangaData(
        userId: Int,
        mangaIds: List<Int>? = null,
        purgeAllNonLibrary: Boolean = false,
        filter: NonLibraryDataFilter? = null,
        search: String? = null,
    ): PurgeMangaDataResult =
        cleanupMutex.withLock {
            withContext(Dispatchers.IO) {
                val query = search?.trim()?.lowercase().orEmpty()
                val targetIds =
                    if (purgeAllNonLibrary) {
                        val effectiveFilter = filter ?: NonLibraryDataFilter.ALL
                        if (effectiveFilter == NonLibraryDataFilter.ALL && query.isEmpty()) {
                            transaction {
                                MangaTable
                                    .getWithUserData(userId)
                                    .selectAll()
                                    .where {
                                        MangaUserTable.inLibrary.isNull() or (MangaUserTable.inLibrary eq false)
                                    }.map { it[MangaTable.id].value }
                            }
                        } else {
                            collectAllNonLibraryItems(userId)
                                .filter { item ->
                                    matchesNonLibraryFilter(item, effectiveFilter) &&
                                        (
                                            query.isEmpty() ||
                                                item.title.lowercase().contains(query) ||
                                                item.sourceName.lowercase().contains(query)
                                        )
                                }.map { it.mangaId }
                        }
                    } else {
                        mangaIds.orEmpty().distinct()
                    }

                if (targetIds.isEmpty()) {
                    return@withContext PurgeMangaDataResult(0, 0, 0L, 0, emptyList())
                }

                val (snapshots, protectedLibraryEntries) =
                    transaction {
                        val mangaRows = HashMap<Int, Pair<String, Long>>()
                        targetIds.chunked(500).forEach { chunk ->
                            MangaTable
                                .selectAll()
                                .where { MangaTable.id inList chunk }
                                .forEach { row ->
                                    mangaRows[row[MangaTable.id].value] =
                                        row[MangaTable.title] to row[MangaTable.sourceReference]
                                }
                        }
                        if (mangaRows.isEmpty()) return@transaction emptyList<MangaRowSnapshot>() to emptyList<Triple<Int, String, Long>>()

                        val foundIds = mangaRows.keys.toList()
                        val userInLibSet = HashSet<Int>()
                        val otherUsersInLibSet = HashSet<Int>()
                        val chaptersByManga = HashMap<Int, MutableList<Int>>()

                        foundIds.chunked(500).forEach { chunk ->
                            MangaUserTable
                                .selectAll()
                                .where { (MangaUserTable.manga inList chunk) and (MangaUserTable.inLibrary eq true) }
                                .forEach { row ->
                                    val mId = row[MangaUserTable.manga].value
                                    if (row[MangaUserTable.user].value == userId) {
                                        userInLibSet.add(mId)
                                    } else {
                                        otherUsersInLibSet.add(mId)
                                    }
                                }
                            ChapterTable
                                .selectAll()
                                .where { ChapterTable.manga inList chunk }
                                .forEach { row ->
                                    chaptersByManga
                                        .getOrPut(row[ChapterTable.manga].value) { mutableListOf() }
                                        .add(row[ChapterTable.id].value)
                                }
                        }

                        // Collect ALL library manga (any user) to protect shared SourceName/Title folders on disk
                        val libEntries =
                            MangaTable
                                .innerJoin(MangaUserTable)
                                .select(MangaTable.id, MangaTable.title, MangaTable.sourceReference)
                                .where { MangaUserTable.inLibrary eq true }
                                .map {
                                    Triple(
                                        it[MangaTable.id].value,
                                        it[MangaTable.title],
                                        it[MangaTable.sourceReference],
                                    )
                                }.distinctBy { it.first }

                        val snaps =
                            foundIds.map { id ->
                                val (title, sourceId) = mangaRows.getValue(id)
                                MangaRowSnapshot(
                                    mangaId = id,
                                    title = title,
                                    sourceId = sourceId,
                                    inLibrary = id in userInLibSet,
                                    otherUsersInLibrary = id in otherUsersInLibSet,
                                    chapterIds = chaptersByManga[id].orEmpty(),
                                )
                            }
                        snaps to libEntries
                    }

                // Pre-index existing disk artifacts so purging thousands of DB-only rows does zero wasted syscalls
                val existingThumbIds = measureThumbnailSizesByMangaId().keys
                val existingAiIds = AiUpscaleService.measureMangaCacheSizesBytes().keys
                val existingOcrIds = OcrCacheStore.getMangaCacheSizesBytes().keys
                val existingPageDirKeys = measureMangaDirsByKey(File(applicationDirs.tempMangaCacheRoot)).keys
                val existingDlDirKeys = measureMangaDirsByKey(File(applicationDirs.mangaDownloadsRoot)).keys
                val activeQueuedChapterIds =
                    runCatching { DownloadManager.getStatus().queue.map { it.chapterId }.toHashSet() }
                        .getOrDefault(emptySet())

                val sourceNameCache = HashMap<Long, String>()
                val targetIdSet = snapshots.map { it.mangaId }.toHashSet()
                // Any folder belonging to a library manga that is NOT itself being explicitly purged/reset is protected
                val protectedLibraryDirKeys = HashSet<String>()
                if (existingPageDirKeys.isNotEmpty() || existingDlDirKeys.isNotEmpty()) {
                    for ((libId, libTitle, libSourceId) in protectedLibraryEntries) {
                        if (libId in targetIdSet) continue
                        val srcName =
                            sourceNameCache.getOrPut(libSourceId) {
                                runCatching { GetSource.getSourceOrStub(libSourceId).toString() }
                                    .getOrDefault("Source $libSourceId")
                            }
                        protectedLibraryDirKeys.add(mangaDirKey(srcName, libTitle))
                    }
                }

                var deletedMangaCount = 0
                var resetLibraryMangaCount = 0
                var freedBytes = 0L
                var deletedFiles = 0
                val purgedIds = ArrayList<Int>(snapshots.size)
                val fullDeleteMangaIds = ArrayList<Int>()
                val multiUserCleanSnaps = ArrayList<MangaRowSnapshot>()
                val resetLibrarySnaps = ArrayList<MangaRowSnapshot>()
                val now = Instant.now().epochSecond

                for (snap in snapshots) {
                    if (activeQueuedChapterIds.isNotEmpty() && snap.chapterIds.any { it in activeQueuedChapterIds }) {
                        runCatching { DownloadManager.dequeue(snap.chapterIds) }
                    }
                    invalidateMemoryManga(snap.mangaId)
                    if (snap.mangaId in existingOcrIds) {
                        OcrCacheStore.deleteMangaCache(snap.mangaId, snap.chapterIds)
                    }
                    if (snap.mangaId in existingAiIds) {
                        val aiResult = AiUpscaleService.deleteMangaCache(snap.mangaId)
                        freedBytes += aiResult.freedBytes
                        deletedFiles += aiResult.deletedFiles
                    }

                    if (existingPageDirKeys.isNotEmpty() || existingDlDirKeys.isNotEmpty()) {
                        val sourceName =
                            sourceNameCache.getOrPut(snap.sourceId) {
                                runCatching { GetSource.getSourceOrStub(snap.sourceId).toString() }
                                    .getOrDefault("Source ${snap.sourceId}")
                            }
                        val dirKey = mangaDirKey(sourceName, snap.title)
                        val isProtectedFolder = dirKey in protectedLibraryDirKeys
                        if (!isProtectedFolder && dirKey in existingPageDirKeys) {
                            val (pageFreed, pageFiles) =
                                deleteDirAndPruneParent(
                                    dir = File(getMangaCacheDir(snap.title, sourceName)),
                                    stopAt = File(applicationDirs.tempMangaCacheRoot),
                                )
                            freedBytes += pageFreed
                            deletedFiles += pageFiles
                        }
                        if (!isProtectedFolder && dirKey in existingDlDirKeys) {
                            val (dlFreed, dlFiles) =
                                deleteDirAndPruneParent(
                                    dir = File(getMangaDownloadDir(snap.title, sourceName)),
                                    stopAt = File(applicationDirs.mangaDownloadsRoot),
                                )
                            freedBytes += dlFreed
                            deletedFiles += dlFiles
                        }
                    }

                    if (snap.inLibrary) {
                        resetLibrarySnaps.add(snap)
                        resetLibraryMangaCount += 1
                    } else if (!snap.otherUsersInLibrary) {
                        if (snap.mangaId in existingThumbIds) {
                            val (thumbFreed, thumbFiles) = deleteThumbnailFiles(snap.mangaId)
                            freedBytes += thumbFreed
                            deletedFiles += thumbFiles
                        }
                        fullDeleteMangaIds.add(snap.mangaId)
                        deletedMangaCount += 1
                    } else {
                        multiUserCleanSnaps.add(snap)
                        deletedMangaCount += 1
                    }
                    purgedIds.add(snap.mangaId)
                }

                // Batch DB mutations in chunks of 500 for instant performance even on 10,000+ rows
                transaction {
                    if (resetLibrarySnaps.isNotEmpty()) {
                        val allResetChapterIds = resetLibrarySnaps.flatMap { it.chapterIds }
                        allResetChapterIds.chunked(500).forEach { chunk ->
                            ChapterUserTable.update({
                                (ChapterUserTable.user eq userId) and (ChapterUserTable.chapter inList chunk)
                            }) {
                                it[isRead] = false
                                it[isBookmarked] = false
                                it[lastPageRead] = 0
                                it[lastPageOffset] = 0.0
                                it[lastReadAt] = 0L
                                it[isDownloaded] = false
                                it[isDownloadRequested] = false
                                it[lastModifiedAt] = now
                            }
                            ChapterTable.update({ ChapterTable.id inList chunk }) {
                                it[isDownloaded] = false
                            }
                            ChapterMetaTable.deleteWhere {
                                (ChapterMetaTable.user eq userId) and (ChapterMetaTable.ref inList chunk)
                            }
                        }
                    }

                    fullDeleteMangaIds.chunked(500).forEach { chunk ->
                        MangaTable.deleteWhere { MangaTable.id inList chunk }
                    }

                    if (multiUserCleanSnaps.isNotEmpty()) {
                        val multiMangaIds = multiUserCleanSnaps.map { it.mangaId }
                        val multiChapterIds = multiUserCleanSnaps.flatMap { it.chapterIds }
                        multiChapterIds.chunked(500).forEach { chunk ->
                            ChapterUserTable.deleteWhere {
                                (ChapterUserTable.user eq userId) and (ChapterUserTable.chapter inList chunk)
                            }
                            ChapterMetaTable.deleteWhere {
                                (ChapterMetaTable.user eq userId) and (ChapterMetaTable.ref inList chunk)
                            }
                        }
                        multiMangaIds.chunked(500).forEach { chunk ->
                            MangaUserTable.deleteWhere {
                                (MangaUserTable.user eq userId) and (MangaUserTable.manga inList chunk)
                            }
                            MangaMetaTable.deleteWhere {
                                (MangaMetaTable.user eq userId) and (MangaMetaTable.ref inList chunk)
                            }
                            CategoryMangaTable.deleteWhere {
                                (CategoryMangaTable.user eq userId) and (CategoryMangaTable.manga inList chunk)
                            }
                            TrackRecordTable.deleteWhere {
                                (TrackRecordTable.user eq userId) and (TrackRecordTable.mangaId inList chunk)
                            }
                        }
                    }
                }

                ImageResponse.invalidatePathCache()
                logger.info {
                    "Purged manga data: deleted=$deletedMangaCount resetLibrary=$resetLibraryMangaCount freed=${freedBytes / 1024}KB files=$deletedFiles"
                }
                PurgeMangaDataResult(
                    deletedMangaCount = deletedMangaCount,
                    resetLibraryMangaCount = resetLibraryMangaCount,
                    freedBytes = freedBytes,
                    deletedFiles = deletedFiles,
                    purgedMangaIds = purgedIds,
                )
            }
        }

    suspend fun clearServerLogs(): CacheCleanupResult =
        cleanupMutex.withLock {
            withContext(Dispatchers.IO) {
                val logsDir = File(applicationDirs.dataRoot, "logs")
                if (!logsDir.exists() || !logsDir.isDirectory) {
                    return@withContext CacheCleanupResult(0L, 0, 0)
                }
                var freedBytes = 0L
                var cleanedFiles = 0
                for (file in logsDir.listFiles().orEmpty()) {
                    if (!file.isFile) continue
                    val sizeBefore = file.length()
                    if (file.name.endsWith(".gz", ignoreCase = true) || file.name.endsWith(".zip", ignoreCase = true)) {
                        if (file.delete()) {
                            freedBytes += sizeBefore
                            cleanedFiles += 1
                        }
                    } else if (file.name.endsWith(".log", ignoreCase = true)) {
                        val truncated =
                            runCatching {
                                FileOutputStream(file, false).close()
                                true
                            }.getOrDefault(false)
                        if (truncated) {
                            val sizeAfter = file.length()
                            freedBytes += (sizeBefore - sizeAfter).coerceAtLeast(0L)
                            if (sizeBefore > sizeAfter) cleanedFiles += 1
                        } else if (file.delete()) {
                            freedBytes += sizeBefore
                            cleanedFiles += 1
                        }
                    }
                }
                CacheCleanupResult(
                    freedBytes = freedBytes,
                    deletedFiles = cleanedFiles,
                    deletedDirectories = 0,
                )
            }
        }

    internal fun lastBrowseCleanupMarkerFile(): File = File(applicationDirs.dataRoot, LAST_BROWSE_CLEANUP_MARKER)

    internal suspend fun runScheduledUnusedBrowseCleanupIfDue(
        intervalDays: Int = serverConfig.autoCleanBrowseDataDays.value,
        nowMs: Long = System.currentTimeMillis(),
        recentProtectMs: Long = BROWSE_CLEANUP_RECENT_PROTECT_MS,
        dbRowRetentionMs: Long = BROWSE_DB_ROW_RETENTION_MS,
    ): UnusedBrowseCleanupResult? {
        if (intervalDays <= 0) {
            return null
        }
        val markerFile = lastBrowseCleanupMarkerFile()
        val lastRunMs =
            runCatching {
                if (markerFile.isFile) markerFile.readText().trim().toLongOrNull() ?: 0L else 0L
            }.getOrDefault(0L)
        val intervalMs = intervalDays.toLong() * 24L * 60L * 60L * 1000L
        if (lastRunMs in 1L..nowMs && (nowMs - lastRunMs) < intervalMs) {
            return null
        }
        val result =
            cleanupUnusedBrowseManga(
                recentProtectMs = recentProtectMs,
                dbRowRetentionMs = dbRowRetentionMs,
                nowMs = nowMs,
            )
        runCatching {
            markerFile.parentFile?.mkdirs()
            markerFile.writeText(nowMs.toString())
        }.onFailure { e ->
            logger.warn(e) { "Failed to persist last browse cleanup timestamp" }
        }
        return result
    }

    /**
     * Two-tier automatic cleanup for unvisited Discover / Browse / Search series (initialized == false,
     * no MangaUserTable / TrackRecordTable / CategoryMangaTable rows, no read/bookmarked/downloaded chapters):
     * - Tier 1 (frequent): removes disk cover files older than [recentProtectMs] (default 6h) while keeping
     *   the lightweight MangaTable row so active Discover feeds never hit missing-ID errors and can re-fetch
     *   covers on demand.
     * - Tier 2 (deferred): deletes MangaTable rows older than [dbRowRetentionMs] (default 14d, aligned with
     *   Discover cache TTL) along with their cover files.
     * Never touches shared SourceName/Title library download or page cache folders (protectedLibraryDirKeys safe).
     */
    suspend fun cleanupUnusedBrowseManga(
        recentProtectMs: Long = BROWSE_CLEANUP_RECENT_PROTECT_MS,
        dbRowRetentionMs: Long = BROWSE_DB_ROW_RETENTION_MS,
        nowMs: Long = System.currentTimeMillis(),
    ): UnusedBrowseCleanupResult =
        cleanupMutex.withLock {
            withContext(Dispatchers.IO) {
                data class CandidateManga(
                    val id: Int,
                    val title: String,
                    val sourceId: Long,
                    val lastFetchedAt: Long,
                    val thumbnailUrlLastFetched: Long,
                    val chaptersLastFetchedAt: Long,
                )

                val (candidates, protectedLibraryEntries) =
                    transaction {
                        val rawCandidates =
                            MangaTable
                                .select(
                                    MangaTable.id,
                                    MangaTable.title,
                                    MangaTable.sourceReference,
                                    MangaTable.lastFetchedAt,
                                    MangaTable.thumbnailUrlLastFetched,
                                    MangaTable.chaptersLastFetchedAt,
                                ).where { MangaTable.initialized eq false }
                                .map { row ->
                                    CandidateManga(
                                        id = row[MangaTable.id].value,
                                        title = row[MangaTable.title],
                                        sourceId = row[MangaTable.sourceReference],
                                        lastFetchedAt = row[MangaTable.lastFetchedAt],
                                        thumbnailUrlLastFetched = row[MangaTable.thumbnailUrlLastFetched],
                                        chaptersLastFetchedAt = row[MangaTable.chaptersLastFetchedAt],
                                    )
                                }

                        if (rawCandidates.isEmpty()) {
                            return@transaction emptyList<CandidateManga>() to emptyList<Pair<String, Long>>()
                        }

                        val candidateIds = rawCandidates.map { it.id }
                        val excludedIds = HashSet<Int>()

                        candidateIds.chunked(500).forEach { chunk ->
                            // Any MangaUserTable row (any user, inLibrary true or false) excludes the manga
                            MangaUserTable
                                .select(MangaUserTable.manga)
                                .where { MangaUserTable.manga inList chunk }
                                .forEach { excludedIds.add(it[MangaUserTable.manga].value) }

                            // Any TrackRecordTable row (any user) excludes the manga
                            TrackRecordTable
                                .select(TrackRecordTable.mangaId)
                                .where { TrackRecordTable.mangaId inList chunk }
                                .forEach { excludedIds.add(it[TrackRecordTable.mangaId].value) }

                            // Any CategoryMangaTable row excludes the manga
                            CategoryMangaTable
                                .select(CategoryMangaTable.manga)
                                .where { CategoryMangaTable.manga inList chunk }
                                .forEach { excludedIds.add(it[CategoryMangaTable.manga].value) }

                            // Any downloaded, read, bookmarked, or partially read chapter excludes the manga
                            val chapterToManga = HashMap<Int, Int>()
                            ChapterTable
                                .select(ChapterTable.id, ChapterTable.manga, ChapterTable.isDownloaded)
                                .where { ChapterTable.manga inList chunk }
                                .forEach { row ->
                                    val mId = row[ChapterTable.manga].value
                                    if (row[ChapterTable.isDownloaded]) {
                                        excludedIds.add(mId)
                                    } else if (mId !in excludedIds) {
                                        chapterToManga[row[ChapterTable.id].value] = mId
                                    }
                                }

                            if (chapterToManga.isNotEmpty()) {
                                chapterToManga.keys.toList().chunked(500).forEach { chChunk ->
                                    ChapterUserTable
                                        .select(
                                            ChapterUserTable.chapter,
                                            ChapterUserTable.isRead,
                                            ChapterUserTable.isBookmarked,
                                            ChapterUserTable.isDownloaded,
                                            ChapterUserTable.isDownloadRequested,
                                            ChapterUserTable.lastPageRead,
                                            ChapterUserTable.lastReadAt,
                                        ).where { ChapterUserTable.chapter inList chChunk }
                                        .forEach { row ->
                                            val hasUserData =
                                                row[ChapterUserTable.isRead] ||
                                                    row[ChapterUserTable.isBookmarked] ||
                                                    row[ChapterUserTable.isDownloaded] ||
                                                    row[ChapterUserTable.isDownloadRequested] ||
                                                    row[ChapterUserTable.lastPageRead] > 0 ||
                                                    row[ChapterUserTable.lastReadAt] > 0L
                                            if (hasUserData) {
                                                chapterToManga[row[ChapterUserTable.chapter].value]?.let {
                                                    excludedIds.add(it)
                                                }
                                            }
                                        }
                                }
                            }
                        }

                        val libEntries =
                            MangaTable
                                .innerJoin(MangaUserTable)
                                .select(MangaTable.title, MangaTable.sourceReference)
                                .where { MangaUserTable.inLibrary eq true }
                                .map { it[MangaTable.title] to it[MangaTable.sourceReference] }

                        rawCandidates.filter { it.id !in excludedIds } to libEntries
                    }

                if (candidates.isEmpty()) {
                    return@withContext UnusedBrowseCleanupResult(0, 0L, 0, emptyList())
                }

                val activeQueuedMangaIds =
                    runCatching { DownloadManager.getStatus().queue.map { it.mangaId }.toHashSet() }
                        .getOrDefault(emptySet())

                val sourceNameCache = HashMap<Long, String>()
                val protectedLibraryDirKeys = HashSet<String>()
                for ((libTitle, libSourceId) in protectedLibraryEntries) {
                    val srcName =
                        sourceNameCache.getOrPut(libSourceId) {
                            runCatching { GetSource.getSourceOrStub(libSourceId).toString() }
                                .getOrDefault("Source $libSourceId")
                        }
                    protectedLibraryDirKeys.add(mangaDirKey(srcName, libTitle))
                }

                val thumbFilesByMangaId = indexThumbnailFilesByMangaId()
                val effectiveDbRetentionMs = maxOf(dbRowRetentionMs, recentProtectMs)
                val coverCutoffMs = if (recentProtectMs > 0L) nowMs - recentProtectMs else Long.MIN_VALUE
                val dbRowCutoffMs = if (effectiveDbRetentionMs > 0L) nowMs - effectiveDbRetentionMs else Long.MIN_VALUE

                val eligibleDbDeleteIds = ArrayList<Int>(candidates.size)
                val eligibleCoverCleanIds = ArrayList<Int>(candidates.size)
                for (candidate in candidates) {
                    if (candidate.id in activeQueuedMangaIds) continue

                    val latestDbActivityMs =
                        maxOf(
                            if (candidate.lastFetchedAt > 0L) candidate.lastFetchedAt * 1000L else 0L,
                            if (candidate.thumbnailUrlLastFetched > 0L) candidate.thumbnailUrlLastFetched * 1000L else 0L,
                            if (candidate.chaptersLastFetchedAt > 0L) candidate.chaptersLastFetchedAt * 1000L else 0L,
                        )
                    val thumbFiles = thumbFilesByMangaId[candidate.id].orEmpty()
                    val latestThumbMs = thumbFiles.maxOfOrNull { it.lastModified() } ?: 0L
                    val latestActivityMs = maxOf(latestDbActivityMs, latestThumbMs)

                    val isOlderThanRecentProtect = recentProtectMs <= 0L || latestActivityMs < coverCutoffMs
                    if (!isOlderThanRecentProtect) {
                        continue
                    }

                    val isExpiredForDbDelete = effectiveDbRetentionMs <= 0L || latestActivityMs < dbRowCutoffMs
                    if (isExpiredForDbDelete) {
                        // Keep protectedLibraryDirKeys respected: even if a same-source duplicate shares a
                        // library folder key, only its own DB row and <mangaId> cover file may be removed,
                        // never any shared SourceName/Title folder on disk.
                        val srcName =
                            sourceNameCache.getOrPut(candidate.sourceId) {
                                runCatching { GetSource.getSourceOrStub(candidate.sourceId).toString() }
                                    .getOrDefault("Source ${candidate.sourceId}")
                            }
                        val sharesProtectedLibraryDir = mangaDirKey(srcName, candidate.title) in protectedLibraryDirKeys
                        if (sharesProtectedLibraryDir) {
                            logger.debug {
                                "Auto-cleaning expired unvisited duplicate mangaId=${candidate.id} sharing protected library folder; only DB row and <mangaId> cover will be removed"
                            }
                        }
                        eligibleDbDeleteIds.add(candidate.id)
                    } else if (thumbFiles.isNotEmpty()) {
                        // Tier 1: free disk cover cache while retaining the lightweight DB row during Discover TTL.
                        eligibleCoverCleanIds.add(candidate.id)
                    }
                }

                if (eligibleDbDeleteIds.isEmpty() && eligibleCoverCleanIds.isEmpty()) {
                    return@withContext UnusedBrowseCleanupResult(0, 0L, 0, emptyList())
                }

                // Atomically re-verify eligibility inside the transaction to guard against
                // concurrent user clicks / library adds while scanning.
                val deletedIds = ArrayList<Int>(eligibleDbDeleteIds.size)
                val coverOnlyCleanIds = ArrayList<Int>(eligibleCoverCleanIds.size)
                transaction {
                    fun filterConfirmedUninitialized(ids: List<Int>): List<Int> {
                        val confirmedAll = ArrayList<Int>(ids.size)
                        ids.chunked(500).forEach { chunk ->
                            val stillUninitialized =
                                MangaTable
                                    .select(MangaTable.id)
                                    .where { (MangaTable.id inList chunk) and (MangaTable.initialized eq false) }
                                    .map { it[MangaTable.id].value }
                                    .toHashSet()
                            if (stillUninitialized.isEmpty()) return@forEach

                            val checkIds = stillUninitialized.toList()
                            MangaUserTable
                                .select(MangaUserTable.manga)
                                .where { MangaUserTable.manga inList checkIds }
                                .forEach { stillUninitialized.remove(it[MangaUserTable.manga].value) }
                            TrackRecordTable
                                .select(TrackRecordTable.mangaId)
                                .where { TrackRecordTable.mangaId inList checkIds }
                                .forEach { stillUninitialized.remove(it[TrackRecordTable.mangaId].value) }
                            CategoryMangaTable
                                .select(CategoryMangaTable.manga)
                                .where { CategoryMangaTable.manga inList checkIds }
                                .forEach { stillUninitialized.remove(it[CategoryMangaTable.manga].value) }

                            if (stillUninitialized.isNotEmpty()) {
                                confirmedAll.addAll(stillUninitialized)
                            }
                        }
                        return confirmedAll
                    }

                    if (eligibleDbDeleteIds.isNotEmpty()) {
                        val confirmedDelete = filterConfirmedUninitialized(eligibleDbDeleteIds)
                        confirmedDelete.chunked(500).forEach { chunk ->
                            MangaTable.deleteWhere { MangaTable.id inList chunk }
                        }
                        deletedIds.addAll(confirmedDelete)
                    }

                    if (eligibleCoverCleanIds.isNotEmpty()) {
                        val confirmedCoverOnly = filterConfirmedUninitialized(eligibleCoverCleanIds)
                        coverOnlyCleanIds.addAll(confirmedCoverOnly)
                    }
                }

                var freedBytes = 0L
                var deletedFiles = 0
                for (mangaId in deletedIds) {
                    invalidateMemoryManga(mangaId)
                    for (file in thumbFilesByMangaId[mangaId].orEmpty()) {
                        val len = file.length()
                        if (file.delete()) {
                            freedBytes += len
                            deletedFiles += 1
                        }
                    }
                }
                for (mangaId in coverOnlyCleanIds) {
                    for (file in thumbFilesByMangaId[mangaId].orEmpty()) {
                        val len = file.length()
                        if (file.delete()) {
                            freedBytes += len
                            deletedFiles += 1
                        }
                    }
                }

                if (deletedFiles > 0) {
                    ImageResponse.invalidatePathCache()
                }
                if (deletedIds.isNotEmpty() || deletedFiles > 0) {
                    logger.info {
                        "Auto-cleaned unused browse data: ${deletedIds.size} expired DB rows, $deletedFiles cover files (${freedBytes / 1024} KB)"
                    }
                }

                UnusedBrowseCleanupResult(
                    deletedMangaCount = deletedIds.size,
                    freedBytes = freedBytes,
                    deletedFiles = deletedFiles,
                    deletedMangaIds = deletedIds,
                )
            }
        }
}
