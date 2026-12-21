package suwayomi.tachidesk.manga.impl.util.storage

/*
 * Copyright (C) Contributors to the Suwayomi project
 *
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/. */

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import com.sun.jna.NativeLibrary
import com.sun.jna.Pointer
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
import suwayomi.tachidesk.manga.impl.Manga
import suwayomi.tachidesk.server.ApplicationDirs
import suwayomi.tachidesk.server.util.OS
import suwayomi.tachidesk.server.util.Platform
import suwayomi.tachidesk.util.ConversionUtil
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get
import java.awt.Color
import java.awt.RenderingHints
import java.awt.image.BufferedImage
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong
import java.util.zip.ZipInputStream
import javax.imageio.IIOImage
import javax.imageio.ImageIO
import javax.imageio.ImageWriteParam
import kotlin.math.cbrt
import kotlin.math.ceil
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.roundToInt

enum class AiColorizeStrength(
    val apiValue: String,
    val blend: Float,
    val chromaBoost: Float,
) {
    PASTEL("pastel", 0.72f, 1.0f),
    BALANCED("balanced", 1.0f, 1.0f),
    VIVID("vivid", 1.0f, 1.18f),
    ;

    companion object {
        fun fromApiValue(raw: String?): AiColorizeStrength? =
            when (raw?.trim()?.lowercase()) {
                "pastel" -> PASTEL
                "balanced" -> BALANCED
                "vivid" -> VIVID
                "true", "1", "on", "default" -> BALANCED
                else -> null
            }
    }
}

object AiColorizeService {
    private val logger = KotlinLogging.logger {}
    private val applicationDirs: ApplicationDirs by lazy { Injekt.get() }
    private val networkHelper: NetworkHelper by lazy { Injekt.get() }

    private const val ORT_DML_NUGET_URL =
        "https://www.nuget.org/api/v2/package/Microsoft.ML.OnnxRuntime.DirectML/1.22.0"
    private const val DIRECTML_NUGET_URL =
        "https://www.nuget.org/api/v2/package/Microsoft.AI.DirectML/1.15.4"

    private const val MAX_COLORIZE_RAM_CACHE_BYTES = 128L * 1024L * 1024L
    private const val MAX_COLORUNET_GRAY_LONG_SIDE = 2200
    private const val COLORIZE_OVERLOAD_MS = 18_000L

    private val envMutex = Mutex()
    private val dmlDownloadMutex = Mutex()
    private val sessionMutex = Mutex()
    private val inferenceSemaphore = Semaphore(1)
    private val cancelGeneration = AtomicLong(0L)
    private val inFlightJobs = ConcurrentHashMap<String, CompletableDeferred<Pair<ByteArray, String>?>>()

    private data class CoverTokens(
        val tokens: FloatArray,
        val brake: FloatArray,
    )

    private val coverTokensCache = ConcurrentHashMap<Int, CoverTokens>()
    private val alreadyColoredCache = ConcurrentHashMap<String, Boolean>()

    private val ramCacheLock = Any()
    private val ramCache = LinkedHashMap<String, Pair<ByteArray, String>>(64, 0.75f, true)
    private var ramCacheBytes = 0L

    @Volatile
    private var ortEnv: OrtEnvironment? = null

    @Volatile
    private var activeProviderLabel: String = "CPU"

    @Volatile
    private var dmlDllPath: String? = null

    @Volatile
    private var loadedModelId: String? = null

    @Volatile
    private var mainSession: OrtSession? = null

    @Volatile
    private var refEncoderSession: OrtSession? = null

    @Volatile
    private var nullTokensData: FloatArray? = null

    fun dmlRuntimeDir(): File = File(applicationDirs.dataRoot, "bin/ai-runtime-dml")

    fun getActiveExecutionProvider(): String = activeProviderLabel

    fun isDirectMlInstalled(): Boolean {
        if (!Platform.current.os.isWindows) return true
        val dir = dmlRuntimeDir()
        return File(dir, "onnxruntime.dll").let { it.isFile && it.length() > 1_000_000L }
    }

    private fun downloadUrlToFile(
        url: String,
        target: File,
    ) {
        val request = Request.Builder().url(url).build()
        networkHelper.client.newCall(request).execute().use { resp ->
            if (!resp.isSuccessful) {
                throw IllegalStateException("HTTP ${resp.code} downloading $url")
            }
            resp.body.byteStream().use { input ->
                target.outputStream().buffered().use { output -> input.copyTo(output) }
            }
        }
    }

    suspend fun ensureDirectMlRuntimeInstalled(): Boolean {
        if (!Platform.current.os.isWindows) return false
        if (isDirectMlInstalled()) return true
        return dmlDownloadMutex.withLock {
            if (isDirectMlInstalled()) return@withLock true
            withContext(Dispatchers.IO) {
                val dir = dmlRuntimeDir()
                dir.mkdirs()
                val tmpPkg = File(dir.parentFile, "ort-dml-1.22.0.nupkg.tmp")
                val tmpDmlPkg = File(dir.parentFile, "directml-1.15.4.nupkg.tmp")
                try {
                    downloadUrlToFile(ORT_DML_NUGET_URL, tmpPkg)
                    ZipInputStream(tmpPkg.inputStream().buffered()).use { zis ->
                        var entry = zis.nextEntry
                        while (entry != null) {
                            val name = entry.name.replace('\\', '/')
                            if (
                                name == "runtimes/win-x64/native/onnxruntime.dll" ||
                                name == "runtimes/win-x64/native/onnxruntime_providers_shared.dll"
                            ) {
                                val outFile = File(dir, File(name).name)
                                val staging = File(dir, "${outFile.name}.tmp")
                                staging.outputStream().buffered().use { out -> zis.copyTo(out) }
                                Files.move(staging.toPath(), outFile.toPath(), StandardCopyOption.REPLACE_EXISTING)
                            }
                            zis.closeEntry()
                            entry = zis.nextEntry
                        }
                    }

                    // Reuse DirectML.dll from mangajanai if present, else fetch official Microsoft.AI.DirectML NuGet.
                    val targetDirectMl = File(dir, "DirectML.dll")
                    if (!targetDirectMl.isFile || targetDirectMl.length() < 100_000L) {
                        val existingMjDml = File(applicationDirs.dataRoot, "bin/mangajanai/DirectML.dll")
                        if (existingMjDml.isFile && existingMjDml.length() > 100_000L) {
                            Files.copy(existingMjDml.toPath(), targetDirectMl.toPath(), StandardCopyOption.REPLACE_EXISTING)
                        } else {
                            runCatching {
                                downloadUrlToFile(DIRECTML_NUGET_URL, tmpDmlPkg)
                                ZipInputStream(tmpDmlPkg.inputStream().buffered()).use { zis ->
                                    var entry = zis.nextEntry
                                    while (entry != null) {
                                        val name = entry.name.replace('\\', '/')
                                        if (name.endsWith("x64-win/DirectML.dll")) {
                                            val staging = File(dir, "DirectML.dll.tmp")
                                            staging.outputStream().buffered().use { out -> zis.copyTo(out) }
                                            Files.move(
                                                staging.toPath(),
                                                targetDirectMl.toPath(),
                                                StandardCopyOption.REPLACE_EXISTING,
                                            )
                                            break
                                        }
                                        zis.closeEntry()
                                        entry = zis.nextEntry
                                    }
                                }
                            }
                        }
                    }

                    isDirectMlInstalled()
                } catch (e: Exception) {
                    logger.warn(e) { "Failed to download DirectML native runtime; will use CPU fallback" }
                    false
                } finally {
                    tmpPkg.delete()
                    tmpDmlPkg.delete()
                }
            }
        }
    }

    internal suspend fun getOrCreateEnv(): OrtEnvironment {
        ortEnv?.let { return it }
        return envMutex.withLock {
            ortEnv?.let { return@withLock it }
            withContext(Dispatchers.IO) {
                if (Platform.current.os.isWindows) {
                    ensureDirectMlRuntimeInstalled()
                    val dir = dmlRuntimeDir()
                    val ortDll = File(dir, "onnxruntime.dll")
                    val dmlDll = File(dir, "DirectML.dll")
                    if (ortDll.isFile && ortDll.length() > 1_000_000L) {
                        if (dmlDll.isFile && dmlDll.length() > 100_000L) {
                            runCatching { System.load(dmlDll.absolutePath) }
                        }
                        System.setProperty("onnxruntime.native.onnxruntime.path", ortDll.absolutePath)
                        dmlDllPath = ortDll.absolutePath
                    }
                }
                val env = OrtEnvironment.getEnvironment()
                ortEnv = env
                env
            }
        }
    }

    private fun tryAppendDirectMl(
        options: OrtSession.SessionOptions,
        dllPath: String,
    ): Boolean =
        runCatching {
            val lib = NativeLibrary.getInstance(dllPath)
            val fn = lib.getFunction("OrtSessionOptionsAppendExecutionProvider_DML")
            val handleField = OrtSession.SessionOptions::class.java.getDeclaredField("nativeHandle")
            handleField.isAccessible = true
            val handle = handleField.getLong(options)
            val statusPtr = fn.invokePointer(arrayOf(Pointer(handle), 0))
            statusPtr == null
        }.onFailure { e ->
            logger.warn(e) { "DirectML provider attach failed; falling back to CPU" }
        }.getOrDefault(false)

    internal fun createOrtSession(
        env: OrtEnvironment,
        modelFile: File,
        preferGpu: Boolean = true,
        optLevel: OrtSession.SessionOptions.OptLevel = OrtSession.SessionOptions.OptLevel.ALL_OPT,
    ): OrtSession {
        val os = Platform.current.os
        if (preferGpu && os.isWindows && dmlDllPath != null) {
            val dmlOpts = OrtSession.SessionOptions()
            try {
                dmlOpts.setExecutionMode(OrtSession.SessionOptions.ExecutionMode.SEQUENTIAL)
                dmlOpts.setMemoryPatternOptimization(false)
                dmlOpts.setOptimizationLevel(optLevel)
                if (tryAppendDirectMl(dmlOpts, dmlDllPath!!)) {
                    val session = env.createSession(modelFile.absolutePath, dmlOpts)
                    activeProviderLabel = "DirectML GPU"
                    return session
                }
            } catch (e: Exception) {
                logger.warn(e) { "DirectML session creation failed for ${modelFile.name}, falling back to CPU" }
            } finally {
                runCatching { dmlOpts.close() }
            }
        }

        if (preferGpu && os is OS.MACOS) {
            val coreMlOpts = OrtSession.SessionOptions()
            try {
                coreMlOpts.addCoreML()
                coreMlOpts.setOptimizationLevel(OrtSession.SessionOptions.OptLevel.ALL_OPT)
                val session = env.createSession(modelFile.absolutePath, coreMlOpts)
                activeProviderLabel = "CoreML GPU"
                return session
            } catch (e: Exception) {
                logger.warn(e) { "CoreML session creation failed for ${modelFile.name}, falling back to CPU" }
            } finally {
                runCatching { coreMlOpts.close() }
            }
        }

        val cpuOpts = OrtSession.SessionOptions()
        try {
            val threads = Runtime.getRuntime().availableProcessors().coerceIn(2, 8)
            cpuOpts.setIntraOpNumThreads(threads)
            cpuOpts.setInterOpNumThreads(1)
            cpuOpts.setOptimizationLevel(OrtSession.SessionOptions.OptLevel.ALL_OPT)
            cpuOpts.setMemoryPatternOptimization(true)
            activeProviderLabel = "Native CPU ($threads threads)"
            return env.createSession(modelFile.absolutePath, cpuOpts)
        } finally {
            runCatching { cpuOpts.close() }
        }
    }

    private suspend fun ensureModelLoaded(modelId: String): Pair<OrtEnvironment, OrtSession> {
        val env = getOrCreateEnv()
        val existing = mainSession
        if (loadedModelId == modelId && existing != null) {
            return env to existing
        }
        return sessionMutex.withLock {
            val again = mainSession
            if (loadedModelId == modelId && again != null) {
                return@withLock env to again
            }
            withContext(Dispatchers.IO) {
                releaseSessionsUnlocked()
                val modelDir = File(applicationDirs.dataRoot, "bin/ai-models/$modelId")
                when (modelId) {
                    AiUpscaleService.MODEL_COLORUNET_MANGA_61M -> {
                        val colorizerFile = File(modelDir, "colorizer-ref-fp16.onnx")
                        val refFile = File(modelDir, "ref-encoder-fp16.onnx")
                        val nullFile = File(modelDir, "null-tokens.bin")
                        if (!colorizerFile.isFile || !refFile.isFile || !nullFile.isFile) {
                            throw IllegalStateException("ColorUNet-Manga 61M files are missing")
                        }
                        mainSession = createOrtSession(env, colorizerFile, preferGpu = true)
                        refEncoderSession = createOrtSession(env, refFile, preferGpu = true)
                        val rawBytes = nullFile.readBytes()
                        val fb = ByteBuffer.wrap(rawBytes).order(ByteOrder.LITTLE_ENDIAN).asFloatBuffer()
                        val arr = FloatArray(fb.remaining())
                        fb.get(arr)
                        nullTokensData = arr
                    }
                    AiUpscaleService.MODEL_DDCOLOR_TINY -> {
                        val file = File(modelDir, "ddcolor-tiny-512-mixed.onnx")
                        if (!file.isFile) throw IllegalStateException("DDColor Tiny model file is missing")
                        mainSession = createOrtSession(env, file, preferGpu = true)
                    }
                    AiUpscaleService.MODEL_MANGA_COLOR_V2_FP16 -> {
                        val file = File(modelDir, "manga-colorize-fp16.onnx")
                        if (!file.isFile) throw IllegalStateException("Manga Colorizer FP16 model file is missing")
                        mainSession = createOrtSession(env, file, preferGpu = true)
                    }
                    AiUpscaleService.MODEL_MANGA_COLOR_V2_INT8 -> {
                        val file = File(modelDir, "manga-colorizer-int8.onnx")
                        if (!file.isFile) throw IllegalStateException("Manga Colorizer INT8 model file is missing")
                        // INT8 QDQ must run on native CPU (DirectML crashes on QDQ ops).
                        mainSession = createOrtSession(env, file, preferGpu = false)
                    }
                    else -> throw IllegalArgumentException("Unsupported colorize model: $modelId")
                }
                loadedModelId = modelId
                logger.info { "Server AI Colorize loaded [$modelId] on $activeProviderLabel" }
                env to mainSession!!
            }
        }
    }

    private fun releaseSessionsUnlocked() {
        runCatching { mainSession?.close() }
        runCatching { refEncoderSession?.close() }
        mainSession = null
        refEncoderSession = null
        nullTokensData = null
        loadedModelId = null
        coverTokensCache.clear()
    }

    fun unloadModelIfMatches(modelId: String) {
        if (loadedModelId == modelId) {
            releaseSessionsUnlocked()
        }
    }

    fun cancelActiveJobs() {
        cancelGeneration.incrementAndGet()
        inFlightJobs.entries.toList().forEach { (key, deferred) ->
            if (!deferred.isCompleted) {
                deferred.complete(null)
            }
            inFlightJobs.remove(key, deferred)
        }
    }

    fun measureRamCache(): Pair<Long, Int> =
        synchronized(ramCacheLock) {
            ramCacheBytes to ramCache.size
        }

    fun clearRamCache(): Pair<Long, Int> =
        synchronized(ramCacheLock) {
            val snapshot = ramCacheBytes to ramCache.size
            ramCache.clear()
            ramCacheBytes = 0L
            alreadyColoredCache.clear()
            snapshot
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
        alreadyColoredCache.keys.removeIf { it.contains(marker) }
        return removed
    }

    private fun getRamCached(key: String): Pair<ByteArray, String>? =
        synchronized(ramCacheLock) {
            ramCache[key]
        }

    private fun putRamCached(
        key: String,
        bytes: ByteArray,
        mime: String,
    ) {
        if (bytes.isEmpty() || bytes.size > 16 * 1024 * 1024) return
        synchronized(ramCacheLock) {
            ramCache.remove(key)?.let { old -> ramCacheBytes -= old.first.size }
            while (ramCacheBytes + bytes.size > MAX_COLORIZE_RAM_CACHE_BYTES && ramCache.isNotEmpty()) {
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

    internal fun decodeImageBytes(
        bytes: ByteArray,
        mime: String?,
    ): BufferedImage? {
        val normalizedMime =
            when (mime?.trim()?.lowercase()) {
                "image/jpg" -> "image/jpeg"
                else -> mime?.trim()?.lowercase()
            }
        if (!normalizedMime.isNullOrBlank()) {
            runCatching { ConversionUtil.readImage(ByteArrayInputStream(bytes), normalizedMime) }
                .getOrNull()
                ?.let { return it }
        }
        return runCatching { ImageIO.read(ByteArrayInputStream(bytes)) }.getOrNull()
    }

    private fun resizeRgb(
        src: BufferedImage,
        targetW: Int,
        targetH: Int,
    ): BufferedImage {
        val dst = BufferedImage(targetW, targetH, BufferedImage.TYPE_INT_RGB)
        val g = dst.createGraphics()
        try {
            g.color = Color.WHITE
            g.fillRect(0, 0, targetW, targetH)
            g.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BILINEAR)
            g.setRenderingHint(RenderingHints.KEY_RENDERING, RenderingHints.VALUE_RENDER_QUALITY)
            g.drawImage(src, 0, 0, targetW, targetH, null)
        } finally {
            g.dispose()
        }
        return dst
    }

    private fun toOpaqueRgb(src: BufferedImage): BufferedImage {
        if (src.type == BufferedImage.TYPE_INT_RGB) return src
        val dst = BufferedImage(src.width, src.height, BufferedImage.TYPE_INT_RGB)
        val g = dst.createGraphics()
        try {
            g.color = Color.WHITE
            g.fillRect(0, 0, src.width, src.height)
            g.drawImage(src, 0, 0, null)
        } finally {
            g.dispose()
        }
        return dst
    }

    internal fun isImageAlreadyColored(img: BufferedImage): Boolean {
        val sample = resizeRgb(img, 96, 96)
        val pixels = sample.getRGB(0, 0, 96, 96, null, 0, 96)
        var colored = 0
        for (rgb in pixels) {
            val r = (rgb shr 16) and 0xFF
            val g = (rgb shr 8) and 0xFF
            val b = rgb and 0xFF
            val maxC = max(r, max(g, b))
            val minC = min(r, min(g, b))
            val delta = maxC - minC
            val sat = if (maxC > 0) delta.toFloat() / maxC else 0f
            if (delta > 38 && sat > 0.24f) {
                colored += 1
            }
        }
        return colored.toFloat() / (96f * 96f) > 0.065f
    }

    private fun encodeOutputImage(image: BufferedImage): Pair<ByteArray, String> {
        val webpWriters = ImageIO.getImageWritersByMIMEType("image/webp")
        if (webpWriters.hasNext()) {
            val writer = webpWriters.next()
            try {
                val baos = ByteArrayOutputStream(128 * 1024)
                ImageIO.createImageOutputStream(baos).use { ios ->
                    writer.output = ios
                    val param = writer.defaultWriteParam
                    if (param.canWriteCompressed()) {
                        param.compressionMode = ImageWriteParam.MODE_EXPLICIT
                        param.compressionTypes?.firstOrNull { it.equals("Lossy", ignoreCase = true) }?.let {
                            param.compressionType = it
                        }
                        param.compressionQuality = 0.86f
                    }
                    writer.write(null, IIOImage(image, null, null), param)
                }
                return baos.toByteArray() to "image/webp"
            } catch (e: Exception) {
                logger.debug(e) { "WebP encode fallback to JPEG" }
            } finally {
                writer.dispose()
            }
        }
        val baos = ByteArrayOutputStream(128 * 1024)
        ImageIO.write(image, "jpg", baos)
        return baos.toByteArray() to "image/jpeg"
    }

    private fun srgbToLabL(g: Float): Float {
        val lin = if (g > 0.04045f) ((g + 0.055f) / 1.055f).toDouble().pow(2.4).toFloat() else g / 12.92f
        val d = 6.0 / 29.0
        val f = if (lin > d * d * d) cbrt(lin.toDouble()).toFloat() else (lin / (3.0 * d * d) + 4.0 / 29.0).toFloat()
        return 116f * f - 16f
    }

    private fun linearToSrgb(v: Double): Int {
        val c = v.coerceIn(0.0, 1.0)
        val s = if (c > 0.0031308) 1.055 * c.pow(1.0 / 2.4) - 0.055 else 12.92 * c
        return (s * 255.0).roundToInt().coerceIn(0, 255)
    }

    private fun labToSrgbInt(
        lVal: Float,
        aVal: Float,
        bVal: Float,
    ): Int {
        val d = 6.0 / 29.0
        val fy = (lVal + 16.0) / 116.0
        val fx = fy + aVal / 500.0
        val fz = fy - bVal / 200.0
        val x = 0.95047 * if (fx > d) fx * fx * fx else 3.0 * d * d * (fx - 4.0 / 29.0)
        val y = 1.0 * if (fy > d) fy * fy * fy else 3.0 * d * d * (fy - 4.0 / 29.0)
        val z = 1.08883 * if (fz > d) fz * fz * fz else 3.0 * d * d * (fz - 4.0 / 29.0)

        val rl = 3.2404542 * x - 1.5371385 * y - 0.4985314 * z
        val gl = -0.969266 * x + 1.8760108 * y + 0.041556 * z
        val bl = 0.0556434 * x - 0.2040259 * y + 1.0572252 * z

        val r = linearToSrgb(rl)
        val g = linearToSrgb(gl)
        val b = linearToSrgb(bl)
        return (r shl 16) or (g shl 8) or b
    }

    private fun extractFloatArray(tensor: OnnxTensor): FloatArray {
        val buf = tensor.floatBuffer
        val out = FloatArray(buf.remaining())
        buf.get(out)
        return out
    }

    private suspend fun getOrComputeCoverTokens(
        env: OrtEnvironment,
        mangaId: Int,
    ): CoverTokens {
        val fallbackTokens = nullTokensData ?: FloatArray(64 * 256)
        val fallback = CoverTokens(fallbackTokens, floatArrayOf(1.0f))
        val encoder = refEncoderSession ?: return fallback
        coverTokensCache[mangaId]?.let { return it }

        val computed =
            runCatching {
                val (thumbStream, thumbMime) = Manga.getMangaThumbnail(mangaId)
                val coverBytes = thumbStream.use { it.readBytes() }
                val coverImg = decodeImageBytes(coverBytes, thumbMime) ?: return@runCatching fallback
                if (!isImageAlreadyColored(coverImg)) {
                    return@runCatching fallback
                }
                val resized = resizeRgb(coverImg, 256, 256)
                val pixels = resized.getRGB(0, 0, 256, 256, null, 0, 256)
                val plane = 256 * 256
                val refData = FloatArray(3 * plane)
                for (i in 0 until plane) {
                    val rgb = pixels[i]
                    refData[i] = ((rgb shr 16) and 0xFF) / 255f
                    refData[plane + i] = ((rgb shr 8) and 0xFF) / 255f
                    refData[plane * 2 + i] = (rgb and 0xFF) / 255f
                }
                OnnxTensor.createTensor(env, FloatBuffer.wrap(refData), longArrayOf(1, 3, 256, 256)).use { refTensor ->
                    encoder.run(mapOf("ref" to refTensor)).use { result ->
                        val tokensTensor = result.get("tokens").orElse(null) as? OnnxTensor
                        val brakeTensor = result.get("brake").orElse(null) as? OnnxTensor
                        if (tokensTensor != null && brakeTensor != null) {
                            CoverTokens(extractFloatArray(tokensTensor), extractFloatArray(brakeTensor))
                        } else {
                            fallback
                        }
                    }
                }
            }.getOrDefault(fallback)

        coverTokensCache[mangaId] = computed
        return computed
    }

    private fun mergeColorOntoFullRes(
        origRgb: BufferedImage,
        colorImg: BufferedImage,
        lowGrayImg: BufferedImage,
        strength: AiColorizeStrength,
    ): BufferedImage {
        val fullW = origRgb.width
        val fullH = origRgb.height
        val upColor = if (colorImg.width == fullW && colorImg.height == fullH) colorImg else resizeRgb(colorImg, fullW, fullH)
        val upLow = if (lowGrayImg.width == fullW && lowGrayImg.height == fullH) lowGrayImg else resizeRgb(lowGrayImg, fullW, fullH)
        val origPixels = origRgb.getRGB(0, 0, fullW, fullH, null, 0, fullW)
        val colorPixels = upColor.getRGB(0, 0, fullW, fullH, null, 0, fullW)
        val lowPixels = upLow.getRGB(0, 0, fullW, fullH, null, 0, fullW)
        val outPixels = IntArray(origPixels.size)
        val blend = strength.blend
        val satBoost = strength.chromaBoost

        for (i in origPixels.indices) {
            val op = origPixels[i]
            val origL = (0.299f * ((op shr 16) and 0xFF) + 0.587f * ((op shr 8) and 0xFF) + 0.114f * (op and 0xFF)) / 255f
            if (origL < 0.07f) {
                val ink = (origL * 255f).roundToInt().coerceIn(0, 255)
                outPixels[i] = (ink shl 16) or (ink shl 8) or ink
                continue
            }
            val lowL = (lowPixels[i] and 0xFF) / 255f
            val ratio = ((origL + 0.02f) / (lowL + 0.02f)).coerceIn(0f, 1.85f)
            val cp = colorPixels[i]
            var cr = (((cp shr 16) and 0xFF) / 255f * ratio).coerceIn(0f, 1f)
            var cg = (((cp shr 8) and 0xFF) / 255f * ratio).coerceIn(0f, 1f)
            var cb = ((cp and 0xFF) / 255f * ratio).coerceIn(0f, 1f)
            if (satBoost > 1.01f) {
                val lum = 0.299f * cr + 0.587f * cg + 0.114f * cb
                cr = (lum + (cr - lum) * satBoost).coerceIn(0f, 1f)
                cg = (lum + (cg - lum) * satBoost).coerceIn(0f, 1f)
                cb = (lum + (cb - lum) * satBoost).coerceIn(0f, 1f)
            }

            val r = ((origL + (cr - origL) * blend) * 255f).roundToInt().coerceIn(0, 255)
            val g = ((origL + (cg - origL) * blend) * 255f).roundToInt().coerceIn(0, 255)
            val b = ((origL + (cb - origL) * blend) * 255f).roundToInt().coerceIn(0, 255)
            outPixels[i] = (r shl 16) or (g shl 8) or b
        }
        val out = BufferedImage(fullW, fullH, BufferedImage.TYPE_INT_RGB)
        out.setRGB(0, 0, fullW, fullH, outPixels, 0, fullW)
        return out
    }

    private suspend fun runColorUNet(
        env: OrtEnvironment,
        session: OrtSession,
        origRgb: BufferedImage,
        mangaId: Int,
        strength: AiColorizeStrength,
    ): BufferedImage {
        val maxDim = max(origRgb.width, origRgb.height)
        val needsHiResMerge = maxDim > MAX_COLORUNET_GRAY_LONG_SIDE
        val scaleWork = min(1f, MAX_COLORUNET_GRAY_LONG_SIDE.toFloat() / maxDim)
        val workW = max(32, (origRgb.width * scaleWork).roundToInt())
        val workH = max(32, (origRgb.height * scaleWork).roundToInt())

        val scaleSmall = 768f / maxDim
        val smallW = max(32, ((origRgb.width * scaleSmall) / 32f).roundToInt() * 32)
        val smallH = max(32, ((origRgb.height * scaleSmall) / 32f).roundToInt() * 32)

        val workImg = if (workW == origRgb.width && workH == origRgb.height) origRgb else resizeRgb(origRgb, workW, workH)
        val smallImg = resizeRgb(origRgb, smallW, smallH)

        val workPixels = workImg.getRGB(0, 0, workW, workH, null, 0, workW)
        val smallPixels = smallImg.getRGB(0, 0, smallW, smallH, null, 0, smallW)

        val workCount = workW * workH
        val grayArr = FloatArray(workCount)
        for (i in 0 until workCount) {
            val rgb = workPixels[i]
            grayArr[i] = (0.299f * ((rgb shr 16) and 0xFF) + 0.587f * ((rgb shr 8) and 0xFF) + 0.114f * (rgb and 0xFF)) / 255f
        }

        val smallCount = smallW * smallH
        val smallArr = FloatArray(smallCount)
        for (i in 0 until smallCount) {
            val rgb = smallPixels[i]
            smallArr[i] = (0.299f * ((rgb shr 16) and 0xFF) + 0.587f * ((rgb shr 8) and 0xFF) + 0.114f * (rgb and 0xFF)) / 255f
        }

        val cover = getOrComputeCoverTokens(env, mangaId)
        val rgbData =
            OnnxTensor.createTensor(env, FloatBuffer.wrap(grayArr), longArrayOf(1, 1, workH.toLong(), workW.toLong())).use { grayT ->
                OnnxTensor.createTensor(env, FloatBuffer.wrap(smallArr), longArrayOf(1, 1, smallH.toLong(), smallW.toLong())).use { smallT ->
                    OnnxTensor.createTensor(env, FloatBuffer.wrap(cover.tokens), longArrayOf(1, 64, 256)).use { tokT ->
                        OnnxTensor.createTensor(env, FloatBuffer.wrap(cover.brake), longArrayOf(1)).use { brakeT ->
                            val feeds = mapOf("gray" to grayT, "small" to smallT, "tokens" to tokT, "brake" to brakeT)
                            session.run(feeds).use { result ->
                                val outTensor = (result.get("rgb").orElse(null) ?: result[0]) as OnnxTensor
                                extractFloatArray(outTensor)
                            }
                        }
                    }
                }
            }

        val outPixels = IntArray(workCount)
        val blend = strength.blend
        val satBoost = strength.chromaBoost
        for (i in 0 until workCount) {
            val g = grayArr[i]
            var r = rgbData[i].coerceIn(0f, 1f)
            var gr = rgbData[workCount + i].coerceIn(0f, 1f)
            var b = rgbData[workCount * 2 + i].coerceIn(0f, 1f)
            if (!needsHiResMerge && satBoost > 1.01f) {
                val lum = 0.299f * r + 0.587f * gr + 0.114f * b
                r = (lum + (r - lum) * satBoost).coerceIn(0f, 1f)
                gr = (lum + (gr - lum) * satBoost).coerceIn(0f, 1f)
                b = (lum + (b - lum) * satBoost).coerceIn(0f, 1f)
            }
            val fr = if (needsHiResMerge) r else g + (r - g) * blend
            val fg = if (needsHiResMerge) gr else g + (gr - g) * blend
            val fb = if (needsHiResMerge) b else g + (b - g) * blend
            outPixels[i] =
                ((fr * 255f).roundToInt().coerceIn(0, 255) shl 16) or
                ((fg * 255f).roundToInt().coerceIn(0, 255) shl 8) or
                (fb * 255f).roundToInt().coerceIn(0, 255)
        }
        val workOut = BufferedImage(workW, workH, BufferedImage.TYPE_INT_RGB)
        workOut.setRGB(0, 0, workW, workH, outPixels, 0, workW)
        return if (needsHiResMerge) mergeColorOntoFullRes(origRgb, workOut, workImg, strength) else workOut
    }

    private fun runDDColor(
        env: OrtEnvironment,
        session: OrtSession,
        origRgb: BufferedImage,
        strength: AiColorizeStrength,
    ): BufferedImage {
        val side = 512
        val smallImg = resizeRgb(origRgb, side, side)
        val smallPixels = smallImg.getRGB(0, 0, side, side, null, 0, side)
        val plane = side * side
        val inputArr = FloatArray(3 * plane)
        for (i in 0 until plane) {
            val rgb = smallPixels[i]
            val g = (0.299f * ((rgb shr 16) and 0xFF) + 0.587f * ((rgb shr 8) and 0xFF) + 0.114f * (rgb and 0xFF)) / 255f
            inputArr[i] = g
            inputArr[plane + i] = g
            inputArr[plane * 2 + i] = g
        }

        val inputName = session.inputNames.firstOrNull() ?: "input"
        val abData =
            OnnxTensor.createTensor(env, FloatBuffer.wrap(inputArr), longArrayOf(1, 3, side.toLong(), side.toLong())).use { inT ->
                session.run(mapOf(inputName to inT)).use { result ->
                    val outTensor = (result.get("output").orElse(null) ?: result[0]) as OnnxTensor
                    extractFloatArray(outTensor)
                }
            }

        val fullW = origRgb.width
        val fullH = origRgb.height
        val origPixels = origRgb.getRGB(0, 0, fullW, fullH, null, 0, fullW)
        val outPixels = IntArray(origPixels.size)
        val blend = strength.blend * strength.chromaBoost

        val scaleX = (side - 1).toFloat() / max(1, fullW - 1)
        val scaleY = (side - 1).toFloat() / max(1, fullH - 1)

        for (y in 0 until fullH) {
            val sy = y * scaleY
            val y0 = sy.toInt().coerceIn(0, side - 1)
            val y1 = min(side - 1, y0 + 1)
            val fy = sy - y0
            val row0 = y0 * side
            val row1 = y1 * side

            for (x in 0 until fullW) {
                val idx = y * fullW + x
                val op = origPixels[idx]
                val g = (0.299f * ((op shr 16) and 0xFF) + 0.587f * ((op shr 8) and 0xFF) + 0.114f * (op and 0xFF)) / 255f
                val lVal = srgbToLabL(g)
                if (lVal < 8f) {
                    val v = (g * 255f).roundToInt().coerceIn(0, 255)
                    outPixels[idx] = (v shl 16) or (v shl 8) or v
                    continue
                }
                val sx = x * scaleX
                val x0 = sx.toInt().coerceIn(0, side - 1)
                val x1 = min(side - 1, x0 + 1)
                val fx = sx - x0

                val i00 = row0 + x0
                val i10 = row0 + x1
                val i01 = row1 + x0
                val i11 = row1 + x1

                val a0 = abData[i00] * (1f - fx) + abData[i10] * fx
                val a1 = abData[i01] * (1f - fx) + abData[i11] * fx
                var aVal = (a0 * (1f - fy) + a1 * fy) * blend

                val b0 = abData[plane + i00] * (1f - fx) + abData[plane + i10] * fx
                val b1 = abData[plane + i01] * (1f - fx) + abData[plane + i11] * fx
                var bVal = (b0 * (1f - fy) + b1 * fy) * blend

                val chroma = hypot(aVal.toDouble(), bVal.toDouble()).toFloat()
                if (chroma < 4f) {
                    val s = chroma / 4f
                    aVal *= s
                    bVal *= s
                } else if (chroma > 85f) {
                    val cap = 85f / chroma
                    aVal *= cap
                    bVal *= cap
                }
                if (lVal > 95f && chroma < 16f) {
                    val paperFade = ((99f - lVal) / 4f).coerceIn(0f, 1f)
                    aVal *= paperFade
                    bVal *= paperFade
                }
                outPixels[idx] = labToSrgbInt(lVal, aVal, bVal)
            }
        }
        val out = BufferedImage(fullW, fullH, BufferedImage.TYPE_INT_RGB)
        out.setRGB(0, 0, fullW, fullH, outPixels, 0, fullW)
        return out
    }

    private fun runMangaColorV2(
        env: OrtEnvironment,
        session: OrtSession,
        modelId: String,
        origRgb: BufferedImage,
        strength: AiColorizeStrength,
    ): BufferedImage {
        val longSide = if (modelId == AiUpscaleService.MODEL_MANGA_COLOR_V2_INT8) 576f else 768f
        val scale = longSide / max(origRgb.width, origRgb.height)
        val contentW = max(1, (origRgb.width * scale).roundToInt())
        val contentH = max(1, (origRgb.height * scale).roundToInt())
        val padW = ceil(contentW / 32.0).toInt() * 32
        val padH = ceil(contentH / 32.0).toInt() * 32

        val smallImg = resizeRgb(origRgb, contentW, contentH)
        val smallPixels = smallImg.getRGB(0, 0, contentW, contentH, null, 0, contentW)
        val planeSize = padW * padH
        val inputArr = FloatArray(5 * planeSize)
        inputArr.fill(1.0f, 0, planeSize)

        for (y in 0 until contentH) {
            for (x in 0 until contentW) {
                val rgb = smallPixels[y * contentW + x]
                val gray = (0.299f * ((rgb shr 16) and 0xFF) + 0.587f * ((rgb shr 8) and 0xFF) + 0.114f * (rgb and 0xFF)) / 255f
                inputArr[y * padW + x] = gray
            }
        }

        val inputName =
            session.inputNames.firstOrNull()
                ?: if (modelId == AiUpscaleService.MODEL_MANGA_COLOR_V2_INT8) "sketch_and_hints" else "input"
        val rgbData =
            OnnxTensor.createTensor(env, FloatBuffer.wrap(inputArr), longArrayOf(1, 5, padH.toLong(), padW.toLong())).use { inT ->
                session.run(mapOf(inputName to inT)).use { result ->
                    val outTensor = (result.get("rgb").orElse(null) ?: result[0]) as OnnxTensor
                    extractFloatArray(outTensor)
                }
            }

        var isSigned = modelId == AiUpscaleService.MODEL_MANGA_COLOR_V2_INT8
        if (!isSigned) {
            var i = 0
            while (i < min(2000, rgbData.size)) {
                if (rgbData[i] < -0.05f) {
                    isSigned = true
                    break
                }
                i += 7
            }
        }

        val predPixels = IntArray(contentW * contentH)
        val lowGrayPixels = IntArray(contentW * contentH)
        for (y in 0 until contentH) {
            for (x in 0 until contentW) {
                val pIdx = y * padW + x
                var r = rgbData[pIdx]
                var g = rgbData[planeSize + pIdx]
                var b = rgbData[planeSize * 2 + pIdx]
                if (isSigned) {
                    r = r * 0.5f + 0.5f
                    g = g * 0.5f + 0.5f
                    b = b * 0.5f + 0.5f
                }
                val oIdx = y * contentW + x
                predPixels[oIdx] =
                    ((r.coerceIn(0f, 1f) * 255f).roundToInt() shl 16) or
                    ((g.coerceIn(0f, 1f) * 255f).roundToInt() shl 8) or
                    (b.coerceIn(0f, 1f) * 255f).roundToInt()
                val gv = (inputArr[pIdx] * 255f).roundToInt().coerceIn(0, 255)
                lowGrayPixels[oIdx] = (gv shl 16) or (gv shl 8) or gv
            }
        }

        val predImg = BufferedImage(contentW, contentH, BufferedImage.TYPE_INT_RGB)
        predImg.setRGB(0, 0, contentW, contentH, predPixels, 0, contentW)
        val lowGrayImg = BufferedImage(contentW, contentH, BufferedImage.TYPE_INT_RGB)
        lowGrayImg.setRGB(0, 0, contentW, contentH, lowGrayPixels, 0, contentW)

        val fullW = origRgb.width
        val fullH = origRgb.height
        val upPred = resizeRgb(predImg, fullW, fullH).getRGB(0, 0, fullW, fullH, null, 0, fullW)
        val upLow = resizeRgb(lowGrayImg, fullW, fullH).getRGB(0, 0, fullW, fullH, null, 0, fullW)
        val origPixels = origRgb.getRGB(0, 0, fullW, fullH, null, 0, fullW)
        val outPixels = IntArray(origPixels.size)
        val blend = strength.blend

        for (i in origPixels.indices) {
            val op = origPixels[i]
            val gray = (0.299f * ((op shr 16) and 0xFF) + 0.587f * ((op shr 8) and 0xFF) + 0.114f * (op and 0xFF)) / 255f
            if (gray < 0.07f) {
                val ink = (gray * 255f).roundToInt().coerceIn(0, 255)
                outPixels[i] = (ink shl 16) or (ink shl 8) or ink
                continue
            }
            val low = (upLow[i] and 0xFF) / 255f
            val ratio = ((gray + 0.02f) / (low + 0.02f)).coerceIn(0f, 2f)
            val up = upPred[i]
            val pr = (((up shr 16) and 0xFF) / 255f * ratio).coerceIn(0f, 1f)
            val pg = (((up shr 8) and 0xFF) / 255f * ratio).coerceIn(0f, 1f)
            val pb = ((up and 0xFF) / 255f * ratio).coerceIn(0f, 1f)

            val r = ((gray + (pr - gray) * blend) * 255f).roundToInt().coerceIn(0, 255)
            val g = ((gray + (pg - gray) * blend) * 255f).roundToInt().coerceIn(0, 255)
            val b = ((gray + (pb - gray) * blend) * 255f).roundToInt().coerceIn(0, 255)
            outPixels[i] = (r shl 16) or (g shl 8) or b
        }
        val out = BufferedImage(fullW, fullH, BufferedImage.TYPE_INT_RGB)
        out.setRGB(0, 0, fullW, fullH, outPixels, 0, fullW)
        return out
    }

    private fun resolveActiveColorizeModelId(requestedModelId: String?): String? {
        val candidateId = requestedModelId?.takeIf { it.isNotBlank() } ?: AiUpscaleService.getActiveColorizeModelId()
        val candidate = AiUpscaleService.findSpec(candidateId)
        if (candidate != null && candidate.kind == AiModelKind.COLORIZE && AiUpscaleService.isModelInstalled(candidate.id)) {
            return candidate.id
        }
        return AiUpscaleService.CATALOG.firstOrNull { it.kind == AiModelKind.COLORIZE && AiUpscaleService.isModelInstalled(it.id) }?.id
    }

    suspend fun benchmarkModel(modelId: String): Pair<Int, String> =
        inferenceSemaphore.withPermit {
            withContext(Dispatchers.IO) {
                val (env, session) = ensureModelLoaded(modelId)
                val synthetic = BufferedImage(720, 1080, BufferedImage.TYPE_INT_RGB)
                val g = synthetic.createGraphics()
                try {
                    g.color = Color(242, 242, 242)
                    g.fillRect(0, 0, 720, 1080)
                    g.color = Color(24, 24, 24)
                    g.drawRect(32, 32, 656, 1016)
                    g.fillOval(220, 200, 280, 320)
                    g.color = Color(145, 145, 145)
                    g.fillRect(140, 560, 440, 360)
                } finally {
                    g.dispose()
                }
                // Warmup pass (compiles DirectML / ORT graph kernels)
                when (modelId) {
                    AiUpscaleService.MODEL_COLORUNET_MANGA_61M ->
                        runColorUNet(env, session, synthetic, -1, AiColorizeStrength.BALANCED)
                    AiUpscaleService.MODEL_DDCOLOR_TINY ->
                        runDDColor(env, session, synthetic, AiColorizeStrength.BALANCED)
                    else ->
                        runMangaColorV2(env, session, modelId, synthetic, AiColorizeStrength.BALANCED)
                }
                val startNs = System.nanoTime()
                when (modelId) {
                    AiUpscaleService.MODEL_COLORUNET_MANGA_61M ->
                        runColorUNet(env, session, synthetic, -1, AiColorizeStrength.BALANCED)
                    AiUpscaleService.MODEL_DDCOLOR_TINY ->
                        runDDColor(env, session, synthetic, AiColorizeStrength.BALANCED)
                    else ->
                        runMangaColorV2(env, session, modelId, synthetic, AiColorizeStrength.BALANCED)
                }
                val elapsedMs = ((System.nanoTime() - startNs) / 1_000_000L).toInt().coerceAtLeast(1)
                elapsedMs to activeProviderLabel
            }
        }

    suspend fun colorizePageStream(
        mangaId: Int,
        chapterId: Int,
        pageIndex: Int,
        strength: AiColorizeStrength,
        sourceStream: InputStream,
        sourceMime: String,
        modelId: String? = null,
        upscaleKeyPart: String = "orig",
    ): Pair<InputStream, String> {
        val resolvedModelId = resolveActiveColorizeModelId(modelId) ?: return sourceStream to sourceMime
        val jobKey = "$resolvedModelId:${strength.apiValue}:$upscaleKeyPart:$mangaId:$chapterId:$pageIndex"

        getRamCached(jobKey)?.let { (cachedBytes, cachedMime) ->
            sourceStream.close()
            return ByteArrayInputStream(cachedBytes) to cachedMime
        }

        val colorCheckKey = "$mangaId:$chapterId:$pageIndex"
        if (alreadyColoredCache[colorCheckKey] == true) {
            return sourceStream to sourceMime
        }

        val existingDeferred = inFlightJobs[jobKey]
        if (existingDeferred != null) {
            val res = runCatching { existingDeferred.await() }.getOrNull()
            if (res != null && res.first.isNotEmpty()) {
                sourceStream.close()
                return ByteArrayInputStream(res.first) to res.second
            }
            return sourceStream to sourceMime
        }

        val deferred = CompletableDeferred<Pair<ByteArray, String>?>()
        val prev = inFlightJobs.putIfAbsent(jobKey, deferred)
        if (prev != null) {
            val res = runCatching { prev.await() }.getOrNull()
            if (res != null && res.first.isNotEmpty()) {
                sourceStream.close()
                return ByteArrayInputStream(res.first) to res.second
            }
            return sourceStream to sourceMime
        }

        val expectedGen = cancelGeneration.get()
        val rawBytes =
            withContext(Dispatchers.IO) {
                sourceStream.use { it.readBytes() }
            }

        try {
            val resultPair =
                withContext(Dispatchers.IO) {
                    val decoded = decodeImageBytes(rawBytes, sourceMime) ?: return@withContext null
                    val origRgb = toOpaqueRgb(decoded)
                    val isColored = alreadyColoredCache.computeIfAbsent(colorCheckKey) { isImageAlreadyColored(origRgb) }
                    if (isColored) {
                        return@withContext null
                    }

                    inferenceSemaphore.withPermit {
                        if (cancelGeneration.get() != expectedGen) {
                            return@withPermit null
                        }
                        getRamCached(jobKey)?.let { hit ->
                            return@withPermit hit
                        }

                        val (env, session) = ensureModelLoaded(resolvedModelId)
                        if (cancelGeneration.get() != expectedGen) {
                            return@withPermit null
                        }

                        val startNs = System.nanoTime()
                        val colorizedImg =
                            when (resolvedModelId) {
                                AiUpscaleService.MODEL_COLORUNET_MANGA_61M ->
                                    runColorUNet(env, session, origRgb, mangaId, strength)
                                AiUpscaleService.MODEL_DDCOLOR_TINY ->
                                    runDDColor(env, session, origRgb, strength)
                                else ->
                                    runMangaColorV2(env, session, resolvedModelId, origRgb, strength)
                            }
                        val elapsedMs = (System.nanoTime() - startNs) / 1_000_000L

                        if (elapsedMs >= COLORIZE_OVERLOAD_MS) {
                            val specName = AiUpscaleService.findSpec(resolvedModelId)?.name ?: resolvedModelId
                            logger.warn { "Server AI Colorize overload for $resolvedModelId ($jobKey): ${elapsedMs}ms" }
                            cancelActiveJobs()
                            throw AiOverloadException(resolvedModelId, specName, elapsedMs)
                        }

                        val (encodedBytes, outMime) = encodeOutputImage(colorizedImg)
                        putRamCached(jobKey, encodedBytes, outMime)
                        encodedBytes to outMime
                    }
                }

            deferred.complete(resultPair)
            if (resultPair != null) {
                return ByteArrayInputStream(resultPair.first) to resultPair.second
            }
            return ByteArrayInputStream(rawBytes) to sourceMime
        } catch (overload: AiOverloadException) {
            deferred.complete(null)
            throw overload
        } catch (e: Exception) {
            deferred.complete(null)
            logger.warn(e) { "Server AI Colorize error for $jobKey, falling back to original image" }
            return ByteArrayInputStream(rawBytes) to sourceMime
        } finally {
            inFlightJobs.remove(jobKey, deferred)
        }
    }
}
