package suwayomi.tachidesk.manga.impl.track

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import suwayomi.tachidesk.manga.impl.track.tracker.TrackerManager
import suwayomi.tachidesk.manga.impl.track.tracker.anilist.Anilist
import suwayomi.tachidesk.manga.impl.track.tracker.anilist.dto.ALFuzzyDate
import suwayomi.tachidesk.manga.impl.track.tracker.anilist.dto.ALUserMangaListCover
import suwayomi.tachidesk.manga.impl.track.tracker.anilist.dto.ALUserMangaListEntry
import suwayomi.tachidesk.manga.impl.track.tracker.anilist.dto.ALUserMangaListMedia
import suwayomi.tachidesk.manga.impl.track.tracker.anilist.dto.ALUserMangaListTitle
import suwayomi.tachidesk.manga.impl.track.tracker.kitsu.Kitsu
import suwayomi.tachidesk.manga.impl.track.tracker.kitsu.dto.parseKitsuUserMangaListPage
import suwayomi.tachidesk.manga.impl.track.tracker.mangaupdates.MangaUpdates
import suwayomi.tachidesk.manga.impl.track.tracker.mangaupdates.dto.MUUserListSearchResponse
import suwayomi.tachidesk.manga.impl.track.tracker.model.normalizeUserScore
import suwayomi.tachidesk.manga.impl.track.tracker.myanimelist.MyAnimeList
import suwayomi.tachidesk.manga.impl.track.tracker.myanimelist.dto.MALGenre
import suwayomi.tachidesk.manga.impl.track.tracker.myanimelist.dto.MALUserMangaListItem
import suwayomi.tachidesk.manga.impl.track.tracker.myanimelist.dto.MALUserMangaListNode
import suwayomi.tachidesk.manga.impl.track.tracker.myanimelist.dto.MALUserMangaListPicture
import suwayomi.tachidesk.manga.impl.track.tracker.myanimelist.dto.MALUserMangaListStatus

class TrackerUserListServiceTest {
    private val json = Json { ignoreUnknownKeys = true }

    @Test
    fun `normalizeUserScore handles all supported trackers`() {
        assertNull(normalizeUserScore(TrackerManager.ANILIST, 0.0))
        assertNull(normalizeUserScore(TrackerManager.MYANIMELIST, -1.0))
        assertEquals(8.5, normalizeUserScore(TrackerManager.ANILIST, 85.0))
        assertEquals(10.0, normalizeUserScore(TrackerManager.ANILIST, 120.0))
        assertEquals(9.0, normalizeUserScore(TrackerManager.MYANIMELIST, 9.0))
        assertEquals(7.5, normalizeUserScore(TrackerManager.KITSU, 7.5))
        assertEquals(6.2, normalizeUserScore(TrackerManager.MANGA_UPDATES, 6.2))
    }

    @Test
    fun `anilist mapping classifies format status dates and filters novels`() {
        val manhwa =
            ALUserMangaListEntry(
                id = 101L,
                status = "REPEATING",
                scoreRaw = 85,
                progress = 120,
                private = true,
                updatedAt = 1_700_000_000L,
                startedAt = ALFuzzyDate(2024, 1, 15),
                completedAt = ALFuzzyDate(null, null, null),
                media =
                    ALUserMangaListMedia(
                        id = 202L,
                        title = ALUserMangaListTitle("Solo Test"),
                        coverImage = ALUserMangaListCover("https://img.example/cover.jpg"),
                        format = "MANGA",
                        countryOfOrigin = "KR",
                        status = "RELEASING",
                        chapters = 200,
                        averageScore = 88,
                        genres = listOf("Action", "Fantasy"),
                        siteUrl = "https://anilist.co/manga/202",
                    ),
            ).toTrackerUserListEntry { "${it.toInt()}" }

        requireNotNull(manhwa)
        assertEquals(Anilist.REREADING, manhwa.status)
        assertEquals("manhwa", manhwa.format)
        assertEquals("ongoing", manhwa.publishingStatus)
        assertEquals(8.5, manhwa.normalizedUserScore)
        assertEquals(8.8, manhwa.communityScore)
        assertEquals(1_700_000_000_000L, manhwa.updatedAt)
        assertTrue(manhwa.startDate > 0L)
        assertEquals(0L, manhwa.finishDate)
        assertTrue(manhwa.private)

        val manhua =
            ALUserMangaListEntry(
                id = 1L,
                status = "PAUSED",
                media = ALUserMangaListMedia(id = 2L, format = "MANGA", countryOfOrigin = "CN", status = "HIATUS"),
            ).toTrackerUserListEntry { "0" }
        assertEquals("manhua", manhua?.format)
        assertEquals("hiatus", manhua?.publishingStatus)
        assertEquals(Anilist.ON_HOLD, manhua?.status)

        val oneShot =
            ALUserMangaListEntry(
                id = 1L,
                status = "COMPLETED",
                media = ALUserMangaListMedia(id = 3L, format = "ONE_SHOT", countryOfOrigin = "KR", status = "FINISHED"),
            ).toTrackerUserListEntry { "0" }
        assertEquals("one_shot", oneShot?.format)
        assertEquals("completed", oneShot?.publishingStatus)

        val novel =
            ALUserMangaListEntry(
                id = 1L,
                status = "CURRENT",
                media = ALUserMangaListMedia(id = 4L, format = "NOVEL", countryOfOrigin = "JP"),
            ).toTrackerUserListEntry { "0" }
        assertNull(novel)
    }

    @Test
    fun `mal mapping handles rereading genres media type and filters novels`() {
        val item =
            MALUserMangaListItem(
                node =
                    MALUserMangaListNode(
                        id = 55L,
                        title = "Berserk Test",
                        mainPicture = MALUserMangaListPicture(medium = "m.jpg", large = "l.jpg"),
                        numChapters = 375,
                        mean = 9.47,
                        mediaType = "manga",
                        status = "currently_publishing",
                        genres = listOf(MALGenre(1, "Action"), MALGenre(2, "Seinen")),
                    ),
                listStatus =
                    MALUserMangaListStatus(
                        status = "reading",
                        score = 10,
                        numChaptersRead = 300.0,
                        isRereading = true,
                        updatedAt = "2024-06-01T12:00:00+00:00",
                        startDate = "2022-01-02",
                        finishDate = null,
                    ),
            ).toTrackerUserListEntry()

        requireNotNull(item)
        assertEquals(MyAnimeList.REREADING, item.status)
        assertEquals("ongoing", item.publishingStatus)
        assertEquals("manga", item.format)
        assertEquals(10.0, item.normalizedUserScore)
        assertEquals("10", item.displayScore)
        assertEquals(9.47, item.communityScore)
        assertEquals(listOf("Action", "Seinen"), item.genres)
        assertTrue(item.updatedAt > 0L)
        assertTrue(item.startDate > 0L)

        val novel =
            MALUserMangaListItem(
                node = MALUserMangaListNode(id = 56L, title = "LN", mediaType = "light_novel"),
            ).toTrackerUserListEntry()
        assertNull(novel)
    }

    @Test
    fun `kitsu mapping joins included manga and categories and filters novels`() {
        val payload =
            """
            {
              "data": [
                {
                  "id": "900",
                  "type": "libraryEntries",
                  "attributes": {
                    "status": "current",
                    "ratingTwenty": 17,
                    "progress": 42,
                    "private": false,
                    "updatedAt": "2025-01-01T00:00:00.000Z"
                  },
                  "relationships": {
                    "manga": { "data": { "type": "manga", "id": "123" } }
                  }
                },
                {
                  "id": "901",
                  "type": "libraryEntries",
                  "attributes": { "status": "completed", "progress": 1 },
                  "relationships": {
                    "manga": { "data": { "type": "manga", "id": "124" } }
                  }
                }
              ],
              "included": [
                {
                  "id": "123",
                  "type": "manga",
                  "attributes": {
                    "canonicalTitle": "Tower Test",
                    "subtype": "manhwa",
                    "status": "current",
                    "chapterCount": 500,
                    "averageRating": "82.5",
                    "posterImage": { "large": "https://kitsu.example/123.jpg" }
                  },
                  "relationships": {
                    "categories": { "data": [{ "type": "categories", "id": "c1" }, { "type": "categories", "id": "c2" }] }
                  }
                },
                {
                  "id": "124",
                  "type": "manga",
                  "attributes": {
                    "canonicalTitle": "Novel Skip",
                    "subtype": "novel",
                    "status": "finished"
                  }
                },
                { "id": "c1", "type": "categories", "attributes": { "title": "Adventure" } },
                { "id": "c2", "type": "categories", "attributes": { "title": "Fantasy" } }
              ],
              "links": { "next": "https://kitsu.app/api/edge/library-entries?page[offset]=500" }
            }
            """.trimIndent()

        val root = json.parseToJsonElement(payload).jsonObject
        val (entries, nextUrl) = parseKitsuUserMangaListPage(root)

        assertEquals(1, entries.size)
        assertEquals("https://kitsu.app/api/edge/library-entries?page[offset]=500", nextUrl)
        val entry = entries.first()
        assertEquals(900L, entry.libraryId)
        assertEquals(123L, entry.remoteId)
        assertEquals(Kitsu.READING, entry.status)
        assertEquals("manhwa", entry.format)
        assertEquals("ongoing", entry.publishingStatus)
        assertEquals(8.5, entry.score)
        assertEquals(8.5, entry.normalizedUserScore)
        assertEquals(8.25, entry.communityScore)
        assertEquals(listOf("Adventure", "Fantasy"), entry.genres)
    }

    @Test
    fun `mangaupdates mapping parses defensively and excludes novels`() {
        val payload =
            """
            {
              "total_hits": 2,
              "page": 1,
              "per_page": 100,
              "results": [
                {
                  "record": {
                    "series": { "id": 777, "title": "MU &amp; Test", "url": "https://www.mangaupdates.com/series/777" },
                    "list_id": 0,
                    "status": { "chapter": 12 },
                    "time_added": { "timestamp": 1700000000 }
                  },
                  "metadata": {
                    "series": {
                      "type": "Manhwa",
                      "bayesian_rating": 8.1,
                      "latest_chapter": 40,
                      "image": { "url": { "original": "https://mu.example/777.jpg" } },
                      "genres": [{ "genre": "Action" }]
                    }
                  }
                },
                {
                  "record": {
                    "series": { "id": 778, "title": "MU Novel" },
                    "list_id": 0
                  },
                  "metadata": { "series": { "type": "Novel" } }
                }
              ]
            }
            """.trimIndent()

        val parsed = json.decodeFromString<MUUserListSearchResponse>(payload)
        val entries = parsed.results.mapNotNull { it.toTrackerUserListEntry(MangaUpdates.READING_LIST) }
        assertEquals(1, entries.size)
        val entry = entries.first()
        assertEquals(777L, entry.remoteId)
        assertEquals("MU & Test", entry.title)
        assertEquals("manhwa", entry.format)
        assertEquals(12.0, entry.lastChapterRead)
        assertEquals(40, entry.totalChapters)
        assertEquals(8.1, entry.communityScore)
        assertEquals("-", entry.displayScore)
        assertNull(entry.normalizedUserScore)
        assertEquals(listOf("Action"), entry.genres)
        assertEquals(1_700_000_000_000L, entry.updatedAt)
    }

    @Test
    fun `anilist point 3 zero fallback helper works`() {
        assertTrue(TrackerUserListService.isKnownAnilistZeroPoint3(TrackerManager.ANILIST, "0", listOf("-", "😦", "😐", "😊")))
    }
}
