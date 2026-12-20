package suwayomi.tachidesk.manga.impl.track.tracker.model

import suwayomi.tachidesk.manga.impl.track.tracker.TrackerManager

interface UserListTracker {
    suspend fun fetchUserMangaList(userId: Int): List<TrackerUserListEntry>
}

data class TrackerUserListEntry(
    val trackerId: Int,
    val remoteId: Long,
    val libraryId: Long? = null,
    val title: String,
    val coverUrl: String = "",
    val trackingUrl: String = "",
    val status: Int,
    val score: Double = 0.0,
    val displayScore: String = "",
    val normalizedUserScore: Double? = null,
    val communityScore: Double? = null,
    val lastChapterRead: Double = 0.0,
    val totalChapters: Int = 0,
    val publishingStatus: String = "",
    val format: String = "",
    val genres: List<String> = emptyList(),
    val updatedAt: Long = 0L,
    val startDate: Long = 0L,
    val finishDate: Long = 0L,
    val private: Boolean = false,
)

fun normalizeUserScore(
    trackerId: Int,
    score: Double,
): Double? {
    if (score <= 0.0) {
        return null
    }
    return if (trackerId == TrackerManager.ANILIST) {
        (score / 10.0).coerceIn(0.0, 10.0)
    } else {
        score.coerceIn(0.0, 10.0)
    }
}
