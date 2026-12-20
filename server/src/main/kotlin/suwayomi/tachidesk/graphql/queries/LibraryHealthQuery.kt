package suwayomi.tachidesk.graphql.queries

/*
 * Copyright (C) Contributors to the Suwayomi project
 *
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/. */

import com.expediagroup.graphql.generator.annotations.GraphQLIgnore
import suwayomi.tachidesk.graphql.directives.RequireAuth
import suwayomi.tachidesk.manga.impl.LibraryHealthService
import suwayomi.tachidesk.server.JavalinSetup.future
import java.util.concurrent.CompletableFuture

class LibraryHealthQuery {
    data class LibraryHealthMangaType(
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

    data class LibraryDuplicateGroupType(
        val normalizedTitle: String,
        val displayTitle: String,
        val mangas: List<LibraryHealthMangaType>,
    )

    data class LibraryHealthPayload(
        val totalLibraryCount: Int,
        val brokenSourceMangas: List<LibraryHealthMangaType>,
        val staleMangas: List<LibraryHealthMangaType>,
        val duplicateGroups: List<LibraryDuplicateGroupType>,
        val completedStillUpdatingCount: Int,
    )

    @RequireAuth
    fun libraryHealth(
        @GraphQLIgnore
        userId: Int,
        staleDays: Int? = 180,
    ): CompletableFuture<LibraryHealthPayload> =
        future {
            val report = LibraryHealthService.analyze(userId = userId, staleDays = staleDays ?: 180)
            fun LibraryHealthService.LibraryHealthManga.toGql() =
                LibraryHealthMangaType(
                    id = id,
                    title = title,
                    sourceId = sourceId,
                    sourceName = sourceName,
                    thumbnailUrl = thumbnailUrl,
                    status = status,
                    chapterCount = chapterCount,
                    unreadCount = unreadCount,
                    latestUploadDate = latestUploadDate,
                    chaptersLastFetchedAt = chaptersLastFetchedAt,
                    trackCount = trackCount,
                    reason = reason,
                )

            LibraryHealthPayload(
                totalLibraryCount = report.totalLibraryCount,
                brokenSourceMangas = report.brokenSourceMangas.map { it.toGql() },
                staleMangas = report.staleMangas.map { it.toGql() },
                duplicateGroups =
                    report.duplicateGroups.map { group ->
                        LibraryDuplicateGroupType(
                            normalizedTitle = group.normalizedTitle,
                            displayTitle = group.displayTitle,
                            mangas = group.mangas.map { it.toGql() },
                        )
                    },
                completedStillUpdatingCount = report.completedStillUpdatingCount,
            )
        }
}
