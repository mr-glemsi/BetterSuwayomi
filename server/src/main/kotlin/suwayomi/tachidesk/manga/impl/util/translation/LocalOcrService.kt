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
import java.io.File
import java.nio.FloatBuffer
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Optional local ONNX OCR engine used when:
 * 1. User configures Text-only providers (DeepL, Groq Text, Cloudflare, Ollama Text), OR
 * 2. Vision APIs are rate-limited / offline / SAFETY-blocked and router falls back to Local OCR -> Text/Ollama.
 *
 * Supports:
 * - `pp-ocr-rec` (PP-OCRv4 multilingual ONNX + character dict, ~15 MB) for KO/EN/ES/ZH/Latin
 * - `manga-ocr` (Japanese vertical/furigana ONNX pack) for JA
 */
object LocalOcrService {
    private val logger = KotlinLogging.logger {}
    private val applicationDirs: ApplicationDirs by lazy { Injekt.get() }
    private val networkHelper: NetworkHelper by lazy { Injekt.get() }

    const val MODEL_PP_OCR_REC = "pp-ocr-rec"
    const val MODEL_MANGA_OCR = "manga-ocr"

    private data class OcrModelSpec(
        val id: String,
        val name: String,
        val description: String,
        val expectedSizeBytes: Long,
        val minValidSizeBytes: Long,
        val files: List<Pair<String, String>>, // fileName -> download URL
    )

    private val specs =
        listOf(
            OcrModelSpec(
                id = MODEL_PP_OCR_REC,
                name = "PP-OCRv4 Local OCR (KO/EN/ES/ZH)",
                description = "Optional lightweight ONNX text recognizer (~15 MB) for DeepL, Text LLMs, and 100% offline Ollama fallback.",
                expectedSizeBytes = 15_500_000L,
                minValidSizeBytes = 2_000_000L,
                files =
                    listOf(
                        "rec.onnx" to "https://huggingface.co/monkt/paddleocr-onnx/resolve/main/languages/korean/rec.onnx",
                        "dict.txt" to "https://huggingface.co/monkt/paddleocr-onnx/resolve/main/languages/korean/dict.txt",
                    ),
            ),
            OcrModelSpec(
                id = MODEL_MANGA_OCR,
                name = "Manga-OCR Local Japanese OCR (JA)",
                description = "Optional Japanese vertical & furigana ONNX recognizer for offline manga OCR.",
                expectedSizeBytes = 110_000_000L,
                minValidSizeBytes = 10_000_000L,
                files =
                    listOf(
                        "encoder_model.onnx" to "https://huggingface.co/mayocream/manga-ocr-onnx/resolve/main/encoder_model.onnx",
                        "decoder_model.onnx" to "https://huggingface.co/mayocream/manga-ocr-onnx/resolve/main/decoder_model.onnx",
                        "vocab.txt" to "https://huggingface.co/mayocream/manga-ocr-onnx/resolve/main/vocab.txt",
                    ),
            ),
        )

    private val downloadMutex = Mutex()
    private val sessionMutex = Mutex()
    private val downloadingMap = ConcurrentHashMap<String, AtomicBoolean>()
    private val progressMap = ConcurrentHashMap<String, AtomicInteger>()
    private val errorMap = ConcurrentHashMap<String, String>()

    @Volatile
    private var ppOcrSession: OrtSession? = null

    @Volatile
    private var ppOcrDict: List<String>? = null

    fun supportsModelId(modelId: String): Boolean = specs.any { it.id == modelId }

    private fun modelDir(modelId: String): File = File(applicationDirs.dataRoot, "bin/ai-models/$modelId")

    fun isModelInstalled(modelId: String): Boolean {
        val spec = specs.firstOrNull { it.id == modelId } ?: return false
        val dir = modelDir(modelId)
        val mainFile = File(dir, spec.files.first().first)
        return mainFile.isFile && mainFile.length() >= spec.minValidSizeBytes
    }

    fun isAnyOcrInstalled(): Boolean = isModelInstalled(MODEL_PP_OCR_REC) || isModelInstalled(MODEL_MANGA_OCR)

    fun getModelStatuses(): List<TranslationModelStatus> =
        specs.map { spec ->
            val dir = modelDir(spec.id)
            val installed = isModelInstalled(spec.id)
            val totalSize =
                if (dir.isDirectory) {
                    spec.files.sumOf { (name, _) -> File(dir, name).takeIf { it.isFile }?.length() ?: 0L }
                } else {
                    0L
                }
            TranslationModelStatus(
                id = spec.id,
                name = spec.name,
                description = spec.description,
                required = false,
                installed = installed,
                downloading = downloadingMap[spec.id]?.get() ?: false,
                downloadProgress = if (installed) 100 else (progressMap[spec.id]?.get() ?: 0),
                sizeBytes = totalSize,
                expectedSizeBytes = spec.expectedSizeBytes,
                executionProvider = OnnxRuntimeHost.getActiveExecutionProvider(),
                lastError = errorMap[spec.id],
            )
        }

    suspend fun downloadModel(modelId: String): TranslationModelStatus {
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

    suspend fun deleteModel(modelId: String): TranslationModelStatus {
        require(supportsModelId(modelId)) { "Unknown OCR model: $modelId" }
        sessionMutex.withLock {
            if (modelId == MODEL_PP_OCR_REC) {
                runCatching { ppOcrSession?.close() }
                ppOcrSession = null
                ppOcrDict = null
            }
        }
        withContext(Dispatchers.IO) {
            modelDir(modelId).deleteRecursively()
        }
        progressMap[modelId]?.set(0)
        errorMap.remove(modelId)
        return getModelStatuses().first { it.id == modelId }
    }

    private suspend fun ensurePpOcrLoaded(): Pair<OrtSession, List<String>> {
        val existingSess = ppOcrSession
        val existingDict = ppOcrDict
        if (existingSess != null && existingDict != null) return existingSess to existingDict

        return sessionMutex.withLock {
            val s2 = ppOcrSession
            val d2 = ppOcrDict
            if (s2 != null && d2 != null) return@withLock s2 to d2

            if (!isModelInstalled(MODEL_PP_OCR_REC)) {
                throw IllegalStateException(
                    "Local OCR model (PP-OCRv4) is not installed. Download it in Settings > AI Models & GPU to use DeepL or Text-only / Offline providers.",
                )
            }
            val env = OnnxRuntimeHost.getOrCreateEnv()
            withContext(Dispatchers.IO) {
                val dir = modelDir(MODEL_PP_OCR_REC)
                val sess = OnnxRuntimeHost.createOrtSession(env, File(dir, "rec.onnx"), preferGpu = true)
                val dictLines =
                    File(dir, "dict.txt")
                        .takeIf { it.isFile }
                        ?.readLines()
                        ?.map { it.trimEnd('\r', '\n') }
                        ?: emptyList()
                // CTC blank token is index 0; dictionary tokens start at index 1
                val fullDict = listOf("") + dictLines + listOf(" ")
                ppOcrSession = sess
                ppOcrDict = fullDict
                sess to fullDict
            }
        }
    }

    /**
     * Recognizes text inside a list of cropped bubble images using the installed local ONNX OCR model.
     * Returns a map of `globalBubbleId -> recognizedText`.
     */
    suspend fun recognizeBubbles(
        items: List<CollageBubbleItem>,
        sourceLang: String,
    ): Map<Int, String> {
        if (items.isEmpty()) return emptyMap()
        val (sess, dict) = ensurePpOcrLoaded()
        val env = OnnxRuntimeHost.getOrCreateEnv()
        val result = LinkedHashMap<Int, String>(items.size)

        OnnxRuntimeHost.inferenceSemaphore.withPermit {
            withContext(Dispatchers.IO) {
                for (item in items) {
                    val crop = extractBubbleCrop(item)
                    val lines = sliceHorizontalTextLines(crop)
                    val recognizedLines =
                        lines.mapNotNull { lineImg ->
                            runCatching { recognizeSingleLinePpOcr(env, sess, dict, lineImg) }
                                .getOrNull()
                                ?.trim()
                                ?.takeIf { it.isNotEmpty() }
                        }
                    val joined = recognizedLines.joinToString(" ").trim()
                    if (joined.isNotEmpty()) {
                        result[item.globalId] = joined
                    }
                }
            }
        }
        return result
    }

    private fun extractBubbleCrop(item: CollageBubbleItem): BufferedImage {
        if (item.customCrop != null) return item.customCrop
        val img = item.pageImage
        val b = item.bubble
        val x1 = (b.x * img.width).roundToInt().coerceIn(0, img.width - 1)
        val y1 = (b.y * img.height).roundToInt().coerceIn(0, img.height - 1)
        val x2 = ((b.x + b.width) * img.width).roundToInt().coerceIn(x1 + 1, img.width)
        val y2 = ((b.y + b.height) * img.height).roundToInt().coerceIn(y1 + 1, img.height)
        return img.getSubimage(x1, y1, x2 - x1, y2 - y1)
    }

    /**
     * Splits a multi-line speech bubble crop into horizontal text-line strips using row ink-density projection.
     */
    private fun sliceHorizontalTextLines(crop: BufferedImage): List<BufferedImage> {
        val w = crop.width
        val h = crop.height
        if (h <= 48 || w <= 16) return listOf(crop)

        val rowDarkCounts = IntArray(h)
        for (y in 0 until h) {
            var dark = 0
            for (x in 0 until w) {
                val rgb = crop.getRGB(x, y)
                val lum = (((rgb shr 16) and 0xFF) * 3 + ((rgb shr 8) and 0xFF) * 6 + (rgb and 0xFF)) / 10
                if (lum < 145) dark++
            }
            rowDarkCounts[y] = dark
        }

        val threshold = max(2, (w * 0.025f).roundToInt())
        val strips = ArrayList<BufferedImage>()
        var inLine = false
        var startY = 0
        for (y in 0 until h) {
            val hasInk = rowDarkCounts[y] >= threshold
            if (hasInk && !inLine) {
                inLine = true
                startY = max(0, y - 2)
            } else if (!hasInk && inLine) {
                inLine = false
                val endY = min(h, y + 2)
                if (endY - startY >= 10) {
                    strips.add(crop.getSubimage(0, startY, w, endY - startY))
                }
            }
        }
        if (inLine && h - startY >= 10) {
            strips.add(crop.getSubimage(0, startY, w, h - startY))
        }
        return if (strips.isEmpty()) listOf(crop) else strips
    }

    private fun recognizeSingleLinePpOcr(
        env: ai.onnxruntime.OrtEnvironment,
        sess: OrtSession,
        dict: List<String>,
        lineImg: BufferedImage,
    ): String {
        val targetH = 48
        val aspect = lineImg.width.toFloat() / lineImg.height.toFloat().coerceAtLeast(1f)
        val targetW = (targetH * aspect).roundToInt().coerceIn(32, 640)

        val resized = BufferedImage(targetW, targetH, BufferedImage.TYPE_INT_RGB)
        val g = resized.createGraphics()
        try {
            g.color = Color.WHITE
            g.fillRect(0, 0, targetW, targetH)
            g.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BILINEAR)
            g.drawImage(lineImg, 0, 0, targetW, targetH, null)
        } finally {
            g.dispose()
        }

        val pixels = IntArray(targetW * targetH)
        resized.getRGB(0, 0, targetW, targetH, pixels, 0, targetW)

        val plane = targetW * targetH
        val inputData = FloatArray(3 * plane)
        for (i in 0 until plane) {
            val rgb = pixels[i]
            // PP-OCR normalization: (pixel / 255.0 - 0.5) / 0.5 => [-1, 1]
            inputData[i] = (((rgb shr 16) and 0xFF) / 127.5f) - 1.0f
            inputData[plane + i] = (((rgb shr 8) and 0xFF) / 127.5f) - 1.0f
            inputData[2 * plane + i] = ((rgb and 0xFF) / 127.5f) - 1.0f
        }

        val inputName = sess.inputNames.first()
        val shape = longArrayOf(1, 3, targetH.toLong(), targetW.toLong())
        OnnxTensor.createTensor(env, FloatBuffer.wrap(inputData), shape).use { tensor ->
            sess.run(mapOf(inputName to tensor)).use { results ->
                val outTensor = results[0] as? OnnxTensor ?: return ""
                val outShape = outTensor.info.shape
                if (outShape.size != 3) return ""
                val timeSteps = outShape[1].toInt()
                val vocabSize = outShape[2].toInt()
                val fb = outTensor.floatBuffer
                val flat = FloatArray(fb.remaining())
                fb.get(flat)
                return ctcGreedyDecode(flat, timeSteps, vocabSize, dict)
            }
        }
    }

    internal fun ctcGreedyDecode(
        logits: FloatArray,
        timeSteps: Int,
        vocabSize: Int,
        dict: List<String>,
    ): String {
        val sb = StringBuilder()
        var prevIdx = -1
        for (t in 0 until timeSteps) {
            val base = t * vocabSize
            var bestIdx = 0
            var bestVal = Float.NEGATIVE_INFINITY
            for (c in 0 until vocabSize) {
                val v = logits[base + c]
                if (v > bestVal) {
                    bestVal = v
                    bestIdx = c
                }
            }
            if (bestIdx != 0 && bestIdx != prevIdx && bestIdx < dict.size) {
                sb.append(dict[bestIdx])
            }
            prevIdx = bestIdx
        }
        return sb.toString()
    }
}
