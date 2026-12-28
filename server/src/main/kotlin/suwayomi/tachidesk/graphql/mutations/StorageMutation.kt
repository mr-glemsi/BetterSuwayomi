@file:Suppress("RedundantNullableReturnType", "unused")

package suwayomi.tachidesk.graphql.mutations

/*
 * Copyright (C) Contributors to the Suwayomi project
 *
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/. */

import com.expediagroup.graphql.generator.annotations.GraphQLIgnore
import suwayomi.tachidesk.graphql.directives.RequireAuth
import suwayomi.tachidesk.graphql.directives.RequirePermissions
import suwayomi.tachidesk.manga.impl.util.storage.NonLibraryDataFilter
import suwayomi.tachidesk.manga.impl.util.storage.StorageManager
import suwayomi.tachidesk.server.JavalinSetup.future
import suwayomi.tachidesk.server.user.UserPermission
import java.util.concurrent.CompletableFuture

class StorageMutation {
    data class ClearStorageCacheInput(
        val clientMutationId: String? = null,
    )

    data class ClearStorageCachePayload(
        val clientMutationId: String?,
        val freedBytes: Long,
        val deletedFiles: Int,
        val deletedDirectories: Int,
    )

    data class CompactDatabaseInput(
        val clientMutationId: String? = null,
    )

    data class CompactDatabasePayload(
        val clientMutationId: String?,
        val compacted: Boolean,
        val sizeBeforeBytes: Long,
        val sizeAfterBytes: Long,
        val message: String,
    )

    data class PurgeMangaDataInput(
        val clientMutationId: String? = null,
        val mangaIds: List<Int>? = null,
        val purgeAllNonLibrary: Boolean = false,
        val filter: NonLibraryDataFilter? = null,
        val search: String? = null,
    )

    data class PurgeMangaDataPayload(
        val clientMutationId: String?,
        val deletedMangaCount: Int,
        val resetLibraryMangaCount: Int,
        val freedBytes: Long,
        val deletedFiles: Int,
        val purgedMangaIds: List<Int>,
    )

    @RequireAuth
    @RequirePermissions(UserPermission.MANAGE_CACHE)
    fun clearPageCache(input: ClearStorageCacheInput? = null): CompletableFuture<ClearStorageCachePayload> =
        future {
            val result = StorageManager.clearPageCache()
            ClearStorageCachePayload(
                clientMutationId = input?.clientMutationId,
                freedBytes = result.freedBytes,
                deletedFiles = result.deletedFiles,
                deletedDirectories = result.deletedDirectories,
            )
        }

    @RequireAuth
    @RequirePermissions(UserPermission.MANAGE_CACHE)
    fun clearThumbnailCache(input: ClearStorageCacheInput? = null): CompletableFuture<ClearStorageCachePayload> =
        future {
            val result = StorageManager.clearThumbnailCache()
            ClearStorageCachePayload(
                clientMutationId = input?.clientMutationId,
                freedBytes = result.freedBytes,
                deletedFiles = result.deletedFiles,
                deletedDirectories = result.deletedDirectories,
            )
        }

    @RequireAuth
    @RequirePermissions(UserPermission.MANAGE_CACHE)
    fun compactDatabase(input: CompactDatabaseInput? = null): CompletableFuture<CompactDatabasePayload> =
        future {
            val result = StorageManager.compactDatabase()
            CompactDatabasePayload(
                clientMutationId = input?.clientMutationId,
                compacted = result.compacted,
                sizeBeforeBytes = result.sizeBeforeBytes,
                sizeAfterBytes = result.sizeAfterBytes,
                message = result.message,
            )
        }

    @RequireAuth
    fun purgeMangaData(
        @GraphQLIgnore
        userId: Int,
        input: PurgeMangaDataInput,
    ): CompletableFuture<PurgeMangaDataPayload> =
        future {
            val result =
                StorageManager.purgeMangaData(
                    userId = userId,
                    mangaIds = input.mangaIds,
                    purgeAllNonLibrary = input.purgeAllNonLibrary,
                    filter = input.filter,
                    search = input.search,
                )
            PurgeMangaDataPayload(
                clientMutationId = input.clientMutationId,
                deletedMangaCount = result.deletedMangaCount,
                resetLibraryMangaCount = result.resetLibraryMangaCount,
                freedBytes = result.freedBytes,
                deletedFiles = result.deletedFiles,
                purgedMangaIds = result.purgedMangaIds,
            )
        }

    @RequireAuth
    @RequirePermissions(UserPermission.MANAGE_CACHE)
    fun clearServerLogs(input: ClearStorageCacheInput? = null): CompletableFuture<ClearStorageCachePayload> =
        future {
            val result = StorageManager.clearServerLogs()
            ClearStorageCachePayload(
                clientMutationId = input?.clientMutationId,
                freedBytes = result.freedBytes,
                deletedFiles = result.deletedFiles,
                deletedDirectories = result.deletedDirectories,
            )
        }
}
