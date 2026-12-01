package com.deepstudent.features.chat.backend.application.tools

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CancellationException
import java.util.concurrent.atomic.AtomicInteger

class OrderedToolRoundTest {
    @Test fun boundedWindowReleasesHeadSlotOnlyAfterHeadCompletes() = roundTest {
        val round = OrderedToolRound(parallelism = 2)
        val probe = Probe()
        val aStarted = CompletableDeferred<Unit>()
        val aReleased = CompletableDeferred<Unit>()
        val bFinished = CompletableDeferred<Unit>()
        val cStarted = CompletableDeferred<Unit>()
        val results = async {
            round.run(
                listOf(
                    read {
                        probe.track {
                            aStarted.complete(Unit)
                            aReleased.await()
                            "A"
                        }
                    },
                    read {
                        aStarted.await()
                        probe.track {
                            "B"
                        }.also { bFinished.complete(Unit) }
                    },
                    read {
                        assertTrue("C starts only after A and B finished", bFinished.isCompleted)
                        cStarted.complete(Unit)
                        "C"
                    },
                ),
            )
        }
        bFinished.await()
        assertNull(
            "C must not start while the head read is still suspended",
            withTimeoutOrNull(OBSERVE_MILLIS) { cStarted.await() },
        )
        aReleased.complete(Unit)
        assertEquals(listOf("A", "B", "C"), withTimeout(TEST_TIMEOUT_MILLIS) { results.await() })
        assertEquals(2, probe.peak())
    }

    @Test fun parallelismOneRunsEveryItemSerially() = roundTest {
        val round = OrderedToolRound(parallelism = 1)
        val probe = Probe()
        val aStarted = CompletableDeferred<Unit>()
        val aReleased = CompletableDeferred<Unit>()
        val bStarted = CompletableDeferred<Unit>()
        val results = async {
            round.run(
                listOf(
                    read {
                        probe.track {
                            aStarted.complete(Unit)
                            aReleased.await()
                            "A"
                        }
                    },
                    read {
                        bStarted.complete(Unit)
                        "B"
                    },
                ),
            )
        }
        aStarted.await()
        assertNull(
            "width 1 must not start the second read",
            withTimeoutOrNull(OBSERVE_MILLIS) { bStarted.await() },
        )
        aReleased.complete(Unit)
        assertEquals(listOf("A", "B"), withTimeout(TEST_TIMEOUT_MILLIS) { results.await() })
        assertEquals(1, probe.peak())
    }

    @Test fun serialWriteRunsBetweenCompletedParallelSegments() = roundTest {
        val round = OrderedToolRound(parallelism = 2)
        val aStarted = CompletableDeferred<Unit>()
        val aReleased = CompletableDeferred<Unit>()
        val aFinished = CompletableDeferred<Unit>()
        val bFinished = CompletableDeferred<Unit>()
        val wStarted = CompletableDeferred<Unit>()
        val wReleased = CompletableDeferred<Unit>()
        val wFinished = CompletableDeferred<Unit>()
        val cStarted = CompletableDeferred<Unit>()
        val results = async {
            round.run(
                listOf(
                    read {
                        aStarted.complete(Unit)
                        try {
                            aReleased.await()
                            "A"
                        } finally {
                            aFinished.complete(Unit)
                        }
                    },
                    read {
                        aStarted.await()
                        try {
                            "B"
                        } finally {
                            bFinished.complete(Unit)
                        }
                    },
                    write("note/a") {
                        assertTrue("write waits for the whole read segment", aFinished.isCompleted && bFinished.isCompleted)
                        wStarted.complete(Unit)
                        try {
                            wReleased.await()
                            "W"
                        } finally {
                            wFinished.complete(Unit)
                        }
                    },
                    read {
                        assertTrue("read after write waits for the write", wFinished.isCompleted)
                        cStarted.complete(Unit)
                        "C"
                    },
                ),
            )
        }
        bFinished.await()
        assertNull("write must wait for the whole parallel segment", withTimeoutOrNull(OBSERVE_MILLIS) { wStarted.await() })
        aReleased.complete(Unit)
        withTimeout(TEST_TIMEOUT_MILLIS) { wStarted.await() }
        assertNull("read after write must wait for the write", withTimeoutOrNull(OBSERVE_MILLIS) { cStarted.await() })
        wReleased.complete(Unit)
        assertEquals(listOf("A", "B", "W", "C"), withTimeout(TEST_TIMEOUT_MILLIS) { results.await() })
    }

    @Test fun sameResourceReadsOverlapAndHoldOffWriter() = roundTest {
        val round = OrderedToolRound(parallelism = 4)
        val r1Started = CompletableDeferred<Unit>()
        val r1Released = CompletableDeferred<Unit>()
        val r2Started = CompletableDeferred<Unit>()
        val r2Released = CompletableDeferred<Unit>()
        val reads = async {
            round.run(
                listOf(
                    keyedRead("note/a") {
                        r1Started.complete(Unit)
                        r1Released.await()
                        "R1"
                    },
                    keyedRead("note/a") {
                        r2Started.complete(Unit)
                        r2Released.await()
                        "R2"
                    },
                ),
            )
        }
        r1Started.await()
        r2Started.await()
        val writerStarted = CompletableDeferred<Unit>()
        val writer = async {
            round.run(
                listOf(
                    write("note/a") {
                        writerStarted.complete(Unit)
                        "W"
                    },
                ),
            )
        }
        assertNull("writer must wait for both readers", withTimeoutOrNull(OBSERVE_MILLIS) { writerStarted.await() })
        r1Released.complete(Unit)
        r2Released.complete(Unit)
        assertEquals(listOf("W"), withTimeout(TEST_TIMEOUT_MILLIS) { writer.await() })
        assertEquals(listOf("R1", "R2"), withTimeout(TEST_TIMEOUT_MILLIS) { reads.await() })
    }

    @Test fun activeWriteBlocksSameResourceButNotOtherResources() = roundTest {
        val round = OrderedToolRound(parallelism = 4)
        val writeStarted = CompletableDeferred<Unit>()
        val writeReleased = CompletableDeferred<Unit>()
        val writer = async {
            round.run(
                listOf(
                    write("note/a") {
                        writeStarted.complete(Unit)
                        writeReleased.await()
                        "W"
                    },
                ),
            )
        }
        writeStarted.await()
        val blockedReadStarted = CompletableDeferred<Unit>()
        val blockedRead = async {
            round.run(
                listOf(
                    serialRead("note/a") {
                        blockedReadStarted.complete(Unit)
                        "R"
                    },
                ),
            )
        }
        val blockedWriteStarted = CompletableDeferred<Unit>()
        val blockedWrite = async {
            round.run(
                listOf(
                    write("note/a") {
                        blockedWriteStarted.complete(Unit)
                        "W2"
                    },
                ),
            )
        }
        assertNull("read on a written resource must wait", withTimeoutOrNull(OBSERVE_MILLIS) { blockedReadStarted.await() })
        assertNull("a second write on the same resource must wait", withTimeoutOrNull(OBSERVE_MILLIS) { blockedWriteStarted.await() })
        val otherResource = async { round.run(listOf(serialRead("note/b") { "R-other" })) }
        assertEquals(listOf("R-other"), withTimeout(TEST_TIMEOUT_MILLIS) { otherResource.await() })
        writeReleased.complete(Unit)
        assertEquals(listOf("W"), withTimeout(TEST_TIMEOUT_MILLIS) { writer.await() })
        assertEquals(listOf("W2"), withTimeout(TEST_TIMEOUT_MILLIS) { blockedWrite.await() })
        assertEquals(listOf("R"), withTimeout(TEST_TIMEOUT_MILLIS) { blockedRead.await() })
    }

    @Test fun concurrentWritesOnSameResourceAreMutuallyExclusive() = roundTest {
        val round = OrderedToolRound(parallelism = 4)
        val probe = Probe()
        val firstStarted = CompletableDeferred<Unit>()
        val firstReleased = CompletableDeferred<Unit>()
        val secondStarted = CompletableDeferred<Unit>()
        val first = launch {
            round.run(
                listOf(
                    write("note/a") {
                        firstStarted.complete(Unit)
                        firstReleased.await()
                        probe.track { "W1" }
                    },
                ),
            )
        }
        firstStarted.await()
        val second = launch {
            round.run(
                listOf(
                    write("note/a") {
                        secondStarted.complete(Unit)
                        probe.track { "W2" }
                    },
                ),
            )
        }
        assertNull("second writer must wait", withTimeoutOrNull(OBSERVE_MILLIS) { secondStarted.await() })
        firstReleased.complete(Unit)
        withTimeout(TEST_TIMEOUT_MILLIS) { first.join() }
        withTimeout(TEST_TIMEOUT_MILLIS) { second.join() }
        assertEquals(1, probe.peak())
    }

    @Test fun parentCancellationRunsSiblingFinallyAndPublishesNothing() = roundTest {
        val round = OrderedToolRound(parallelism = 2)
        val aStarted = CompletableDeferred<Unit>()
        val aFinished = CompletableDeferred<Unit>()
        val bStarted = CompletableDeferred<Unit>()
        val bFinished = CompletableDeferred<Unit>()
        val cStarted = CompletableDeferred<Unit>()
        var published: List<String>? = null
        val parent = launch {
            published = round.run(
                listOf(
                    read {
                        aStarted.complete(Unit)
                        try {
                            awaitCancellation()
                        } finally {
                            aFinished.complete(Unit)
                        }
                    },
                    read {
                        bStarted.complete(Unit)
                        try {
                            awaitCancellation()
                        } finally {
                            bFinished.complete(Unit)
                        }
                    },
                    read {
                        cStarted.complete(Unit)
                        "C"
                    },
                ),
            )
        }
        aStarted.await()
        bStarted.await()
        assertNull("C must not start before the head completes", withTimeoutOrNull(OBSERVE_MILLIS) { cStarted.await() })
        parent.cancelAndJoin()
        assertTrue("first sibling finally ran", aFinished.isCompleted)
        assertTrue("second sibling finally ran", bFinished.isCompleted)
        assertFalse("unstarted work stays unstarted", cStarted.isCompleted)
        assertNull("cancelled round publishes no result", published)
    }

    @Test fun cancelledLockWaiterLeavesNoPartialWritePermits() = roundTest {
        val round = OrderedToolRound(parallelism = 4)
        val r1Started = CompletableDeferred<Unit>()
        val r1Released = CompletableDeferred<Unit>()
        val r2Started = CompletableDeferred<Unit>()
        val r2Released = CompletableDeferred<Unit>()
        val readers = async {
            round.run(
                listOf(
                    keyedRead("note/a") {
                        r1Started.complete(Unit)
                        r1Released.await()
                        "R1"
                    },
                    keyedRead("note/a") {
                        r2Started.complete(Unit)
                        r2Released.await()
                        "R2"
                    },
                ),
            )
        }
        r1Started.await()
        r2Started.await()
        val writerStarted = CompletableDeferred<Unit>()
        val writerParent = launch {
            round.run(
                listOf(
                    write("note/a") {
                        writerStarted.complete(Unit)
                        "W"
                    },
                ),
            )
        }
        assertNull("writer waits for the reader permits", withTimeoutOrNull(OBSERVE_MILLIS) { writerStarted.await() })
        writerParent.cancelAndJoin()
        r1Released.complete(Unit)
        r2Released.complete(Unit)
        assertEquals(listOf("R1", "R2"), withTimeout(TEST_TIMEOUT_MILLIS) { readers.await() })
        val laterWrite = async { round.run(listOf(write("note/a") { "W-later" })) }
        assertEquals(listOf("W-later"), withTimeout(TEST_TIMEOUT_MILLIS) { laterWrite.await() })
    }

    @Test fun unexpectedFailureCancelsSiblingsAndPropagates() = roundTest {
        val round = OrderedToolRound(parallelism = 2)
        val siblingStarted = CompletableDeferred<Unit>()
        val siblingFinished = CompletableDeferred<Unit>()
        val outcome = runCatching {
            round.run(
                listOf(
                    read {
                        siblingStarted.await()
                        throw IllegalStateException("boom")
                    },
                    read {
                        siblingStarted.complete(Unit)
                        try {
                            awaitCancellation()
                        } finally {
                            siblingFinished.complete(Unit)
                        }
                    },
                ),
            )
        }
        assertTrue(outcome.exceptionOrNull() is IllegalStateException)
        assertTrue("sibling is awaited before the failure returns", siblingFinished.isCompleted)
    }

    @Test fun roundRejectsUnboundedDeclarationsBeforeStartingWork() = roundTest {
        val starts = AtomicInteger()
        assertTrue(runCatching { OrderedToolRound(parallelism = 0) }.exceptionOrNull() is IllegalArgumentException)
        assertTrue(runCatching { OrderedToolRound(parallelism = 5) }.exceptionOrNull() is IllegalArgumentException)
        val round = OrderedToolRound()
        val tooMany = List(129) { index ->
            read {
                starts.incrementAndGet()
                index
            }
        }
        assertTrue(runCatching { round.run(tooMany) }.exceptionOrNull() is IllegalArgumentException)
        val keylessWrite = listOf(ToolRoundWork(ToolRoundAccess.SERIAL_WRITE, null) { starts.incrementAndGet() })
        assertTrue(runCatching { round.run(keylessWrite) }.exceptionOrNull() is IllegalArgumentException)
        assertEquals("rejected rounds start no work", 0, starts.get())
    }

    @Test fun emptyRoundRunsNoWork() = roundTest {
        val round = OrderedToolRound()
        assertEquals(emptyList<String>(), round.run(emptyList<ToolRoundWork<String>>()))
    }

    @Test fun cancelledSerialReadStopsSuccessorAndReleasesResource() = roundTest {
        assertNoSuccessorAfterInternalCancellation(ToolRoundAccess.SERIAL_READ, resourceKey = null)
    }

    @Test fun cancelledSerialWriteStopsSuccessorAndReleasesResource() = roundTest {
        assertNoSuccessorAfterInternalCancellation(ToolRoundAccess.SERIAL_WRITE, resourceKey = "workspace.synthetic")
    }

    private suspend fun CoroutineScope.assertNoSuccessorAfterInternalCancellation(access: ToolRoundAccess, resourceKey: String?) {
        val round = OrderedToolRound(parallelism = 1)
        val successorStarts = AtomicInteger()
        val firstRan = CompletableDeferred<Unit>()
        val isolated = async {
            round.run(
                listOf(
                    ToolRoundWork(access, resourceKey) {
                        checkNotNull(currentCoroutineContext().job)
                            .cancel(CancellationException("intentional synthetic cancellation"))
                        firstRan.complete(Unit)
                        "first"
                    },
                    ToolRoundWork(access, resourceKey) {
                        successorStarts.incrementAndGet()
                        "second"
                    },
                ),
            )
        }
        val outcome = runCatching { withTimeout(TEST_TIMEOUT_MILLIS) { isolated.await() } }
        assertTrue("cancelled round must surface CancellationException", outcome.exceptionOrNull() is CancellationException)
        assertTrue("the declaring item ran", firstRan.isCompleted)
        assertEquals("a non-suspending successor must not start after the parent was cancelled", 0, successorStarts.get())

        val later = async { round.run(listOf(ToolRoundWork(access, resourceKey) { "later" })) }
        assertEquals(
            "a later round on the same resource must still acquire its lock and succeed",
            listOf("later"),
            withTimeout(TEST_TIMEOUT_MILLIS) { later.await() },
        )
    }

    private fun roundTest(block: suspend CoroutineScope.() -> Unit) = runTest {
        withContext(Dispatchers.Default) {
            withTimeout(TEST_TIMEOUT_MILLIS) { coroutineScope(block) }
        }
    }

    private fun <T> read(body: suspend () -> T) = ToolRoundWork(ToolRoundAccess.PARALLEL_READ, null) { body() }

    private fun <T> serialRead(key: String, body: suspend () -> T) = ToolRoundWork(ToolRoundAccess.SERIAL_READ, key) { body() }

    private fun <T> keyedRead(key: String, body: suspend () -> T) = ToolRoundWork(ToolRoundAccess.PARALLEL_READ, key) { body() }

    private fun <T> write(key: String, body: suspend () -> T) = ToolRoundWork(ToolRoundAccess.SERIAL_WRITE, key) { body() }

    private class Probe {
        private val active = AtomicInteger()
        private val peak = AtomicInteger()

        suspend fun <T> track(block: suspend () -> T): T {
            val now = active.incrementAndGet()
            peak.accumulateAndGet(now) { left, right -> maxOf(left, right) }
            try {
                return block()
            } finally {
                active.decrementAndGet()
            }
        }

        fun peak(): Int = peak.get()
    }

    private companion object {
        const val TEST_TIMEOUT_MILLIS = 15_000L
        const val OBSERVE_MILLIS = 300L
    }
}
