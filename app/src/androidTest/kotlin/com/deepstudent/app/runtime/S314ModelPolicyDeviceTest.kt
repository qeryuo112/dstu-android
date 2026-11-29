package com.deepstudent.app.runtime

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.deepstudent.app.DstuApplication
import com.deepstudent.core.common.json.JsonValue
import com.deepstudent.features.chat.api.ChatAttachmentOptions
import com.deepstudent.features.chat.api.ChatDraft
import com.deepstudent.features.chat.api.ChatModelConfirmation
import com.deepstudent.features.chat.api.ChatStreamPhase
import com.deepstudent.features.chat.api.ChatStreamRequest
import com.deepstudent.features.workspace.api.OpenPanel
import com.deepstudent.features.workspace.api.WorkspacePanelKeys
import com.deepstudent.services.providers.api.AuthMode
import com.deepstudent.services.providers.api.ModelProfile
import com.deepstudent.services.providers.api.ProviderFailureCode
import com.deepstudent.services.providers.api.ProviderMessage
import com.deepstudent.services.providers.api.ProviderProtocol
import com.deepstudent.services.providers.api.ProviderResult
import com.deepstudent.services.providers.api.ProviderRole
import com.deepstudent.services.providers.api.ProviderSelection
import com.deepstudent.services.providers.api.VendorConfig
import com.deepstudent.services.providers.api.VendorConnection
import com.deepstudent.services.providers.api.VendorIdentity
import com.deepstudent.services.providers.api.VendorProtocolDefaults
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.net.InetAddress
import java.util.concurrent.TimeUnit

@RunWith(AndroidJUnit4::class)
class S314ModelPolicyDeviceTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val app get() = DstuApplication.from(instrumentation.targetContext)

    @Before fun isolatedTarget() {
        assertEquals("com.deepstudent.app.s2device", instrumentation.targetContext.packageName)
    }

    @Test fun unknownModelWithoutConfirmationCannotSend(): Unit = runBlocking {
        peer { server, endpoint ->
            val request = ChatStreamRequest(endpoint, "合成测试", model = MODEL)
            val task = app.runtime().chatStreams.start(request)
            assertEquals(ChatStreamPhase.Failed, terminal(task))
            assertEquals(0, server.requestCount)
        }
    }

    @Test fun explicitModelConfirmationSurvivesDraftReopenAndAllowsSending(): Unit = runBlocking {
        peer { server, endpoint ->
            val workspace = app.workspace()
            val panel = workspace.workspace.open(OpenPanel(WorkspacePanelKeys.Chat)).id
            val drafts = workspace.chatDrafts(panel)
            val accepted = ChatModelConfirmation(endpoint, MODEL, 32_768)
            drafts.save(ChatDraft(endpoint, "已确认的合成请求", MODEL, confirmation = accepted))
            val saved = app.workspace().chatDrafts(panel).load()
            assertEquals(accepted, saved.confirmation)
            val task = drafts.submit(saved)
            assertEquals(ChatStreamPhase.Completed, terminal(task))
            assertNotNull(server.takeRequest(5, TimeUnit.SECONDS))
            assertEquals(1, server.requestCount)
        }
    }

    @Test fun tinyConfirmedInputBudgetStopsBeforeAnyNetwork(): Unit = runBlocking {
        peer { server, endpoint ->
            val confirmation = ChatModelConfirmation(endpoint, MODEL, 32_768, inputLimit = 1)
            val request = ChatStreamRequest(endpoint, "上下文必然超过一个 token", model = MODEL, confirmation = confirmation)
            val task = app.runtime().chatStreams.start(request)
            assertEquals(ChatStreamPhase.Failed, terminal(task))
            assertEquals(0, server.requestCount)
        }
    }

    @Test fun confirmationDoesNotTransferToAChangedModel(): Unit = runBlocking {
        peer { server, endpoint ->
            val confirmation = ChatModelConfirmation(endpoint, MODEL, 32_768)
            val request = ChatStreamRequest(endpoint, "不沿用旧确认", model = "$MODEL-changed", confirmation = confirmation)
            val task = app.runtime().chatStreams.start(request)
            assertEquals(ChatStreamPhase.Failed, terminal(task))
            assertEquals(0, server.requestCount)
        }
    }

    @Test fun verifiedDirectoryModelSendsWithoutManualConfirmation(): Unit = runBlocking {
        peer { server, endpoint ->
            val task = app.runtime().chatStreams.start(ChatStreamRequest(endpoint, "已登记模型", model = "glm-4.5v"))
            assertEquals(ChatStreamPhase.Completed, terminal(task))
            val request = checkNotNull(server.takeRequest(5, TimeUnit.SECONDS))
            val json = JsonValue.parseObject(request.body.readUtf8())
            assertEquals(JsonValue.text("glm-4.5v"), json["model"])
            assertEquals(8_192L, (json["max_tokens"] as JsonValue.Number).asLongOrNull())
        }
    }

    @Test fun differentEndpointAndMediaFlagsRequireFreshConfirmation(): Unit = runBlocking {
        peer { server, endpoint ->
            val confirmation = ChatModelConfirmation(endpoint, MODEL, 32_768, images = true)
            val changed = ChatStreamRequest("$endpoint/changed", "其他端点", model = MODEL, confirmation = confirmation)
            assertEquals(ChatStreamPhase.Failed, terminal(app.runtime().chatStreams.start(changed)))
            val media = changed.copy(endpoint = endpoint, attachments = ChatAttachmentOptions(emptyList(), images = false, audio = false))
            assertEquals(ChatStreamPhase.Failed, terminal(app.runtime().chatStreams.start(media)))
            assertEquals(0, server.requestCount)
        }
    }

    @Test fun openAiVocabularyIsUsedInTheApplicationSendPath(): Unit = runBlocking {
        MockWebServer().use { server ->
            server.start(InetAddress.getByName("127.0.0.1"), 0)
            repeat(2) { server.enqueue(MockResponse().setHeader("Content-Type", "text/event-stream").setBody(RESPONSES_REPLY)) }
            val selection = responsesTarget(server.url("/v1").toString())
            val conversations = app.runtime().providers.conversations
            val text = "a".repeat(12_000)
            val small = ChatModelConfirmation(selection.vendor.baseUrl, selection.profile.model, 32_768, inputLimit = 2_400)
            val rejected = conversations.call(vocabularyTurn(selection, text, "sampled-reject", small))
            assertEquals(ProviderFailureCode.CONTEXT_WINDOW_EXCEEDED, (rejected as? ProviderResult.Failure)?.failure?.code)
            assertEquals(0, server.requestCount)

            val bounded = small.copy(inputLimit = 3_800)
            val sampled = conversations.call(vocabularyTurn(selection, text, "sampled", bounded))
            assertEquals("ack", (sampled as ProviderResult.Success).value.text)
            assertEquals(1, server.requestCount)

            val precise = conversations.call(vocabularyTurn(selection, "短文本", "precise", bounded))
            assertEquals("ack", (precise as ProviderResult.Success).value.text)
            assertEquals(2, server.requestCount)
            repeat(2) { assertEquals("/v1/responses", server.takeRequest(5, TimeUnit.SECONDS)?.path) }
        }
    }

    private fun responsesTarget(endpoint: String): ProviderSelection {
        val vendor = VendorConfig(
            VendorIdentity("s314-openai", "openai"),
            VendorConnection(endpoint, AuthMode.NONE),
            VendorProtocolDefaults(ProviderProtocol.OPENAI_RESPONSES, supportsOpenaiResponses = true),
        )
        return ProviderSelection(vendor, ModelProfile("s314-profile", vendor.id, "gpt-4o"))
    }

    private fun vocabularyTurn(target: ProviderSelection, prompt: String, session: String, confirmation: ChatModelConfirmation) =
        MainProviderTurn(target, "sess_s314_$session", ProviderMessage(ProviderRole.USER, prompt), confirmation = confirmation)

    private suspend fun terminal(task: com.deepstudent.core.common.id.TaskId) = withTimeout(15_000) {
        app.runtime().chatStreams.observe(task).first { it.phase != ChatStreamPhase.Running }.phase
    }

    private suspend fun peer(block: suspend (MockWebServer, String) -> Unit) {
        MockWebServer().use { peer ->
            peer.start(InetAddress.getByName("127.0.0.1"), 0)
            peer.enqueue(MockResponse().setHeader("Content-Type", "text/event-stream").setBody(REPLY))
            block(peer, peer.url("/v1/chat/completions").toString())
        }
    }

    private companion object {
        const val MODEL = "s314-unregistered-synthetic-model"
        const val REPLY = "data: {\"choices\":[{\"delta\":{\"content\":\"ack\"}}]}\n\ndata: [DONE]\n\n"
        const val RESPONSES_REPLY = "data: {\"type\":\"response.completed\",\"response\":{\"status\":\"completed\",\"output\":[" +
            "{\"type\":\"message\",\"content\":[{\"type\":\"output_text\",\"text\":\"ack\"}]}]}}\n\n"
    }
}
