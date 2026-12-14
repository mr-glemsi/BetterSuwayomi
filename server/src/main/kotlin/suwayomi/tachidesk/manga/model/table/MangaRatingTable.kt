package suwayomi.tachidesk.manga.model.table

/*
 * Copyright (C) Contributors to the Suwayomi project
 *
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/. */

import org.jetbrains.exposed.v1.core.ReferenceOption
import org.jetbrains.exposed.v1.core.ResultRow
import org.jetbrains.exposed.v1.core.Table
import suwayomi.tachidesk.graphql.queries.MangaRatingType
import suwayomi.tachidesk.manga.model.table.columns.truncatingVarchar

object MangaRatingTable : Table("MANGARATING") {
    val manga = reference("manga", MangaTable, onDelete = ReferenceOption.CASCADE)
    val provider = truncatingVarchar("provider", 64).nullable()
    val iconUrl = truncatingVarchar("icon_url", 256).nullable()
    val score = double("score").nullable()
    val maxScore = integer("max_score").nullable()
    val normalizedScore = double("normalized_score").nullable()
    val displayScore = truncatingVarchar("display_score", 32).nullable()
    val voteCount = integer("vote_count").nullable()
    val url = truncatingVarchar("url", 1024).nullable()
    val matchedTitle = truncatingVarchar("matched_title", 512).nullable()
    val fetchedAt = long("fetched_at")

    override val primaryKey = PrimaryKey(manga)

    init {
        index("mangarating_normalized_score", false, normalizedScore)
    }
}

fun ResultRow.toMangaRatingTypeOrNull(): MangaRatingType? {
    val provider = this[MangaRatingTable.provider] ?: return null
    val iconUrl = this[MangaRatingTable.iconUrl] ?: return null
    val score = this[MangaRatingTable.score] ?: return null
    val maxScore = this[MangaRatingTable.maxScore] ?: return null
    val displayScore = this[MangaRatingTable.displayScore] ?: return null
    val normalizedScore =
        this[MangaRatingTable.normalizedScore]
            ?: if (maxScore > 0) (score / maxScore) * 100.0 else 0.0

    return MangaRatingType(
        provider = provider,
        iconUrl = iconUrl,
        score = score,
        maxScore = maxScore,
        displayScore = displayScore,
        voteCount = this[MangaRatingTable.voteCount],
        url = this[MangaRatingTable.url],
        matchedTitle = this[MangaRatingTable.matchedTitle],
        normalizedScore = normalizedScore,
    )
}
