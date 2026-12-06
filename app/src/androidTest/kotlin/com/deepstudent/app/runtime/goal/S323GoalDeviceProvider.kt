package com.deepstudent.app.runtime.goal

import com.deepstudent.app.runtime.ProviderReplayCapture
import com.deepstudent.app.runtime.ProviderReplayReply
import com.deepstudent.app.runtime.fixtureModel
import com.deepstudent.app.runtime.tools.s318Sse
import com.deepstudent.core.common.json.JsonValue
import com.deepstudent.features.chat.api.ChatGenerationModel
import com.deepstudent.features.chat.api.goal.ChatGoalStatus
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import java.net.Proxy
import java.net.ProxySelector
import java.net.URI

internal fun s323DeviceModel(base: String, custom: Boolean = false): ChatGenerationModel {
    val url = URI("$base/chat/completions")
    check(url.scheme == "http" && url.host == "127.0.0.1" && url.port > 0 && url.path == "/v1/chat/completions")
    val proxies = ProxySelector.getDefault()?.select(url)
    assertTrue("direct IPv4 loopback required", proxies == null || (proxies.isNotEmpty() && proxies.all { it.type() == Proxy.Type.DIRECT }))
    val name = if (custom) "s323-tablet-r2-explicit-unknown-7251" else "gpt-5.6"
    val scope = if (custom) "" else """"providerScope":"openai","""
    val route = JsonValue.parseObject(
        """{
          "vendor":{"id":"vendor","providerType":"custom","name":"s323 synthetic peer","baseUrl":"$base",
            "authMode":"none","protocol":"openai_chat_completions","headers":{}},
          "profile":{"id":"cfg_s323_device","vendorId":"vendor","model":"$name",$scope
            "label":"goal fixture","adapter":"general","protocol":"openai_chat_completions",
            "parameters":{"maxOutputTokens":512,"temperature":0,"extraBody":{}},"reasoning":{},"enabled":true,"status":"active","isBuiltin":false,
            "capabilities":{"text":true,"streaming":true,"tools":true,"images":false,"audio":false,"video":false},
            "features":{"reasoning":false,"embeddings":false,"imageGeneration":false,"reranking":false,"favorite":false}}}
        """.trimIndent(),
    )
    return ChatGenerationModel(name, "cfg_s323_device", route, confirmation = if (custom) fixtureModel(base, name) else null)
}

internal fun ProviderReplayCapture.assertS323DeviceRequest(model: ChatGenerationModel, origin: String) {
    assertEquals("POST", method)
    assertEquals("/v1/chat/completions", path)
    assertTrue("no credentials on held loopback request", "authorization" !in headers && "x-api-key" !in headers)
    assertEquals(URI(origin).authority, headers["host"])
    assertEquals(JsonValue.text(model.modelId), JsonValue.parseObject(body)["model"])
}

internal fun s323DeviceText(text: String, input: Int = 3, output: Int = 4) = s318Sse(s323DeviceTextFrames(text, input, output))

internal fun s323DeviceTextFrames(text: String, input: Int, output: Int) = listOf(
    s323DeviceDelta(text),
    s323DeviceFinish("stop", input, output),
    "[DONE]",
)

internal fun s323DeviceHeld(text: String) = ProviderReplayReply.sse(listOf(s323DeviceDelta(text)), keepOpen = true)

internal fun s323DeviceTruncated(text: String) = s318Sse(listOf(s323DeviceDelta(text)))

internal fun s323DeviceCallId(status: ChatGoalStatus) = "call_s323_${status.wire}"

internal fun s323DeviceUpdate(status: ChatGoalStatus) = s318Sse(
    listOf(
        """{"choices":[{"delta":{"tool_calls":[${s323DeviceToolCall(status).literal()}]}}]}""",
        s323DeviceFinish("tool_calls", 5, 6),
        "[DONE]",
    ),
)

private fun s323DeviceToolCall(status: ChatGoalStatus) = JsonValue.Object.Builder().put("index", 0)
    .put("id", s323DeviceCallId(status)).put("type", "function").put(
        "function",
        JsonValue.Object.Builder().put("name", "goal_update")
            .put("arguments", JsonValue.Object.Builder().put("status", status.wire).build().literal()).build(),
    ).build()

private fun s323DeviceDelta(text: String) = """{"choices":[{"delta":{"content":${JsonValue.text(text).literal()}}}]}"""

private fun s323DeviceFinish(reason: String, input: Int, output: Int) =
    """{"choices":[{"delta":{},"finish_reason":"$reason"}],"usage":{"prompt_tokens":$input,"completion_tokens":$output,"total_tokens":${input + output}}}"""
