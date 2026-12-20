package suwayomi.tachidesk.graphql.queries

/*
 * Copyright (C) Contributors to the Suwayomi project
 *
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/. */

import suwayomi.tachidesk.graphql.directives.RequireAuth
import suwayomi.tachidesk.graphql.types.DatabaseType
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
}
