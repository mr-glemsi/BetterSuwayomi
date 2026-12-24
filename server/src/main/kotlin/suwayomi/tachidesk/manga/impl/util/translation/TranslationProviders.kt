package suwayomi.tachidesk.manga.impl.util.translation

/*
 * Copyright (C) Contributors to the Suwayomi project
 *
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/. */

import eu.kanade.tachiyomi.network.NetworkHelper
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get
import java.awt.BasicStroke
import java.awt.Color
import java.awt.Font
import java.awt.RenderingHints
import java.awt.image.BufferedImage
import java.io.ByteArrayOutputStream
import java.util.Base64
import java.util.concurrent.TimeUnit
import javax.imageio.IIOImage
import javax.imageio.ImageIO
import javax.imageio.ImageWriteParam
import kotlin.math.ceil
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

class ProviderCallException(
    val httpCode: Int,
    val retryAfterSec: Long? = null,
    val isDailyQuotaExhausted: Boolean = false,
    val isAuthError: Boolean = false,
    val isSafetyBlocked: Boolean = false,
    override val message: String,
) : RuntimeException(message)

@Serializable
data class LlmBubbleTranslation(
    val id: Int,
    val orig: String = "",
    val tr: String = "",
    val speaker: String? = null,
    val tone: String = "normal",
    val style: String = "comic",
    val uppercase: Boolean = false,
    val color: String? = null,
)

@Serializable
data class LlmGlossarySuggestion(
    val src: String = "",
    val tr: String = "",
    val type: String = "TERM",
)

@Serializable
data class LlmCharacterUpdate(
    val name: String = "",
    val gender: String = "UNKNOWN",
    val speechStyle: String = "",
    val addresses: Map<String, String> = emptyMap(),
)

@Serializable
data class LlmTranslationPayload(
    val bubbles: List<LlmBubbleTranslation> = emptyList(),
    val new_glossary: List<LlmGlossarySuggestion> = emptyList(),
    val character_updates: List<LlmCharacterUpdate> = emptyList(),
)

data class VisionTranslationRequest(
    val collageJpegBytes: ByteArray,
    val bubbles: List<DetectedBubble>,
    val sourceLang: String,
    val targetLang: String,
    val lookbackLines: List<String> = emptyList(),
    val seriesContext: SeriesPromptContext = SeriesPromptContext(),
)

data class CollageBubbleItem(
    val globalId: Int,
    val pageImage: BufferedImage,
    val bubble: DetectedBubble,
    val customCrop: BufferedImage? = null,
)

data class TextTranslationRequest(
    val bubbleTexts: Map<Int, String>,
    val sourceLang: String,
    val targetLang: String,
    val lookbackLines: List<String> = emptyList(),
    val seriesContext: SeriesPromptContext = SeriesPromptContext(),
)

interface TranslationProviderClient {
    suspend fun translateBubbles(
        config: TranslationProviderConfig,
        request: VisionTranslationRequest,
    ): List<LlmBubbleTranslation>

    suspend fun translateBubblesPayload(
        config: TranslationProviderConfig,
        request: VisionTranslationRequest,
    ): LlmTranslationPayload = LlmTranslationPayload(bubbles = translateBubbles(config, request))

    suspend fun translateTextBubbles(
        config: TranslationProviderConfig,
        request: TextTranslationRequest,
    ): LlmTranslationPayload {
        val prompt = TranslationPromptBuilder.buildTextOcrPrompt(request)
        val raw = completeText(config, prompt)
        return TranslationPromptBuilder.parseLlmPayload(raw)
    }

    suspend fun completeText(
        config: TranslationProviderConfig,
        prompt: String,
    ): String = ""

    suspend fun testConnection(config: TranslationProviderConfig): String
}

object BubbleCollageBuilder {
    private const val CELL_MAX_W = 340
    private const val CELL_MAX_H = 280
    private const val CELL_PAD = 10
    private const val HEADER_H = 24

    /**
     * Crops every detected bubble with small margin and packs them into a numbered grid collage JPEG
     * (`#1`, `#2`, ...). Supports single-page or multi-page batches.
     * When [tightCrop] is true (Safety Filter fallback), crops strictly inside the bubble with zero margin.
     */
    fun buildCollageJpeg(
        pageImage: BufferedImage,
        bubbles: List<DetectedBubble>,
        tightCrop: Boolean = false,
    ): ByteArray =
        buildBatchCollageJpeg(
            items = bubbles.map { CollageBubbleItem(globalId = it.id, pageImage = pageImage, bubble = it) },
            tightCrop = tightCrop,
        )

    fun buildBatchCollageJpeg(
        items: List<CollageBubbleItem>,
        tightCrop: Boolean = false,
    ): ByteArray {
        data class CropItem(
            val id: Int,
            val img: BufferedImage,
            val drawW: Int,
            val drawH: Int,
        )

        val crops =
            items.map { item ->
                val sub =
                    if (item.customCrop != null) {
                        item.customCrop
                    } else {
                        val imgW = item.pageImage.width
                        val imgH = item.pageImage.height
                        val b = item.bubble
                        val padX = if (tightCrop) 0 else (b.width * imgW * 0.08f).roundToInt().coerceIn(4, 24)
                        val padY = if (tightCrop) 0 else (b.height * imgH * 0.08f).roundToInt().coerceIn(4, 24)
                        val x1 = ((b.x * imgW).roundToInt() - padX).coerceIn(0, imgW - 1)
                        val y1 = ((b.y * imgH).roundToInt() - padY).coerceIn(0, imgH - 1)
                        val x2 = (((b.x + b.width) * imgW).roundToInt() + padX).coerceIn(x1 + 1, imgW)
                        val y2 = (((b.y + b.height) * imgH).roundToInt() + padY).coerceIn(y1 + 1, imgH)
                        item.pageImage.getSubimage(x1, y1, x2 - x1, y2 - y1)
                    }
                val scale = min(1.0, min(CELL_MAX_W.toDouble() / sub.width, CELL_MAX_H.toDouble() / sub.height))
                val drawW = max(32, (sub.width * scale).roundToInt())
                val drawH = max(24, (sub.height * scale).roundToInt())
                CropItem(item.globalId, sub, drawW, drawH)
            }

        val cols =
            when {
                crops.size <= 3 -> max(1, crops.size)
                crops.size <= 12 -> 3
                else -> 4
            }
        val rows = ceil(crops.size.toDouble() / cols).toInt()
        val cellW = (crops.maxOfOrNull { it.drawW } ?: 200) + CELL_PAD * 2
        val cellH = (crops.maxOfOrNull { it.drawH } ?: 140) + HEADER_H + CELL_PAD * 2

        val canvasW = cols * cellW
        val canvasH = rows * cellH
        val canvas = BufferedImage(canvasW, canvasH, BufferedImage.TYPE_INT_RGB)
        val g = canvas.createGraphics()
        try {
            g.color = Color(242, 242, 246)
            g.fillRect(0, 0, canvasW, canvasH)
            g.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BILINEAR)
            g.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING, RenderingHints.VALUE_TEXT_ANTIALIAS_ON)

            val labelFont = Font("SansSerif", Font.BOLD, 16)
            g.font = labelFont

            crops.forEachIndexed { idx, item ->
                val col = idx % cols
                val row = idx / cols
                val ox = col * cellW
                val oy = row * cellH

                // Card border
                g.color = Color.WHITE
                g.fillRect(ox + 4, oy + 4, cellW - 8, cellH - 8)
                g.color = Color(190, 195, 205)
                g.stroke = BasicStroke(1.5f)
                g.drawRect(ox + 4, oy + 4, cellW - 8, cellH - 8)

                // Number badge
                g.color = Color(25, 118, 210)
                g.fillRoundRect(ox + 10, oy + 8, 56, 22, 8, 8)
                g.color = Color.WHITE
                g.drawString("#${item.id}", ox + 18, oy + 24)

                // Bubble crop centered in cell
                val imgX = ox + (cellW - item.drawW) / 2
                val imgY = oy + HEADER_H + CELL_PAD + (cellH - HEADER_H - CELL_PAD * 2 - item.drawH) / 2
                g.drawImage(item.img, imgX, imgY, item.drawW, item.drawH, null)
            }
        } finally {
            g.dispose()
        }

        val baos = ByteArrayOutputStream()
        val writer = ImageIO.getImageWritersByFormatName("jpeg").next()
        try {
            val param = writer.defaultWriteParam
            param.compressionMode = ImageWriteParam.MODE_EXPLICIT
            param.compressionQuality = 0.78f
            ImageIO.createImageOutputStream(baos).use { ios ->
                writer.output = ios
                writer.write(null, IIOImage(canvas, null, null), param)
            }
        } finally {
            writer.dispose()
        }
        return baos.toByteArray()
    }
}

internal object TranslationPromptBuilder {
    private val langNames =
        mapOf(
            "tr" to "Turkish",
            "en" to "English",
            "es" to "Spanish",
            "pt-BR" to "Brazilian Portuguese",
            "fr" to "French",
            "de" to "German",
            "it" to "Italian",
            "ru" to "Russian",
            "ar" to "Arabic",
            "id" to "Indonesian",
            "vi" to "Vietnamese",
            "th" to "Thai",
            "pl" to "Polish",
            "uk" to "Ukrainian",
            "zh-Hans" to "Simplified Chinese",
            "zh-Hant" to "Traditional Chinese",
            "ja" to "Japanese",
            "ko" to "Korean",
            "nl" to "Dutch",
            "hi" to "Hindi",
        )

    fun buildVisionPrompt(
        bubbleIds: List<Int>,
        sourceLang: String,
        targetLang: String,
        lookbackLines: List<String> = emptyList(),
        seriesContext: SeriesPromptContext = SeriesPromptContext(),
    ): String {
        val targetName = langNames[targetLang] ?: targetLang
        val sourceHint =
            if (sourceLang.equals("auto", ignoreCase = true)) {
                "auto-detect the source language (typically Japanese, Korean, English, or Chinese)"
            } else {
                "the source language is ${langNames[sourceLang] ?: sourceLang}"
            }

        val memorySections = StringBuilder()
        if (seriesContext.glossary.isNotEmpty()) {
            memorySections.append("\nSeries Glossary (MUST follow locked [LOCKED] terms strictly):\n")
            seriesContext.glossary.forEach { g ->
                val lockTag = if (g.isLocked) " [LOCKED]" else ""
                memorySections.append("- ${g.sourceTerm} => ${g.translatedTerm} (${g.termType})$lockTag\n")
            }
        }
        if (seriesContext.characters.isNotEmpty()) {
            memorySections.append("\nCharacter Voices & Formality:\n")
            seriesContext.characters.forEach { c ->
                val rels = if (c.relations.isNotEmpty()) " | addresses: ${c.relations}" else ""
                memorySections.append("- ${c.speakerName} (${c.gender}): ${c.speechStyle}$rels\n")
            }
        }
        if (!seriesContext.arcSummary.isNullOrBlank() || seriesContext.recentChapterSummaries.isNotEmpty()) {
            memorySections.append("\nStory Memory:\n")
            seriesContext.arcSummary?.takeIf { it.isNotBlank() }?.let {
                memorySections.append("- Arc so far: $it\n")
            }
            seriesContext.recentChapterSummaries.forEach { s ->
                memorySections.append("- $s\n")
            }
        }
        if (lookbackLines.isNotEmpty()) {
            memorySections.append("\nPrevious dialogue context (for pronoun, tone, and continuity — do NOT re-translate):\n")
            lookbackLines.forEach { memorySections.append("- $it\n") }
        }

        return """
You are an expert manga/manhwa translator and typesetter.
The attached image is a numbered grid collage of speech bubbles cropped from consecutive comic pages, labeled #1, #2, etc. in reading order.$memorySections
Task:
1. For each numbered bubble (${bubbleIds.joinToString(", ") { "#$it" }}), read the original comic text ($sourceHint).
2. Translate it into natural, idiomatic, concise $targetName dialogue suitable for comic speech bubbles. Keep phrasing punchy and consistent with the glossary and previous dialogue.
3. If a bubble has no readable text or is purely background art/SFX noise, return an empty string "" for "tr".
4. Infer "tone" ("normal" | "shout" | "whisper"), original lettering "style" ("comic" | "bold_impact" | "italic" | "handwritten" | "serif"), "uppercase" (true if original text is ALL CAPS or heavy display title), and optional "color" (hex like "#E53935" or "#1E88E5" ONLY if the original text has a vivid non-black/non-white color, else null).
5. Optionally list newly encountered proper nouns/skills/locations/honorifics in "new_glossary" and notable character tone/address rules in "character_updates" (keep empty arrays if none).

Return ONLY valid JSON matching this exact schema (no markdown fences, no commentary):
{
  "bubbles": [
    { "id": 1, "orig": "original text", "tr": "translated text", "speaker": "optional name", "tone": "normal", "style": "comic", "uppercase": false, "color": null }
  ],
  "new_glossary": [
    { "src": "original term", "tr": "translated term", "type": "CHARACTER|SKILL|LOCATION|HONORIFIC|TERM" }
  ],
  "character_updates": [
    { "name": "Character", "gender": "M|F|UNKNOWN", "speechStyle": "casual/formal", "addresses": { "Other": "samimi (sen)" } }
  ]
}
        """.trimIndent()
    }

    fun buildTextOcrPrompt(request: TextTranslationRequest): String {
        val targetName = langNames[request.targetLang] ?: request.targetLang
        val memorySections = StringBuilder()
        if (request.seriesContext.glossary.isNotEmpty()) {
            memorySections.append("\nSeries Glossary (MUST follow [LOCKED] terms strictly):\n")
            request.seriesContext.glossary.forEach { g ->
                val lockTag = if (g.isLocked) " [LOCKED]" else ""
                memorySections.append("- ${g.sourceTerm} => ${g.translatedTerm} (${g.termType})$lockTag\n")
            }
        }
        if (request.lookbackLines.isNotEmpty()) {
            memorySections.append("\nPrevious dialogue context (do NOT re-translate):\n")
            request.lookbackLines.forEach { memorySections.append("- $it\n") }
        }
        val linesBlock = request.bubbleTexts.entries.joinToString("\n") { (id, text) -> "#$id: $text" }
        return """
You are an expert manga/manhwa translator.
Translate the following OCR-extracted speech bubbles into natural, concise $targetName comic dialogue.$memorySections
Bubbles to translate:
$linesBlock

Return ONLY valid JSON matching this schema (no markdown fences):
{
  "bubbles": [
    { "id": 1, "orig": "original text", "tr": "translated text", "tone": "normal" }
  ],
  "new_glossary": [],
  "character_updates": []
}
        """.trimIndent()
    }

    private val jsonParser = Json { ignoreUnknownKeys = true; isLenient = true }

    fun parseLlmPayload(rawText: String): LlmTranslationPayload {
        val cleaned =
            rawText
                .trim()
                .removePrefix("```json")
                .removePrefix("```")
                .removeSuffix("```")
                .trim()

        val startObj = cleaned.indexOf('{')
        val endObj = cleaned.lastIndexOf('}')
        val candidate =
            if (startObj >= 0 && endObj > startObj) {
                cleaned.substring(startObj, endObj + 1)
            } else {
                cleaned
            }

        return runCatching {
            jsonParser.decodeFromString<LlmTranslationPayload>(candidate)
        }.getOrElse {
            val startArr = cleaned.indexOf('[')
            val endArr = cleaned.lastIndexOf(']')
            if (startArr >= 0 && endArr > startArr) {
                val list = jsonParser.decodeFromString<List<LlmBubbleTranslation>>(cleaned.substring(startArr, endArr + 1))
                LlmTranslationPayload(bubbles = list)
            } else {
                throw IllegalStateException("LLM did not return valid JSON bubbles payload")
            }
        }
    }

    fun parseLlmJson(rawText: String): List<LlmBubbleTranslation> = parseLlmPayload(rawText).bubbles
}

object GeminiTranslationProvider : TranslationProviderClient {
    private val networkHelper: NetworkHelper by lazy { Injekt.get() }
    private val json = Json { ignoreUnknownKeys = true }
    private val jsonMediaType = "application/json; charset=utf-8".toMediaType()

    private fun httpClient() =
        networkHelper.client
            .newBuilder()
            .connectTimeout(20, TimeUnit.SECONDS)
            .readTimeout(60, TimeUnit.SECONDS)
            .writeTimeout(30, TimeUnit.SECONDS)
            .build()

    override suspend fun translateBubblesPayload(
        config: TranslationProviderConfig,
        request: VisionTranslationRequest,
    ): LlmTranslationPayload =
        withContext(Dispatchers.IO) {
            if (config.apiKey.isBlank()) {
                throw ProviderCallException(401, isAuthError = true, message = "Gemini API key is missing")
            }
            val model = config.model.ifBlank { TranslationProviderStore.defaultModelForPreset("gemini") }
            val baseUrl = config.baseUrl.trimEnd('/').ifBlank { "https://generativelanguage.googleapis.com/v1beta" }
            val url = "$baseUrl/models/$model:generateContent?key=${config.apiKey}"

            val base64Img = Base64.getEncoder().encodeToString(request.collageJpegBytes)
            val prompt =
                TranslationPromptBuilder.buildVisionPrompt(
                    bubbleIds = request.bubbles.map { it.id },
                    sourceLang = request.sourceLang,
                    targetLang = request.targetLang,
                    lookbackLines = request.lookbackLines,
                    seriesContext = request.seriesContext,
                )

            val payload =
                buildJsonObject {
                    put(
                        "contents",
                        buildJsonArray {
                            add(
                                buildJsonObject {
                                    put(
                                        "parts",
                                        buildJsonArray {
                                            add(buildJsonObject { put("text", prompt) })
                                            add(
                                                buildJsonObject {
                                                    put(
                                                        "inlineData",
                                                        buildJsonObject {
                                                            put("mimeType", "image/jpeg")
                                                            put("data", base64Img)
                                                        },
                                                    )
                                                },
                                            )
                                        },
                                    )
                                },
                            )
                        },
                    )
                    put(
                        "generationConfig",
                        buildJsonObject {
                            put("temperature", 0.2)
                            put("responseMimeType", "application/json")
                        },
                    )
                }

            val req =
                Request
                    .Builder()
                    .url(url)
                    .post(payload.toString().toRequestBody(jsonMediaType))
                    .build()

            httpClient().newCall(req).execute().use { resp ->
                val bodyStr = resp.body.string()
                if (!resp.isSuccessful) {
                    throw classifyHttpError(resp.code, resp.header("Retry-After"), bodyStr, "Gemini")
                }
                val root = json.parseToJsonElement(bodyStr).jsonObject
                val candidates = root["candidates"]?.jsonArray
                if (candidates.isNullOrEmpty()) {
                    val blockReason = root["promptFeedback"]?.jsonObject?.get("blockReason")?.jsonPrimitive?.contentOrNull
                    throw ProviderCallException(
                        httpCode = 422,
                        isSafetyBlocked = blockReason != null,
                        message = "Gemini returned no candidates (blockReason=$blockReason)",
                    )
                }
                val first = candidates[0].jsonObject
                val finishReason = first["finishReason"]?.jsonPrimitive?.contentOrNull
                if (finishReason == "SAFETY" || finishReason == "RECITATION") {
                    throw ProviderCallException(
                        httpCode = 422,
                        isSafetyBlocked = true,
                        message = "Gemini blocked response ($finishReason)",
                    )
                }
                val text =
                    first["content"]
                        ?.jsonObject
                        ?.get("parts")
                        ?.jsonArray
                        ?.firstOrNull()
                        ?.jsonObject
                        ?.get("text")
                        ?.jsonPrimitive
                        ?.contentOrNull
                        ?: throw IllegalStateException("Empty Gemini text response")

                TranslationPromptBuilder.parseLlmPayload(text)
            }
        }

    override suspend fun translateBubbles(
        config: TranslationProviderConfig,
        request: VisionTranslationRequest,
    ): List<LlmBubbleTranslation> = translateBubblesPayload(config, request).bubbles

    override suspend fun completeText(
        config: TranslationProviderConfig,
        prompt: String,
    ): String =
        withContext(Dispatchers.IO) {
            if (config.apiKey.isBlank()) {
                throw ProviderCallException(401, isAuthError = true, message = "Gemini API key is missing")
            }
            val model = config.model.ifBlank { TranslationProviderStore.defaultModelForPreset("gemini") }
            val baseUrl = config.baseUrl.trimEnd('/').ifBlank { "https://generativelanguage.googleapis.com/v1beta" }
            val url = "$baseUrl/models/$model:generateContent?key=${config.apiKey}"
            val payload =
                buildJsonObject {
                    put(
                        "contents",
                        buildJsonArray {
                            add(
                                buildJsonObject {
                                    put(
                                        "parts",
                                        buildJsonArray {
                                            add(buildJsonObject { put("text", prompt) })
                                        },
                                    )
                                },
                            )
                        },
                    )
                    put("generationConfig", buildJsonObject { put("temperature", 0.2); put("maxOutputTokens", 300) })
                }
            val req = Request.Builder().url(url).post(payload.toString().toRequestBody(jsonMediaType)).build()
            httpClient().newCall(req).execute().use { resp ->
                val bodyStr = resp.body.string()
                if (!resp.isSuccessful) {
                    throw classifyHttpError(resp.code, resp.header("Retry-After"), bodyStr, "Gemini")
                }
                val root = json.parseToJsonElement(bodyStr).jsonObject
                root["candidates"]?.jsonArray?.firstOrNull()?.jsonObject?.get("content")?.jsonObject?.get("parts")?.jsonArray?.firstOrNull()?.jsonObject?.get("text")?.jsonPrimitive?.contentOrNull.orEmpty()
            }
        }

    override suspend fun testConnection(config: TranslationProviderConfig): String =
        withContext(Dispatchers.IO) {
            if (config.apiKey.isBlank()) {
                throw ProviderCallException(401, isAuthError = true, message = "Gemini API key is missing")
            }
            val model = config.model.ifBlank { TranslationProviderStore.defaultModelForPreset("gemini") }
            val baseUrl = config.baseUrl.trimEnd('/').ifBlank { "https://generativelanguage.googleapis.com/v1beta" }
            val url = "$baseUrl/models/$model:generateContent?key=${config.apiKey}"

            val payload =
                buildJsonObject {
                    put(
                        "contents",
                        buildJsonArray {
                            add(
                                buildJsonObject {
                                    put(
                                        "parts",
                                        buildJsonArray {
                                            add(buildJsonObject { put("text", "Reply with OK") })
                                        },
                                    )
                                },
                            )
                        },
                    )
                    put("generationConfig", buildJsonObject { put("maxOutputTokens", 8) })
                }

            val req =
                Request
                    .Builder()
                    .url(url)
                    .post(payload.toString().toRequestBody(jsonMediaType))
                    .build()

            httpClient().newCall(req).execute().use { resp ->
                val bodyStr = resp.body.string()
                if (!resp.isSuccessful) {
                    throw classifyHttpError(resp.code, resp.header("Retry-After"), bodyStr, "Gemini")
                }
                "Connected to $model"
            }
        }
}

object OpenAiCompatibleProvider : TranslationProviderClient {
    private val networkHelper: NetworkHelper by lazy { Injekt.get() }
    private val json = Json { ignoreUnknownKeys = true }
    private val jsonMediaType = "application/json; charset=utf-8".toMediaType()

    private fun httpClient() =
        networkHelper.client
            .newBuilder()
            .connectTimeout(20, TimeUnit.SECONDS)
            .readTimeout(90, TimeUnit.SECONDS)
            .writeTimeout(30, TimeUnit.SECONDS)
            .build()

    private fun isLocalProvider(config: TranslationProviderConfig): Boolean =
        config.preset.equals("ollama", ignoreCase = true) ||
            config.preset.equals("lmstudio", ignoreCase = true) ||
            config.baseUrl.contains("localhost") ||
            config.baseUrl.contains("127.0.0.1")

    override suspend fun translateBubblesPayload(
        config: TranslationProviderConfig,
        request: VisionTranslationRequest,
    ): LlmTranslationPayload =
        withContext(Dispatchers.IO) {
            if (!isLocalProvider(config) && config.apiKey.isBlank()) {
                throw ProviderCallException(401, isAuthError = true, message = "${config.name} API key is missing")
            }
            val baseUrl = config.baseUrl.trimEnd('/')
            if (baseUrl.isBlank()) {
                throw ProviderCallException(400, message = "${config.name} baseUrl is empty")
            }
            val url = "$baseUrl/chat/completions"
            val base64Img = Base64.getEncoder().encodeToString(request.collageJpegBytes)
            val prompt =
                TranslationPromptBuilder.buildVisionPrompt(
                    bubbleIds = request.bubbles.map { it.id },
                    sourceLang = request.sourceLang,
                    targetLang = request.targetLang,
                    lookbackLines = request.lookbackLines,
                    seriesContext = request.seriesContext,
                )

            val payload =
                buildJsonObject {
                    put("model", config.model)
                    put("temperature", 0.2)
                    put(
                        "messages",
                        buildJsonArray {
                            add(
                                buildJsonObject {
                                    put("role", "user")
                                    put(
                                        "content",
                                        buildJsonArray {
                                            add(buildJsonObject { put("type", "text"); put("text", prompt) })
                                            add(
                                                buildJsonObject {
                                                    put("type", "image_url")
                                                    put(
                                                        "image_url",
                                                        buildJsonObject {
                                                            put("url", "data:image/jpeg;base64,$base64Img")
                                                        },
                                                    )
                                                },
                                            )
                                        },
                                    )
                                },
                            )
                        },
                    )
                }

            val reqBuilder =
                Request
                    .Builder()
                    .url(url)
                    .post(payload.toString().toRequestBody(jsonMediaType))
            if (config.apiKey.isNotBlank()) {
                reqBuilder.header("Authorization", "Bearer ${config.apiKey}")
            }
            if (config.preset.equals("openrouter", ignoreCase = true)) {
                reqBuilder.header("HTTP-Referer", "https://github.com/Suwayomi/Suwayomi-Server")
                reqBuilder.header("X-Title", "BetterSuwayomi Live Translation")
            }

            httpClient().newCall(reqBuilder.build()).execute().use { resp ->
                val bodyStr = resp.body.string()
                if (!resp.isSuccessful) {
                    throw classifyHttpError(resp.code, resp.header("Retry-After"), bodyStr, config.name)
                }
                val root = json.parseToJsonElement(bodyStr).jsonObject
                val contentEl =
                    root["choices"]
                        ?.jsonArray
                        ?.firstOrNull()
                        ?.jsonObject
                        ?.get("message")
                        ?.jsonObject
                        ?.get("content")
                        ?: throw IllegalStateException("Empty ${config.name} response")

                val text =
                    when (contentEl) {
                        is JsonPrimitive -> contentEl.content
                        is JsonArray ->
                            contentEl
                                .mapNotNull { (it as? JsonObject)?.get("text")?.jsonPrimitive?.contentOrNull }
                                .joinToString("\n")
                        else -> contentEl.toString()
                    }
                TranslationPromptBuilder.parseLlmPayload(text)
            }
        }

    override suspend fun translateBubbles(
        config: TranslationProviderConfig,
        request: VisionTranslationRequest,
    ): List<LlmBubbleTranslation> = translateBubblesPayload(config, request).bubbles

    override suspend fun completeText(
        config: TranslationProviderConfig,
        prompt: String,
    ): String =
        withContext(Dispatchers.IO) {
            if (!isLocalProvider(config) && config.apiKey.isBlank()) {
                throw ProviderCallException(401, isAuthError = true, message = "${config.name} API key is missing")
            }
            val baseUrl = config.baseUrl.trimEnd('/')
            val url = "$baseUrl/chat/completions"
            val payload =
                buildJsonObject {
                    put("model", config.model)
                    put("temperature", 0.2)
                    put("max_tokens", 300)
                    put(
                        "messages",
                        buildJsonArray {
                            add(buildJsonObject { put("role", "user"); put("content", prompt) })
                        },
                    )
                }
            val reqBuilder = Request.Builder().url(url).post(payload.toString().toRequestBody(jsonMediaType))
            if (config.apiKey.isNotBlank()) {
                reqBuilder.header("Authorization", "Bearer ${config.apiKey}")
            }
            httpClient().newCall(reqBuilder.build()).execute().use { resp ->
                val bodyStr = resp.body.string()
                if (!resp.isSuccessful) {
                    throw classifyHttpError(resp.code, resp.header("Retry-After"), bodyStr, config.name)
                }
                val root = json.parseToJsonElement(bodyStr).jsonObject
                root["choices"]?.jsonArray?.firstOrNull()?.jsonObject?.get("message")?.jsonObject?.get("content")?.jsonPrimitive?.contentOrNull.orEmpty()
            }
        }

    override suspend fun testConnection(config: TranslationProviderConfig): String =
        withContext(Dispatchers.IO) {
            if (!isLocalProvider(config) && config.apiKey.isBlank()) {
                throw ProviderCallException(401, isAuthError = true, message = "${config.name} API key is missing")
            }
            val baseUrl = config.baseUrl.trimEnd('/')
            if (baseUrl.isBlank()) {
                throw ProviderCallException(400, message = "${config.name} baseUrl is empty")
            }
            val url = "$baseUrl/chat/completions"
            val payload =
                buildJsonObject {
                    put("model", config.model)
                    put("max_tokens", 8)
                    put(
                        "messages",
                        buildJsonArray {
                            add(
                                buildJsonObject {
                                    put("role", "user")
                                    put("content", "Reply with OK")
                                },
                            )
                        },
                    )
                }
            val reqBuilder =
                Request
                    .Builder()
                    .url(url)
                    .post(payload.toString().toRequestBody(jsonMediaType))
            if (config.apiKey.isNotBlank()) {
                reqBuilder.header("Authorization", "Bearer ${config.apiKey}")
            }
            httpClient().newCall(reqBuilder.build()).execute().use { resp ->
                val bodyStr = resp.body.string()
                if (!resp.isSuccessful) {
                    throw classifyHttpError(resp.code, resp.header("Retry-After"), bodyStr, config.name)
                }
                "Connected to ${config.model}"
            }
        }
}

internal fun classifyHttpError(
    code: Int,
    retryAfterHeader: String?,
    bodyStr: String,
    providerLabel: String,
): ProviderCallException {
    val lower = bodyStr.lowercase()
    val retryAfterSec = retryAfterHeader?.trim()?.toLongOrNull()
    val isAuth = code == 401 || code == 403 || lower.contains("invalid api key") || lower.contains("api_key_invalid")
    val isDailyQuota =
        code == 429 &&
            (lower.contains("per day") || lower.contains("daily") || lower.contains("rpd") || lower.contains("quota exceeded"))
    val snippet = bodyStr.take(240).replace('\n', ' ')
    return ProviderCallException(
        httpCode = code,
        retryAfterSec = retryAfterSec,
        isDailyQuotaExhausted = isDailyQuota,
        isAuthError = isAuth,
        message = "$providerLabel HTTP $code: $snippet",
    )
}
