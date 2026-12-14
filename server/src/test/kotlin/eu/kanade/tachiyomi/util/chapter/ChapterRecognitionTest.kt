package eu.kanade.tachiyomi.util.chapter

import kotlin.test.Test
import kotlin.test.assertEquals

class ChapterRecognitionTest {
    @Test
    fun `parses dash decimal subchapters without breaking dates, titles, or decimals`() {
        assertEquals(14.2, ChapterRecognition.parseChapterNumber("My Manga", "Ch. 14-2", 14.0))
        assertEquals(14.3, ChapterRecognition.parseChapterNumber("My Manga", "Chapter 14-3 - Aftermath", 14.0))
        assertEquals(14.2, ChapterRecognition.parseChapterNumber("My Manga", "Chapter 14-2", null))

        // Dates with dashes should not rewrite the chapter number
        assertEquals(14.0, ChapterRecognition.parseChapterNumber("My Manga", "Ch. 14 (2024-14-2)", 14.0))

        // Manga title dashes should be ignored
        assertEquals(14.0, ChapterRecognition.parseChapterNumber("Series 14-2", "Series 14-2 Ch. 14", 14.0))

        // Existing fractional numbers remain unchanged
        assertEquals(14.5, ChapterRecognition.parseChapterNumber("My Manga", "Ch. 14-2", 14.5))
    }
}
