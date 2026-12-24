package suwayomi.tachidesk.manga.impl.util.translation

/*
 * Copyright (C) Contributors to the Suwayomi project
 *
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/. */

import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import suwayomi.tachidesk.server.ApplicationDirs
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption

/**
 * Persists user-configured translation providers and API keys locally at `<dataRoot>/translation/providers.json`.
 * API keys are NEVER logged and are always masked when returned to the frontend.
 */
object TranslationProviderStore {
    private val logger = KotlinLogging.logger {}
    private val applicationDirs: ApplicationDirs by lazy { Injekt.get() }
    private val json =
        Json {
            ignoreUnknownKeys = true
            prettyPrint = true
            encodeDefaults = true
        }
    private val lock = Any()

    private fun providersFile(): File = File(applicationDirs.dataRoot, "translation/providers.json")

    fun maskApiKey(key: String): String {
        val trimmed = key.trim()
        if (trimmed.isEmpty()) return ""
        if (trimmed.length <= 8) return "****"
        return "${trimmed.take(4)}...${trimmed.takeLast(4)}"
    }

    fun defaultBaseUrlForPreset(preset: String): String =
        when (preset.lowercase()) {
            "gemini" -> "https://generativelanguage.googleapis.com/v1beta"
            "openrouter" -> "https://openrouter.ai/api/v1"
            "groq" -> "https://api.groq.com/openai/v1"
            "cloudflare" -> "https://api.cloudflare.com/client/v4/accounts/{ACCOUNT_ID}/ai/v1"
            "ollama" -> "http://localhost:11434/v1"
            "lmstudio" -> "http://localhost:1234/v1"
            "openai" -> "https://api.openai.com/v1"
            "deepseek" -> "https://api.deepseek.com/v1"
            "deepl" -> "https://api-free.deepl.com/v2"
            else -> ""
        }

    fun defaultModelForPreset(preset: String): String =
        when (preset.lowercase()) {
            "gemini" -> "gemini-3.5-flash-lite"
            "openrouter" -> "openrouter/free"
            "groq" -> "qwen/qwen3.8-27b"
            "cloudflare" -> "@cf/meta/llama-4-scout-17b-16e-instruct"
            "ollama" -> "qwen2.5vl:7b"
            "lmstudio" -> "local-model"
            "openai" -> "gpt-4o-mini"
            "deepseek" -> "deepseek-chat"
            "deepl" -> "deepl-v2"
            else -> ""
        }

    internal fun migrateDeprecatedModel(cfg: TranslationProviderConfig): TranslationProviderConfig {
        val currentModel = cfg.model.trim()
        val migratedModel =
            when {
                currentModel == "gemini-2.5-flash" -> "gemini-3.5-flash-lite"
                cfg.preset.equals("groq", ignoreCase = true) &&
                    currentModel == "meta-llama/llama-4-scout-17b-16e-instruct" -> "qwen/qwen3.8-27b"
                currentModel == "google/gemma-3-27b-it:free" -> "openrouter/free"
                else -> currentModel
            }
        return if (migratedModel != cfg.model) cfg.copy(model = migratedModel) else cfg
    }

    private fun writeProvidersUnlocked(
        file: File,
        providers: List<TranslationProviderConfig>,
    ) {
        file.parentFile?.mkdirs()
        val staging = File(file.parentFile, "providers.json.tmp")
        staging.writeText(json.encodeToString(providers))
        Files.move(staging.toPath(), file.toPath(), StandardCopyOption.REPLACE_EXISTING)
    }

    fun loadProviders(): List<TranslationProviderConfig> =
        synchronized(lock) {
            val file = providersFile()
            if (!file.isFile) return@synchronized emptyList()
            runCatching {
                val loaded =
                    json.decodeFromString<List<TranslationProviderConfig>>(file.readText())
                        .sortedBy { it.priority }
                var migrated = false
                val updated =
                    loaded.map { cfg ->
                        val next = migrateDeprecatedModel(cfg)
                        if (next !== cfg) migrated = true
                        next
                    }
                if (migrated) {
                    runCatching { writeProvidersUnlocked(file, updated) }
                        .onSuccess { logger.info { "Migrated deprecated translation provider model names in providers.json" } }
                        .onFailure { e -> logger.warn(e) { "Failed to persist migrated providers.json" } }
                }
                updated
            }.onFailure { e ->
                logger.warn(e) { "Failed to read translation providers config" }
            }.getOrDefault(emptyList())
        }

    fun saveProviders(items: List<SaveProviderItem>): List<TranslationProviderConfig> =
        synchronized(lock) {
            val existingById = loadProviders().associateBy { it.id }
            val merged =
                items.mapIndexed { index, item ->
                    val existing = existingById[item.id]
                    val resolvedKey =
                        when {
                            item.clearApiKey -> ""
                            item.apiKey.isNullOrBlank() -> existing?.apiKey.orEmpty()
                            existing != null && item.apiKey.trim() == maskApiKey(existing.apiKey) -> existing.apiKey
                            else -> item.apiKey.trim()
                        }
                    val resolvedBaseUrl =
                        item.baseUrl.trim().ifEmpty { defaultBaseUrlForPreset(item.preset) }
                    val resolvedModel =
                        item.model.trim().ifEmpty { defaultModelForPreset(item.preset) }
                    val resolvedKind =
                        when {
                            item.preset.equals("gemini", ignoreCase = true) -> ProviderKind.GEMINI
                            item.preset.equals("deepl", ignoreCase = true) -> ProviderKind.DEEPL
                            else -> item.kind
                        }
                    TranslationProviderConfig(
                        id = item.id.trim().ifEmpty { "provider-${index + 1}" },
                        name = item.name.trim().ifEmpty { item.preset.uppercase() },
                        preset = item.preset.trim().lowercase(),
                        kind = resolvedKind,
                        baseUrl = resolvedBaseUrl,
                        model = resolvedModel,
                        apiKey = resolvedKey,
                        supportsVision = if (resolvedKind == ProviderKind.DEEPL) false else item.supportsVision,
                        enabled = item.enabled,
                        priority = index,
                    )
                }

            val file = providersFile()
            file.parentFile?.mkdirs()
            val staging = File(file.parentFile, "providers.json.tmp")
            staging.writeText(json.encodeToString(merged))
            Files.move(staging.toPath(), file.toPath(), StandardCopyOption.REPLACE_EXISTING)
            merged
        }
}
