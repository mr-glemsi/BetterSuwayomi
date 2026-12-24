package suwayomi.tachidesk.manga.impl.util.translation

/*
 * Copyright (C) Contributors to the Suwayomi project
 *
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/. */

import io.github.oshai.kotlinlogging.KotlinLogging
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.max

/**
 * Multi-provider router with per-provider health state machine:
 * - HEALTHY: ready to use
 * - COOLDOWN_MINUTE: 429/503 -> cools down for Retry-After or 60s and immediately fails over
 * - EXHAUSTED_DAY: daily quota exhausted -> skipped until reset window
 * - AUTH_ERROR: 401/403 -> disabled until user updates/tests key
 */
class TranslationRouter(
    private val providerLoader: () -> List<TranslationProviderConfig> = { TranslationProviderStore.loadProviders() },
    private val clientResolver: (ProviderKind) -> TranslationProviderClient = { kind ->
        when (kind) {
            ProviderKind.GEMINI -> GeminiTranslationProvider
            ProviderKind.OPENAI_COMPAT -> OpenAiCompatibleProvider
            ProviderKind.DEEPL -> DeepLTranslationProvider
        }
    },
    private val clockMs: () -> Long = { System.currentTimeMillis() },
) {
    private val logger = KotlinLogging.logger {}

    private data class HealthRecord(
        val state: ProviderHealthState = ProviderHealthState.HEALTHY,
        val cooldownUntilMs: Long = 0L,
        val lastError: String? = null,
    )

    private val healthMap = ConcurrentHashMap<String, HealthRecord>()

    fun resetHealth(providerId: String? = null) {
        if (providerId == null) {
            healthMap.clear()
        } else {
            healthMap.remove(providerId)
        }
    }

    fun getHealthState(providerId: String): Pair<ProviderHealthState, Long> {
        val rec = healthMap[providerId] ?: return ProviderHealthState.HEALTHY to 0L
        val now = clockMs()
        if (rec.state == ProviderHealthState.COOLDOWN_MINUTE || rec.state == ProviderHealthState.EXHAUSTED_DAY) {
            if (now >= rec.cooldownUntilMs) {
                healthMap[providerId] = HealthRecord(ProviderHealthState.HEALTHY, 0L, null)
                return ProviderHealthState.HEALTHY to 0L
            }
            val remaining = max(1L, (rec.cooldownUntilMs - now) / 1000L)
            return rec.state to remaining
        }
        return rec.state to 0L
    }

    fun getProviderPublicViews(): List<TranslationProviderPublicView> =
        providerLoader().map { cfg ->
            val (state, remaining) = getHealthState(cfg.id)
            val rec = healthMap[cfg.id]
            TranslationProviderPublicView(
                id = cfg.id,
                name = cfg.name,
                preset = cfg.preset,
                kind = cfg.kind,
                baseUrl = cfg.baseUrl,
                model = cfg.model,
                maskedApiKey = TranslationProviderStore.maskApiKey(cfg.apiKey),
                hasApiKey = cfg.apiKey.isNotBlank(),
                supportsVision = cfg.supportsVision,
                enabled = cfg.enabled,
                priority = cfg.priority,
                healthState = state,
                cooldownRemainingSec = remaining,
                lastError = rec?.lastError,
            )
        }

    suspend fun translateVision(
        request: VisionTranslationRequest,
        tightCollageSupplier: (() -> ByteArray)? = null,
    ): Pair<String, List<LlmBubbleTranslation>> {
        val candidates =
            providerLoader()
                .filter { it.enabled && it.supportsVision }
                .sortedBy { it.priority }

        if (candidates.isEmpty()) {
            throw IllegalStateException(
                "No enabled Vision translation provider configured. Add one in Settings > AI Models & GPU.",
            )
        }

        val errors = ArrayList<String>()
        for (cfg in candidates) {
            val (state, remaining) = getHealthState(cfg.id)
            if (state != ProviderHealthState.HEALTHY) {
                errors.add("${cfg.name}: skipped ($state, ${remaining}s)")
                continue
            }

            try {
                val client = clientResolver(cfg.kind)
                val result = client.translateBubbles(cfg, request)
                healthMap[cfg.id] = HealthRecord(ProviderHealthState.HEALTHY, 0L, null)
                return cfg.name to result
            } catch (e: ProviderCallException) {
                if (e.isSafetyBlocked && tightCollageSupplier != null) {
                    logger.info { "Provider [${cfg.name}] hit SAFETY block; retrying with tight bubble-only collage" }
                    try {
                        val tightBytes = tightCollageSupplier()
                        val retryResult =
                            clientResolver(cfg.kind).translateBubbles(
                                cfg,
                                request.copy(collageJpegBytes = tightBytes),
                            )
                        healthMap[cfg.id] = HealthRecord(ProviderHealthState.HEALTHY, 0L, null)
                        return cfg.name to retryResult
                    } catch (retryErr: ProviderCallException) {
                        if (!retryErr.isSafetyBlocked) {
                            handleProviderError(cfg, retryErr)
                        }
                        errors.add("${cfg.name} (tight-crop fallback): ${retryErr.message}")
                        logger.warn { "Provider [${cfg.name}] still blocked after tight-crop fallback; failing over" }
                        continue
                    }
                }
                if (!e.isSafetyBlocked) {
                    handleProviderError(cfg, e)
                }
                errors.add("${cfg.name}: ${e.message}")
                logger.warn { "Translation provider [${cfg.name}] failed (HTTP ${e.httpCode}), failing over: ${e.message}" }
            } catch (e: Exception) {
                errors.add("${cfg.name}: ${e.message}")
                logger.warn(e) { "Translation provider [${cfg.name}] threw unexpected error, failing over" }
            }
        }

        throw IllegalStateException("All translation providers failed: ${errors.joinToString(" | ")}")
    }

    /**
     * Vision translation returning the full self-improving LLM payload (bubbles + new_glossary + character_updates).
     */
    suspend fun translateVisionPayload(
        request: VisionTranslationRequest,
        tightCollageSupplier: (() -> ByteArray)? = null,
    ): Pair<String, LlmTranslationPayload> {
        val candidates =
            providerLoader()
                .filter { it.enabled && it.supportsVision }
                .sortedBy { it.priority }

        if (candidates.isEmpty()) {
            throw IllegalStateException(
                "No enabled Vision translation provider configured. Add one in Settings > AI Models & GPU.",
            )
        }

        val errors = ArrayList<String>()
        for (cfg in candidates) {
            val (state, remaining) = getHealthState(cfg.id)
            if (state != ProviderHealthState.HEALTHY) {
                errors.add("${cfg.name}: skipped ($state, ${remaining}s)")
                continue
            }

            try {
                val client = clientResolver(cfg.kind)
                val result = client.translateBubblesPayload(cfg, request)
                healthMap[cfg.id] = HealthRecord(ProviderHealthState.HEALTHY, 0L, null)
                return cfg.name to result
            } catch (e: ProviderCallException) {
                if (e.isSafetyBlocked && tightCollageSupplier != null) {
                    logger.info { "Provider [${cfg.name}] hit SAFETY block; retrying with tight bubble-only collage" }
                    try {
                        val tightBytes = tightCollageSupplier()
                        val retryResult =
                            clientResolver(cfg.kind).translateBubblesPayload(
                                cfg,
                                request.copy(collageJpegBytes = tightBytes),
                            )
                        healthMap[cfg.id] = HealthRecord(ProviderHealthState.HEALTHY, 0L, null)
                        return cfg.name to retryResult
                    } catch (retryErr: ProviderCallException) {
                        if (!retryErr.isSafetyBlocked) {
                            handleProviderError(cfg, retryErr)
                        }
                        errors.add("${cfg.name} (tight-crop fallback): ${retryErr.message}")
                        continue
                    }
                }
                if (!e.isSafetyBlocked) {
                    handleProviderError(cfg, e)
                }
                errors.add("${cfg.name}: ${e.message}")
            } catch (e: Exception) {
                errors.add("${cfg.name}: ${e.message}")
                logger.warn(e) { "Translation provider [${cfg.name}] threw unexpected error, failing over" }
            }
        }

        throw IllegalStateException("All translation providers failed: ${errors.joinToString(" | ")}")
    }

    /**
     * Full Phase 4 hybrid translation router:
     * 1. Tries enabled Vision providers (with Safety tight-crop retry & failover).
     * 2. If all Vision providers fail (quota exhausted / offline / SAFETY block) OR user only enabled Text/DeepL/Ollama-text providers,
     *    invokes [ocrSupplier] (Local ONNX OCR) and translates extracted text through enabled Text/DeepL/Ollama providers.
     */
    suspend fun translateHybrid(
        visionRequest: VisionTranslationRequest,
        ocrSupplier: suspend () -> Map<Int, String>,
        tightCollageSupplier: (() -> ByteArray)? = null,
    ): Pair<String, LlmTranslationPayload> {
        val allEnabled = providerLoader().filter { it.enabled }.sortedBy { it.priority }
        if (allEnabled.isEmpty()) {
            throw IllegalStateException(
                "No enabled translation provider configured. Add one in Settings > AI Models & GPU.",
            )
        }

        val visionCandidates = allEnabled.filter { it.supportsVision }
        val visionErrors = ArrayList<String>()

        if (visionCandidates.isNotEmpty()) {
            try {
                return translateVisionPayload(visionRequest, tightCollageSupplier)
            } catch (e: Exception) {
                visionErrors.add(e.message ?: "Vision failed")
                logger.info { "Vision chain exhausted/unavailable; attempting Local OCR -> Text/DeepL/Ollama fallback" }
            }
        }

        val ocrTexts = ocrSupplier()
        if (ocrTexts.isEmpty()) {
            throw IllegalStateException(
                "Translation failed (Vision: ${visionErrors.joinToString(" | ")}; Local OCR found no readable text)",
            )
        }

        val textReq =
            TextTranslationRequest(
                bubbleTexts = ocrTexts,
                sourceLang = visionRequest.sourceLang,
                targetLang = visionRequest.targetLang,
                lookbackLines = visionRequest.lookbackLines,
                seriesContext = visionRequest.seriesContext,
            )

        val textErrors = ArrayList<String>()
        for (cfg in allEnabled) {
            val (state, remaining) = getHealthState(cfg.id)
            if (state != ProviderHealthState.HEALTHY) {
                textErrors.add("${cfg.name}: skipped ($state, ${remaining}s)")
                continue
            }
            try {
                val payload = clientResolver(cfg.kind).translateTextBubbles(cfg, textReq)
                healthMap[cfg.id] = HealthRecord(ProviderHealthState.HEALTHY, 0L, null)
                return "${cfg.name} (OCR)" to payload
            } catch (e: ProviderCallException) {
                if (!e.isSafetyBlocked) handleProviderError(cfg, e)
                textErrors.add("${cfg.name}: ${e.message}")
            } catch (e: Exception) {
                textErrors.add("${cfg.name}: ${e.message}")
            }
        }

        val combined = (visionErrors + textErrors).joinToString(" | ")
        throw IllegalStateException("All Vision and Local-OCR providers failed: $combined")
    }

    /**
     * Routes lightweight background text tasks (chapter summarization & arc compression)
     * to fast/free text-capable providers first (Groq -> Cloudflare -> Ollama -> LM Studio -> OpenRouter -> Gemini)
     * so Gemini Vision quota is preserved for page translation.
     */
    suspend fun completeTextTask(prompt: String): Pair<String, String> {
        val rank: (TranslationProviderConfig) -> Int = { cfg ->
            when (cfg.preset.lowercase()) {
                "groq" -> 0
                "cloudflare" -> 1
                "ollama" -> 2
                "lmstudio" -> 3
                "openrouter" -> 4
                "deepseek" -> 5
                "openai" -> 6
                "gemini" -> 7
                else -> 8
            }
        }
        val candidates =
            providerLoader()
                .filter { it.enabled }
                .sortedWith(compareBy<TranslationProviderConfig> { rank(it) }.thenBy { it.priority })

        val errors = ArrayList<String>()
        for (cfg in candidates) {
            val (state, _) = getHealthState(cfg.id)
            if (state != ProviderHealthState.HEALTHY) continue
            try {
                val text = clientResolver(cfg.kind).completeText(cfg, prompt)
                if (text.isNotBlank()) {
                    healthMap[cfg.id] = HealthRecord(ProviderHealthState.HEALTHY, 0L, null)
                    return cfg.name to text.trim()
                }
            } catch (e: ProviderCallException) {
                if (!e.isSafetyBlocked) handleProviderError(cfg, e)
                errors.add("${cfg.name}: ${e.message}")
            } catch (e: Exception) {
                errors.add("${cfg.name}: ${e.message}")
            }
        }
        throw IllegalStateException("No provider succeeded for text summary task: ${errors.joinToString(" | ")}")
    }

    suspend fun testProvider(providerId: String): ProviderTestResult {
        val cfg =
            providerLoader().firstOrNull { it.id == providerId }
                ?: return ProviderTestResult(
                    ok = false,
                    latencyMs = 0L,
                    message = "Provider not found",
                    healthState = ProviderHealthState.AUTH_ERROR,
                )

        val started = clockMs()
        return try {
            val msg = clientResolver(cfg.kind).testConnection(cfg)
            healthMap[cfg.id] = HealthRecord(ProviderHealthState.HEALTHY, 0L, null)
            ProviderTestResult(
                ok = true,
                latencyMs = max(1L, clockMs() - started),
                message = msg,
                healthState = ProviderHealthState.HEALTHY,
            )
        } catch (e: ProviderCallException) {
            handleProviderError(cfg, e)
            val (state, _) = getHealthState(cfg.id)
            ProviderTestResult(
                ok = false,
                latencyMs = max(1L, clockMs() - started),
                message = e.message,
                healthState = state,
            )
        } catch (e: Exception) {
            ProviderTestResult(
                ok = false,
                latencyMs = max(1L, clockMs() - started),
                message = e.message ?: "Connection failed",
                healthState = ProviderHealthState.COOLDOWN_MINUTE,
            )
        }
    }

    private fun handleProviderError(
        cfg: TranslationProviderConfig,
        e: ProviderCallException,
    ) {
        val now = clockMs()
        when {
            e.isAuthError -> {
                healthMap[cfg.id] = HealthRecord(ProviderHealthState.AUTH_ERROR, 0L, e.message)
            }
            e.isDailyQuotaExhausted -> {
                // Cool down until next 6-hour reset window (conservative)
                healthMap[cfg.id] =
                    HealthRecord(
                        ProviderHealthState.EXHAUSTED_DAY,
                        now + 6L * 60L * 60L * 1000L,
                        e.message,
                    )
            }
            e.httpCode == 429 || e.httpCode == 503 -> {
                val cooldownSec = (e.retryAfterSec ?: 60L).coerceIn(10L, 600L)
                healthMap[cfg.id] =
                    HealthRecord(
                        ProviderHealthState.COOLDOWN_MINUTE,
                        now + cooldownSec * 1000L,
                        e.message,
                    )
            }
            else -> {
                healthMap[cfg.id] = HealthRecord(ProviderHealthState.HEALTHY, 0L, e.message)
            }
        }
    }

    companion object {
        val default = TranslationRouter()
    }
}
