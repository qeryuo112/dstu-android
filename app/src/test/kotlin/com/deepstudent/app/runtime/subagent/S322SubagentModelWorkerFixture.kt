package com.deepstudent.app.runtime.subagent

import com.deepstudent.app.runtime.MainChatModel
import com.deepstudent.app.runtime.ProviderReplayNetwork
import com.deepstudent.app.runtime.ProviderReplayPeer
import com.deepstudent.app.runtime.ProviderReplayReply
import com.deepstudent.core.common.id.TaskId
import com.deepstudent.features.chat.api.subagent.SubagentQuota
import com.deepstudent.features.chat.api.subagent.SubagentRequest
import com.deepstudent.features.chat.api.subagent.SubagentRun
import com.deepstudent.features.chat.api.subagent.SubagentTask
import com.deepstudent.features.chat.api.subagent.SubagentWork
import com.deepstudent.platform.network.NetworkLog
import com.deepstudent.platform.network.NetworkPhase
import com.deepstudent.platform.network.OkHttpNetworkTransport
import com.deepstudent.services.providers.api.AuthMode
import com.deepstudent.services.providers.api.CredentialReference
import com.deepstudent.services.providers.api.ModelCapabilities
import com.deepstudent.services.providers.api.ModelParameters
import com.deepstudent.services.providers.api.ModelProfile
import com.deepstudent.services.providers.api.ModelRuntime
import com.deepstudent.services.providers.api.ProviderCallAccess
import com.deepstudent.services.providers.api.ProviderCredential
import com.deepstudent.services.providers.api.ProviderResult
import com.deepstudent.services.providers.api.ProviderSelection
import com.deepstudent.services.providers.api.ProviderUsage
import com.deepstudent.services.providers.api.VendorConfig
import com.deepstudent.services.providers.api.VendorConnection
import com.deepstudent.services.providers.api.VendorIdentity
import com.deepstudent.services.providers.backend.ProviderConfigResolver
import com.deepstudent.services.providers.data.OpenAiChatProviderFactory
import java.util.concurrent.CopyOnWriteArrayList

internal suspend fun withS322ModelWorker(reply: ProviderReplayReply, block: suspend S322SubagentModelWorkerFixture.() -> Unit) {
    ProviderReplayPeer(reply).use { peer -> S322SubagentModelWorkerFixture(peer).use { it.block() } }
}

internal class S322SubagentModelWorkerFixture(val peer: ProviderReplayPeer) : AutoCloseable {
    val phases = CopyOnWriteArrayList<NetworkPhase>()
    val usage = CopyOnWriteArrayList<MainSubagentModelUsage>()
    private val network = ProviderReplayNetwork("$BASE$S322_PATH", peer, OkHttpNetworkTransport(NetworkLog { phases += it.phase }))
    val requests: Int get() = network.requests
    private val factory = OpenAiChatProviderFactory(network)
    private val access = ProviderCallAccess(
        credentials = { reference ->
            check(reference == CREDENTIAL)
            ProviderResult.Success(ProviderCredential.takeOwnership(S322_TEST_KEY.toByteArray()))
        },
        adapters = { factory },
    )
    val worker = MainSubagentModelWorker(parentModel(), ProviderConfigResolver(), access) { usage.add(it) }

    private fun parentModel(): MainChatModel {
        val vendor =
            VendorConfig(VendorIdentity("s322-vendor", "openai"), VendorConnection("$BASE/v1", AuthMode.BEARER_API_KEY, CREDENTIAL))
        val profile = ModelProfile("s322-profile", vendor.id, S322_MODEL)
        val runtime = ModelRuntime(
            capabilities = ModelCapabilities(tools = true, images = true, audio = true, video = true),
            parameters = ModelParameters(
                maxOutputTokens = 256,
                temperature = 0.4,
                topP = 0.6,
                extraBody = mapOf("max_tokens" to "999999", "exec" to "synthetic-only", "parent_note" to "parent-private-marker"),
                typedExtraBody = mapOf("tools" to "[]", "tool_choice" to "\"auto\"", "image_url" to "\"data:image/png;base64,AAAA\""),
            ),
            contextWindow = 512,
        )
        return MainChatModel(ProviderSelection(vendor, profile, runtime), 256) { it.codePointCount(0, it.length) }
    }

    override fun close() = network.close()

    private companion object {
        const val BASE = "https://s322-provider.invalid"
        val CREDENTIAL = CredentialReference("s322-synthetic-ref")
    }
}

internal fun s322ModelWork(): SubagentWork {
    val request = SubagentRequest("s322-request", SubagentTask.MODEL, S322_DESCRIPTION, SubagentQuota(200uL, 0, 15_000))
    val run = SubagentRun("s322-run", TaskId.parse("s322-child-task"), "s322-child-session", request.key)
    return SubagentWork(run, request.kind, 1, request.quota, request.description)
}

internal fun s322Finish(reason: String) = """{"choices":[{"index":0,"delta":{},"finish_reason":"$reason"}]}"""

internal const val S322_DESCRIPTION = "请把本次事项浓缩成一句。"
internal const val S322_MODEL = "s322-fixture-model"
internal const val S322_PATH = "/v1/chat/completions"
internal const val S322_TEST_KEY = "s322-fixture-only-key"
internal const val S322_USAGE_FRAME = """{"choices":[],"usage":{"prompt_tokens":30,"completion_tokens":5,"total_tokens":35}}"""
internal val S322_REPORTED_USAGE = ProviderUsage(inputTokens = 30, outputTokens = 5, totalTokens = 35)
