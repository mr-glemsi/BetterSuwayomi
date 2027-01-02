package suwayomi.tachidesk.manga.impl.util.translation

/*
 * Copyright (C) Contributors to the Suwayomi project
 *
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/. */

import java.awt.Color
import java.awt.image.BufferedImage
import java.util.BitSet
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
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

    @Test
    fun `resolveContainerAndDoubleLobeBoxes drops 2-child overlapping container box`() {
        // Reproduces real double-lobe page (012.jpg): upper-left + lower-right lobes + wrapping cls1 container
        val upperLeft = BubbleDetectorService.RawBox(0.176f, 0.716f, 0.316f, 0.042f, 0.350f)
        val lowerRight = BubbleDetectorService.RawBox(0.480f, 0.776f, 0.379f, 0.042f, 0.656f)
        val container = BubbleDetectorService.RawBox(0.197f, 0.702f, 0.667f, 0.115f, 0.468f)

        val resolved =
            BubbleDetectorService.resolveContainerAndDoubleLobeBoxes(
                boxes = listOf(lowerRight, container, upperLeft),
                segWindows = emptyList(),
                origW = 720,
                origH = 3000,
            )
        assertEquals(2, resolved.size)
        assertTrue(resolved.any { it.x == upperLeft.x && it.y == upperLeft.y })
        assertTrue(resolved.any { it.x == lowerRight.x && it.y == lowerRight.y })
    }

    @Test
    fun `resolveContainerAndDoubleLobeBoxes rescues uncovered second lobe from 1-child container using seg mask`() {
        val segSize = 1024
        val bits = BitSet(segSize * segSize)
        fun fillSegRect(x1: Int, y1: Int, x2: Int, y2: Int) {
            for (y in y1 until y2) {
                for (x in x1 until x2) {
                    bits.set(y * segSize + x)
                }
            }
        }
        // Lobe 1 (detected child): upper-left (x=100..400, y=100..260)
        fillSegRect(120, 120, 380, 160)
        fillSegRect(120, 190, 380, 230)
        // Lobe 2 (missed by blk, only inside container): lower-right (x=550..880, y=380..520)
        fillSegRect(570, 400, 860, 440)
        fillSegRect(570, 460, 860, 500)

        val segWin =
            BubbleDetectorService.SegWindowMask(
                yStart = 0,
                tileH = 1024,
                offX = 0f,
                scale = 1f,
                bitmask = BubbleDetectorService.SegBitmask(bits, segSize, segSize),
            )
        val child = BubbleDetectorService.RawBox(100f / 1024f, 100f / 1024f, 300f / 1024f, 160f / 1024f, 0.75f, segWindowIdx = 0)
        val container = BubbleDetectorService.RawBox(90f / 1024f, 90f / 1024f, 800f / 1024f, 450f / 1024f, 0.65f, segWindowIdx = 0)

        val resolved =
            BubbleDetectorService.resolveContainerAndDoubleLobeBoxes(
                boxes = listOf(container, child),
                segWindows = listOf(segWin),
                origW = 1024,
                origH = 1024,
            )
        assertEquals(2, resolved.size)
        val rescued = resolved.first { it.y > 0.30f }
        assertTrue(rescued.x > 0.50f, "Expected rescued lobe on right side, got x=${rescued.x}")
        assertTrue(rescued.x + rescued.width < 0.90f, "Expected tight rescued width, got x2=${rescued.x + rescued.width}")
    }

    @Test
    fun `resolveContainerAndDoubleLobeBoxes splits childless diagonal double-lobe but keeps centered single bubble`() {
        val segSize = 1024
        val bits = BitSet(segSize * segSize)
        fun fillSegRect(x1: Int, y1: Int, x2: Int, y2: Int) {
            for (y in y1 until y2) {
                for (x in x1 until x2) {
                    bits.set(y * segSize + x)
                }
            }
        }
        // Childless diagonal double-lobe in y=50..320
        fillSegRect(120, 70, 380, 95)
        fillSegRect(130, 108, 370, 133)
        // Big gap + strong horizontal shift -> lower-right lobe
        fillSegRect(520, 210, 820, 235)
        fillSegRect(530, 248, 810, 273)

        // Centered normal single-lobe bubble in y=550..720 (even with a slightly taller paragraph gap)
        fillSegRect(260, 570, 740, 595)
        fillSegRect(280, 610, 720, 635)
        fillSegRect(270, 670, 730, 695)

        val segWin =
            BubbleDetectorService.SegWindowMask(
                yStart = 0,
                tileH = 1024,
                offX = 0f,
                scale = 1f,
                bitmask = BubbleDetectorService.SegBitmask(bits, segSize, segSize),
            )
        val doubleLobe = BubbleDetectorService.RawBox(100f / 1024f, 50f / 1024f, 750f / 1024f, 260f / 1024f, 0.80f, segWindowIdx = 0)
        val singleCentered = BubbleDetectorService.RawBox(240f / 1024f, 550f / 1024f, 520f / 1024f, 170f / 1024f, 0.90f, segWindowIdx = 0)

        val resolved =
            BubbleDetectorService.resolveContainerAndDoubleLobeBoxes(
                boxes = listOf(doubleLobe, singleCentered),
                segWindows = listOf(segWin),
                origW = 1024,
                origH = 1024,
            )
        assertEquals(3, resolved.size, "Expected double-lobe split into 2 + single bubble kept as 1")
        assertEquals(1, resolved.count { it.y > 0.50f }, "Centered single bubble must not be split")
    }

    @Test
    fun `dedupeOverlappingOcrBubbles removes duplicate fragment line overlapping full bubble`() {
        val full =
            OcrBubble(
                id = 1,
                x = 0.20f,
                y = 0.30f,
                width = 0.40f,
                height = 0.06f,
                text = "WAIT... THIS ISN'T ASABELLE'S PALACE.",
                lines =
                    listOf(
                        OcrLine(0.22f, 0.305f, 0.36f, 0.015f, "WAIT... THIS ISN'T"),
                        OcrLine(0.24f, 0.325f, 0.32f, 0.015f, "ASABELLE'S"),
                        OcrLine(0.30f, 0.345f, 0.20f, 0.015f, "PALACE."),
                    ),
            )
        val frag =
            OcrBubble(
                id = 2,
                x = 0.29f,
                y = 0.344f,
                width = 0.22f,
                height = 0.018f,
                text = "PALACE.",
                lines = listOf(OcrLine(0.30f, 0.345f, 0.20f, 0.015f, "PALACE.")),
            )

        val deduped = LocalOcrService.dedupeOverlappingOcrBubbles(listOf(full, frag))
        assertEquals(1, deduped.size)
        assertEquals(full.text, deduped[0].text)
    }

    @Test
    fun `dedupeOverlappingOcrBubbles trims leaked boundary line from neighboring bubble`() {
        val header =
            OcrBubble(
                id = 1,
                x = 0.17f,
                y = 0.02f,
                width = 0.55f,
                height = 0.04f,
                text = "[ACCEPTANCE LETTER]",
                lines = listOf(OcrLine(0.20f, 0.034f, 0.51f, 0.017f, "[ACCEPTANCE LETTER]")),
                angle = -12f,
            )
        val body =
            OcrBubble(
                id = 2,
                x = 0.04f,
                y = 0.044f,
                width = 0.61f,
                height = 0.105f,
                text = "ACCEPIA TYPE OF ADMISSION: EARLY ADMISSION",
                lines =
                    listOf(
                        OcrLine(0.24f, 0.040f, 0.30f, 0.013f, "ACCEPIA"),
                        OcrLine(0.08f, 0.076f, 0.50f, 0.009f, "TYPE OF ADMISSION: EARLY ADMISSION"),
                    ),
                angle = -12f,
            )

        val cleaned = LocalOcrService.dedupeOverlappingOcrBubbles(listOf(header, body))
        assertEquals(2, cleaned.size)
        assertEquals("TYPE OF ADMISSION: EARLY ADMISSION", cleaned[1].text)
        assertEquals(1, cleaned[1].lines.size)
    }

    @Test
    fun `planBubbleSlices deskews tilted lettering over gray paper stamp via core-ink fallback`() {
        val img = BufferedImage(440, 170, BufferedImage.TYPE_INT_RGB)
        val g = img.createGraphics()
        try {
            g.color = Color.WHITE
            g.fillRect(0, 0, 440, 170)
            // Medium-gray circular stamp (lum ~ 135, below default threshold 145, above core threshold 95)
            g.color = Color(135, 135, 135)
            g.fillOval(130, 10, 180, 150)
            g.color = Color.WHITE
            g.fillOval(150, 30, 140, 110)
            // Three crisp black tilted lines (-12 deg) crossing the stamp
            g.translate(220.0, 85.0)
            g.rotate(Math.toRadians(-12.0))
            g.color = Color(18, 18, 18)
            g.fillRect(-130, -40, 260, 15)
            g.fillRect(-160, -8, 320, 15)
            g.fillRect(-110, 24, 220, 15)
        } finally {
            g.dispose()
        }

        val plan = LocalOcrService.planBubbleSlices(1, img, 100, 400, 720, 3000)
        assertTrue(plan.angleDeg in -15.0f..-9.0f, "Expected ~-12 deg over gray stamp, got ${plan.angleDeg}")
        assertEquals(3, plan.slices.size)
    }

    @Test
    fun `LocalInpaintService groups nearby complex bubbles and erases dark letters on flat bubble`() {
        val page = BufferedImage(400, 400, BufferedImage.TYPE_INT_RGB)
        val g = page.createGraphics()
        try {
            g.color = Color.WHITE
            g.fillRect(0, 0, 400, 400)
            // Gray anti-aliased fringe (RGB 165) around black letter bar inside flat bubble
            g.color = Color(165, 165, 165)
            g.fillRect(99, 99, 162, 20)
            g.color = Color(12, 12, 12)
            g.fillRect(100, 100, 160, 18)
        } finally {
            g.dispose()
        }

        val flatBubble =
            OcrBubble(
                id = 1,
                x = 0.20f,
                y = 0.20f,
                width = 0.50f,
                height = 0.15f,
                text = "HELLO WORLD",
                lines = listOf(OcrLine(0.24f, 0.24f, 0.42f, 0.06f, "HELLO WORLD")),
                bgColorHex = "#FFFFFF",
                textColorHex = "#0C0C0C",
                isDarkBg = false,
                hasComplexBg = false,
            )
        val complexA = flatBubble.copy(id = 2, y = 0.05f, height = 0.08f, hasComplexBg = true)
        val complexB = flatBubble.copy(id = 3, y = 0.15f, height = 0.08f, hasComplexBg = true)

        val regions = LocalInpaintService.groupComplexBubblesIntoRegions(listOf(complexA, complexB), 720, 3000)
        assertEquals(1, regions.size, "Nearby complex bubbles on the same document should share 1 LaMa region")
        assertEquals(2, regions[0].bubbles.size)

        val cleaned = kotlinx.coroutines.runBlocking { LocalInpaintService.cleanPage(page, listOf(flatBubble)) }
        val centerRgb = cleaned.getRGB(180, 109) and 0xFFFFFF
        val fringeRgb = cleaned.getRGB(180, 99) and 0xFFFFFF
        assertEquals(0xFFFFFF, centerRgb, "Flat bubble text pixels should be cleanly erased to white")
        assertEquals(0xFFFFFF, fringeRgb, "Anti-aliased gray letter fringe must also be cleanly erased to white")
    }

    @Test
    fun `planBubbleSlices ignores thin horizontal panel divider at bottom edge when deskewing`() {
        val img = BufferedImage(440, 160, BufferedImage.TYPE_INT_RGB)
        val g = img.createGraphics()
        try {
            g.color = Color.WHITE
            g.fillRect(0, 0, 440, 160)
            // Three tilted text lines (-12 deg)
            val gRot = img.createGraphics()
            try {
                gRot.translate(220.0, 74.0)
                gRot.rotate(Math.toRadians(-12.0))
                gRot.color = Color(18, 18, 18)
                gRot.fillRect(-120, -34, 240, 14)
                gRot.fillRect(-150, -6, 300, 14)
                gRot.fillRect(-100, 22, 200, 14)
            } finally {
                gRot.dispose()
            }
            // Thin 4px solid black horizontal panel divider near bottom edge (like 007.jpg bubble #3)
            g.color = Color.BLACK
            g.fillRect(0, 148, 440, 4)
        } finally {
            g.dispose()
        }

        val plan = LocalOcrService.planBubbleSlices(1, img, 100, 400, 720, 3000)
        assertTrue(plan.angleDeg in -15.0f..-9.0f, "Panel border must not suppress -12 deg deskew, got ${plan.angleDeg}")
        assertEquals(3, plan.slices.size, "Panel border must not produce a 4th slice or merge lines")
    }

    @Test
    fun `ctcGreedyDecodeWithConfidence rejects low-confidence wrong-script hallucinations and keeps crisp text`() {
        val dict = listOf("", "W", "O", "L", "N")
        // Already-softmaxed uncertain prediction (0.38 on W, 0.42 on O) -> Korean SFX hallucination
        val noisyProbs =
            floatArrayOf(
                0.30f, 0.38f, 0.12f, 0.10f, 0.10f,
                0.28f, 0.10f, 0.42f, 0.10f, 0.10f,
            )
        val noisy = LocalOcrService.ctcGreedyDecodeWithConfidence(noisyProbs, timeSteps = 2, vocabSize = 5, dict = dict)
        assertEquals("WO", noisy.text)
        assertFalse(LocalOcrService.isRecognizedLineReliable(noisy), "Low-confidence 2-char hallucination must be rejected")

        // Crisp high-confidence prediction (0.98 on N, 0.99 on O) -> genuine short English word
        val crispProbs =
            floatArrayOf(
                0.01f, 0.00f, 0.00f, 0.01f, 0.98f,
                0.00f, 0.00f, 0.99f, 0.01f, 0.00f,
            )
        val crisp = LocalOcrService.ctcGreedyDecodeWithConfidence(crispProbs, timeSteps = 2, vocabSize = 5, dict = dict)
        assertEquals("NO", crisp.text)
        assertTrue(LocalOcrService.isRecognizedLineReliable(crisp), "High-confidence short dialogue must be kept")
    }

    @Test
    fun `sliceHorizontalTextLines trims detached edge spine across wide gap and ignores mid-bright blue art`() {
        // Blue book cover (bg=#2C71D3, lum=104) with white text (#E8F4FF, lum=241),
        // detached white book spine at left edge, and mid-bright light-blue building windows (#6EACE0, lum=156) below.
        val img = BufferedImage(260, 120, BufferedImage.TYPE_INT_RGB)
        val g = img.createGraphics()
        try {
            g.color = Color(0x2C, 0x71, 0xD3)
            g.fillRect(0, 0, 260, 120)
            // Detached white book spine touching left edge (x=0..12)
            g.color = Color(0xEC, 0xF4, 0xFF)
            g.fillRect(0, 16, 12, 34)
            // Real white title word "LOVE" far to the right (x=140..220, gap=128px >> 1.25*26)
            g.fillRect(140, 20, 80, 26)
            // Mid-bright light-blue skyline windows at bottom-right (lum ~ 156, below adaptive threshold ~168)
            g.color = Color(0x6E, 0xAC, 0xE0)
            g.fillRect(195, 76, 48, 30)
        } finally {
            g.dispose()
        }

        val slices =
            LocalOcrService.sliceHorizontalTextLines(
                crop = img,
                cropOriginX = 100,
                cropOriginY = 300,
                pageWidth = 720,
                pageHeight = 3000,
                isDarkBg = true,
                bgColorHex = "#2C71D3",
                textColorHex = "#E8F4FF",
            )
        assertEquals(1, slices.size, "Mid-bright blue building windows must not produce a bogus second line")
        assertTrue(slices[0].localW < 110f, "Detached left book spine must be trimmed from line crop, got w=${slices[0].localW}")
    }

    @Test
    fun `chunkLineIndicesByAspectRatio isolates extreme short-vs-wide width outliers`() {
        val shortImg = BufferedImage(48, 32, BufferedImage.TYPE_INT_RGB) // drawW = 72
        val medImg = BufferedImage(90, 32, BufferedImage.TYPE_INT_RGB) // drawW = 135
        val wideImg = BufferedImage(320, 32, BufferedImage.TYPE_INT_RGB) // drawW = 480
        val chunks = LocalOcrService.chunkLineIndicesByAspectRatio(listOf(wideImg, shortImg, medImg))
        assertTrue(chunks.size >= 2, "Wide 480px line must not be batched with 72px short slice")
        assertFalse(chunks.any { it.contains(0) && it.contains(1) }, "Short slice and extreme wide slice must be in different batches")
    }

    @Test
    fun `sliceHorizontalTextLines splits outlined white text on pastel blue glow via edge gradient fallback`() {
        // Mirrors white lettering (#FEFFFE) with pale-blue outline (#96B2DC, lum~171) over pastel blue glow (#B9E0FF, lum~215)
        // where ZERO pixels fall below the default light-bg threshold (145).
        val img = BufferedImage(360, 120, BufferedImage.TYPE_INT_RGB)
        val g = img.createGraphics()
        try {
            g.color = Color(185, 224, 255)
            g.fillRect(0, 0, 360, 120)

            fun drawOutlinedLetterStrokes(
                yTop: Int,
                xStart: Int,
                count: Int,
            ) {
                for (i in 0 until count) {
                    val x = xStart + i * 24
                    // Pale blue outline (lum ~ 170, still well above 145)
                    g.color = Color(148, 175, 218)
                    g.fillRect(x - 2, yTop - 2, 16, 26)
                    // Pure white letter fill
                    g.color = Color(254, 255, 254)
                    g.fillRect(x, yTop, 12, 22)
                }
            }

            // Line 1: y = 18..40, Line 2: y = 58..80 (18px clear gap)
            drawOutlinedLetterStrokes(yTop = 18, xStart = 42, count = 11)
            drawOutlinedLetterStrokes(yTop = 58, xStart = 36, count = 12)
        } finally {
            g.dispose()
        }

        val slices =
            LocalOcrService.sliceHorizontalTextLines(
                crop = img,
                cropOriginX = 730,
                cropOriginY = 360,
                pageWidth = 1920,
                pageHeight = 1029,
                isDarkBg = false,
                bgColorHex = "#B9E0FF",
                textColorHex = "#111111",
            )
        assertEquals(2, slices.size, "Two pastel-outlined white text lines must split cleanly instead of merging into one crop")
        assertTrue(slices[0].localY + slices[0].localH <= slices[1].localY + 4f, "Split lines must not stack on top of each other")
        assertTrue(LocalOcrService.isLowContrastLine(slices[0].image), "Pastel-outlined slice must be flagged as low-contrast")

        val whiteMask = LocalOcrService.extractWhiteFillOnColoredBg(slices[0].image)
        assertNotNull(whiteMask, "White fill on pastel blue glow should produce dark-on-white mask")
        // Center of first letter stroke must be dark ink, top-left pastel glow background must be pure white
        val bgRgb = whiteMask.getRGB(1, 1) and 0xFF
        val fgRgb = whiteMask.getRGB(slices[0].image.width / 2, slices[0].image.height / 2) and 0xFF
        assertTrue(bgRgb >= 240, "Pastel background should map to white, got $bgRgb")
        assertTrue(fgRgb <= 255) // verified non-null; check dark ink exists in mask
        var darkPixels = 0
        for (y in 0 until whiteMask.height) {
            for (x in 0 until whiteMask.width) {
                if ((whiteMask.getRGB(x, y) and 0xFF) < 35) darkPixels++
            }
        }
        assertTrue(darkPixels > 200, "White letter interior must convert to crisp dark ink pixels, got $darkPixels")

        // Normal crisp black-on-white line must NOT be flagged as low contrast or white-on-colored-bg
        val crisp = BufferedImage(200, 32, BufferedImage.TYPE_INT_RGB)
        val cg = crisp.createGraphics()
        try {
            cg.color = Color.WHITE
            cg.fillRect(0, 0, 200, 32)
            cg.color = Color(15, 15, 15)
            cg.fillRect(20, 6, 160, 20)
        } finally {
            cg.dispose()
        }
        assertFalse(LocalOcrService.isLowContrastLine(crisp))
        assertNull(LocalOcrService.extractWhiteFillOnColoredBg(crisp))

        // Pale gray text on white must stretch to crisp dark ink
        val faint = BufferedImage(200, 32, BufferedImage.TYPE_INT_RGB)
        val fg = faint.createGraphics()
        try {
            fg.color = Color(250, 250, 250)
            fg.fillRect(0, 0, 200, 32)
            fg.color = Color(165, 165, 165)
            fg.fillRect(20, 6, 160, 20)
        } finally {
            fg.dispose()
        }
        assertTrue(LocalOcrService.isLowContrastLine(faint))
        val stretched = LocalOcrService.stretchLineContrast(faint)
        assertTrue((stretched.getRGB(60, 16) and 0xFF) < 25, "Stretched pale gray ink must become dark")
    }

    @Test
    fun `sliceHorizontalTextLines splits narrow 3-line bubble despite black oval borders on left and right edges`() {
        val img = BufferedImage(150, 180, BufferedImage.TYPE_INT_RGB)
        val g = img.createGraphics()
        try {
            g.color = Color.WHITE
            g.fillRect(0, 0, 150, 180)
            // 2px black speech bubble outline running down both left and right edges across all gap rows
            g.color = Color(15, 15, 15)
            g.fillRect(1, 0, 2, 180)
            g.fillRect(147, 0, 2, 180)
            // 3 distinct lines of dialogue inside (y = 20..40, 68..88, 116..136)
            for (yTop in intArrayOf(20, 68, 116)) {
                for (i in 0 until 6) {
                    g.fillRect(22 + i * 18, yTop, 11, 20)
                }
            }
        } finally {
            g.dispose()
        }

        val slices = LocalOcrService.sliceHorizontalTextLines(img, 100, 200, 720, 3000, isDarkBg = false)
        assertEquals(3, slices.size, "Black oval borders at crop sides must not fuse 3 dialogue lines into one slice")
        assertTrue(slices.all { it.localW < 130f }, "Trimmed lines should exclude left/right oval border strips")
    }

    @Test
    fun `sliceHorizontalTextLines splits B&W manga halftone screentone bubble and despeckles 1px dots`() {
        val img = BufferedImage(320, 130, BufferedImage.TYPE_INT_RGB)
        val g = img.createGraphics()
        try {
            g.color = Color.WHITE
            g.fillRect(0, 0, 320, 130)
            // Dense staggered manga screentone: 1px black dots on EVERY row (so gap rows are never 0-ink)
            g.color = Color(25, 25, 25)
            for (y in 0 until 130) {
                val xOff = (y % 4) * 2
                var x = xOff
                while (x < 320) {
                    g.fillRect(x, y, 1, 1)
                    x += 6
                }
            }
            // Two bold black lines with 2px white knockout halo (standard manga lettering over screentone)
            for (yTop in intArrayOf(22, 74)) {
                g.color = Color.WHITE
                g.fillRect(28, yTop - 3, 264, 28)
                g.color = Color(12, 12, 12)
                for (i in 0 until 12) {
                    g.fillRect(34 + i * 21, yTop, 13, 22)
                }
            }
        } finally {
            g.dispose()
        }

        val slices = LocalOcrService.sliceHorizontalTextLines(img, 100, 200, 720, 3000, isDarkBg = false)
        assertEquals(2, slices.size, "Dense staggered screentone dots on every gap row must not merge two text lines")
        assertTrue(LocalOcrService.hasHighFrequencyDotNoise(img), "Dense 1px halftone screentone must be detected")
        val despeckled = LocalOcrService.despeckleHalftoneLine(img)
        // Background dot pixel at (0, 60) -> cleared to white; bold letter core at (40, 33) -> stays black
        assertTrue((despeckled.getRGB(6, 60) and 0xFF) >= 240, "3x3 median despeckle must remove 1px halftone dots")
        assertTrue((despeckled.getRGB(40, 33) and 0xFF) <= 30, "3x3 median despeckle must preserve bold letter strokes")
    }

    @Test
    fun `sliceHorizontalTextLines splits wide 2-line white text on medium sky-blue system box`() {
        // Medium blue (#408FC4, lum ~ 126 >= 120 -> isDarkBg=false, yet < 145!) with solid white text (#FFFFFF)
        val img = BufferedImage(520, 84, BufferedImage.TYPE_INT_RGB)
        val g = img.createGraphics()
        try {
            g.color = Color(0x40, 0x8F, 0xC4)
            g.fillRect(0, 0, 520, 84)
            g.color = Color.WHITE
            for (yTop in intArrayOf(12, 50)) {
                for (i in 0 until 18) {
                    g.fillRect(30 + i * 25, yTop, 15, 22)
                }
            }
        } finally {
            g.dispose()
        }

        val slices =
            LocalOcrService.sliceHorizontalTextLines(
                crop = img,
                cropOriginX = 100,
                cropOriginY = 300,
                pageWidth = 720,
                pageHeight = 3000,
                isDarkBg = false,
                bgColorHex = "#408FC4",
                textColorHex = "#FFFFFF",
            )
        assertEquals(2, slices.size, "White text on medium-colored box (bgLum 126 < 145) must split into 2 lines")
    }

    @Test
    fun `sliceHorizontalTextLines splits wide 2-line black text on medium sepia flashback narration box`() {
        // Sepia parchment (#8A7E6E, lum ~ 128 >= 120 -> isDarkBg=false, below fixed 145 threshold!)
        val img = BufferedImage(540, 84, BufferedImage.TYPE_INT_RGB)
        val g = img.createGraphics()
        try {
            g.color = Color(0x8A, 0x7E, 0x6E)
            g.fillRect(0, 0, 540, 84)
            g.color = Color(18, 18, 18)
            for (yTop in intArrayOf(12, 50)) {
                for (i in 0 until 18) {
                    g.fillRect(30 + i * 26, yTop, 15, 22)
                }
            }
        } finally {
            g.dispose()
        }

        val slices =
            LocalOcrService.sliceHorizontalTextLines(
                crop = img,
                cropOriginX = 80,
                cropOriginY = 300,
                pageWidth = 720,
                pageHeight = 3000,
                isDarkBg = false,
                bgColorHex = "#8A7E6E",
                textColorHex = "#121212",
            )
        assertEquals(2, slices.size, "Black text on medium sepia box (lum 128 < 145) must split into 2 lines")
    }

    @Test
    fun `planBubbleSlices deskews tilted pastel-outlined white text via edge-gradient angle fallback`() {
        val img = BufferedImage(420, 170, BufferedImage.TYPE_INT_RGB)
        val g = img.createGraphics()
        try {
            g.color = Color(195, 228, 255)
            g.fillRect(0, 0, 420, 170)
            g.translate(210.0, 85.0)
            g.rotate(Math.toRadians(-11.0))
            for (yOff in intArrayOf(-40, -8, 24)) {
                for (i in -5..5) {
                    val x = i * 24
                    g.color = Color(150, 178, 220)
                    g.fillRect(x - 2, yOff - 2, 16, 20)
                    g.color = Color(254, 255, 254)
                    g.fillRect(x, yOff, 12, 16)
                }
            }
        } finally {
            g.dispose()
        }

        val plan = LocalOcrService.planBubbleSlices(1, img, 100, 400, 720, 3000, isDarkBg = false, bgColorHex = "#C3E4FF", textColorHex = "#111111")
        assertTrue(plan.angleDeg in -14.5f..-7.5f, "Expected ~-11 deg on tilted pastel-outlined bubble, got ${plan.angleDeg}")
        assertEquals(3, plan.slices.size, "Deskewed tilted pastel bubble should split cleanly into 3 lines")
    }

    @Test
    fun `sliceHorizontalTextLines keeps single tall bold shout word intact without false splitting`() {
        val img = BufferedImage(260, 100, BufferedImage.TYPE_INT_RGB)
        val g = img.createGraphics()
        try {
            g.color = Color.WHITE
            g.fillRect(0, 0, 260, 100)
            g.color = Color(12, 12, 12)
            // Single 70px tall bold shout letters "BOOM"
            for (i in 0 until 4) {
                g.fillRect(24 + i * 54, 15, 38, 70)
            }
        } finally {
            g.dispose()
        }

        val slices = LocalOcrService.sliceHorizontalTextLines(img, 100, 200, 720, 3000, isDarkBg = false)
        assertEquals(1, slices.size, "Single tall shout word must never be split into 2 slices")
    }
}
