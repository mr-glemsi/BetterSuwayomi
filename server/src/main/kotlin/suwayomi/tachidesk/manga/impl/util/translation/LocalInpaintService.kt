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
import kotlinx.coroutines.withContext
import okhttp3.Request
import suwayomi.tachidesk.manga.impl.util.storage.OnnxRuntimeHost
import suwayomi.tachidesk.server.ApplicationDirs
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get
import java.awt.Color
import java.awt.RenderingHints
import java.awt.image.BufferedImage
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.FloatBuffer
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import javax.imageio.IIOImage
import javax.imageio.ImageIO
import javax.imageio.ImageWriteParam
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sin

/**
 * Local Visual Text-Erasure Engine for clean browser-translated reading:
 * - Flat single-color speech bubbles: fast outline-safe text erasure (~2-5 ms, preserves bubble borders).
 * - Textured / stamped / colored backgrounds: optional local LaMa ONNX (`lama_fp32.onnx`, 512x512)
 *   crop inpainting with feathered mask compositing (preserves stamps, paper borders, and artwork).
 *   Falls back gracefully to boundary-interpolated CPU patch filling when LaMa is not installed.
 *
 * Runs purely on demand (only when the user translates a page or enables visible text mode), adding
 * zero overhead to normal transparent Selectable Text reading.
 */
object LocalInpaintService {
    private val logger = KotlinLogging.logger {}
    private val applicationDirs: ApplicationDirs by lazy { Injekt.get() }
    private val networkHelper: NetworkHelper by lazy { Injekt.get() }

    const val MODEL_LAMA_INPAINT = "lama-inpaint"
    private const val MODEL_FILE_NAME = "lama_fp32.onnx"
    private const val MODEL_DOWNLOAD_URL =
        "https://huggingface.co/Carve/LaMa-ONNX/resolve/main/lama_fp32.onnx"
    private const val EXPECTED_SIZE_BYTES = 208_044_816L
    private const val MIN_VALID_SIZE_BYTES = 150_000_000L
    private const val LAMA_SIZE = 512
    private const val MAX_CLEAN_DISK_FILES = 80

    private val sessionMutex = Mutex()
    private val downloadMutex = Mutex()
    private val lamaRunMutex = Mutex()
    private val diskCacheLock = Any()

    @Volatile
    private var session: OrtSession? = null

    private val downloading = AtomicBoolean(false)
    private val downloadProgress = AtomicInteger(0)

    @Volatile
    private var lastDownloadError: String? = null

    fun supportsModelId(modelId: String): Boolean = modelId == MODEL_LAMA_INPAINT

    fun modelDir(): File = File(applicationDirs.dataRoot, "bin/ai-models/$MODEL_LAMA_INPAINT")

    fun modelFile(): File = File(modelDir(), MODEL_FILE_NAME)

    fun isModelInstalled(): Boolean = modelFile().let { it.isFile && it.length() >= MIN_VALID_SIZE_BYTES }

    fun cleanCacheDir(): File = File(applicationDirs.tempRoot, "ocr-clean")

    fun getModelStatuses(): List<OcrModelStatus> {
        val file = modelFile()
        val installed = isModelInstalled()
        return listOf(
            OcrModelStatus(
                id = MODEL_LAMA_INPAINT,
                name = "LaMa Background Cleaner (Optional)",
                description = "AI text-erasure engine (~198 MB, CPU) that preserves stamps, paper borders, and artwork behind translated text.",
                required = false,
                installed = installed,
                downloading = downloading.get(),
                downloadProgress = if (installed) 100 else downloadProgress.get(),
                sizeBytes = if (file.isFile) file.length() else 0L,
                expectedSizeBytes = EXPECTED_SIZE_BYTES,
                executionProvider = "CPU",
                lastError = lastDownloadError,
            ),
        )
    }

    suspend fun downloadModel(modelId: String): OcrModelStatus {
        require(modelId == MODEL_LAMA_INPAINT) { "Unknown inpaint model: $modelId" }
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
                                throw IllegalStateException("HTTP ${resp.code} downloading LaMa inpaint model")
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
                            throw IllegalStateException("Downloaded LaMa model is unexpectedly small (${staging.length()} bytes)")
                        }
                        Files.move(staging.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING)
                        downloadProgress.set(100)
                        logger.info { "Downloaded LaMa inpaint ONNX (${target.length()} bytes)" }
                    } finally {
                        if (staging.exists()) staging.delete()
                    }
                }
                clearDiskCache()
            } catch (e: Exception) {
                lastDownloadError = e.message ?: "Download failed"
                logger.warn(e) { "Failed to download LaMa inpaint model" }
                throw e
            } finally {
                downloading.set(false)
            }
            getModelStatuses().first()
        }
    }

    suspend fun deleteModel(modelId: String): OcrModelStatus {
        require(modelId == MODEL_LAMA_INPAINT) { "Unknown inpaint model: $modelId" }
        sessionMutex.withLock {
            runCatching { session?.close() }
            session = null
        }
        withContext(Dispatchers.IO) {
            modelFile().delete()
        }
        downloadProgress.set(0)
        lastDownloadError = null
        clearDiskCache()
        return getModelStatuses().first()
    }

    private suspend fun ensureSessionLoaded(): OrtSession? {
        if (!isModelInstalled()) return null
        session?.let { return it }
        return sessionMutex.withLock {
            session?.let { return@withLock it }
            if (!isModelInstalled()) return@withLock null
            val env = OnnxRuntimeHost.getOrCreateEnv()
            withContext(Dispatchers.IO) {
                // LaMa FourierUnitJIT MatMul nodes fail on DirectML EP (80070057); multi-threaded CPU runs cleanly with 0 VRAM.
                val created = OnnxRuntimeHost.createOrtSession(env, modelFile(), preferGpu = false)
                session = created
                logger.info { "Loaded LaMa inpaint ONNX on CPU" }
                created
            }
        }
    }

    fun getCachedCleanPageBytes(
        chapterId: Int,
        pageIndex: Int,
        ocrLang: String,
        imageHashPrefix: String,
    ): ByteArray? =
        synchronized(diskCacheLock) {
            val tag = if (isModelInstalled()) "lama" else "fast"
            val file = File(cleanCacheDir(), "ch${chapterId}_p${pageIndex}_${ocrLang}_${imageHashPrefix}_$tag.jpg")
            if (file.isFile && file.length() > 128L) {
                runCatching {
                    file.setLastModified(System.currentTimeMillis())
                    file.readBytes()
                }.getOrNull()
            } else {
                null
            }
        }

    fun putCachedCleanPageBytes(
        chapterId: Int,
        pageIndex: Int,
        ocrLang: String,
        imageHashPrefix: String,
        jpegBytes: ByteArray,
    ) = synchronized(diskCacheLock) {
        runCatching {
            val dir = cleanCacheDir()
            dir.mkdirs()
            val tag = if (isModelInstalled()) "lama" else "fast"
            val target = File(dir, "ch${chapterId}_p${pageIndex}_${ocrLang}_${imageHashPrefix}_$tag.jpg")
            val tmp = File(dir, "${target.name}.tmp")
            tmp.writeBytes(jpegBytes)
            Files.move(tmp.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING)
            pruneDiskCacheLocked(dir)
        }.onFailure { e ->
            logger.debug(e) { "Failed to write clean page cache for ch=$chapterId p=$pageIndex" }
        }
    }

    fun deleteChapterCleanCache(chapterId: Int) =
        synchronized(diskCacheLock) {
            val dir = cleanCacheDir()
            if (!dir.isDirectory) return@synchronized
            val prefix = "ch${chapterId}_"
            dir.listFiles()?.forEach { f ->
                if (f.name.startsWith(prefix)) f.delete()
            }
        }

    fun clearDiskCache() =
        synchronized(diskCacheLock) {
            val dir = cleanCacheDir()
            if (!dir.isDirectory) return@synchronized
            dir.listFiles()?.forEach { it.delete() }
        }

    private fun pruneDiskCacheLocked(dir: File) {
        val files = dir.listFiles { f -> f.isFile && f.name.endsWith(".jpg") } ?: return
        if (files.size <= MAX_CLEAN_DISK_FILES) return
        files.sortBy { it.lastModified() }
        val toDelete = files.size - MAX_CLEAN_DISK_FILES
        for (i in 0 until toDelete) {
            files[i].delete()
        }
    }

    fun encodeJpeg(
        image: BufferedImage,
        quality: Float = 0.92f,
    ): ByteArray {
        val baos = ByteArrayOutputStream(image.width * image.height / 8)
        val writers = ImageIO.getImageWritersByFormatName("jpg")
        val writer = writers.next()
        try {
            val param =
                writer.defaultWriteParam.apply {
                    compressionMode = ImageWriteParam.MODE_EXPLICIT
                    compressionQuality = quality
                }
            ImageIO.createImageOutputStream(baos).use { ios ->
                writer.output = ios
                writer.write(null, IIOImage(image, null, null), param)
            }
        } finally {
            writer.dispose()
        }
        return baos.toByteArray()
    }

    /**
     * Erases original letter pixels inside [bubbles] while preserving bubble borders, stamps,
     * paper frames, and surrounding artwork.
     */
    suspend fun cleanPage(
        source: BufferedImage,
        bubbles: List<OcrBubble>,
    ): BufferedImage {
        val w = source.width
        val h = source.height
        val out = BufferedImage(w, h, BufferedImage.TYPE_INT_RGB)
        val g = out.createGraphics()
        try {
            g.drawImage(source, 0, 0, null)
        } finally {
            g.dispose()
        }
        if (bubbles.isEmpty()) return out

        val flatBubbles = bubbles.filter { !it.hasComplexBg }
        val complexBubbles = bubbles.filter { it.hasComplexBg }

        // 1. Flat single-color speech bubbles: instant outline-safe erasure (~2-5 ms total)
        if (flatBubbles.isNotEmpty()) {
            withContext(Dispatchers.Default) {
                for (bubble in flatBubbles) {
                    eraseFlatBubbleText(out, bubble)
                }
            }
        }

        // 2. Textured / stamped / colored backgrounds: cluster nearby bubbles into shared 512x512 LaMa regions
        if (complexBubbles.isNotEmpty()) {
            val lamaSession = runCatching { ensureSessionLoaded() }.getOrNull()
            val regions = groupComplexBubblesIntoRegions(complexBubbles, w, h)
            for (region in regions) {
                val mask =
                    withContext(Dispatchers.Default) {
                        buildRegionTextMask(out, region)
                    }
                if (!mask.hasAnyPixel) continue
                if (lamaSession != null) {
                    val ranLama =
                        runCatching {
                            inpaintRegionWithLama(out, region, mask, lamaSession)
                        }.onFailure { e ->
                            logger.warn(e) { "LaMa inpainting failed for region (${region.x1},${region.y1}); using CPU fallback" }
                        }.isSuccess
                    if (!ranLama) {
                        withContext(Dispatchers.Default) {
                            inpaintRegionCpuFallback(out, region, mask)
                        }
                    }
                } else {
                    withContext(Dispatchers.Default) {
                        inpaintRegionCpuFallback(out, region, mask)
                    }
                }
            }
        }
        return out
    }

    internal data class CleanRegion(
        val x1: Int,
        val y1: Int,
        val x2: Int,
        val y2: Int,
        val bubbles: List<OcrBubble>,
    ) {
        val width: Int get() = x2 - x1
        val height: Int get() = y2 - y1
    }

    internal class RegionMask(
        val width: Int,
        val height: Int,
        val dilated: BooleanArray,
        val featherAlpha: FloatArray,
        val hasAnyPixel: Boolean,
    )

    internal fun groupComplexBubblesIntoRegions(
        bubbles: List<OcrBubble>,
        pageW: Int,
        pageH: Int,
    ): List<CleanRegion> {
        if (bubbles.isEmpty()) return emptyList()
        data class BoxPx(
            val x1: Int,
            val y1: Int,
            val x2: Int,
            val y2: Int,
            val bubble: OcrBubble,
        )

        val boxes =
            bubbles.map { b ->
                val bounds = effectiveRotatedPageBoundsPx(b, pageW, pageH)
                BoxPx(bounds[0], bounds[1], bounds[2], bounds[3], b)
            }.sortedBy { it.y1 }

        val maxClusterDim = min(max(pageW, 640), 760)
        val clusters = ArrayList<MutableList<BoxPx>>()
        for (box in boxes) {
            var merged = false
            for (cluster in clusters) {
                val cX1 = min(cluster.minOf { it.x1 }, box.x1)
                val cY1 = min(cluster.minOf { it.y1 }, box.y1)
                val cX2 = max(cluster.maxOf { it.x2 }, box.x2)
                val cY2 = max(cluster.maxOf { it.y2 }, box.y2)
                if ((cX2 - cX1) <= maxClusterDim && (cY2 - cY1) <= maxClusterDim) {
                    val curY1 = cluster.minOf { it.y1 }
                    val curY2 = cluster.maxOf { it.y2 }
                    val vDist = max(0, max(box.y1 - curY2, curY1 - box.y2))
                    if (vDist <= 140) {
                        cluster.add(box)
                        merged = true
                        break
                    }
                }
            }
            if (!merged) {
                clusters.add(mutableListOf(box))
            }
        }

        return clusters.map { cluster ->
            val rawX1 = cluster.minOf { it.x1 }
            val rawY1 = cluster.minOf { it.y1 }
            val rawX2 = cluster.maxOf { it.x2 }
            val rawY2 = cluster.maxOf { it.y2 }
            val rawW = (rawX2 - rawX1).coerceAtLeast(1)
            val rawH = (rawY2 - rawY1).coerceAtLeast(1)
            // Add generous surrounding context so LaMa sees paper borders, stamps, and background patterns cleanly
            val padX = max(48, (rawW * 0.16f).roundToInt())
            val padY = max(48, (rawH * 0.18f).roundToInt())
            var x1 = (rawX1 - padX).coerceAtLeast(0)
            var y1 = (rawY1 - padY).coerceAtLeast(0)
            var x2 = (rawX2 + padX).coerceAtMost(pageW)
            var y2 = (rawY2 + padY).coerceAtMost(pageH)

            // Gently square up very flat/tall crops so 512x512 scaling keeps crisp letter/texture aspect ratio
            val cw = x2 - x1
            val ch = y2 - y1
            if (cw > ch * 1.45f) {
                val targetH = min(pageH, (cw * 0.85f).roundToInt())
                val extra = (targetH - ch) / 2
                y1 = (y1 - extra).coerceAtLeast(0)
                y2 = (y2 + extra).coerceAtMost(pageH)
            } else if (ch > cw * 1.45f) {
                val targetW = min(pageW, (ch * 0.85f).roundToInt())
                val extra = (targetW - cw) / 2
                x1 = (x1 - extra).coerceAtLeast(0)
                x2 = (x2 + extra).coerceAtMost(pageW)
            }
            CleanRegion(x1, y1, x2, y2, cluster.map { it.bubble })
        }
    }

    /**
     * Computes the axis-aligned bounding box covering all lines of [bubble] after accounting for
     * clockwise rotation [OcrBubble.angle] around the combined text-block center.
     */
    internal fun effectiveRotatedPageBoundsPx(
        bubble: OcrBubble,
        pageW: Int,
        pageH: Int,
    ): IntArray {
        val lines = bubble.lines
        if (lines.isEmpty()) {
            val x1 = (bubble.x * pageW).roundToInt().coerceIn(0, pageW - 1)
            val y1 = (bubble.y * pageH).roundToInt().coerceIn(0, pageH - 1)
            val x2 = ((bubble.x + bubble.width) * pageW).roundToInt().coerceIn(x1 + 1, pageW)
            val y2 = ((bubble.y + bubble.height) * pageH).roundToInt().coerceIn(y1 + 1, pageH)
            return intArrayOf(x1, y1, x2, y2)
        }
        val minX = lines.minOf { it.x } * pageW
        val minY = lines.minOf { it.y } * pageH
        val maxX = lines.maxOf { it.x + it.width } * pageW
        val maxY = lines.maxOf { it.y + it.height } * pageH
        if (abs(bubble.angle) < 0.5f) {
            val x1 = minX.roundToInt().coerceIn(0, pageW - 1)
            val y1 = minY.roundToInt().coerceIn(0, pageH - 1)
            val x2 = maxX.roundToInt().coerceIn(x1 + 1, pageW)
            val y2 = maxY.roundToInt().coerceIn(y1 + 1, pageH)
            return intArrayOf(x1, y1, x2, y2)
        }
        val cx = (minX + maxX) * 0.5f
        val cy = (minY + maxY) * 0.5f
        val rad = Math.toRadians(bubble.angle.toDouble())
        val cosR = cos(rad).toFloat()
        val sinR = sin(rad).toFloat()
        val cornersX = floatArrayOf(minX, maxX, maxX, minX)
        val cornersY = floatArrayOf(minY, minY, maxY, maxY)
        var rx1 = Float.MAX_VALUE
        var ry1 = Float.MAX_VALUE
        var rx2 = -Float.MAX_VALUE
        var ry2 = -Float.MAX_VALUE
        for (k in 0..3) {
            val dx = cornersX[k] - cx
            val dy = cornersY[k] - cy
            val px = cx + dx * cosR - dy * sinR
            val py = cy + dx * sinR + dy * cosR
            if (px < rx1) rx1 = px
            if (py < ry1) ry1 = py
            if (px > rx2) rx2 = px
            if (py > ry2) ry2 = py
        }
        val x1 = rx1.roundToInt().coerceIn(0, pageW - 1)
        val y1 = ry1.roundToInt().coerceIn(0, pageH - 1)
        val x2 = rx2.roundToInt().coerceIn(x1 + 1, pageW)
        val y2 = ry2.roundToInt().coerceIn(y1 + 1, pageH)
        return intArrayOf(x1, y1, x2, y2)
    }

    /**
     * Checks whether page pixel `(px, py)` lies inside any recognized line of [bubble],
     * inverting clockwise rotation [OcrBubble.angle] around the text block center.
     */
    private fun isPointInBubbleLines(
        px: Float,
        py: Float,
        bubble: OcrBubble,
        pageW: Int,
        pageH: Int,
        padPx: Float = 3f,
    ): Boolean {
        val lines = bubble.lines
        if (lines.isEmpty()) {
            val bx1 = bubble.x * pageW
            val by1 = bubble.y * pageH
            val bx2 = (bubble.x + bubble.width) * pageW
            val by2 = (bubble.y + bubble.height) * pageH
            return px in bx1..bx2 && py in by1..by2
        }
        var ux = px
        var uy = py
        if (abs(bubble.angle) >= 0.5f) {
            val minX = lines.minOf { it.x } * pageW
            val minY = lines.minOf { it.y } * pageH
            val maxX = lines.maxOf { it.x + it.width } * pageW
            val maxY = lines.maxOf { it.y + it.height } * pageH
            val cx = (minX + maxX) * 0.5f
            val cy = (minY + maxY) * 0.5f
            val rad = Math.toRadians(-bubble.angle.toDouble())
            val cosR = cos(rad).toFloat()
            val sinR = sin(rad).toFloat()
            val dx = px - cx
            val dy = py - cy
            ux = cx + dx * cosR - dy * sinR
            uy = cy + dx * sinR + dy * cosR
        }
        for (ln in lines) {
            val lx1 = ln.x * pageW - padPx
            val ly1 = ln.y * pageH - padPx
            val lx2 = (ln.x + ln.width) * pageW + padPx
            val ly2 = (ln.y + ln.height) * pageH + padPx
            if (ux in lx1..lx2 && uy in ly1..ly2) return true
        }
        return false
    }

    private fun isLetterPixel(
        rgb: Int,
        bgR: Int,
        bgG: Int,
        bgB: Int,
        txtR: Int,
        txtG: Int,
        txtB: Int,
        isDarkBg: Boolean,
    ): Boolean {
        val r = (rgb shr 16) and 0xFF
        val g = (rgb shr 8) and 0xFF
        val b = rgb and 0xFF
        val lum = (r * 3 + g * 6 + b) / 10
        val bgLum = (bgR * 3 + bgG * 6 + bgB) / 10
        val txtLum = (txtR * 3 + txtG * 6 + txtB) / 10

        val distBg = abs(r - bgR) + abs(g - bgG) + abs(b - bgB)
        if (distBg < 55) return false

        val distTxt = abs(r - txtR) + abs(g - txtG) + abs(b - txtB)
        // Prefer pixels genuinely dark (on light bg) or bright (on dark bg) so faint gray stamps are spared
        return if (!isDarkBg) {
            val thr = if (txtLum > 95) min(160, txtLum + 35) else 142
            lum < thr || (distTxt <= 85 && lum < bgLum - 55)
        } else {
            val thr = if (txtLum < 160) max(95, txtLum - 35) else 115
            lum > thr || (distTxt <= 85 && lum > bgLum + 55)
        }
    }

    /**
     * Erases letter pixels inside a flat single-color speech bubble using outline-safe dilation
     * (fills letter pixels + 4px background-colored halo, never chewing into the bubble's black outline).
     */
    private fun eraseFlatBubbleText(
        img: BufferedImage,
        bubble: OcrBubble,
    ) {
        val pageW = img.width
        val pageH = img.height
        val bounds = effectiveRotatedPageBoundsPx(bubble, pageW, pageH)
        val x1 = (bounds[0] - 6).coerceAtLeast(0)
        val y1 = (bounds[1] - 6).coerceAtLeast(0)
        val x2 = (bounds[2] + 6).coerceAtMost(pageW)
        val y2 = (bounds[3] + 6).coerceAtMost(pageH)
        val rw = x2 - x1
        val rh = y2 - y1
        if (rw < 4 || rh < 4) return

        val bg = runCatching { Color.decode(bubble.bgColorHex) }.getOrElse { if (bubble.isDarkBg) Color.BLACK else Color.WHITE }
        val txt = runCatching { Color.decode(bubble.textColorHex) }.getOrElse { if (bubble.isDarkBg) Color.WHITE else Color.BLACK }
        val bgRgb = (bg.red shl 16) or (bg.green shl 8) or bg.blue

        val pixels = IntArray(rw * rh)
        img.getRGB(x1, y1, rw, rh, pixels, 0, rw)

        val core = BooleanArray(rw * rh)
        val bgLike = BooleanArray(rw * rh)
        var coreCount = 0
        for (ly in 0 until rh) {
            val py = (y1 + ly).toFloat()
            val rowOff = ly * rw
            for (lx in 0 until rw) {
                val px = (x1 + lx).toFloat()
                val idx = rowOff + lx
                val rgb = pixels[idx]
                val r = (rgb shr 16) and 0xFF
                val g = (rgb shr 8) and 0xFF
                val b = rgb and 0xFF
                val distBg = abs(r - bg.red) + abs(g - bg.green) + abs(b - bg.blue)
                if (distBg <= 72) bgLike[idx] = true

                if (isPointInBubbleLines(px, py, bubble, pageW, pageH, padPx = 2f) &&
                    isLetterPixel(rgb, bg.red, bg.green, bg.blue, txt.red, txt.green, txt.blue, bubble.isDarkBg)
                ) {
                    core[idx] = true
                    coreCount++
                }
            }
        }
        if (coreCount == 0) return

        val dilate = 3
        for (ly in 0 until rh) {
            val rowOff = ly * rw
            for (lx in 0 until rw) {
                val idx = rowOff + lx
                if (core[idx]) {
                    pixels[idx] = bgRgb
                } else {
                    val rgb = pixels[idx]
                    val r = (rgb shr 16) and 0xFF
                    val g = (rgb shr 8) and 0xFF
                    val b = rgb and 0xFF
                    val distBg = abs(r - bg.red) + abs(g - bg.green) + abs(b - bg.blue)
                    // Erase full anti-aliased letter fringe (RGB ~75..255 on white bg) near core letters,
                    // while sparing solid contrasting bubble outlines (distBg >= 540) outside core line boxes.
                    if (bgLike[idx] || (distBg < 540 && isPointInBubbleLines((x1 + lx).toFloat(), (y1 + ly).toFloat(), bubble, pageW, pageH, padPx = 4f))) {
                        var near = false
                        val nyMin = max(0, ly - dilate)
                        val nyMax = min(rh - 1, ly + dilate)
                        val nxMin = max(0, lx - dilate)
                        val nxMax = min(rw - 1, lx + dilate)
                        loop@ for (ny in nyMin..nyMax) {
                            val nRow = ny * rw
                            val dy = ny - ly
                            for (nx in nxMin..nxMax) {
                                val dx = nx - lx
                                if (dx * dx + dy * dy <= dilate * dilate && core[nRow + nx]) {
                                    near = true
                                    break@loop
                                }
                            }
                        }
                        if (near) {
                            pixels[idx] = bgRgb
                        }
                    }
                }
            }
        }
        img.setRGB(x1, y1, rw, rh, pixels, 0, rw)
    }

    private fun buildRegionTextMask(
        img: BufferedImage,
        region: CleanRegion,
    ): RegionMask {
        val rw = region.width
        val rh = region.height
        val pageW = img.width
        val pageH = img.height
        val pixels = IntArray(rw * rh)
        img.getRGB(region.x1, region.y1, rw, rh, pixels, 0, rw)

        val core = BooleanArray(rw * rh)
        var coreCount = 0

        for (bubble in region.bubbles) {
            val bg = runCatching { Color.decode(bubble.bgColorHex) }.getOrElse { if (bubble.isDarkBg) Color.BLACK else Color.WHITE }
            val txt = runCatching { Color.decode(bubble.textColorHex) }.getOrElse { if (bubble.isDarkBg) Color.WHITE else Color.BLACK }
            val bounds = effectiveRotatedPageBoundsPx(bubble, pageW, pageH)
            val bx1 = (bounds[0] - 4).coerceIn(region.x1, region.x2)
            val by1 = (bounds[1] - 4).coerceIn(region.y1, region.y2)
            val bx2 = (bounds[2] + 4).coerceIn(bx1, region.x2)
            val by2 = (bounds[3] + 4).coerceIn(by1, region.y2)

            for (py in by1 until by2) {
                val ly = py - region.y1
                val rowOff = ly * rw
                for (px in bx1 until bx2) {
                    val lx = px - region.x1
                    val idx = rowOff + lx
                    if (core[idx]) continue
                    if (isPointInBubbleLines(px.toFloat(), py.toFloat(), bubble, pageW, pageH, padPx = 2f) &&
                        isLetterPixel(pixels[idx], bg.red, bg.green, bg.blue, txt.red, txt.green, txt.blue, bubble.isDarkBg)
                    ) {
                        core[idx] = true
                        coreCount++
                    }
                }
            }
        }

        val dilated = BooleanArray(rw * rh)
        val alpha = FloatArray(rw * rh)
        if (coreCount == 0) {
            return RegionMask(rw, rh, dilated, alpha, false)
        }

        // Dilate letter strokes by ~4px so anti-aliased outlines are fully erased, plus 2px soft feather for seamless blending
        val innerR = 4
        val outerR = 6
        val innerR2 = innerR * innerR
        val outerR2 = outerR * outerR
        for (ly in 0 until rh) {
            val rowOff = ly * rw
            for (lx in 0 until rw) {
                val idx = rowOff + lx
                if (core[idx]) {
                    dilated[idx] = true
                    alpha[idx] = 1.0f
                    continue
                }
                var minD2 = Int.MAX_VALUE
                val nyMin = max(0, ly - outerR)
                val nyMax = min(rh - 1, ly + outerR)
                val nxMin = max(0, lx - outerR)
                val nxMax = min(rw - 1, lx + outerR)
                for (ny in nyMin..nyMax) {
                    val nRow = ny * rw
                    val dy = ny - ly
                    val dy2 = dy * dy
                    for (nx in nxMin..nxMax) {
                        if (!core[nRow + nx]) continue
                        val dx = nx - lx
                        val d2 = dx * dx + dy2
                        if (d2 < minD2) {
                            minD2 = d2
                            if (minD2 <= innerR2) break
                        }
                    }
                    if (minD2 <= innerR2) break
                }
                if (minD2 <= innerR2) {
                    dilated[idx] = true
                    alpha[idx] = 1.0f
                } else if (minD2 <= outerR2) {
                    val dist = kotlin.math.sqrt(minD2.toFloat())
                    alpha[idx] = ((outerR - dist) / (outerR - innerR)).coerceIn(0f, 1f)
                }
            }
        }
        return RegionMask(rw, rh, dilated, alpha, true)
    }

    private suspend fun inpaintRegionWithLama(
        page: BufferedImage,
        region: CleanRegion,
        mask: RegionMask,
        lamaSession: OrtSession,
    ) {
        val rw = region.width
        val rh = region.height
        val plane = LAMA_SIZE * LAMA_SIZE

        val (imgInput, maskInput) =
            withContext(Dispatchers.Default) {
                val crop = page.getSubimage(region.x1, region.y1, rw, rh)
                val img512 = BufferedImage(LAMA_SIZE, LAMA_SIZE, BufferedImage.TYPE_INT_RGB)
                val g = img512.createGraphics()
                try {
                    g.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BILINEAR)
                    g.drawImage(crop, 0, 0, LAMA_SIZE, LAMA_SIZE, null)
                } finally {
                    g.dispose()
                }
                val px512 = IntArray(plane)
                img512.getRGB(0, 0, LAMA_SIZE, LAMA_SIZE, px512, 0, LAMA_SIZE)

                val imgData = FloatArray(3 * plane)
                val maskData = FloatArray(plane)
                val plane2 = plane * 2
                for (y in 0 until LAMA_SIZE) {
                    val sy = ((y + 0.5f) * rh / LAMA_SIZE).toInt().coerceIn(0, rh - 1)
                    val srcRow = sy * rw
                    val dstRow = y * LAMA_SIZE
                    for (x in 0 until LAMA_SIZE) {
                        val sx = ((x + 0.5f) * rw / LAMA_SIZE).toInt().coerceIn(0, rw - 1)
                        val idx = dstRow + x
                        val rgb = px512[idx]
                        imgData[idx] = ((rgb shr 16) and 0xFF) / 255.0f
                        imgData[plane + idx] = ((rgb shr 8) and 0xFF) / 255.0f
                        imgData[plane2 + idx] = (rgb and 0xFF) / 255.0f
                        maskData[idx] = if (mask.dilated[srcRow + sx]) 1.0f else 0.0f
                    }
                }
                imgData to maskData
            }

        val env = OnnxRuntimeHost.getOrCreateEnv()
        val inputNames = lamaSession.inputNames
        val maskName = inputNames.firstOrNull { it.contains("mask", ignoreCase = true) } ?: "mask"
        val imageName = inputNames.firstOrNull { it != maskName } ?: "image"

        val outFlat =
            lamaRunMutex.withLock {
                withContext(Dispatchers.IO) {
                    OnnxTensor.createTensor(env, FloatBuffer.wrap(imgInput), longArrayOf(1, 3, LAMA_SIZE.toLong(), LAMA_SIZE.toLong())).use { tImg ->
                        OnnxTensor.createTensor(env, FloatBuffer.wrap(maskInput), longArrayOf(1, 1, LAMA_SIZE.toLong(), LAMA_SIZE.toLong())).use { tMask ->
                            lamaSession.run(mapOf(imageName to tImg, maskName to tMask)).use { res ->
                                val outT = res[0] as OnnxTensor
                                val fb = outT.floatBuffer
                                val flat = FloatArray(fb.remaining())
                                fb.get(flat)
                                flat
                            }
                        }
                    }
                }
            }

        withContext(Dispatchers.Default) {
            var maxVal = 0f
            var probe = 0
            while (probe < outFlat.size) {
                if (outFlat[probe] > maxVal) maxVal = outFlat[probe]
                probe += 64
            }
            val scale = if (maxVal <= 2.0f) 255.0f else 1.0f
            val plane2 = plane * 2
            val clean512 = BufferedImage(LAMA_SIZE, LAMA_SIZE, BufferedImage.TYPE_INT_RGB)
            val cleanPx512 = IntArray(plane)
            for (i in 0 until plane) {
                val r = (outFlat[i] * scale).roundToInt().coerceIn(0, 255)
                val g = (outFlat[plane + i] * scale).roundToInt().coerceIn(0, 255)
                val b = (outFlat[plane2 + i] * scale).roundToInt().coerceIn(0, 255)
                cleanPx512[i] = (r shl 16) or (g shl 8) or b
            }
            clean512.setRGB(0, 0, LAMA_SIZE, LAMA_SIZE, cleanPx512, 0, LAMA_SIZE)

            val cleanRegionImg = BufferedImage(rw, rh, BufferedImage.TYPE_INT_RGB)
            val cg = cleanRegionImg.createGraphics()
            try {
                cg.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BICUBIC)
                cg.drawImage(clean512, 0, 0, rw, rh, null)
            } finally {
                cg.dispose()
            }

            val origPx = IntArray(rw * rh)
            val newPx = IntArray(rw * rh)
            page.getRGB(region.x1, region.y1, rw, rh, origPx, 0, rw)
            cleanRegionImg.getRGB(0, 0, rw, rh, newPx, 0, rw)

            // Composite ONLY the masked pixels with 2px soft feather so all unmasked artwork/stamps stay 100% original
            for (i in origPx.indices) {
                val a = mask.featherAlpha[i]
                if (a <= 0f) continue
                if (a >= 0.999f) {
                    origPx[i] = newPx[i]
                } else {
                    val o = origPx[i]
                    val n = newPx[i]
                    val invA = 1f - a
                    val r = (((o shr 16) and 0xFF) * invA + ((n shr 16) and 0xFF) * a).roundToInt().coerceIn(0, 255)
                    val g = (((o shr 8) and 0xFF) * invA + ((n shr 8) and 0xFF) * a).roundToInt().coerceIn(0, 255)
                    val b = ((o and 0xFF) * invA + (n and 0xFF) * a).roundToInt().coerceIn(0, 255)
                    origPx[i] = (r shl 16) or (g shl 8) or b
                }
            }
            page.setRGB(region.x1, region.y1, rw, rh, origPx, 0, rw)
        }
    }

    /**
     * Fast CPU boundary-color diffusion fallback when the optional LaMa ONNX model is not installed.
     * Iteratively diffuses clean unmasked neighbor colors into the letter mask so textured/colored areas
     * blend smoothly instead of showing harsh flat white rectangles.
     */
    internal fun inpaintRegionCpuFallback(
        page: BufferedImage,
        region: CleanRegion,
        mask: RegionMask,
    ) {
        val rw = region.width
        val rh = region.height
        val size = rw * rh
        val origPx = IntArray(size)
        page.getRGB(region.x1, region.y1, rw, rh, origPx, 0, rw)

        val rBuf = FloatArray(size) { ((origPx[it] shr 16) and 0xFF).toFloat() }
        val gBuf = FloatArray(size) { ((origPx[it] shr 8) and 0xFF).toFloat() }
        val bBuf = FloatArray(size) { (origPx[it] and 0xFF).toFloat() }
        val known = BooleanArray(size) { !mask.dilated[it] }

        // Multi-pass inward diffusion (12 passes cover up to ~12px half-stroke radius cleanly)
        val nextR = rBuf.copyOf()
        val nextG = gBuf.copyOf()
        val nextB = bBuf.copyOf()
        val nextKnown = known.copyOf()

        for (pass in 0 until 14) {
            var changed = false
            for (y in 0 until rh) {
                val rowOff = y * rw
                for (x in 0 until rw) {
                    val idx = rowOff + x
                    if (!mask.dilated[idx]) continue
                    var sumR = 0f
                    var sumG = 0f
                    var sumB = 0f
                    var cnt = 0
                    for (dy in -1..1) {
                        val ny = y + dy
                        if (ny !in 0 until rh) continue
                        val nRow = ny * rw
                        for (dx in -1..1) {
                            if (dx == 0 && dy == 0) continue
                            val nx = x + dx
                            if (nx !in 0 until rw) continue
                            val nIdx = nRow + nx
                            if (known[nIdx]) {
                                sumR += rBuf[nIdx]
                                sumG += gBuf[nIdx]
                                sumB += bBuf[nIdx]
                                cnt++
                            }
                        }
                    }
                    if (cnt > 0) {
                        nextR[idx] = sumR / cnt
                        nextG[idx] = sumG / cnt
                        nextB[idx] = sumB / cnt
                        nextKnown[idx] = true
                        changed = true
                    }
                }
            }
            System.arraycopy(nextR, 0, rBuf, 0, size)
            System.arraycopy(nextG, 0, gBuf, 0, size)
            System.arraycopy(nextB, 0, bBuf, 0, size)
            System.arraycopy(nextKnown, 0, known, 0, size)
            if (!changed) break
        }

        for (i in 0 until size) {
            val a = mask.featherAlpha[i]
            if (a <= 0f || !known[i]) continue
            val o = origPx[i]
            val invA = 1f - a
            val r = (((o shr 16) and 0xFF) * invA + rBuf[i] * a).roundToInt().coerceIn(0, 255)
            val g = (((o shr 8) and 0xFF) * invA + gBuf[i] * a).roundToInt().coerceIn(0, 255)
            val b = ((o and 0xFF) * invA + bBuf[i] * a).roundToInt().coerceIn(0, 255)
            origPx[i] = (r shl 16) or (g shl 8) or b
        }
        page.setRGB(region.x1, region.y1, rw, rh, origPx, 0, rw)
    }
}
