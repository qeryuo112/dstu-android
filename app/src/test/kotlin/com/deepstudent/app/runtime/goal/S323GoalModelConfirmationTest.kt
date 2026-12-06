package com.deepstudent.app.runtime.goal

import com.deepstudent.core.common.json.JsonValue
import com.deepstudent.features.chat.api.ChatGenerationModel
import com.deepstudent.features.chat.api.ChatModelConfirmation
import com.deepstudent.features.chat.api.goal.ChatGoalStatus
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Test
import java.nio.file.Files

class S323GoalModelConfirmationTest {
    private val root = Files.createTempDirectory("s323-goal-confirmation").toFile()
    private val base = S323_ENDPOINT.removeSuffix("/chat/completions")
    private val name = "s323-synthetic-confirmation-only-7251"

    @After fun cleanup() {
        root.deleteRecursively()
    }

    @Test fun matchingConfirmationSurvivesTheFollowingWake() = runBlocking {
        withS323GoalRuntime(root, listOf(s323Text("first synthetic turn"), s323Text("second synthetic turn"))) { runtime, _ ->
            runtime.goals.create(S323_SESSION, "synthetic goal", 14L, model(ChatModelConfirmation(base, name, 32_768)))
            runtime.drain()
            val goal = checkNotNull(runtime.goals.get(S323_SESSION))
            val accounting = goal.accounting
            val requests = runtime.network.requests
            assertEquals(
                "requests=$requests, wakes=${accounting.continuationCount}, tokens=${accounting.tokensUsed}",
                ChatGoalStatus.BUDGET_LIMITED,
                goal.status,
            )
            assertEquals(2, requests)
            assertEquals(2L, accounting.continuationCount)
            assertEquals(14L, accounting.tokensUsed)
        }
    }

    @Test fun confirmationForAnotherEndpointDoesNotAuthorizeTheModel() = runBlocking {
        assertRejected(ChatModelConfirmation("https://other.s323.example.test/v1", name, 32_768))
    }

    @Test fun confirmationForAnotherModelDoesNotAuthorizeTheEndpoint() = runBlocking {
        assertRejected(ChatModelConfirmation(base, "$name-other", 32_768))
    }

    private suspend fun assertRejected(confirmation: ChatModelConfirmation) {
        withS323GoalRuntime(root, emptyList()) { runtime, _ ->
            runtime.goals.create(S323_SESSION, "synthetic goal", 14L, model(confirmation))
            runtime.drain()
            val goal = checkNotNull(runtime.goals.get(S323_SESSION))
            assertEquals(ChatGoalStatus.BLOCKED, goal.status)
            assertEquals(0, runtime.network.requests)
            assertEquals(0L, goal.accounting.continuationCount)
            assertEquals(0L, goal.accounting.tokensUsed)
        }
    }

    private fun model(confirmation: ChatModelConfirmation): ChatGenerationModel {
        val route = JsonValue.parseObject(
            """{
            "vendor":{"id":"vendor","providerType":"custom","name":"host fixture","baseUrl":"$base",
              "authMode":"none","protocol":"openai_chat_completions","headers":{}},
            "profile":{"id":"cfg_goal","vendorId":"vendor","model":"$name",
              "label":"goal fixture","adapter":"general","protocol":"openai_chat_completions",
              "parameters":{"maxOutputTokens":512,"temperature":0,"extraBody":{}},"reasoning":{},"enabled":true,"status":"active","isBuiltin":false,
              "capabilities":{"text":true,"streaming":true,"tools":true,"images":false,"audio":false,"video":false},
              "features":{"reasoning":false,"embeddings":false,"imageGeneration":false,"reranking":false,"favorite":false}}}
            """.trimIndent(),
        )
        return ChatGenerationModel(name, "cfg_goal", route, confirmation = confirmation)
    }
}
