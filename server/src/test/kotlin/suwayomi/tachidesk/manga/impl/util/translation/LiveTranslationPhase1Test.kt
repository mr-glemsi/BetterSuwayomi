package suwayomi.tachidesk.manga.impl.util.translation

import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class LiveTranslationPhase1Test {
    @Test
    fun `sorts bubbles right-to-left for manga RTL reading mode`() {
        val bubbles =
            listOf(
                DetectedBubble(id = 0, x = 0.10f, y = 0.10f, width = 0.20f, height = 0.15f, confidence = 0.9f),
                DetectedBubble(id = 0, x = 0.70f, y = 0.12f, width = 0.20f, height = 0.15f, confidence = 0.9f),
                DetectedBubble(id = 0, x = 0.65f, y = 0.60f, width = 0.20f, height = 0.15f, confidence = 0.9f),
                DetectedBubble(id = 0, x = 0.15f, y = 0.62f, width = 0.20f, height = 0.15f, confidence = 0.9f),
            )

        val ordered = BubbleDetectorService.sortBubblesInReadingOrder(bubbles, "RTL")

        assertEquals(listOf(1, 2, 3, 4), ordered.map { it.id })
        // Top band: right bubble (0.70) before left bubble (0.10)
        assertTrue(ordered[0].x > ordered[1].x)
        // Bottom band: right bubble (0.65) before left bubble (0.15)
        assertTrue(ordered[2].x > ordered[3].x)
        assertTrue(ordered[0].y < ordered[2].y)
    }

    @Test
    fun `sorts bubbles left-to-right for webtoon LTR reading mode`() {
        val bubbles =
            listOf(
                DetectedBubble(id = 0, x = 0.70f, y = 0.12f, width = 0.20f, height = 0.15f, confidence = 0.9f),
                DetectedBubble(id = 0, x = 0.10f, y = 0.10f, width = 0.20f, height = 0.15f, confidence = 0.9f),
                DetectedBubble(id = 0, x = 0.50f, y = 0.55f, width = 0.20f, height = 0.15f, confidence = 0.9f),
            )

        val ordered = BubbleDetectorService.sortBubblesInReadingOrder(bubbles, "WEBTOON")

        assertEquals(listOf(1, 2, 3), ordered.map { it.id })
        assertTrue(ordered[0].x < ordered[1].x)
        assertTrue(ordered[1].y < ordered[2].y)
    }

    @Test
    fun `router fails over on HTTP 429 and cools down primary provider`() =
        runBlocking {
            var fakeNowMs = 1_000_000L
            val providers =
                listOf(
                    TranslationProviderConfig(
                        id = "gemini-1",
                        name = "Gemini Free",
                        preset = "gemini",
                        kind = ProviderKind.GEMINI,
                        model = "gemini-2.5-flash",
                        apiKey = "AIzaTestKey1234",
                        supportsVision = true,
                        enabled = true,
                        priority = 0,
                    ),
                    TranslationProviderConfig(
                        id = "or-1",
                        name = "OpenRouter Free",
                        preset = "openrouter",
                        kind = ProviderKind.OPENAI_COMPAT,
                        baseUrl = "https://openrouter.ai/api/v1",
                        model = "google/gemma-3-27b-it:free",
                        apiKey = "sk-or-test-5678",
                        supportsVision = true,
                        enabled = true,
                        priority = 1,
                    ),
                )

            var primaryCalls = 0
            var fallbackCalls = 0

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
                                        primaryCalls++
                                        throw ProviderCallException(
                                            httpCode = 429,
                                            retryAfterSec = 45L,
                                            message = "Rate limit exceeded",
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
                                    ): List<LlmBubbleTranslation> {
                                        fallbackCalls++
                                        return listOf(LlmBubbleTranslation(id = 1, orig = "안녕", tr = "Selam", tone = "normal"))
                                    }

                                    override suspend fun testConnection(config: TranslationProviderConfig): String = "OK"
                                }
                        }
                    },
                    clockMs = { fakeNowMs },
                )

            val dummyReq =
                VisionTranslationRequest(
                    collageJpegBytes = byteArrayOf(1, 2, 3),
                    bubbles = listOf(DetectedBubble(1, 0.1f, 0.1f, 0.2f, 0.2f, 0.9f)),
                    sourceLang = "ko",
                    targetLang = "tr",
                )

            val (usedProvider, result) = router.translateVision(dummyReq)
            assertEquals("OpenRouter Free", usedProvider)
            assertEquals("Selam", result.first().tr)
            assertEquals(1, primaryCalls)
            assertEquals(1, fallbackCalls)

            // Primary should now be in COOLDOWN_MINUTE and skipped immediately on second call
            val (state, remaining) = router.getHealthState("gemini-1")
            assertEquals(ProviderHealthState.COOLDOWN_MINUTE, state)
            assertEquals(45L, remaining)

            val (usedProvider2, _) = router.translateVision(dummyReq)
            assertEquals("OpenRouter Free", usedProvider2)
            assertEquals(1, primaryCalls) // Not called again during cooldown
            assertEquals(2, fallbackCalls)

            // Advance clock past 45s cooldown -> primary should recover to HEALTHY
            fakeNowMs += 50_000L
            val (recoveredState, recoveredRemaining) = router.getHealthState("gemini-1")
            assertEquals(ProviderHealthState.HEALTHY, recoveredState)
            assertEquals(0L, recoveredRemaining)
        }
}
