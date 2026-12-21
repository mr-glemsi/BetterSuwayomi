@file:Suppress("RedundantNullableReturnType", "unused")

package suwayomi.tachidesk.graphql.mutations

/*
 * Copyright (C) Contributors to the Suwayomi project
 *
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/. */

import suwayomi.tachidesk.graphql.directives.RequireAuth
import suwayomi.tachidesk.graphql.queries.AiUpscaleQuery
import suwayomi.tachidesk.graphql.queries.AiUpscaleQuery.Companion.toPayload
import suwayomi.tachidesk.manga.impl.util.storage.AiUpscaleService
import suwayomi.tachidesk.server.JavalinSetup.future
import java.util.concurrent.CompletableFuture

class AiUpscaleMutation {
    data class AiUpscaleActionInput(
        val clientMutationId: String? = null,
    )

    data class AiModelActionInput(
        val clientMutationId: String? = null,
        val modelId: String,
    )

    data class AiUpscaleStatusMutationPayload(
        val clientMutationId: String?,
        val status: AiUpscaleQuery.AiUpscaleStatusPayload,
    )

    data class AiCatalogMutationPayload(
        val clientMutationId: String?,
        val catalog: AiUpscaleQuery.AiCatalogPayload,
    )

    data class ClearAiUpscaleCachePayload(
        val clientMutationId: String?,
        val freedBytes: Long,
        val deletedFiles: Int,
    )

    @RequireAuth
    fun installAiUpscaleEngine(
        input: AiUpscaleActionInput? = null,
    ): CompletableFuture<AiUpscaleStatusMutationPayload> =
        future {
            val status = AiUpscaleService.installEngine()
            AiUpscaleStatusMutationPayload(
                clientMutationId = input?.clientMutationId,
                status = status.toPayload(),
            )
        }

    @RequireAuth
    fun benchmarkAiUpscale(
        input: AiUpscaleActionInput? = null,
    ): CompletableFuture<AiUpscaleStatusMutationPayload> =
        future {
            val status = AiUpscaleService.runBenchmark()
            AiUpscaleStatusMutationPayload(
                clientMutationId = input?.clientMutationId,
                status = status.toPayload(),
            )
        }

    @RequireAuth
    fun clearAiUpscaleCache(
        input: AiUpscaleActionInput? = null,
    ): CompletableFuture<ClearAiUpscaleCachePayload> =
        future {
            val result = AiUpscaleService.clearCache()
            ClearAiUpscaleCachePayload(
                clientMutationId = input?.clientMutationId,
                freedBytes = result.freedBytes,
                deletedFiles = result.deletedFiles,
            )
        }

    @RequireAuth
    fun installAiModel(
        input: AiModelActionInput,
    ): CompletableFuture<AiCatalogMutationPayload> =
        future {
            val catalog = AiUpscaleService.installModel(input.modelId)
            AiCatalogMutationPayload(
                clientMutationId = input.clientMutationId,
                catalog = catalog.toPayload(),
            )
        }

    @RequireAuth
    fun uninstallAiModel(
        input: AiModelActionInput,
    ): CompletableFuture<AiCatalogMutationPayload> =
        future {
            val catalog = AiUpscaleService.uninstallModel(input.modelId)
            AiCatalogMutationPayload(
                clientMutationId = input.clientMutationId,
                catalog = catalog.toPayload(),
            )
        }

    @RequireAuth
    fun benchmarkAiModel(
        input: AiModelActionInput,
    ): CompletableFuture<AiCatalogMutationPayload> =
        future {
            val catalog = AiUpscaleService.benchmarkModel(input.modelId)
            AiCatalogMutationPayload(
                clientMutationId = input.clientMutationId,
                catalog = catalog.toPayload(),
            )
        }

    @RequireAuth
    fun setActiveAiModel(
        input: AiModelActionInput,
    ): CompletableFuture<AiCatalogMutationPayload> =
        future {
            val catalog = AiUpscaleService.setActiveModel(input.modelId)
            AiCatalogMutationPayload(
                clientMutationId = input.clientMutationId,
                catalog = catalog.toPayload(),
            )
        }
}
