package suwayomi.tachidesk.manga.impl

/*
 * Copyright (C) Contributors to the Suwayomi project
 *
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/. */

import graphql.schema.GraphQLObjectType
import kotlinx.coroutines.runBlocking
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.jdbc.deleteWhere
import org.jetbrains.exposed.v1.jdbc.insertAndGetId
import org.jetbrains.exposed.v1.jdbc.transactions.transaction
import org.junit.jupiter.api.TestInstance
import suwayomi.tachidesk.graphql.queries.MangaRatingType
import suwayomi.tachidesk.graphql.server.GraphQLSchemaProvider
import suwayomi.tachidesk.manga.impl.track.Track
import suwayomi.tachidesk.manga.impl.track.tracker.TrackerManager
import suwayomi.tachidesk.manga.model.table.MangaTable
import suwayomi.tachidesk.test.ApplicationTest
import kotlin.math.abs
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
        assertNotNull(schema.queryType.getFieldDefinition("libraryRatingSyncStatus"))
        assertNotNull(schema.mutationType?.getFieldDefinition("syncLibraryRatings"))
        assertNotNull((schema.getType("MangaType") as? GraphQLObjectType)?.getFieldDefinition("cachedRating"))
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

    @Test
    fun `parseMangaUpdatesSearchResponse extracts bayesian rating, votes, hit_title matches, and HTML entities`() {
        val json =
            """
            {
              "results": [
                {
                  "record": {
                    "series_id": 111,
                    "title": "Unrelated Manga",
                    "url": "https://www.mangaupdates.com/series/abc/unrelated",
                    "bayesian_rating": 9.10,
                    "rating_votes": 5000
                  },
                  "hit_title": "Unrelated Hit"
                },
                {
                  "record": {
                    "series_id": 222,
                    "title": "Solo Leveling",
                    "url": "https://www.mangaupdates.com/series/zero/solo",
                    "bayesian_rating": 0,
                    "rating_votes": 100
                  },
                  "hit_title": "Solo Leveling"
                },
                {
                  "record": {
                    "series_id": 15180124327,
                    "title": "Na Honjaman Level Up &amp; More",
                    "url": "https://www.mangaupdates.com/series/6z1uqw7/solo-leveling",
                    "bayesian_rating": 8.47,
                    "rating_votes": 2333
                  },
                  "hit_title": "<em>Solo</em> Leveling&#039;s Story"
                }
              ]
            }
            """.trimIndent()

        val rating = MangaRating.parseMangaUpdatesSearchResponse("Solo Levelings Story", json)
        assertNotNull(rating)
        assertEquals("MangaUpdates", rating.provider)
        assertEquals(Track.proxyThumbnailUrl(TrackerManager.MANGA_UPDATES), rating.iconUrl)
        assertEquals("8.47", rating.displayScore)
        assertEquals(10, rating.maxScore)
        assertEquals(2333, rating.voteCount)
        assertEquals("https://www.mangaupdates.com/series/6z1uqw7/solo-leveling", rating.url)
        assertEquals("Na Honjaman Level Up & More", rating.matchedTitle)

        val exactAltJson =
            """
            {
              "results": [
                {
                  "record": {
                    "series_id": 333,
                    "title": "Jeonjijeok Dokja Sijeom",
                    "url": "https://www.mangaupdates.com/series/orv",
                    "bayesian_rating": 8.85,
                    "rating_votes": 900
                  },
                  "hit_title": "Omniscient Reader&#039;s Viewpoint"
                }
              ]
            }
            """.trimIndent()

        val altRating = MangaRating.parseMangaUpdatesSearchResponse("Omniscient Reader's Viewpoint", exactAltJson)
        assertNotNull(altRating)
        assertEquals("8.85", altRating.displayScore)
        assertEquals("Jeonjijeok Dokja Sijeom", altRating.matchedTitle)
        assertNull(MangaRating.parseMangaUpdatesSearchResponse("Completely Unrelated Title", json))
    }

    @Test
    fun `persistRating and getCachedRatingsByMangaIds roundtrip positive and negative entries`() {
        val (mangaIdA, mangaIdB) =
            transaction {
                val suffix = System.nanoTime()
                val a =
                    MangaTable
                        .insertAndGetId {
                            it[title] = "Rating Test A"
                            it[url] = "/rating-test-a-$suffix"
                            it[sourceReference] = 1L
                        }.value
                val b =
                    MangaTable
                        .insertAndGetId {
                            it[title] = "Rating Test B"
                            it[url] = "/rating-test-b-$suffix"
                            it[sourceReference] = 1L
                        }.value
                a to b
            }

        try {
            val sample =
                MangaRatingType(
                    provider = "MyAnimeList",
                    iconUrl = "/api/v1/tracker/1/icon",
                    score = 8.65,
                    maxScore = 10,
                    displayScore = "8.65",
                    voteCount = 12345,
                    url = "https://myanimelist.net/manga/1",
                    matchedTitle = "Rating Test A",
                )
            MangaRating.persistRating(mangaIdA, sample)
            MangaRating.persistRating(mangaIdB, null)

            val map = MangaRating.getCachedRatingsByMangaIds(listOf(mangaIdA, mangaIdB))
            val loadedA = map[mangaIdA]
            assertNotNull(loadedA)
            assertEquals("MyAnimeList", loadedA.provider)
            assertEquals("8.65", loadedA.displayScore)
            assertTrue(abs(loadedA.score - 8.65) < 0.001)
            assertTrue(abs(loadedA.normalizedScore - 86.5) < 0.001)
            assertEquals(12345, loadedA.voteCount)
            assertNull(map[mangaIdB])
        } finally {
            transaction {
                MangaTable.deleteWhere { MangaTable.id eq mangaIdA }
                MangaTable.deleteWhere { MangaTable.id eq mangaIdB }
            }
        }
    }
}
