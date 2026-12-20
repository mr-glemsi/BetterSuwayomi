@file:Suppress("RedundantNullableReturnType", "unused")

package suwayomi.tachidesk.graphql.mutations

/*
 * Copyright (C) Contributors to the Suwayomi project
 *
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/. */

import suwayomi.tachidesk.graphql.directives.RequireAuth
import suwayomi.tachidesk.graphql.directives.RequirePermissions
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
}
