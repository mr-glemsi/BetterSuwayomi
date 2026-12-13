package suwayomi.tachidesk.manga.impl.track

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.jdbc.batchInsert
import org.jetbrains.exposed.v1.jdbc.insert
import org.jetbrains.exposed.v1.jdbc.selectAll
import org.jetbrains.exposed.v1.jdbc.transactions.transaction
import org.jetbrains.exposed.v1.jdbc.update
import org.junit.jupiter.api.AfterEach
import suwayomi.tachidesk.global.model.table.GlobalMetaTable
import suwayomi.tachidesk.manga.impl.track.tracker.model.TrackImpl
import suwayomi.tachidesk.manga.impl.util.lang.EMPTY
import suwayomi.tachidesk.manga.model.table.ChapterTable
import suwayomi.tachidesk.manga.model.table.ChapterUserTable
import suwayomi.tachidesk.manga.model.table.MangaTable
import suwayomi.tachidesk.manga.model.table.MangaUserTable
import suwayomi.tachidesk.manga.model.table.TrackRecordTable
import suwayomi.tachidesk.test.ApplicationTest
import suwayomi.tachidesk.test.clearTables
import suwayomi.tachidesk.test.createLibraryManga
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class LibraryTrackerRefreshTest : ApplicationTest() {
    @AfterEach
    fun cleanup() {
        clearTables(
            ChapterUserTable,
            ChapterTable,
            TrackRecordTable,
            GlobalMetaTable,
            MangaUserTable,
            MangaTable,
        )
    }

    @Test
    fun `only updates unchanged records owned by the user and still in the library`() =
        runBlocking {
            val manga = createLibraryManga("Tracked")
            val track =
                TrackImpl().apply {
                    title = "Tracked"
                    manga_id = manga
                    tracker_id = 1
                }
            val id = Track.insertTrackRecord(1, track)
            assertEquals(listOf(id), TrackerRefresh.records(1))
            assertTrue(TrackerRefresh.records(2).isEmpty())
            assertFalse(TrackerRefresh.pull(2, id) { _, _ -> error("Wrong user") })
            assertTrue(TrackerRefresh.pull(1, id) { _, item -> item.apply { last_chapter_read = 4.0 } })
            val changed =
                TrackerRefresh.pull(1, id) { _, item ->
                    assertEquals(4.0, item.last_chapter_read)
                    transaction {
                        TrackRecordTable.update({ TrackRecordTable.id eq id }) { it[lastChapterRead] = 8.0 }
                    }
                    item
                }
            assertFalse(changed)
            transaction {
                assertEquals(8.0, TrackRecordTable.selectAll().single()[TrackRecordTable.lastChapterRead])
                MangaUserTable.update({ MangaUserTable.manga eq manga }) { it[inLibrary] = false }
            }
            assertTrue(TrackerRefresh.records(1).isEmpty())
        }

    @Test
    fun `marks unread chapters up to tracker progress only when enabled without touching history or higher chapters`() =
        runBlocking {
            val manga = createLibraryManga("Sync Chapters Manga")
            val numbers = listOf(-1.0f, 0.0f, 1.0f, 2.5f, 3.0f, 4.0f, 5.0f)
            val chapterIdsByNumber =
                transaction {
                    val inserted =
                        ChapterTable.batchInsert(numbers.withIndex()) { (idx, num) ->
                            this[ChapterTable.url] = "/ch/$idx"
                            this[ChapterTable.name] = "Chapter $num"
                            this[ChapterTable.chapter_number] = num
                            this[ChapterTable.sourceOrder] = idx + 1
                            this[ChapterTable.manga] = manga
                            this[ChapterTable.memo] = JsonObject.EMPTY
                        }
                    val map = numbers.zip(inserted.map { it[ChapterTable.id].value }).toMap()
                    ChapterUserTable.insert {
                        it[chapter] = map.getValue(2.5f)
                        it[user] = 1
                        it[isBookmarked] = true
                        it[isRead] = false
                    }
                    ChapterUserTable.insert {
                        it[chapter] = map.getValue(5.0f)
                        it[user] = 1
                        it[isRead] = true
                        it[lastReadAt] = 12345L
                    }
                    map
                }

            val trackId =
                Track.insertTrackRecord(
                    1,
                    TrackImpl().apply {
                        title = "Sync Chapters Manga"
                        manga_id = manga
                        tracker_id = 1
                    },
                )

            assertTrue(TrackerRefresh.pull(1, trackId) { _, item -> item.apply { last_chapter_read = 3.0 } })
            transaction {
                val userRows = ChapterUserTable.selectAll().where { ChapterUserTable.user eq 1 }.associateBy { it[ChapterUserTable.chapter].value }
                assertFalse(userRows[chapterIdsByNumber.getValue(1.0f)]?.get(ChapterUserTable.isRead) == true)
                assertFalse(userRows[chapterIdsByNumber.getValue(2.5f)]?.get(ChapterUserTable.isRead) == true)
                assertFalse(userRows[chapterIdsByNumber.getValue(3.0f)]?.get(ChapterUserTable.isRead) == true)
            }

            transaction {
                GlobalMetaTable.insert {
                    it[user] = 1
                    it[key] = Track.SYNC_CHAPTERS_FROM_TRACKER_META_KEY
                    it[value] = "true"
                }
            }

            assertTrue(TrackerRefresh.pull(1, trackId) { _, item -> item.apply { last_chapter_read = 3.0 } })
            transaction {
                val userRows = ChapterUserTable.selectAll().where { ChapterUserTable.user eq 1 }.associateBy { it[ChapterUserTable.chapter].value }
                for (readNum in listOf(1.0f, 2.5f, 3.0f)) {
                    val row = userRows.getValue(chapterIdsByNumber.getValue(readNum))
                    assertTrue(row[ChapterUserTable.isRead])
                    assertEquals(0L, row[ChapterUserTable.lastReadAt])
                }
                assertTrue(userRows.getValue(chapterIdsByNumber.getValue(2.5f))[ChapterUserTable.isBookmarked])

                for (unreadNum in listOf(-1.0f, 0.0f, 4.0f)) {
                    assertFalse(userRows[chapterIdsByNumber.getValue(unreadNum)]?.get(ChapterUserTable.isRead) == true)
                }

                val higherRow = userRows.getValue(chapterIdsByNumber.getValue(5.0f))
                assertTrue(higherRow[ChapterUserTable.isRead])
                assertEquals(12345L, higherRow[ChapterUserTable.lastReadAt])
            }
        }
}
