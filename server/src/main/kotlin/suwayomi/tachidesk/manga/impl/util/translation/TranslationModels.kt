package suwayomi.tachidesk.manga.impl.util.translation

/*
 * Copyright (C) Contributors to the Suwayomi project
 *
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/. */

import kotlinx.serialization.Serializable

@Serializable
data class NormalizedRect(
    val x: Float,
    val y: Float,
    val width: Float,
    val height: Float,
)

@Serializable
data class DetectedBubble(
    val id: Int,
    /** Normalized [0..1] bounding box coordinates relative to original page dimensions. */
    val x: Float,
    val y: Float,
    val width: Float,
    val height: Float,
    val confidence: Float,
    val bgColorHex: String = "#FFFFFF",
    val bgGradientEndHex: String? = null,
    val textColorHex: String = "#111111",
    val bgVariance: Float = 0f,
    val isDarkBg: Boolean = false,
    /** Pixel-exact dilated text-line rectangles from `seg` mask to erase old glyphs without touching bubble outlines. */
    val eraseRects: List<NormalizedRect> = emptyList(),
    /** Pixel-exact transparent PNG data URL (`data:image/png;base64,...`) that erases ONLY old letters while preserving 100% of bubble outlines. */
    val maskDataUrl: String? = null,
)

@Serializable
data class TranslatedBubble(
    val id: Int,
    val x: Float,
    val y: Float,
    val width: Float,
    val height: Float,
    val originalText: String = "",
    val translatedText: String = "",
    val speaker: String? = null,
    val tone: String = "normal",
    /** Detected original lettering style: comic | bold_impact | italic | handwritten | serif */
    val fontStyle: String = "comic",
    val isUppercase: Boolean = false,
    val bgColorHex: String = "#FFFFFF",
    val bgGradientEndHex: String? = null,
    val textColorHex: String = "#111111",
    val bgVariance: Float = 0f,
    val isDarkBg: Boolean = false,
    val eraseRects: List<NormalizedRect> = emptyList(),
    val maskDataUrl: String? = null,
    val userEdited: Boolean = false,
)

@Serializable
data class PageTranslationResult(
    val pageIndex: Int,
    val imageWidth: Int,
    val imageHeight: Int,
    val bubbles: List<TranslatedBubble>,
    val providerUsed: String? = null,
    val cached: Boolean = false,
    val error: String? = null,
)

@Serializable
data class TranslateBatchRequest(
    val mangaId: Int,
    val chapterId: Int? = null,
    val chapterIndex: Int? = null,
    val pageIndices: List<Int>,
    val targetLang: String = "tr",
    val sourceLang: String = "auto",
    val readingMode: String = "RTL",
    val forceRetranslate: Boolean = false,
)

@Serializable
data class TranslateBatchResponse(
    val chapterId: Int,
    val targetLang: String,
    val pages: List<PageTranslationResult>,
    val providerUsed: String? = null,
)

@Serializable
enum class ProviderKind {
    GEMINI,
    OPENAI_COMPAT,
    DEEPL,
}

@Serializable
enum class ProviderHealthState {
    HEALTHY,
    COOLDOWN_MINUTE,
    EXHAUSTED_DAY,
    AUTH_ERROR,
}

@Serializable
data class TranslationProviderConfig(
    val id: String,
    val name: String,
    val preset: String = "gemini",
    val kind: ProviderKind = ProviderKind.GEMINI,
    val baseUrl: String = "",
    val model: String = "gemini-2.5-flash",
    val apiKey: String = "",
    val supportsVision: Boolean = true,
    val enabled: Boolean = true,
    val priority: Int = 0,
)

@Serializable
data class TranslationProviderPublicView(
    val id: String,
    val name: String,
    val preset: String,
    val kind: ProviderKind,
    val baseUrl: String,
    val model: String,
    val maskedApiKey: String,
    val hasApiKey: Boolean,
    val supportsVision: Boolean,
    val enabled: Boolean,
    val priority: Int,
    val healthState: ProviderHealthState,
    val cooldownRemainingSec: Long = 0L,
    val lastError: String? = null,
)

@Serializable
data class SaveProvidersRequest(
    val providers: List<SaveProviderItem>,
)

@Serializable
data class SaveProviderItem(
    val id: String,
    val name: String,
    val preset: String = "gemini",
    val kind: ProviderKind = ProviderKind.GEMINI,
    val baseUrl: String = "",
    val model: String = "",
    /** If blank or equal to masked value, existing stored key for this provider id is preserved. */
    val apiKey: String? = null,
    val clearApiKey: Boolean = false,
    val supportsVision: Boolean = true,
    val enabled: Boolean = true,
    val priority: Int = 0,
)

@Serializable
data class ProviderTestResult(
    val ok: Boolean,
    val latencyMs: Long,
    val message: String,
    val healthState: ProviderHealthState,
)

@Serializable
data class TranslationModelStatus(
    val id: String,
    val name: String,
    val description: String,
    val required: Boolean,
    val installed: Boolean,
    val downloading: Boolean,
    val downloadProgress: Int,
    val sizeBytes: Long,
    val expectedSizeBytes: Long,
    val executionProvider: String,
    val lastError: String? = null,
)

@Serializable
data class PatchBubbleRequest(
    val translatedText: String,
    val targetLang: String = "tr",
)

@Serializable
data class GlossaryEntry(
    val id: Long = 0L,
    val mangaId: Int = 0,
    val targetLang: String = "tr",
    val sourceTerm: String,
    val translatedTerm: String,
    /** CHARACTER | SKILL | LOCATION | HONORIFIC | TERM */
    val termType: String = "TERM",
    val notes: String = "",
    val isLocked: Boolean = false,
    val usageCount: Int = 1,
    val lastChapterNum: Double = 0.0,
)

@Serializable
data class CharacterVoiceEntry(
    val mangaId: Int = 0,
    val targetLang: String = "tr",
    val speakerName: String,
    val gender: String = "UNKNOWN",
    val speechStyle: String = "",
    val relations: Map<String, String> = emptyMap(),
    val isLocked: Boolean = false,
)

@Serializable
data class ChapterSummaryEntry(
    val id: Long = 0L,
    val mangaId: Int = 0,
    val chapterId: Int = 0,
    val chapterNumber: Double = 0.0,
    val summaryText: String,
    val isArcCompressed: Boolean = false,
    val updatedAt: Long = 0L,
)

@Serializable
data class SeriesMemoryPayload(
    val mangaId: Int,
    val targetLang: String,
    val glossary: List<GlossaryEntry> = emptyList(),
    val characters: List<CharacterVoiceEntry> = emptyList(),
    val summaries: List<ChapterSummaryEntry> = emptyList(),
)

@Serializable
data class UpsertGlossaryRequest(
    val targetLang: String = "tr",
    val sourceTerm: String,
    val translatedTerm: String,
    val termType: String = "TERM",
    val notes: String = "",
    val isLocked: Boolean = true,
)

@Serializable
data class ImportSeriesMemoryRequest(
    val targetLang: String = "tr",
    val glossary: List<GlossaryEntry> = emptyList(),
    val characters: List<CharacterVoiceEntry> = emptyList(),
)

data class SeriesPromptContext(
    val glossary: List<GlossaryEntry> = emptyList(),
    val characters: List<CharacterVoiceEntry> = emptyList(),
    val arcSummary: String? = null,
    val recentChapterSummaries: List<String> = emptyList(),
)

@Serializable
data class OllamaModelInfo(
    val name: String,
    val sizeBytes: Long = 0L,
)
