package suwayomi.tachidesk.manga.impl.util.translation

/*
 * Copyright (C) Contributors to the Suwayomi project
 *
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/. */

import java.awt.Color
import java.awt.RenderingHints
import java.awt.image.BufferedImage
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Handles vertical strip-stitching across consecutive Webtoon pages (bottom 15% of page N + top 15% of page N+1)
 * so speech bubbles cut in half at a page boundary are detected and translated as a single coherent unit.
 */
object WebtoonStitcher {
    const val SEAM_BAND_FRACTION = 0.15f

    data class SeamStrip(
        val image: BufferedImage,
        val upperBandHeightPx: Int,
        val lowerBandHeightPx: Int,
        val upperStartYInUpperPx: Int,
        val upperOrigWidth: Int,
        val upperOrigHeight: Int,
        val lowerOrigWidth: Int,
        val lowerOrigHeight: Int,
    ) {
        val seamNormY: Float
            get() = upperBandHeightPx.toFloat() / image.height.toFloat().coerceAtLeast(1f)
    }

    data class SeamMergeResult(
        val upperBubbles: List<DetectedBubble>,
        val lowerBubbles: List<DetectedBubble>,
        /** Maps upperPage bubble ID -> full stitched crop image from the seam strip for accurate Vision OCR. */
        val upperCustomCrops: Map<Int, BufferedImage>,
        /** Blank mask-only bubbles on lowerPage that erase the lower half of a seam-split bubble without duplicating text. */
        val lowerMaskOnlyBubbles: List<TranslatedBubble>,
    )

    fun buildSeamStrip(
        upper: BufferedImage,
        lower: BufferedImage,
        bandFraction: Float = SEAM_BAND_FRACTION,
    ): SeamStrip {
        val targetW = max(upper.width, lower.width)
        val upperBandH = max(32, (upper.height * bandFraction).roundToInt().coerceAtMost(upper.height))
        val lowerBandH = max(32, (lower.height * bandFraction).roundToInt().coerceAtMost(lower.height))
        val upperStartY = upper.height - upperBandH

        val upperSub = upper.getSubimage(0, upperStartY, upper.width, upperBandH)
        val lowerSub = lower.getSubimage(0, 0, lower.width, lowerBandH)

        val totalH = upperBandH + lowerBandH
        val stitched = BufferedImage(targetW, totalH, BufferedImage.TYPE_INT_RGB)
        val g = stitched.createGraphics()
        try {
            g.color = Color.WHITE
            g.fillRect(0, 0, targetW, totalH)
            g.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BILINEAR)
            g.drawImage(upperSub, 0, 0, targetW, upperBandH, null)
            g.drawImage(lowerSub, 0, upperBandH, targetW, lowerBandH, null)
        } finally {
            g.dispose()
        }

        return SeamStrip(
            image = stitched,
            upperBandHeightPx = upperBandH,
            lowerBandHeightPx = lowerBandH,
            upperStartYInUpperPx = upperStartY,
            upperOrigWidth = upper.width,
            upperOrigHeight = upper.height,
            lowerOrigWidth = lower.width,
            lowerOrigHeight = lower.height,
        )
    }

    /**
     * Merges any [seamDetections] that straddle the horizontal seam between [upperBubbles] and [lowerBubbles].
     */
    fun mergeSeamBubbles(
        upperBubbles: List<DetectedBubble>,
        lowerBubbles: List<DetectedBubble>,
        seamStrip: SeamStrip,
        seamDetections: List<DetectedBubble>,
    ): SeamMergeResult {
        val seamY = seamStrip.seamNormY
        val straddling =
            seamDetections.filter { b ->
                val top = b.y
                val bottom = b.y + b.height
                top < seamY - 0.01f && bottom > seamY + 0.01f
            }

        if (straddling.isEmpty()) {
            return SeamMergeResult(
                upperBubbles = upperBubbles,
                lowerBubbles = lowerBubbles,
                upperCustomCrops = emptyMap(),
                lowerMaskOnlyBubbles = emptyList(),
            )
        }

        val keptUpper = upperBubbles.toMutableList()
        val keptLower = lowerBubbles.toMutableList()
        val upperCustomCrops = HashMap<Int, BufferedImage>()
        val lowerMaskOnly = ArrayList<TranslatedBubble>()
        var nextUpperId = (keptUpper.maxOfOrNull { it.id } ?: 0) + 100
        var nextLowerMaskId = 9000

        val stripImg = seamStrip.image
        val stripH = stripImg.height.toFloat()
        val stripW = stripImg.width.toFloat()

        for (sb in straddling) {
            // Remove partial boxes touching the bottom of upper page that overlap horizontally
            keptUpper.removeAll { ub ->
                val touchesBottom = (ub.y + ub.height) >= 0.88f
                touchesBottom && horizontalOverlapRatio(ub.x, ub.width, sb.x, sb.width) >= 0.30f
            }
            // Remove partial boxes touching the top of lower page that overlap horizontally
            keptLower.removeAll { lb ->
                val touchesTop = lb.y <= 0.12f
                touchesTop && horizontalOverlapRatio(lb.x, lb.width, sb.x, sb.width) >= 0.30f
            }

            // Compute upper-page normalized coordinates for the merged bubble
            val sbTopPx = (sb.y * stripH).roundToInt().coerceIn(0, seamStrip.upperBandHeightPx - 1)
            val sbBottomPx = ((sb.y + sb.height) * stripH).roundToInt().coerceIn(seamStrip.upperBandHeightPx + 1, stripImg.height)
            val upperY1Px = seamStrip.upperStartYInUpperPx + sbTopPx
            val upperY2Px = seamStrip.upperOrigHeight
            val upperNormY = (upperY1Px.toFloat() / seamStrip.upperOrigHeight.toFloat()).coerceIn(0f, 0.98f)
            val upperNormH = ((upperY2Px - upperY1Px).toFloat() / seamStrip.upperOrigHeight.toFloat()).coerceIn(0.02f, 1f - upperNormY)

            val mergedId = nextUpperId++
            keptUpper.add(
                DetectedBubble(
                    id = mergedId,
                    x = sb.x,
                    y = upperNormY,
                    width = sb.width,
                    height = upperNormH,
                    confidence = sb.confidence,
                    bgColorHex = sb.bgColorHex,
                    bgGradientEndHex = sb.bgGradientEndHex,
                    textColorHex = sb.textColorHex,
                    bgVariance = sb.bgVariance,
                    isDarkBg = sb.isDarkBg,
                ),
            )

            // Crop the full unsplit bubble from the stitched strip for Vision LLM
            val cropX1 = (sb.x * stripW).roundToInt().coerceIn(0, stripImg.width - 1)
            val cropX2 = ((sb.x + sb.width) * stripW).roundToInt().coerceIn(cropX1 + 1, stripImg.width)
            val cropY1 = sbTopPx.coerceIn(0, stripImg.height - 1)
            val cropY2 = sbBottomPx.coerceIn(cropY1 + 1, stripImg.height)
            upperCustomCrops[mergedId] = stripImg.getSubimage(cropX1, cropY1, cropX2 - cropX1, cropY2 - cropY1)

            // Add a clean blank mask on the lower page so the cut-off lower half of the original text is erased
            val lowerBottomPx = (sbBottomPx - seamStrip.upperBandHeightPx).coerceIn(1, seamStrip.lowerOrigHeight)
            val lowerNormH = (lowerBottomPx.toFloat() / seamStrip.lowerOrigHeight.toFloat()).coerceIn(0.01f, 0.30f)
            lowerMaskOnly.add(
                TranslatedBubble(
                    id = nextLowerMaskId++,
                    x = sb.x,
                    y = 0f,
                    width = sb.width,
                    height = lowerNormH,
                    originalText = "",
                    translatedText = " ",
                    tone = "normal",
                    bgColorHex = sb.bgColorHex,
                    bgGradientEndHex = sb.bgGradientEndHex,
                    textColorHex = sb.textColorHex,
                    bgVariance = sb.bgVariance,
                    isDarkBg = sb.isDarkBg,
                ),
            )
        }

        // Re-sort both pages cleanly in WEBTOON order while preserving custom crop ID mapping
        val sortedUpperWithOldId =
            BubbleDetectorService
                .sortBubblesInReadingOrder(keptUpper, "WEBTOON")
                .mapIndexed { idx, b -> b.copy(id = idx + 1) }

        // Remap custom crops by spatial match (x, y, width, height)
        val remappedCrops = HashMap<Int, BufferedImage>()
        for (oldUpper in keptUpper) {
            val crop = upperCustomCrops[oldUpper.id] ?: continue
            val matched =
                sortedUpperWithOldId.firstOrNull {
                    it.x == oldUpper.x && it.y == oldUpper.y && it.width == oldUpper.width && it.height == oldUpper.height
                }
            if (matched != null) {
                remappedCrops[matched.id] = crop
            }
        }

        val sortedLower = BubbleDetectorService.sortBubblesInReadingOrder(keptLower, "WEBTOON")

        return SeamMergeResult(
            upperBubbles = sortedUpperWithOldId,
            lowerBubbles = sortedLower,
            upperCustomCrops = remappedCrops,
            lowerMaskOnlyBubbles = lowerMaskOnly,
        )
    }

    private fun horizontalOverlapRatio(
        x1: Float,
        w1: Float,
        x2: Float,
        w2: Float,
    ): Float {
        val left = max(x1, x2)
        val right = min(x1 + w1, x2 + w2)
        val inter = max(0f, right - left)
        val minW = min(w1, w2).coerceAtLeast(0.001f)
        return inter / minW
    }
}
