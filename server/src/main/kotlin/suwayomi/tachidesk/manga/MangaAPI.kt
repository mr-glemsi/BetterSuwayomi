package suwayomi.tachidesk.manga

/*
 * Copyright (C) Contributors to the Suwayomi project
 *
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/. */

import io.javalin.apibuilder.ApiBuilder.delete
import io.javalin.apibuilder.ApiBuilder.get
import io.javalin.apibuilder.ApiBuilder.head
import io.javalin.apibuilder.ApiBuilder.patch
import io.javalin.apibuilder.ApiBuilder.path
import io.javalin.apibuilder.ApiBuilder.post
import io.javalin.apibuilder.ApiBuilder.put
import suwayomi.tachidesk.manga.controller.ExtensionController
import suwayomi.tachidesk.manga.controller.MangaController
import suwayomi.tachidesk.manga.controller.OcrController
import suwayomi.tachidesk.manga.controller.TrackController

object MangaAPI {
    fun defineEndpoints() {
        path("extension") {
            get("icon/{pkgName}", ExtensionController.icon)
        }

        path("manga") {
            get("{mangaId}/thumbnail", MangaController.thumbnail)

            get("{mangaId}/chapter/{chapterIndex}/page/{index}", MangaController.pageRetrieve)
            post("{mangaId}/chapter/{chapterIndex}/upscale-batch", MangaController.upscaleBatch)
        }

        path("ai") {
            get("model/{modelId}/{fileName}", MangaController.aiModelAsset)
            get("runtime/{fileName}", MangaController.aiRuntimeAsset)
            post("cancel", MangaController.aiCancelJobs)
            post("evict-chapter/{chapterId}", MangaController.aiEvictChapter)

            path("ocr") {
                post("batch", OcrController.ocrBatch)
                get("clean-page", OcrController.cleanPage)
                post("cancel", OcrController.cancelJobs)
                get("models", OcrController.getModels)
                post("models/{modelId}/download", OcrController.downloadModel)
                delete("models/{modelId}", OcrController.deleteModel)
                delete("cache/{chapterId}", OcrController.deleteChapterCache)
                delete("cache", OcrController.clearAllCache)
            }
        }

        path("chapter") {
            get("{chapterId}/download", MangaController.downloadChapter)
            head("{chapterId}/download", MangaController.downloadChapter)
        }

        path("track") {
            get("{trackerId}/thumbnail", TrackController.thumbnail)
        }
    }
}
