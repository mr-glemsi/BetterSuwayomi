package suwayomi.tachidesk.manga.impl.track.tracker.kitsu.dto

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import suwayomi.tachidesk.manga.impl.track.tracker.TrackerManager
import suwayomi.tachidesk.manga.impl.track.tracker.kitsu.Kitsu
import suwayomi.tachidesk.manga.impl.track.tracker.kitsu.KitsuApi
import suwayomi.tachidesk.manga.impl.track.tracker.kitsu.KitsuDateHelper
import suwayomi.tachidesk.manga.impl.track.tracker.model.TrackerUserListEntry
import suwayomi.tachidesk.manga.impl.track.tracker.model.normalizeUserScore
import java.text.DecimalFormat
import java.time.OffsetDateTime

private val KITSU_SCORE_DF = DecimalFormat("0.#")

fun parseKitsuUserMangaListPage(root: JsonObject): Pair<List<TrackerUserListEntry>, String?> {
    val data = (root["data"] as? JsonArray).orEmpty()
    val included = (root["included"] as? JsonArray).orEmpty()

    val mangaMap = mutableMapOf<String, JsonObject>()
    val categoryMap = mutableMapOf<String, String>()

    for (raw in included) {
        val obj = raw as? JsonObject ?: continue
        val type = obj["type"]?.jsonPrimitive?.contentOrNull ?: continue
        val id = obj["id"]?.jsonPrimitive?.contentOrNull ?: continue
        when (type) {
            "manga" -> mangaMap[id] = obj
            "categories" -> {
                val title = obj["attributes"]?.jsonObject?.get("title")?.jsonPrimitive?.contentOrNull
                if (!title.isNullOrBlank()) {
                    categoryMap[id] = title
                }
            }
        }
    }

    val entries = mutableListOf<TrackerUserListEntry>()

    for (raw in data) {
        val entryObj = raw as? JsonObject ?: continue
        val libraryId = entryObj["id"]?.jsonPrimitive?.contentOrNull?.toLongOrNull() ?: continue
        val attrs = entryObj["attributes"]?.jsonObject ?: continue
        val mangaIdStr =
            entryObj["relationships"]
                ?.jsonObject
                ?.get("manga")
                ?.jsonObject
                ?.get("data")
                ?.jsonObject
                ?.get("id")
                ?.jsonPrimitive
                ?.contentOrNull ?: continue

        val mangaObj = mangaMap[mangaIdStr] ?: continue
        val mangaId = mangaIdStr.toLongOrNull() ?: continue
        val mangaAttrs = mangaObj["attributes"]?.jsonObject ?: continue

        val rawSubtype = mangaAttrs["subtype"]?.jsonPrimitive?.contentOrNull?.lowercase().orEmpty()
        if (rawSubtype == "novel") {
            continue
        }

        val mappedFormat =
            when (rawSubtype) {
                "oneshot" -> "one_shot"
                "doujin" -> "doujinshi"
                "manga", "manhwa", "manhua", "oel" -> rawSubtype
                else -> if (rawSubtype.isNotBlank()) "manga" else ""
            }

        val mappedPublishingStatus =
            when (mangaAttrs["status"]?.jsonPrimitive?.contentOrNull?.lowercase()) {
                "current" -> "ongoing"
                "finished" -> "completed"
                "on_hiatus" -> "hiatus"
                "tba", "unreleased", "upcoming" -> "not_yet_released"
                else -> ""
            }

        val mappedStatus =
            when (attrs["status"]?.jsonPrimitive?.contentOrNull) {
                "current" -> Kitsu.READING
                "completed" -> Kitsu.COMPLETED
                "on_hold" -> Kitsu.ON_HOLD
                "dropped" -> Kitsu.DROPPED
                "planned" -> Kitsu.PLAN_TO_READ
                else -> Kitsu.READING
            }

        val ratingTwenty = attrs["ratingTwenty"]?.jsonPrimitive?.intOrNull
        val userScore = ratingTwenty?.let { it / 2.0 } ?: 0.0
        val displayScore = KITSU_SCORE_DF.format(userScore)

        val communityScore =
            mangaAttrs["averageRating"]
                ?.jsonPrimitive
                ?.contentOrNull
                ?.toDoubleOrNull()
                ?.takeIf { it > 0.0 }
                ?.div(10.0)

        val posterObj = mangaAttrs["posterImage"] as? JsonObject
        val coverUrl =
            posterObj?.get("large")?.jsonPrimitive?.contentOrNull
                ?: posterObj?.get("medium")?.jsonPrimitive?.contentOrNull
                ?: posterObj?.get("original")?.jsonPrimitive?.contentOrNull
                ?: ""

        val categoryRefs =
            (mangaObj["relationships"]
                ?.jsonObject
                ?.get("categories")
                ?.jsonObject
                ?.get("data") as? JsonArray)
                .orEmpty()
        val genres =
            categoryRefs
                .mapNotNull { ref ->
                    val cid = (ref as? JsonObject)?.get("id")?.jsonPrimitive?.contentOrNull
                    cid?.let { categoryMap[it] }
                }.distinct()

        val updatedAtMillis =
            attrs["updatedAt"]
                ?.jsonPrimitive
                ?.contentOrNull
                ?.let {
                    try {
                        OffsetDateTime.parse(it).toInstant().toEpochMilli()
                    } catch (_: Exception) {
                        0L
                    }
                } ?: 0L

        val title =
            mangaAttrs["canonicalTitle"]?.jsonPrimitive?.contentOrNull
                ?: mangaAttrs["titles"]?.jsonObject?.values?.firstOrNull()?.jsonPrimitive?.contentOrNull
                ?: ""

        entries +=
            TrackerUserListEntry(
                trackerId = TrackerManager.KITSU,
                remoteId = mangaId,
                libraryId = libraryId,
                title = title,
                coverUrl = coverUrl,
                trackingUrl = KitsuApi.mangaUrl(mangaId),
                status = mappedStatus,
                score = userScore,
                displayScore = displayScore,
                normalizedUserScore = normalizeUserScore(TrackerManager.KITSU, userScore),
                communityScore = communityScore,
                lastChapterRead = (attrs["progress"]?.jsonPrimitive?.intOrNull ?: 0).toDouble(),
                totalChapters = mangaAttrs["chapterCount"]?.jsonPrimitive?.intOrNull ?: 0,
                publishingStatus = mappedPublishingStatus,
                format = mappedFormat,
                genres = genres,
                updatedAt = updatedAtMillis,
                startDate = KitsuDateHelper.parse(attrs["startedAt"]?.jsonPrimitive?.contentOrNull),
                finishDate = KitsuDateHelper.parse(attrs["finishedAt"]?.jsonPrimitive?.contentOrNull),
                private = attrs["private"]?.jsonPrimitive?.booleanOrNull ?: false,
            )
    }

    val nextUrl =
        root["links"]
            ?.jsonObject
            ?.get("next")
            ?.jsonPrimitive
            ?.contentOrNull
            ?.takeIf { it.isNotBlank() }

    return entries to nextUrl
}
