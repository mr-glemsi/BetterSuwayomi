package suwayomi.tachidesk.manga.impl.track

import kotlinx.coroutines.runBlocking
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.jdbc.selectAll
import org.jetbrains.exposed.v1.jdbc.transactions.transaction
import org.jetbrains.exposed.v1.jdbc.update
import org.junit.jupiter.api.AfterEach
import suwayomi.tachidesk.manga.impl.track.tracker.model.TrackImpl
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
        clearTables(TrackRecordTable, MangaUserTable, MangaTable)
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
}
