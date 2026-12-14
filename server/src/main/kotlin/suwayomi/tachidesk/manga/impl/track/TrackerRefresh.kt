package suwayomi.tachidesk.manga.impl.track

import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import org.jetbrains.exposed.v1.core.and
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.core.inSubQuery
import org.jetbrains.exposed.v1.jdbc.andWhere
import org.jetbrains.exposed.v1.jdbc.select
import org.jetbrains.exposed.v1.jdbc.selectAll
import org.jetbrains.exposed.v1.jdbc.transactions.transaction
import suwayomi.tachidesk.graphql.types.TrackerRefreshState
import suwayomi.tachidesk.graphql.types.TrackerRefreshStatus
import suwayomi.tachidesk.manga.impl.track.tracker.TrackerManager
import suwayomi.tachidesk.manga.impl.track.tracker.model.Track as RemoteTrack
import suwayomi.tachidesk.manga.impl.track.tracker.model.toTrack
import suwayomi.tachidesk.manga.model.table.MangaUserTable
import suwayomi.tachidesk.manga.model.table.TrackRecordTable
import java.util.concurrent.ConcurrentHashMap

private val logger = KotlinLogging.logger {}

private fun isAuthError(error: Throwable): Boolean {
    val msg = error.message?.lowercase().orEmpty()
    return msg.contains("401") ||
        msg.contains("unauthorized") ||
        msg.contains("token") ||
        msg.contains("logged in") ||
        msg.contains("not authenticated") ||
        msg.contains("invalid_grant")
}

private fun isRateLimitError(error: Throwable): Boolean {
    val msg = error.message?.lowercase().orEmpty()
    return msg.contains("429") || msg.contains("too many requests")
}

internal class TrackerRefreshQueue(
    private val records: (Int) -> List<Int>,
    private val pull: suspend (Int, Int) -> Boolean,
    private val intervalMillis: Long = 2500,
    private val rateLimitDelayMillis: Long = 5000,
    private val trackerIdLookup: ((Int) -> Int?)? = null,
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val jobs = mutableMapOf<Int, Job>()
    private val statuses = ConcurrentHashMap<Int, TrackerRefreshStatus>()

    fun status(userId: Int) = statuses[userId] ?: TrackerRefreshStatus()

    private fun updateIfCurrent(
        userId: Int,
        job: Job,
        newStatus: TrackerRefreshStatus,
    ) {
        synchronized(this) {
            if (jobs[userId] === job) {
                statuses[userId] = newStatus
            }
        }
    }

    @Synchronized
    fun start(userId: Int): TrackerRefreshStatus {
        if (jobs[userId]?.isCompleted == false) return status(userId)
        val initial = TrackerRefreshStatus(TrackerRefreshState.RUNNING)
        statuses[userId] = initial
        lateinit var job: Job
        job =
            scope.launch(start = CoroutineStart.LAZY) {
                var progress = initial
                val authFailedTrackers = mutableSetOf<Int>()
                var pendingRateLimitDelay = false
                try {
                    val ids = records(userId).distinct()
                    progress = progress.copy(total = ids.size)
                    updateIfCurrent(userId, job, progress)
                    ids.forEachIndexed { index, id ->
                        val trackerId = trackerIdLookup?.invoke(id)
                        if (trackerId != null && trackerId in authFailedTrackers) {
                            progress = progress.copy(skipped = progress.skipped + 1)
                            updateIfCurrent(userId, job, progress)
                            return@forEachIndexed
                        }
                        if (pendingRateLimitDelay) {
                            pendingRateLimitDelay = false
                            delay(rateLimitDelayMillis)
                        } else if (index > 0) {
                            delay(intervalMillis)
                        }
                        currentCoroutineContext().ensureActive()
                        progress =
                            try {
                                when (withTimeoutOrNull(45000) { pull(userId, id) }) {
                                    true -> progress.copy(updated = progress.updated + 1)
                                    false -> progress.copy(skipped = progress.skipped + 1)
                                    null -> {
                                        logger.warn { "Timed out refreshing track record $id for user $userId" }
                                        progress.copy(failed = progress.failed + 1)
                                    }
                                }
                            } catch (e: CancellationException) {
                                throw e
                            } catch (e: Exception) {
                                logger.warn(e) { "Failed to refresh track record $id for user $userId" }
                                if (trackerId != null && isAuthError(e)) {
                                    authFailedTrackers.add(trackerId)
                                } else if (isRateLimitError(e)) {
                                    pendingRateLimitDelay = true
                                }
                                progress.copy(failed = progress.failed + 1)
                            }
                        if (currentCoroutineContext().isActive) {
                            updateIfCurrent(userId, job, progress)
                        }
                    }
                    if (currentCoroutineContext().isActive) {
                        updateIfCurrent(userId, job, progress.copy(state = TrackerRefreshState.COMPLETED))
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    logger.warn(e) { "Tracker refresh failed for user $userId" }
                    updateIfCurrent(userId, job, progress.copy(state = TrackerRefreshState.FAILED))
                }
            }
        jobs[userId] = job
        job.invokeOnCompletion { cause ->
            synchronized(this) {
                if (jobs[userId] === job) {
                    if (cause is CancellationException) {
                        statuses[userId] = status(userId).copy(state = TrackerRefreshState.CANCELLED)
                    }
                    jobs.remove(userId)
                }
            }
        }
        job.start()
        return initial
    }

    @Synchronized
    fun stop(userId: Int): TrackerRefreshStatus {
        val activeJob = jobs.remove(userId)
        if (activeJob != null && !activeJob.isCompleted) {
            statuses[userId] = status(userId).copy(state = TrackerRefreshState.CANCELLED)
            activeJob.cancel()
        }
        return status(userId)
    }
}

internal object TrackerRefresh {
    private val recordTrackerIds = ConcurrentHashMap<Int, Int>()

    val queue =
        TrackerRefreshQueue(
            ::records,
            { userId, id -> pull(userId, id, ::loadRemote) },
            trackerIdLookup = ::trackerIdOf,
        )

    private fun libraryRecords(userId: Int) =
        TrackRecordTable.selectAll().where {
            (TrackRecordTable.user eq userId) and
                (TrackRecordTable.mangaId inSubQuery
                    MangaUserTable.select(MangaUserTable.manga).where {
                        (MangaUserTable.user eq userId) and (MangaUserTable.inLibrary eq true)
                    })
        }

    internal fun records(userId: Int) =
        transaction {
            TrackRecordTable
                .select(TrackRecordTable.id, TrackRecordTable.trackerId)
                .where {
                    (TrackRecordTable.user eq userId) and
                        (TrackRecordTable.mangaId inSubQuery
                            MangaUserTable.select(MangaUserTable.manga).where {
                                (MangaUserTable.user eq userId) and (MangaUserTable.inLibrary eq true)
                            })
                }.orderBy(TrackRecordTable.id)
                .map {
                    val id = it[TrackRecordTable.id].value
                    recordTrackerIds[id] = it[TrackRecordTable.trackerId]
                    id
                }
        }

    internal fun trackerIdOf(recordId: Int): Int? =
        recordTrackerIds[recordId]
            ?: transaction {
                TrackRecordTable
                    .select(TrackRecordTable.trackerId)
                    .where { TrackRecordTable.id eq recordId }
                    .singleOrNull()
                    ?.get(TrackRecordTable.trackerId)
            }?.also { recordTrackerIds[recordId] = it }

    private suspend fun loadRemote(userId: Int, track: RemoteTrack): RemoteTrack? {
        val service = TrackerManager.getTracker(track.tracker_id) ?: return null
        if (!service.isLoggedIn(userId)) return null
        return service.pull(userId, track)
    }

    internal suspend fun pull(
        userId: Int,
        recordId: Int,
        load: suspend (Int, RemoteTrack) -> RemoteTrack?,
    ): Boolean {
        val original =
            transaction {
                libraryRecords(userId).andWhere { TrackRecordTable.id eq recordId }.singleOrNull()
            } ?: return false
        val remote = load(userId, original.toTrack()) ?: return false
        currentCoroutineContext().ensureActive()
        // Never recreate an unbound record or overwrite edits made while the request was in flight.
        return transaction {
            val current =
                libraryRecords(userId).andWhere { TrackRecordTable.id eq recordId }.forUpdate().singleOrNull()
                    ?: return@transaction false
            if (TrackRecordTable.columns.any { current[it] != original[it] }) return@transaction false
            remote.id = recordId
            Track.updateTrackRecord(userId, remote)
            Track.syncLocalChaptersFromTrackIfEnabled(userId, remote.manga_id, remote.last_chapter_read)
            true
        }
    }
}
