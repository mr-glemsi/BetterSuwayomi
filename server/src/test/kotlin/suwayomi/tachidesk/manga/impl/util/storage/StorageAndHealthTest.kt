package suwayomi.tachidesk.manga.impl.util.storage

/*
 * Copyright (C) Contributors to the Suwayomi project
 *
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/. */

import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.koin.core.context.startKoin
import org.koin.core.context.stopKoin
import org.koin.dsl.module
import suwayomi.tachidesk.manga.impl.LibraryHealthService
import suwayomi.tachidesk.server.ApplicationDirs
import java.awt.Color
import java.awt.image.BufferedImage
import java.io.File
import java.nio.file.Path

class StorageAndHealthTest {
    @Test
    fun `bounded memory page cache evicts least recently used entries within byte budget`() {
        val cache = StorageManager.BoundedMemoryPageCache(maxBytes = 100, maxSingleEntryBytes = 60)

        assertTrue(cache.put("1:1:0", ByteArray(40), "image/jpeg"))
        assertTrue(cache.put("1:1:1", ByteArray(40), "image/jpeg"))
        // Touch 1:1:0 so 1:1:1 becomes LRU
        assertNotNull(cache.get("1:1:0"))
        // Adding 40 bytes should evict 1:1:1, keeping 1:1:0 and 1:1:2 (80 bytes total)
        assertTrue(cache.put("1:1:2", ByteArray(40), "image/png"))

        assertNotNull(cache.get("1:1:0"))
        assertNull(cache.get("1:1:1"))
        assertNotNull(cache.get("1:1:2"))
        assertEquals(80L to 2, cache.stats())

        // Oversized single entry is skipped safely
        assertFalse(cache.put("1:1:3", ByteArray(70), "image/png"))

        cache.invalidatePrefix("1:1:")
        assertEquals(0L to 0, cache.stats())
    }

    @Test
    fun `disk LRU cleanup respects protected download folders, recent writes, age, and size limits`(
        @TempDir tempDir: Path,
    ) {
        val root = tempDir.toFile()
        val now = 1_750_000_000_000L

        fun createChapterDir(
            rel: String,
            bytes: Int,
            ageMs: Long,
        ): File {
            val dir = File(root, rel).apply { mkdirs() }
            val file = File(dir, "001.jpg").apply { writeBytes(ByteArray(bytes)) }
            file.setLastModified(now - ageMs)
            dir.setLastModified(now - ageMs)
            return dir
        }

        val expiredDir = createChapterDir("src/mangaA/ch1", bytes = 50, ageMs = 10L * 24 * 60 * 60 * 1000)
        val oldestActiveDir = createChapterDir("src/mangaA/ch2", bytes = 50, ageMs = 3L * 24 * 60 * 60 * 1000)
        val protectedDir = createChapterDir("src/mangaA/ch3", bytes = 50, ageMs = 20L * 24 * 60 * 60 * 1000)
        val recentDir = createChapterDir("src/mangaB/ch1", bytes = 50, ageMs = 60_000L)
        val keepDir = createChapterDir("src/mangaB/ch2", bytes = 50, ageMs = 2L * 24 * 60 * 60 * 1000)

        val result =
            StorageManager.cleanupDirectoryLru(
                rootDir = root,
                maxSizeBytes = 160L,
                maxAgeMs = 7L * 24 * 60 * 60 * 1000,
                protectedCanonicalPaths = setOf(protectedDir.canonicalPath),
                recentProtectMs = 10L * 60 * 1000,
                nowMs = now,
            )

        // expiredDir (age > 7d) + oldestActiveDir (evicted to bring remaining 200B down to 150B <= 160B)
        assertFalse(expiredDir.exists())
        assertFalse(oldestActiveDir.exists())
        assertTrue(protectedDir.exists())
        assertTrue(recentDir.exists())
        assertTrue(keepDir.exists())
        assertEquals(100L, result.freedBytes)
        assertEquals(2, result.deletedFiles)
        assertEquals(2, result.deletedDirectories)
    }

    @Test
    fun `library health title normalization groups matching titles across punctuation and tags`() {
        assertEquals(
            LibraryHealthService.normalizeTitleForGrouping("Solo Leveling (Official)"),
            LibraryHealthService.normalizeTitleForGrouping("The Solo-Leveling! [Color]"),
        )
        assertEquals(
            LibraryHealthService.normalizeTitleForGrouping("Omniscient Reader's Viewpoint"),
            LibraryHealthService.normalizeTitleForGrouping("Omniscient Readers Viewpoint"),
        )
    }

    @Test
    fun `ai upscale parses gpu name, classifies tiers, and maps 3 quality modes`() {
        val gpu =
            AiUpscaleService.parseGpuName(
                listOf(
                    "[0 NVIDIA GeForce RTX 4060 Laptop GPU]  queueC=2[8]  queueG=0[16]  queueT=1[2]",
                    "[0 NVIDIA GeForce RTX 4060 Laptop GPU]  fp16-p/s/a=1/1/1",
                ),
            )
        assertEquals("NVIDIA GeForce RTX 4060 Laptop GPU", gpu)
        assertEquals(AiUpscaleTier.EXCELLENT to true, AiUpscaleService.classifyBenchmark(gpu, 650, true))
        assertEquals(AiUpscaleTier.GOOD to true, AiUpscaleService.classifyBenchmark(gpu, 2800, true))
        assertEquals(AiUpscaleTier.SLOW to true, AiUpscaleService.classifyBenchmark(gpu, 6500, true))
        assertEquals(AiUpscaleTier.UNSUPPORTED to false, AiUpscaleService.classifyBenchmark("llvmpipe", 500, true))
        assertEquals(AiUpscaleTier.UNSUPPORTED to false, AiUpscaleService.classifyBenchmark(gpu, 500, false))

        assertEquals(AiUpscaleMode.CONSERVATIVE, AiUpscaleMode.fromApiValue("conservative"))
        assertEquals(AiUpscaleMode.BALANCED, AiUpscaleMode.fromApiValue("balanced"))
        assertEquals(AiUpscaleMode.AGGRESSIVE, AiUpscaleMode.fromApiValue("aggressive"))
        assertNull(AiUpscaleMode.fromApiValue("unknown"))
    }

    @Test
    fun `ai catalog exposes 5 upscale and 5 colorize models with hardware compatibility classification`() {
        val upscaleModels = AiUpscaleService.CATALOG.filter { it.kind == AiModelKind.UPSCALE }
        val colorizeModels = AiUpscaleService.CATALOG.filter { it.kind == AiModelKind.COLORIZE }
        assertEquals(5, upscaleModels.size)
        assertEquals(5, colorizeModels.size)

        val rtx4060 =
            AiHardwareProfile(
                gpuName = "NVIDIA GeForce RTX 4060 Laptop GPU",
                vramMb = 8188,
                isDiscreteGpu = true,
                isSoftwareRenderer = false,
                cpuCores = 16,
                totalRamMb = 16384,
                platformSupported = true,
                detectedAt = 1L,
            )
        val weakIgpu =
            AiHardwareProfile(
                gpuName = "Intel UHD Graphics 620",
                vramMb = 1024,
                isDiscreteGpu = false,
                isSoftwareRenderer = false,
                cpuCores = 4,
                totalRamMb = 8192,
                platformSupported = true,
                detectedAt = 1L,
            )

        val janaiSpan = AiUpscaleService.findSpec(AiUpscaleService.MODEL_JANAI_V3_SPAN_2X)!!
        val janaiDetail = AiUpscaleService.findSpec(AiUpscaleService.MODEL_JANAI_V3_FDAT_DETAIL_2X)!!
        val int8Color = AiUpscaleService.findSpec(AiUpscaleService.MODEL_MANGA_COLOR_V2_INT8)!!
        val ddColor = AiUpscaleService.findSpec(AiUpscaleService.MODEL_DDCOLOR_TINY)!!
        val colorUnet = AiUpscaleService.findSpec(AiUpscaleService.MODEL_COLORUNET_MANGA_61M)!!
        val mangaLightV6 = AiUpscaleService.findSpec(AiUpscaleService.MODEL_MANGA_LIGHT_V6)!!

        assertEquals(AiUpscaleTier.EXCELLENT to true, AiUpscaleService.classifyModelForHardware(janaiSpan, rtx4060))
        assertEquals(AiUpscaleTier.EXCELLENT to true, AiUpscaleService.classifyModelForHardware(janaiDetail, rtx4060))
        assertEquals(AiUpscaleTier.EXCELLENT to true, AiUpscaleService.classifyModelForHardware(ddColor, rtx4060))
        assertEquals(AiUpscaleTier.EXCELLENT to true, AiUpscaleService.classifyModelForHardware(colorUnet, rtx4060))
        assertEquals(AiUpscaleTier.EXCELLENT to true, AiUpscaleService.classifyModelForHardware(mangaLightV6, rtx4060))

        assertEquals(AiUpscaleTier.UNSUPPORTED to false, AiUpscaleService.classifyModelForHardware(janaiDetail, weakIgpu))
        assertEquals(AiUpscaleTier.SLOW to true, AiUpscaleService.classifyModelForHardware(int8Color, weakIgpu))
    }

    @Test
    fun `ai colorize detects already-colored pages vs grayscale manga and parses strength`() {
        assertEquals(AiColorizeStrength.PASTEL, AiColorizeStrength.fromApiValue("pastel"))
        assertEquals(AiColorizeStrength.BALANCED, AiColorizeStrength.fromApiValue("balanced"))
        assertEquals(AiColorizeStrength.VIVID, AiColorizeStrength.fromApiValue("vivid"))
        assertEquals(AiColorizeStrength.BALANCED, AiColorizeStrength.fromApiValue("true"))
        assertNull(AiColorizeStrength.fromApiValue("invalid"))

        val bwManga = BufferedImage(128, 128, BufferedImage.TYPE_INT_RGB)
        val g1 = bwManga.createGraphics()
        try {
            g1.color = Color(245, 245, 245)
            g1.fillRect(0, 0, 128, 128)
            g1.color = Color(20, 20, 20)
            g1.fillRect(16, 16, 48, 96)
            g1.color = Color(130, 130, 130)
            g1.fillOval(64, 24, 48, 48)
        } finally {
            g1.dispose()
        }
        assertFalse(AiColorizeService.isImageAlreadyColored(bwManga))

        val colorManhwa = BufferedImage(128, 128, BufferedImage.TYPE_INT_RGB)
        val g2 = colorManhwa.createGraphics()
        try {
            g2.color = Color(40, 130, 220)
            g2.fillRect(0, 0, 128, 64)
            g2.color = Color(230, 110, 80)
            g2.fillRect(0, 64, 128, 64)
        } finally {
            g2.dispose()
        }
        assertTrue(AiColorizeService.isImageAlreadyColored(colorManhwa))
    }

    @Test
    fun `live directml onnx colorize smoke test when explicitly enabled`() {
        val dataRoot =
            System.getProperty("betterSuwayomi.liveAiDataRoot")
                ?: System.getenv("BETTER_SUWAYOMI_LIVE_AI_ROOT")
                ?: return
        val rootDir = File(dataRoot)
        if (!rootDir.isDirectory) return

        stopKoin()
        startKoin {
            modules(
                module {
                    single { ApplicationDirs(dataRoot = rootDir.absolutePath, tempRoot = File(rootDir, "tmp").absolutePath) }
                },
            )
        }
        try {
            val models =
                listOf(
                    AiUpscaleService.MODEL_MANGA_LIGHT_V6,
                    AiUpscaleService.MODEL_COLORUNET_MANGA_61M,
                    AiUpscaleService.MODEL_MANGA_COLOR_V2_FP16,
                    AiUpscaleService.MODEL_MANGA_COLOR_V2_INT8,
                    AiUpscaleService.MODEL_DDCOLOR_TINY,
                )
            var testedAny = false
            for (modelId in models) {
                val modelDir = File(rootDir, "bin/ai-models/$modelId")
                if (!modelDir.isDirectory) continue
                testedAny = true
                val (elapsedMs, provider) = runBlocking { AiColorizeService.benchmarkModel(modelId) }
                println("LIVE_AI_COLORIZE_SMOKE model=$modelId provider=$provider elapsedMs=$elapsedMs")
                assertTrue(elapsedMs > 0, "Expected positive elapsedMs for $modelId")
                if (modelId != AiUpscaleService.MODEL_MANGA_COLOR_V2_INT8) {
                    assertTrue(
                        provider.contains("DirectML", ignoreCase = true) || provider.contains("CoreML", ignoreCase = true),
                        "Expected GPU execution provider for $modelId, got: $provider",
                    )
                }
            }
            assertTrue(testedAny, "No installed colorize models found under $dataRoot/bin/ai-models")

            // Verify Upscale end-to-end on both normal (648x1229) and mega-tall (>16383px 2x) webtoon strips
            val cacheDir = File(System.getProperty("java.io.tmpdir"))
            val sampleNormal =
                cacheDir
                    .listFiles()
                    .orEmpty()
                    .firstOrNull { it.name.startsWith("BetterSuwayomi-") }
                    ?.let { File(it, "manga-cache/ToonTop (EN)/My Aunt Uncensored/Chapter 1/001.webp") }
                    ?.takeIf { it.isFile }
            if (sampleNormal != null) {
                val upNormal =
                    runBlocking {
                        AiUpscaleService.upscalePageStream(
                            mangaId = 999901,
                            chapterId = 999901,
                            pageIndex = 0,
                            mode = AiUpscaleMode.BALANCED,
                            sourceStream = sampleNormal.inputStream(),
                            sourceMime = "image/webp",
                            modelId = AiUpscaleService.MODEL_JANAI_V3_FDAT_DENOISE_2X,
                        )
                    }
                val bytes = upNormal.stream.use { it.readBytes() }
                println("LIVE_AI_UPSCALE_NORMAL status=${upNormal.status} mime=${upNormal.mime} origBytes=${sampleNormal.length()} outBytes=${bytes.size}")
                assertEquals("applied", upNormal.status)
                assertTrue(bytes.size > sampleNormal.length(), "Expected upscaled bytes > original")
            }

            val sampleTall =
                cacheDir
                    .listFiles()
                    .orEmpty()
                    .firstOrNull { it.name.startsWith("BetterSuwayomi-") }
                    ?.let { File(it, "manga-cache/ToonTop (EN)/My Aunt Uncensored/Chapter 33/001.webp") }
                    ?.takeIf { it.isFile }
            if (sampleTall != null) {
                val upTall =
                    runBlocking {
                        AiUpscaleService.upscalePageStream(
                            mangaId = 999902,
                            chapterId = 999902,
                            pageIndex = 0,
                            mode = AiUpscaleMode.BALANCED,
                            sourceStream = sampleTall.inputStream(),
                            sourceMime = "image/webp",
                            modelId = AiUpscaleService.MODEL_JANAI_V3_SPAN_2X,
                        )
                    }
                val bytes = upTall.stream.use { it.readBytes() }
                println("LIVE_AI_UPSCALE_TALL status=${upTall.status} mime=${upTall.mime} origBytes=${sampleTall.length()} outBytes=${bytes.size}")
                assertEquals("applied", upTall.status)
                assertEquals("image/jpeg", upTall.mime)
                assertTrue(bytes.size > sampleTall.length(), "Expected upscaled tall strip bytes > original")
            }

            // Benchmark tuned Waifu2x CUnet 2x (10-page batch + fast JPG) live on RTX 4060
            val ch1Dir = sampleNormal?.parentFile
            if (ch1Dir != null && ch1Dir.isDirectory) {
                val pages = ch1Dir.listFiles { f -> f.isFile && f.extension == "webp" }?.sortedBy { it.name }?.take(10).orEmpty()
                if (pages.size >= 4) {
                    val t0 = System.nanoTime()
                    val count =
                        runBlocking {
                            AiUpscaleService.prewarmUpscaleBatch(
                                mangaId = 999904,
                                chapterId = 999904,
                                pageIndices = pages.indices.toList(),
                                mode = AiUpscaleMode.BALANCED,
                                modelId = AiUpscaleService.MODEL_WAIFU2X_CUNET_2X,
                            ) { idx ->
                                pages[idx].inputStream() to "image/webp"
                            }
                        }
                    val totalMs = (System.nanoTime() - t0) / 1_000_000L
                    println("LIVE_AI_WAIFU2X_BATCH pages=$count/${pages.size} totalMs=$totalMs msPerPage=${totalMs / count.coerceAtLeast(1)}")
                    assertEquals(pages.size, count)
                }
            }
        } finally {
            stopKoin()
        }
    }

    @Test
    fun `readImageDimensionsFromHeader parses JPEG and PNG dimensions without ImageIO`(
        @TempDir tempDir: Path,
    ) {
        val img = BufferedImage(720, 1280, BufferedImage.TYPE_INT_RGB)
        val jpgFile = tempDir.resolve("sample.jpg").toFile()
        val pngFile = tempDir.resolve("sample.png").toFile()
        javax.imageio.ImageIO.write(img, "jpg", jpgFile)
        javax.imageio.ImageIO.write(img, "png", pngFile)

        assertEquals(720 to 1280, AiUpscaleService.readImageDimensionsFromHeader(jpgFile))
        assertEquals(720 to 1280, AiUpscaleService.readImageDimensionsFromHeader(pngFile))
    }
}
