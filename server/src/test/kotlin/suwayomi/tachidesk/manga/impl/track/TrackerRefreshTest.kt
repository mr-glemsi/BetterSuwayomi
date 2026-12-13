package suwayomi.tachidesk.manga.impl.track

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import suwayomi.tachidesk.graphql.types.TrackerRefreshState
import suwayomi.tachidesk.graphql.types.TrackerRefreshStatus
import kotlin.test.Test
import kotlin.test.assertEquals

class TrackerRefreshTest {
    private suspend fun TrackerRefreshQueue.awaitDone(userId: Int): TrackerRefreshStatus =
        withTimeout(5000) {
            while (status(userId).state == TrackerRefreshState.RUNNING) delay(10)
            status(userId)
        }

    @Test
    fun `counts skipped errors and unique records and continues after failures`() =
        runBlocking {
            val queue =
                TrackerRefreshQueue(
                    { listOf(1, 2, 3, 3) },
                    { _, id ->
                        if (id == 2) error("offline")
                        id == 3
                    },
                    0,
                )
            queue.start(7)
            assertEquals(TrackerRefreshStatus(TrackerRefreshState.COMPLETED, 3, 1, 1, 1), queue.awaitDone(7))
            assertEquals(TrackerRefreshState.IDLE, queue.status(8).state)
        }

    @Test
    fun `cancellation is isolated and starting twice does not duplicate work`() =
        runBlocking {
            val entered = CompletableDeferred<Unit>()
            var calls = 0
            val queue =
                TrackerRefreshQueue(
                    { if (it == 8) emptyList() else listOf(1, 2) },
                    { _, _ ->
                        calls++
                        entered.complete(Unit)
                        delay(10000)
                        true
                    },
                    0,
                )
            queue.start(7)
            withTimeout(5000) { entered.await() }
            queue.start(7)
            queue.start(8)
            val stopped = queue.stop(7)
            assertEquals(TrackerRefreshState.CANCELLED, stopped.state)
            assertEquals(TrackerRefreshState.CANCELLED, queue.awaitDone(7).state)
            assertEquals(TrackerRefreshState.COMPLETED, queue.awaitDone(8).state)
            assertEquals(1, calls)
        }

    @Test
    fun `skips remaining tracker entries after auth error and restarts cleanly after stop`() =
        runBlocking {
            val pulled = mutableListOf<Int>()
            val trackerByRecord = mapOf(1 to 10, 2 to 10, 3 to 20)
            val queue =
                TrackerRefreshQueue(
                    { listOf(1, 2, 3) },
                    { _, id ->
                        pulled.add(id)
                        if (id == 1) error("HTTP 401 Unauthorized: invalid token")
                        true
                    },
                    intervalMillis = 0,
                    rateLimitDelayMillis = 0,
                    trackerIdLookup = { trackerByRecord[it] },
                )
            queue.start(5)
            val status = queue.awaitDone(5)
            assertEquals(TrackerRefreshStatus(TrackerRefreshState.COMPLETED, 3, 1, 1, 1), status)
            assertEquals(listOf(1, 3), pulled)

            val stopped = queue.stop(5)
            assertEquals(TrackerRefreshState.COMPLETED, stopped.state)
            queue.start(5)
            assertEquals(TrackerRefreshState.COMPLETED, queue.awaitDone(5).state)
        }
}
