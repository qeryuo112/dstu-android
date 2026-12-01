package com.deepstudent.features.chat.backend.application

import com.deepstudent.core.common.id.TaskId
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ChatVariantLifecycleTest {
    @Test fun cancellationBetweenRegistrationAndStartIsDeliveredToTheVariant() = runTest {
        val lifecycle = ChatVariantLifecycle()
        val address = ChatVariantAddress(TaskId.parse("task_pending"), "sess_a", "var_a")
        lifecycle.register(address).use { slot ->
            assertTrue(lifecycle.cancel(address))
            assertFalse(lifecycle.cancel(address))
            slot.execute { cancelled -> assertTrue(cancelled()) }
        }
        assertFalse(lifecycle.cancel(address))
    }

    @Test fun cancellingOneScopeDoesNotStopSiblingOrAddressAnotherSession() = runTest {
        val lifecycle = ChatVariantLifecycle()
        val task = TaskId.parse("task_variants")
        val a = ChatVariantAddress(task, "sess_a", "var_a")
        val b = ChatVariantAddress(task, "sess_a", "var_b")
        val firstEntered = CompletableDeferred<Unit>()
        val secondPass = CompletableDeferred<Unit>()
        val finished = mutableMapOf<String, String>()
        kotlinx.coroutines.coroutineScope {
            val left = lifecycle.register(a)
            val right = lifecycle.register(b)
            val first = launch {
                left.use {
                    it.execute { cancelled ->
                        try {
                            firstEntered.complete(Unit)
                            awaitCancellation()
                        } finally {
                            finished[a.variantId] = if (cancelled()) "cancelled" else "interrupted"
                        }
                    }
                }
            }
            val second = launch {
                right.use {
                    it.execute {
                        secondPass.await()
                        finished[b.variantId] = "success"
                    }
                }
            }
            firstEntered.await()
            assertFalse(lifecycle.cancel(a.copy(sessionId = "sess_other")))
            assertTrue(lifecycle.cancel(a))
            secondPass.complete(Unit)
            first.join()
            second.join()
        }
        assertEquals(mapOf("var_a" to "cancelled", "var_b" to "success"), finished)
        assertFalse(lifecycle.cancel(a))
    }
}
