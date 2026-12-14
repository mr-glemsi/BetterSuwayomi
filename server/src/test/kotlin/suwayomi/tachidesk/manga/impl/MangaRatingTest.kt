package suwayomi.tachidesk.manga.impl

/*
 * Copyright (C) Contributors to the Suwayomi project
 *
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/. */

import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.TestInstance
import suwayomi.tachidesk.graphql.server.GraphQLSchemaProvider
import suwayomi.tachidesk.test.ApplicationTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class MangaRatingTest : ApplicationTest() {
    @Test
    fun `GraphQL schema registers mangaRating query cleanly`() {
        val schema = runBlocking { GraphQLSchemaProvider.getSchema() }
        assertNotNull(schema.queryType.getFieldDefinition("mangaRating"))
    }
    @Test
    fun `cleanSearchTitle strips edition and language tags`() {
        assertEquals("Solo Leveling", MangaRating.cleanSearchTitle("Solo Leveling (Official) [TR]"))
        assertEquals(
            "Omniscient Reader's Viewpoint",
            MangaRating.cleanSearchTitle("Omniscient Reader's Viewpoint [Webtoon] (Full Color)"),
        )
    }

    @Test
    fun `titleMatchScore matches exact titles and synonyms while rejecting unrelated titles`() {
        assertEquals(
            1.0,
            MangaRating.titleMatchScore("Omniscient Readers Viewpoint", listOf("Omniscient Reader's Viewpoint")),
        )
        assertTrue(
            MangaRating.titleMatchScore("Auto Hunting With My Clones", listOf("Auto Hunting With My Clones", "Test")) >= 0.78,
        )
        assertTrue(MangaRating.titleMatchScore("Berserk", listOf("Berserk of Gluttony")) < 0.78)
    }

    @Test
    fun `parseAniListSearchResponse extracts confident score, votes, and meanScore fallback`() {
        val json =
            """
            {
              "data": {
                "Page": {
                  "media": [
                    {
                      "id": 999,
                      "siteUrl": "https://anilist.co/manga/999",
                      "averageScore": 88,
                      "meanScore": 87,
                      "title": { "romaji": "Other Manga", "english": "Unrelated Title", "native": null },
                      "synonyms": [],
                      "stats": { "scoreDistribution": [{ "amount": 500 }] }
                    },
                    {
                      "id": 1001,
                      "siteUrl": "https://anilist.co/manga/1001",
                      "averageScore": 76,
                      "meanScore": 77,
                      "title": { "romaji": "Bunsin-euro Jadongsanyang", "english": "Auto Hunting With My Clones", "native": null },
                      "synonyms": [],
                      "stats": { "scoreDistribution": [{ "amount": 4000 }, { "amount": 6768 }] }
                    }
                  ]
                }
              }
            }
            """.trimIndent()

        val rating = MangaRating.parseAniListSearchResponse("Auto Hunting With My Clones", json)
        assertNotNull(rating)
        assertEquals("AniList", rating.provider)
        assertEquals("76%", rating.displayScore)
        assertEquals(100, rating.maxScore)
        assertEquals(10768, rating.voteCount)
        assertEquals("https://anilist.co/manga/1001", rating.url)

        val fallbackJson =
            """
            {
              "data": {
                "Page": {
                  "media": [
                    {
                      "id": 1002,
                      "siteUrl": "https://anilist.co/manga/1002",
                      "averageScore": null,
                      "meanScore": 71,
                      "title": { "romaji": "Quiet Series", "english": null, "native": null },
                      "synonyms": [],
                      "stats": { "scoreDistribution": [] }
                    }
                  ]
                }
              }
            }
            """.trimIndent()

        val fallback = MangaRating.parseAniListSearchResponse("Quiet Series", fallbackJson)
        assertNotNull(fallback)
        assertEquals("71%", fallback.displayScore)
        assertNull(fallback.voteCount)
        assertNull(MangaRating.parseAniListSearchResponse("Completely Different Title", json))
    }

    @Test
    fun `parseJikanSearchResponse extracts MyAnimeList decimal score and votes`() {
        val json =
            """
            {
              "data": [
                {
                  "mal_id": 50,
                  "url": "https://myanimelist.net/manga/50/Wrong",
                  "title": "Totally Different Manga",
                  "score": 8.99,
                  "scored_by": 99999
                },
                {
                  "mal_id": 2,
                  "url": "https://myanimelist.net/manga/2/Berserk",
                  "title": "Berserk",
                  "title_english": "Berserk",
                  "score": 9.47,
                  "scored_by": 385000
                }
              ]
            }
            """.trimIndent()

        val rating = MangaRating.parseJikanSearchResponse("Berserk", json)
        assertNotNull(rating)
        assertEquals("MyAnimeList", rating.provider)
        assertEquals("9.47", rating.displayScore)
        assertEquals(10, rating.maxScore)
        assertEquals(385000, rating.voteCount)
        assertEquals("https://myanimelist.net/manga/2/Berserk", rating.url)
        assertNull(MangaRating.parseJikanSearchResponse("Nonexistent Title", json))
    }
}
