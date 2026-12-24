package suwayomi.tachidesk.manga.impl.util.storage

/*
 * Copyright (C) Contributors to the Suwayomi project
 *
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/. */

import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import com.sun.jna.NativeLibrary
import com.sun.jna.Pointer
import eu.kanade.tachiyomi.network.NetworkHelper
import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import okhttp3.Request
import suwayomi.tachidesk.server.ApplicationDirs
import suwayomi.tachidesk.server.util.OS
import suwayomi.tachidesk.server.util.Platform
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.zip.ZipInputStream

/**
 * Shared ONNX Runtime + DirectML/CoreML/CPU session host used by both AI Colorize and Live Translation
 * so they share the same native runtime loader and GPU inference semaphore (preventing VRAM OOM).
 */
object OnnxRuntimeHost {
    private val logger = KotlinLogging.logger {}
    private val applicationDirs: ApplicationDirs by lazy { Injekt.get() }
    private val networkHelper: NetworkHelper by lazy { Injekt.get() }

    private const val ORT_DML_NUGET_URL =
        "https://www.nuget.org/api/v2/package/Microsoft.ML.OnnxRuntime.DirectML/1.22.0"
    private const val DIRECTML_NUGET_URL =
        "https://www.nuget.org/api/v2/package/Microsoft.AI.DirectML/1.15.4"

    private val envMutex = Mutex()
    private val dmlDownloadMutex = Mutex()

    /** Shared GPU inference semaphore to prevent concurrent VRAM spikes across AI features. */
    val inferenceSemaphore = Semaphore(1)

    @Volatile
    private var ortEnv: OrtEnvironment? = null

    @Volatile
    private var activeProviderLabel: String = "CPU"

    @Volatile
    private var dmlDllPath: String? = null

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

    suspend fun getOrCreateEnv(): OrtEnvironment {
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

    fun createOrtSession(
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
}
