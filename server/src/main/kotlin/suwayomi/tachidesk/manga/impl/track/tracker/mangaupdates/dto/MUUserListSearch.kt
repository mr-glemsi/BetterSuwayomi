package suwayomi.tachidesk.manga.impl.track.tracker.mangaupdates.dto

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import suwayomi.tachidesk.manga.impl.track.Track.htmlDecode
import suwayomi.tachidesk.manga.impl.track.tracker.TrackerManager
import suwayomi.tachidesk.manga.impl.track.tracker.model.TrackerUserListEntry

@Serializable
data class MUUserListSearchResponse(
    @SerialName("total_hits")
    val totalHits: Int = 0,
    val page: Int = 1,
    @SerialName("per_page")
    val perPage: Int = 100,
    val results: List<MUUserListSearchResultItem> = emptyList(),
)

@Serializable
data class MUUserListSearchResultItem(
    val record: MUUserListRecord? = null,
    val metadata: MUUserListMetadata? = null,
) {
    fun toTrackerUserListEntry(listId: Int): TrackerUserListEntry? {
        val rec = record ?: return null
        val series = rec.series ?: return null
        val seriesId = series.id ?: return null

        val metaSeries = metadata?.series
        val rawType = metaSeries?.type?.lowercase()?.trim().orEmpty()
        if (rawType == "novel" || rawType == "drama cd") {
            return null
        }

        val mappedFormat =
            when (rawType) {
                "manga" -> "manga"
                "manhwa" -> "manhwa"
                "manhua" -> "manhua"
                "doujinshi" -> "doujinshi"
                "oel" -> "oel"
                "one-shot", "oneshot", "one shot" -> "one_shot"
                else -> ""
            }

        val genres =
            metaSeries
                ?.genres
                .orEmpty()
                .mapNotNull { it.genre?.takeIf(String::isNotBlank) }

        val updatedAtMillis = (rec.timeAdded?.timestamp ?: 0L) * 1000L

        return TrackerUserListEntry(
            trackerId = TrackerManager.MANGA_UPDATES,
            remoteId = seriesId,
            libraryId = null,
            title = series.title?.htmlDecode().orEmpty(),
            coverUrl = metaSeries?.image?.url?.original.orEmpty(),
            trackingUrl = series.url?.takeIf { it.isNotBlank() } ?: "https://www.mangaupdates.com/series.html?id=$seriesId",
            status = listId,
            score = 0.0,
            displayScore = "-",
            normalizedUserScore = null,
            communityScore = metaSeries?.bayesianRating?.takeIf { it > 0.0 },
            lastChapterRead = rec.status?.chapter?.toDouble() ?: 0.0,
            totalChapters = metaSeries?.latestChapter ?: 0,
            publishingStatus = "",
            format = mappedFormat,
            genres = genres,
            updatedAt = updatedAtMillis,
            startDate = 0L,
            finishDate = 0L,
            private = false,
        )
    }
}

@Serializable
data class MUUserListRecord(
    val series: MUUserListSeries? = null,
    @SerialName("list_id")
    val listId: Int? = null,
    val status: MUStatus? = null,
    @SerialName("time_added")
    val timeAdded: MUTimeAdded? = null,
)

@Serializable
data class MUUserListSeries(
    val id: Long? = null,
    val title: String? = null,
    val url: String? = null,
)

@Serializable
data class MUTimeAdded(
    val timestamp: Long? = null,
)

@Serializable
data class MUUserListMetadata(
    val series: MUUserListMetaSeries? = null,
)

@Serializable
data class MUUserListMetaSeries(
    val type: String? = null,
    val image: MUImage? = null,
    @SerialName("bayesian_rating")
    val bayesianRating: Double? = null,
    @SerialName("latest_chapter")
    val latestChapter: Int? = null,
    val genres: List<MUGenre> = emptyList(),
)

@Serializable
data class MUGenre(
    val genre: String? = null,
)
