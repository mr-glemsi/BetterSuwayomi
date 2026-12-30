package suwayomi.tachidesk.manga.impl.util.translation

/*
 * Copyright (C) Contributors to the Suwayomi project
 *
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/. */

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtSession
import eu.kanade.tachiyomi.network.NetworkHelper
import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import okhttp3.Request
import suwayomi.tachidesk.manga.impl.util.storage.OnnxRuntimeHost
import suwayomi.tachidesk.server.ApplicationDirs
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get
import java.awt.Color
import java.awt.RenderingHints
import java.awt.image.BufferedImage
import java.awt.image.DataBufferInt
import java.io.File
import java.nio.FloatBuffer
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sin

/**
 * Local ONNX PP-OCRv4 line recognizer used to turn detected speech bubbles into
 * selectable, line-aligned HTML text layers compatible with browser translate extensions.
 */
object LocalOcrService {
    private val logger = KotlinLogging.logger {}
    private val applicationDirs: ApplicationDirs by lazy { Injekt.get() }
    private val networkHelper: NetworkHelper by lazy { Injekt.get() }

    const val MODEL_PP_OCR_EN = "pp-ocr-en"
    const val MODEL_PP_OCR_LATIN = "pp-ocr-latin"
    const val MODEL_PP_OCR_KO = "pp-ocr-rec"
    const val MODEL_PP_OCR_MULTI = "pp-ocr-v5-multi"
    private val BYTE_TO_NORM_FLOAT = FloatArray(256) { (it / 127.5f) - 1.0f }

    private data class OcrModelSpec(
        val id: String,
        val name: String,
        val description: String,
        val required: Boolean,
        val expectedSizeBytes: Long,
        val minValidSizeBytes: Long,
        val files: List<Pair<String, String>>,
    )

    private val specs =
        listOf(
            OcrModelSpec(
                id = MODEL_PP_OCR_EN,
                name = "PP-OCRv5 English (Recommended)",
                description = "Fast, high-accuracy PP-OCRv5 English comic & webtoon recognizer (~7.8 MB).",
                required = false,
                expectedSizeBytes = 7_840_000L,
                minValidSizeBytes = 2_000_000L,
                files =
                    listOf(
                        "rec.onnx" to "https://huggingface.co/monkt/paddleocr-onnx/resolve/main/languages/english/rec.onnx",
                        "dict.txt" to "https://huggingface.co/monkt/paddleocr-onnx/resolve/main/languages/english/dict.txt",
                    ),
            ),
            OcrModelSpec(
                id = MODEL_PP_OCR_LATIN,
                name = "PP-OCRv5 Latin (TR / ES / FR / DE / PT)",
                description = "Multilingual PP-OCRv5 Latin-script recognizer with diacritics (~7.9 MB).",
                required = false,
                expectedSizeBytes = 7_870_000L,
                minValidSizeBytes = 2_000_000L,
                files =
                    listOf(
                        "rec.onnx" to "https://huggingface.co/monkt/paddleocr-onnx/resolve/main/languages/latin/rec.onnx",
                        "dict.txt" to "https://huggingface.co/monkt/paddleocr-onnx/resolve/main/languages/latin/dict.txt",
                    ),
            ),
            OcrModelSpec(
                id = MODEL_PP_OCR_KO,
                name = "PP-OCRv5 Korean (KO / EN)",
                description = "PP-OCRv5 Korean and English manhwa text recognizer (~13.4 MB).",
                required = false,
                expectedSizeBytes = 13_450_000L,
                minValidSizeBytes = 2_000_000L,
                files =
                    listOf(
                        "rec.onnx" to "https://huggingface.co/monkt/paddleocr-onnx/resolve/main/languages/korean/rec.onnx",
                        "dict.txt" to "https://huggingface.co/monkt/paddleocr-onnx/resolve/main/languages/korean/dict.txt",
                    ),
            ),
            OcrModelSpec(
                id = MODEL_PP_OCR_MULTI,
                name = "PP-OCRv5 Multilingual (EN / JA / ZH)",
                description = "Full PP-OCRv5 multilingual recognizer covering English, Japanese, and Chinese (~84 MB).",
                required = false,
                expectedSizeBytes = 84_550_000L,
                minValidSizeBytes = 20_000_000L,
                files =
                    listOf(
                        "rec.onnx" to "https://huggingface.co/monkt/paddleocr-onnx/resolve/main/languages/chinese/rec.onnx",
                        "dict.txt" to "https://huggingface.co/monkt/paddleocr-onnx/resolve/main/languages/chinese/dict.txt",
                    ),
            ),
        )

    private data class LoadedModel(
        val session: OrtSession,
        val dict: List<String>,
    )

    internal data class LineSlice(
        val image: BufferedImage,
        /** Normalized [0..1] box relative to the full page image. */
        val x: Float,
        val y: Float,
        val width: Float,
        val height: Float,
        /** Deskewed local pixel rectangle relative to the crop center (used for exact post-OCR rotated recentering). */
        val localX: Float = 0f,
        val localY: Float = 0f,
        val localW: Float = 0f,
        val localH: Float = 0f,
    )

    internal data class BubbleSlicePlan(
        val bubbleId: Int,
        val slices: List<LineSlice>,
        val angleDeg: Float,
        val cropCenterX: Float,
        val cropCenterY: Float,
        val expandedX: Float = 0f,
        val expandedY: Float = 0f,
        val expandedW: Float = 0f,
        val expandedH: Float = 0f,
    )

    private data class SkewEstimate(
        val angleDeg: Float,
        val bestScore: Float,
        val zeroScore: Float,
    )

    private val downloadMutex = Mutex()
    private val sessionMutex = Mutex()
    private val loadedModels = ConcurrentHashMap<String, LoadedModel>()
    private val downloadingMap = ConcurrentHashMap<String, AtomicBoolean>()
    private val progressMap = ConcurrentHashMap<String, AtomicInteger>()
    private val errorMap = ConcurrentHashMap<String, String>()

    fun supportsModelId(modelId: String): Boolean = specs.any { it.id == modelId }

    private fun modelDir(modelId: String): File = File(applicationDirs.dataRoot, "bin/ai-models/$modelId")

    fun isModelInstalled(modelId: String): Boolean {
        val spec = specs.firstOrNull { it.id == modelId } ?: return false
        val dir = modelDir(modelId)
        val mainFile = File(dir, spec.files.first().first)
        return mainFile.isFile && mainFile.length() >= spec.minValidSizeBytes
    }

    /**
     * Picks the best installed OCR model for [ocrLang] (`en`, `latin`, `ko`, `auto`).
     * Falls back to any other installed PP-OCR model so users aren't blocked after installing one pack.
     */
    internal fun resolveModelId(
        ocrLang: String,
        isInstalled: (String) -> Boolean = ::isModelInstalled,
    ): String? {
        val preferredOrder =
            when (ocrLang.lowercase().trim()) {
                "en", "eng", "english" -> listOf(MODEL_PP_OCR_EN, MODEL_PP_OCR_MULTI, MODEL_PP_OCR_LATIN, MODEL_PP_OCR_KO)
                "latin", "tr", "es", "fr", "de", "pt", "it" -> listOf(MODEL_PP_OCR_LATIN, MODEL_PP_OCR_EN, MODEL_PP_OCR_MULTI, MODEL_PP_OCR_KO)
                "ko", "kor", "korean" -> listOf(MODEL_PP_OCR_KO, MODEL_PP_OCR_MULTI, MODEL_PP_OCR_EN, MODEL_PP_OCR_LATIN)
                "ja", "jp", "zh", "multi" -> listOf(MODEL_PP_OCR_MULTI, MODEL_PP_OCR_EN, MODEL_PP_OCR_KO, MODEL_PP_OCR_LATIN)
                else -> listOf(MODEL_PP_OCR_EN, MODEL_PP_OCR_MULTI, MODEL_PP_OCR_LATIN, MODEL_PP_OCR_KO)
            }
        return preferredOrder.firstOrNull(isInstalled)
    }

    fun getModelStatuses(): List<OcrModelStatus> =
        specs.map { spec ->
            val dir = modelDir(spec.id)
            val installed = isModelInstalled(spec.id)
            val totalSize =
                if (dir.isDirectory) {
                    spec.files.sumOf { (name, _) -> File(dir, name).takeIf { it.isFile }?.length() ?: 0L }
                } else {
                    0L
                }
            OcrModelStatus(
                id = spec.id,
                name = spec.name,
                description = spec.description,
                required = spec.required,
                installed = installed,
                downloading = downloadingMap[spec.id]?.get() ?: false,
                downloadProgress = if (installed) 100 else (progressMap[spec.id]?.get() ?: 0),
                sizeBytes = totalSize,
                expectedSizeBytes = spec.expectedSizeBytes,
                executionProvider = OnnxRuntimeHost.getActiveExecutionProvider(),
                lastError = errorMap[spec.id],
            )
        }

    suspend fun downloadModel(modelId: String): OcrModelStatus {
        val spec = specs.firstOrNull { it.id == modelId } ?: throw IllegalArgumentException("Unknown OCR model: $modelId")
        if (isModelInstalled(modelId)) return getModelStatuses().first { it.id == modelId }

        return downloadMutex.withLock {
            if (isModelInstalled(modelId)) return@withLock getModelStatuses().first { it.id == modelId }
            val dlFlag = downloadingMap.computeIfAbsent(modelId) { AtomicBoolean(false) }
            val prog = progressMap.computeIfAbsent(modelId) { AtomicInteger(0) }
            dlFlag.set(true)
            prog.set(0)
            errorMap.remove(modelId)
            try {
                withContext(Dispatchers.IO) {
                    val dir = modelDir(modelId)
                    dir.mkdirs()
                    val fileCount = spec.files.size
                    spec.files.forEachIndexed { idx, (fileName, url) ->
                        val target = File(dir, fileName)
                        val staging = File(dir, "$fileName.tmp")
                        try {
                            val req = Request.Builder().url(url).build()
                            networkHelper.client.newCall(req).execute().use { resp ->
                                if (!resp.isSuccessful) {
                                    throw IllegalStateException("HTTP ${resp.code} downloading $fileName")
                                }
                                val total = resp.body.contentLength().takeIf { it > 0L } ?: (spec.expectedSizeBytes / fileCount)
                                var downloaded = 0L
                                resp.body.byteStream().use { input ->
                                    staging.outputStream().buffered().use { output ->
                                        val buf = ByteArray(64 * 1024)
                                        while (true) {
                                            val n = input.read(buf)
                                            if (n <= 0) break
                                            output.write(buf, 0, n)
                                            downloaded += n
                                            val filePct = ((downloaded * 100L) / total).toInt().coerceIn(0, 99)
                                            val overallPct = ((idx * 100 + filePct) / fileCount).coerceIn(0, 99)
                                            prog.set(overallPct)
                                        }
                                    }
                                }
                            }
                            Files.move(staging.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING)
                        } finally {
                            if (staging.exists()) staging.delete()
                        }
                    }
                    if (!isModelInstalled(modelId)) {
                        throw IllegalStateException("Downloaded OCR model $modelId failed size validation")
                    }
                    prog.set(100)
                }
            } catch (e: Exception) {
                errorMap[modelId] = e.message ?: "Download failed"
                logger.warn(e) { "Failed to download local OCR model $modelId" }
                throw e
            } finally {
                dlFlag.set(false)
            }
            getModelStatuses().first { it.id == modelId }
        }
    }

    suspend fun deleteModel(modelId: String): OcrModelStatus {
        require(supportsModelId(modelId)) { "Unknown OCR model: $modelId" }
        sessionMutex.withLock {
            loadedModels.remove(modelId)?.let { loaded ->
                runCatching { loaded.session.close() }
            }
        }
        withContext(Dispatchers.IO) {
            modelDir(modelId).deleteRecursively()
        }
        progressMap[modelId]?.set(0)
        errorMap.remove(modelId)
        return getModelStatuses().first { it.id == modelId }
    }

    private suspend fun ensureModelLoaded(modelId: String): LoadedModel {
        loadedModels[modelId]?.let { return it }
        return sessionMutex.withLock {
            loadedModels[modelId]?.let { return@withLock it }
            if (!isModelInstalled(modelId)) {
                throw IllegalStateException("OCR model $modelId is not installed.")
            }
            val env = OnnxRuntimeHost.getOrCreateEnv()
            withContext(Dispatchers.IO) {
                val dir = modelDir(modelId)
                val sess = OnnxRuntimeHost.createOrtSession(env, File(dir, "rec.onnx"), preferGpu = true)
                val dictLines =
                    File(dir, "dict.txt")
                        .takeIf { it.isFile }
                        ?.readLines()
                        ?.map { it.trimEnd('\r', '\n') }
                        ?: emptyList()
                // CTC blank token is index 0; dictionary tokens start at index 1; space token appended last
                val fullDict = listOf("") + dictLines + listOf(" ")
                val loaded = LoadedModel(sess, fullDict)
                loadedModels[modelId] = loaded
                loaded
            }
        }
    }

    /**
     * Recognizes text inside each detected bubble, returning line-aligned [OcrBubble]s
     * plus the model ID used.
     */
    suspend fun recognizePageBubbles(
        image: BufferedImage,
        bubbles: List<DetectedBubble>,
        ocrLang: String,
    ): Pair<List<OcrBubble>, String> {
        val modelId =
            resolveModelId(ocrLang)
                ?: throw IllegalStateException(
                    "No local OCR model installed. Download PP-OCRv4 English (or Latin/Korean) in Settings → AI Models & GPU → Text Layer (OCR).",
                )
        if (bubbles.isEmpty()) return emptyList<OcrBubble>() to modelId

        val loaded = ensureModelLoaded(modelId)
        val env = OnnxRuntimeHost.getOrCreateEnv()
        val outBubbles = ArrayList<OcrBubble>(bubbles.size)

        val allPlans = ArrayList<BubbleSlicePlan>(bubbles.size)
        for ((bubbleIdx, bubble) in bubbles.withIndex()) {
            val rawX1 = (bubble.x * image.width).roundToInt().coerceIn(0, image.width - 1)
            val rawY1 = (bubble.y * image.height).roundToInt().coerceIn(0, image.height - 1)
            val rawX2 = ((bubble.x + bubble.width) * image.width).roundToInt().coerceIn(rawX1 + 1, image.width)
            val rawY2 = ((bubble.y + bubble.height) * image.height).roundToInt().coerceIn(rawY1 + 1, image.height)
            // Prevent vertical clip-expansion from intruding into a horizontally overlapping neighboring bubble
            var minAllowedY1 = 0
            var maxAllowedY2 = image.height
            for ((otherIdx, other) in bubbles.withIndex()) {
                if (otherIdx == bubbleIdx) continue
                val ox1 = (other.x * image.width).roundToInt()
                val ox2 = ((other.x + other.width) * image.width).roundToInt()
                val xOverlap = min(rawX2, ox2) - max(rawX1, ox1)
                val minW = min(rawX2 - rawX1, ox2 - ox1).coerceAtLeast(1)
                if (xOverlap < minW * 0.20f) continue
                val oy1 = (other.y * image.height).roundToInt()
                val oy2 = ((other.y + other.height) * image.height).roundToInt()
                if (oy1 < rawY1 && oy2 >= rawY1 - 6) {
                    // Neighbor starts above and already meets/overlaps our top edge: forbid expanding upward into it
                    minAllowedY1 = max(minAllowedY1, rawY1)
                } else if (oy2 <= rawY1 + 6) {
                    minAllowedY1 = max(minAllowedY1, oy2)
                }
                if (oy2 > rawY2 && oy1 <= rawY2 + 6) {
                    // Neighbor ends below and already meets/overlaps our bottom edge: forbid expanding downward into it
                    maxAllowedY2 = min(maxAllowedY2, rawY2)
                } else if (oy1 >= rawY2 - 6) {
                    maxAllowedY2 = min(maxAllowedY2, oy1)
                }
            }
            val expanded =
                expandClippedTextCrop(
                    image = image,
                    x1 = rawX1,
                    y1 = rawY1,
                    x2 = rawX2,
                    y2 = rawY2,
                    isDarkBg = bubble.isDarkBg,
                )
            val x1 = expanded.x1
            val y1 = expanded.y1.coerceAtLeast(minAllowedY1).coerceAtMost(rawY1)
            val x2 = expanded.x2
            val y2 = expanded.y2.coerceAtMost(maxAllowedY2).coerceAtLeast(rawY2)
            val crop = image.getSubimage(x1, y1, x2 - x1, y2 - y1)
            val plan =
                planBubbleSlices(
                    bubbleId = bubble.id,
                    crop = crop,
                    cropOriginX = x1,
                    cropOriginY = y1,
                    pageWidth = image.width,
                    pageHeight = image.height,
                    isDarkBg = bubble.isDarkBg,
                    bgColorHex = bubble.bgColorHex,
                    textColorHex = bubble.textColorHex,
                ).copy(
                    expandedX = x1.toFloat() / image.width.coerceAtLeast(1),
                    expandedY = y1.toFloat() / image.height.coerceAtLeast(1),
                    expandedW = (x2 - x1).toFloat() / image.width.coerceAtLeast(1),
                    expandedH = (y2 - y1).toFloat() / image.height.coerceAtLeast(1),
                )
            allPlans.add(plan)
        }

        val flatSlices = allPlans.flatMap { it.slices }
        if (flatSlices.isEmpty()) return emptyList<OcrBubble>() to modelId

        val recognizedLinesRaw = arrayOfNulls<DecodedLine>(flatSlices.size)
        // Group slices into aspect-ratio-tight batches (max 1.65x width spread) so PP-OCRv5 SVTR
        // never attends across excessive right-side padding and hallucinates tail characters on short lines.
        val batchChunks = chunkLineIndicesByAspectRatio(flatSlices.map { it.image }, maxBatchSize = 8)
        for (chunkIndices in batchChunks) {
            val chunkImages = chunkIndices.map { flatSlices[it].image }
            // Prepare resized float tensors on CPU outside the GPU semaphore so concurrent pages pipeline smoothly
            val prepared =
                withContext(Dispatchers.Default) {
                    prepareLineBatchTensor(chunkImages)
                }
            val batchResults =
                OnnxRuntimeHost.inferenceSemaphore.withPermit {
                    withContext(Dispatchers.IO) {
                        runCatching { runPreparedLineBatch(env, loaded.session, loaded.dict, prepared) }
                            .getOrNull()
                    }
                }
            if (batchResults != null && batchResults.size == chunkIndices.size) {
                for (i in chunkIndices.indices) {
                    recognizedLinesRaw[chunkIndices[i]] = batchResults[i]
                }
            } else {
                OnnxRuntimeHost.inferenceSemaphore.withPermit {
                    withContext(Dispatchers.IO) {
                        for (idx in chunkIndices) {
                            recognizedLinesRaw[idx] =
                                runCatching { recognizeSingleLine(env, loaded.session, loaded.dict, flatSlices[idx].image) }
                                    .getOrNull()
                        }
                    }
                }
            }
        }

        val invW = 1f / image.width.coerceAtLeast(1)
        val invH = 1f / image.height.coerceAtLeast(1)
        var cursor = 0
        for ((bubbleIdx, plan) in allPlans.withIndex()) {
            val bubble = bubbles[bubbleIdx]
            val kept = ArrayList<Pair<LineSlice, String>>(plan.slices.size)
            for (slice in plan.slices) {
                val decoded = recognizedLinesRaw[cursor++] ?: continue
                if (!isRecognizedLineReliable(decoded)) continue
                val txt = decoded.text.trim().takeIf { it.isNotEmpty() } ?: continue
                kept.add(slice to txt)
            }
            if (kept.isEmpty()) continue

            val angleDeg = if (abs(plan.angleDeg) >= 0.5f) (plan.angleDeg * 10f).roundToInt() / 10f else 0f
            val recognizedLines =
                if (angleDeg == 0f) {
                    kept.map { (slice, txt) ->
                        OcrLine(
                            x = slice.x,
                            y = slice.y,
                            width = slice.width,
                            height = slice.height,
                            text = txt,
                        )
                    }
                } else {
                    // Recenter kept lines around the exact rotated page center of their combined text block
                    // so CSS `transform: rotate(angle)` around `transform-origin: center` lands 1:1 on the tilted text.
                    val minLx = kept.minOf { it.first.localX }
                    val minLy = kept.minOf { it.first.localY }
                    val maxLx = kept.maxOf { it.first.localX + it.first.localW }
                    val maxLy = kept.maxOf { it.first.localY + it.first.localH }
                    val tbLocalCx = (minLx + maxLx) * 0.5f
                    val tbLocalCy = (minLy + maxLy) * 0.5f
                    val rad = Math.toRadians(angleDeg.toDouble())
                    val cosR = cos(rad).toFloat()
                    val sinR = sin(rad).toFloat()
                    val pageTbCx = plan.cropCenterX + tbLocalCx * cosR - tbLocalCy * sinR
                    val pageTbCy = plan.cropCenterY + tbLocalCx * sinR + tbLocalCy * cosR
                    kept.map { (slice, txt) ->
                        OcrLine(
                            x = (pageTbCx + (slice.localX - tbLocalCx)) * invW,
                            y = (pageTbCy + (slice.localY - tbLocalCy)) * invH,
                            width = slice.localW * invW,
                            height = slice.localH * invH,
                            text = txt,
                        )
                    }
                }

            val joinedText = recognizedLines.joinToString(" ") { it.text }.trim()
            if (joinedText.isNotEmpty()) {
                val outX = if (plan.expandedW > 0f) min(bubble.x, plan.expandedX) else bubble.x
                val outY = if (plan.expandedH > 0f) min(bubble.y, plan.expandedY) else bubble.y
                val outX2 = if (plan.expandedW > 0f) max(bubble.x + bubble.width, plan.expandedX + plan.expandedW) else bubble.x + bubble.width
                val outY2 = if (plan.expandedH > 0f) max(bubble.y + bubble.height, plan.expandedY + plan.expandedH) else bubble.y + bubble.height
                val typo = estimateBubbleTypography(kept, recognizedLines, bubble)
                outBubbles.add(
                    OcrBubble(
                        id = bubble.id,
                        x = outX,
                        y = outY,
                        width = outX2 - outX,
                        height = outY2 - outY,
                        text = joinedText,
                        lines = recognizedLines,
                        bgColorHex = bubble.bgColorHex,
                        textColorHex = bubble.textColorHex,
                        isDarkBg = bubble.isDarkBg,
                        angle = angleDeg,
                        fontWeight = typo.fontWeight,
                        textAlign = typo.textAlign,
                        lineHeightRatio = typo.lineHeightRatio,
                        hasComplexBg = typo.hasComplexBg,
                    ),
                )
            }
        }
        return dedupeOverlappingOcrBubbles(outBubbles) to modelId
    }

    private data class BubbleTypography(
        val fontWeight: Int,
        val textAlign: String,
        val lineHeightRatio: Float,
        val hasComplexBg: Boolean,
    )

    private fun estimateBubbleTypography(
        kept: List<Pair<LineSlice, String>>,
        lines: List<OcrLine>,
        bubble: DetectedBubble,
    ): BubbleTypography {
        val sortedHeights = lines.map { it.height }.sorted()
        val medianLineH = if (sortedHeights.isNotEmpty()) sortedHeights[sortedHeights.size / 2] else 0f

        // Alignment: detect left-aligned document/letter blocks vs centered comic dialogue
        val textAlign =
            if (kept.size >= 2) {
                val widths = kept.map { it.first.localW }
                val maxW = widths.maxOrNull() ?: 1f
                val minW = widths.minOrNull() ?: maxW
                if (maxW - minW >= maxW * 0.16f) {
                    val lefts = kept.map { it.first.localX }
                    val centers = kept.map { it.first.localX + it.first.localW * 0.5f }
                    val leftSpread = (lefts.maxOrNull() ?: 0f) - (lefts.minOrNull() ?: 0f)
                    val centerSpread = (centers.maxOrNull() ?: 0f) - (centers.minOrNull() ?: 0f)
                    val medianLocalH = kept.map { it.first.localH }.sorted()[kept.size / 2].coerceAtLeast(10f)
                    if (leftSpread <= centerSpread * 0.45f && leftSpread <= medianLocalH * 0.9f) {
                        "left"
                    } else {
                        "center"
                    }
                } else {
                    "center"
                }
            } else {
                "center"
            }

        val bgLumValues = ArrayList<Int>(256)
        val strokeRatios = ArrayList<Float>(64)
        var totalBgPixels = 0
        var midTonePixels = 0
        var anyComplexLine = false
        val lumThr = if (bubble.isDarkBg) 130 else 145
        for ((slice, _) in kept) {
            val img = slice.image
            val sw = img.width
            val sh = img.height
            if (sw < 6 || sh < 8) continue
            val px = IntArray(sw * sh)
            img.getRGB(0, 0, sw, sh, px, 0, sw)
            val lums = IntArray(sw * sh)
            val inkMask = BooleanArray(sw * sh)
            var minInkY = sh
            var maxInkY = -1
            for (y in 0 until sh) {
                val rowOff = y * sw
                for (x in 0 until sw) {
                    val rgb = px[rowOff + x]
                    val lum = (((rgb shr 16) and 0xFF) * 3 + ((rgb shr 8) and 0xFF) * 6 + (rgb and 0xFF)) / 10
                    lums[rowOff + x] = lum
                    val isInk = if (bubble.isDarkBg) lum > lumThr else lum < lumThr
                    if (isInk) {
                        inkMask[rowOff + x] = true
                        if (y < minInkY) minInkY = y
                        if (y > maxInkY) maxInkY = y
                    }
                }
            }
            val inkH = (if (maxInkY >= minInkY) (maxInkY - minInkY + 1) else sh).coerceAtLeast(8)
            val sampleStep = max(1, (sw * sh) / 600)
            var lineBgPixels = 0
            var lineMidTonePixels = 0
            for (y in 0 until sh) {
                val rowOff = y * sw
                var run = 0
                for (x in 0 until sw) {
                    if (inkMask[rowOff + x]) {
                        run++
                    } else {
                        if (run in 1..(inkH / 2)) {
                            strokeRatios.add(run.toFloat() / inkH.toFloat())
                        }
                        run = 0
                        // Exclude 2px anti-aliasing halo around strokes so clean flat bubbles never look textured
                        var nearInk = false
                        val nyMin = max(0, y - 1)
                        val nyMax = min(sh - 1, y + 1)
                        val nxMin = max(0, x - 2)
                        val nxMax = min(sw - 1, x + 2)
                        outer@ for (ny in nyMin..nyMax) {
                            val nOff = ny * sw
                            for (nx in nxMin..nxMax) {
                                if (inkMask[nOff + nx]) {
                                    nearInk = true
                                    break@outer
                                }
                            }
                        }
                        if (!nearInk) {
                            val lum = lums[rowOff + x]
                            totalBgPixels++
                            lineBgPixels++
                            val isMidTone = if (!bubble.isDarkBg) lum in 150..228 else lum in 28..105
                            if (isMidTone) {
                                midTonePixels++
                                lineMidTonePixels++
                            }
                            if ((rowOff + x) % sampleStep == 0) {
                                bgLumValues.add(lum)
                            }
                        }
                    }
                }
                if (run in 1..(inkH / 2)) {
                    strokeRatios.add(run.toFloat() / inkH.toFloat())
                }
            }
            if (lineBgPixels >= 60 && lineMidTonePixels.toFloat() / lineBgPixels.toFloat() >= 0.06f) {
                anyComplexLine = true
            }
        }

        val fontWeight =
            if (strokeRatios.size >= 8) {
                strokeRatios.sort()
                // Use 75th percentile stroke-to-cap-height ratio so thin tips do not pull bold lettering down
                val p75Ratio = strokeRatios[(strokeRatios.size * 3) / 4]
                when {
                    p75Ratio < 0.105f -> 400
                    p75Ratio < 0.135f -> 600
                    p75Ratio < 0.21f -> 700
                    else -> 800
                }
            } else {
                700
            }

        var bgStdDev = 0f
        if (bgLumValues.size >= 12) {
            val mean = bgLumValues.average()
            var sq = 0.0
            for (v in bgLumValues) {
                val d = v - mean
                sq += d * d
            }
            bgStdDev = kotlin.math.sqrt(sq / bgLumValues.size).toFloat()
        }
        val midToneFrac = if (totalBgPixels > 0) midTonePixels.toFloat() / totalBgPixels.toFloat() else 0f
        val hasComplexBg = anyComplexLine || midToneFrac >= 0.045f || bgStdDev >= 14f

        return BubbleTypography(
            fontWeight = fontWeight,
            textAlign = textAlign,
            lineHeightRatio = medianLineH,
            hasComplexBg = hasComplexBg,
        )
    }

    /**
     * Drops:
     * 1. Duplicate fragment bubbles (e.g. a single tile-edge line such as "PALACE." or "LATE AT NIGHT.")
     *    whose recognized text lines all overlap the lines of a larger bubble covering the full dialogue.
     * 2. Individual boundary lines accidentally pulled from a neighboring tilted bubble (e.g. "ACCEPIA"
     *    leaked from "[ACCEPTANCE LETTER]" above it).
     */
    internal fun dedupeOverlappingOcrBubbles(bubbles: List<OcrBubble>): List<OcrBubble> {
        if (bubbles.size <= 1) return bubbles

        fun lineContainment(
            small: OcrLine,
            big: OcrLine,
        ): Float {
            val sArea = small.width * small.height
            if (sArea <= 0f) return 0f
            val ix = min(small.x + small.width, big.x + big.width) - max(small.x, big.x)
            val iy = min(small.y + small.height, big.y + big.height) - max(small.y, big.y)
            if (ix <= 0f || iy <= 0f) return 0f
            return (ix * iy) / sArea
        }

        // Pass 1: drop whole duplicate fragment bubbles
        val dropped = BooleanArray(bubbles.size)
        for (i in bubbles.indices) {
            val small = bubbles[i]
            if (small.lines.isEmpty()) continue
            val smallArea = small.width * small.height
            for (j in bubbles.indices) {
                if (i == j || dropped[j]) continue
                val big = bubbles[j]
                if (big.lines.isEmpty()) continue
                val bigArea = big.width * big.height
                val bigIsRicher =
                    big.text.length > small.text.length ||
                        (big.text.length == small.text.length && (bigArea > smallArea || (bigArea == smallArea && j < i)))
                if (!bigIsRicher) continue

                var matched = 0
                for (sl in small.lines) {
                    val covered = big.lines.any { bl -> lineContainment(sl, bl) >= 0.50f }
                    if (covered) matched++
                }
                if (matched == small.lines.size || (small.lines.size >= 3 && matched * 5 >= small.lines.size * 4)) {
                    dropped[i] = true
                    break
                }
            }
        }
        val stage1 = bubbles.filterIndexed { idx, _ -> !dropped[idx] }

        // Pass 2: trim single leaked first/last boundary lines that overlap a richer line in a neighbor bubble
        val trimmed =
            stage1.mapIndexedNotNull { i, cur ->
                if (cur.lines.size < 2) return@mapIndexedNotNull cur
                val keptLines =
                    cur.lines.filterIndexed { lineIdx, ln ->
                        val isBoundaryLine = lineIdx == 0 || lineIdx == cur.lines.lastIndex
                        if (!isBoundaryLine) return@filterIndexed true
                        val stolenFromNeighbor =
                            stage1.indices.any { j ->
                                if (j == i) return@any false
                                val other = stage1[j]
                                other.lines.any { oln ->
                                    val ov = lineContainment(ln, oln)
                                    ov >= 0.35f && oln.text.length > ln.text.length
                                }
                            }
                        !stolenFromNeighbor
                    }
                if (keptLines.isEmpty()) {
                    null
                } else if (keptLines.size == cur.lines.size) {
                    cur
                } else {
                    val minX = keptLines.minOf { it.x }
                    val minY = keptLines.minOf { it.y }
                    val maxX = keptLines.maxOf { it.x + it.width }
                    val maxY = keptLines.maxOf { it.y + it.height }
                    cur.copy(
                        x = minX,
                        y = minY,
                        width = maxX - minX,
                        height = maxY - minY,
                        text = keptLines.joinToString(" ") { it.text }.trim(),
                        lines = keptLines,
                    )
                }
            }
        return trimmed.mapIndexed { idx, b -> b.copy(id = idx + 1) }
    }

    /**
     * Estimates skew angle via ink projection profile sharpness, deskewing tilted bubbles
     * before slicing so diagonal comic lettering splits into clean horizontal lines for PP-OCR.
     */
    internal fun computeAdaptiveInkThreshold(
        isDarkBg: Boolean,
        bgColorHex: String = "#FFFFFF",
        textColorHex: String = "#111111",
    ): Int {
        if (!isDarkBg) return 145
        val bg = runCatching { Color.decode(bgColorHex) }.getOrElse { Color.BLACK }
        val txt = runCatching { Color.decode(textColorHex) }.getOrElse { Color.WHITE }
        val bgLum = (bg.red * 3 + bg.green * 6 + bg.blue) / 10
        val txtLum = (txt.red * 3 + txt.green * 6 + txt.blue) / 10
        if (txtLum - bgLum < 50) return 130
        return ((bgLum * 0.44f) + (txtLum * 0.56f)).roundToInt().coerceIn(130, 185)
    }

    internal fun planBubbleSlices(
        bubbleId: Int,
        crop: BufferedImage,
        cropOriginX: Int,
        cropOriginY: Int,
        pageWidth: Int,
        pageHeight: Int,
        isDarkBg: Boolean = false,
        bgColorHex: String = "#FFFFFF",
        textColorHex: String = if (isDarkBg) "#FFFFFF" else "#111111",
    ): BubbleSlicePlan {
        val adaptiveThr = computeAdaptiveInkThreshold(isDarkBg, bgColorHex, textColorHex)
        val workCrop = stripHorizontalBorderRows(crop, bgColorHex, isDarkBg)
        val cropCenterX = cropOriginX + workCrop.width * 0.5f
        val cropCenterY = cropOriginY + workCrop.height * 0.5f
        val zeroSlices = sliceHorizontalTextLines(workCrop, cropOriginX, cropOriginY, pageWidth, pageHeight, isDarkBg, bgColorHex, textColorHex)

        if (workCrop.width < 28 || workCrop.height < 24) {
            return BubbleSlicePlan(bubbleId, zeroSlices, 0f, cropCenterX, cropCenterY)
        }

        val rawSkew = estimateSkewAngleDeg(workCrop, isDarkBg, adaptiveThr)
        // If standard ink threshold still left a tall merged block (e.g. tilted + motion-blurred shout text
        // or tilted lettering over a gray paper stamp), also check skew on stricter core-ink pixels so gray
        // halos/stamps cannot flatten the angle profile.
        val hasTallMerged = zeroSlices.any { it.localH >= 48f && (it.localW / it.localH) < 6.0f }
        val rawRejected = abs(rawSkew.angleDeg) < 3.0f || rawSkew.zeroScore <= 0f || rawSkew.bestScore < rawSkew.zeroScore * 1.15f
        val skew =
            if (hasTallMerged && rawRejected) {
                val coreThr = if (isDarkBg) max(175, adaptiveThr + 20).coerceAtMost(215) else 95
                val coreSkew = estimateSkewAngleDeg(workCrop, isDarkBg, coreThr)
                if (abs(coreSkew.angleDeg) >= 3.0f && coreSkew.zeroScore > 0f && coreSkew.bestScore >= coreSkew.zeroScore * 1.15f) {
                    coreSkew
                } else {
                    rawSkew
                }
            } else {
                rawSkew
            }
        if (abs(skew.angleDeg) < 3.0f || skew.zeroScore <= 0f || skew.bestScore < skew.zeroScore * 1.15f) {
            return BubbleSlicePlan(bubbleId, zeroSlices, 0f, cropCenterX, cropCenterY)
        }

        val rotImg = rotateCropForDeskew(workCrop, skew.angleDeg, bgColorHex, isDarkBg)
        val rotSlices =
            sliceCropIntoLocalLines(
                crop = rotImg,
                pageCenterX = cropCenterX,
                pageCenterY = cropCenterY,
                pageWidth = pageWidth,
                pageHeight = pageHeight,
                isDarkBg = isDarkBg,
                defaultLumThreshold = adaptiveThr,
            )

        val zeroAvgH = zeroSlices.map { it.localH }.average()
        val rotAvgH = rotSlices.map { it.localH }.average()
        val improves =
            rotSlices.isNotEmpty() &&
                (
                    rotSlices.size > zeroSlices.size ||
                        (rotSlices.size == zeroSlices.size && (rotAvgH <= zeroAvgH * 0.90 || skew.bestScore >= skew.zeroScore * 1.35f))
                )

        return if (improves) {
            BubbleSlicePlan(bubbleId, rotSlices, skew.angleDeg, cropCenterX, cropCenterY)
        } else {
            BubbleSlicePlan(bubbleId, zeroSlices, 0f, cropCenterX, cropCenterY)
        }
    }

    /**
     * Identifies thin horizontal panel/frame border rules near the top or bottom edge of a crop
     * (single unbroken ink bar spanning >= 58% of width, <= 10px thick) without touching real
     * text lines or thick synthetic blocks.
     */
    private fun detectHorizontalBorderRows(
        pixels: IntArray,
        stride: Int,
        regX: Int,
        regY: Int,
        regW: Int,
        regH: Int,
        lumThreshold: Int,
        isDarkBg: Boolean,
    ): BooleanArray {
        val isBorder = BooleanArray(regH)
        if (regW < 80 || regH < 24) return isBorder
        val minContig = (regW * 0.58f).roundToInt()
        val candidate = BooleanArray(regH)
        for (ry in 0 until regH) {
            val rowOff = (regY + ry) * stride + regX
            var cur = 0
            var maxRun = 0
            for (rx in 0 until regW) {
                val rgb = pixels[rowOff + rx]
                val lum = (((rgb shr 16) and 0xFF) * 3 + ((rgb shr 8) and 0xFF) * 6 + (rgb and 0xFF)) / 10
                val isInk = if (isDarkBg) lum > lumThreshold else lum < lumThreshold
                if (isInk) {
                    cur++
                    if (cur > maxRun) maxRun = cur
                } else {
                    cur = 0
                }
            }
            if (maxRun >= minContig) {
                candidate[ry] = true
            }
        }
        val edgeZone = max(12, (regH * 0.18f).roundToInt())
        var ry = 0
        while (ry < regH) {
            if (!candidate[ry]) {
                ry++
                continue
            }
            val start = ry
            while (ry < regH && candidate[ry]) ry++
            val end = ry - 1
            val thickness = end - start + 1
            val nearEdge = start <= edgeZone || end >= regH - 1 - edgeZone
            if (thickness <= 10 && nearEdge) {
                for (y in start..end) {
                    isBorder[y] = true
                }
            }
        }
        return isBorder
    }

    private fun stripHorizontalBorderRows(
        crop: BufferedImage,
        bgColorHex: String,
        isDarkBg: Boolean,
    ): BufferedImage {
        val w = crop.width
        val h = crop.height
        if (w < 80 || h < 24) return crop
        val pixels = IntArray(w * h)
        crop.getRGB(0, 0, w, h, pixels, 0, w)
        val lumThreshold = if (isDarkBg) 130 else 145
        val isBorder = detectHorizontalBorderRows(pixels, w, 0, 0, w, h, lumThreshold, isDarkBg)
        if (!isBorder.any { it }) return crop

        val bgRgb =
            runCatching { Color.decode(bgColorHex).rgb }
                .getOrElse { if (isDarkBg) Color.BLACK.rgb else Color.WHITE.rgb }
        for (y in 0 until h) {
            if (!isBorder[y]) continue
            val rowOff = y * w
            for (x in 0 until w) {
                pixels[rowOff + x] = bgRgb
            }
        }
        val cleaned = BufferedImage(w, h, BufferedImage.TYPE_INT_RGB)
        cleaned.setRGB(0, 0, w, h, pixels, 0, w)
        return cleaned
    }

    private fun estimateSkewAngleDeg(
        crop: BufferedImage,
        isDarkBg: Boolean,
        lumThreshold: Int = if (isDarkBg) 130 else 145,
    ): SkewEstimate {
        val w = crop.width
        val h = crop.height
        val pixels = IntArray(w * h)
        crop.getRGB(0, 0, w, h, pixels, 0, w)

        val margin = if (w > 10 && h > 10) 1 else 0
        val isBorderRow = detectHorizontalBorderRows(pixels, w, 0, 0, w, h, lumThreshold, isDarkBg)
        var totalInk = 0
        for (y in margin until (h - margin)) {
            if (isBorderRow[y]) continue
            val rowOff = y * w
            for (x in margin until (w - margin)) {
                val rgb = pixels[rowOff + x]
                val lum = (((rgb shr 16) and 0xFF) * 3 + ((rgb shr 8) and 0xFF) * 6 + (rgb and 0xFF)) / 10
                if (if (isDarkBg) lum > lumThreshold else lum < lumThreshold) {
                    totalInk++
                }
            }
        }
        if (totalInk < 24) return SkewEstimate(0f, 0f, 0f)

        val stride = max(1, totalInk / 1400)
        val cap = (totalInk / stride) + 2
        val ptsX = FloatArray(cap)
        val ptsY = FloatArray(cap)
        val cx = w * 0.5f
        val cy = h * 0.5f
        var count = 0
        var seen = 0
        for (y in margin until (h - margin)) {
            if (isBorderRow[y]) continue
            val rowOff = y * w
            for (x in margin until (w - margin)) {
                val rgb = pixels[rowOff + x]
                val lum = (((rgb shr 16) and 0xFF) * 3 + ((rgb shr 8) and 0xFF) * 6 + (rgb and 0xFF)) / 10
                if (if (isDarkBg) lum > lumThreshold else lum < lumThreshold) {
                    if (seen % stride == 0 && count < cap) {
                        ptsX[count] = x - cx
                        ptsY[count] = y - cy
                        count++
                    }
                    seen++
                }
            }
        }
        if (count < 16) return SkewEstimate(0f, 0f, 0f)

        val halfSpan = (w + h) * 0.52f
        val binSize = 2.0f
        val numBins = ((halfSpan * 2f) / binSize).toInt() + 4
        val bins = IntArray(numBins)

        fun scoreAngle(deg: Float): Float {
            bins.fill(0)
            val rad = Math.toRadians(deg.toDouble())
            val sinR = sin(rad).toFloat()
            val cosR = cos(rad).toFloat()
            for (i in 0 until count) {
                val yProj = -ptsX[i] * sinR + ptsY[i] * cosR
                val b = ((yProj + halfSpan) / binSize).toInt().coerceIn(0, numBins - 1)
                bins[b]++
            }
            var sqSum = 0.0
            var gradSum = 0.0
            for (b in 0 until numBins) {
                val v = bins[b].toDouble()
                sqSum += v * v
                if (b > 0) {
                    val d = v - bins[b - 1].toDouble()
                    gradSum += d * d
                }
            }
            return (sqSum + 0.5 * gradSum).toFloat()
        }

        val zeroScore = scoreAngle(0f)
        var bestDeg = 0f
        var bestScore = zeroScore

        var deg = -28f
        while (deg <= 28.01f) {
            val s = scoreAngle(deg)
            if (s > bestScore) {
                bestScore = s
                bestDeg = deg
            }
            deg += 2.0f
        }

        val fineStart = (bestDeg - 2.0f).coerceAtLeast(-28f)
        val fineEnd = (bestDeg + 2.0f).coerceAtMost(28f)
        var fineDeg = fineStart
        while (fineDeg <= fineEnd + 0.01f) {
            val s = scoreAngle(fineDeg)
            if (s > bestScore) {
                bestScore = s
                bestDeg = fineDeg
            }
            fineDeg += 0.5f
        }

        return SkewEstimate(bestDeg, bestScore, zeroScore)
    }

    private fun rotateCropForDeskew(
        crop: BufferedImage,
        angleDeg: Float,
        bgColorHex: String,
        isDarkBg: Boolean,
    ): BufferedImage {
        val rad = Math.toRadians(angleDeg.toDouble())
        val cosA = abs(cos(rad))
        val sinA = abs(sin(rad))
        val rotW = ceil(crop.width * cosA + crop.height * sinA).toInt().coerceAtLeast(crop.width)
        val rotH = ceil(crop.width * sinA + crop.height * cosA).toInt().coerceAtLeast(crop.height)
        val bgColor = runCatching { Color.decode(bgColorHex) }.getOrElse { if (isDarkBg) Color.BLACK else Color.WHITE }

        val rotImg = BufferedImage(rotW, rotH, BufferedImage.TYPE_INT_RGB)
        val g = rotImg.createGraphics()
        try {
            g.color = bgColor
            g.fillRect(0, 0, rotW, rotH)
            g.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BICUBIC)
            g.setRenderingHint(RenderingHints.KEY_RENDERING, RenderingHints.VALUE_RENDER_QUALITY)
            g.translate(rotW / 2.0, rotH / 2.0)
            g.rotate(-rad)
            g.drawImage(crop, -crop.width / 2, -crop.height / 2, null)
        } finally {
            g.dispose()
        }
        return rotImg
    }

    /**
     * Splits a speech bubble crop into horizontal text-line strips using row ink-density projection
     * and computes each line's tight normalized bounding box relative to the full page.
     */
    internal fun sliceHorizontalTextLines(
        crop: BufferedImage,
        cropOriginX: Int,
        cropOriginY: Int,
        pageWidth: Int,
        pageHeight: Int,
        isDarkBg: Boolean = false,
        bgColorHex: String = if (isDarkBg) "#000000" else "#FFFFFF",
        textColorHex: String = if (isDarkBg) "#FFFFFF" else "#111111",
    ): List<LineSlice> =
        sliceCropIntoLocalLines(
            crop = crop,
            pageCenterX = cropOriginX + crop.width * 0.5f,
            pageCenterY = cropOriginY + crop.height * 0.5f,
            pageWidth = pageWidth,
            pageHeight = pageHeight,
            isDarkBg = isDarkBg,
            defaultLumThreshold = computeAdaptiveInkThreshold(isDarkBg, bgColorHex, textColorHex),
        )

    private fun sliceCropIntoLocalLines(
        crop: BufferedImage,
        pageCenterX: Float,
        pageCenterY: Float,
        pageWidth: Int,
        pageHeight: Int,
        isDarkBg: Boolean = false,
        defaultLumThreshold: Int = if (isDarkBg) 130 else 145,
    ): List<LineSlice> {
        val w = crop.width
        val h = crop.height
        val invW = 1f / pageWidth.coerceAtLeast(1)
        val invH = 1f / pageHeight.coerceAtLeast(1)
        val halfW = w * 0.5f
        val halfH = h * 0.5f

        fun makeSlice(
            subImg: BufferedImage,
            sX: Int,
            sY: Int,
            sW: Int,
            sH: Int,
        ): LineSlice {
            val localX = sX - halfW
            val localY = sY - halfH
            return LineSlice(
                image = subImg,
                x = (pageCenterX + localX) * invW,
                y = (pageCenterY + localY) * invH,
                width = sW * invW,
                height = sH * invH,
                localX = localX,
                localY = localY,
                localW = sW.toFloat(),
                localH = sH.toFloat(),
            )
        }

        if (h <= 26 || w <= 16) {
            return listOf(makeSlice(crop, 0, 0, w, h))
        }

        val cropPixels = IntArray(w * h)
        crop.getRGB(0, 0, w, h, cropPixels, 0, w)

        fun sliceRegion(
            regX: Int,
            regY: Int,
            regW: Int,
            regH: Int,
            lumThreshold: Int,
        ): List<LineSlice> {
            val rowInkCounts = IntArray(regH)
            val rowMinX = IntArray(regH) { regW }
            val rowMaxX = IntArray(regH) { -1 }

            for (ry in 0 until regH) {
                var ink = 0
                var minX = regW
                var maxX = -1
                val rowOff = (regY + ry) * w + regX
                for (rx in 0 until regW) {
                    val rgb = cropPixels[rowOff + rx]
                    val lum = (((rgb shr 16) and 0xFF) * 3 + ((rgb shr 8) and 0xFF) * 6 + (rgb and 0xFF)) / 10
                    val isInk = if (isDarkBg) lum > lumThreshold else lum < lumThreshold
                    if (isInk) {
                        ink++
                        if (rx < minX) minX = rx
                        if (rx > maxX) maxX = rx
                    }
                }
                rowInkCounts[ry] = ink
                rowMinX[ry] = minX
                rowMaxX[ry] = maxX
            }

            val rowThreshold = max(2, (regW * 0.015f).roundToInt())
            val isBorderRow = detectHorizontalBorderRows(cropPixels, w, regX, regY, regW, regH, lumThreshold, isDarkBg)
            val rawRanges = ArrayList<IntRange>()
            var inLine = false
            var startY = 0

            for (ry in 0 until regH) {
                val hasInk = !isBorderRow[ry] && rowInkCounts[ry] >= rowThreshold
                if (hasInk && !inLine) {
                    inLine = true
                    startY = ry
                } else if (!hasInk && inLine) {
                    inLine = false
                    if (ry - startY >= 6) {
                        rawRanges.add(startY until ry)
                    }
                }
            }
            if (inLine && regH - startY >= 6) {
                rawRanges.add(startY until regH)
            }

            // Merge 1px gaps or tiny accent/punctuation fragments without gluing tightly spaced full text lines
            val mergedRanges = ArrayList<IntRange>()
            for (range in rawRanges) {
                val prev = mergedRanges.lastOrNull()
                val gap = if (prev != null) range.first - prev.last else Int.MAX_VALUE
                val hasTinyFragment =
                    prev != null && ((prev.last - prev.first) < 8 || (range.last - range.first) < 8)
                if (prev != null && (gap <= 2 || (gap <= 3 && hasTinyFragment))) {
                    mergedRanges[mergedRanges.lastIndex] = prev.first..range.last
                } else {
                    mergedRanges.add(range)
                }
            }

            val out = ArrayList<LineSlice>(mergedRanges.size)
            for (range in mergedRanges) {
                val bandStart = range.first.coerceIn(0, regH - 1)
                val bandEnd = range.last.coerceIn(bandStart, regH - 1)
                val bandH = (bandEnd - bandStart + 1).coerceAtLeast(1)
                val sY = max(0, regY + bandStart - 3)
                val eY = min(h, regY + bandEnd + 4)
                if (eY - sY < 10) continue

                var minX = regW
                var maxX = -1
                for (ry in bandStart..bandEnd) {
                    if (rowMinX[ry] < minX) minX = rowMinX[ry]
                    if (rowMaxX[ry] > maxX) maxX = rowMaxX[ry]
                }

                // Trim detached narrow edge borders/spines (e.g. book spine or panel frame at crop edge)
                // separated from the real text by a gap wider than any normal word space (>= 1.25x line height).
                if (maxX > minX && regW >= 48) {
                    val colInk = IntArray(regW)
                    for (ry in bandStart..bandEnd) {
                        val rowOff = (regY + ry) * w + regX
                        for (rx in minX..maxX) {
                            val rgb = cropPixels[rowOff + rx]
                            val lum = (((rgb shr 16) and 0xFF) * 3 + ((rgb shr 8) and 0xFF) * 6 + (rgb and 0xFF)) / 10
                            if (if (isDarkBg) lum > lumThreshold else lum < lumThreshold) {
                                colInk[rx]++
                            }
                        }
                    }
                    val gapSplit = max(18, (bandH * 1.25f).roundToInt())
                    data class HSeg(
                        val start: Int,
                        val end: Int,
                        val ink: Int,
                    )
                    val segs = ArrayList<HSeg>(4)
                    var sx = -1
                    var lastNonEmpty = -1
                    var segInk = 0
                    for (rx in minX..maxX) {
                        if (colInk[rx] > 0) {
                            if (sx < 0) {
                                sx = rx
                                segInk = 0
                            } else if (rx - lastNonEmpty - 1 >= gapSplit) {
                                segs.add(HSeg(sx, lastNonEmpty, segInk))
                                sx = rx
                                segInk = 0
                            }
                            lastNonEmpty = rx
                            segInk += colInk[rx]
                        }
                    }
                    if (sx >= 0 && lastNonEmpty >= sx) {
                        segs.add(HSeg(sx, lastNonEmpty, segInk))
                    }
                    if (segs.size >= 2) {
                        val coreIdx = segs.indices.maxByOrNull { segs[it].ink } ?: 0
                        val coreInk = segs[coreIdx].ink
                        val edgeMargin = max(8, (regW * 0.04f).roundToInt())
                        val maxBorderW = max(32, (bandH * 1.25f).roundToInt())
                        var firstKeep = 0
                        var lastKeep = segs.lastIndex
                        while (firstKeep < coreIdx) {
                            val seg = segs[firstKeep]
                            val segW = seg.end - seg.start + 1
                            if (seg.start <= edgeMargin && segW <= maxBorderW && seg.ink < coreInk * 0.75f) {
                                firstKeep++
                            } else {
                                break
                            }
                        }
                        while (lastKeep > coreIdx) {
                            val seg = segs[lastKeep]
                            val segW = seg.end - seg.start + 1
                            if (seg.end >= regW - 1 - edgeMargin && segW <= maxBorderW && seg.ink < coreInk * 0.75f) {
                                lastKeep--
                            } else {
                                break
                            }
                        }
                        minX = segs[firstKeep].start
                        maxX = segs[lastKeep].end
                    }
                }

                val sX = if (maxX > minX) max(0, regX + minX - 5) else regX
                val eX = if (maxX > minX) min(w, regX + maxX + 6) else regX + regW
                if (eX - sX < 8) continue
                out.add(makeSlice(crop.getSubimage(sX, sY, eX - sX, eY - sY), sX, sY, eX - sX, eY - sY))
            }
            return out
        }

        val defaultThr = defaultLumThreshold
        val initialSlices = sliceRegion(0, 0, w, h, defaultThr)
        if (initialSlices.isEmpty()) {
            return listOf(makeSlice(crop, 0, 0, w, h))
        }

        // Motion-blurred / glowing shout text: gray vertical blur smears across inter-line gaps at default threshold.
        // If any slice is suspiciously tall (looks like multiple merged lines), re-slice ONLY that block
        // using stricter core-ink thresholds so clean letters split without affecting normal gray text.
        val stricterThresholds =
            if (isDarkBg) {
                intArrayOf(max(175, defaultThr + 20).coerceAtMost(210), max(205, defaultThr + 45).coerceAtMost(230))
            } else {
                intArrayOf(95, 65)
            }
        val refined = ArrayList<LineSlice>(initialSlices.size)
        for (slice in initialSlices) {
            val looksMerged = slice.localH >= 48f && (slice.localW / slice.localH) < 6.0f
            if (!looksMerged) {
                refined.add(slice)
                continue
            }
            val regX = (slice.localX + halfW).roundToInt().coerceIn(0, w - 1)
            val regY = (slice.localY + halfH).roundToInt().coerceIn(0, h - 1)
            val regW = slice.localW.roundToInt().coerceIn(1, w - regX)
            val regH = slice.localH.roundToInt().coerceIn(1, h - regY)
            var splitResult: List<LineSlice>? = null
            for (thr in stricterThresholds) {
                val sub = sliceRegion(regX, regY, regW, regH, thr)
                if (sub.size >= 2) {
                    val minTop = sub.minOf { it.localY }
                    val maxBot = sub.maxOf { it.localY + it.localH }
                    if ((maxBot - minTop) >= slice.localH * 0.55f) {
                        splitResult = sub
                        break
                    }
                }
            }
            if (splitResult != null) {
                // Clean faint gray motion-blur streaks ONLY on blur-split slices so PP-OCR reads crisp letters
                for (subSlice in splitResult) {
                    refined.add(subSlice.copy(image = cleanMotionBlurHalo(subSlice.image, isDarkBg)))
                }
            } else {
                refined.add(slice)
            }
        }
        return refined
    }

    private fun cleanMotionBlurHalo(
        src: BufferedImage,
        isDarkBg: Boolean,
    ): BufferedImage {
        val w = src.width
        val h = src.height
        val px = IntArray(w * h)
        src.getRGB(0, 0, w, h, px, 0, w)
        val out = BufferedImage(w, h, BufferedImage.TYPE_INT_RGB)
        for (i in px.indices) {
            val rgb = px[i]
            val r = (rgb shr 16) and 0xFF
            val g = (rgb shr 8) and 0xFF
            val b = rgb and 0xFF
            val lum = (r * 3 + g * 6 + b) / 10
            if (!isDarkBg) {
                if (lum >= 120) {
                    px[i] = 0xFFFFFF
                } else if (lum > 85) {
                    val t = (lum - 85) / 35f
                    val nr = (r + (255 - r) * t).roundToInt().coerceIn(0, 255)
                    val ng = (g + (255 - g) * t).roundToInt().coerceIn(0, 255)
                    val nb = (b + (255 - b) * t).roundToInt().coerceIn(0, 255)
                    px[i] = (nr shl 16) or (ng shl 8) or nb
                }
            } else {
                if (lum <= 135) {
                    px[i] = 0x000000
                } else if (lum < 170) {
                    val t = (170 - lum) / 35f
                    val nr = (r * (1f - t)).roundToInt().coerceIn(0, 255)
                    val ng = (g * (1f - t)).roundToInt().coerceIn(0, 255)
                    val nb = (b * (1f - t)).roundToInt().coerceIn(0, 255)
                    px[i] = (nr shl 16) or (ng shl 8) or nb
                }
            }
        }
        out.setRGB(0, 0, w, h, px, 0, w)
        return out
    }

    internal data class IntRect(
        val x1: Int,
        val y1: Int,
        val x2: Int,
        val y2: Int,
    )

    /**
     * When the bubble detector returns a tight box that slices vertically through the first or last line
     * of dialogue (leaving active letter strokes right on the top/bottom crop boundary), gently expands
     * outward strictly within the horizontal span of those clipped strokes until a clean background gap
     * appears — aborting immediately if a solid bubble/panel border is hit.
     */
    internal fun expandClippedTextCrop(
        image: BufferedImage,
        x1: Int,
        y1: Int,
        x2: Int,
        y2: Int,
        isDarkBg: Boolean,
    ): IntRect {
        val w = x2 - x1
        val h = y2 - y1
        if (w < 16 || h < 16) return IntRect(x1, y1, x2, y2)

        val lumThr = if (isDarkBg) 130 else 145
        val inset = min(6, w / 10)
        val scanStartX = (x1 + inset).coerceIn(x1, x2 - 1)
        val scanEndX = (x2 - inset).coerceIn(scanStartX + 1, x2)
        val spanW = scanEndX - scanStartX
        val minInk = max(2, (spanW * 0.015f).roundToInt())
        val maxBorderInk = (spanW * 0.68f).roundToInt()
        val maxExpand = max(24, min(72, (h * 0.35f).roundToInt()))

        fun isInkPixel(
            px: Int,
            py: Int,
        ): Boolean {
            val rgb = image.getRGB(px, py)
            val lum = (((rgb shr 16) and 0xFF) * 3 + ((rgb shr 8) and 0xFF) * 6 + (rgb and 0xFF)) / 10
            return if (isDarkBg) lum > lumThr else lum < lumThr
        }

        fun scanEdgeInkSpan(edgeY: Int): Triple<Int, Int, Int> {
            var count = 0
            var minX = scanEndX
            var maxX = -1
            for (px in scanStartX until scanEndX) {
                if (isInkPixel(px, edgeY)) {
                    count++
                    if (px < minX) minX = px
                    if (px > maxX) maxX = px
                }
            }
            return Triple(count, minX, maxX)
        }

        fun expandVertical(
            edgeY: Int,
            step: Int,
            limitY: Int,
        ): Int {
            val (edgeCount, edgeMinX, edgeMaxX) = scanEdgeInkSpan(edgeY)
            if (edgeCount < minInk || edgeCount > maxBorderInk || edgeMaxX <= edgeMinX) {
                return edgeY
            }
            val subX1 = (edgeMinX - 8).coerceIn(x1, x2 - 1)
            val subX2 = (edgeMaxX + 9).coerceIn(subX1 + 1, x2)
            val subW = subX2 - subX1
            val subMinInk = max(2, (subW * 0.03f).roundToInt())

            var y = edgeY + step
            var moved = 0
            var emptyRun = 0
            var lastInkY = edgeY
            while (moved < maxExpand && y in 0 until image.height && (if (step > 0) y < limitY else y >= limitY)) {
                var fullRowInk = 0
                var subInk = 0
                for (px in scanStartX until scanEndX) {
                    if (isInkPixel(px, y)) {
                        fullRowInk++
                        if (px in subX1 until subX2) subInk++
                    }
                }
                if (fullRowInk > maxBorderInk) {
                    // Hit a continuous horizontal wall/border — abort expansion to avoid eating frame lines
                    return edgeY
                }
                if (subInk >= subMinInk) {
                    lastInkY = y
                    emptyRun = 0
                } else {
                    emptyRun++
                    if (emptyRun >= 3) {
                        val padded = (lastInkY + step * 4).coerceIn(0, image.height - 1)
                        return padded
                    }
                }
                y += step
                moved++
            }
            // Did not find a clean closing gap within maxExpand — do not over-expand into art/borders
            return edgeY
        }

        val expandedTop = expandVertical(edgeY = y1, step = -1, limitY = 0)
        val expandedBottomEdge = expandVertical(edgeY = y2 - 1, step = 1, limitY = image.height)
        val newY1 = expandedTop.coerceIn(0, y1)
        val newY2 = (expandedBottomEdge + 1).coerceIn(y2, image.height)
        return IntRect(x1, newY1, x2, newY2)
    }

    internal class PreparedLineBatch(
        val batchN: Int,
        val targetH: Int,
        val batchW: Int,
        val drawWidths: IntArray,
        val inputData: FloatArray,
    )

    internal fun prepareLineBatchTensor(lineImgs: List<BufferedImage>): PreparedLineBatch {
        val targetH = 48
        val widths =
            IntArray(lineImgs.size) { idx ->
                val img = lineImgs[idx]
                val aspect = img.width.toFloat() / img.height.toFloat().coerceAtLeast(1f)
                (targetH * aspect).roundToInt().coerceIn(8, 640)
            }
        var batchW = 32
        for (w in widths) {
            if (w > batchW) batchW = w
        }
        batchW = batchW.coerceIn(32, 640)
        val batchN = lineImgs.size
        val plane = batchW * targetH
        val plane2 = plane * 2
        val stride = 3 * plane
        // FloatArray defaults to 0.0f — matching PaddleOCR RecResizeImg right-side zero-padding.
        // Filling right padding with white (+1.0f) causes PP-OCRv5 SVTR to hallucinate on shorter batched lines.
        val inputData = FloatArray(batchN * stride)
        val lut = BYTE_TO_NORM_FLOAT

        // Reuse ONE canvas + Graphics2D across all lines in the batch chunk (zero per-line BufferedImage churn)
        val canvas = BufferedImage(batchW, targetH, BufferedImage.TYPE_INT_RGB)
        val canvasPixels = (canvas.raster.dataBuffer as DataBufferInt).data
        val g = canvas.createGraphics()
        try {
            g.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BILINEAR)
            for (b in 0 until batchN) {
                val drawW = widths[b]
                g.color = Color.WHITE
                g.fillRect(0, 0, drawW, targetH)
                g.drawImage(lineImgs[b], 0, 0, drawW, targetH, null)
                val baseOff = b * stride
                for (y in 0 until targetH) {
                    val rowOff = y * batchW
                    for (x in 0 until drawW) {
                        val i = rowOff + x
                        val rgb = canvasPixels[i]
                        inputData[baseOff + i] = lut[(rgb ushr 16) and 0xFF]
                        inputData[baseOff + plane + i] = lut[(rgb ushr 8) and 0xFF]
                        inputData[baseOff + plane2 + i] = lut[rgb and 0xFF]
                    }
                }
            }
        } finally {
            g.dispose()
        }
        return PreparedLineBatch(batchN, targetH, batchW, widths, inputData)
    }

    internal data class DecodedLine(
        val text: String,
        val meanConfidence: Float,
        val minConfidence: Float,
    )

    internal fun isRecognizedLineReliable(decoded: DecodedLine): Boolean {
        val text = decoded.text.trim()
        if (text.isEmpty()) return false
        val alnumCount = text.count { it.isLetterOrDigit() }
        return when {
            alnumCount == 0 -> decoded.meanConfidence >= 0.72f
            alnumCount <= 3 -> decoded.meanConfidence >= 0.66f
            else -> decoded.meanConfidence >= 0.56f
        }
    }

    internal fun chunkLineIndicesByAspectRatio(
        lineImgs: List<BufferedImage>,
        maxBatchSize: Int = 8,
    ): List<List<Int>> {
        if (lineImgs.isEmpty()) return emptyList()
        val drawWidths =
            IntArray(lineImgs.size) { idx ->
                val img = lineImgs[idx]
                val aspect = img.width.toFloat() / img.height.toFloat().coerceAtLeast(1f)
                (48f * aspect).roundToInt().coerceIn(8, 640)
            }
        val sorted = lineImgs.indices.sortedBy { drawWidths[it] }
        val chunks = ArrayList<List<Int>>()
        var current = ArrayList<Int>(maxBatchSize)
        var minW = 0
        for (idx in sorted) {
            val w = drawWidths[idx]
            val maxAllowedW = max((minW * 1.65f).roundToInt(), minW + 48)
            if (current.isNotEmpty() && (current.size >= maxBatchSize || w > maxAllowedW)) {
                chunks.add(current)
                current = ArrayList(maxBatchSize)
            }
            if (current.isEmpty()) {
                minW = w
            }
            current.add(idx)
        }
        if (current.isNotEmpty()) {
            chunks.add(current)
        }
        return chunks
    }

    private fun runPreparedLineBatch(
        env: ai.onnxruntime.OrtEnvironment,
        sess: OrtSession,
        dict: List<String>,
        prepared: PreparedLineBatch,
    ): List<DecodedLine> {
        if (prepared.batchN == 0) return emptyList()
        val inputName = sess.inputNames.first()
        val shape = longArrayOf(prepared.batchN.toLong(), 3, prepared.targetH.toLong(), prepared.batchW.toLong())
        OnnxTensor.createTensor(env, FloatBuffer.wrap(prepared.inputData), shape).use { tensor ->
            sess.run(mapOf(inputName to tensor)).use { results ->
                val outTensor = results[0] as? OnnxTensor ?: return List(prepared.batchN) { DecodedLine("", 0f, 0f) }
                val outShape = outTensor.info.shape
                if (outShape.size != 3 || outShape[0].toInt() != prepared.batchN) {
                    throw IllegalStateException("Unexpected batch output shape")
                }
                val timeSteps = outShape[1].toInt()
                val vocabSize = outShape[2].toInt()
                val fb = outTensor.floatBuffer
                val flat = FloatArray(fb.remaining())
                fb.get(flat)
                val itemSize = timeSteps * vocabSize
                return List(prepared.batchN) { b ->
                    val slice = flat.copyOfRange(b * itemSize, (b + 1) * itemSize)
                    ctcGreedyDecodeWithConfidence(slice, timeSteps, vocabSize, dict)
                }
            }
        }
    }

    private fun recognizeSingleLine(
        env: ai.onnxruntime.OrtEnvironment,
        sess: OrtSession,
        dict: List<String>,
        lineImg: BufferedImage,
    ): DecodedLine {
        val prepared = prepareLineBatchTensor(listOf(lineImg))
        return runPreparedLineBatch(env, sess, dict, prepared).firstOrNull() ?: DecodedLine("", 0f, 0f)
    }

    internal fun ctcGreedyDecode(
        logits: FloatArray,
        timeSteps: Int,
        vocabSize: Int,
        dict: List<String>,
    ): String = ctcGreedyDecodeWithConfidence(logits, timeSteps, vocabSize, dict).text

    internal fun ctcGreedyDecodeWithConfidence(
        logits: FloatArray,
        timeSteps: Int,
        vocabSize: Int,
        dict: List<String>,
    ): DecodedLine {
        val sb = StringBuilder()
        var prevIdx = -1
        var confSum = 0.0
        var minConf = 1.0f
        var confCount = 0
        for (t in 0 until timeSteps) {
            val base = t * vocabSize
            var bestIdx = 0
            var bestVal = Float.NEGATIVE_INFINITY
            var rawSum = 0.0
            for (c in 0 until vocabSize) {
                val v = logits[base + c]
                rawSum += v
                if (v > bestVal) {
                    bestVal = v
                    bestIdx = c
                }
            }
            if (bestIdx != 0 && bestIdx != prevIdx && bestIdx < dict.size) {
                val tok = dict[bestIdx]
                sb.append(tok)
                if (tok != " ") {
                    val prob =
                        if (abs(rawSum - 1.0) < 0.03 && bestVal in 0f..1.001f) {
                            bestVal.coerceIn(0f, 1f)
                        } else {
                            var sumExp = 0.0
                            for (c in 0 until vocabSize) {
                                sumExp += kotlin.math.exp((logits[base + c] - bestVal).toDouble())
                            }
                            if (sumExp > 0.0) (1.0 / sumExp).toFloat().coerceIn(0f, 1f) else 0f
                        }
                    confSum += prob
                    if (prob < minConf) minConf = prob
                    confCount++
                }
            }
            prevIdx = bestIdx
        }
        val meanConf = if (confCount > 0) (confSum / confCount).toFloat() else 0f
        return DecodedLine(
            text = sb.toString(),
            meanConfidence = meanConf,
            minConfidence = if (confCount > 0) minConf else 0f,
        )
    }
}
