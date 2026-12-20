package suwayomi.tachidesk.manga.impl.track.tracker.myanimelist.dto

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import suwayomi.tachidesk.manga.impl.track.tracker.TrackerManager
import suwayomi.tachidesk.manga.impl.track.tracker.model.TrackerUserListEntry
import suwayomi.tachidesk.manga.impl.track.tracker.model.normalizeUserScore
import suwayomi.tachidesk.manga.impl.track.tracker.myanimelist.MyAnimeList
import suwayomi.tachidesk.manga.impl.track.tracker.myanimelist.getStatus
import java.time.LocalDate
import java.time.OffsetDateTime
import java.time.ZoneId

@Serializable
data class MALUserMangaListResult(
    val data: List<MALUserMangaListItem> = emptyList(),
    val paging: MALUserMangaListPaging = MALUserMangaListPaging(),
)

@Serializable
data class MALUserMangaListPaging(
    val next: String? = null,
)

@Serializable
data class MALUserMangaListItem(
    val node: MALUserMangaListNode,
    @SerialName("list_status")
    val listStatus: MALUserMangaListStatus? = null,
) {
    fun toTrackerUserListEntry(): TrackerUserListEntry? {
        val rawMediaType = node.mediaType?.lowercase()?.replace("-", "_") ?: ""
        if (rawMediaType == "novel" || rawMediaType == "light_novel") {
            return null
        }

        val mappedFormat =
            when (rawMediaType) {
                "manga", "manhwa", "manhua", "one_shot", "doujinshi", "oel" -> rawMediaType
                else -> if (rawMediaType.isNotBlank()) "manga" else ""
            }

        val mappedPublishingStatus =
            when (node.status?.lowercase()) {
                "currently_publishing" -> "ongoing"
                "finished" -> "completed"
                "on_hiatus" -> "hiatus"
                "discontinued" -> "cancelled"
                "not_yet_published" -> "not_yet_released"
                else -> ""
            }

        val statusObj = listStatus
        val mappedStatus =
            if (statusObj?.isRereading == true) {
                MyAnimeList.REREADING
            } else {
                getStatus(statusObj?.status)
            }

        val rawScore = (statusObj?.score ?: 0).toDouble()
        val updatedAtMillis =
            statusObj?.updatedAt?.let {
                try {
                    OffsetDateTime.parse(it).toInstant().toEpochMilli()
                } catch (_: Exception) {
                    0L
                }
            } ?: 0L

        return TrackerUserListEntry(
            trackerId = TrackerManager.MYANIMELIST,
            remoteId = node.id,
            libraryId = null,
            title = node.title,
            coverUrl = node.mainPicture?.large ?: node.mainPicture?.medium ?: "",
            trackingUrl = "https://myanimelist.net/manga/${node.id}",
            status = mappedStatus,
            score = rawScore,
            displayScore = if (rawScore > 0.0) rawScore.toInt().toString() else "0",
            normalizedUserScore = normalizeUserScore(TrackerManager.MYANIMELIST, rawScore),
            communityScore = node.mean?.takeIf { it > 0.0 },
            lastChapterRead = statusObj?.numChaptersRead ?: 0.0,
            totalChapters = node.numChapters ?: 0,
            publishingStatus = mappedPublishingStatus,
            format = mappedFormat,
            genres = node.genres.mapNotNull { it.name?.takeIf(String::isNotBlank) },
            updatedAt = updatedAtMillis,
            startDate = parseMalLocalDate(statusObj?.startDate),
            finishDate = parseMalLocalDate(statusObj?.finishDate),
            private = false,
        )
    }
}

@Serializable
data class MALUserMangaListNode(
    val id: Long,
    val title: String,
    @SerialName("main_picture")
    val mainPicture: MALUserMangaListPicture? = null,
    @SerialName("num_chapters")
    val numChapters: Int? = null,
    val mean: Double? = null,
    @SerialName("media_type")
    val mediaType: String? = null,
    val status: String? = null,
    val genres: List<MALGenre> = emptyList(),
)

@Serializable
data class MALUserMangaListPicture(
    val medium: String? = null,
    val large: String? = null,
)

@Serializable
data class MALGenre(
    val id: Int? = null,
    val name: String? = null,
)

@Serializable
data class MALUserMangaListStatus(
    val status: String? = null,
    val score: Int = 0,
    @SerialName("num_chapters_read")
    val numChaptersRead: Double = 0.0,
    @SerialName("is_rereading")
    val isRereading: Boolean = false,
    @SerialName("updated_at")
    val updatedAt: String? = null,
    @SerialName("start_date")
    val startDate: String? = null,
    @SerialName("finish_date")
    val finishDate: String? = null,
)

private fun parseMalLocalDate(raw: String?): Long {
    if (raw.isNullOrBlank()) return 0L
    return try {
        LocalDate
            .parse(raw)
            .atStartOfDay(ZoneId.systemDefault())
            .toInstant()
            .toEpochMilli()
    } catch (_: Exception) {
        0L
    }
}
