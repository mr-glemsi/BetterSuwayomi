package suwayomi.tachidesk.graphql

/*
 * Copyright (C) Contributors to the Suwayomi project
 *
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/. */

import org.jetbrains.exposed.v1.core.and
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.core.inList
import org.jetbrains.exposed.v1.jdbc.selectAll
import org.jetbrains.exposed.v1.jdbc.transactions.transaction
import org.jetbrains.exposed.v1.jdbc.update
import org.junit.jupiter.api.AfterEach
import suwayomi.tachidesk.graphql.mutations.ChapterMutation
import suwayomi.tachidesk.manga.model.table.ChapterTable
import suwayomi.tachidesk.manga.model.table.ChapterUserTable
import suwayomi.tachidesk.manga.model.table.MangaTable
import suwayomi.tachidesk.manga.model.table.MangaUserTable
import suwayomi.tachidesk.test.ApplicationTest
import suwayomi.tachidesk.test.clearTables
import suwayomi.tachidesk.test.createChapters
import suwayomi.tachidesk.test.createLibraryManga
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class ClearHistoryMutationTest : ApplicationTest() {
    @AfterEach
    internal fun tearDown() {
        clearTables(
            ChapterUserTable,
            ChapterTable,
            MangaUserTable,
            MangaTable,
        )
    }

    @Test
    fun `clearHistory respects empty selected and null chapterIds while preserving reading progress`() {
        val mangaId = createLibraryManga("History Manga")
        createChapters(mangaId, 3, read = true)

        val chapterIds =
            transaction {
                ChapterTable
                    .selectAll()
                    .where { ChapterTable.manga eq mangaId }
                    .orderBy(ChapterTable.sourceOrder)
                    .map { it[ChapterTable.id].value }
            }
        assertEquals(3, chapterIds.size)

        val ch1Id = chapterIds[0]
        val ch2Id = chapterIds[1]
        val ch3Id = chapterIds[2]

        transaction {
            ChapterUserTable.update({ ChapterUserTable.user eq 1 }) {
                it[lastReadAt] = 1_700_000_000L
                it[lastPageRead] = 5
            }
        }

        fun chapterRows() =
            ChapterUserTable
                .selectAll()
                .where { (ChapterUserTable.user eq 1) and (ChapterUserTable.chapter inList chapterIds) }

        val emptyResult =
            ChapterMutation().clearHistory(
                userId = 1,
                input = ChapterMutation.ClearHistoryInput(clientMutationId = "empty", chapterIds = emptyList()),
            )
        assertEquals("empty", emptyResult.clientMutationId)
        assertEquals(0, emptyResult.clearedCount)

        transaction {
            val rows = chapterRows().toList()
            assertEquals(3, rows.size)
            assertTrue(rows.all { it[ChapterUserTable.lastReadAt] == 1_700_000_000L })
        }

        val partialInput = ChapterMutation.ClearHistoryInput(chapterIds = listOf(ch1Id))
        val partialResult = ChapterMutation().clearHistory(userId = 1, input = partialInput)
        assertEquals(1, partialResult.clearedCount)

        transaction {
            val rowsByChapter = chapterRows().associateBy { it[ChapterUserTable.chapter].value }

            assertEquals(0L, rowsByChapter.getValue(ch1Id)[ChapterUserTable.lastReadAt])
            assertTrue(rowsByChapter.getValue(ch1Id)[ChapterUserTable.isRead])
            assertEquals(1_700_000_000L, rowsByChapter.getValue(ch2Id)[ChapterUserTable.lastReadAt])
            assertEquals(1_700_000_000L, rowsByChapter.getValue(ch3Id)[ChapterUserTable.lastReadAt])
        }

        assertEquals(0, ChapterMutation().clearHistory(userId = 1, input = partialInput).clearedCount)

        val fullResult = ChapterMutation().clearHistory(userId = 1, input = ChapterMutation.ClearHistoryInput(chapterIds = null))
        assertEquals(2, fullResult.clearedCount)

        transaction {
            val rows = chapterRows().toList()

            assertEquals(3, rows.size)
            assertTrue(rows.all { it[ChapterUserTable.lastReadAt] == 0L })
            assertTrue(rows.all { it[ChapterUserTable.isRead] })
            assertTrue(rows.all { it[ChapterUserTable.lastPageRead] == 5 })
        }
    }
}
