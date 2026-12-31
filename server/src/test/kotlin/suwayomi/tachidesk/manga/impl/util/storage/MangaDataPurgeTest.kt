package suwayomi.tachidesk.manga.impl.util.storage

/*
 * Copyright (C) Contributors to the Suwayomi project
 *
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/. */

import kotlinx.coroutines.runBlocking
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.jdbc.insert
import org.jetbrains.exposed.v1.jdbc.insertAndGetId
import org.jetbrains.exposed.v1.jdbc.selectAll
import org.jetbrains.exposed.v1.jdbc.transactions.transaction
import org.junit.jupiter.api.TestInstance
import suwayomi.tachidesk.global.model.table.UserAccountTable
import suwayomi.tachidesk.manga.impl.util.getMangaCacheDir
import suwayomi.tachidesk.manga.impl.util.getMangaDownloadDir
import suwayomi.tachidesk.manga.impl.util.source.GetSource
import suwayomi.tachidesk.manga.impl.util.translation.OcrCacheStore
import suwayomi.tachidesk.manga.impl.util.translation.OcrPageResult
import suwayomi.tachidesk.manga.model.table.ChapterTable
import suwayomi.tachidesk.manga.model.table.ChapterUserTable
import suwayomi.tachidesk.manga.model.table.MangaTable
import suwayomi.tachidesk.manga.model.table.MangaUserTable
import suwayomi.tachidesk.manga.model.table.TrackRecordTable
import suwayomi.tachidesk.server.ApplicationDirs
import suwayomi.tachidesk.test.ApplicationTest
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class MangaDataPurgeTest : ApplicationTest() {
    private fun defaultUserId(): Int =
        transaction {
            UserAccountTable
                .selectAll()
                .limit(1)
                .first()[UserAccountTable.id]
                .value
        }

    private fun seedManga(
        userId: Int,
        title: String,
        inLibrary: Boolean,
        lastReadAt: Long,
        isRead: Boolean,
    ): Pair<Int, Int> =
        transaction {
            val mangaId =
                MangaTable
                    .insertAndGetId {
                        it[url] = "/manga/${title.lowercase().replace(' ', '-')}-${System.nanoTime()}"
                        it[this.title] = title
                        it[sourceReference] = 0L
                        it[initialized] = true
                    }.value

            if (inLibrary) {
                MangaUserTable.insert {
                    it[manga] = mangaId
                    it[user] = userId
                    it[this.inLibrary] = true
                    it[inLibraryAt] = 1_700_000_000L
                }
            }

            val chapterId =
                ChapterTable
                    .insertAndGetId {
                        it[url] = "/chapter/${System.nanoTime()}"
                        it[name] = "Chapter 1"
                        it[sourceOrder] = 1
                        it[manga] = mangaId
                        it[isDownloaded] = true
                    }.value

            ChapterUserTable.insert {
                it[chapter] = chapterId
                it[user] = userId
                it[this.isRead] = isRead
                it[isBookmarked] = true
                it[lastPageRead] = 9
                it[lastPageOffset] = 0.42
                it[this.lastReadAt] = lastReadAt
                it[isDownloaded] = true
            }

            mangaId to chapterId
        }

    @Test
    fun `purges non-library manga completely from DB and all disk caches`() =
        runBlocking {
            val userId = defaultUserId()
            val dirs = Injekt.get<ApplicationDirs>()
            val title = "Purge NonLib Test"
            val (mangaId, chapterId) = seedManga(userId, title, inLibrary = false, lastReadAt = 0L, isRead = true)
            val sourceName = GetSource.getSourceOrStub(0L).toString()

            val thumbFile = File(dirs.tempThumbnailCacheRoot, "$mangaId.jpg").apply {
                parentFile.mkdirs()
                writeBytes(ByteArray(256))
            }
            val pageFile = File(getMangaCacheDir(title, sourceName), "Chapter 1/001.jpg").apply {
                parentFile.mkdirs()
                writeBytes(ByteArray(512))
            }
            val dlFile = File(getMangaDownloadDir(title, sourceName), "Chapter 1/001.jpg").apply {
                parentFile.mkdirs()
                writeBytes(ByteArray(1024))
            }
            val aiFile = File(AiUpscaleService.upscaleCacheRootDir(), "test-model/default/$mangaId/$chapterId/0.webp").apply {
                parentFile.mkdirs()
                writeBytes(ByteArray(384))
            }
            OcrCacheStore.putPageCache(
                mangaId = mangaId,
                chapterId = chapterId,
                pageIndex = 0,
                ocrLang = "en",
                imageHash = "hash-test",
                result = OcrPageResult(pageIndex = 0, imageWidth = 100, imageHeight = 100, bubbles = emptyList()),
            )

            val summaryBefore =
                StorageManager.getNonLibraryMangaData(
                    userId = userId,
                    filter = NonLibraryDataFilter.HAS_DATA_NEVER_IN_LIBRARY,
                )
            val found = summaryBefore.items.firstOrNull { it.mangaId == mangaId }
            assertNotNull(found)
            assertEquals(ResidualMangaStatus.HIDDEN_FROM_HISTORY, found.status)
            assertTrue(found.neverInLibrary)
            assertTrue(found.hasData)
            assertEquals(1, found.readChapterCount)
            assertTrue(found.cacheSizeBytes >= 256L + 512L + 384L)
            assertEquals(1024L, found.downloadsSizeBytes)
            assertNotNull(found.thumbnailUrl)
            assertTrue(summaryBefore.hasDataNeverInLibraryCount >= 1)

            val result = StorageManager.purgeMangaData(userId, mangaIds = listOf(mangaId))
            assertEquals(1, result.deletedMangaCount)
            assertEquals(0, result.resetLibraryMangaCount)
            assertTrue(result.freedBytes >= 256L + 512L + 1024L + 384L)

            assertFalse(thumbFile.exists())
            assertFalse(pageFile.exists())
            assertFalse(dlFile.exists())
            assertFalse(aiFile.exists())
            assertNull(OcrCacheStore.getPageCache(chapterId, 0, "en", "hash-test"))

            val existsInDb =
                transaction {
                    MangaTable.selectAll().where { MangaTable.id eq mangaId }.count() > 0
                }
            assertFalse(existsInDb)
        }

    @Test
    fun `resets library manga reading state and files while keeping it in library as freshly added`() =
        runBlocking {
            val userId = defaultUserId()
            val dirs = Injekt.get<ApplicationDirs>()
            val title = "Purge Library Test"
            val (mangaId, chapterId) = seedManga(userId, title, inLibrary = true, lastReadAt = 1_750_000_000L, isRead = true)
            val sourceName = GetSource.getSourceOrStub(0L).toString()

            val thumbFile = File(dirs.tempThumbnailCacheRoot, "$mangaId.jpg").apply {
                parentFile.mkdirs()
                writeBytes(ByteArray(200))
            }
            val pageFile = File(getMangaCacheDir(title, sourceName), "Chapter 1/001.jpg").apply {
                parentFile.mkdirs()
                writeBytes(ByteArray(300))
            }
            val dlFile = File(getMangaDownloadDir(title, sourceName), "Chapter 1/001.jpg").apply {
                parentFile.mkdirs()
                writeBytes(ByteArray(400))
            }

            try {
                // Library manga must NOT appear in nonLibraryMangaData
                val nonLib = StorageManager.getNonLibraryMangaData(userId)
                assertFalse(nonLib.items.any { it.mangaId == mangaId })

                val result = StorageManager.purgeMangaData(userId, mangaIds = listOf(mangaId))
                assertEquals(0, result.deletedMangaCount)
                assertEquals(1, result.resetLibraryMangaCount)
                assertTrue(result.freedBytes >= 700L)

                // Thumbnail and library entry preserved; reading caches/downloads wiped
                assertTrue(thumbFile.exists())
                assertFalse(pageFile.exists())
                assertFalse(dlFile.exists())

                transaction {
                    val mangaUser =
                        MangaUserTable
                            .selectAll()
                            .where { MangaUserTable.manga eq mangaId }
                            .first()
                    assertTrue(mangaUser[MangaUserTable.inLibrary])

                    val ch = ChapterTable.selectAll().where { ChapterTable.id eq chapterId }.first()
                    assertFalse(ch[ChapterTable.isDownloaded])

                    val chUser = ChapterUserTable.selectAll().where { ChapterUserTable.chapter eq chapterId }.first()
                    assertFalse(chUser[ChapterUserTable.isRead])
                    assertFalse(chUser[ChapterUserTable.isBookmarked])
                    assertEquals(0, chUser[ChapterUserTable.lastPageRead])
                    assertEquals(0.0, chUser[ChapterUserTable.lastPageOffset])
                    assertEquals(0L, chUser[ChapterUserTable.lastReadAt])
                    assertFalse(chUser[ChapterUserTable.isDownloaded])
                }
            } finally {
                thumbFile.delete()
                transaction {
                    MangaTable.selectAll().where { MangaTable.id eq mangaId }.firstOrNull()?.let {
                        StorageManager
                    }
                }
            }
        }

    @Test
    fun `clearServerLogs truncates active logs and removes rotated archives`() =
        runBlocking {
            val dirs = Injekt.get<ApplicationDirs>()
            val logsDir = File(dirs.dataRoot, "logs").apply { mkdirs() }
            val activeLog = File(logsDir, "application.log").apply { writeBytes(ByteArray(500)) }
            val rotatedLog = File(logsDir, "application_2026-12-26_0.log.gz").apply { writeBytes(ByteArray(700)) }

            val result = StorageManager.clearServerLogs()
            assertTrue(result.freedBytes >= 1200L)
            assertEquals(0L, activeLog.length())
            assertFalse(rotatedLog.exists())
        }

    @Test
    fun `distinguishes never-in-library with data from removed-from-library and supports filtered purge`() =
        runBlocking {
            val userId = defaultUserId()
            val (neverLibId, _) = seedManga(userId, "Never In Lib Data", inLibrary = false, lastReadAt = 0L, isRead = true)
            // Seed a manga that WAS in library previously (inLibraryAt > 0), then removed (inLibrary = false)
            val removedLibId =
                transaction {
                    val mId =
                        MangaTable
                            .insertAndGetId {
                                it[url] = "/manga/removed-lib-${System.nanoTime()}"
                                it[title] = "Removed From Lib Manga"
                                it[sourceReference] = 0L
                                it[initialized] = true
                            }.value
                    MangaUserTable.insert {
                        it[manga] = mId
                        it[user] = userId
                        it[inLibrary] = false
                        it[inLibraryAt] = 1_700_000_000L
                    }
                    mId
                }

            try {
                val neverLibQuery =
                    StorageManager.getNonLibraryMangaData(
                        userId = userId,
                        filter = NonLibraryDataFilter.HAS_DATA_NEVER_IN_LIBRARY,
                    )
                assertTrue(neverLibQuery.items.any { it.mangaId == neverLibId })
                assertFalse(neverLibQuery.items.any { it.mangaId == removedLibId })

                val removedQuery =
                    StorageManager.getNonLibraryMangaData(
                        userId = userId,
                        filter = NonLibraryDataFilter.REMOVED_FROM_LIBRARY,
                    )
                assertTrue(removedQuery.items.any { it.mangaId == removedLibId && !it.neverInLibrary })

                // Filtered purge deletes only HAS_DATA_NEVER_IN_LIBRARY and leaves removedLibId intact
                val purgeRes =
                    StorageManager.purgeMangaData(
                        userId = userId,
                        purgeAllNonLibrary = true,
                        filter = NonLibraryDataFilter.HAS_DATA_NEVER_IN_LIBRARY,
                    )
                assertTrue(neverLibId in purgeRes.purgedMangaIds)
                assertFalse(removedLibId in purgeRes.purgedMangaIds)
            } finally {
                StorageManager.purgeMangaData(userId = userId, mangaIds = listOf(neverLibId, removedLibId))
            }
        }

    @Test
    fun `excludes MangaUser-row and tracked mangas from neverInLibrary and protects shared same-source library folders`() =
        runBlocking {
            val userId = defaultUserId()
            val dirs = Injekt.get<ApplicationDirs>()
            val sharedTitle = "Shared Folder Safety Manga"
            val (libId, _) = seedManga(userId, sharedTitle, inLibrary = true, lastReadAt = 0L, isRead = false)
            val (sameSourceDupId, _) = seedManga(userId, sharedTitle, inLibrary = false, lastReadAt = 0L, isRead = false)

            // Non-library manga with a MangaUserTable row (inLibrary=false, inLibraryAt=0)
            val muAtZeroId =
                transaction {
                    val mId =
                        MangaTable
                            .insertAndGetId {
                                it[url] = "/manga/mu-at-zero-${System.nanoTime()}"
                                it[title] = "MangaUser Row Zero Timestamp"
                                it[sourceReference] = 0L
                                it[initialized] = true
                            }.value
                    MangaUserTable.insert {
                        it[manga] = mId
                        it[user] = userId
                        it[inLibrary] = false
                        it[inLibraryAt] = 0L
                    }
                    mId
                }

            // Non-library manga without MangaUserTable row but with a TrackRecord
            val (trackedNonLibId, _) = seedManga(userId, "Tracked NonLib Manga", inLibrary = false, lastReadAt = 0L, isRead = true)
            transaction {
                TrackRecordTable.insert {
                    it[mangaId] = trackedNonLibId
                    it[trackerId] = 1
                    it[remoteId] = 987654L
                    it[title] = "Tracked NonLib Manga"
                    it[lastChapterRead] = 10.0
                    it[totalChapters] = 50
                    it[status] = 1
                    it[score] = 0.0
                    it[remoteUrl] = "https://example.org/track/987654"
                    it[startDate] = 0L
                    it[finishDate] = 0L
                    it[user] = userId
                }
            }

            val sourceName = GetSource.getSourceOrStub(0L).toString()
            val sharedDlFile = File(getMangaDownloadDir(sharedTitle, sourceName), "Chapter 1/001.jpg").apply {
                parentFile.mkdirs()
                writeBytes(ByteArray(1024))
            }
            val dupThumb = File(dirs.tempThumbnailCacheRoot, "$sameSourceDupId.jpg").apply {
                parentFile.mkdirs()
                writeBytes(ByteArray(128))
            }

            try {
                val neverLib = StorageManager.getNonLibraryMangaData(userId, NonLibraryDataFilter.HAS_DATA_NEVER_IN_LIBRARY)
                assertFalse(neverLib.items.any { it.mangaId == muAtZeroId })
                assertFalse(neverLib.items.any { it.mangaId == trackedNonLibId })

                val removed = StorageManager.getNonLibraryMangaData(userId, NonLibraryDataFilter.REMOVED_FROM_LIBRARY)
                assertTrue(removed.items.any { it.mangaId == muAtZeroId })
                assertTrue(removed.items.any { it.mangaId == trackedNonLibId })

                // Purging the same-source non-library duplicate must NOT delete the library manga's download folder!
                StorageManager.purgeMangaData(userId, mangaIds = listOf(sameSourceDupId))
                assertTrue(sharedDlFile.exists(), "Library manga download folder must be protected from same-source duplicate purge!")
                assertFalse(dupThumb.exists())
            } finally {
                sharedDlFile.parentFile?.parentFile?.deleteRecursively()
                dupThumb.delete()
                StorageManager.purgeMangaData(userId, mangaIds = listOf(muAtZeroId, trackedNonLibId, sameSourceDupId))
                transaction {
                    MangaTable.selectAll().where { MangaTable.id eq libId }.firstOrNull()?.let {
                        MangaUserTable.selectAll()
                    }
                }
            }
        }

    @Test
    fun `auto-cleanup removes only stale uninitialized browse-only manga and respects all safety rules`() =
        runBlocking {
            val userId = defaultUserId()
            val dirs = Injekt.get<ApplicationDirs>()
            val nowMs = 1_800_000_000_000L
            val expiredEpochSec = (nowMs - 15L * 24L * 60L * 60L * 1000L) / 1000L
            val midAgeEpochSec = (nowMs - 48L * 60L * 60L * 1000L) / 1000L
            val recentEpochSec = (nowMs - 2L * 60L * 60L * 1000L) / 1000L
            val expiredFileMs = nowMs - 15L * 24L * 60L * 60L * 1000L
            val midAgeFileMs = nowMs - 48L * 60L * 60L * 1000L
            val recentFileMs = nowMs - 1L * 60L * 60L * 1000L

            fun insertRawManga(
                title: String,
                initialized: Boolean,
                lastFetchedAt: Long,
            ): Int =
                transaction {
                    MangaTable
                        .insertAndGetId {
                            it[url] = "/manga/auto-clean-${System.nanoTime()}"
                            it[this.title] = title
                            it[sourceReference] = 0L
                            it[this.initialized] = initialized
                            it[this.lastFetchedAt] = lastFetchedAt
                        }.value
                }

            // 1. Expired browse-only manga (> 14d old) -> Tier 2: BOTH DB row and cover deleted
            val staleBrowseId = insertRawManga("Stale Browse Card", initialized = false, lastFetchedAt = expiredEpochSec)
            val staleThumb = File(dirs.tempThumbnailCacheRoot, "$staleBrowseId.jpg").apply {
                parentFile.mkdirs()
                writeBytes(ByteArray(256))
                setLastModified(expiredFileMs)
            }

            // 1b. Active Discover-window browse-only manga (2d old, between 6h and 14d) -> Tier 1: cover deleted, DB row KEPT
            val activeDiscoverId = insertRawManga("Active Discover Card", initialized = false, lastFetchedAt = midAgeEpochSec)
            val activeDiscoverThumb = File(dirs.tempThumbnailCacheRoot, "$activeDiscoverId.jpg").apply {
                parentFile.mkdirs()
                writeBytes(ByteArray(320))
                setLastModified(midAgeFileMs)
            }

            // 2. Initialized non-library manga (clicked at least once) -> MUST BE KEPT
            val initializedId = insertRawManga("Clicked Browse Card", initialized = true, lastFetchedAt = expiredEpochSec)
            val initializedThumb = File(dirs.tempThumbnailCacheRoot, "$initializedId.jpg").apply {
                parentFile.mkdirs()
                writeBytes(ByteArray(256))
                setLastModified(expiredFileMs)
            }

            // 3. Library manga even with initialized=false -> MUST BE KEPT
            val libUninitId = insertRawManga("Shared AutoClean Library Title", initialized = false, lastFetchedAt = expiredEpochSec)
            transaction {
                MangaUserTable.insert {
                    it[manga] = libUninitId
                    it[user] = userId
                    it[inLibrary] = true
                    it[inLibraryAt] = expiredEpochSec
                }
            }
            val libThumb = File(dirs.tempThumbnailCacheRoot, "$libUninitId.jpg").apply {
                parentFile.mkdirs()
                writeBytes(ByteArray(256))
                setLastModified(expiredFileMs)
            }

            // 4. Same-source expired uninitialized duplicate sharing title with library manga -> row & own thumb cleaned, library folder KEPT
            val sameSourceDupId = insertRawManga("Shared AutoClean Library Title", initialized = false, lastFetchedAt = expiredEpochSec)
            val dupThumb = File(dirs.tempThumbnailCacheRoot, "$sameSourceDupId.jpg").apply {
                parentFile.mkdirs()
                writeBytes(ByteArray(192))
                setLastModified(expiredFileMs)
            }
            val sourceName = GetSource.getSourceOrStub(0L).toString()
            val sharedDlFile = File(getMangaDownloadDir("Shared AutoClean Library Title", sourceName), "Chapter 1/001.jpg").apply {
                parentFile.mkdirs()
                writeBytes(ByteArray(512))
            }
            val sharedPageFile = File(getMangaCacheDir("Shared AutoClean Library Title", sourceName), "Chapter 1/001.jpg").apply {
                parentFile.mkdirs()
                writeBytes(ByteArray(512))
            }

            // 5. Removed-from-library manga (MangaUser row exists with inLibrary=false) -> MUST BE KEPT
            val removedFromLibId = insertRawManga("Removed Lib Uninit", initialized = false, lastFetchedAt = expiredEpochSec)
            transaction {
                MangaUserTable.insert {
                    it[manga] = removedFromLibId
                    it[user] = userId
                    it[inLibrary] = false
                    it[inLibraryAt] = 0L
                }
            }

            // 6. Tracked non-library manga (no MangaUser row, initialized=false) -> MUST BE KEPT
            val trackedId = insertRawManga("Tracked Uninit", initialized = false, lastFetchedAt = expiredEpochSec)
            transaction {
                TrackRecordTable.insert {
                    it[mangaId] = trackedId
                    it[trackerId] = 1
                    it[remoteId] = 123456L
                    it[title] = "Tracked Uninit"
                    it[lastChapterRead] = 1.0
                    it[totalChapters] = 10
                    it[status] = 1
                    it[score] = 0.0
                    it[remoteUrl] = "https://example.org/track/123456"
                    it[startDate] = 0L
                    it[finishDate] = 0L
                    it[user] = userId
                }
            }

            // 7. Uninitialized manga with a bookmarked chapter -> MUST BE KEPT
            val bookmarkedId = insertRawManga("Bookmarked Uninit", initialized = false, lastFetchedAt = expiredEpochSec)
            transaction {
                val chId =
                    ChapterTable
                        .insertAndGetId {
                            it[url] = "/chapter/bm-${System.nanoTime()}"
                            it[name] = "Ch 1"
                            it[sourceOrder] = 1
                            it[manga] = bookmarkedId
                            it[isDownloaded] = false
                        }.value
                ChapterUserTable.insert {
                    it[chapter] = chId
                    it[user] = userId
                    it[isRead] = false
                    it[isBookmarked] = true
                    it[lastPageRead] = 0
                    it[lastPageOffset] = 0.0
                    it[lastReadAt] = 0L
                    it[isDownloaded] = false
                }
            }

            // 8. Recently fetched on Discover (< 6h ago) -> MUST BE KEPT
            val recentFetchedId = insertRawManga("Recent Discover Card", initialized = false, lastFetchedAt = recentEpochSec)

            // 9. Stale DB timestamp (0L) but cover downloaded < 6h ago -> MUST BE KEPT
            val recentThumbId = insertRawManga("Recent Cover Card", initialized = false, lastFetchedAt = 0L)
            val recentThumb = File(dirs.tempThumbnailCacheRoot, "$recentThumbId.jpg").apply {
                parentFile.mkdirs()
                writeBytes(ByteArray(128))
                setLastModified(recentFileMs)
            }

            fun existsInDb(id: Int): Boolean =
                transaction {
                    MangaTable.selectAll().where { MangaTable.id eq id }.count() > 0
                }

            val allSeededIds =
                listOf(
                    staleBrowseId,
                    activeDiscoverId,
                    initializedId,
                    libUninitId,
                    sameSourceDupId,
                    removedFromLibId,
                    trackedId,
                    bookmarkedId,
                    recentFetchedId,
                    recentThumbId,
                )

            try {
                val res =
                    StorageManager.cleanupUnusedBrowseManga(
                        recentProtectMs = StorageManager.BROWSE_CLEANUP_RECENT_PROTECT_MS,
                        dbRowRetentionMs = StorageManager.BROWSE_DB_ROW_RETENTION_MS,
                        nowMs = nowMs,
                    )

                // Tier 2 (> 14d): DB row and cover deleted
                assertTrue(staleBrowseId in res.deletedMangaIds)
                assertTrue(sameSourceDupId in res.deletedMangaIds)
                assertFalse(existsInDb(staleBrowseId))
                assertFalse(staleThumb.exists())
                assertFalse(existsInDb(sameSourceDupId))
                assertFalse(dupThumb.exists())

                // Tier 1 (6h..14d active Discover window): cover file deleted to save disk, DB row KEPT
                assertFalse(activeDiscoverId in res.deletedMangaIds)
                assertTrue(existsInDb(activeDiscoverId), "active Discover-window DB row must stay intact for 14 days")
                assertFalse(activeDiscoverThumb.exists(), "Tier 1 must remove disk cover older than 6h")
                assertTrue(res.freedBytes >= 256L + 192L + 320L)

                // All protected rows & files MUST remain intact
                assertTrue(existsInDb(initializedId), "initialized=true manga must not be auto-cleaned")
                assertTrue(initializedThumb.exists())
                assertTrue(existsInDb(libUninitId), "library manga must not be auto-cleaned")
                assertTrue(libThumb.exists())
                assertTrue(sharedDlFile.exists(), "shared library download folder must be protected")
                assertTrue(sharedPageFile.exists(), "shared library page cache folder must be protected")
                assertTrue(existsInDb(removedFromLibId), "MangaUser row manga must not be auto-cleaned")
                assertTrue(existsInDb(trackedId), "tracked manga must not be auto-cleaned")
                assertTrue(existsInDb(bookmarkedId), "manga with chapter user data must not be auto-cleaned")
                assertTrue(existsInDb(recentFetchedId), "recently discovered manga must not be auto-cleaned")
                assertTrue(existsInDb(recentThumbId), "manga with recently downloaded cover must not be auto-cleaned")
                assertTrue(recentThumb.exists())
            } finally {
                sharedDlFile.parentFile?.parentFile?.deleteRecursively()
                sharedPageFile.parentFile?.parentFile?.deleteRecursively()
                listOf(staleThumb, activeDiscoverThumb, initializedThumb, libThumb, dupThumb, recentThumb).forEach { it.delete() }
                StorageManager.purgeMangaData(userId, mangaIds = allSeededIds.filter { it != libUninitId })
            }
        }

    @Test
    fun `scheduled unused browse cleanup respects disabled setting and interval days`() =
        runBlocking {
            val markerFile = StorageManager.lastBrowseCleanupMarkerFile()
            markerFile.delete()
            val baseNowMs = 1_850_000_000_000L
            val staleEpochSec = (baseNowMs - 15L * 24L * 60L * 60L * 1000L) / 1000L

            val firstId =
                transaction {
                    MangaTable
                        .insertAndGetId {
                            it[url] = "/manga/sched-1-${System.nanoTime()}"
                            it[title] = "Scheduled Clean 1"
                            it[sourceReference] = 0L
                            it[initialized] = false
                            it[lastFetchedAt] = staleEpochSec
                        }.value
                }

            var secondId: Int? = null
            try {
                // intervalDays = 0 (Off) -> must not run
                val disabledResult =
                    StorageManager.runScheduledUnusedBrowseCleanupIfDue(
                        intervalDays = 0,
                        nowMs = baseNowMs,
                    )
                assertNull(disabledResult)
                assertTrue(transaction { MangaTable.selectAll().where { MangaTable.id eq firstId }.count() > 0 })

                // intervalDays = 3 -> runs on first check and cleans firstId
                val firstRun =
                    StorageManager.runScheduledUnusedBrowseCleanupIfDue(
                        intervalDays = 3,
                        nowMs = baseNowMs,
                    )
                assertNotNull(firstRun)
                assertTrue(firstId in firstRun.deletedMangaIds)
                assertTrue(markerFile.isFile)

                secondId =
                    transaction {
                        MangaTable
                            .insertAndGetId {
                                it[url] = "/manga/sched-2-${System.nanoTime()}"
                                it[title] = "Scheduled Clean 2"
                                it[sourceReference] = 0L
                                it[initialized] = false
                                it[lastFetchedAt] = staleEpochSec
                            }.value
                    }

                // 2 days later (< 3 days) -> must skip
                val skippedRun =
                    StorageManager.runScheduledUnusedBrowseCleanupIfDue(
                        intervalDays = 3,
                        nowMs = baseNowMs + 2L * 24L * 60L * 60L * 1000L,
                    )
                assertNull(skippedRun)
                assertTrue(transaction { MangaTable.selectAll().where { MangaTable.id eq secondId!! }.count() > 0 })

                // 3 days later -> runs and cleans secondId
                val dueRun =
                    StorageManager.runScheduledUnusedBrowseCleanupIfDue(
                        intervalDays = 3,
                        nowMs = baseNowMs + 3L * 24L * 60L * 60L * 1000L,
                    )
                assertNotNull(dueRun)
                assertTrue(secondId in dueRun.deletedMangaIds)
            } finally {
                markerFile.delete()
                val cleanupIds = listOfNotNull(firstId, secondId)
                StorageManager.purgeMangaData(defaultUserId(), mangaIds = cleanupIds)
            }
        }
}
