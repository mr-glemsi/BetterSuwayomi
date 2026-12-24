package suwayomi.tachidesk.manga.impl.util.translation

import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class LiveTranslationPhase4Test {
    @Test
    fun `deepl resolves free endpoint for fx keys and maps target languages`() {
        val freeCfg =
            TranslationProviderConfig(
                id = "dl-free",
                name = "DeepL Free",
                preset = "deepl",
                kind = ProviderKind.DEEPL,
                apiKey = "abcdef12-3456-7890:fx",
                supportsVision = false,
            )
        val proCfg = freeCfg.copy(id = "dl-pro", apiKey = "abcdef12-3456-7890")

        assertEquals("https://api-free.deepl.com/v2", DeepLTranslationProvider.resolveBaseUrl(freeCfg))
        assertEquals("https://api.deepl.com/v2", DeepLTranslationProvider.resolveBaseUrl(proCfg))
        assertEquals("TR", DeepLTranslationProvider.mapTargetLang("tr"))
        assertEquals("EN-US", DeepLTranslationProvider.mapTargetLang("en"))
        assertEquals("PT-BR", DeepLTranslationProvider.mapTargetLang("pt-BR"))
        assertEquals("ZH-HANS", DeepLTranslationProvider.mapTargetLang("zh-Hans"))
    }

    @Test
    fun `ctc greedy decoder collapses repeats and blanks cleanly`() {
        // dict: 0=blank, 1="H", 2="i", 3="!"
        val dict = listOf("", "H", "i", "!")
        val vocab = dict.size
        // Time steps: H, H, blank, i, !, !
        val chosen = intArrayOf(1, 1, 0, 2, 3, 3)
        val logits = FloatArray(chosen.size * vocab) { -5f }
        chosen.forEachIndexed { t, cls -> logits[t * vocab + cls] = 5f }

        val decoded = LocalOcrService.ctcGreedyDecode(logits, chosen.size, vocab, dict)
        assertEquals("Hi!", decoded)
    }

    @Test
    fun `hybrid router falls back from exhausted Vision to Local OCR and DeepL or Ollama`() =
        runBlocking {
            val providers =
                listOf(
                    TranslationProviderConfig(
                        id = "gemini-vis",
                        name = "Gemini",
                        preset = "gemini",
                        kind = ProviderKind.GEMINI,
                        model = "gemini-2.5-flash",
                        apiKey = "AIzaKey",
                        supportsVision = true,
                        enabled = true,
                        priority = 0,
                    ),
                    TranslationProviderConfig(
                        id = "deepl-text",
                        name = "DeepL Free",
                        preset = "deepl",
                        kind = ProviderKind.DEEPL,
                        apiKey = "key:fx",
                        supportsVision = false,
                        enabled = true,
                        priority = 1,
                    ),
                )

            var ocrCalled = false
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
                                        throw ProviderCallException(
                                            httpCode = 429,
                                            isDailyQuotaExhausted = true,
                                            message = "Daily quota exceeded",
                                        )
                                    }

                                    override suspend fun testConnection(config: TranslationProviderConfig): String = "OK"
                                }
                            ProviderKind.DEEPL ->
                                object : TranslationProviderClient {
                                    override suspend fun translateBubbles(
                                        config: TranslationProviderConfig,
                                        request: VisionTranslationRequest,
                                    ): List<LlmBubbleTranslation> = emptyList()

                                    override suspend fun translateTextBubbles(
                                        config: TranslationProviderConfig,
                                        request: TextTranslationRequest,
                                    ): LlmTranslationPayload =
                                        LlmTranslationPayload(
                                            bubbles =
                                                request.bubbleTexts.map { (id, orig) ->
                                                    LlmBubbleTranslation(id = id, orig = orig, tr = "Çevrildi: $orig")
                                                },
                                        )

                                    override suspend fun testConnection(config: TranslationProviderConfig): String = "OK"
                                }
                            ProviderKind.OPENAI_COMPAT ->
                                object : TranslationProviderClient {
                                    override suspend fun translateBubbles(
                                        config: TranslationProviderConfig,
                                        request: VisionTranslationRequest,
                                    ): List<LlmBubbleTranslation> = emptyList()

                                    override suspend fun testConnection(config: TranslationProviderConfig): String = "OK"
                                }
                        }
                    },
                )

            val visionReq =
                VisionTranslationRequest(
                    collageJpegBytes = byteArrayOf(1, 2, 3),
                    bubbles = listOf(DetectedBubble(1, 0.1f, 0.1f, 0.2f, 0.2f, 0.9f)),
                    sourceLang = "ko",
                    targetLang = "tr",
                )

            val (usedProvider, payload) =
                router.translateHybrid(
                    visionRequest = visionReq,
                    ocrSupplier = {
                        ocrCalled = true
                        mapOf(1 to "안녕")
                    },
                )

            assertTrue(ocrCalled)
            assertEquals("DeepL Free (OCR)", usedProvider)
            assertEquals("Çevrildi: 안녕", payload.bubbles.first().tr)
        }
}
