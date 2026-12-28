package suwayomi.tachidesk.manga.impl.util.translation

/*
 * Copyright (C) Contributors to the Suwayomi project
 *
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/. */

import java.awt.Color
import java.awt.image.BufferedImage
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class SelectableOcrTest {
    @Test
    fun `ctcGreedyDecode collapses repeated tokens and blanks`() {
        val dict = listOf("", "A", "B", " ")
        // steps: blank, A, A, blank, A, B, B, space, A
        val logits =
            floatArrayOf(
                5f, 0f, 0f, 0f,
                0f, 5f, 0f, 0f,
                0f, 5f, 0f, 0f,
                5f, 0f, 0f, 0f,
                0f, 5f, 0f, 0f,
                0f, 0f, 5f, 0f,
                0f, 0f, 5f, 0f,
                0f, 0f, 0f, 5f,
                0f, 5f, 0f, 0f,
            )
        assertEquals("AAB A", LocalOcrService.ctcGreedyDecode(logits, 9, 4, dict))
    }

    @Test
    fun `resolveModelId prefers language-matching model and falls back to any installed`() {
        assertEquals(
            LocalOcrService.MODEL_PP_OCR_EN,
            LocalOcrService.resolveModelId("en") { it == LocalOcrService.MODEL_PP_OCR_EN || it == LocalOcrService.MODEL_PP_OCR_KO },
        )
        assertEquals(
            LocalOcrService.MODEL_PP_OCR_LATIN,
            LocalOcrService.resolveModelId("tr") { it == LocalOcrService.MODEL_PP_OCR_LATIN || it == LocalOcrService.MODEL_PP_OCR_EN },
        )
        assertEquals(
            LocalOcrService.MODEL_PP_OCR_KO,
            LocalOcrService.resolveModelId("en") { it == LocalOcrService.MODEL_PP_OCR_KO },
        )
        assertEquals(null, LocalOcrService.resolveModelId("en") { false })
    }

    @Test
    fun `sliceHorizontalTextLines splits two dark lines and normalizes coordinates`() {
        val crop = BufferedImage(200, 120, BufferedImage.TYPE_INT_RGB)
        val g = crop.createGraphics()
        try {
            g.color = Color.WHITE
            g.fillRect(0, 0, 200, 120)
            g.color = Color.BLACK
            g.fillRect(20, 18, 160, 22)
            g.fillRect(40, 72, 120, 24)
        } finally {
            g.dispose()
        }

        val slices =
            LocalOcrService.sliceHorizontalTextLines(
                crop = crop,
                cropOriginX = 100,
                cropOriginY = 200,
                pageWidth = 1000,
                pageHeight = 2000,
                isDarkBg = false,
            )
        assertEquals(2, slices.size)
        assertTrue(slices[0].y < slices[1].y)
        assertTrue(slices[0].x > 0.1f && slices[0].x < 0.13f)
        assertTrue(slices[0].width > 0.15f && slices[0].width < 0.19f)
        assertTrue(slices[1].x > slices[0].x)
    }

    @Test
    fun `sorts bubbles top-to-bottom for webtoon and right-to-left for manga`() {
        val b1 = DetectedBubble(id = 0, x = 0.6f, y = 0.1f, width = 0.2f, height = 0.1f, confidence = 0.9f)
        val b2 = DetectedBubble(id = 0, x = 0.1f, y = 0.11f, width = 0.2f, height = 0.1f, confidence = 0.9f)
        val b3 = DetectedBubble(id = 0, x = 0.2f, y = 0.6f, width = 0.2f, height = 0.1f, confidence = 0.9f)

        val rtl = BubbleDetectorService.sortBubblesInReadingOrder(listOf(b3, b2, b1), "RTL")
        assertEquals(0.6f, rtl[0].x)
        assertEquals(0.1f, rtl[1].x)
        assertEquals(0.6f, rtl[2].y)

        val ltr = BubbleDetectorService.sortBubblesInReadingOrder(listOf(b3, b1, b2), "WEBTOON")
        assertEquals(0.1f, ltr[0].x)
        assertEquals(0.6f, ltr[1].x)
        assertEquals(0.6f, ltr[2].y)
    }

    @Test
    fun `isBlankTile skips solid flat spacers and keeps panels with text`() {
        val blank = BufferedImage(200, 200, BufferedImage.TYPE_INT_RGB)
        val g1 = blank.createGraphics()
        try {
            g1.color = Color.WHITE
            g1.fillRect(0, 0, 200, 200)
        } finally {
            g1.dispose()
        }
        assertTrue(BubbleDetectorService.isBlankTile(blank))

        val panel = BufferedImage(200, 200, BufferedImage.TYPE_INT_RGB)
        val g2 = panel.createGraphics()
        try {
            g2.color = Color.WHITE
            g2.fillRect(0, 0, 200, 200)
            g2.color = Color.BLACK
            g2.fillRect(40, 80, 120, 40)
        } finally {
            g2.dispose()
        }
        assertTrue(!BubbleDetectorService.isBlankTile(panel))
    }

    @Test
    fun `applyNms keeps complete interior bubble over higher-confidence tile-edge truncated box`() {
        val fullInterior =
            BubbleDetectorService.RawBox(
                x = 0.56f,
                y = 0.630f,
                width = 0.35f,
                height = 0.010f,
                confidence = 0.82f,
                touchesInternalEdge = false,
            )
        val topTruncated =
            BubbleDetectorService.RawBox(
                x = 0.56f,
                y = 0.632f,
                width = 0.35f,
                height = 0.008f,
                confidence = 0.95f,
                touchesInternalEdge = true,
            )
        val tinySliver =
            BubbleDetectorService.RawBox(
                x = 0.57f,
                y = 0.630f,
                width = 0.33f,
                height = 0.002f,
                confidence = 0.91f,
                touchesInternalEdge = true,
            )

        val kept = BubbleDetectorService.applyNms(listOf(topTruncated, tinySliver, fullInterior), 0.40f)
        assertEquals(1, kept.size)
        assertEquals(0.630f, kept[0].y)
        assertEquals(0.010f, kept[0].height)
    }

    @Test
    fun `planBubbleSlices deskews tilted multi-line bubble and keeps straight bubble at zero angle`() {
        fun renderLines(angleDeg: Double): BufferedImage {
            val img = BufferedImage(240, 180, BufferedImage.TYPE_INT_RGB)
            val g = img.createGraphics()
            try {
                g.color = Color.WHITE
                g.fillRect(0, 0, 240, 180)
                g.translate(120.0, 90.0)
                g.rotate(Math.toRadians(angleDeg))
                g.color = Color.BLACK
                g.fillRect(-75, -52, 150, 16)
                g.fillRect(-82, -22, 164, 16)
                g.fillRect(-78, 8, 156, 16)
                g.fillRect(-60, 38, 120, 16)
            } finally {
                g.dispose()
            }
            return img
        }

        val tiltedPos = LocalOcrService.planBubbleSlices(1, renderLines(9.0), 100, 100, 720, 2000)
        assertEquals(4, tiltedPos.slices.size)
        assertTrue(tiltedPos.angleDeg in 6.5f..11.5f, "Expected ~+9 deg, got ${tiltedPos.angleDeg}")

        val tiltedNeg = LocalOcrService.planBubbleSlices(2, renderLines(-9.0), 100, 100, 720, 2000)
        assertEquals(4, tiltedNeg.slices.size)
        assertTrue(tiltedNeg.angleDeg in -11.5f..-6.5f, "Expected ~-9 deg, got ${tiltedNeg.angleDeg}")

        val straight = LocalOcrService.planBubbleSlices(3, renderLines(0.0), 100, 100, 720, 2000)
        assertEquals(4, straight.slices.size)
        assertEquals(0f, straight.angleDeg)
    }

    @Test
    fun `sliceHorizontalTextLines splits motion-blurred shout lines connected by gray halo`() {
        val crop = BufferedImage(320, 180, BufferedImage.TYPE_INT_RGB)
        val g = crop.createGraphics()
        try {
            g.color = Color.WHITE
            g.fillRect(0, 0, 320, 180)
            // Vertical gray motion-blur halo (lum=125) bridging all 3 lines across inter-line gaps
            g.color = Color(125, 125, 125)
            g.fillRect(60, 16, 200, 148)
            // Core black shout lettering (3 crisp lines)
            g.color = Color(15, 15, 15)
            g.fillRect(85, 22, 150, 30)
            g.fillRect(40, 74, 240, 32)
            g.fillRect(95, 128, 130, 30)
        } finally {
            g.dispose()
        }

        val slices =
            LocalOcrService.sliceHorizontalTextLines(
                crop = crop,
                cropOriginX = 100,
                cropOriginY = 100,
                pageWidth = 720,
                pageHeight = 2000,
                isDarkBg = false,
            )
        assertEquals(3, slices.size)
        assertTrue(slices[0].y < slices[1].y && slices[1].y < slices[2].y)
    }

    @Test
    fun `prepareLineBatchTensor zero-pads shorter lines instead of white +1f`() {
        val narrow = BufferedImage(60, 40, BufferedImage.TYPE_INT_RGB).apply {
            createGraphics().apply {
                color = Color.WHITE
                fillRect(0, 0, 60, 40)
                color = Color.BLACK
                fillRect(10, 8, 40, 24)
                dispose()
            }
        }
        val wide = BufferedImage(240, 40, BufferedImage.TYPE_INT_RGB).apply {
            createGraphics().apply {
                color = Color.WHITE
                fillRect(0, 0, 240, 40)
                color = Color.BLACK
                fillRect(10, 8, 220, 24)
                dispose()
            }
        }

        val prepared = LocalOcrService.prepareLineBatchTensor(listOf(narrow, wide))
        val drawW0 = prepared.drawWidths[0]
        assertTrue(drawW0 < prepared.batchW, "Expected narrow line ($drawW0) < batchW (${prepared.batchW})")

        val plane = prepared.batchW * prepared.targetH
        for (c in 0 until 3) {
            val chOff = c * plane
            for (y in 0 until prepared.targetH) {
                val rowOff = chOff + y * prepared.batchW
                for (x in drawW0 until prepared.batchW) {
                    assertEquals(
                        0.0f,
                        prepared.inputData[rowOff + x],
                        "Right-side batch padding must be 0.0f (PaddleOCR RecResizeImg) at c=$c y=$y x=$x",
                    )
                }
            }
        }
    }

    @Test
    fun `expandClippedTextCrop rescues bottom-clipped line without crossing bubble border`() {
        val page = BufferedImage(400, 300, BufferedImage.TYPE_INT_RGB)
        val g = page.createGraphics()
        try {
            g.color = Color.WHITE
            g.fillRect(0, 0, 400, 300)
            // Line 1 inside box
            g.color = Color.BLACK
            g.fillRect(120, 60, 160, 28)
            // Line 2 cut in half by detector y2=140 (actual letters span y=126..158)
            for (i in 0 until 4) {
                g.fillRect(150 + i * 26, 126, 14, 32)
            }
            // Bubble bottom border well below line 2 (y=210..215)
            g.fillRect(60, 210, 280, 5)
        } finally {
            g.dispose()
        }

        val expanded =
            LocalOcrService.expandClippedTextCrop(
                image = page,
                x1 = 90,
                y1 = 50,
                x2 = 310,
                y2 = 140,
                isDarkBg = false,
            )
        assertEquals(50, expanded.y1)
        assertTrue(expanded.y2 >= 158, "Expected y2 >= 158 to include full clipped line, got ${expanded.y2}")
        assertTrue(expanded.y2 < 200, "Expected y2 < 200 to stop before bubble border, got ${expanded.y2}")
    }
}
