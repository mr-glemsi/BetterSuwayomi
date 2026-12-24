package suwayomi.tachidesk.manga.impl.util.translation

import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.util.UUID

class LiveTranslationPhase3Test {
    private fun createInMemoryStore(): SeriesMemoryStore {
        val dbName = "mem_test_${UUID.randomUUID().toString().replace("-", "")}"
        return SeriesMemoryStore(jdbcUrlProvider = { "jdbc:h2:mem:$dbName;DB_CLOSE_DELAY=-1" })
    }

    @Test
    fun `locked glossary entry cannot be overwritten by LLM auto-extraction`() {
        val store = createInMemoryStore()

        // User locks "게이트" => "Geçit" in Chapter 1
        val locked =
            store.upsertGlossaryEntry(
                mangaId = 42,
                targetLang = "tr",
                sourceTerm = "게이트",
                translatedTerm = "Geçit",
                termType = "LOCATION",
                isLocked = true,
                chapterNumber = 1.0,
                fromUser = true,
            )
        assertTrue(locked != null && locked.isLocked)

        // LLM tries to overwrite it in Chapter 2 with "Kapı"
        store.upsertGlossaryEntry(
            mangaId = 42,
            targetLang = "tr",
            sourceTerm = "게이트",
            translatedTerm = "Kapı",
            termType = "LOCATION",
            isLocked = false,
            chapterNumber = 2.0,
            fromUser = false,
        )

        val mem = store.getMemory(42, "tr")
        assertEquals(1, mem.glossary.size)
        assertEquals("Geçit", mem.glossary.first().translatedTerm)
        assertTrue(mem.glossary.first().isLocked)
        assertEquals(2, mem.glossary.first().usageCount)
    }

    @Test
    fun `arc compression bounds prompt summary length after 10+ chapters`() =
        runBlocking {
            val store = createInMemoryStore()

            // Insert 12 individual chapter summaries
            for (ch in 1..12) {
                store.upsertChapterSummary(
                    mangaId = 99,
                    chapterId = 1000 + ch,
                    chapterNumber = ch.toDouble(),
                    summaryText = "Chapter $ch summary event.",
                    isArcCompressed = false,
                )
            }

            val compressed =
                store.compressArcIfNeeded(mangaId = 99, threshold = 10, compressCount = 8) { _, toMerge ->
                    assertEquals(8, toMerge.size)
                    "Compressed Arc 1 covering chapters 1-8."
                }
            assertTrue(compressed)

            val promptCtx = store.buildPromptContext(mangaId = 99, targetLang = "tr")
            assertEquals("Compressed Arc 1 covering chapters 1-8.", promptCtx.arcSummary)
            // Only last 2 uncompressed chapters are injected into prompt (keeps token budget bounded)
            assertEquals(2, promptCtx.recentChapterSummaries.size)
            assertTrue(promptCtx.recentChapterSummaries.last().contains("Ch.12"))
        }

    @Test
    fun `completeTextTask prefers Groq or Ollama before Gemini to save Vision quota`() =
        runBlocking {
            val providers =
                listOf(
                    TranslationProviderConfig(
                        id = "gemini-1",
                        name = "Gemini",
                        preset = "gemini",
                        kind = ProviderKind.GEMINI,
                        model = "gemini-2.5-flash",
                        apiKey = "AIza1234",
                        enabled = true,
                        priority = 0,
                    ),
                    TranslationProviderConfig(
                        id = "groq-1",
                        name = "Groq Fast",
                        preset = "groq",
                        kind = ProviderKind.OPENAI_COMPAT,
                        baseUrl = "https://api.groq.com/openai/v1",
                        model = "llama-3.1-8b-instant",
                        apiKey = "gsk_1234",
                        enabled = true,
                        priority = 1,
                    ),
                )

            val router =
                TranslationRouter(
                    providerLoader = { providers },
                    clientResolver = { kind ->
                        object : TranslationProviderClient {
                            override suspend fun translateBubbles(
                                config: TranslationProviderConfig,
                                request: VisionTranslationRequest,
                            ): List<LlmBubbleTranslation> = emptyList()

                            override suspend fun completeText(
                                config: TranslationProviderConfig,
                                prompt: String,
                            ): String = "Summary from ${config.name}"

                            override suspend fun testConnection(config: TranslationProviderConfig): String = "OK"
                        }
                    },
                )

            val (used, text) = router.completeTextTask("Summarize chapter")
            assertEquals("Groq Fast", used)
            assertEquals("Summary from Groq Fast", text)
        }
}
