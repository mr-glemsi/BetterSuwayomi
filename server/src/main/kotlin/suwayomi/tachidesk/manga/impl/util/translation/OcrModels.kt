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
    val eraseRects: List<NormalizedRect> = emptyList(),
    val maskDataUrl: String? = null,
)

@Serializable
data class OcrLine(
    /** Normalized [0..1] bounding box relative to the full page image. */
    val x: Float,
    val y: Float,
    val width: Float,
    val height: Float,
    val text: String,
)

@Serializable
data class OcrBubble(
    val id: Int,
    val x: Float,
    val y: Float,
    val width: Float,
    val height: Float,
    val text: String,
    val lines: List<OcrLine> = emptyList(),
    val bgColorHex: String = "#FFFFFF",
    val textColorHex: String = "#111111",
    val isDarkBg: Boolean = false,
    /** Clockwise rotation angle in degrees when the speech bubble text is tilted. */
    val angle: Float = 0f,
    /** Estimated CSS font weight (400=regular document text, 600-800=bold comic lettering). */
    val fontWeight: Int = 700,
    /** Estimated text alignment inside the bubble ("left" or "center"). */
    val textAlign: String = "center",
    /** Median original text line height normalized to full page height (0 if unknown). */
    val lineHeightRatio: Float = 0f,
    /** True when the region contains textured/stamped/artwork background needing LaMa inpainting. */
    val hasComplexBg: Boolean = false,
)

@Serializable
data class OcrPageResult(
    val pageIndex: Int,
    val imageWidth: Int,
    val imageHeight: Int,
    val bubbles: List<OcrBubble>,
    val modelUsed: String? = null,
    val cached: Boolean = false,
    val error: String? = null,
)

@Serializable
data class OcrBatchRequest(
    val mangaId: Int,
    val chapterId: Int? = null,
    val chapterIndex: Int? = null,
    val pageIndices: List<Int>,
    val ocrLang: String = "en",
    val readingMode: String = "WEBTOON",
    val forceRefresh: Boolean = false,
)

@Serializable
data class OcrBatchResponse(
    val chapterId: Int,
    val ocrLang: String,
    val pages: List<OcrPageResult>,
    val modelUsed: String? = null,
)

@Serializable
data class OcrModelStatus(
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
