package suwayomi.tachidesk.graphql.queries

/*
 * Copyright (C) Contributors to the Suwayomi project
 *
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/. */

import com.expediagroup.graphql.generator.annotations.GraphQLIgnore
import suwayomi.tachidesk.graphql.directives.RequireAuth
import suwayomi.tachidesk.graphql.types.DatabaseType
import suwayomi.tachidesk.manga.impl.util.storage.NonLibraryDataFilter
import suwayomi.tachidesk.manga.impl.util.storage.ResidualMangaStatus
import suwayomi.tachidesk.manga.impl.util.storage.StorageManager
import suwayomi.tachidesk.server.JavalinSetup.future
import java.util.concurrent.CompletableFuture

class StorageQuery {
    data class StorageStatsPayload(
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

    data class ResidualMangaDataPayloadItem(
        val mangaId: Int,
        val title: String,
        val sourceId: String,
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

    data class NonLibraryMangaDataPayload(
        val items: List<ResidualMangaDataPayloadItem>,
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

    @RequireAuth
    fun storageStats(): CompletableFuture<StorageStatsPayload> =
        future {
            val stats = StorageManager.getStorageStats()
            StorageStatsPayload(
                databaseType = stats.databaseType,
                databaseSizeBytes = stats.databaseSizeBytes,
                pageCacheSizeBytes = stats.pageCacheSizeBytes,
                pageCacheFileCount = stats.pageCacheFileCount,
                thumbnailCacheSizeBytes = stats.thumbnailCacheSizeBytes,
                thumbnailCacheFileCount = stats.thumbnailCacheFileCount,
                downloadsSizeBytes = stats.downloadsSizeBytes,
                memoryPageCacheSizeBytes = stats.memoryPageCacheSizeBytes,
                memoryPageCacheEntryCount = stats.memoryPageCacheEntryCount,
            )
        }

    @RequireAuth
    fun nonLibraryMangaData(
        @GraphQLIgnore
        userId: Int,
        filter: NonLibraryDataFilter = NonLibraryDataFilter.HAS_DATA_NEVER_IN_LIBRARY,
        search: String? = null,
        offset: Int = 0,
        limit: Int = 80,
    ): CompletableFuture<NonLibraryMangaDataPayload> =
        future {
            val summary =
                StorageManager.getNonLibraryMangaData(
                    userId = userId,
                    filter = filter,
                    search = search,
                    offset = offset,
                    limit = limit,
                )
            NonLibraryMangaDataPayload(
                items =
                    summary.items.map { item ->
                        ResidualMangaDataPayloadItem(
                            mangaId = item.mangaId,
                            title = item.title,
                            sourceId = item.sourceId.toString(),
                            sourceName = item.sourceName,
                            thumbnailUrl = item.thumbnailUrl,
                            status = item.status,
                            neverInLibrary = item.neverInLibrary,
                            hasData = item.hasData,
                            chapterCount = item.chapterCount,
                            readChapterCount = item.readChapterCount,
                            lastReadAt = item.lastReadAt,
                            cacheSizeBytes = item.cacheSizeBytes,
                            downloadsSizeBytes = item.downloadsSizeBytes,
                            totalSizeBytes = item.totalSizeBytes,
                        )
                    },
                totalCount = summary.totalCount,
                filteredCount = summary.filteredCount,
                hasMore = summary.hasMore,
                hasDataNeverInLibraryCount = summary.hasDataNeverInLibraryCount,
                hasDataNeverInLibrarySizeBytes = summary.hasDataNeverInLibrarySizeBytes,
                hiddenFromHistoryCount = summary.hiddenFromHistoryCount,
                inHistoryCount = summary.inHistoryCount,
                removedFromLibraryCount = summary.removedFromLibraryCount,
                visitedOnlyCount = summary.visitedOnlyCount,
                totalSizeBytes = summary.totalSizeBytes,
                filteredSizeBytes = summary.filteredSizeBytes,
                logsSizeBytes = summary.logsSizeBytes,
                logsFileCount = summary.logsFileCount,
                backupsSizeBytes = summary.backupsSizeBytes,
                backupsFileCount = summary.backupsFileCount,
                databaseType = summary.databaseType,
                databaseSizeBytes = summary.databaseSizeBytes,
            )
        }
}
