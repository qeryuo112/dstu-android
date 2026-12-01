package com.deepstudent.app.runtime.tools

import com.deepstudent.features.chat.backend.application.PreparedChatGeneration
import com.deepstudent.services.runtime.api.RuntimeTaskContext
import kotlinx.coroutines.sync.Mutex
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class S318FormalWiringTest {
    @Test
    fun preparedCollectorReceivesRuntimeTaskAndApprovalLane() {
        val scope = runScope()
        assertEquals(RuntimeTaskContext::class.java, scope.getMethod("getTaskContext").returnType)
        assertEquals(Mutex::class.java, scope.getMethod("getApprovalLane").returnType)
    }

    @Test
    fun preparedCollectorCanObserveAndPersistRoundsBeforeContinuing() {
        val operations = runScope().methods.map { it.name }.toSet()
        val expected = setOf("observeRequest", "reserveContinuation", "reserveToolBatch", "publishToolBatch")
        assertTrue("Missing generation round operations: ${expected - operations}", operations.containsAll(expected))
    }

    private fun runScope(): Class<*> {
        val collect = PreparedChatGeneration::class.java.methods.single { it.name == "collect" }
        val scope = collect.parameterTypes.singleOrNull { it.simpleName == "ChatGenerationRunScope" }
        assertNotNull("PreparedChatGeneration.collect must receive ChatGenerationRunScope", scope)
        return checkNotNull(scope)
    }
}
