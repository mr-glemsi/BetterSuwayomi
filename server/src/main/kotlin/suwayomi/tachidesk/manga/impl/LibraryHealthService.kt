package suwayomi.tachidesk.manga.impl

/*
 * Copyright (C) Contributors to the Suwayomi project
 *
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/. */

import eu.kanade.tachiyomi.source.local.LocalSource
import eu.kanade.tachiyomi.source.model.UpdateStrategy
import org.jetbrains.exposed.v1.core.and
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.core.inList
import org.jetbrains.exposed.v1.jdbc.select
import org.jetbrains.exposed.v1.jdbc.transactions.transaction
import suwayomi.tachidesk.manga.impl.MangaList.proxyThumbnailUrl
import suwayomi.tachidesk.manga.impl.util.source.GetSource.getSourceOrNull
import suwayomi.tachidesk.manga.model.table.ChapterTable
import suwayomi.tachidesk.manga.model.table.ChapterUserTable
import suwayomi.tachidesk.manga.model.table.MangaStatus
import suwayomi.tachidesk.manga.model.table.MangaTable
import suwayomi.tachidesk.manga.model.table.MangaUserTable
import suwayomi.tachidesk.manga.model.table.SourceTable
import suwayomi.tachidesk.manga.model.table.TrackRecordTable
import suwayomi.tachidesk.manga.model.table.getWithUserData
import java.text.Normalizer

object LibraryHealthService {
    data class LibraryHealthManga(
        val id: Int,
        val title: String,
        val sourceId: String,
        val sourceName: String?,
        val thumbnailUrl: String,
        val status: String,
        val chapterCount: Int,
        val unreadCount: Int,
        val latestUploadDate: Long,
        val chaptersLastFetchedAt: Long,
        val trackCount: Int,
        val reason: String,
    )

    data class LibraryDuplicateGroup(
        val normalizedTitle: String,
        val displayTitle: String,
        val mangas: List<LibraryHealthManga>,
    )

    data class LibraryHealthReport(
        val totalLibraryCount: Int,
        val brokenSourceMangas: List<LibraryHealthManga>,
        val staleMangas: List<LibraryHealthManga>,
        val duplicateGroups: List<LibraryDuplicateGroup>,
        val completedStillUpdatingCount: Int,
    )

    private val bracketNoiseRegex = Regex("""\s*[\(\[\{][^\)\]\}]*[\)\]\}]\s*""")
    private val apostropheRegex = Regex("""['’`]""")
    private val nonAlnumRegex = Regex("""[^\p{L}\p{N}]+""")
    private val leadingArticleRegex = Regex("""^(the|a|an)\s+""")

    internal fun normalizeTitleForGrouping(raw: String): String {
        val stripped = apostropheRegex.replace(bracketNoiseRegex.replace(raw, " "), "")
        val decomposed = Normalizer.normalize(stripped, Normalizer.Form.NFKD)
        val collapsed =
            nonAlnumRegex
                .replace(decomposed.lowercase(), " ")
                .trim()
                .replace(Regex("""\s+"""), " ")
        return leadingArticleRegex.replace(collapsed, "").trim()
    }

    private data class RawLibraryRow(
        val id: Int,
        val title: String,
        val sourceIdLong: Long,
        val status: Int,
        val chaptersLastFetchedAt: Long,
        val updateStrategy: String,
    )

    private data class LibraryDbSnapshot(
        val rows: List<RawLibraryRow>,
        val sourceNamesFromDb: Map<Long, String>,
        val chapterCounts: Map<Int, Int>,
        val unreadCounts: Map<Int, Int>,
        val latestUploadDates: Map<Int, Long>,
        val trackCounts: Map<Int, Int>,
    )

    suspend fun analyze(
        userId: Int,
        staleDays: Int = 180,
        nowMs: Long = System.currentTimeMillis(),
    ): LibraryHealthReport {
        val safeStaleDays = staleDays.coerceIn(7, 3650)
        val staleThresholdMs = nowMs - safeStaleDays.toLong() * 24L * 60L * 60L * 1000L

        val snapshot =
            transaction {
                val libraryRows =
                    (MangaTable innerJoin MangaUserTable)
                        .select(
                            MangaTable.id,
                            MangaTable.title,
                            MangaTable.sourceReference,
                            MangaTable.status,
                            MangaTable.chaptersLastFetchedAt,
                            MangaTable.updateStrategy,
                        ).where { (MangaUserTable.user eq userId) and (MangaUserTable.inLibrary eq true) }
                        .map {
                            RawLibraryRow(
                                id = it[MangaTable.id].value,
                                title = it[MangaTable.title],
                                sourceIdLong = it[MangaTable.sourceReference],
                                status = it[MangaTable.status],
                                chaptersLastFetchedAt = it[MangaTable.chaptersLastFetchedAt],
                                updateStrategy = it[MangaTable.updateStrategy],
                            )
                        }

                if (libraryRows.isEmpty()) {
                    return@transaction LibraryDbSnapshot(
                        rows = emptyList(),
                        sourceNamesFromDb = emptyMap(),
                        chapterCounts = emptyMap(),
                        unreadCounts = emptyMap(),
                        latestUploadDates = emptyMap(),
                        trackCounts = emptyMap(),
                    )
                }

                val mangaIds = libraryRows.map { it.id }
                val sourceIds = libraryRows.map { it.sourceIdLong }.distinct()

                val sourceNamesFromDb =
                    SourceTable
                        .select(SourceTable.id, SourceTable.name)
                        .where { SourceTable.id inList sourceIds }
                        .associate { it[SourceTable.id].value to it[SourceTable.name] }

                val chapterCounts = HashMap<Int, Int>()
                val unreadCounts = HashMap<Int, Int>()
                val latestUploadDates = HashMap<Int, Long>()

                ChapterTable
                    .getWithUserData(userId)
                    .select(
                        ChapterTable.manga,
                        ChapterTable.date_upload,
                        ChapterUserTable.isRead,
                    ).where { ChapterTable.manga inList mangaIds }
                    .forEach { row ->
                        val mangaId = row[ChapterTable.manga].value
                        chapterCounts[mangaId] = (chapterCounts[mangaId] ?: 0) + 1
                        val isRead = row.getOrNull(ChapterUserTable.isRead) == true
                        if (!isRead) {
                            unreadCounts[mangaId] = (unreadCounts[mangaId] ?: 0) + 1
                        }
                        val uploadDate = row[ChapterTable.date_upload]
                        val currentMax = latestUploadDates[mangaId] ?: 0L
                        if (uploadDate > currentMax) {
                            latestUploadDates[mangaId] = uploadDate
                        }
                    }

                val trackCounts = HashMap<Int, Int>()
                TrackRecordTable
                    .select(TrackRecordTable.mangaId)
                    .where { (TrackRecordTable.user eq userId) and (TrackRecordTable.mangaId inList mangaIds) }
                    .forEach { row ->
                        val mangaId = row[TrackRecordTable.mangaId].value
                        trackCounts[mangaId] = (trackCounts[mangaId] ?: 0) + 1
                    }

                LibraryDbSnapshot(
                    rows = libraryRows,
                    sourceNamesFromDb = sourceNamesFromDb,
                    chapterCounts = chapterCounts,
                    unreadCounts = unreadCounts,
                    latestUploadDates = latestUploadDates,
                    trackCounts = trackCounts,
                )
            }

        if (snapshot.rows.isEmpty()) {
            return LibraryHealthReport(
                totalLibraryCount = 0,
                brokenSourceMangas = emptyList(),
                staleMangas = emptyList(),
                duplicateGroups = emptyList(),
                completedStillUpdatingCount = 0,
            )
        }

        val distinctSourceIds = snapshot.rows.map { it.sourceIdLong }.distinct()
        val liveSourceNames = HashMap<Long, String?>()
        for (sourceId in distinctSourceIds) {
            if (sourceId == LocalSource.ID) {
                liveSourceNames[sourceId] = "Local source"
            } else {
                liveSourceNames[sourceId] = runCatching { getSourceOrNull(sourceId)?.name }.getOrNull()
            }
        }

        val brokenSourceMangas = mutableListOf<LibraryHealthManga>()
        val staleMangas = mutableListOf<LibraryHealthManga>()
        val groupedByTitle = LinkedHashMap<String, MutableList<LibraryHealthManga>>()
        var completedStillUpdatingCount = 0

        for (row in snapshot.rows) {
            val mangaId = row.id
            val title = row.title
            val sourceIdLong = row.sourceIdLong
            val statusEnum = MangaStatus.valueOf(row.status)
            val chaptersLastFetchedAt = row.chaptersLastFetchedAt
            val updateStrategy =
                runCatching { UpdateStrategy.valueOf(row.updateStrategy) }.getOrDefault(UpdateStrategy.ALWAYS_UPDATE)

            val liveName = liveSourceNames[sourceIdLong]
            val isSourceAvailable = sourceIdLong == LocalSource.ID || liveName != null
            val sourceName = liveName ?: snapshot.sourceNamesFromDb[sourceIdLong]

            val chapterCount = snapshot.chapterCounts[mangaId] ?: 0
            val unreadCount = snapshot.unreadCounts[mangaId] ?: 0
            val latestUpload = snapshot.latestUploadDates[mangaId] ?: 0L
            val trackCount = snapshot.trackCounts[mangaId] ?: 0

            fun toItem(reason: String) =
                LibraryHealthManga(
                    id = mangaId,
                    title = title,
                    sourceId = sourceIdLong.toString(),
                    sourceName = sourceName,
                    thumbnailUrl = proxyThumbnailUrl(mangaId),
                    status = statusEnum.name,
                    chapterCount = chapterCount,
                    unreadCount = unreadCount,
                    latestUploadDate = latestUpload,
                    chaptersLastFetchedAt = chaptersLastFetchedAt,
                    trackCount = trackCount,
                    reason = reason,
                )

            if (!isSourceAvailable) {
                brokenSourceMangas.add(toItem("MISSING_SOURCE"))
            } else {
                val isEnded =
                    statusEnum == MangaStatus.COMPLETED ||
                        statusEnum == MangaStatus.CANCELLED ||
                        statusEnum == MangaStatus.PUBLISHING_FINISHED

                if (statusEnum == MangaStatus.COMPLETED && updateStrategy == UpdateStrategy.ALWAYS_UPDATE) {
                    completedStillUpdatingCount += 1
                }

                if (chapterCount == 0) {
                    staleMangas.add(toItem("NO_CHAPTERS"))
                } else if (!isEnded && latestUpload > 0L && latestUpload < staleThresholdMs) {
                    staleMangas.add(toItem("STALE_UPDATES"))
                }
            }

            val normTitle = normalizeTitleForGrouping(title)
            if (normTitle.length >= 2) {
                groupedByTitle.getOrPut(normTitle) { mutableListOf() }.add(toItem("DUPLICATE"))
            }
        }

        val duplicateGroups =
            groupedByTitle
                .filter { it.value.size > 1 }
                .map { (normTitle, items) ->
                    val sorted = items.sortedByDescending { it.chapterCount }
                    LibraryDuplicateGroup(
                        normalizedTitle = normTitle,
                        displayTitle = sorted.first().title,
                        mangas = sorted,
                    )
                }.sortedBy { it.displayTitle.lowercase() }

        return LibraryHealthReport(
            totalLibraryCount = snapshot.rows.size,
            brokenSourceMangas = brokenSourceMangas.sortedBy { it.title.lowercase() },
            staleMangas =
                staleMangas.sortedWith(
                    compareBy<LibraryHealthManga> { it.chapterCount != 0 }
                        .thenBy { it.latestUploadDate }
                        .thenBy { it.title.lowercase() },
                ),
            duplicateGroups = duplicateGroups,
            completedStillUpdatingCount = completedStillUpdatingCount,
        )
    }
}
