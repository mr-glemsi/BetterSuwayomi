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
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.FloatBuffer
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.Base64
import java.util.BitSet
import java.util.concurrent.atomic.AtomicBoolean
import javax.imageio.ImageIO
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sqrt

/**
 * Local ONNX speech-bubble / text-block detector using `comic-text-detector` (~90 MB),
 * running on DirectML GPU (Windows), CoreML (macOS), or multi-threaded CPU via [OnnxRuntimeHost].
 */
object BubbleDetectorService {
    private val logger = KotlinLogging.logger {}
    private val applicationDirs: ApplicationDirs by lazy { Injekt.get() }
    private val networkHelper: NetworkHelper by lazy { Injekt.get() }

    const val MODEL_COMIC_TEXT_DETECTOR = "comic-text-detector"
    private const val MODEL_FILE_NAME = "comictextdetector.pt.onnx"
    private const val MODEL_DOWNLOAD_URL =
        "https://github.com/zyddnys/manga-image-translator/releases/download/beta-0.3/comictextdetector.pt.onnx"
    private const val EXPECTED_SIZE_BYTES = 94_700_000L // ~90.3 MB
    private const val MIN_VALID_SIZE_BYTES = 50_000_000L

    private const val INPUT_SIZE = 1024
    private const val CONF_THRESHOLD = 0.30f
    private const val NMS_IOU_THRESHOLD = 0.40f
    private const val MAX_BUBBLES_PER_PAGE = 64
    private val BYTE_TO_UNIT_FLOAT = FloatArray(256) { it / 255.0f }

    private val sessionMutex = Mutex()
    private val downloadMutex = Mutex()

    @Volatile
    private var session: OrtSession? = null

    private val downloading = AtomicBoolean(false)
    private val downloadProgress = AtomicInteger(0)

    @Volatile
    private var lastDownloadError: String? = null

    fun modelDir(): File = File(applicationDirs.dataRoot, "bin/ai-models/$MODEL_COMIC_TEXT_DETECTOR")

    fun modelFile(): File = File(modelDir(), MODEL_FILE_NAME)

    fun isModelInstalled(): Boolean = modelFile().let { it.isFile && it.length() >= MIN_VALID_SIZE_BYTES }

    fun getModelStatuses(): List<OcrModelStatus> {
        val file = modelFile()
        val installed = isModelInstalled()
        return listOf(
            OcrModelStatus(
                id = MODEL_COMIC_TEXT_DETECTOR,
                name = "Comic Text Detector (ONNX)",
                description = "Fast local speech-bubble and text-box detector (~90 MB, DirectML GPU / CPU).",
                required = true,
                installed = installed,
                downloading = downloading.get(),
                downloadProgress = if (installed) 100 else downloadProgress.get(),
                sizeBytes = if (file.isFile) file.length() else 0L,
                expectedSizeBytes = EXPECTED_SIZE_BYTES,
                executionProvider = OnnxRuntimeHost.getActiveExecutionProvider(),
                lastError = lastDownloadError,
            ),
        )
    }

    suspend fun downloadModel(modelId: String): OcrModelStatus {
        require(modelId == MODEL_COMIC_TEXT_DETECTOR) { "Unknown OCR model: $modelId" }
        if (isModelInstalled()) return getModelStatuses().first()

        return downloadMutex.withLock {
            if (isModelInstalled()) return@withLock getModelStatuses().first()
            downloading.set(true)
            downloadProgress.set(0)
            lastDownloadError = null
            try {
                withContext(Dispatchers.IO) {
                    val dir = modelDir()
                    dir.mkdirs()
                    val target = modelFile()
                    val staging = File(dir, "$MODEL_FILE_NAME.tmp")
                    try {
                        val request = Request.Builder().url(MODEL_DOWNLOAD_URL).build()
                        networkHelper.client.newCall(request).execute().use { resp ->
                            if (!resp.isSuccessful) {
                                throw IllegalStateException("HTTP ${resp.code} downloading comic-text-detector")
                            }
                            val totalBytes = resp.body.contentLength().takeIf { it > 0L } ?: EXPECTED_SIZE_BYTES
                            var downloaded = 0L
                            resp.body.byteStream().use { input ->
                                staging.outputStream().buffered().use { output ->
                                    val buffer = ByteArray(64 * 1024)
                                    while (true) {
                                        val read = input.read(buffer)
                                        if (read <= 0) break
                                        output.write(buffer, 0, read)
                                        downloaded += read
                                        val pct = ((downloaded * 100L) / totalBytes).toInt().coerceIn(0, 99)
                                        downloadProgress.set(pct)
                                    }
                                }
                            }
                        }
                        if (staging.length() < MIN_VALID_SIZE_BYTES) {
                            throw IllegalStateException(
                                "Downloaded model file is unexpectedly small (${staging.length()} bytes)",
                            )
                        }
                        Files.move(staging.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING)
                        downloadProgress.set(100)
                        logger.info { "Downloaded comic-text-detector ONNX (${target.length()} bytes)" }
                    } finally {
                        if (staging.exists()) staging.delete()
                    }
                }
            } catch (e: Exception) {
                lastDownloadError = e.message ?: "Download failed"
                logger.warn(e) { "Failed to download comic-text-detector" }
                throw e
            } finally {
                downloading.set(false)
            }
            getModelStatuses().first()
        }
    }

    suspend fun deleteModel(modelId: String): OcrModelStatus {
        require(modelId == MODEL_COMIC_TEXT_DETECTOR) { "Unknown translation model: $modelId" }
        sessionMutex.withLock {
            runCatching { session?.close() }
            session = null
        }
        withContext(Dispatchers.IO) {
            modelFile().delete()
        }
        downloadProgress.set(0)
        lastDownloadError = null
        return getModelStatuses().first()
    }

    private suspend fun ensureSessionLoaded(): OrtSession {
        session?.let { return it }
        return sessionMutex.withLock {
            session?.let { return@withLock it }
            if (!isModelInstalled()) {
                throw IllegalStateException("Bubble detector model is not installed. Download it in Settings > AI Models & GPU.")
            }
            val env = OnnxRuntimeHost.getOrCreateEnv()
            withContext(Dispatchers.IO) {
                val created = OnnxRuntimeHost.createOrtSession(env, modelFile(), preferGpu = true)
                session = created
                logger.info { "Loaded comic-text-detector on ${OnnxRuntimeHost.getActiveExecutionProvider()}" }
                created
            }
        }
    }

    /**
     * Detects speech bubbles / text blocks on [image], samples their background & contrast colors,
     * and returns them ordered according to [readingMode] ("RTL" for manga, "LTR"/"WEBTOON" otherwise).
     */
    suspend fun detectBubbles(
        image: BufferedImage,
        readingMode: String = "RTL",
        includeMasks: Boolean = false,
    ): List<DetectedBubble> {
        val ortSession = ensureSessionLoaded()
        val env = OnnxRuntimeHost.getOrCreateEnv()

        val origW = image.width
        val origH = image.height
        if (origW <= 0 || origH <= 0) return emptyList()

        // Tall vertical webtoon strips: collect overlapping vertical windows and pack 2 non-blank windows
        // side-by-side into each 1024x1024 GPU forward pass (~3.5-4x faster while preserving full detection quality).
        val isTallStrip = !includeMasks && origH > (origW * 1.6f).roundToInt()
        val (nmsFiltered, segMaskForMasks, singleTileScale) =
            if (isTallStrip) {
                val windowH = max(origW, (origW * 1.95f).roundToInt()).coerceAtMost(origH)
                val stepY = max(1, (windowH * 0.76f).roundToInt())
                val windows = ArrayList<TileWindow>()
                var yStart = 0
                while (yStart < origH) {
                    val isLastTile = yStart + windowH >= origH
                    val actualStart = if (isLastTile) max(0, origH - windowH) else yStart
                    val yEnd = min(origH, actualStart + windowH)
                    val tileH = yEnd - actualStart
                    if (tileH < 64) break
                    val tile = image.getSubimage(0, actualStart, origW, tileH)
                    if (!isBlankTile(tile)) {
                        windows.add(TileWindow(actualStart, tileH))
                    }
                    if (isLastTile || yEnd >= origH) break
                    yStart += stepY
                }
                val (allDetections, segWindows) = runDetectorOnPackedWindows(ortSession, env, image, windows)
                val afterNms = applyNms(allDetections, NMS_IOU_THRESHOLD)
                val resolved =
                    resolveContainerAndDoubleLobeBoxes(afterNms, segWindows, origW, origH)
                        .take(MAX_BUBBLES_PER_PAGE)
                Triple(resolved, null, 1f)
            } else {
                val (rawDetections, segMask, segBitmask) = runDetectorOnTile(ortSession, env, image, extractMask = includeMasks)
                val scale = min(INPUT_SIZE.toFloat() / origW.toFloat(), INPUT_SIZE.toFloat() / origH.toFloat())
                val afterNms = applyNms(rawDetections, NMS_IOU_THRESHOLD)
                val resolved =
                    if (!includeMasks && segBitmask != null) {
                        val singleWindow = listOf(SegWindowMask(0, origH, 0f, scale, segBitmask))
                        resolveContainerAndDoubleLobeBoxes(afterNms, singleWindow, origW, origH)
                    } else {
                        afterNms
                    }.take(MAX_BUBBLES_PER_PAGE)
                Triple(resolved, segMask, scale)
            }

        val refinedBoxes =
            if (includeMasks && segMaskForMasks != null) {
                nmsFiltered.flatMap { box -> refineAndSplitWithSegMask(box, segMaskForMasks, singleTileScale, origW, origH) }
            } else {
                // For selectable OCR, preserve the FULL detected speech bubble box (lightly padded)
                // so multi-line dialogue is never trimmed down to a single line.
                nmsFiltered.map { box ->
                    val padX = box.width * 0.03f
                    val padY = box.height * 0.04f
                    val nx = (box.x - padX).coerceIn(0f, 1f)
                    val ny = (box.y - padY).coerceIn(0f, 1f)
                    val nx2 = (box.x + box.width + padX).coerceIn(nx, 1f)
                    val ny2 = (box.y + box.height + padY).coerceIn(ny, 1f)
                    box.copy(x = nx, y = ny, width = nx2 - nx, height = ny2 - ny) to emptyList<NormalizedRect>()
                }
            }

        val enriched =
            refinedBoxes.mapNotNull { (box, eraseRects) ->
                val sample = sampleBubbleColors(image, box)
                // Skip tiny or extremely noisy non-bubble artifacts when confidence is borderline
                val areaRatio = box.width * box.height
                val minArea = if (isTallStrip) 0.00012f else 0.00035f
                if (areaRatio < minArea || (sample.bgVariance > 78f && box.confidence < 0.50f)) {
                    null
                } else {
                    val maskUrl =
                        if (includeMasks) {
                            buildOutlineSafeMaskPngDataUrl(image, box, segMaskForMasks, singleTileScale, sample.bgColorHex)
                        } else {
                            null
                        }
                    DetectedBubble(
                        id = 0,
                        x = box.x,
                        y = box.y,
                        width = box.width,
                        height = box.height,
                        confidence = box.confidence,
                        bgColorHex = sample.bgColorHex,
                        bgGradientEndHex = null,
                        textColorHex = sample.textColorHex,
                        bgVariance = sample.bgVariance,
                        isDarkBg = sample.isDarkBg,
                        eraseRects = if (!includeMasks || maskUrl != null) emptyList() else eraseRects,
                        maskDataUrl = maskUrl,
                    )
                }
            }

        return sortBubblesInReadingOrder(enriched, readingMode)
    }

    /**
     * Quickly detects solid white/black/flat webtoon spacer tiles via a 16x16 luminance sample
     * so we skip running ONNX on empty gaps (30-40% faster on tall webtoon strips).
     */
    internal fun isBlankTile(tile: BufferedImage): Boolean {
        val w = tile.width
        val h = tile.height
        if (w <= 0 || h <= 0) return true
        val steps = 16
        var minLum = 255
        var maxLum = 0
        for (sy in 0 until steps) {
            val y = ((sy + 0.5f) * h / steps).toInt().coerceIn(0, h - 1)
            for (sx in 0 until steps) {
                val x = ((sx + 0.5f) * w / steps).toInt().coerceIn(0, w - 1)
                val rgb = tile.getRGB(x, y)
                val lum = (((rgb shr 16) and 0xFF) * 3 + ((rgb shr 8) and 0xFF) * 6 + (rgb and 0xFF)) / 10
                if (lum < minLum) minLum = lum
                if (lum > maxLum) maxLum = lum
                if (maxLum - minLum >= 18) return false
            }
        }
        return true
    }

    private data class TileWindow(
        val yStart: Int,
        val tileH: Int,
    )

    private data class CanvasBox(
        val cx: Float,
        val cy: Float,
        val bw: Float,
        val bh: Float,
        val confidence: Float,
    )

    private fun runSessionForBlkAndSeg(
        ortSession: OrtSession,
        inputs: Map<String, OnnxTensor>,
        extractFullOutputs: Boolean,
    ): OrtSession.Result =
        if (!extractFullOutputs && ortSession.outputNames.contains("blk")) {
            val wanted =
                if (ortSession.outputNames.contains("seg")) {
                    setOf("blk", "seg")
                } else {
                    setOf("blk")
                }
            ortSession.run(inputs, wanted)
        } else {
            ortSession.run(inputs)
        }

    /**
     * Packs up to 2 vertical strip windows side-by-side into a single 1024x1024 canvas
     * (separated by a 32px black gutter) and reuses scratch buffers across pairs to minimize
     * GPU forward passes and GC pressure. Also captures compact 1-bit `seg` masks (~128 KB/pair)
     * so overlapping double-lobe container detections can be cleanly separated at zero extra GPU cost.
     */
    private suspend fun runDetectorOnPackedWindows(
        ortSession: OrtSession,
        env: ai.onnxruntime.OrtEnvironment,
        image: BufferedImage,
        windows: List<TileWindow>,
    ): Pair<List<RawBox>, List<SegWindowMask>> {
        if (windows.isEmpty()) return emptyList<RawBox>() to emptyList()
        val origW = image.width
        val origH = image.height
        val gutter = 32
        val slotMaxW = (INPUT_SIZE - gutter) / 2 // 496px per half
        val rightOffX = slotMaxW + gutter // 528px
        val splitMidX = slotMaxW + gutter / 2f // 512px

        val planeSize = INPUT_SIZE * INPUT_SIZE
        val canvas = BufferedImage(INPUT_SIZE, INPUT_SIZE, BufferedImage.TYPE_INT_RGB)
        val canvasPixels = (canvas.raster.dataBuffer as DataBufferInt).data
        val inputData = FloatArray(3 * planeSize)
        val inputName = ortSession.inputNames.first()
        val tensorShape = longArrayOf(1, 3, INPUT_SIZE.toLong(), INPUT_SIZE.toLong())
        val allBoxes = ArrayList<RawBox>(32)
        val segWindows = ArrayList<SegWindowMask>(windows.size)

        fun mapCanvasBoxToWindow(
            cb: CanvasBox,
            win: TileWindow,
            offX: Float,
            scale: Float,
            segWinIdx: Int,
        ): RawBox? {
            val localCx = (cb.cx - offX) / scale
            val localCy = cb.cy / scale
            val localW = cb.bw / scale
            val localH = cb.bh / scale

            val x1 = (localCx - localW / 2f).coerceIn(0f, origW.toFloat())
            val y1 = (localCy - localH / 2f).coerceIn(0f, win.tileH.toFloat())
            val x2 = (localCx + localW / 2f).coerceIn(0f, origW.toFloat())
            val y2 = (localCy + localH / 2f).coerceIn(0f, win.tileH.toFloat())
            val normW = (x2 - x1) / origW.toFloat()
            val normTileH = (y2 - y1) / win.tileH.toFloat()
            if (normW <= 0.008f || normTileH <= 0.008f) return null

            val tileY1Norm = y1 / win.tileH.toFloat()
            val tileY2Norm = y2 / win.tileH.toFloat()
            val touchesTop = win.yStart > 0 && tileY1Norm <= 0.04f
            val touchesBottom = (win.yStart + win.tileH) < origH && tileY2Norm >= 0.96f

            val absY1 = ((win.yStart + y1) / origH.toFloat()).coerceIn(0f, 1f)
            val absY2 = ((win.yStart + y2) / origH.toFloat()).coerceIn(absY1, 1f)
            return RawBox(
                x = x1 / origW.toFloat(),
                y = absY1,
                width = normW,
                height = (absY2 - absY1).coerceIn(0.005f, 1f),
                confidence = cb.confidence,
                touchesInternalEdge = touchesTop || touchesBottom,
                segWindowIdx = segWinIdx,
            )
        }

        var idx = 0
        while (idx < windows.size) {
            val leftWin = windows[idx]
            val rightWin = if (idx + 1 < windows.size) windows[idx + 1] else null
            idx += 2

            val leftMaxW = if (rightWin != null) slotMaxW else INPUT_SIZE
            val scale0 = min(leftMaxW.toFloat() / origW.toFloat(), INPUT_SIZE.toFloat() / leftWin.tileH.toFloat())
            val drawW0 = max(1, (origW * scale0).roundToInt())
            val drawH0 = max(1, (leftWin.tileH * scale0).roundToInt())

            val scale1 =
                if (rightWin != null) {
                    min(slotMaxW.toFloat() / origW.toFloat(), INPUT_SIZE.toFloat() / rightWin.tileH.toFloat())
                } else {
                    1f
                }
            val drawW1 = if (rightWin != null) max(1, (origW * scale1).roundToInt()) else 0
            val drawH1 = if (rightWin != null) max(1, (rightWin.tileH * scale1).roundToInt()) else 0

            // Prepare canvas and float tensor on CPU OUTSIDE inferenceSemaphore so GPU stays saturated across pages
            withContext(Dispatchers.Default) {
                val g = canvas.createGraphics()
                try {
                    g.color = Color.BLACK
                    g.fillRect(0, 0, INPUT_SIZE, INPUT_SIZE)
                    g.setRenderingHint(
                        RenderingHints.KEY_INTERPOLATION,
                        RenderingHints.VALUE_INTERPOLATION_BILINEAR,
                    )
                    g.drawImage(
                        image,
                        0,
                        0,
                        drawW0,
                        drawH0,
                        0,
                        leftWin.yStart,
                        origW,
                        leftWin.yStart + leftWin.tileH,
                        null,
                    )
                    if (rightWin != null) {
                        g.drawImage(
                            image,
                            rightOffX,
                            0,
                            rightOffX + drawW1,
                            drawH1,
                            0,
                            rightWin.yStart,
                            origW,
                            rightWin.yStart + rightWin.tileH,
                            null,
                        )
                    }
                } finally {
                    g.dispose()
                }

                val lut = BYTE_TO_UNIT_FLOAT
                val plane2 = planeSize * 2
                for (i in 0 until planeSize) {
                    val rgb = canvasPixels[i]
                    inputData[i] = lut[(rgb ushr 16) and 0xFF]
                    inputData[planeSize + i] = lut[(rgb ushr 8) and 0xFF]
                    inputData[plane2 + i] = lut[rgb and 0xFF]
                }
            }

            val (canvasBoxes, pairBitmask) =
                OnnxRuntimeHost.inferenceSemaphore.withPermit {
                    withContext(Dispatchers.IO) {
                        OnnxTensor.createTensor(env, FloatBuffer.wrap(inputData), tensorShape).use { tensor ->
                            runSessionForBlkAndSeg(ortSession, mapOf(inputName to tensor), extractFullOutputs = false).use { results ->
                                parseRawCanvasBoxes(results) to extractSegBitmask(results)
                            }
                        }
                    }
                }

            val leftSegIdx =
                if (pairBitmask != null) {
                    segWindows.add(SegWindowMask(leftWin.yStart, leftWin.tileH, 0f, scale0, pairBitmask))
                    segWindows.lastIndex
                } else {
                    -1
                }
            val rightSegIdx =
                if (rightWin != null && pairBitmask != null) {
                    segWindows.add(SegWindowMask(rightWin.yStart, rightWin.tileH, rightOffX.toFloat(), scale1, pairBitmask))
                    segWindows.lastIndex
                } else {
                    -1
                }

            for (cb in canvasBoxes) {
                if (rightWin == null || cb.cx < splitMidX) {
                    mapCanvasBoxToWindow(cb, leftWin, 0f, scale0, leftSegIdx)?.let(allBoxes::add)
                } else {
                    mapCanvasBoxToWindow(cb, rightWin, rightOffX.toFloat(), scale1, rightSegIdx)?.let(allBoxes::add)
                }
            }
        }
        return allBoxes to segWindows
    }

    private suspend fun runDetectorOnTile(
        ortSession: OrtSession,
        env: ai.onnxruntime.OrtEnvironment,
        tile: BufferedImage,
        extractMask: Boolean,
    ): Triple<List<RawBox>, SegMaskData?, SegBitmask?> {
        val tileW = tile.width
        val tileH = tile.height
        val scale = min(INPUT_SIZE.toFloat() / tileW.toFloat(), INPUT_SIZE.toFloat() / tileH.toFloat())
        val resizedW = max(1, (tileW * scale).roundToInt())
        val resizedH = max(1, (tileH * scale).roundToInt())

        val planeSize = INPUT_SIZE * INPUT_SIZE
        val inputData =
            withContext(Dispatchers.Default) {
                val canvas = BufferedImage(INPUT_SIZE, INPUT_SIZE, BufferedImage.TYPE_INT_RGB)
                val g = canvas.createGraphics()
                try {
                    g.color = Color.BLACK
                    g.fillRect(0, 0, INPUT_SIZE, INPUT_SIZE)
                    g.setRenderingHint(
                        RenderingHints.KEY_INTERPOLATION,
                        RenderingHints.VALUE_INTERPOLATION_BILINEAR,
                    )
                    g.drawImage(tile, 0, 0, resizedW, resizedH, null)
                } finally {
                    g.dispose()
                }
                val canvasPixels = (canvas.raster.dataBuffer as DataBufferInt).data
                val data = FloatArray(3 * planeSize)
                val lut = BYTE_TO_UNIT_FLOAT
                val plane2 = planeSize * 2
                for (i in 0 until planeSize) {
                    val rgb = canvasPixels[i]
                    data[i] = lut[(rgb ushr 16) and 0xFF]
                    data[planeSize + i] = lut[(rgb ushr 8) and 0xFF]
                    data[plane2 + i] = lut[rgb and 0xFF]
                }
                data
            }

        return OnnxRuntimeHost.inferenceSemaphore.withPermit {
            withContext(Dispatchers.IO) {
                val inputName = ortSession.inputNames.first()
                val tensorShape = longArrayOf(1, 3, INPUT_SIZE.toLong(), INPUT_SIZE.toLong())
                OnnxTensor.createTensor(env, FloatBuffer.wrap(inputData), tensorShape).use { tensor ->
                    runSessionForBlkAndSeg(ortSession, mapOf(inputName to tensor), extractFullOutputs = extractMask).use { results ->
                        val mask = if (extractMask) extractSegMask(results) else null
                        val bitmask = if (!extractMask) extractSegBitmask(results) else null
                        val segIdx = if (bitmask != null) 0 else -1
                        val boxes = parseBlkDetections(results, scale, tileW, tileH, segIdx)
                        Triple(boxes, mask, bitmask)
                    }
                }
            }
        }
    }

    internal data class RawBox(
        val x: Float,
        val y: Float,
        val width: Float,
        val height: Float,
        val confidence: Float,
        val touchesInternalEdge: Boolean = false,
        val segWindowIdx: Int = -1,
    )

    internal class SegBitmask(
        val bits: BitSet,
        val width: Int,
        val height: Int,
    ) {
        fun isText(
            x: Int,
            y: Int,
        ): Boolean = x in 0 until width && y in 0 until height && bits.get(y * width + x)
    }

    internal data class SegWindowMask(
        val yStart: Int,
        val tileH: Int,
        val offX: Float,
        val scale: Float,
        val bitmask: SegBitmask,
    )

    private data class SegMaskData(
        val data: FloatArray,
        val width: Int,
        val height: Int,
        val threshold: Float,
    )

    private fun extractSegBitmask(results: OrtSession.Result): SegBitmask? {
        val segData = extractSegMask(results) ?: return null
        // Slightly stricter threshold (0.25 vs 0.20) keeps crisp letter masks without leaking faint bubble outlines
        val thr = if (segData.threshold > 2.0f) segData.threshold else 0.25f
        val bits = BitSet(segData.data.size)
        for (i in segData.data.indices) {
            if (segData.data[i] >= thr) {
                bits.set(i)
            }
        }
        return SegBitmask(bits = bits, width = segData.width, height = segData.height)
    }

    private fun extractSegMask(results: OrtSession.Result): SegMaskData? {
        val segTensor =
            results.get("seg").orElseGet {
                results.firstOrNull { entry ->
                    val tensor = entry.value as? OnnxTensor ?: return@firstOrNull false
                    val shape = tensor.info.shape
                    shape.size == 4 && shape[1] == 1L && shape[2] >= 128L && shape[3] >= 128L
                }?.value
            } as? OnnxTensor ?: return null
        val shape = segTensor.info.shape
        val h = shape[2].toInt()
        val w = shape[3].toInt()
        val fb = segTensor.floatBuffer
        val flat = FloatArray(fb.remaining())
        fb.get(flat)
        if (flat.size != w * h) return null

        var maxSample = 0f
        var i = 0
        while (i < flat.size) {
            if (flat[i] > maxSample) maxSample = flat[i]
            i += 64
        }
        val threshold = if (maxSample > 2.0f) 55f else 0.20f
        return SegMaskData(data = flat, width = w, height = h, threshold = threshold)
    }

    /**
     * Uses the pixel-level `seg` text mask inside [box] to:
     * 1. Split connected double-lobe bubbles (e.g. upper-left + lower-right lobes) into separate bubbles
     *    so the curved black outline between lobes is never painted over.
     * 2. Produce dilated line-by-line [NormalizedRect] erase masks covering 100% of old letters/dots
     *    without touching the surrounding speech bubble border.
     */
    private fun refineAndSplitWithSegMask(
        box: RawBox,
        segMask: SegMaskData,
        scale: Float,
        origW: Int,
        origH: Int,
    ): List<Pair<RawBox, List<NormalizedRect>>> {
        val sxScale = segMask.width.toFloat() / INPUT_SIZE.toFloat()
        val syScale = segMask.height.toFloat() / INPUT_SIZE.toFloat()
        val effScaleX = scale * sxScale
        val effScaleY = scale * syScale

        val mx1 = (box.x * origW * effScaleX).roundToInt().coerceIn(0, segMask.width - 1)
        val my1 = (box.y * origH * effScaleY).roundToInt().coerceIn(0, segMask.height - 1)
        val mx2 = ((box.x + box.width) * origW * effScaleX).roundToInt().coerceIn(mx1 + 1, segMask.width)
        val my2 = ((box.y + box.height) * origH * effScaleY).roundToInt().coerceIn(my1 + 1, segMask.height)

        data class LineBand(val y1: Int, val y2: Int, val x1: Int, val x2: Int)

        val bands = ArrayList<LineBand>()
        var inBand = false
        var bandY1 = my1
        var bandX1 = mx2
        var bandX2 = mx1

        for (y in my1 until my2) {
            val rowOff = y * segMask.width
            var rowMinX = mx2
            var rowMaxX = mx1
            var count = 0
            for (x in mx1 until mx2) {
                if (segMask.data[rowOff + x] >= segMask.threshold) {
                    if (x < rowMinX) rowMinX = x
                    if (x > rowMaxX) rowMaxX = x
                    count++
                }
            }
            if (count >= 2) {
                if (!inBand) {
                    inBand = true
                    bandY1 = y
                    bandX1 = rowMinX
                    bandX2 = rowMaxX
                } else {
                    if (rowMinX < bandX1) bandX1 = rowMinX
                    if (rowMaxX > bandX2) bandX2 = rowMaxX
                }
            } else if (inBand) {
                inBand = false
                if (y - bandY1 >= 2 && bandX2 > bandX1) {
                    bands.add(LineBand(bandY1, y, bandX1, bandX2 + 1))
                }
            }
        }
        if (inBand && my2 - bandY1 >= 2 && bandX2 > bandX1) {
            bands.add(LineBand(bandY1, my2, bandX1, bandX2 + 1))
        }

        if (bands.isEmpty()) {
            return listOf(box to emptyList())
        }

        val clusters = ArrayList<MutableList<LineBand>>()
        for (band in bands) {
            val prevCluster = clusters.lastOrNull()
            if (prevCluster == null) {
                clusters.add(mutableListOf(band))
                continue
            }
            val last = prevCluster.last()
            val vGap = band.y1 - last.y2
            val prevAvgCenterX = prevCluster.map { (it.x1 + it.x2) / 2.0 }.average()
            val curCenterX = (band.x1 + band.x2) / 2.0
            val boxWidthMask = (mx2 - mx1).coerceAtLeast(1).toDouble()
            val xShiftRatio = abs(curCenterX - prevAvgCenterX) / boxWidthMask

            val gapThreshold = max(4, (6f * syScale).roundToInt())
            val bigGapThreshold = max(14, (24f * syScale).roundToInt())
            if ((vGap >= gapThreshold && xShiftRatio >= 0.16) || vGap >= bigGapThreshold) {
                clusters.add(mutableListOf(band))
            } else {
                prevCluster.add(band)
            }
        }

        val padMaskX = max(4, (7f * sxScale).roundToInt())
        val padMaskY = max(4, (6f * syScale).roundToInt())
        return clusters.map { cluster ->
            val eraseRects =
                cluster.map { lb ->
                    val ex1 = ((lb.x1 - padMaskX).coerceAtLeast(0) / effScaleX / origW).coerceIn(0f, 1f)
                    val ey1 = ((lb.y1 - padMaskY).coerceAtLeast(0) / effScaleY / origH).coerceIn(0f, 1f)
                    val ex2 = ((lb.x2 + padMaskX).coerceAtMost(segMask.width) / effScaleX / origW).coerceIn(ex1, 1f)
                    val ey2 = ((lb.y2 + padMaskY).coerceAtMost(segMask.height) / effScaleY / origH).coerceIn(ey1, 1f)
                    NormalizedRect(
                        x = ex1,
                        y = ey1,
                        width = (ex2 - ex1).coerceAtLeast(0.002f),
                        height = (ey2 - ey1).coerceAtLeast(0.002f),
                    )
                }
            val cx1 = eraseRects.minOf { it.x }
            val cy1 = eraseRects.minOf { it.y }
            val cx2 = eraseRects.maxOf { it.x + it.width }
            val cy2 = eraseRects.maxOf { it.y + it.height }
            val subBox =
                RawBox(
                    x = cx1,
                    y = cy1,
                    width = (cx2 - cx1).coerceAtLeast(0.01f),
                    height = (cy2 - cy1).coerceAtLeast(0.01f),
                    confidence = box.confidence,
                )
            subBox to eraseRects
        }
    }

    /**
     * Generates a compact transparent PNG mask (data URL) covering ONLY the original text pixels
     * inside [box] using the ONNX `seg` mask, with outline-safe dilation that stops strictly at
     * the speech bubble's drawn border so oval/curved outlines are never notched or erased.
     */
    private fun buildOutlineSafeMaskPngDataUrl(
        image: BufferedImage,
        box: RawBox,
        segMask: SegMaskData?,
        scale: Float,
        bgColorHex: String,
    ): String? {
        if (segMask == null) return null
        val origW = image.width
        val origH = image.height
        val bx = (box.x * origW).roundToInt().coerceIn(0, origW - 1)
        val by = (box.y * origH).roundToInt().coerceIn(0, origH - 1)
        val bw = (box.width * origW).roundToInt().coerceIn(1, origW - bx)
        val bh = (box.height * origH).roundToInt().coerceIn(1, origH - by)
        if (bw < 6 || bh < 6) return null

        val maxMaskDim = 260
        val maskScale = min(1f, maxMaskDim.toFloat() / max(bw, bh).toFloat())
        val mw = (bw * maskScale).roundToInt().coerceAtLeast(8)
        val mh = (bh * maskScale).roundToInt().coerceAtLeast(8)

        val parsedBg = runCatching { Color.decode(bgColorHex) }.getOrElse { Color.WHITE }
        val bgR = parsedBg.red
        val bgG = parsedBg.green
        val bgB = parsedBg.blue
        val opaqueBgArgb = (0xFF shl 24) or (bgR shl 16) or (bgG shl 8) or bgB

        val sxScale = segMask.width.toFloat() / INPUT_SIZE.toFloat()
        val syScale = segMask.height.toFloat() / INPUT_SIZE.toFloat()
        val effScaleX = scale * sxScale
        val effScaleY = scale * syScale
        val coreThr = segMask.threshold
        val softThr = segMask.threshold * 0.35f

        val size = mw * mh
        val coreText = BooleanArray(size)
        val softText = BooleanArray(size)
        val bgLike = BooleanArray(size)
        var coreCount = 0

        for (py in 0 until mh) {
            val imgY = (by + ((py + 0.5f) * bh / mh)).toInt().coerceIn(0, origH - 1)
            val segY = (imgY * effScaleY).roundToInt().coerceIn(0, segMask.height - 1)
            val segRowOff = segY * segMask.width
            val rowOff = py * mw
            for (px in 0 until mw) {
                val imgX = (bx + ((px + 0.5f) * bw / mw)).toInt().coerceIn(0, origW - 1)
                val segX = (imgX * effScaleX).roundToInt().coerceIn(0, segMask.width - 1)
                val segVal = segMask.data[segRowOff + segX]
                val idx = rowOff + px
                if (segVal >= coreThr) {
                    coreText[idx] = true
                    softText[idx] = true
                    coreCount++
                } else if (segVal >= softThr) {
                    softText[idx] = true
                }
                val rgb = image.getRGB(imgX, imgY)
                val r = (rgb shr 16) and 0xFF
                val g = (rgb shr 8) and 0xFF
                val b = rgb and 0xFF
                val dist = abs(r - bgR) + abs(g - bgG) + abs(b - bgB)
                if (dist <= 68) {
                    bgLike[idx] = true
                }
            }
        }
        if (coreCount == 0) return null

        val maskImg = BufferedImage(mw, mh, BufferedImage.TYPE_INT_ARGB)
        val dilateRadius = 4
        var paintedCount = 0

        for (py in 0 until mh) {
            val rowOff = py * mw
            for (px in 0 until mw) {
                val idx = rowOff + px
                val shouldPaint =
                    if (coreText[idx]) {
                        true
                    } else if (softText[idx] || bgLike[idx]) {
                        var nearCore = false
                        val yMin = max(0, py - dilateRadius)
                        val yMax = min(mh - 1, py + dilateRadius)
                        val xMin = max(0, px - dilateRadius)
                        val xMax = min(mw - 1, px + dilateRadius)
                        loop@ for (ny in yMin..yMax) {
                            val nRow = ny * mw
                            val dy = ny - py
                            for (nx in xMin..xMax) {
                                val dx = nx - px
                                if (dx * dx + dy * dy <= dilateRadius * dilateRadius && coreText[nRow + nx]) {
                                    nearCore = true
                                    break@loop
                                }
                            }
                        }
                        nearCore
                    } else {
                        false
                    }
                if (shouldPaint) {
                    maskImg.setRGB(px, py, opaqueBgArgb)
                    paintedCount++
                }
            }
        }
        if (paintedCount == 0) return null

        return runCatching {
            val baos = ByteArrayOutputStream()
            ImageIO.write(maskImg, "png", baos)
            "data:image/png;base64," + Base64.getEncoder().encodeToString(baos.toByteArray())
        }.getOrNull()
    }

    private fun parseRawCanvasBoxes(results: OrtSession.Result): List<CanvasBox> {
        // comictextdetector.pt.onnx outputs: "blk" [1, N, 7] (cx, cy, w, h, obj_conf, cls0, cls1)
        val blkValue =
            results.get("blk").orElseGet {
                results.firstOrNull { entry ->
                    val tensor = entry.value as? OnnxTensor ?: return@firstOrNull false
                    val shape = tensor.info.shape
                    shape.size == 3 && shape[2] >= 5L
                }?.value
            } as? OnnxTensor ?: return emptyList()

        val shape = blkValue.info.shape
        if (shape.size != 3) return emptyList()
        val numBoxes = shape[1].toInt()
        val stride = shape[2].toInt()
        if (stride < 5 || numBoxes <= 0) return emptyList()

        val fb = blkValue.floatBuffer
        val flat = FloatArray(fb.remaining())
        fb.get(flat)

        val boxes = ArrayList<CanvasBox>(64)
        for (i in 0 until numBoxes) {
            val base = i * stride
            val objConf = flat[base + 4]
            if (objConf < CONF_THRESHOLD) continue

            val clsConf =
                if (stride >= 7) {
                    max(flat[base + 5], flat[base + 6])
                } else if (stride == 6) {
                    flat[base + 5]
                } else {
                    1.0f
                }
            val score = objConf * clsConf
            if (score < CONF_THRESHOLD) continue

            boxes.add(
                CanvasBox(
                    cx = flat[base],
                    cy = flat[base + 1],
                    bw = flat[base + 2],
                    bh = flat[base + 3],
                    confidence = score,
                ),
            )
        }
        return boxes
    }

    private fun parseBlkDetections(
        results: OrtSession.Result,
        scale: Float,
        origW: Int,
        origH: Int,
        segWindowIdx: Int = -1,
    ): List<RawBox> {
        val raw = parseRawCanvasBoxes(results)
        val boxes = ArrayList<RawBox>(raw.size)
        for (cb in raw) {
            val cx = cb.cx / scale
            val cy = cb.cy / scale
            val bw = cb.bw / scale
            val bh = cb.bh / scale

            val x1 = (cx - bw / 2f).coerceIn(0f, origW.toFloat())
            val y1 = (cy - bh / 2f).coerceIn(0f, origH.toFloat())
            val x2 = (cx + bw / 2f).coerceIn(0f, origW.toFloat())
            val y2 = (cy + bh / 2f).coerceIn(0f, origH.toFloat())

            val normW = (x2 - x1) / origW.toFloat()
            val normH = (y2 - y1) / origH.toFloat()
            if (normW <= 0.008f || normH <= 0.008f) continue

            boxes.add(
                RawBox(
                    x = x1 / origW.toFloat(),
                    y = y1 / origH.toFloat(),
                    width = normW,
                    height = normH,
                    confidence = cb.confidence,
                    segWindowIdx = segWindowIdx,
                ),
            )
        }
        return boxes
    }

    internal fun applyNms(
        boxes: List<RawBox>,
        iouThreshold: Float,
    ): List<RawBox> {
        if (boxes.size <= 1) return boxes
        // Prefer complete interior detections over tile-edge-truncated fragments so first/last lines are never chopped off
        val sorted = boxes.sortedWith(compareBy<RawBox> { it.touchesInternalEdge }.thenByDescending { it.confidence })
        val kept = ArrayList<RawBox>(sorted.size)
        for (candidate in sorted) {
            var suppressed = false
            var mergedIdx = -1
            for (i in kept.indices) {
                val existing = kept[i]
                if (computeIoU(candidate, existing) > iouThreshold) {
                    suppressed = true
                    break
                }
                if (candidate.touchesInternalEdge && !existing.touchesInternalEdge && computeContainment(candidate, existing) > 0.50f) {
                    suppressed = true
                    break
                }
                if (candidate.touchesInternalEdge && existing.touchesInternalEdge && shouldMergeEdgeSplit(candidate, existing)) {
                    mergedIdx = i
                    break
                }
            }
            if (mergedIdx >= 0) {
                val existing = kept[mergedIdx]
                val nx1 = min(existing.x, candidate.x)
                val ny1 = min(existing.y, candidate.y)
                val nx2 = max(existing.x + existing.width, candidate.x + candidate.width)
                val ny2 = max(existing.y + existing.height, candidate.y + candidate.height)
                kept[mergedIdx] =
                    existing.copy(
                        x = nx1,
                        y = ny1,
                        width = nx2 - nx1,
                        height = ny2 - ny1,
                        confidence = max(existing.confidence, candidate.confidence),
                    )
            } else if (!suppressed) {
                kept.add(candidate)
            }
        }
        return kept
    }

    /**
     * Resolves two classes of connected/double-lobe speech bubble errors produced by `comic-text-detector`:
     * 1. Container boxes (`cls1`) that wrap 1 or more inner text-lobe boxes (`cls0`) with low IoU (< 0.40):
     *    - The overlapping container itself is dropped so it never steals pointer selection or garbles OCR.
     *    - Using the pixel-level `seg` text mask (excluding all contained child boxes), any uncovered second
     *      lobe inside the container is rescued as its own tight, non-overlapping bubble box.
     * 2. Wide childless boxes spanning two diagonal lobes (where the detector emitted only the outer box):
     *    - Split cleanly along strong vertical gap + horizontal center shift in the `seg` text mask while
     *      leaving all centered single-lobe speech bubbles untouched.
     */
    internal fun resolveContainerAndDoubleLobeBoxes(
        boxes: List<RawBox>,
        segWindows: List<SegWindowMask>,
        origW: Int,
        origH: Int,
    ): List<RawBox> {
        if (boxes.isEmpty()) return emptyList()

        val childIndicesPerBox = Array(boxes.size) { ArrayList<Int>() }
        for (i in boxes.indices) {
            val parent = boxes[i]
            val parentArea = parent.width * parent.height
            for (j in boxes.indices) {
                if (i == j) continue
                val child = boxes[j]
                val childArea = child.width * child.height
                if (parentArea >= childArea * 1.25f && computeContainment(child, parent) >= 0.65f) {
                    childIndicesPerBox[i].add(j)
                }
            }
        }

        val keptNonParents = boxes.indices.filter { childIndicesPerBox[it].isEmpty() }.map { boxes[it] }
        val result = ArrayList<RawBox>(boxes.size)

        for (i in boxes.indices) {
            val box = boxes[i]
            val childIdxs = childIndicesPerBox[i]
            val segWin = segWindows.getOrNull(box.segWindowIdx)

            if (childIdxs.isNotEmpty()) {
                val children = childIdxs.map { boxes[it] }
                if (segWin != null) {
                    val rescued = extractSegClustersExcluding(box, children, segWin, origW, origH)
                    for (cand in rescued) {
                        val conflicts =
                            keptNonParents.any { other ->
                                computeIoU(cand, other) > 0.30f ||
                                    computeContainment(other, cand) > 0.45f ||
                                    computeContainment(cand, other) > 0.45f
                            } ||
                                result.any { other ->
                                    computeIoU(cand, other) > 0.30f ||
                                        computeContainment(other, cand) > 0.45f ||
                                        computeContainment(cand, other) > 0.45f
                                }
                        if (!conflicts) {
                            result.add(cand)
                        }
                    }
                } else if (children.size < 2) {
                    // Geometric-only fallback (no seg mask available): only drop 2+-child containers
                    result.add(box)
                }
            } else {
                val split =
                    if (segWin != null && box.width >= 0.38f) {
                        splitDoubleLobeWithSeg(box, segWin, origW, origH)
                    } else {
                        null
                    }
                if (split != null && split.size >= 2) {
                    result.addAll(split)
                } else {
                    result.add(box)
                }
            }
        }
        return result
    }

    private data class SegBand(
        val y1: Int,
        val y2: Int,
        val x1: Int,
        val x2: Int,
        val pixels: Int,
    )

    private fun extractSegBands(
        px1: Int,
        py1: Int,
        px2: Int,
        py2: Int,
        bitmask: SegBitmask,
        excludedRects: List<IntArray>,
    ): List<SegBand> {
        val bands = ArrayList<SegBand>()
        var inBand = false
        var bandY1 = py1
        var bandX1 = px2
        var bandX2 = px1
        var bandPixels = 0

        for (y in py1 until py2) {
            var rowMinX = px2
            var rowMaxX = px1 - 1
            var rowCount = 0
            for (x in px1 until px2) {
                if (!bitmask.isText(x, y)) continue
                var excluded = false
                for (r in excludedRects) {
                    if (x >= r[0] && x <= r[2] && y >= r[1] && y <= r[3]) {
                        excluded = true
                        break
                    }
                }
                if (excluded) continue
                if (x < rowMinX) rowMinX = x
                if (x > rowMaxX) rowMaxX = x
                rowCount++
            }
            if (rowCount >= 2) {
                if (!inBand) {
                    inBand = true
                    bandY1 = y
                    bandX1 = rowMinX
                    bandX2 = rowMaxX
                    bandPixels = rowCount
                } else {
                    if (rowMinX < bandX1) bandX1 = rowMinX
                    if (rowMaxX > bandX2) bandX2 = rowMaxX
                    bandPixels += rowCount
                }
            } else if (inBand) {
                inBand = false
                if (y - bandY1 >= 2 && bandX2 >= bandX1) {
                    bands.add(SegBand(bandY1, y, bandX1, bandX2 + 1, bandPixels))
                }
            }
        }
        if (inBand && py2 - bandY1 >= 2 && bandX2 >= bandX1) {
            bands.add(SegBand(bandY1, py2, bandX1, bandX2 + 1, bandPixels))
        }
        return bands
    }

    private fun clusterSegBands(
        bands: List<SegBand>,
        boxSegW: Int,
        syScale: Float,
        minShiftRatio: Double,
        requireShiftForGap: Boolean,
    ): List<List<SegBand>> {
        if (bands.isEmpty()) return emptyList()
        val sortedHeights = bands.map { it.y2 - it.y1 }.sorted()
        val medianH = sortedHeights[sortedHeights.size / 2].coerceAtLeast(3)
        val gapThr = max(5, max((6f * syScale).roundToInt(), (medianH * 0.75f).roundToInt()))
        val bigGapThr = max(14, max((20f * syScale).roundToInt(), (medianH * 2.0f).roundToInt()))
        val denomW = boxSegW.coerceAtLeast(1).toDouble()

        val clusters = ArrayList<MutableList<SegBand>>()
        for (band in bands) {
            val prev = clusters.lastOrNull()
            if (prev == null) {
                clusters.add(mutableListOf(band))
                continue
            }
            val last = prev.last()
            val vGap = band.y1 - last.y2
            val prevAvgCx = prev.map { (it.x1 + it.x2) * 0.5 }.average()
            val curCx = (band.x1 + band.x2) * 0.5
            val xShiftRatio = abs(curCx - prevAvgCx) / denomW

            val shouldSplit =
                if (requireShiftForGap) {
                    vGap >= gapThr && xShiftRatio >= minShiftRatio
                } else {
                    (vGap >= gapThr && xShiftRatio >= minShiftRatio) || vGap >= bigGapThr
                }
            if (shouldSplit) {
                clusters.add(mutableListOf(band))
            } else {
                prev.add(band)
            }
        }
        return clusters
    }

    private fun segClusterToRawBox(
        cluster: List<SegBand>,
        template: RawBox,
        ws: SegWindowMask,
        origW: Int,
        origH: Int,
    ): RawBox? {
        val totalPixels = cluster.sumOf { it.pixels }
        val minX = cluster.minOf { it.x1 }
        val maxX = cluster.maxOf { it.x2 }
        val minY = cluster.minOf { it.y1 }
        val maxY = cluster.maxOf { it.y2 }
        if (totalPixels < 28 || (maxX - minX) < 5 || (maxY - minY) < 4) return null

        val sxScale = ws.bitmask.width.toFloat() / INPUT_SIZE.toFloat()
        val syScale = ws.bitmask.height.toFloat() / INPUT_SIZE.toFloat()
        val padOutX = max(4, (6f * sxScale).roundToInt())
        val padOutY = max(4, (6f * syScale).roundToInt())

        val rx1 = (((minX - padOutX) / sxScale) - ws.offX) / ws.scale
        val rx2 = (((maxX + padOutX) / sxScale) - ws.offX) / ws.scale
        val ry1 = ws.yStart + ((minY - padOutY) / syScale) / ws.scale
        val ry2 = ws.yStart + ((maxY + padOutY) / syScale) / ws.scale

        val cx1 = (rx1 / origW.toFloat()).coerceIn(0f, 1f)
        val cy1 = (ry1 / origH.toFloat()).coerceIn(0f, 1f)
        val cx2 = (rx2 / origW.toFloat()).coerceIn(cx1, 1f)
        val cy2 = (ry2 / origH.toFloat()).coerceIn(cy1, 1f)
        val nw = cx2 - cx1
        val nh = cy2 - cy1
        if (nw < 0.02f || nh < 0.002f) return null

        return template.copy(x = cx1, y = cy1, width = nw, height = nh)
    }

    private fun extractSegClustersExcluding(
        parent: RawBox,
        children: List<RawBox>,
        ws: SegWindowMask,
        origW: Int,
        origH: Int,
    ): List<RawBox> {
        val bm = ws.bitmask
        val sxScale = bm.width.toFloat() / INPUT_SIZE.toFloat()
        val syScale = bm.height.toFloat() / INPUT_SIZE.toFloat()

        val px1 = ((ws.offX + parent.x * origW * ws.scale) * sxScale).roundToInt().coerceIn(0, bm.width - 1)
        val py1 = (((parent.y * origH - ws.yStart) * ws.scale) * syScale).roundToInt().coerceIn(0, bm.height - 1)
        val px2 = ((ws.offX + (parent.x + parent.width) * origW * ws.scale) * sxScale).roundToInt().coerceIn(px1 + 1, bm.width)
        val py2 = ((((parent.y + parent.height) * origH - ws.yStart) * ws.scale) * syScale).roundToInt().coerceIn(py1 + 1, bm.height)

        val margin = max(4, (5f * sxScale).roundToInt())
        val excluded =
            children.map { ch ->
                intArrayOf(
                    ((ws.offX + ch.x * origW * ws.scale) * sxScale).roundToInt() - margin,
                    (((ch.y * origH - ws.yStart) * ws.scale) * syScale).roundToInt() - margin,
                    ((ws.offX + (ch.x + ch.width) * origW * ws.scale) * sxScale).roundToInt() + margin,
                    ((((ch.y + ch.height) * origH - ws.yStart) * ws.scale) * syScale).roundToInt() + margin,
                )
            }

        val bands = extractSegBands(px1, py1, px2, py2, bm, excluded)
        if (bands.isEmpty()) return emptyList()
        val clusters = clusterSegBands(bands, px2 - px1, syScale, minShiftRatio = 0.18, requireShiftForGap = false)
        return clusters.mapNotNull { segClusterToRawBox(it, parent, ws, origW, origH) }
    }

    private fun splitDoubleLobeWithSeg(
        box: RawBox,
        ws: SegWindowMask,
        origW: Int,
        origH: Int,
    ): List<RawBox>? {
        val bm = ws.bitmask
        val sxScale = bm.width.toFloat() / INPUT_SIZE.toFloat()
        val syScale = bm.height.toFloat() / INPUT_SIZE.toFloat()

        val px1 = ((ws.offX + box.x * origW * ws.scale) * sxScale).roundToInt().coerceIn(0, bm.width - 1)
        val py1 = (((box.y * origH - ws.yStart) * ws.scale) * syScale).roundToInt().coerceIn(0, bm.height - 1)
        val px2 = ((ws.offX + (box.x + box.width) * origW * ws.scale) * sxScale).roundToInt().coerceIn(px1 + 1, bm.width)
        val py2 = ((((box.y + box.height) * origH - ws.yStart) * ws.scale) * syScale).roundToInt().coerceIn(py1 + 1, bm.height)

        val bands = extractSegBands(px1, py1, px2, py2, bm, emptyList())
        if (bands.size < 2) return null
        val clusters = clusterSegBands(bands, px2 - px1, syScale, minShiftRatio = 0.20, requireShiftForGap = true)
        if (clusters.size !in 2..3) return null

        val subBoxes = clusters.mapNotNull { segClusterToRawBox(it, box, ws, origW, origH) }
        if (subBoxes.size != clusters.size) return null
        // Verify resulting lobes are genuinely separated (avoid splitting slanted/curved single bubbles)
        for (a in subBoxes.indices) {
            for (b in (a + 1) until subBoxes.size) {
                if (computeIoU(subBoxes[a], subBoxes[b]) > 0.15f) return null
            }
        }
        return subBoxes
    }

    private fun computeContainment(
        inner: RawBox,
        outer: RawBox,
    ): Float {
        val innerArea = inner.width * inner.height
        if (innerArea <= 0f) return 0f
        val x1 = max(inner.x, outer.x)
        val y1 = max(inner.y, outer.y)
        val x2 = min(inner.x + inner.width, outer.x + outer.width)
        val y2 = min(inner.y + inner.height, outer.y + outer.height)
        val inter = max(0f, x2 - x1) * max(0f, y2 - y1)
        return inter / innerArea
    }

    private fun shouldMergeEdgeSplit(
        a: RawBox,
        b: RawBox,
    ): Boolean {
        val xOverlap = min(a.x + a.width, b.x + b.width) - max(a.x, b.x)
        val minW = min(a.width, b.width).coerceAtLeast(0.001f)
        if (xOverlap / minW < 0.55f) return false
        val yOverlap = min(a.y + a.height, b.y + b.height) - max(a.y, b.y)
        return yOverlap > 0f
    }

    private fun computeIoU(
        a: RawBox,
        b: RawBox,
    ): Float {
        val x1 = max(a.x, b.x)
        val y1 = max(a.y, b.y)
        val x2 = min(a.x + a.width, b.x + b.width)
        val y2 = min(a.y + a.height, b.y + b.height)
        val inter = max(0f, x2 - x1) * max(0f, y2 - y1)
        if (inter <= 0f) return 0f
        val union = (a.width * a.height) + (b.width * b.height) - inter
        return if (union <= 0f) 0f else inter / union
    }

    private data class ColorSample(
        val bgColorHex: String,
        val textColorHex: String,
        val bgVariance: Float,
        val isDarkBg: Boolean,
    )

    private fun sampleBubbleColors(
        image: BufferedImage,
        box: RawBox,
    ): ColorSample {
        val w = image.width
        val h = image.height
        val x1 = (box.x * w).roundToInt().coerceIn(0, w - 1)
        val y1 = (box.y * h).roundToInt().coerceIn(0, h - 1)
        val x2 = ((box.x + box.width) * w).roundToInt().coerceIn(x1 + 1, w)
        val y2 = ((box.y + box.height) * h).roundToInt().coerceIn(y1 + 1, h)

        val bw = (x2 - x1).coerceAtLeast(1)
        val bh = (y2 - y1).coerceAtLeast(1)

        // 1. Sample a tight perimeter ring (4% inside the box edges) to determine the TRUE bubble background color.
        //    Unlike the center (which holds big bold letters), the perimeter sits on the clean bubble fill!
        val padX = max(1, (bw * 0.04f).roundToInt())
        val padY = max(1, (bh * 0.04f).roundToInt())
        val px1 = (x1 + padX).coerceIn(x1, x2 - 1)
        val px2 = (x2 - 1 - padX).coerceIn(px1, x2 - 1)
        val py1 = (y1 + padY).coerceIn(y1, y2 - 1)
        val py2 = (y2 - 1 - padY).coerceIn(py1, y2 - 1)

        val borderSamples = ArrayList<Int>(64)
        val borderSteps = 12
        for (i in 0..borderSteps) {
            val sx = px1 + ((px2 - px1) * i) / borderSteps
            val sy = py1 + ((py2 - py1) * i) / borderSteps
            borderSamples.add(image.getRGB(sx, py1))
            borderSamples.add(image.getRGB(sx, py2))
            borderSamples.add(image.getRGB(px1, sy))
            borderSamples.add(image.getRGB(px2, sy))
        }

        if (borderSamples.isEmpty()) {
            return ColorSample("#FFFFFF", "#111111", 0f, false)
        }

        // Median R, G, B on perimeter ring -> true bubble background (black bubble => black, white bubble => white!)
        val bRs = IntArray(borderSamples.size) { (borderSamples[it] shr 16) and 0xFF }.also { it.sort() }
        val bGs = IntArray(borderSamples.size) { (borderSamples[it] shr 8) and 0xFF }.also { it.sort() }
        val bBs = IntArray(borderSamples.size) { borderSamples[it] and 0xFF }.also { it.sort() }
        val mid = borderSamples.size / 2
        val rawBgR = bRs[mid]
        val rawBgG = bGs[mid]
        val rawBgB = bBs[mid]

        var sqDiffSum = 0.0
        for (rgb in borderSamples) {
            val dr = ((rgb shr 16) and 0xFF) - rawBgR
            val dg = ((rgb shr 8) and 0xFF) - rawBgG
            val db = (rgb and 0xFF) - rawBgB
            sqDiffSum += (dr * dr + dg * dg + db * db) / 3.0
        }
        val stdDev = sqrt(sqDiffSum / borderSamples.size).toFloat()

        // Snap near-pure white or near-pure black so the patch blends invisibly into the real speech bubble
        val isNearWhite = rawBgR > 235 && rawBgG > 235 && rawBgB > 235
        val isNearBlack = rawBgR < 22 && rawBgG < 22 && rawBgB < 22
        val bgR = if (isNearWhite) 255 else if (isNearBlack) 0 else rawBgR
        val bgG = if (isNearWhite) 255 else if (isNearBlack) 0 else rawBgG
        val bgB = if (isNearWhite) 255 else if (isNearBlack) 0 else rawBgB
        val bgLum = 0.299f * bgR + 0.587f * bgG + 0.114f * bgB
        val isDark = bgLum < 120f
        val bgHex = String.format("#%02X%02X%02X", bgR, bgG, bgB)

        // 2. Sample interior 12x12 grid to extract the ORIGINAL TEXT INK COLOR (pixels strongly contrasting with bg)!
        //    Preserves blue/pink/red colored titles & white-on-black dialogue naturally.
        val ix1 = (x1 + (bw * 0.12f).roundToInt()).coerceIn(x1, x2 - 1)
        val ix2 = (x2 - 1 - (bw * 0.12f).roundToInt()).coerceIn(ix1, x2 - 1)
        val iy1 = (y1 + (bh * 0.12f).roundToInt()).coerceIn(y1, y2 - 1)
        val iy2 = (y2 - 1 - (bh * 0.12f).roundToInt()).coerceIn(iy1, y2 - 1)

        val inkPixels = ArrayList<Int>(64)
        val gridSteps = 11
        for (sy in 0..gridSteps) {
            val py = iy1 + ((iy2 - iy1) * sy) / gridSteps
            for (sx in 0..gridSteps) {
                val px = ix1 + ((ix2 - ix1) * sx) / gridSteps
                val rgb = image.getRGB(px, py)
                val r = (rgb shr 16) and 0xFF
                val g = (rgb shr 8) and 0xFF
                val b = rgb and 0xFF
                val dist = sqrt(((r - bgR) * (r - bgR) + (g - bgG) * (g - bgG) + (b - bgB) * (b - bgB)).toDouble())
                if (dist >= 68.0) {
                    inkPixels.add(rgb)
                }
            }
        }

        val textHex =
            if (inkPixels.size >= 4) {
                val iRs = IntArray(inkPixels.size) { (inkPixels[it] shr 16) and 0xFF }.also { it.sort() }
                val iGs = IntArray(inkPixels.size) { (inkPixels[it] shr 8) and 0xFF }.also { it.sort() }
                val iBs = IntArray(inkPixels.size) { inkPixels[it] and 0xFF }.also { it.sort() }
                val iMid = inkPixels.size / 2
                val tR = iRs[iMid]
                val tG = iGs[iMid]
                val tB = iBs[iMid]
                val tLum = 0.299f * tR + 0.587f * tG + 0.114f * tB
                if (abs(tLum - bgLum) >= 55f) {
                    String.format("#%02X%02X%02X", tR, tG, tB)
                } else {
                    if (isDark) "#FAFAFA" else "#111111"
                }
            } else {
                if (isDark) "#FAFAFA" else "#111111"
            }

        return ColorSample(
            bgColorHex = bgHex,
            textColorHex = textHex,
            bgVariance = stdDev,
            isDarkBg = isDark,
        )
    }

    /**
     * Sorts detected bubbles into natural comic reading order and assigns 1-based sequential IDs.
     * - RTL (Manga): groups into horizontal rows/bands; within overlapping vertical bands, reads right-to-left.
     * - LTR / WEBTOON: top-to-bottom; within overlapping vertical bands, reads left-to-right.
     */
    internal fun sortBubblesInReadingOrder(
        bubbles: List<DetectedBubble>,
        readingMode: String,
    ): List<DetectedBubble> {
        if (bubbles.isEmpty()) return emptyList()
        val isRtl = readingMode.equals("RTL", ignoreCase = true)

        // Group into vertical bands where boxes overlap vertically (or are within 3% page height)
        val sortedByTop = bubbles.sortedBy { it.y }
        val bands = ArrayList<MutableList<DetectedBubble>>()
        for (b in sortedByTop) {
            val bCenterY = b.y + b.height / 2f
            val targetBand =
                bands.lastOrNull { band ->
                    val bandTop = band.minOf { it.y }
                    val bandBottom = band.maxOf { it.y + it.height }
                    val overlap = min(bandBottom, b.y + b.height) - max(bandTop, b.y)
                    val minH = min(bandBottom - bandTop, b.height).coerceAtLeast(0.01f)
                    overlap / minH >= 0.35f || abs(bCenterY - (bandTop + bandBottom) / 2f) < 0.03f
                }
            if (targetBand != null) {
                targetBand.add(b)
            } else {
                bands.add(mutableListOf(b))
            }
        }

        val ordered =
            bands.flatMap { band ->
                if (isRtl) {
                    band.sortedByDescending { it.x + it.width / 2f }
                } else {
                    band.sortedBy { it.x + it.width / 2f }
                }
            }

        return ordered.mapIndexed { idx, bubble -> bubble.copy(id = idx + 1) }
    }
}
