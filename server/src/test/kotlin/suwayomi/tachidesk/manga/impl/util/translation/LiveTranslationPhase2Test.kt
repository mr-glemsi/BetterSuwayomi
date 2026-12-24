package suwayomi.tachidesk.manga.impl.util.translation

import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.awt.Color
import java.awt.image.BufferedImage

class LiveTranslationPhase2Test {
    @Test
    fun `webtoon seam stitcher merges split bubble and suppresses lower duplicate`() {
        val upperImg = BufferedImage(400, 1000, BufferedImage.TYPE_INT_RGB).apply {
            createGraphics().apply {
                color = Color.WHITE
                fillRect(0, 0, 400, 1000)
                dispose()
            }
        }
        val lowerImg = BufferedImage(400, 1000, BufferedImage.TYPE_INT_RGB).apply {
            createGraphics().apply {
                color = Color.WHITE
                fillRect(0, 0, 400, 1000)
                dispose()
            }
        }

        val strip = WebtoonStitcher.buildSeamStrip(upperImg, lowerImg, 0.15f)
        assertEquals(300, strip.image.height) // 150px bottom + 150px top
        assertEquals(0.5f, strip.seamNormY, 0.01f)

        // Upper page had a normal bubble at top + a split fragment at bottom (y=0.92..1.00)
        val upperBubbles =
            listOf(
                DetectedBubble(1, x = 0.20f, y = 0.10f, width = 0.30f, height = 0.10f, confidence = 0.9f),
                DetectedBubble(2, x = 0.30f, y = 0.92f, width = 0.40f, height = 0.08f, confidence = 0.8f),
            )
        // Lower page had the cut-off bottom half at top (y=0.00..0.06) + a normal bubble below
        val lowerBubbles =
            listOf(
                DetectedBubble(1, x = 0.32f, y = 0.00f, width = 0.38f, height = 0.06f, confidence = 0.8f),
                DetectedBubble(2, x = 0.15f, y = 0.40f, width = 0.35f, height = 0.10f, confidence = 0.9f),
            )
        // Detector on seam strip sees one unified bubble straddling y=0.35..0.70 (crossing seam at 0.50)
        val seamDetections =
            listOf(
                DetectedBubble(1, x = 0.30f, y = 0.35f, width = 0.40f, height = 0.35f, confidence = 0.92f),
            )

        val merged = WebtoonStitcher.mergeSeamBubbles(upperBubbles, lowerBubbles, strip, seamDetections)

        // Upper keeps its top bubble + 1 merged seam bubble (2 total), with custom stitched crop attached
        assertEquals(2, merged.upperBubbles.size)
        assertEquals(1, merged.upperCustomCrops.size)
        // Lower removes the cut-off duplicate fragment (keeps only 1 normal bubble) + gets 1 blank mask box
        assertEquals(1, merged.lowerBubbles.size)
        assertEquals(1, merged.lowerMaskOnlyBubbles.size)
        assertEquals(0f, merged.lowerMaskOnlyBubbles.first().y)
    }

    @Test
    fun `router retries tight collage on safety block and fails over without auth error`() =
        runBlocking {
            val providers =
                listOf(
                    TranslationProviderConfig(
                        id = "gemini-primary",
                        name = "Gemini",
                        preset = "gemini",
                        kind = ProviderKind.GEMINI,
                        model = "gemini-2.5-flash",
                        apiKey = "AIzaKey1234",
                        supportsVision = true,
                        enabled = true,
                        priority = 0,
                    ),
                    TranslationProviderConfig(
                        id = "or-backup",
                        name = "OpenRouter",
                        preset = "openrouter",
                        kind = ProviderKind.OPENAI_COMPAT,
                        baseUrl = "https://openrouter.ai/api/v1",
                        model = "google/gemma-3-27b-it:free",
                        apiKey = "sk-or-1234",
                        supportsVision = true,
                        enabled = true,
                        priority = 1,
                    ),
                )

            var geminiAttempts = 0
            var tightCropRequested = false

            val router =
                TranslationRouter(
                    providerLoader = { providers },
                    clientResolver = { kind ->
                        when (kind) {
                            ProviderKind.GEMINI ->
                                object : TranslationProviderClient {
                                    override suspend fun translateBubbles(
                                        config: TranslationProviderConfig,
                                        request: VisionTranslationRequest,
                                    ): List<LlmBubbleTranslation> {
                                        geminiAttempts++
                                        throw ProviderCallException(
                                            httpCode = 422,
                                            isSafetyBlocked = true,
                                            message = "Gemini blocked response (SAFETY)",
                                        )
                                    }

                                    override suspend fun testConnection(config: TranslationProviderConfig): String = "OK"
                                }
                            ProviderKind.OPENAI_COMPAT,
                            ProviderKind.DEEPL,
                            ->
                                object : TranslationProviderClient {
                                    override suspend fun translateBubbles(
                                        config: TranslationProviderConfig,
                                        request: VisionTranslationRequest,
                                    ): List<LlmBubbleTranslation> =
                                        listOf(LlmBubbleTranslation(id = 1, orig = "やめて", tr = "Dur!", tone = "shout"))

                                    override suspend fun testConnection(config: TranslationProviderConfig): String = "OK"
                                }
                        }
                    },
                )

            val req =
                VisionTranslationRequest(
                    collageJpegBytes = byteArrayOf(1, 2, 3),
                    bubbles = listOf(DetectedBubble(1, 0.1f, 0.1f, 0.2f, 0.2f, 0.9f)),
                    sourceLang = "ja",
                    targetLang = "tr",
                    lookbackLines = listOf("[P1] Kaç buradan!"),
                )

            val (provider, result) =
                router.translateVision(req, tightCollageSupplier = {
                    tightCropRequested = true
                    byteArrayOf(4, 5, 6)
                })

            assertTrue(tightCropRequested)
            assertEquals(2, geminiAttempts) // initial + tight-crop retry
            assertEquals("OpenRouter", provider)
            assertEquals("Dur!", result.first().tr)
            // Primary provider should stay HEALTHY (safety block is page-specific, not an auth/quota error)
            assertEquals(ProviderHealthState.HEALTHY, router.getHealthState("gemini-primary").first)
        }
}
