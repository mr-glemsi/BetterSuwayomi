package suwayomi.tachidesk.graphql.dataLoaders

/*
 * Copyright (C) Contributors to the Suwayomi project
 *
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/. */

import com.expediagroup.graphql.dataloader.KotlinDataLoader
import graphql.GraphQLContext
import org.dataloader.DataLoader
import org.dataloader.DataLoaderFactory
import suwayomi.tachidesk.graphql.queries.MangaRatingType
import suwayomi.tachidesk.manga.impl.MangaRating
import suwayomi.tachidesk.server.JavalinSetup.future

class MangaCachedRatingDataLoader : KotlinDataLoader<Int, MangaRatingType> {
    override val dataLoaderName = "MangaCachedRatingDataLoader"

    override fun getDataLoader(graphQLContext: GraphQLContext): DataLoader<Int, MangaRatingType> =
        DataLoaderFactory.newDataLoader { ids ->
            future {
                val ratingsById = MangaRating.getCachedRatingsByMangaIds(ids)
                ids.map { ratingsById[it] }
            }
        }
}
