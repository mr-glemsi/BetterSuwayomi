package suwayomi.tachidesk.manga.impl.util.source

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.jupiter.api.AfterEach
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class SourceGateTest {
    @AfterEach
    fun tearDown() {
        SourceGate.resetForTests()
    }

    @Test
    fun `background yields until foreground finishes or throws while other sources and foreground proceed`() =
        runBlocking {
            withTimeout(5_000) {
                val fg1Entered = CompletableDeferred<Unit>()
                val fg2Entered = CompletableDeferred<Unit>()
                val releaseFg1 = CompletableDeferred<Unit>()
                var bg1Finished = false

                val fg1Job =
                    launch {
                        SourceGate.withForeground(1L) {
                            fg1Entered.complete(Unit)
                            releaseFg1.await()
                        }
                    }
                fg1Entered.await()

                // Concurrent foreground request on the same source must never block
                val fg2Job =
                    async {
                        SourceGate.withForeground(1L) {
                            fg2Entered.complete(Unit)
                            "fg2-ok"
                        }
                    }
                fg2Entered.await()
                assertEquals("fg2-ok", fg2Job.await())

                // Background on another source must proceed immediately
                val otherSourceBg =
                    SourceGate.withBackground(2L) {
                        "other-ok"
                    }
                assertEquals("other-ok", otherSourceBg)

                // Background on the busy source must wait until foreground completes
                val bg1Job =
                    launch {
                        SourceGate.awaitBackground(1L)
                        bg1Finished = true
                    }
                kotlinx.coroutines.delay(50)
                assertFalse(bg1Finished)

                releaseFg1.complete(Unit)
                fg1Job.join()
                bg1Job.join()
                assertTrue(bg1Finished)

                // Exceptions in foreground must always release the gate
                assertFailsWith<IllegalStateException> {
                    SourceGate.withForeground(3L) {
                        throw IllegalStateException("boom")
                    }
                }
                SourceGate.awaitBackground(3L)
            }
        }
}
