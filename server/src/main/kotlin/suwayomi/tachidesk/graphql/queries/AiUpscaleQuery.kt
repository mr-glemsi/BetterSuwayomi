package suwayomi.tachidesk.graphql.queries

/*
 * Copyright (C) Contributors to the Suwayomi project
 *
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/. */

import suwayomi.tachidesk.graphql.directives.RequireAuth
import suwayomi.tachidesk.manga.impl.util.storage.AiCatalogSnapshot
import suwayomi.tachidesk.manga.impl.util.storage.AiHardwareProfile
import suwayomi.tachidesk.manga.impl.util.storage.AiModelCatalogEntry
import suwayomi.tachidesk.manga.impl.util.storage.AiModelKind
import suwayomi.tachidesk.manga.impl.util.storage.AiModelRuntime
import suwayomi.tachidesk.manga.impl.util.storage.AiModelSpeedTier
import suwayomi.tachidesk.manga.impl.util.storage.AiUpscaleService
import suwayomi.tachidesk.manga.impl.util.storage.AiUpscaleTier
import suwayomi.tachidesk.server.JavalinSetup.future
import java.util.concurrent.CompletableFuture

class AiUpscaleQuery {
    data class AiUpscaleStatusPayload(
        val installed: Boolean,
        val installing: Boolean,
        val installProgress: Int,
        val installStage: String,
        val installError: String?,
        val platformSupported: Boolean,
        val gpuName: String?,
        val benchmarkMs: Int?,
        val tier: AiUpscaleTier,
        val recommended: Boolean,
        val testedAt: Long,
        val cacheSizeBytes: Long,
        val cacheFileCount: Int,
    )

    data class AiHardwareProfilePayload(
        val gpuName: String?,
        val vramMb: Int?,
        val isDiscreteGpu: Boolean,
        val isSoftwareRenderer: Boolean,
        val cpuCores: Int,
        val totalRamMb: Int,
        val platformSupported: Boolean,
        val detectedAt: Long,
    )

    data class AiModelEntryPayload(
        val id: String,
        val name: String,
        val kind: AiModelKind,
        val runtime: AiModelRuntime,
        val speedTier: AiModelSpeedTier,
        val scaleFactor: Int,
        val supportsModes: Boolean,
        val usesCoverReference: Boolean,
        val downloadSizeMb: Int,
        val minVramMb: Int,
        val recommendedVramMb: Int,
        val license: String,
        val description: String,
        val installed: Boolean,
        val installing: Boolean,
        val installProgress: Int,
        val installStage: String,
        val installError: String?,
        val active: Boolean,
        val compatibilityTier: AiUpscaleTier,
        val compatibilityRecommended: Boolean,
        val benchmarkMs: Int?,
        val testedAt: Long,
        val files: List<String>,
    )

    data class AiCatalogPayload(
        val hardware: AiHardwareProfilePayload,
        val activeUpscaleModelId: String,
        val activeColorizeModelId: String,
        val cacheSizeBytes: Long,
        val cacheFileCount: Int,
        val models: List<AiModelEntryPayload>,
    )

    @RequireAuth
    fun aiUpscaleStatus(): CompletableFuture<AiUpscaleStatusPayload> =
        future {
            AiUpscaleService.getStatus().toPayload()
        }

    @RequireAuth
    fun aiCatalog(refreshHardware: Boolean? = null): CompletableFuture<AiCatalogPayload> =
        future {
            AiUpscaleService.getCatalogSnapshot(refreshHardware = refreshHardware == true).toPayload()
        }

    companion object {
        internal fun AiUpscaleService.AiUpscaleStatus.toPayload() =
            AiUpscaleStatusPayload(
                installed = installed,
                installing = installing,
                installProgress = installProgress,
                installStage = installStage,
                installError = installError,
                platformSupported = platformSupported,
                gpuName = gpuName,
                benchmarkMs = benchmarkMs,
                tier = tier,
                recommended = recommended,
                testedAt = testedAt,
                cacheSizeBytes = cacheSizeBytes,
                cacheFileCount = cacheFileCount,
            )

        internal fun AiHardwareProfile.toPayload() =
            AiHardwareProfilePayload(
                gpuName = gpuName,
                vramMb = vramMb,
                isDiscreteGpu = isDiscreteGpu,
                isSoftwareRenderer = isSoftwareRenderer,
                cpuCores = cpuCores,
                totalRamMb = totalRamMb,
                platformSupported = platformSupported,
                detectedAt = detectedAt,
            )

        internal fun AiModelCatalogEntry.toPayload() =
            AiModelEntryPayload(
                id = id,
                name = name,
                kind = kind,
                runtime = runtime,
                speedTier = speedTier,
                scaleFactor = scaleFactor,
                supportsModes = supportsModes,
                usesCoverReference = usesCoverReference,
                downloadSizeMb = downloadSizeMb,
                minVramMb = minVramMb,
                recommendedVramMb = recommendedVramMb,
                license = license,
                description = description,
                installed = installed,
                installing = installing,
                installProgress = installProgress,
                installStage = installStage,
                installError = installError,
                active = active,
                compatibilityTier = compatibilityTier,
                compatibilityRecommended = compatibilityRecommended,
                benchmarkMs = benchmarkMs,
                testedAt = testedAt,
                files = files,
            )

        internal fun AiCatalogSnapshot.toPayload() =
            AiCatalogPayload(
                hardware = hardware.toPayload(),
                activeUpscaleModelId = activeUpscaleModelId,
                activeColorizeModelId = activeColorizeModelId,
                cacheSizeBytes = cacheSizeBytes,
                cacheFileCount = cacheFileCount,
                models = models.map { it.toPayload() },
            )
    }
}
