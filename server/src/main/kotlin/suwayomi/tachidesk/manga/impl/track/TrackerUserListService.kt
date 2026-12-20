package suwayomi.tachidesk.manga.impl.track

import io.github.reactivecircus.cache4k.Cache
import org.jetbrains.exposed.v1.core.and
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.core.leftJoin
import org.jetbrains.exposed.v1.jdbc.deleteWhere
import org.jetbrains.exposed.v1.jdbc.selectAll
import org.jetbrains.exposed.v1.jdbc.transactions.transaction
import org.jetbrains.exposed.v1.jdbc.update
import suwayomi.tachidesk.manga.impl.track.tracker.DeletableTracker
import suwayomi.tachidesk.manga.impl.track.tracker.TrackerManager
import suwayomi.tachidesk.manga.impl.track.tracker.model.Track
import suwayomi.tachidesk.manga.impl.track.tracker.model.TrackerUserListEntry
import suwayomi.tachidesk.manga.impl.track.tracker.model.UserListTracker
import suwayomi.tachidesk.manga.impl.track.tracker.model.normalizeUserScore
import suwayomi.tachidesk.manga.model.table.MangaUserTable
import suwayomi.tachidesk.manga.model.table.TrackRecordTable
import kotlin.time.Duration.Companion.minutes

object TrackerUserListService {
    private val cache =
        Cache
            .Builder<Pair<Int, Int>, List<TrackerUserListEntry>>()
            .expireAfterWrite(5.minutes)
            .build()

    data class EnrichedTrackerUserListEntry(
        val entry: TrackerUserListEntry,
        val localMangaId: Int? = null,
        val localTrackRecordId: Int? = null,
        val inLibrary: Boolean = false,
    )

    data class UpdateEntryInput(
        val trackerId: Int,
        val remoteId: Long,
        val libraryId: Long? = null,
        val status: Int? = null,
        val lastChapterRead: Double? = null,
        val scoreString: String? = null,
        val startDate: Long? = null,
        val finishDate: Long? = null,
        val private: Boolean? = null,
    )

    private data class LocalTrackInfo(
        val recordId: Int,
        val mangaId: Int,
        val inLibrary: Boolean,
        val score: Double,
        val status: Int,
        val lastChapterRead: Double,
        val totalChapters: Int,
        val startDate: Long,
        val finishDate: Long,
        val private: Boolean,
        val libraryId: Long?,
        val title: String,
        val remoteUrl: String,
    )

    suspend fun getUserList(
        userId: Int,
        trackerId: Int,
        forceRefresh: Boolean = false,
    ): List<EnrichedTrackerUserListEntry> {
        val tracker =
            requireNotNull(TrackerManager.getTracker(trackerId)) {
                "Tracker not found"
            }
        require(tracker.isLoggedIn(userId)) {
            "Tracker needs to be logged-in"
        }
        require(tracker is UserListTracker) {
            "Tracker does not support listing user manga"
        }

        val cacheKey = userId to trackerId
        if (forceRefresh) {
            cache.invalidate(cacheKey)
        }
        val entries = cache.get(cacheKey) { tracker.fetchUserMangaList(userId) }

        return enrichEntries(userId, trackerId, entries)
    }

    suspend fun updateEntry(
        userId: Int,
        input: UpdateEntryInput,
    ): EnrichedTrackerUserListEntry {
        val tracker =
            requireNotNull(TrackerManager.getTracker(input.trackerId)) {
                "Tracker not found"
            }
        require(tracker.isLoggedIn(userId)) {
            "Tracker needs to be logged-in"
        }

        val cacheKey = userId to input.trackerId
        val cachedEntries = cache.get(cacheKey)
        val cached = cachedEntries?.find { it.remoteId == input.remoteId }
        val localInfo = findPreferredLocalRecord(userId, input.trackerId, input.remoteId)

        val previousScore = cached?.score ?: localInfo?.score ?: 0.0
        val track =
            Track.create(input.trackerId).apply {
                remote_id = input.remoteId
                library_id = input.libraryId ?: cached?.libraryId ?: localInfo?.libraryId
                title = cached?.title ?: localInfo?.title ?: ""
                tracking_url = cached?.trackingUrl ?: localInfo?.remoteUrl ?: ""
                status = cached?.status ?: localInfo?.status ?: tracker.getReadingStatus()
                score = previousScore
                last_chapter_read = cached?.lastChapterRead ?: localInfo?.lastChapterRead ?: 0.0
                total_chapters = cached?.totalChapters ?: localInfo?.totalChapters ?: 0
                started_reading_date = cached?.startDate ?: localInfo?.startDate ?: 0L
                finished_reading_date = cached?.finishDate ?: localInfo?.finishDate ?: 0L
                private = cached?.private ?: localInfo?.private ?: false
            }

        if (input.status != null) {
            track.status = input.status
            if (input.status == tracker.getCompletionStatus() && track.total_chapters > 0 && input.lastChapterRead == null) {
                track.last_chapter_read = track.total_chapters.toDouble()
            }
        }
        if (input.lastChapterRead != null) {
            if (track.last_chapter_read == 0.0 &&
                input.lastChapterRead > 0.0 &&
                input.status == null &&
                track.status != tracker.getRereadingStatus()
            ) {
                track.status = tracker.getReadingStatus()
            }
            track.last_chapter_read = input.lastChapterRead
            if (track.total_chapters > 0 &&
                input.lastChapterRead.toInt() >= track.total_chapters &&
                input.status == null
            ) {
                track.status = tracker.getCompletionStatus()
                if (track.finished_reading_date == 0L) {
                    track.finished_reading_date = System.currentTimeMillis()
                }
            }
        }
        var scoreUpdated = false
        if (input.scoreString != null) {
            val scoreList = tracker.getScoreList(userId)
            val normalizedScoreStr =
                if (tracker.id == TrackerManager.ANILIST &&
                    input.scoreString == "0" &&
                    !scoreList.contains("0") &&
                    scoreList.firstOrNull() == "-"
                ) {
                    "-"
                } else {
                    input.scoreString
                }
            val scoreIndex = scoreList.indexOf(normalizedScoreStr)
            require(scoreIndex >= 0) {
                "Invalid score value: ${input.scoreString}"
            }
            track.score = tracker.indexToScore(userId, scoreIndex)
            scoreUpdated = true
        }
        if (input.startDate != null) {
            track.started_reading_date = input.startDate
        }
        if (input.finishDate != null) {
            track.finished_reading_date = input.finishDate
        }
        if (input.private != null) {
            track.private = input.private
        }

        // Preserve existing MangaUpdates rating when only status/progress changes.
        val preserveMuRating = tracker.id == TrackerManager.MANGA_UPDATES && !scoreUpdated
        if (preserveMuRating) {
            track.score = -1.0
        }

        val updatedTrack = tracker.update(userId, track)
        if (preserveMuRating) {
            updatedTrack.score = previousScore
        }

        val matchingMangaIds =
            transaction {
                val ids =
                    TrackRecordTable
                        .selectAll()
                        .where {
                            (TrackRecordTable.user eq userId) and
                                (TrackRecordTable.trackerId eq input.trackerId) and
                                (TrackRecordTable.remoteId eq input.remoteId)
                        }.map { it[TrackRecordTable.mangaId].value }
                if (ids.isNotEmpty()) {
                    TrackRecordTable.update(
                        where = {
                            (TrackRecordTable.user eq userId) and
                                (TrackRecordTable.trackerId eq input.trackerId) and
                                (TrackRecordTable.remoteId eq input.remoteId)
                        },
                    ) { stmt ->
                        stmt[TrackRecordTable.status] = updatedTrack.status
                        stmt[TrackRecordTable.lastChapterRead] = updatedTrack.last_chapter_read
                        if (scoreUpdated) {
                            stmt[TrackRecordTable.score] = updatedTrack.score
                        }
                        stmt[TrackRecordTable.startDate] = updatedTrack.started_reading_date
                        stmt[TrackRecordTable.finishDate] = updatedTrack.finished_reading_date
                        stmt[TrackRecordTable.private] = updatedTrack.private
                        if (updatedTrack.library_id != null) {
                            stmt[TrackRecordTable.libraryId] = updatedTrack.library_id
                        }
                    }
                }
                ids
            }

        matchingMangaIds.forEach { mangaId ->
            suwayomi.tachidesk.manga.impl.track.Track
                .syncLocalChaptersFromTrackIfEnabled(userId, mangaId, updatedTrack.last_chapter_read)
        }

        val finalScore = if (scoreUpdated) updatedTrack.score else previousScore
        val displayScore =
            if (tracker.id == TrackerManager.MANGA_UPDATES && finalScore <= 0.0) {
                "-"
            } else {
                tracker.displayScore(userId, Track.create(tracker.id).apply { score = finalScore })
            }

        val updatedEntry =
            (
                cached ?: TrackerUserListEntry(
                    trackerId = input.trackerId,
                    remoteId = input.remoteId,
                    title = updatedTrack.title,
                    trackingUrl = updatedTrack.tracking_url,
                    status = updatedTrack.status,
                )
            ).copy(
                libraryId = updatedTrack.library_id ?: cached?.libraryId,
                status = updatedTrack.status,
                score = finalScore,
                displayScore = displayScore,
                normalizedUserScore = normalizeUserScore(input.trackerId, finalScore),
                lastChapterRead = updatedTrack.last_chapter_read,
                startDate = updatedTrack.started_reading_date,
                finishDate = updatedTrack.finished_reading_date,
                private = updatedTrack.private,
                updatedAt = System.currentTimeMillis(),
            )

        if (cachedEntries != null) {
            cache.put(
                cacheKey,
                cachedEntries.map { if (it.remoteId == input.remoteId) updatedEntry else it },
            )
        }

        return enrichEntries(userId, input.trackerId, listOf(updatedEntry)).first()
    }

    suspend fun deleteEntry(
        userId: Int,
        trackerId: Int,
        remoteId: Long,
        libraryId: Long? = null,
        unbindLocal: Boolean = true,
    ): Boolean {
        val tracker =
            requireNotNull(TrackerManager.getTracker(trackerId)) {
                "Tracker not found"
            }
        require(tracker.isLoggedIn(userId)) {
            "Tracker needs to be logged-in"
        }
        require(tracker is DeletableTracker) {
            "Tracker does not support deleting entries"
        }

        val cacheKey = userId to trackerId
        val cachedEntries = cache.get(cacheKey)
        val cached = cachedEntries?.find { it.remoteId == remoteId }
        val localInfo = findPreferredLocalRecord(userId, trackerId, remoteId)

        val track =
            Track.create(trackerId).apply {
                remote_id = remoteId
                library_id = libraryId ?: cached?.libraryId ?: localInfo?.libraryId
            }
        tracker.delete(userId, track)

        if (unbindLocal) {
            transaction {
                TrackRecordTable.deleteWhere {
                    (TrackRecordTable.user eq userId) and
                        (TrackRecordTable.trackerId eq trackerId) and
                        (TrackRecordTable.remoteId eq remoteId)
                }
            }
        }

        if (cachedEntries != null) {
            cache.put(cacheKey, cachedEntries.filterNot { it.remoteId == remoteId })
        }

        return true
    }

    private fun enrichEntries(
        userId: Int,
        trackerId: Int,
        entries: List<TrackerUserListEntry>,
    ): List<EnrichedTrackerUserListEntry> {
        if (entries.isEmpty()) return emptyList()
        val tracker = TrackerManager.getTracker(trackerId)

        val localByRemoteId =
            transaction {
                TrackRecordTable
                    .leftJoin(
                        MangaUserTable,
                        onColumn = { TrackRecordTable.mangaId },
                        otherColumn = { MangaUserTable.manga },
                        additionalConstraint = { MangaUserTable.user eq userId },
                    ).selectAll()
                    .where {
                        (TrackRecordTable.user eq userId) and
                            (TrackRecordTable.trackerId eq trackerId)
                    }.map { row ->
                        row[TrackRecordTable.remoteId] to
                            LocalTrackInfo(
                                recordId = row[TrackRecordTable.id].value,
                                mangaId = row[TrackRecordTable.mangaId].value,
                                inLibrary = row.getOrNull(MangaUserTable.inLibrary) == true,
                                score = row[TrackRecordTable.score],
                                status = row[TrackRecordTable.status],
                                lastChapterRead = row[TrackRecordTable.lastChapterRead],
                                totalChapters = row[TrackRecordTable.totalChapters],
                                startDate = row[TrackRecordTable.startDate],
                                finishDate = row[TrackRecordTable.finishDate],
                                private = row[TrackRecordTable.private],
                                libraryId = row[TrackRecordTable.libraryId],
                                title = row[TrackRecordTable.title],
                                remoteUrl = row[TrackRecordTable.remoteUrl],
                            )
                    }.groupBy({ it.first }, { it.second })
                    .mapValues { (_, list) ->
                        list.sortedByDescending { it.inLibrary }.first()
                    }
            }

        return entries.map { entry ->
            val local = localByRemoteId[entry.remoteId]
            val mergedEntry =
                if (trackerId == TrackerManager.MANGA_UPDATES &&
                    entry.score <= 0.0 &&
                    local != null &&
                    local.score > 0.0 &&
                    tracker != null
                ) {
                    val temp = Track.create(trackerId).apply { score = local.score }
                    entry.copy(
                        score = local.score,
                        displayScore = tracker.displayScore(userId, temp),
                        normalizedUserScore = normalizeUserScore(trackerId, local.score),
                    )
                } else {
                    entry
                }
            EnrichedTrackerUserListEntry(
                entry = mergedEntry,
                localMangaId = local?.mangaId,
                localTrackRecordId = local?.recordId,
                inLibrary = local?.inLibrary == true,
            )
        }
    }

    private fun findPreferredLocalRecord(
        userId: Int,
        trackerId: Int,
        remoteId: Long,
    ): LocalTrackInfo? =
        transaction {
            TrackRecordTable
                .leftJoin(
                    MangaUserTable,
                    onColumn = { TrackRecordTable.mangaId },
                    otherColumn = { MangaUserTable.manga },
                    additionalConstraint = { MangaUserTable.user eq userId },
                ).selectAll()
                .where {
                    (TrackRecordTable.user eq userId) and
                        (TrackRecordTable.trackerId eq trackerId) and
                        (TrackRecordTable.remoteId eq remoteId)
                }.map { row ->
                    LocalTrackInfo(
                        recordId = row[TrackRecordTable.id].value,
                        mangaId = row[TrackRecordTable.mangaId].value,
                        inLibrary = row.getOrNull(MangaUserTable.inLibrary) == true,
                        score = row[TrackRecordTable.score],
                        status = row[TrackRecordTable.status],
                        lastChapterRead = row[TrackRecordTable.lastChapterRead],
                        totalChapters = row[TrackRecordTable.totalChapters],
                        startDate = row[TrackRecordTable.startDate],
                        finishDate = row[TrackRecordTable.finishDate],
                        private = row[TrackRecordTable.private],
                        libraryId = row[TrackRecordTable.libraryId],
                        title = row[TrackRecordTable.title],
                        remoteUrl = row[TrackRecordTable.remoteUrl],
                    )
                }.sortedByDescending { it.inLibrary }
                .firstOrNull()
        }

    // Helper exposed for tests.
    internal fun isKnownAnilistZeroPoint3(
        trackerId: Int,
        scoreString: String,
        scoreList: List<String>,
    ): Boolean =
        trackerId == TrackerManager.ANILIST &&
            scoreString == "0" &&
            !scoreList.contains("0") &&
            scoreList.firstOrNull() == "-"
}
