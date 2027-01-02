package suwayomi.tachidesk.manga.impl.util.storage

/*
 * Copyright (C) Contributors to the Suwayomi project
 *
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/. */

import android.app.Application
import android.content.Context
import eu.kanade.tachiyomi.network.NetworkHelper
import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import okhttp3.Request
import suwayomi.tachidesk.server.ApplicationDirs
import suwayomi.tachidesk.server.util.OS
import suwayomi.tachidesk.server.util.Platform
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get
import java.awt.Color
import java.awt.GradientPaint
import java.awt.RenderingHints
import java.awt.image.BufferedImage
import java.io.File
import java.io.FileInputStream
import java.io.InputStream
import java.lang.management.ManagementFactory
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.zip.ZipInputStream
import javax.imageio.ImageIO

class AiOverloadException(
    val modelId: String,
    val modelName: String,
    val elapsedMs: Long,
    message: String = "GPU overload detected for $modelName (${elapsedMs}ms)",
) : RuntimeException(message)

enum class AiUpscaleMode(
    val apiValue: String,
    val modelDirName: String,
    val noiseLevel: Int,
    val waifu2xNoiseLevel: Int,
) {
    CONSERVATIVE("conservative", "models-pro", -1, 0),
    BALANCED("balanced", "models-se", 1, 1),
    AGGRESSIVE("aggressive", "models-pro", 3, 2),
    ;

    companion object {
        fun fromApiValue(raw: String?): AiUpscaleMode? =
            when (raw?.trim()?.lowercase()) {
                "conservative" -> CONSERVATIVE
                "balanced" -> BALANCED
                "aggressive" -> AGGRESSIVE
                else -> null
            }
    }
}

enum class AiUpscaleTier {
    UNTESTED,
    EXCELLENT,
    GOOD,
    SLOW,
    UNSUPPORTED,
}

enum class AiModelKind {
    UPSCALE,
    COLORIZE,
}

enum class AiModelRuntime {
    VULKAN_NATIVE,
    ONNX_WEBGPU,
}

enum class AiModelSpeedTier {
    MINI,
    BALANCED,
    QUALITY,
    ULTRA,
}

data class AiOnnxAsset(
    val fileName: String,
    val downloadUrl: String,
    val expectedSizeBytes: Long,
)

data class AiModelSpec(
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
    val engineDirName: String,
    val executableBaseName: String? = null,
    val realEsrganModelName: String? = null,
    val onnxAssets: List<AiOnnxAsset> = emptyList(),
    val license: String,
    val description: String,
)

data class AiHardwareProfile(
    val gpuName: String?,
    val vramMb: Int?,
    val isDiscreteGpu: Boolean,
    val isSoftwareRenderer: Boolean,
    val cpuCores: Int,
    val totalRamMb: Int,
    val platformSupported: Boolean,
    val detectedAt: Long,
)

data class AiModelCatalogEntry(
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

data class AiCatalogSnapshot(
    val hardware: AiHardwareProfile,
    val activeUpscaleModelId: String,
    val activeColorizeModelId: String,
    val cacheSizeBytes: Long,
    val cacheFileCount: Int,
    val models: List<AiModelCatalogEntry>,
)

object AiUpscaleService {
    private val logger = KotlinLogging.logger {}
    private val applicationDirs: ApplicationDirs by lazy { Injekt.get() }
    private val networkHelper: NetworkHelper by lazy { Injekt.get() }
    private val prefs by lazy {
        Injekt.get<Application>().getSharedPreferences("ai_upscale_prefs", Context.MODE_PRIVATE)
    }

    const val MODEL_JANAI_V3_SPAN_2X = "janai-v3-span-2x"
    const val MODEL_WAIFU2X_CUNET_2X = "waifu2x-cunet-2x"
    const val MODEL_JANAI_V3_FDAT_DENOISE_2X = "janai-v3-fdat-denoise-2x"
    const val MODEL_JANAI_V3_FDAT_DETAIL_2X = "janai-v3-fdat-detail-2x"
    const val MODEL_ANIMESHARP_V3_2X = "animesharp-v3-2x"
    const val MODEL_REALCUGAN_2X = "realcugan-2x"

    const val MODEL_MANGA_COLOR_V2_INT8 = "manga-color-v2-int8"
    const val MODEL_MANGA_COLOR_V2_FP16 = "manga-color-v2-fp16"
    const val MODEL_DDCOLOR_TINY = "ddcolor-tiny"
    const val MODEL_COLORUNET_MANGA_61M = "colorunet-manga-61m"
    const val MODEL_MANGA_LIGHT_V6 = "manga-light-v6"

    private const val MANGAJANAI_CLI_TAG = "v0.11.0"
    private const val MANGAJANAI_MODELS_TAG = "3.0.0"
    private const val JANAI_SPAN_ONNX = "2x_IllustrationJaNai_V3denoise_SPAN_S_30k_fp16_1x3xHxW_dyn-HW_strong_fp16_op23.onnx"
    private const val JANAI_FDAT_DENOISE_ONNX = "2x_IllustrationJaNai_V3denoise_FDAT_M_unshuffle_30k_fp16_1x3xHxW_dyn-HW_strong_bf16_op22.onnx"
    private const val JANAI_FDAT_DETAIL_ONNX = "2x_IllustrationJaNai_V3detail_FDAT_M_unshuffle_40k_fp16_1x3xHxW_dyn-HW_strong_bf16_op20.onnx"
    private const val ANIMESHARP_V3_ONNX = "2x-AnimeSharpV3-fp16.onnx"
    private const val ANIMESHARP_V3_URL = "https://huggingface.co/Kim2091/AnimeSharpV3/resolve/main/2x-AnimeSharpV3-fp16.onnx"

    private const val REALCUGAN_TAG = "20220728"
    private const val WAIFU2X_TAG = "20250915"
    private const val ORT_WEB_VERSION = "1.31.1"
    private const val ORT_CDN_BASE = "https://cdn.jsdelivr.net/npm/onnxruntime-web@$ORT_WEB_VERSION/dist"

    private val ONNX_RUNTIME_ASSETS: List<AiOnnxAsset> =
        listOf(
            AiOnnxAsset(
                fileName = "ort-wasm-simd-threaded.asyncify.mjs",
                downloadUrl = "$ORT_CDN_BASE/ort-wasm-simd-threaded.asyncify.mjs",
                expectedSizeBytes = 53_457L,
            ),
            AiOnnxAsset(
                fileName = "ort-wasm-simd-threaded.asyncify.wasm",
                downloadUrl = "$ORT_CDN_BASE/ort-wasm-simd-threaded.asyncify.wasm",
                expectedSizeBytes = 28_747_738L,
            ),
        )

    private const val MAX_CONCURRENT_GPU_JOBS = 1
    private const val PROCESS_TIMEOUT_2X_MS = 22_000L
    private const val PROCESS_TIMEOUT_4X_MS = 16_000L
    private const val BATCH_TIMEOUT_MS = 45_000L
    private const val SINGLE_PAGE_OVERLOAD_MS = 14_000L
    private const val SLOW_PAGE_WARN_MS = 11_000L
    private const val MAX_WEBP_OUTPUT_DIM = 16_000
    private const val SKIP_WIDTH_THRESHOLD = 3000
    private const val SKIP_4X_WIDTH_THRESHOLD = 1600
    private const val SKIP_4X_HEIGHT_THRESHOLD = 3500
    private const val TALL_STRIP_HEIGHT_THRESHOLD = 3200
    private const val MAX_BATCH_STRIP_HEIGHT = 6000
    private const val MAX_BATCH_MEGAPIXELS = 6_000_000L
    private const val MAX_BATCH_TOTAL_MEGAPIXELS = 24_000_000L
    private const val MAX_UPSCALE_CACHE_BYTES = 256L * 1024L * 1024L
    private const val MAX_UPSCALE_RAM_CACHE_BYTES = 128L * 1024L * 1024L
    private const val MAX_BATCH_SIZE = 10

    val CATALOG: List<AiModelSpec> =
        listOf(
            AiModelSpec(
                id = MODEL_JANAI_V3_SPAN_2X,
                name = "IllustrationJaNai V3 SPAN 2x (Fastest)",
                kind = AiModelKind.UPSCALE,
                runtime = AiModelRuntime.VULKAN_NATIVE,
                speedTier = AiModelSpeedTier.MINI,
                scaleFactor = 2,
                supportsModes = false,
                usesCoverReference = false,
                downloadSizeMb = 85,
                minVramMb = 2048,
                recommendedVramMb = 4096,
                engineDirName = "mangajanai",
                executableBaseName = "mangajanai",
                realEsrganModelName = JANAI_SPAN_ONNX,
                license = "GPL-3.0",
                description = "Ultra-fast 2025 SPAN-S upscaler (~45 ms/page on RTX) for rapid webtoon scrolling and lightweight GPUs.",
            ),
            AiModelSpec(
                id = MODEL_WAIFU2X_CUNET_2X,
                name = "Waifu2x CUnet 2x (Fast / B&W)",
                kind = AiModelKind.UPSCALE,
                runtime = AiModelRuntime.VULKAN_NATIVE,
                speedTier = AiModelSpeedTier.MINI,
                scaleFactor = 2,
                supportsModes = false,
                usesCoverReference = false,
                downloadSizeMb = 35,
                minVramMb = 2048,
                recommendedVramMb = 4096,
                engineDirName = "waifu2x",
                executableBaseName = "waifu2x-ncnn-vulkan",
                license = "MIT",
                description = "Classic B&W & manhwa Vulkan specialist — tuned with fast JPEG & 10-page batching (~240 ms/page) with razor-sharp ink lines.",
            ),
            AiModelSpec(
                id = MODEL_JANAI_V3_FDAT_DENOISE_2X,
                name = "IllustrationJaNai V3 Denoise 2x (Balanced)",
                kind = AiModelKind.UPSCALE,
                runtime = AiModelRuntime.VULKAN_NATIVE,
                speedTier = AiModelSpeedTier.BALANCED,
                scaleFactor = 2,
                supportsModes = false,
                usesCoverReference = false,
                downloadSizeMb = 72,
                minVramMb = 4096,
                recommendedVramMb = 6144,
                engineDirName = "mangajanai",
                executableBaseName = "mangajanai",
                realEsrganModelName = JANAI_FDAT_DENOISE_ONNX,
                license = "GPL-3.0",
                description = "Best all-round 2025 FDAT-M Transformer — removes webtoon JPEG artifacts & halftones with razor-sharp text (~330 ms/page).",
            ),
            AiModelSpec(
                id = MODEL_JANAI_V3_FDAT_DETAIL_2X,
                name = "IllustrationJaNai V3 Detail 2x (High)",
                kind = AiModelKind.UPSCALE,
                runtime = AiModelRuntime.VULKAN_NATIVE,
                speedTier = AiModelSpeedTier.QUALITY,
                scaleFactor = 2,
                supportsModes = false,
                usesCoverReference = false,
                downloadSizeMb = 139,
                minVramMb = 4096,
                recommendedVramMb = 6144,
                engineDirName = "mangajanai",
                executableBaseName = "mangajanai",
                realEsrganModelName = JANAI_FDAT_DETAIL_ONNX,
                license = "GPL-3.0",
                description = "High-detail 2025 FDAT-M Transformer — preserves maximum hair, fabric, and artwork texture on clean manhwa & covers.",
            ),
            AiModelSpec(
                id = MODEL_ANIMESHARP_V3_2X,
                name = "AnimeSharp V3 2x (Ultra Crisp)",
                kind = AiModelKind.UPSCALE,
                runtime = AiModelRuntime.VULKAN_NATIVE,
                speedTier = AiModelSpeedTier.QUALITY,
                scaleFactor = 2,
                supportsModes = false,
                usesCoverReference = false,
                downloadSizeMb = 32,
                minVramMb = 3072,
                recommendedVramMb = 4096,
                engineDirName = "mangajanai",
                executableBaseName = "mangajanai",
                realEsrganModelName = ANIMESHARP_V3_ONNX,
                license = "CC-BY-4.0",
                description = "Aggressive 2x ESRGAN sharpener (Kim2091) — bold 4K-style crisp line art and strong deblur even on soft webtoon scans.",
            ),
            AiModelSpec(
                id = MODEL_MANGA_COLOR_V2_INT8,
                name = "Colorizer v2 INT8 (Fastest)",
                kind = AiModelKind.COLORIZE,
                runtime = AiModelRuntime.ONNX_WEBGPU,
                speedTier = AiModelSpeedTier.MINI,
                scaleFactor = 1,
                supportsModes = false,
                usesCoverReference = false,
                downloadSizeMb = 32,
                minVramMb = 1024,
                recommendedVramMb = 2048,
                engineDirName = "ai-models/$MODEL_MANGA_COLOR_V2_INT8",
                onnxAssets =
                    listOf(
                        AiOnnxAsset(
                            fileName = "manga-colorizer-int8.onnx",
                            downloadUrl = "https://huggingface.co/lookx2/manga-colorization/resolve/main/manga-colorizer-int8.onnx",
                            expectedSizeBytes = 32_536_990L,
                        ),
                    ),
                license = "MIT",
                description = "Ultra-light quantized B&W manga colorizer that runs smoothly even on low-VRAM GPUs or CPU.",
            ),
            AiModelSpec(
                id = MODEL_MANGA_COLOR_V2_FP16,
                name = "Colorizer v2 FP16 (Vivid / Fast)",
                kind = AiModelKind.COLORIZE,
                runtime = AiModelRuntime.ONNX_WEBGPU,
                speedTier = AiModelSpeedTier.BALANCED,
                scaleFactor = 1,
                supportsModes = false,
                usesCoverReference = false,
                downloadSizeMb = 62,
                minVramMb = 3072,
                recommendedVramMb = 4096,
                engineDirName = "ai-models/$MODEL_MANGA_COLOR_V2_FP16",
                onnxAssets =
                    listOf(
                        AiOnnxAsset(
                            fileName = "manga-colorize-fp16.onnx",
                            downloadUrl = "https://huggingface.co/Faridzar/manga-colorization-v2-onnx/resolve/main/manga-colorize-fp16.onnx",
                            expectedSizeBytes = 61_650_260L,
                        ),
                    ),
                license = "MIT",
                description = "Full-RGB FP16 manga colorization with bold vivid shading and crisp ink preservation.",
            ),
            AiModelSpec(
                id = MODEL_DDCOLOR_TINY,
                name = "DDColor Tiny Lab (Balanced)",
                kind = AiModelKind.COLORIZE,
                runtime = AiModelRuntime.ONNX_WEBGPU,
                speedTier = AiModelSpeedTier.BALANCED,
                scaleFactor = 1,
                supportsModes = false,
                usesCoverReference = false,
                downloadSizeMb = 123,
                minVramMb = 2048,
                recommendedVramMb = 4096,
                engineDirName = "ai-models/$MODEL_DDCOLOR_TINY",
                onnxAssets =
                    listOf(
                        AiOnnxAsset(
                            fileName = "ddcolor-tiny-512-mixed.onnx",
                            downloadUrl = "https://huggingface.co/irhamtri/ddcolor-onnx/resolve/main/ddcolor-tiny-512-mixed.onnx",
                            expectedSizeBytes = 122_952_682L,
                        ),
                    ),
                license = "Apache-2.0",
                description = "ConvNeXt dual-decoder Lab colorizer — rich natural backgrounds & clothing while keeping original ink pixel-exact.",
            ),
            AiModelSpec(
                id = MODEL_COLORUNET_MANGA_61M,
                name = "ColorUNet-Manga 61M (Pastel / Cover)",
                kind = AiModelKind.COLORIZE,
                runtime = AiModelRuntime.ONNX_WEBGPU,
                speedTier = AiModelSpeedTier.BALANCED,
                scaleFactor = 1,
                supportsModes = false,
                usesCoverReference = true,
                downloadSizeMb = 122,
                minVramMb = 4096,
                recommendedVramMb = 6144,
                engineDirName = "ai-models/$MODEL_COLORUNET_MANGA_61M",
                onnxAssets =
                    listOf(
                        AiOnnxAsset(
                            fileName = "colorizer-ref-fp16.onnx",
                            downloadUrl = "https://huggingface.co/PianoNic/ColorUNet-Manga-61M/resolve/main/onnx/colorizer-ref-fp16.onnx",
                            expectedSizeBytes = 66_122_218L,
                        ),
                        AiOnnxAsset(
                            fileName = "ref-encoder-fp16.onnx",
                            downloadUrl = "https://huggingface.co/PianoNic/ColorUNet-Manga-61M/resolve/main/onnx/ref-encoder-fp16.onnx",
                            expectedSizeBytes = 56_158_765L,
                        ),
                        AiOnnxAsset(
                            fileName = "null-tokens.bin",
                            downloadUrl = "https://huggingface.co/PianoNic/ColorUNet-Manga-61M/resolve/main/onnx/null-tokens.bin",
                            expectedSizeBytes = 65_536L,
                        ),
                    ),
                license = "MIT",
                description = "Subtle pastel Lab tinting guided by the manga cover; keeps white paper and screentones largely untouched (best for light modern manga).",
            ),
            AiModelSpec(
                id = MODEL_MANGA_LIGHT_V6,
                name = "Manga Light V6 (High / Recommended)",
                kind = AiModelKind.COLORIZE,
                runtime = AiModelRuntime.ONNX_WEBGPU,
                speedTier = AiModelSpeedTier.QUALITY,
                scaleFactor = 1,
                supportsModes = false,
                usesCoverReference = false,
                downloadSizeMb = 182,
                minVramMb = 2048,
                recommendedVramMb = 4096,
                engineDirName = "ai-models/$MODEL_MANGA_LIGHT_V6",
                onnxAssets =
                    listOf(
                        AiOnnxAsset(
                            fileName = "v6_generator.onnx",
                            downloadUrl = "https://huggingface.co/sharky172/manga-light-colorizer/resolve/main/models/v6_generator.onnx",
                            expectedSizeBytes = 191_335_312L,
                        ),
                    ),
                license = "CC-BY-NC-SA-4.0",
                description = "FastViT + UNet V6 full-RGB manga colorizer — natural skin tones, painterly lighting, crisp white speech bubbles, and realistic backgrounds at blazing GPU speed.",
            ),
        )

    private val catalogById: Map<String, AiModelSpec> = CATALOG.associateBy { it.id }

    private val installMutex = Mutex()
    private val runtimeFetchMutex = Mutex()
    private val benchmarkMutex = Mutex()
    private val hardwareMutex = Mutex()
    private val gpuSemaphore = Semaphore(MAX_CONCURRENT_GPU_JOBS)
    private val inFlightJobs = ConcurrentHashMap<String, CompletableDeferred<Pair<ByteArray, String>?>>()
    private val activeProcesses = ConcurrentHashMap<String, Process>()
    private val cancelGeneration = AtomicLong(0L)
    private val consecutiveSlowPages = AtomicInteger(0)

    // Bounded in-memory LRU cache (128 MB) for active-chapter upscaled pages — <1ms serve & zero SSD churn.
    private val ramCacheLock = Any()
    private val ramCache = LinkedHashMap<String, Pair<ByteArray, String>>(64, 0.75f, true)
    private var ramCacheBytes = 0L

    private fun getRamCached(key: String): Pair<ByteArray, String>? =
        synchronized(ramCacheLock) {
            ramCache[key]
        }

    private fun putRamCached(
        key: String,
        bytes: ByteArray,
        mime: String = "image/webp",
    ) {
        if (bytes.isEmpty() || bytes.size > 16 * 1024 * 1024) return
        synchronized(ramCacheLock) {
            ramCache.remove(key)?.let { old -> ramCacheBytes -= old.first.size }
            while (ramCacheBytes + bytes.size > MAX_UPSCALE_RAM_CACHE_BYTES && ramCache.isNotEmpty()) {
                val it = ramCache.entries.iterator()
                if (!it.hasNext()) break
                val evicted = it.next()
                ramCacheBytes -= evicted.value.first.size
                it.remove()
            }
            ramCache[key] = bytes to mime
            ramCacheBytes += bytes.size
        }
    }

    fun clearRamCache() {
        synchronized(ramCacheLock) {
            ramCache.clear()
            ramCacheBytes = 0L
        }
    }

    fun evictChapterCache(chapterId: Int): Int {
        var removed = 0
        val marker = ":$chapterId:"
        synchronized(ramCacheLock) {
            val it = ramCache.entries.iterator()
            while (it.hasNext()) {
                val entry = it.next()
                if (entry.key.contains(marker)) {
                    ramCacheBytes -= entry.value.first.size
                    it.remove()
                    removed += 1
                }
            }
        }
        runCatching {
            val root = upscaleCacheRootDir()
            if (root.isDirectory) {
                root.walkTopDown().maxDepth(4).forEach { dir ->
                    if (dir.isDirectory && dir.name == chapterId.toString()) {
                        dir.deleteRecursively()
                    }
                }
            }
        }
        removed += AiColorizeService.evictChapterCache(chapterId)
        return removed
    }

    private data class InstallState(
        val installing: Boolean = false,
        val progress: Int = 0,
        val stage: String = "IDLE",
        val error: String? = null,
    )

    private val installStates = ConcurrentHashMap<String, InstallState>()

    @Volatile
    private var cachedHardwareProfile: AiHardwareProfile? = null

    data class AiUpscaleStatus(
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

    private val gpuLineRegex = Regex("""^\[(\d+)\s+([^\]]+)\]""")

    fun findSpec(modelId: String?): AiModelSpec? = modelId?.let { catalogById[it] }

    private fun modelRootDir(spec: AiModelSpec): File = File(applicationDirs.dataRoot, "bin/${spec.engineDirName}")

    private fun onnxRuntimeRootDir(): File = File(applicationDirs.dataRoot, "bin/ai-runtime")

    fun resolveOnnxRuntimeFile(fileName: String): File? {
        val allowed = ONNX_RUNTIME_ASSETS.firstOrNull { it.fileName == fileName } ?: return null
        val file = File(onnxRuntimeRootDir(), allowed.fileName)
        return file.takeIf { it.isFile && it.length() > 1024L }
    }

    suspend fun resolveOrFetchOnnxRuntimeFile(fileName: String): File? {
        resolveOnnxRuntimeFile(fileName)?.let { return it }
        val allowed = ONNX_RUNTIME_ASSETS.firstOrNull { it.fileName == fileName } ?: return null
        return runtimeFetchMutex.withLock {
            resolveOnnxRuntimeFile(fileName)?.let { return@withLock it }
            withContext(Dispatchers.IO) {
                val dir = onnxRuntimeRootDir()
                dir.mkdirs()
                val tmp = File(dir, "${allowed.fileName}.tmp")
                val target = File(dir, allowed.fileName)
                try {
                    downloadFileWithProgress(allowed.downloadUrl, tmp) { _, _ -> }
                    Files.move(tmp.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING)
                    target.takeIf { it.isFile && it.length() > 1024L }
                } catch (e: Exception) {
                    tmp.delete()
                    logger.warn(e) { "Failed to auto-fetch ONNX runtime asset $fileName" }
                    null
                }
            }
        }
    }

    fun cancelActiveJobs(includeColorize: Boolean = true): Int {
        cancelGeneration.incrementAndGet()
        consecutiveSlowPages.set(0)
        var killed = 0
        val snapshot = activeProcesses.entries.toList()
        for ((key, proc) in snapshot) {
            if (activeProcesses.remove(key, proc)) {
                runCatching {
                    proc.descendants().forEach { child -> runCatching { child.destroyForcibly() } }
                    proc.destroyForcibly()
                    killed += 1
                }
            }
        }
        inFlightJobs.entries.toList().forEach { (key, deferred) ->
            if (!deferred.isCompleted) {
                deferred.complete(null)
            }
            inFlightJobs.remove(key, deferred)
        }
        if (includeColorize) {
            AiColorizeService.cancelActiveJobs()
        }
        if (killed > 0) {
            logger.info { "Cancelled $killed active Vulkan AI process(es)" }
        }
        return killed
    }

    private fun isOnnxRuntimeInstalled(): Boolean =
        ONNX_RUNTIME_ASSETS.all { asset ->
            val f = File(onnxRuntimeRootDir(), asset.fileName)
            f.isFile && f.length() > 1024L
        }

    fun upscaleCacheRootDir(): File = File(applicationDirs.tempRoot, "upscale-cache")

    private fun isPlatformSupported(): Boolean {
        val os = Platform.current.os
        return os.isWindows || os.isLinux || os is OS.MACOS
    }

    private fun vulkanDownloadUrl(spec: AiModelSpec): String? {
        val os = Platform.current.os
        return when (spec.engineDirName) {
            "mangajanai" -> {
                val base = "https://github.com/the-database/MangaJaNaiCLI/releases/download/$MANGAJANAI_CLI_TAG"
                when {
                    os.isWindows -> "$base/mangajanai-windows-x64.zip"
                    else -> null
                }
            }
            "waifu2x" -> {
                val base = "https://github.com/nihui/waifu2x-ncnn-vulkan/releases/download/$WAIFU2X_TAG"
                when {
                    os.isWindows -> "$base/waifu2x-ncnn-vulkan-$WAIFU2X_TAG-windows.zip"
                    os.isLinux -> "$base/waifu2x-ncnn-vulkan-$WAIFU2X_TAG-linux.zip"
                    os is OS.MACOS -> "$base/waifu2x-ncnn-vulkan-$WAIFU2X_TAG-macos.zip"
                    else -> null
                }
            }
            else -> null
        }
    }

    private fun jaNaiModelsZipUrl(spec: AiModelSpec): String? =
        when (spec.id) {
            MODEL_JANAI_V3_SPAN_2X, MODEL_JANAI_V3_FDAT_DENOISE_2X ->
                "https://github.com/the-database/MangaJaNai/releases/download/$MANGAJANAI_MODELS_TAG/IllustrationJaNai_V3denoise_onnx.zip"
            MODEL_JANAI_V3_FDAT_DETAIL_2X ->
                "https://github.com/the-database/MangaJaNai/releases/download/$MANGAJANAI_MODELS_TAG/IllustrationJaNai_V3detail_onnx.zip"
            MODEL_ANIMESHARP_V3_2X -> ANIMESHARP_V3_URL
            else -> null
        }

    internal fun findExecutable(
        rootDir: File,
        executableBaseName: String = "realcugan-ncnn-vulkan",
    ): File? {
        if (!rootDir.exists() || !rootDir.isDirectory) return null
        val targetName = if (Platform.current.os.isWindows) "$executableBaseName.exe" else executableBaseName
        val direct = File(rootDir, targetName)
        if (direct.isFile) return direct
        return rootDir
            .listFiles()
            .orEmpty()
            .filter { it.isDirectory }
            .map { File(it, targetName) }
            .firstOrNull { it.isFile }
    }

    fun isModelInstalled(modelId: String): Boolean {
        val spec = catalogById[modelId] ?: return false
        val rootDir = modelRootDir(spec)
        return when (spec.runtime) {
            AiModelRuntime.VULKAN_NATIVE -> {
                val exeName = spec.executableBaseName ?: return false
                val exe = findExecutable(rootDir, exeName) ?: return false
                val dir = exe.parentFile ?: return false
                when (spec.engineDirName) {
                    "mangajanai" -> {
                        val onnxName = spec.realEsrganModelName ?: return false
                        val modelFile = File(File(dir, "models"), onnxName)
                        modelFile.isFile && modelFile.length() > 100_000L
                    }
                    "waifu2x" -> File(dir, "models-cunet").isDirectory
                    else -> false
                }
            }
            AiModelRuntime.ONNX_WEBGPU -> {
                spec.onnxAssets.isNotEmpty() &&
                    spec.onnxAssets.all { asset ->
                        val f = File(rootDir, asset.fileName)
                        f.isFile && f.length() > 1024L
                    }
            }
        }
    }

    fun getActiveUpscaleModelId(): String {
        val saved = prefs.getString("activeUpscaleModelId", MODEL_JANAI_V3_FDAT_DENOISE_2X) ?: MODEL_JANAI_V3_FDAT_DENOISE_2X
        if (catalogById[saved]?.kind == AiModelKind.UPSCALE && isModelInstalled(saved)) {
            return saved
        }
        val preferredOrder =
            listOf(
                MODEL_JANAI_V3_FDAT_DENOISE_2X,
                MODEL_JANAI_V3_SPAN_2X,
                MODEL_JANAI_V3_FDAT_DETAIL_2X,
                MODEL_WAIFU2X_CUNET_2X,
            )
        val firstInstalled = preferredOrder.firstOrNull { isModelInstalled(it) }
        return firstInstalled ?: MODEL_JANAI_V3_FDAT_DENOISE_2X
    }

    fun getActiveColorizeModelId(): String {
        val saved = prefs.getString("activeColorizeModelId", MODEL_MANGA_LIGHT_V6) ?: MODEL_MANGA_LIGHT_V6
        if (catalogById[saved]?.kind == AiModelKind.COLORIZE && isModelInstalled(saved)) {
            return saved
        }
        val preferredOrder =
            listOf(
                MODEL_MANGA_LIGHT_V6,
                MODEL_MANGA_COLOR_V2_FP16,
                MODEL_COLORUNET_MANGA_61M,
                MODEL_DDCOLOR_TINY,
                MODEL_MANGA_COLOR_V2_INT8,
            )
        val firstInstalled = preferredOrder.firstOrNull { isModelInstalled(it) }
        return firstInstalled ?: saved
    }

    fun isInstalled(): Boolean = CATALOG.any { it.kind == AiModelKind.UPSCALE && isModelInstalled(it.id) }

    fun resolveOnnxModelFile(
        modelId: String,
        fileName: String,
    ): File? {
        val spec = catalogById[modelId] ?: return null
        if (spec.runtime != AiModelRuntime.ONNX_WEBGPU) return null
        val allowed = spec.onnxAssets.firstOrNull { it.fileName == fileName } ?: return null
        val file = File(modelRootDir(spec), allowed.fileName)
        return file.takeIf { it.isFile && it.length() > 0L }
    }

    internal fun parseGpuName(outputLines: List<String>): String? {
        for (line in outputLines) {
            val match = gpuLineRegex.find(line.trim())
            if (match != null) {
                return match.groupValues[2].trim()
            }
        }
        return null
    }

    internal fun isSoftwareGpuName(gpuName: String?): Boolean {
        val lower = gpuName.orEmpty().lowercase()
        return lower.contains("llvmpipe") ||
            lower.contains("swiftshader") ||
            lower.contains("microsoft basic") ||
            lower.contains("software renderer")
    }

    internal fun isDiscreteGpuName(gpuName: String?): Boolean {
        val lower = gpuName.orEmpty().lowercase()
        if (lower.isBlank() || isSoftwareGpuName(lower)) return false
        val discreteMarkers =
            listOf(
                "rtx",
                "gtx",
                "geforce",
                "quadro",
                "radeon rx",
                "radeon pro",
                "arc a",
                "arc b",
                "apple m1",
                "apple m2",
                "apple m3",
                "apple m4",
            )
        return discreteMarkers.any { lower.contains(it) }
    }

    internal fun classifyBenchmark(
        gpuName: String?,
        elapsedMs: Int,
        succeeded: Boolean,
    ): Pair<AiUpscaleTier, Boolean> {
        if (!succeeded || elapsedMs <= 0) {
            return AiUpscaleTier.UNSUPPORTED to false
        }
        if (isSoftwareGpuName(gpuName)) {
            return AiUpscaleTier.UNSUPPORTED to false
        }
        return when {
            elapsedMs <= 1800 -> AiUpscaleTier.EXCELLENT to true
            elapsedMs <= 4500 -> AiUpscaleTier.GOOD to true
            elapsedMs <= 9500 -> AiUpscaleTier.SLOW to true
            else -> AiUpscaleTier.UNSUPPORTED to false
        }
    }

    internal fun classifyModelForHardware(
        spec: AiModelSpec,
        hardware: AiHardwareProfile,
        measuredBenchmarkMs: Int? = null,
    ): Pair<AiUpscaleTier, Boolean> {
        if (spec.runtime == AiModelRuntime.VULKAN_NATIVE && !hardware.platformSupported) {
            return AiUpscaleTier.UNSUPPORTED to false
        }
        if (measuredBenchmarkMs != null && measuredBenchmarkMs > 0) {
            return classifyBenchmark(hardware.gpuName, measuredBenchmarkMs, succeeded = true)
        }
        if (hardware.isSoftwareRenderer) {
            return if (spec.id == MODEL_MANGA_COLOR_V2_INT8) {
                AiUpscaleTier.SLOW to true
            } else {
                AiUpscaleTier.UNSUPPORTED to false
            }
        }
        val vram = hardware.vramMb
        if (vram == null || hardware.gpuName.isNullOrBlank()) {
            return when (spec.speedTier) {
                AiModelSpeedTier.MINI -> AiUpscaleTier.GOOD to true
                AiModelSpeedTier.BALANCED -> AiUpscaleTier.SLOW to true
                AiModelSpeedTier.QUALITY, AiModelSpeedTier.ULTRA -> AiUpscaleTier.UNTESTED to false
            }
        }
        if (vram < spec.minVramMb) {
            return if (spec.id == MODEL_MANGA_COLOR_V2_INT8 && hardware.totalRamMb >= 6144) {
                AiUpscaleTier.SLOW to true
            } else if (vram >= (spec.minVramMb * 3) / 4) {
                AiUpscaleTier.SLOW to false
            } else {
                AiUpscaleTier.UNSUPPORTED to false
            }
        }
        if (vram >= spec.recommendedVramMb && hardware.isDiscreteGpu) {
            return AiUpscaleTier.EXCELLENT to true
        }
        if (vram >= spec.recommendedVramMb) {
            return AiUpscaleTier.GOOD to true
        }
        return if (hardware.isDiscreteGpu) {
            AiUpscaleTier.GOOD to true
        } else {
            AiUpscaleTier.SLOW to true
        }
    }

    private fun runQuickCommand(
        cmd: List<String>,
        timeoutSeconds: Long = 5L,
    ): List<String> =
        runCatching {
            val process = ProcessBuilder(cmd).redirectErrorStream(true).start()
            val lines = mutableListOf<String>()
            val reader =
                Thread {
                    runCatching {
                        process.inputStream.bufferedReader().useLines { seq ->
                            seq.forEach { lines.add(it) }
                        }
                    }
                }
            reader.start()
            if (!process.waitFor(timeoutSeconds, TimeUnit.SECONDS)) {
                process.destroyForcibly()
                reader.join(500)
                return emptyList()
            }
            reader.join(1000)
            if (process.exitValue() == 0) lines else emptyList()
        }.getOrDefault(emptyList())

    private fun detectTotalRamMb(): Int =
        runCatching {
            val osBean = ManagementFactory.getOperatingSystemMXBean()
            val method = osBean.javaClass.getMethod("getTotalMemorySize")
            val bytes = (method.invoke(osBean) as? Number)?.toLong() ?: 0L
            (bytes / (1024L * 1024L)).toInt()
        }.getOrDefault(0)

    private fun detectNvidiaSmiGpu(): Pair<String, Int>? {
        val lines =
            runQuickCommand(
                listOf("nvidia-smi", "--query-gpu=name,memory.total", "--format=csv,noheader,nounits"),
                timeoutSeconds = 4L,
            )
        var best: Pair<String, Int>? = null
        for (line in lines) {
            val parts = line.split(",")
            if (parts.size >= 2) {
                val name = parts[0].trim()
                val vram = parts[1].trim().toIntOrNull() ?: 0
                if (name.isNotBlank() && (best == null || vram > best.second)) {
                    best = name to vram
                }
            }
        }
        return best
    }

    private fun detectWindowsGpuViaPowerShell(): Pair<String, Int?>? {
        val dollar = '$'
        val script =
            """
            ${dollar}regPath = 'HKLM:\SYSTEM\ControlSet001\Control\Class\{4d36e968-e325-11ce-bfc1-08002be10318}\0*'
            ${dollar}items = Get-ItemProperty -Path ${dollar}regPath -ErrorAction SilentlyContinue | Where-Object { ${dollar}_.DriverDesc }
            foreach (${dollar}i in ${dollar}items) {
                ${dollar}mem = if (${dollar}i.'HardwareInformation.qwMemorySize') { [int64](${dollar}i.'HardwareInformation.qwMemorySize') } else { 0 }
                Write-Output ("REG|" + ${dollar}i.DriverDesc + "|" + ${dollar}mem)
            }
            Get-CimInstance Win32_VideoController -ErrorAction SilentlyContinue | ForEach-Object {
                Write-Output ("CIM|" + ${dollar}_.Name + "|" + (${dollar}_.AdapterRAM -as [int64]))
            }
            """.trimIndent()
        val lines = runQuickCommand(listOf("powershell", "-NoProfile", "-Command", script), timeoutSeconds = 6L)
        val candidates = mutableListOf<Pair<String, Long>>()
        for (line in lines) {
            val parts = line.split("|")
            if (parts.size >= 3) {
                val name = parts[1].trim()
                val bytes = parts[2].trim().toLongOrNull() ?: 0L
                if (name.isNotBlank()) {
                    candidates.add(name to bytes)
                }
            }
        }
        if (candidates.isEmpty()) return null
        val best =
            candidates
                .groupBy { it.first }
                .map { (name, entries) -> name to (entries.maxOfOrNull { it.second } ?: 0L) }
                .sortedWith(
                    compareByDescending<Pair<String, Long>> { isDiscreteGpuName(it.first) }
                        .thenByDescending { !isSoftwareGpuName(it.first) }
                        .thenByDescending { it.second },
                ).firstOrNull()
                ?: return null
        val mb = (best.second / (1024L * 1024L)).toInt().takeIf { it > 0 }
        return best.first to mb
    }

    private fun detectLinuxGpu(): Pair<String, Int?>? {
        val lspci = runQuickCommand(listOf("sh", "-c", "lspci | grep -iE 'vga|3d|display'"), timeoutSeconds = 4L)
        val gpuName =
            lspci
                .map { it.substringAfter(":", it).trim() }
                .sortedWith(
                    compareByDescending<String> { isDiscreteGpuName(it) }
                        .thenByDescending { !isSoftwareGpuName(it) },
                ).firstOrNull()
        val sysfsVramMb =
            runCatching {
                File("/sys/class/drm")
                    .listFiles()
                    .orEmpty()
                    .mapNotNull { card ->
                        val f = File(card, "device/mem_info_vram_total")
                        if (f.isFile) f.readText().trim().toLongOrNull() else null
                    }.maxOrNull()
                    ?.let { (it / (1024L * 1024L)).toInt() }
            }.getOrNull()
        return gpuName?.let { it to sysfsVramMb }
    }

    private fun detectMacGpu(totalRamMb: Int): Pair<String, Int?>? {
        val lines = runQuickCommand(listOf("system_profiler", "SPDisplaysDataType"), timeoutSeconds = 5L)
        val chipset = lines.firstOrNull { it.trim().startsWith("Chipset Model:") }?.substringAfter(":")?.trim()
        val vramLine = lines.firstOrNull { it.trim().startsWith("VRAM") }?.substringAfter(":")?.trim()
        val vramMb =
            when {
                vramLine != null && vramLine.contains("GB", ignoreCase = true) ->
                    vramLine.filter { it.isDigit() }.toIntOrNull()?.times(1024)
                vramLine != null && vramLine.contains("MB", ignoreCase = true) ->
                    vramLine.filter { it.isDigit() }.toIntOrNull()
                chipset != null && chipset.contains("Apple", ignoreCase = true) && totalRamMb > 0 ->
                    (totalRamMb * 6) / 10
                else -> null
            }
        return chipset?.let { it to vramMb }
    }

    suspend fun detectHardwareProfile(forceRefresh: Boolean = false): AiHardwareProfile {
        val existing = cachedHardwareProfile
        if (!forceRefresh && existing != null) {
            return existing
        }
        return hardwareMutex.withLock {
            if (!forceRefresh && cachedHardwareProfile != null) {
                return@withLock cachedHardwareProfile!!
            }
            withContext(Dispatchers.IO) {
                val os = Platform.current.os
                val cpuCores = Runtime.getRuntime().availableProcessors().coerceAtLeast(1)
                val totalRamMb = detectTotalRamMb()

                val nvidia = detectNvidiaSmiGpu()
                val detected: Pair<String, Int?>? =
                    if (nvidia != null) {
                        nvidia.first to nvidia.second
                    } else {
                        when {
                            os.isWindows -> detectWindowsGpuViaPowerShell()
                            os.isLinux -> detectLinuxGpu()
                            os is OS.MACOS -> detectMacGpu(totalRamMb)
                            else -> null
                        }
                    }

                val savedBenchGpu = prefs.getString("gpuName", null)
                val finalGpuName = detected?.first ?: savedBenchGpu
                val finalVramMb = detected?.second
                val profile =
                    AiHardwareProfile(
                        gpuName = finalGpuName,
                        vramMb = finalVramMb,
                        isDiscreteGpu = isDiscreteGpuName(finalGpuName),
                        isSoftwareRenderer = isSoftwareGpuName(finalGpuName),
                        cpuCores = cpuCores,
                        totalRamMb = totalRamMb,
                        platformSupported = isPlatformSupported(),
                        detectedAt = System.currentTimeMillis(),
                    )
                cachedHardwareProfile = profile
                profile
            }
        }
    }

    private fun measureUpscaleCache(): Pair<Long, Int> {
        var bytes = 0L
        var count = 0
        synchronized(ramCacheLock) {
            bytes += ramCacheBytes
            count += ramCache.size
        }
        val (colorBytes, colorCount) = AiColorizeService.measureRamCache()
        bytes += colorBytes
        count += colorCount
        val root = upscaleCacheRootDir()
        if (!root.exists() || !root.isDirectory) return bytes to count
        val stack = ArrayDeque<File>()
        stack.add(root)
        while (stack.isNotEmpty()) {
            val dir = stack.removeLast()
            dir.listFiles().orEmpty().forEach { f ->
                if (f.isDirectory) {
                    stack.add(f)
                } else if (f.isFile) {
                    bytes += f.length()
                    count += 1
                }
            }
        }
        return bytes to count
    }

    private fun readModelBenchmark(modelId: String): Pair<Int?, Long> {
        val ms = prefs.getInt("bench_ms_$modelId", -1).takeIf { it > 0 }
        val at = prefs.getLong("bench_at_$modelId", 0L)
        if (ms != null) return ms to at
        if (modelId == MODEL_REALCUGAN_2X) {
            val legacyMs = prefs.getInt("benchmarkMs", -1).takeIf { it > 0 }
            val legacyAt = prefs.getLong("testedAt", 0L)
            return legacyMs to legacyAt
        }
        return null to 0L
    }

    suspend fun getCatalogSnapshot(refreshHardware: Boolean = false): AiCatalogSnapshot {
        val hardware = detectHardwareProfile(forceRefresh = refreshHardware)
        val activeUpscale = getActiveUpscaleModelId()
        val activeColorize = getActiveColorizeModelId()
        val (cacheBytes, cacheCount) = measureUpscaleCache()

        val entries =
            CATALOG.map { spec ->
                val installed = isModelInstalled(spec.id)
                val state = installStates[spec.id] ?: InstallState()
                val (benchMs, testedAt) = readModelBenchmark(spec.id)
                val (compatTier, compatRec) = classifyModelForHardware(spec, hardware, benchMs)
                AiModelCatalogEntry(
                    id = spec.id,
                    name = spec.name,
                    kind = spec.kind,
                    runtime = spec.runtime,
                    speedTier = spec.speedTier,
                    scaleFactor = spec.scaleFactor,
                    supportsModes = spec.supportsModes,
                    usesCoverReference = spec.usesCoverReference,
                    downloadSizeMb = spec.downloadSizeMb,
                    minVramMb = spec.minVramMb,
                    recommendedVramMb = spec.recommendedVramMb,
                    license = spec.license,
                    description = spec.description,
                    installed = installed,
                    installing = state.installing,
                    installProgress = if (installed && !state.installing) 100 else state.progress,
                    installStage = if (installed && !state.installing) "READY" else state.stage,
                    installError = state.error,
                    active =
                        (spec.kind == AiModelKind.UPSCALE && spec.id == activeUpscale) ||
                            (spec.kind == AiModelKind.COLORIZE && spec.id == activeColorize),
                    compatibilityTier = compatTier,
                    compatibilityRecommended = compatRec,
                    benchmarkMs = benchMs,
                    testedAt = testedAt,
                    files = spec.onnxAssets.map { it.fileName },
                )
            }

        return AiCatalogSnapshot(
            hardware = hardware,
            activeUpscaleModelId = activeUpscale,
            activeColorizeModelId = activeColorize,
            cacheSizeBytes = cacheBytes,
            cacheFileCount = cacheCount,
            models = entries,
        )
    }

    fun getStatus(): AiUpscaleStatus {
        val activeId = getActiveUpscaleModelId()
        val activeSpec = catalogById[activeId] ?: CATALOG.first { it.kind == AiModelKind.UPSCALE }
        val installed = isModelInstalled(activeSpec.id)
        val state = installStates[activeSpec.id] ?: InstallState()
        val gpuName = cachedHardwareProfile?.gpuName ?: prefs.getString("gpuName", null)
        val (benchMs, testedAt) = readModelBenchmark(activeSpec.id)
        val tierName = prefs.getString("tier_${activeSpec.id}", prefs.getString("tier", AiUpscaleTier.UNTESTED.name))
        val tier = runCatching { AiUpscaleTier.valueOf(tierName ?: AiUpscaleTier.UNTESTED.name) }.getOrDefault(AiUpscaleTier.UNTESTED)
        val recommended = prefs.getBoolean("recommended_${activeSpec.id}", prefs.getBoolean("recommended", false))
        val (cacheBytes, cacheCount) = measureUpscaleCache()

        return AiUpscaleStatus(
            installed = installed,
            installing = state.installing,
            installProgress = if (installed && !state.installing) 100 else state.progress,
            installStage = if (installed && !state.installing) "READY" else state.stage,
            installError = state.error,
            platformSupported = isPlatformSupported(),
            gpuName = gpuName,
            benchmarkMs = benchMs,
            tier = tier,
            recommended = recommended,
            testedAt = testedAt,
            cacheSizeBytes = cacheBytes,
            cacheFileCount = cacheCount,
        )
    }

    suspend fun setActiveModel(modelId: String): AiCatalogSnapshot {
        val spec = catalogById[modelId] ?: throw IllegalArgumentException("Unknown AI model: $modelId")
        val key = if (spec.kind == AiModelKind.UPSCALE) "activeUpscaleModelId" else "activeColorizeModelId"
        prefs.edit().putString(key, spec.id).apply()
        if (spec.kind == AiModelKind.UPSCALE) {
            cancelActiveJobs(includeColorize = false)
        } else {
            AiColorizeService.cancelActiveJobs()
        }
        return getCatalogSnapshot()
    }

    suspend fun installEngine(): AiUpscaleStatus {
        installModel(getActiveUpscaleModelId())
        return getStatus()
    }

    private fun downloadFileWithProgress(
        url: String,
        targetFile: File,
        onProgress: (downloadedBytes: Long, totalBytes: Long) -> Unit,
    ) {
        val request = Request.Builder().url(url).build()
        networkHelper.client.newCall(request).execute().use { response ->
            if (!response.isSuccessful) {
                throw IllegalStateException("Download failed with HTTP ${response.code} for $url")
            }
            val body = response.body
            val totalLength = body.contentLength()
            var downloaded = 0L
            val buffer = ByteArray(64 * 1024)
            body.byteStream().use { input ->
                targetFile.outputStream().buffered().use { output ->
                    while (true) {
                        val read = input.read(buffer)
                        if (read <= 0) break
                        output.write(buffer, 0, read)
                        downloaded += read
                        onProgress(downloaded, totalLength)
                    }
                }
            }
        }
    }

    suspend fun installModel(modelId: String): AiCatalogSnapshot =
        installMutex.withLock {
            val spec = catalogById[modelId] ?: throw IllegalArgumentException("Unknown AI model: $modelId")
            withContext(Dispatchers.IO) {
                if (isModelInstalled(spec.id)) {
                    installStates[spec.id] = InstallState(installing = false, progress = 100, stage = "READY", error = null)
                    ensureActiveIfNone(spec)
                    return@withContext getCatalogSnapshot()
                }

                installStates[spec.id] = InstallState(installing = true, progress = 0, stage = "DOWNLOADING", error = null)
                try {
                    when (spec.runtime) {
                        AiModelRuntime.VULKAN_NATIVE -> installVulkanModel(spec)
                        AiModelRuntime.ONNX_WEBGPU -> installOnnxModel(spec)
                    }
                    if (!isModelInstalled(spec.id)) {
                        throw IllegalStateException("Installed model files verification failed for ${spec.name}")
                    }
                    installStates[spec.id] = InstallState(installing = false, progress = 100, stage = "READY", error = null)
                    ensureActiveIfNone(spec)
                    logger.info { "AI model installed: ${spec.id}" }
                } catch (e: Exception) {
                    logger.error(e) { "Failed to install AI model ${spec.id}" }
                    installStates[spec.id] =
                        InstallState(
                            installing = false,
                            progress = 0,
                            stage = "ERROR",
                            error = e.message ?: e::class.simpleName,
                        )
                }
                getCatalogSnapshot()
            }
        }

    private fun ensureActiveIfNone(spec: AiModelSpec) {
        val prefKey = if (spec.kind == AiModelKind.UPSCALE) "activeUpscaleModelId" else "activeColorizeModelId"
        val current = prefs.getString(prefKey, null)
        if (current == null || !isModelInstalled(current)) {
            prefs.edit().putString(prefKey, spec.id).apply()
        }
    }

    private fun installVulkanModel(spec: AiModelSpec) {
        if (spec.engineDirName == "mangajanai") {
            installMangaJaNaiModel(spec)
            return
        }
        val url =
            vulkanDownloadUrl(spec)
                ?: throw IllegalStateException("Unsupported operating system for native GPU upscaler")
        val targetDir = modelRootDir(spec)
        val stagingDir = File(targetDir.parentFile, "${spec.engineDirName}.tmp")
        val zipFile = File(targetDir.parentFile, "${spec.engineDirName}-download.zip")

        targetDir.parentFile?.mkdirs()
        stagingDir.deleteRecursively()
        zipFile.delete()

        try {
            downloadFileWithProgress(url, zipFile) { downloaded, total ->
                if (total > 0L) {
                    val pct = ((downloaded * 85L) / total).toInt().coerceIn(0, 85)
                    installStates[spec.id] = InstallState(installing = true, progress = pct, stage = "DOWNLOADING")
                }
            }

            installStates[spec.id] = InstallState(installing = true, progress = 88, stage = "EXTRACTING")
            stagingDir.mkdirs()
            val stagingCanonical = stagingDir.canonicalFile
            ZipInputStream(zipFile.inputStream().buffered()).use { zis ->
                var entry = zis.nextEntry
                while (entry != null) {
                    val outFile = File(stagingDir, entry.name).canonicalFile
                    if (!outFile.path.startsWith(stagingCanonical.path + File.separator)) {
                        throw SecurityException("Blocked unsafe zip entry: ${entry.name}")
                    }
                    if (entry.isDirectory) {
                        outFile.mkdirs()
                    } else {
                        outFile.parentFile?.mkdirs()
                        outFile.outputStream().buffered().use { out -> zis.copyTo(out) }
                    }
                    zis.closeEntry()
                    entry = zis.nextEntry
                }
            }

            spec.executableBaseName?.let { findExecutable(stagingDir, it)?.setExecutable(true, false) }
            if (targetDir.exists()) {
                targetDir.deleteRecursively()
            }
            Files.move(stagingDir.toPath(), targetDir.toPath(), StandardCopyOption.REPLACE_EXISTING)
            zipFile.delete()
        } catch (e: Exception) {
            stagingDir.deleteRecursively()
            zipFile.delete()
            throw e
        }
    }

    private fun installMangaJaNaiModel(spec: AiModelSpec) {
        val targetDir = modelRootDir(spec)
        targetDir.mkdirs()
        val exeName = spec.executableBaseName ?: "mangajanai"
        var exe = findExecutable(targetDir, exeName)

        if (exe == null) {
            val cliUrl =
                vulkanDownloadUrl(spec)
                    ?: throw IllegalStateException("IllustrationJaNai native engine currently supports Windows x64")
            val cliZip = File(targetDir.parentFile, "mangajanai-cli-download.zip")
            try {
                downloadFileWithProgress(cliUrl, cliZip) { downloaded, total ->
                    if (total > 0L) {
                        val pct = ((downloaded * 45L) / total).toInt().coerceIn(0, 45)
                        installStates[spec.id] = InstallState(installing = true, progress = pct, stage = "DOWNLOADING")
                    }
                }
                installStates[spec.id] = InstallState(installing = true, progress = 48, stage = "EXTRACTING")
                val targetCanonical = targetDir.canonicalFile
                ZipInputStream(cliZip.inputStream().buffered()).use { zis ->
                    var entry = zis.nextEntry
                    while (entry != null) {
                        val outFile = File(targetDir, entry.name).canonicalFile
                        if (!outFile.path.startsWith(targetCanonical.path + File.separator)) {
                            throw SecurityException("Blocked unsafe zip entry: ${entry.name}")
                        }
                        if (entry.isDirectory) {
                            outFile.mkdirs()
                        } else {
                            outFile.parentFile?.mkdirs()
                            outFile.outputStream().buffered().use { out -> zis.copyTo(out) }
                        }
                        zis.closeEntry()
                        entry = zis.nextEntry
                    }
                }
                cliZip.delete()
                exe = findExecutable(targetDir, exeName)
                exe?.setExecutable(true, false)
                // Install lightweight DirectML runtime (13 MB) so AMD/Intel Windows GPUs also work out of the box.
                if (exe != null && Platform.current.os.isWindows && !File(exe.parentFile, "DirectML.dll").isFile) {
                    runQuickCommand(listOf(exe.absolutePath, "setup", "--no-models"), timeoutSeconds = 60L)
                }
            } catch (e: Exception) {
                cliZip.delete()
                throw e
            }
        }

        val modelsUrl =
            jaNaiModelsZipUrl(spec)
                ?: throw IllegalStateException("Missing model download URL for ${spec.id}")
        val modelsDir = File(exe?.parentFile ?: targetDir, "models")
        modelsDir.mkdirs()

        if (modelsUrl.endsWith(".onnx", ignoreCase = true)) {
            val onnxName = spec.realEsrganModelName ?: File(modelsUrl).name
            val outFile = File(modelsDir, onnxName)
            val tmpFile = File(modelsDir, "$onnxName.tmp")
            try {
                downloadFileWithProgress(modelsUrl, tmpFile) { downloaded, total ->
                    if (total > 0L) {
                        val pct = 50 + ((downloaded * 48L) / total).toInt().coerceIn(0, 48)
                        installStates[spec.id] = InstallState(installing = true, progress = pct, stage = "DOWNLOADING")
                    }
                }
                Files.move(tmpFile.toPath(), outFile.toPath(), StandardCopyOption.REPLACE_EXISTING)
            } catch (e: Exception) {
                tmpFile.delete()
                throw e
            }
            return
        }

        val modelZip = File(targetDir.parentFile, "${spec.id}-models.zip")

        try {
            downloadFileWithProgress(modelsUrl, modelZip) { downloaded, total ->
                if (total > 0L) {
                    val pct = 50 + ((downloaded * 42L) / total).toInt().coerceIn(0, 42)
                    installStates[spec.id] = InstallState(installing = true, progress = pct, stage = "DOWNLOADING")
                }
            }
            installStates[spec.id] = InstallState(installing = true, progress = 94, stage = "EXTRACTING")
            val modelsCanonical = modelsDir.canonicalFile
            ZipInputStream(modelZip.inputStream().buffered()).use { zis ->
                var entry = zis.nextEntry
                while (entry != null) {
                    val baseName = File(entry.name).name
                    // Extract only fast 2x ONNX weights (<10 MB each); skip massive 4x models to keep disk clean.
                    if (!entry.isDirectory && baseName.startsWith("2x_") && baseName.endsWith(".onnx")) {
                        val outFile = File(modelsDir, baseName).canonicalFile
                        if (!outFile.path.startsWith(modelsCanonical.path + File.separator)) {
                            throw SecurityException("Blocked unsafe zip entry: ${entry.name}")
                        }
                        outFile.outputStream().buffered().use { out -> zis.copyTo(out) }
                    }
                    zis.closeEntry()
                    entry = zis.nextEntry
                }
            }
            modelZip.delete()
        } catch (e: Exception) {
            modelZip.delete()
            throw e
        }
    }

    private suspend fun installOnnxModel(spec: AiModelSpec) {
        val targetDir = modelRootDir(spec)
        val stagingDir = File(targetDir.parentFile, "${spec.id}.tmp")
        targetDir.parentFile?.mkdirs()
        stagingDir.deleteRecursively()
        stagingDir.mkdirs()

        val totalExpectedBytes = spec.onnxAssets.sumOf { it.expectedSizeBytes }.coerceAtLeast(1L)
        var completedBytes = 0L

        try {
            for (asset in spec.onnxAssets) {
                val outFile = File(stagingDir, asset.fileName)
                downloadFileWithProgress(asset.downloadUrl, outFile) { downloaded, total ->
                    val denom = if (total > 0L) totalExpectedBytes.coerceAtLeast(completedBytes + total) else totalExpectedBytes
                    val pct = (((completedBytes + downloaded) * 90L) / denom).toInt().coerceIn(0, 90)
                    installStates[spec.id] = InstallState(installing = true, progress = pct, stage = "DOWNLOADING")
                }
                completedBytes += outFile.length()
            }
            if (targetDir.exists()) {
                targetDir.deleteRecursively()
            }
            Files.move(stagingDir.toPath(), targetDir.toPath(), StandardCopyOption.REPLACE_EXISTING)

            // Ensure native DirectML GPU runtime is present on Windows (auto-downloaded once, ~16 MB).
            if (Platform.current.os.isWindows && !AiColorizeService.isDirectMlInstalled()) {
                installStates[spec.id] = InstallState(installing = true, progress = 94, stage = "EXTRACTING")
                AiColorizeService.ensureDirectMlRuntimeInstalled()
            }
        } catch (e: Exception) {
            stagingDir.deleteRecursively()
            throw e
        }
    }

    suspend fun uninstallModel(modelId: String): AiCatalogSnapshot =
        installMutex.withLock {
            val spec = catalogById[modelId] ?: throw IllegalArgumentException("Unknown AI model: $modelId")
            withContext(Dispatchers.IO) {
                val rootDir = modelRootDir(spec)
                if (spec.engineDirName == "mangajanai") {
                    cancelActiveJobs()
                    val exe = spec.executableBaseName?.let { findExecutable(rootDir, it) }
                    val modelsDir = File(exe?.parentFile ?: rootDir, "models")
                    spec.realEsrganModelName?.let { File(modelsDir, it).delete() }
                    val otherInstalled =
                        CATALOG.any { it.engineDirName == "mangajanai" && it.id != spec.id && isModelInstalled(it.id) }
                    if (!otherInstalled) {
                        rootDir.deleteRecursively()
                    }
                } else {
                    if (spec.runtime == AiModelRuntime.ONNX_WEBGPU) {
                        AiColorizeService.unloadModelIfMatches(spec.id)
                    }
                    rootDir.deleteRecursively()
                    if (spec.runtime == AiModelRuntime.ONNX_WEBGPU) {
                        val anyOnnxLeft =
                            CATALOG.any { it.runtime == AiModelRuntime.ONNX_WEBGPU && it.id != spec.id && isModelInstalled(it.id) }
                        if (!anyOnnxLeft) {
                            onnxRuntimeRootDir().deleteRecursively()
                            AiColorizeService.dmlRuntimeDir().deleteRecursively()
                        }
                    }
                }

                installStates.remove(spec.id)
                prefs
                    .edit()
                    .remove("bench_ms_${spec.id}")
                    .remove("bench_at_${spec.id}")
                    .remove("tier_${spec.id}")
                    .remove("recommended_${spec.id}")
                    .apply()

                val prefKey = if (spec.kind == AiModelKind.UPSCALE) "activeUpscaleModelId" else "activeColorizeModelId"
                if (prefs.getString(prefKey, null) == spec.id) {
                    val replacement = CATALOG.firstOrNull { it.kind == spec.kind && isModelInstalled(it.id) }
                    if (replacement != null) {
                        prefs.edit().putString(prefKey, replacement.id).apply()
                    }
                }
                getCatalogSnapshot()
            }
        }

    private fun createSyntheticMangaTestImage(
        width: Int,
        height: Int,
        file: File,
    ) {
        val img = BufferedImage(width, height, BufferedImage.TYPE_INT_RGB)
        val g = img.createGraphics()
        try {
            g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
            g.paint = GradientPaint(0f, 0f, Color(245, 245, 250), width.toFloat(), height.toFloat(), Color(210, 220, 235))
            g.fillRect(0, 0, width, height)
            g.color = Color(25, 25, 30)
            g.drawRect(24, 24, width - 48, height - 48)
            g.drawOval(width / 4, height / 4, width / 2, height / 3)
            g.drawString("AI Upscale GPU Benchmark", width / 4, height / 2)
        } finally {
            g.dispose()
        }
        ImageIO.write(img, "png", file)
    }

    private fun buildVulkanCommand(
        spec: AiModelSpec,
        exe: File,
        inputPath: File,
        outputPath: File,
        mode: AiUpscaleMode,
        tileSize: Int,
        isBatch: Boolean,
        outputFormat: String = "webp",
    ): List<String> {
        if (spec.engineDirName == "mangajanai") {
            val onnxName = spec.realEsrganModelName ?: throw IllegalStateException("Missing ONNX filename for ${spec.id}")
            val modelFile = File(File(exe.parentFile, "models"), onnxName)
            val outDir = if (isBatch) outputPath else (outputPath.parentFile ?: outputPath)
            val quality = if (outputFormat == "jpg") "90" else "86"
            val cmd =
                mutableListOf(
                    exe.absolutePath,
                    inputPath.absolutePath,
                    "-o",
                    outDir.absolutePath,
                    "--model",
                    modelFile.absolutePath,
                    "--format",
                    outputFormat,
                    "-q",
                    quality,
                    "--workers",
                    "4",
                    "--overwrite",
                    "--no-config",
                )
            if (tileSize > 0) {
                cmd.add("--tile")
                cmd.add(tileSize.toString())
            }
            return cmd
        }

        val cmd = mutableListOf(exe.absolutePath, "-i", inputPath.absolutePath, "-o", outputPath.absolutePath)
        when (spec.id) {
            MODEL_WAIFU2X_CUNET_2X -> {
                cmd.addAll(
                    listOf(
                        "-s",
                        "2",
                        "-n",
                        mode.waifu2xNoiseLevel.toString(),
                        "-m",
                        "models-cunet",
                        "-f",
                        outputFormat,
                    ),
                )
            }
        }
        if (tileSize > 0) {
            cmd.add("-t")
            cmd.add(tileSize.toString())
        } else {
            cmd.add("-t")
            cmd.add("512")
        }
        if (isBatch) {
            cmd.add("-j")
            cmd.add("4:4:4")
        } else {
            cmd.add("-j")
            cmd.add("2:4:2")
        }
        cmd.add("-v")
        return cmd
    }

    private data class VulkanRunResult(
        val ok: Boolean,
        val timedOut: Boolean,
        val cancelled: Boolean,
        val elapsedMs: Long,
        val outputLines: List<String>,
    )

    private fun destroyProcessTree(process: Process) {
        runCatching {
            process.descendants().forEach { child -> runCatching { child.destroyForcibly() } }
            process.destroyForcibly()
        }
    }

    private fun executeVulkanProcess(
        spec: AiModelSpec,
        exe: File,
        inputPath: File,
        outputPath: File,
        mode: AiUpscaleMode,
        tileSize: Int = 0,
        isBatch: Boolean = false,
        expectedGen: Long = cancelGeneration.get(),
        allowCancelCheck: Boolean = true,
        outputFormat: String = "webp",
        customTimeoutMs: Long? = null,
    ): VulkanRunResult {
        if (allowCancelCheck && cancelGeneration.get() != expectedGen) {
            return VulkanRunResult(ok = false, timedOut = false, cancelled = true, elapsedMs = 0L, outputLines = emptyList())
        }
        val cmd = buildVulkanCommand(spec, exe, inputPath, outputPath, mode, tileSize, isBatch, outputFormat)
        val procId = UUID.randomUUID().toString()
        val startNs = System.nanoTime()
        val process =
            ProcessBuilder(cmd)
                .directory(exe.parentFile)
                .redirectErrorStream(true)
                .start()
        activeProcesses[procId] = process

        val outputLines = mutableListOf<String>()
        val readerThread =
            Thread {
                runCatching {
                    process.inputStream.bufferedReader().useLines { lines ->
                        lines.forEach { outputLines.add(it) }
                    }
                }
            }
        readerThread.start()

        val timeoutMs =
            customTimeoutMs
                ?: when {
                    isBatch -> BATCH_TIMEOUT_MS
                    spec.scaleFactor >= 4 -> PROCESS_TIMEOUT_4X_MS
                    else -> PROCESS_TIMEOUT_2X_MS
                }

        try {
            while (true) {
                if (process.waitFor(200, TimeUnit.MILLISECONDS)) {
                    break
                }
                val elapsedMs = (System.nanoTime() - startNs) / 1_000_000L
                if (allowCancelCheck && cancelGeneration.get() != expectedGen) {
                    destroyProcessTree(process)
                    readerThread.join(500)
                    return VulkanRunResult(ok = false, timedOut = false, cancelled = true, elapsedMs = elapsedMs, outputLines = outputLines)
                }
                if (Thread.currentThread().isInterrupted) {
                    destroyProcessTree(process)
                    readerThread.join(500)
                    return VulkanRunResult(ok = false, timedOut = false, cancelled = true, elapsedMs = elapsedMs, outputLines = outputLines)
                }
                if (elapsedMs >= timeoutMs) {
                    destroyProcessTree(process)
                    readerThread.join(800)
                    return VulkanRunResult(ok = false, timedOut = true, cancelled = false, elapsedMs = elapsedMs, outputLines = outputLines)
                }
            }
            readerThread.join(1500)
            val elapsedMs = (System.nanoTime() - startNs) / 1_000_000L
            if (allowCancelCheck && cancelGeneration.get() != expectedGen) {
                return VulkanRunResult(ok = false, timedOut = false, cancelled = true, elapsedMs = elapsedMs, outputLines = outputLines)
            }
            if (!isBatch && spec.engineDirName == "mangajanai" && process.exitValue() == 0 && !outputPath.isFile) {
                val outDir = outputPath.parentFile
                val stem = inputPath.nameWithoutExtension
                val candidateExts = if (outputFormat == "jpg") listOf("jpeg", "jpg", "webp") else listOf("webp", "jpeg", "jpg")
                val stemFile =
                    candidateExts
                        .map { ext -> File(outDir, "$stem.$ext") }
                        .firstOrNull { it.isFile && it.length() > 0L }
                if (stemFile != null) {
                    Files.move(stemFile.toPath(), outputPath.toPath(), StandardCopyOption.REPLACE_EXISTING)
                }
            }
            val ok =
                if (isBatch) {
                    process.exitValue() == 0 && outputPath.isDirectory
                } else {
                    process.exitValue() == 0 && outputPath.isFile && outputPath.length() > 0L
                }
            return VulkanRunResult(ok = ok, timedOut = false, cancelled = false, elapsedMs = elapsedMs, outputLines = outputLines)
        } finally {
            activeProcesses.remove(procId, process)
            if (process.isAlive) {
                destroyProcessTree(process)
            }
        }
    }

    private suspend inline fun <T> withGpuPermits(
        permits: Int,
        block: () -> T,
    ): T {
        val count = permits.coerceIn(1, MAX_CONCURRENT_GPU_JOBS)
        var acquired = 0
        try {
            repeat(count) {
                gpuSemaphore.acquire()
                acquired += 1
            }
            return block()
        } finally {
            repeat(acquired) {
                gpuSemaphore.release()
            }
        }
    }

    suspend fun runBenchmark(): AiUpscaleStatus {
        benchmarkModel(getActiveUpscaleModelId())
        return getStatus()
    }

    suspend fun benchmarkModel(modelId: String): AiCatalogSnapshot =
        benchmarkMutex.withLock {
            val spec = catalogById[modelId] ?: throw IllegalArgumentException("Unknown AI model: $modelId")
            if (spec.runtime != AiModelRuntime.VULKAN_NATIVE) {
                val (elapsedMs, providerLabel) = AiColorizeService.benchmarkModel(spec.id)
                val gpuName = cachedHardwareProfile?.gpuName ?: providerLabel
                val (tier, recommended) = classifyBenchmark(gpuName, elapsedMs, succeeded = true)
                val now = System.currentTimeMillis()
                prefs
                    .edit()
                    .putInt("bench_ms_${spec.id}", elapsedMs)
                    .putLong("bench_at_${spec.id}", now)
                    .putString("tier_${spec.id}", tier.name)
                    .putBoolean("recommended_${spec.id}", recommended)
                    .apply()
                logger.info {
                    "AI colorize benchmark [${spec.id}]: provider=$providerLabel, elapsed=${elapsedMs}ms, tier=$tier"
                }
                return@withLock getCatalogSnapshot(refreshHardware = false)
            }
            withContext(Dispatchers.IO) {
                val exe =
                    spec.executableBaseName?.let { findExecutable(modelRootDir(spec), it) }
                        ?: throw IllegalStateException("${spec.name} is not installed yet")

                val workDir = File(applicationDirs.tempRoot, "upscale-bench-${UUID.randomUUID()}")
                workDir.mkdirs()
                try {
                    val warmIn = File(workDir, "warm_in.png")
                    val warmOut = File(workDir, "warm_out.webp")
                    createSyntheticMangaTestImage(128, 128, warmIn)
                    val warmRes =
                        executeVulkanProcess(
                            spec,
                            exe,
                            warmIn,
                            warmOut,
                            AiUpscaleMode.BALANCED,
                            tileSize = if (spec.scaleFactor >= 4) 200 else 0,
                            allowCancelCheck = false,
                        )

                    val benchIn = File(workDir, "bench_in.png")
                    val benchOut = File(workDir, "bench_out.jpg")
                    createSyntheticMangaTestImage(720, 1080, benchIn)

                    val startNs = System.nanoTime()
                    val benchRes =
                        executeVulkanProcess(
                            spec,
                            exe,
                            benchIn,
                            benchOut,
                            AiUpscaleMode.BALANCED,
                            tileSize = if (spec.scaleFactor >= 4) 200 else 0,
                            allowCancelCheck = false,
                            outputFormat = "jpg",
                        )
                    val elapsedMs = ((System.nanoTime() - startNs) / 1_000_000L).toInt().coerceAtLeast(1)

                    val gpuName = parseGpuName(benchRes.outputLines) ?: parseGpuName(warmRes.outputLines) ?: cachedHardwareProfile?.gpuName
                    val (tier, recommended) = classifyBenchmark(gpuName, elapsedMs, warmRes.ok && benchRes.ok)
                    val now = System.currentTimeMillis()

                    prefs
                        .edit()
                        .putString("gpuName", gpuName)
                        .putInt("bench_ms_${spec.id}", elapsedMs)
                        .putLong("bench_at_${spec.id}", now)
                        .putString("tier_${spec.id}", tier.name)
                        .putBoolean("recommended_${spec.id}", recommended)
                        .apply()

                    if (spec.id == MODEL_REALCUGAN_2X) {
                        prefs
                            .edit()
                            .putInt("benchmarkMs", elapsedMs)
                            .putString("tier", tier.name)
                            .putBoolean("recommended", recommended)
                            .putLong("testedAt", now)
                            .apply()
                    }

                    logger.info {
                        "AI benchmark [${spec.id}]: gpu=${gpuName ?: "Unknown"}, elapsed=${elapsedMs}ms, tier=$tier"
                    }
                } finally {
                    workDir.deleteRecursively()
                }
                getCatalogSnapshot()
            }
        }

    suspend fun clearCache(): StorageManager.CacheCleanupResult =
        withContext(Dispatchers.IO) {
            val (size, count) = measureUpscaleCache()
            clearRamCache()
            AiColorizeService.clearRamCache()
            val root = upscaleCacheRootDir()
            if (root.exists()) {
                root.listFiles().orEmpty().forEach { it.deleteRecursively() }
            }
            StorageManager.CacheCleanupResult(
                freedBytes = size,
                deletedFiles = count,
                deletedDirectories = 0,
            )
        }

    fun cleanupUpscaleCacheLru() {
        runCatching {
            StorageManager.cleanupDirectoryLru(
                rootDir = upscaleCacheRootDir(),
                maxSizeBytes = MAX_UPSCALE_CACHE_BYTES,
                maxAgeMs = 3L * 24L * 60L * 60L * 1000L,
                protectedCanonicalPaths = emptySet(),
            )
        }
    }

    fun measureMangaCacheSizesBytes(): Map<Int, Long> {
        val root = upscaleCacheRootDir()
        if (!root.exists() || !root.isDirectory) return emptyMap()
        val totals = HashMap<Int, Long>()
        for (modelDir in root.listFiles().orEmpty()) {
            if (!modelDir.isDirectory) continue
            for (modeDir in modelDir.listFiles().orEmpty()) {
                if (!modeDir.isDirectory) continue
                for (mangaDir in modeDir.listFiles().orEmpty()) {
                    if (!mangaDir.isDirectory) continue
                    val mangaId = mangaDir.name.toIntOrNull() ?: continue
                    var size = 0L
                    val stack = ArrayDeque<File>()
                    stack.add(mangaDir)
                    while (stack.isNotEmpty()) {
                        val cur = stack.removeLast()
                        for (child in cur.listFiles().orEmpty()) {
                            if (child.isDirectory) stack.add(child) else if (child.isFile) size += child.length()
                        }
                    }
                    if (size > 0L) {
                        totals[mangaId] = (totals[mangaId] ?: 0L) + size
                    }
                }
            }
        }
        return totals
    }

    fun deleteMangaCache(mangaId: Int): StorageManager.CacheCleanupResult {
        clearRamCache()
        AiColorizeService.clearRamCache()
        val root = upscaleCacheRootDir()
        if (!root.exists() || !root.isDirectory) return StorageManager.CacheCleanupResult(0L, 0, 0)
        var freedBytes = 0L
        var deletedFiles = 0
        var deletedDirs = 0
        val targetName = mangaId.toString()
        for (modelDir in root.listFiles().orEmpty()) {
            if (!modelDir.isDirectory) continue
            for (modeDir in modelDir.listFiles().orEmpty()) {
                if (!modeDir.isDirectory) continue
                val mangaDir = File(modeDir, targetName)
                if (!mangaDir.exists() || !mangaDir.isDirectory) continue
                val stack = ArrayDeque<File>()
                stack.add(mangaDir)
                while (stack.isNotEmpty()) {
                    val cur = stack.removeLast()
                    for (child in cur.listFiles().orEmpty()) {
                        if (child.isDirectory) stack.add(child) else if (child.isFile) {
                            freedBytes += child.length()
                            deletedFiles += 1
                        }
                    }
                }
                if (mangaDir.deleteRecursively()) {
                    deletedDirs += 1
                    if (modeDir.listFiles().isNullOrEmpty()) {
                        modeDir.delete()
                    }
                    if (modelDir.listFiles().isNullOrEmpty()) {
                        modelDir.delete()
                    }
                }
            }
        }
        return StorageManager.CacheCleanupResult(freedBytes, deletedFiles, deletedDirs)
    }

    internal fun readImageDimensionsFromHeader(file: File): Pair<Int, Int>? =
        runCatching {
            file.inputStream().buffered(8192).use { input ->
                val header = ByteArray(64)
                val read = input.read(header)
                if (read < 24) return@runCatching null
                // PNG
                if (header[0] == 0x89.toByte() && header[1] == 'P'.code.toByte() && header[2] == 'N'.code.toByte() && header[3] == 'G'.code.toByte()) {
                    val w = ((header[16].toInt() and 0xFF) shl 24) or ((header[17].toInt() and 0xFF) shl 16) or ((header[18].toInt() and 0xFF) shl 8) or (header[19].toInt() and 0xFF)
                    val h = ((header[20].toInt() and 0xFF) shl 24) or ((header[21].toInt() and 0xFF) shl 16) or ((header[22].toInt() and 0xFF) shl 8) or (header[23].toInt() and 0xFF)
                    if (w > 0 && h > 0) return@runCatching w to h
                }
                // WebP
                if (read >= 30 &&
                    header[0] == 'R'.code.toByte() && header[1] == 'I'.code.toByte() && header[2] == 'F'.code.toByte() && header[3] == 'F'.code.toByte() &&
                    header[8] == 'W'.code.toByte() && header[9] == 'E'.code.toByte() && header[10] == 'B'.code.toByte() && header[11] == 'P'.code.toByte()
                ) {
                    val tag = String(header, 12, 4, Charsets.US_ASCII)
                    when (tag) {
                        "VP8X" -> {
                            val w = 1 + ((header[24].toInt() and 0xFF) or ((header[25].toInt() and 0xFF) shl 8) or ((header[26].toInt() and 0xFF) shl 16))
                            val h = 1 + ((header[27].toInt() and 0xFF) or ((header[28].toInt() and 0xFF) shl 8) or ((header[29].toInt() and 0xFF) shl 16))
                            if (w > 0 && h > 0) return@runCatching w to h
                        }
                        "VP8 " -> {
                            val w = ((header[26].toInt() and 0xFF) or ((header[27].toInt() and 0xFF) shl 8)) and 0x3FFF
                            val h = ((header[28].toInt() and 0xFF) or ((header[29].toInt() and 0xFF) shl 8)) and 0x3FFF
                            if (w > 0 && h > 0) return@runCatching w to h
                        }
                        "VP8L" -> {
                            val bits =
                                (header[21].toInt() and 0xFF) or
                                    ((header[22].toInt() and 0xFF) shl 8) or
                                    ((header[23].toInt() and 0xFF) shl 16) or
                                    ((header[24].toInt() and 0xFF) shl 24)
                            val w = (bits and 0x3FFF) + 1
                            val h = ((bits ushr 14) and 0x3FFF) + 1
                            if (w > 0 && h > 0) return@runCatching w to h
                        }
                    }
                }
                // JPEG (SOF0..SOF15 scan up to 64 KB — avoids slow ImageIO plugin discovery on every page)
                if (header[0] == 0xFF.toByte() && header[1] == 0xD8.toByte()) {
                    val buf = ByteArray(65536)
                    System.arraycopy(header, 0, buf, 0, read)
                    var total = read
                    while (total < buf.size) {
                        val n = input.read(buf, total, buf.size - total)
                        if (n <= 0) break
                        total += n
                    }
                    var pos = 2
                    while (pos + 4 < total) {
                        if ((buf[pos].toInt() and 0xFF) != 0xFF) {
                            pos++
                            continue
                        }
                        while (pos < total && (buf[pos].toInt() and 0xFF) == 0xFF) pos++
                        if (pos >= total) break
                        val marker = buf[pos++].toInt() and 0xFF
                        if (marker == 0xD9 || marker == 0xDA) break
                        if (marker == 0x01 || (marker in 0xD0..0xD8)) continue
                        if (pos + 1 >= total) break
                        val segLen = ((buf[pos].toInt() and 0xFF) shl 8) or (buf[pos + 1].toInt() and 0xFF)
                        if (segLen < 2) break
                        val isSof =
                            (marker in 0xC0..0xC3) ||
                                (marker in 0xC5..0xC7) ||
                                (marker in 0xC9..0xCB) ||
                                (marker in 0xCD..0xCF)
                        if (isSof && pos + 6 < total) {
                            val h = ((buf[pos + 3].toInt() and 0xFF) shl 8) or (buf[pos + 4].toInt() and 0xFF)
                            val w = ((buf[pos + 5].toInt() and 0xFF) shl 8) or (buf[pos + 6].toInt() and 0xFF)
                            if (w > 0 && h > 0) return@runCatching w to h
                            break
                        }
                        pos += segLen
                    }
                }
                null
            }
        }.getOrNull()

    private fun readImageDimensions(file: File): Pair<Int, Int>? =
        readImageDimensionsFromHeader(file)
            ?: runCatching {
                ImageIO.createImageInputStream(file).use { stream ->
                    if (stream == null) return null
                    val readers = ImageIO.getImageReaders(stream)
                    if (!readers.hasNext()) return null
                    val reader = readers.next()
                    try {
                        reader.input = stream
                        reader.getWidth(0) to reader.getHeight(0)
                    } finally {
                        reader.dispose()
                    }
                }
            }.getOrNull()

    data class AiUpscalePageResult(
        val stream: InputStream,
        val mime: String,
        val status: String,
    )

    private fun resolveActiveUpscaleSpec(requestedModelId: String?): AiModelSpec? {
        val candidateId = requestedModelId?.takeIf { it.isNotBlank() } ?: getActiveUpscaleModelId()
        val candidate = catalogById[candidateId]
        if (candidate != null && candidate.kind == AiModelKind.UPSCALE && isModelInstalled(candidate.id)) {
            return candidate
        }
        return CATALOG.firstOrNull { it.kind == AiModelKind.UPSCALE && isModelInstalled(it.id) }
    }

    private fun cacheFileFor(
        spec: AiModelSpec,
        mode: AiUpscaleMode,
        mangaId: Int,
        chapterId: Int,
        pageIndex: Int,
    ): File {
        val effectiveMode = if (spec.supportsModes) mode.apiValue else "default"
        return File(upscaleCacheRootDir(), "${spec.id}/$effectiveMode/$mangaId/$chapterId/$pageIndex.webp")
    }

    private fun jobKeyFor(
        spec: AiModelSpec,
        mode: AiUpscaleMode,
        mangaId: Int,
        chapterId: Int,
        pageIndex: Int,
    ): String {
        val effectiveMode = if (spec.supportsModes) mode.apiValue else "default"
        return "${spec.id}:$effectiveMode:$mangaId:$chapterId:$pageIndex"
    }

    suspend fun prewarmUpscaleBatch(
        mangaId: Int,
        chapterId: Int,
        pageIndices: List<Int>,
        mode: AiUpscaleMode,
        modelId: String? = null,
        fetchRawPage: suspend (Int) -> Pair<InputStream, String>,
    ): Int {
        val spec = resolveActiveUpscaleSpec(modelId) ?: return 0
        // Warm DirectML ONNX upscalers already have zero process-spawn overhead; batching only applies to CLI Vulkan engines.
        if (spec.runtime != AiModelRuntime.VULKAN_NATIVE) return 0
        // Heavy 4x models must never batch multiple pages concurrently to avoid VRAM exhaustion and UI freezes.
        if (spec.scaleFactor >= 4) return 0
        val exe = spec.executableBaseName?.let { findExecutable(modelRootDir(spec), it) } ?: return 0
        val uniquePages = pageIndices.distinct().take(MAX_BATCH_SIZE)
        if (uniquePages.isEmpty()) return 0
        val expectedGen = cancelGeneration.get()

        val claimedJobs = mutableMapOf<Int, Pair<String, CompletableDeferred<Pair<ByteArray, String>?>>>()
        var alreadyReady = 0

        for (pageIndex in uniquePages) {
            val key = jobKeyFor(spec, mode, mangaId, chapterId, pageIndex)
            if (getRamCached(key) != null) {
                alreadyReady += 1
                continue
            }
            val deferred = CompletableDeferred<Pair<ByteArray, String>?>()
            if (inFlightJobs.putIfAbsent(key, deferred) == null) {
                claimedJobs[pageIndex] = key to deferred
            }
        }

        if (claimedJobs.isEmpty()) return alreadyReady

        val workDir = File(applicationDirs.tempRoot, "upscale-batch-${UUID.randomUUID()}")
        val inDir = File(workDir, "in")
        val outDir = File(workDir, "out")
        var processedCount = alreadyReady

        try {
            withContext(Dispatchers.IO) {
                inDir.mkdirs()
                outDir.mkdirs()

                val pagesToRun = mutableListOf<Int>()
                var maxHeight = 0
                var batchPixels = 0L

                fun releaseClaim(pageIndex: Int) {
                    val claimed = claimedJobs.remove(pageIndex) ?: return
                    inFlightJobs.remove(claimed.first, claimed.second)
                    if (!claimed.second.isCompleted) {
                        claimed.second.complete(null)
                    }
                }

                for ((pageIndex, _) in claimedJobs.toList()) {
                    val raw = runCatching { fetchRawPage(pageIndex) }.getOrNull()
                    if (raw == null) {
                        releaseClaim(pageIndex)
                        continue
                    }
                    val (stream, mime) = raw
                    val ext =
                        when {
                            mime.contains("png") -> "png"
                            mime.contains("webp") -> "webp"
                            else -> "jpg"
                        }
                    val inFile = File(inDir, "$pageIndex.$ext")
                    stream.use { input ->
                        inFile.outputStream().buffered().use { output -> input.copyTo(output) }
                    }
                    val dims = readImageDimensions(inFile)
                    val pagePixels = if (dims != null) dims.first.toLong() * dims.second.toLong() else 1_500_000L
                    val tooTallForBatch =
                        dims != null &&
                            (dims.second > MAX_BATCH_STRIP_HEIGHT || pagePixels > MAX_BATCH_MEGAPIXELS)
                    val exceedsBatchBudget = pagesToRun.size >= 2 && (batchPixels + pagePixels) > MAX_BATCH_TOTAL_MEGAPIXELS
                    if ((dims != null && dims.first >= SKIP_WIDTH_THRESHOLD) || tooTallForBatch || exceedsBatchBudget) {
                        inFile.delete()
                        releaseClaim(pageIndex)
                        continue
                    }
                    if (dims != null && dims.second > maxHeight) {
                        maxHeight = dims.second
                    }
                    batchPixels += pagePixels
                    pagesToRun.add(pageIndex)
                }

                if (pagesToRun.isEmpty()) return@withContext

                val tileSize = if (maxHeight > TALL_STRIP_HEIGHT_THRESHOLD) 400 else 0
                gpuSemaphore.withPermit {
                    if (cancelGeneration.get() != expectedGen) {
                        return@withPermit
                    }
                    val res =
                        executeVulkanProcess(
                            spec = spec,
                            exe = exe,
                            inputPath = inDir,
                            outputPath = outDir,
                            mode = mode,
                            tileSize = tileSize,
                            isBatch = true,
                            expectedGen = expectedGen,
                            outputFormat = "jpg",
                        )
                    if (!res.ok && !res.cancelled) {
                        logger.warn {
                            "AI batch upscale failed for ${spec.id} ($mangaId/$chapterId) timedOut=${res.timedOut} cancelled=${res.cancelled}: ${res.outputLines.takeLast(3).joinToString(" | ")}"
                        }
                    }
                    for (pageIndex in pagesToRun) {
                        val produced =
                            File(outDir, "$pageIndex.jpg").takeIf { it.isFile && it.length() > 0L }
                                ?: File(outDir, "$pageIndex.jpeg").takeIf { it.isFile && it.length() > 0L }
                                ?: File(outDir, "$pageIndex.webp").takeIf { it.isFile && it.length() > 0L }
                                ?: outDir
                                    .listFiles()
                                    .orEmpty()
                                    .firstOrNull { it.nameWithoutExtension == pageIndex.toString() && it.length() > 0L }
                        val claimed = claimedJobs[pageIndex]
                        if (produced != null && claimed != null) {
                            val bytes = produced.readBytes()
                            val outMime = if (produced.extension.equals("webp", ignoreCase = true)) "image/webp" else "image/jpeg"
                            putRamCached(claimed.first, bytes, outMime)
                            claimed.second.complete(bytes to outMime)
                            processedCount += 1
                        } else if (claimed != null) {
                            inFlightJobs.remove(claimed.first, claimed.second)
                            claimed.second.complete(null)
                        }
                    }
                }
            }
        } catch (e: Exception) {
            logger.warn(e) { "AI batch upscale error for $mangaId/$chapterId" }
        } finally {
            claimedJobs.values.forEach { (key, deferred) ->
                if (!deferred.isCompleted) {
                    deferred.complete(null)
                }
                inFlightJobs.remove(key, deferred)
            }
            runCatching { workDir.deleteRecursively() }
        }

        return processedCount
    }

    suspend fun upscalePageStream(
        mangaId: Int,
        chapterId: Int,
        pageIndex: Int,
        mode: AiUpscaleMode,
        sourceStream: InputStream,
        sourceMime: String,
        modelId: String? = null,
    ): AiUpscalePageResult {
        val spec = resolveActiveUpscaleSpec(modelId) ?: return AiUpscalePageResult(sourceStream, sourceMime, "skipped")
        val exe =
            spec.executableBaseName?.let { findExecutable(modelRootDir(spec), it) }
                ?: return AiUpscalePageResult(sourceStream, sourceMime, "skipped")
        val jobKey = jobKeyFor(spec, mode, mangaId, chapterId, pageIndex)

        getRamCached(jobKey)?.let { (cachedBytes, cachedMime) ->
            sourceStream.close()
            return AiUpscalePageResult(cachedBytes.inputStream(), cachedMime, "applied")
        }

        val expectedGen = cancelGeneration.get()
        var claimedDeferred: CompletableDeferred<Pair<ByteArray, String>?>? = null
        for (attempt in 0 until 2) {
            val existingDeferred = inFlightJobs[jobKey]
            if (existingDeferred != null) {
                val existingResult = runCatching { existingDeferred.await() }.getOrNull()
                if (existingResult != null && existingResult.first.isNotEmpty()) {
                    sourceStream.close()
                    return AiUpscalePageResult(existingResult.first.inputStream(), existingResult.second, "applied")
                }
                if (cancelGeneration.get() != expectedGen) {
                    return AiUpscalePageResult(sourceStream, sourceMime, "failed")
                }
                getRamCached(jobKey)?.let { (cachedBytes, cachedMime) ->
                    sourceStream.close()
                    return AiUpscalePageResult(cachedBytes.inputStream(), cachedMime, "applied")
                }
                inFlightJobs.remove(jobKey, existingDeferred)
            }

            val candidate = CompletableDeferred<Pair<ByteArray, String>?>()
            if (inFlightJobs.putIfAbsent(jobKey, candidate) == null) {
                claimedDeferred = candidate
                break
            }
        }
        val deferred = claimedDeferred ?: return AiUpscalePageResult(sourceStream, sourceMime, "failed")

        val workDir = File(applicationDirs.tempRoot, "upscale-work-${UUID.randomUUID()}")
        var skipReason = false
        try {
            val ext =
                when {
                    sourceMime.contains("png") -> "png"
                    sourceMime.contains("webp") -> "webp"
                    else -> "jpg"
                }
            val inputFile = File(workDir, "in.$ext")
            val outDir = File(workDir, "out")

            val resultPair =
                withContext(Dispatchers.IO) {
                    workDir.mkdirs()
                    outDir.mkdirs()
                    sourceStream.use { input ->
                        inputFile.outputStream().buffered().use { output ->
                            input.copyTo(output)
                        }
                    }

                    val dims = readImageDimensions(inputFile)
                    if (dims != null) {
                        if (dims.first >= SKIP_WIDTH_THRESHOLD) {
                            skipReason = true
                            return@withContext null
                        }
                        if (spec.scaleFactor >= 4 && (dims.first >= SKIP_4X_WIDTH_THRESHOLD || dims.second >= SKIP_4X_HEIGHT_THRESHOLD)) {
                            skipReason = true
                            return@withContext null
                        }
                    }

                    // Fast JPEG (q=90) avoids slow single-threaded CPU WebP encoding and bypasses WebP's 16,383px limit.
                    val outFormat = "jpg"
                    val outMime = "image/jpeg"
                    val outputTmp = File(outDir, "out.$outFormat")

                    val megapixels = if (dims != null) (dims.first.toDouble() * dims.second.toDouble()) / 1_000_000.0 else 1.5
                    val dynamicOverloadMs =
                        (SINGLE_PAGE_OVERLOAD_MS + ((megapixels - 2.0).coerceAtLeast(0.0) * 1_600.0).toLong())
                            .coerceIn(SINGLE_PAGE_OVERLOAD_MS, 38_000L)
                    val dynamicProcessTimeoutMs = dynamicOverloadMs + 6_000L

                    val tileSize =
                        when {
                            spec.scaleFactor >= 4 && dims != null && (dims.second > 2000 || dims.first > 1000) -> 128
                            spec.scaleFactor >= 4 -> 200
                            dims != null && (dims.second > TALL_STRIP_HEIGHT_THRESHOLD || dims.first > 1600) -> 400
                            else -> 0
                        }

                    val permitsNeeded = if (spec.scaleFactor >= 4) MAX_CONCURRENT_GPU_JOBS else 1
                    withGpuPermits(permitsNeeded) {
                        if (cancelGeneration.get() != expectedGen) {
                            return@withGpuPermits null
                        }
                        getRamCached(jobKey)?.let { hit ->
                            return@withGpuPermits hit
                        }
                        val res =
                            executeVulkanProcess(
                                spec = spec,
                                exe = exe,
                                inputPath = inputFile,
                                outputPath = outputTmp,
                                mode = mode,
                                tileSize = tileSize,
                                expectedGen = expectedGen,
                                outputFormat = outFormat,
                                customTimeoutMs = dynamicProcessTimeoutMs,
                            )
                        if (res.cancelled) {
                            return@withGpuPermits null
                        }
                        if (res.timedOut || res.elapsedMs >= dynamicOverloadMs) {
                            logger.warn {
                                "AI GPU overload triggered for ${spec.id} ($jobKey): elapsed=${res.elapsedMs}ms limit=${dynamicOverloadMs}ms timedOut=${res.timedOut}"
                            }
                            cancelActiveJobs(includeColorize = false)
                            throw AiOverloadException(spec.id, spec.name, res.elapsedMs)
                        }
                        if (res.elapsedMs >= SLOW_PAGE_WARN_MS && megapixels <= 4.0) {
                            if (consecutiveSlowPages.incrementAndGet() >= 2) {
                                logger.warn {
                                    "AI GPU consecutive slow overload for ${spec.id} ($jobKey): elapsed=${res.elapsedMs}ms"
                                }
                                cancelActiveJobs(includeColorize = false)
                                throw AiOverloadException(spec.id, spec.name, res.elapsedMs)
                            }
                        } else {
                            consecutiveSlowPages.set(0)
                        }
                        if (!res.ok) {
                            logger.warn { "AI upscale failed for $jobKey: ${res.outputLines.takeLast(3).joinToString(" | ")}" }
                            return@withGpuPermits null
                        }
                        val bytes = outputTmp.readBytes()
                        putRamCached(jobKey, bytes, outMime)
                        bytes to outMime
                    }
                }

            inFlightJobs.remove(jobKey, deferred)
            deferred.complete(resultPair)

            if (resultPair != null && resultPair.first.isNotEmpty()) {
                return AiUpscalePageResult(resultPair.first.inputStream(), resultPair.second, "applied")
            }
            val originalBytes = withContext(Dispatchers.IO) { inputFile.readBytes() }
            return AiUpscalePageResult(originalBytes.inputStream(), sourceMime, if (skipReason) "skipped" else "failed")
        } catch (overload: AiOverloadException) {
            inFlightJobs.remove(jobKey, deferred)
            deferred.complete(null)
            throw overload
        } catch (e: Exception) {
            inFlightJobs.remove(jobKey, deferred)
            deferred.complete(null)
            logger.warn(e) { "AI upscale error for $jobKey, falling back to original image" }
            val fallbackFile =
                File(workDir, "in.jpg").takeIf { it.isFile }
                    ?: File(workDir, "in.png").takeIf { it.isFile }
                    ?: File(workDir, "in.webp").takeIf { it.isFile }
            if (fallbackFile != null) {
                val bytes = runCatching { fallbackFile.readBytes() }.getOrNull()
                if (bytes != null) {
                    return AiUpscalePageResult(bytes.inputStream().buffered(), sourceMime, "failed")
                }
            }
            return AiUpscalePageResult(sourceStream, sourceMime, "failed")
        } finally {
            inFlightJobs.remove(jobKey, deferred)
            runCatching { workDir.deleteRecursively() }
        }
    }
}
