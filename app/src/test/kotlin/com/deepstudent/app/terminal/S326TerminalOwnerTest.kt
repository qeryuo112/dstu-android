package com.deepstudent.app.terminal

import com.deepstudent.features.terminal.api.TerminalCommandException
import com.deepstudent.features.terminal.api.TerminalFailure
import com.deepstudent.features.terminal.api.TerminalPhase
import com.deepstudent.features.terminal.api.TerminalSessionId
import com.deepstudent.features.terminal.backend.TerminalIdFactory
import com.deepstudent.features.terminal.backend.TerminalProcessFactory
import com.deepstudent.features.terminal.backend.TerminalProcessPort
import com.deepstudent.features.terminal.backend.TerminalSessionService
import com.deepstudent.features.terminal.data.OperitTerminalPlatform
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

class S326TerminalOwnerTest {
    @Test
    fun equalNamesInDifferentChatsNeverGrantForeignOrManualSessions() = withSessions { fixture ->
        val owner = fixture.owner
        val a = owner.openForAgent("chat-a", "same")
        val b = owner.openForAgent("chat-b", "same")
        val manual = owner.open()

        assertNotEquals(a, b)
        assertNull("another chat's screen must not be returned", owner.screenForAgent("chat-a", b))
        assertFalse(owner.closeForAgent("chat-a", b))
        assertNull(owner.screenForAgent("chat-b", manual))
        assertFalse(owner.closeForAgent("chat-b", manual))
        assertNotNull(owner.screenForAgent("chat-b", b))
        assertNotNull(owner.observe(manual))
        assertEquals(a, owner.openForAgent("chat-a", "same"))
        assertEquals(listOf(a, b, manual), owner.sessions.value.map { it.id })
    }

    @Test
    fun explicitTakeoverRevokesOnlyItsIdUntilHumanClosesIt() = withSessions { fixture ->
        val owner = fixture.owner
        val target = owner.openForAgent("chat-a", "target")
        val other = owner.openForAgent("chat-a", "other")

        assertTrue(owner.takeOver(target))
        assertNull("handed-off screen must not be returned", owner.screenForAgent("chat-a", target))
        assertFalse(owner.closeForAgent("chat-a", target))
        assertEquals(listOf(other), owner.agentOwned.value.map { it.id })
        assertNotNull(owner.screenForAgent("chat-a", other))
        assertFalse(owner.takeOver(target))
        val refused = assertThrows(TerminalCommandException::class.java) {
            runBlocking { owner.openForAgent("chat-a", "target") }
        }
        assertEquals(TerminalFailure.SESSION_CLOSED, refused.failure)
        assertEquals(listOf(target, other), owner.sessions.value.map { it.id })

        owner.write(target, "human input")
        assertEquals("human input", fixture.pty(target).output.toString(Charsets.UTF_8))
        assertEquals(0, fixture.pty(other).output.size())
        owner.close(target)
        assertNotEquals(target, owner.openForAgent("chat-a", "target"))
    }

    @Test
    fun viewingDoesNotClaimButWritingMutatesAndClaimsOnlyTheNamedPty() = withSessions { fixture ->
        val owner = fixture.owner
        val target = owner.openForAgent("chat-a", "write-me")
        val other = owner.openForAgent("chat-a", "leave-me")
        assertNotNull(owner.observe(target))
        assertNotNull(owner.screenForAgent("chat-a", target))

        owner.write(target, "human input")

        assertEquals("human input", fixture.pty(target).output.toString(Charsets.UTF_8))
        assertEquals(0, fixture.pty(other).output.size())
        assertNull(owner.screenForAgent("chat-a", target))
        assertFalse(owner.closeForAgent("chat-a", target))
        assertEquals(listOf(other), owner.agentOwned.value.map { it.id })
    }

    @Test
    fun interruptClaimsOnlyTheNamedPty() = withSessions { fixture ->
        val owner = fixture.owner
        val target = owner.openForAgent("chat-a", "interrupt-me")
        val other = owner.openForAgent("chat-a", "leave-me")

        owner.interrupt(target)

        assertEquals(listOf(3.toByte()), fixture.pty(target).output.toByteArray().toList())
        assertEquals(0, fixture.pty(other).output.size())
        assertNull(owner.screenForAgent("chat-a", target))
        assertFalse(owner.closeForAgent("chat-a", target))
        assertEquals(listOf(other), owner.agentOwned.value.map { it.id })
    }

    @Test
    fun humanTerminateFencesEvenThoughTheExitedScreenIsRetained() = withSessions { fixture ->
        val owner = fixture.owner
        val id = owner.openForAgent("chat-a", "end")

        owner.terminate(id)

        assertEquals(TerminalPhase.EXITED, owner.observe(id)?.value?.phase)
        assertNull(owner.screenForAgent("chat-a", id))
        assertFalse(owner.closeForAgent("chat-a", id))
        assertTrue(owner.agentOwned.value.isEmpty())
        owner.close(id)
        assertFalse(owner.takeOver(id))
        assertNull(owner.observe(id))
    }

    @Test
    fun naturalExitReportsItsStatusWithoutStartingAnotherPty() = withSessions { fixture ->
        val owner = fixture.owner
        val id = owner.openForAgent("chat-a", "exiting")
        fixture.pty(id).exit(37)
        withTimeout(5_000) { requireNotNull(owner.observe(id)).first { it.phase == TerminalPhase.EXITED } }

        val screen = owner.screenForAgent("chat-a", id)
        assertEquals(TerminalPhase.EXITED, screen?.phase)
        assertEquals(37, screen?.exitCode)
        assertEquals(id, owner.openForAgent("chat-a", "exiting"))
        assertEquals(listOf(id), owner.sessions.value.map { it.id })
        assertTrue(owner.closeForAgent("chat-a", id))
        assertFalse(owner.closeForAgent("chat-a", id))
    }

    @Test
    fun invalidNamesAreRefusedBeforeAProcessIsStarted() = withSessions { fixture ->
        val owner = fixture.owner
        for (name in listOf("", "a b", "中", "a/b", "x".repeat(41))) {
            assertThrows(IllegalArgumentException::class.java) {
                runBlocking { owner.openForAgent("chat-a", name) }
            }
        }
        assertTrue(owner.sessions.value.isEmpty())
        val allowed = "x".repeat(36) + "-.0_"
        val id = owner.openForAgent("chat-a", allowed)
        assertEquals(listOf(AgentTerminalSession(id, allowed)), owner.agentOwned.value)
    }

    @Test
    fun capCountsHandedOffRecordsAndReclaimsMissingIds() = withSessions { fixture ->
        val owner = fixture.owner
        val retained = (1..8).map { owner.openForAgent("chat-$it", "session") }
        assertTrue(owner.takeOver(retained.first()))
        assertThrows(IllegalStateException::class.java) {
            runBlocking { owner.openForAgent("chat-9", "session") }
        }
        assertEquals(retained, owner.sessions.value.map { it.id })

        fixture.service.close(retained.last())
        val next = owner.openForAgent("chat-9", "session")
        assertEquals(retained.dropLast(1) + next, owner.sessions.value.map { it.id })
        assertEquals(retained.drop(1).dropLast(1) + next, owner.agentOwned.value.map { it.id })
    }

    @Test
    fun cancellationInsideDelegateOpenReapsOnlyTheUndeliveredPty() {
        val enteredStart = CompletableDeferred<Unit>()
        val finishStart = CountDownLatch(1)
        withSessions(onStart = { ordinal ->
            if (ordinal == 2) {
                enteredStart.complete(Unit)
                check(finishStart.await(10, TimeUnit.SECONDS)) { "Test did not release the PTY start gate" }
            }
        }) { fixture ->
            val owner = fixture.owner
            val existing = owner.openForAgent("chat-a", "existing")
            var received: TerminalSessionId? = null
            val open = launch { received = owner.openForAgent("chat-a", "new") }
            try {
                withTimeout(5_000) { enteredStart.await() }
                open.cancel()
            } finally {
                finishStart.countDown()
            }
            open.join()

            assertNull(received)
            assertEquals("cancelled open leaked a PTY", listOf(existing), owner.sessions.value.map { it.id })
            assertTrue(fixture.pty(TerminalSessionId("pty-2")).closed)
            assertFalse(fixture.pty(existing).closed)
            assertEquals(existing, owner.openForAgent("chat-a", "existing"))
        }
    }

    @Test
    fun alreadyCancelledReuseCannotDeliverOrCloseAnExistingSession() = withSessions { fixture ->
        val owner = fixture.owner
        val id = owner.openForAgent("chat-a", "existing")
        var received: TerminalSessionId? = null
        launch {
            cancel()
            received = owner.openForAgent("chat-a", "existing")
        }.join()

        assertNull(received)
        assertEquals(listOf(id), owner.sessions.value.map { it.id })
        assertFalse(fixture.pty(id).closed)
        assertNotNull(owner.screenForAgent("chat-a", id))
    }

    private fun withSessions(onStart: (Int) -> Unit = {}, block: suspend CoroutineScope.(Fixture) -> Unit): Unit = runBlocking {
        val fixture = Fixture(onStart)
        try {
            block(fixture)
        } finally {
            fixture.service.shutdown()
        }
    }

    private class Fixture(onStart: (Int) -> Unit) {
        private val allocated = AtomicInteger()
        private val processes = ConcurrentHashMap<TerminalSessionId, RecordingPty>()
        val service = TerminalSessionService(
            ids = TerminalIdFactory { "pty-${allocated.incrementAndGet()}" },
            processes = TerminalProcessFactory {
                val ordinal = allocated.get()
                RecordingPty().also {
                    processes[TerminalSessionId("pty-$ordinal")] = it
                    onStart(ordinal)
                }
            },
            screens = OperitTerminalPlatform(File(".")).screenFactory(),
        )
        val owner = MainAgentTerminalSessions(service)

        fun pty(id: TerminalSessionId): RecordingPty = processes.getValue(id)
    }

    private class RecordingPty : TerminalProcessPort {
        private val exited = CompletableFuture<Int>()

        @Volatile var closed = false
            private set
        override val input = ByteArrayInputStream(byteArrayOf())
        override val output = ByteArrayOutputStream()

        override fun resize(rows: Int, columns: Int): Boolean = true
        override fun interrupt() = output.write(3)
        override fun terminate() = exit(137)
        override fun awaitExit(): Int = exited.get()
        override fun close() {
            closed = true
            terminate()
        }

        fun exit(code: Int) {
            exited.complete(code)
        }
    }
}
