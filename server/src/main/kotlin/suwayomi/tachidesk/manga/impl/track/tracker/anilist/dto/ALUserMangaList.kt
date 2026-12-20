package suwayomi.tachidesk.manga.impl.track.tracker.anilist.dto

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import suwayomi.tachidesk.manga.impl.track.tracker.TrackerManager
import suwayomi.tachidesk.manga.impl.track.tracker.anilist.Anilist
import suwayomi.tachidesk.manga.impl.track.tracker.anilist.AnilistApi
import suwayomi.tachidesk.manga.impl.track.tracker.model.TrackerUserListEntry
import suwayomi.tachidesk.manga.impl.track.tracker.model.normalizeUserScore

@Serializable
data class ALUserMangaListResult(
    val data: ALUserMangaListData? = null,
)

@Serializable
data class ALUserMangaListData(
    @SerialName("MediaListCollection")
    val mediaListCollection: ALMediaListCollection? = null,
)

@Serializable
data class ALMediaListCollection(
    val lists: List<ALMediaListGroup> = emptyList(),
)

@Serializable
data class ALMediaListGroup(
    val name: String? = null,
    val isCustomList: Boolean = false,
    val entries: List<ALUserMangaListEntry> = emptyList(),
)

@Serializable
data class ALUserMangaListEntry(
    val id: Long,
    val status: String? = null,
    val scoreRaw: Int = 0,
    val progress: Int = 0,
    val private: Boolean = false,
    val updatedAt: Long? = null,
    val startedAt: ALFuzzyDate? = null,
    val completedAt: ALFuzzyDate? = null,
    val media: ALUserMangaListMedia,
) {
    fun toTrackerUserListEntry(displayScoreFormatter: (Double) -> String): TrackerUserListEntry? {
        if (media.format.equals("NOVEL", ignoreCase = true)) {
            return null
        }

        val mappedStatus =
            when (status) {
                "CURRENT" -> Anilist.READING
                "COMPLETED" -> Anilist.COMPLETED
                "PAUSED" -> Anilist.ON_HOLD
                "DROPPED" -> Anilist.DROPPED
                "PLANNING" -> Anilist.PLAN_TO_READ
                "REPEATING" -> Anilist.REREADING
                else -> Anilist.READING
            }

        val mappedFormat =
            when {
                media.format.equals("ONE_SHOT", ignoreCase = true) -> "one_shot"
                media.countryOfOrigin.equals("KR", ignoreCase = true) -> "manhwa"
                media.countryOfOrigin.equals("CN", ignoreCase = true) ||
                    media.countryOfOrigin.equals("TW", ignoreCase = true) -> "manhua"
                else -> "manga"
            }

        val mappedPublishingStatus =
            when (media.status) {
                "RELEASING" -> "ongoing"
                "FINISHED" -> "completed"
                "HIATUS" -> "hiatus"
                "CANCELLED" -> "cancelled"
                "NOT_YET_RELEASED" -> "not_yet_released"
                else -> ""
            }

        val rawScore = scoreRaw.toDouble()
        val display = displayScoreFormatter(rawScore)
        val community =
            media.averageScore
                ?.takeIf { it > 0 }
                ?.let { it / 10.0 }

        return TrackerUserListEntry(
            trackerId = TrackerManager.ANILIST,
            remoteId = media.id,
            libraryId = id,
            title = media.title.userPreferred.orEmpty(),
            coverUrl = media.coverImage?.large.orEmpty(),
            trackingUrl = media.siteUrl?.takeIf { it.isNotBlank() } ?: AnilistApi.mangaUrl(media.id),
            status = mappedStatus,
            score = rawScore,
            displayScore = display,
            normalizedUserScore = normalizeUserScore(TrackerManager.ANILIST, rawScore),
            communityScore = community,
            lastChapterRead = progress.toDouble(),
            totalChapters = media.chapters ?: 0,
            publishingStatus = mappedPublishingStatus,
            format = mappedFormat,
            genres = media.genres.filter { it.isNotBlank() },
            updatedAt = (updatedAt ?: 0L) * 1000L,
            startDate = startedAt?.toEpochMilli() ?: 0L,
            finishDate = completedAt?.toEpochMilli() ?: 0L,
            private = private,
        )
    }
}

@Serializable
data class ALUserMangaListMedia(
    val id: Long,
    val title: ALUserMangaListTitle = ALUserMangaListTitle(),
    val coverImage: ALUserMangaListCover? = null,
    val format: String? = null,
    val countryOfOrigin: String? = null,
    val status: String? = null,
    val chapters: Int? = null,
    val averageScore: Int? = null,
    val genres: List<String> = emptyList(),
    val siteUrl: String? = null,
)

@Serializable
data class ALUserMangaListTitle(
    val userPreferred: String? = null,
)

@Serializable
data class ALUserMangaListCover(
    val large: String? = null,
)
