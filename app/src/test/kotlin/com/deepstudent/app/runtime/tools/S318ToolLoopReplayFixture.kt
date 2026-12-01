package com.deepstudent.app.runtime.tools

import com.deepstudent.app.runtime.ProviderReplayPeer
import com.deepstudent.app.runtime.mainProviderAdapters
import com.deepstudent.core.common.json.JsonValue
import com.deepstudent.core.common.logging.LogRecord
import com.deepstudent.core.common.logging.Logger
import com.deepstudent.features.chat.backend.application.tools.ToolArtifactRef
import com.deepstudent.features.chat.backend.application.tools.ToolArtifactSink
import com.deepstudent.features.chat.backend.application.tools.ToolLoopLimits
import com.deepstudent.features.chat.backend.application.tools.ToolLoopOutcome
import com.deepstudent.platform.network.HttpLimits
import com.deepstudent.platform.network.HttpResponse
import com.deepstudent.platform.network.NetworkRequest
import com.deepstudent.platform.network.NetworkTransport
import com.deepstudent.platform.network.OkHttpNetworkTransport
import com.deepstudent.platform.network.ResponseHead
import com.deepstudent.platform.network.SseEnd
import com.deepstudent.platform.network.SseEvent
import com.deepstudent.platform.network.SseLimits
import com.deepstudent.services.providers.api.AuthMode
import com.deepstudent.services.providers.api.ModelCapabilities
import com.deepstudent.services.providers.api.ModelProfile
import com.deepstudent.services.providers.api.ModelRuntime
import com.deepstudent.services.providers.api.ProviderCallAccess
import com.deepstudent.services.providers.api.ProviderMessage
import com.deepstudent.services.providers.api.ProviderProtocol
import com.deepstudent.services.providers.api.ProviderRole
import com.deepstudent.services.providers.api.ProviderSelection
import com.deepstudent.services.providers.api.VendorConfig
import com.deepstudent.services.providers.api.VendorConnection
import com.deepstudent.services.providers.api.VendorIdentity
import com.deepstudent.services.providers.backend.ProviderConfigResolver
import com.deepstudent.services.runtime.api.RuntimeTaskContext
import com.deepstudent.services.runtime.api.RuntimeTaskHandler
import com.deepstudent.services.runtime.backend.RuntimeController
import com.deepstudent.services.tools.api.ToolBindingResolver
import com.deepstudent.services.tools.api.ToolCaller
import com.deepstudent.services.tools.backend.ToolDispatcher
import com.deepstudent.services.tools.backend.ToolRegistry
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.withTimeout
import java.io.File
import java.net.ProxySelector
import java.net.URI
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger

/** Fixed synthetic SSE frames for the isolated Chat Completions loopback. */
internal object S318LoopFrames {
    fun toolCalls(): List<String> = listOf(
        """{"choices":[{"delta":{"content":"adding"}}]}""",
        """{"choices":[{"delta":{"tool_calls":[{"index":0,"id":"call-A","type":"function","function":{"name":"builtin-script_add","arguments":"{\"a\":-2"}}]}}]}""",
        """{"choices":[{"delta":{"tool_calls":[{"index":1,"id":"call-B","type":"function","function":{"name":"builtin-script_add","arguments":"{\"a\":7,\"b\":4}"}}]}}]}""",
        """{"choices":[{"delta":{"tool_calls":[{"index":0,"function":{"arguments":",\"b\":5}"}}]}}]}""",
        """{"choices":[{"delta":{},"finish_reason":"tool_calls"}]}""",
        "[DONE]",
    )

    fun stop(): List<String> = listOf(
        """{"choices":[{"delta":{"content":"done"}}]}""",
        """{"choices":[{"delta":{},"finish_reason":"stop"}]}""",
        "[DONE]",
    )

    fun length(): List<String> = listOf(
        """{"choices":[{"delta":{"tool_calls":[{"index":0,"id":"call-A","type":"function","function":{"name":"builtin-script_add","arguments":"{\"a\":1,\"b\":2}"}}]}}]}""",
        """{"choices":[{"delta":{},"finish_reason":"length"}]}""",
        "[DONE]",
    )

    fun truncatedEof(): List<String> = listOf(
        """{"choices":[{"delta":{"tool_calls":[{"index":0,"id":"call-A","type":"function","function":{"name":"builtin-script_add","arguments":"{\"a\":1,\"b\":2}"}}]}}]}""",
    )

    fun conflictingIdentity(): List<String> = listOf(
        """{"choices":[{"delta":{"tool_calls":[{"index":0,"id":"call-A","type":"function","function":{"name":"builtin-script_add","arguments":"{\"a\":1}"}}]}}]}""",
        """{"choices":[{"delta":{"tool_calls":[{"index":0,"id":"call-B","type":"function","function":{"name":"builtin-script_add","arguments":"{\"a\":2}"}}]}}]}""",
        """{"choices":[{"delta":{},"finish_reason":"tool_calls"}]}""",
        "[DONE]",
    )
}

/**
 * Transport guard for one isolated provider route. Every attempt is counted before routing; only a
 * POST to the frozen URL is allowed, and only one peer per attempt exists. Nothing else is reachable.
 */
internal class S318RouteGuardTransport(private val peers: List<ProviderReplayPeer>) : NetworkTransport {
    private val count = AtomicInteger()
    private val delegate = OkHttpNetworkTransport()

    val attempts: Int get() = count.get()

    override suspend fun execute(request: NetworkRequest, limits: HttpLimits): HttpResponse {
        count.incrementAndGet()
        throw AssertionError("the tool loop must not use non-streaming execute")
    }

    override suspend fun streamSse(
        request: NetworkRequest,
        limits: SseLimits,
        onResponse: suspend (ResponseHead) -> Unit,
        onEvent: suspend (SseEvent) -> Unit,
    ): SseEnd {
        val attempt = count.getAndIncrement()
        check(request.method == "POST") { "tool loop provider calls are POST only" }
        check(request.url == EXPECTED_URL) { "provider URL differs from the frozen route" }
        val peer = peers.getOrNull(attempt) ?: throw AssertionError("unexpected extra HTTP request")
        val loopback = URI(peer.origin + URI(request.url).rawPath)
        requireDirectLoopback(loopback)
        return delegate.streamSse(
            NetworkRequest(loopback.toString(), "POST", request.headers, request.body),
            limits,
            onResponse,
            onEvent,
        )
    }

    override fun close() = delegate.close()

    /** The real destination must be plain http on 127.0.0.1 with a live port and every DIRECT. */
    private fun requireDirectLoopback(loopback: URI) {
        check(loopback.scheme == "http") { "loopback scheme must be http" }
        check(loopback.host == "127.0.0.1") { "loopback host must be 127.0.0.1" }
        check(loopback.port in 1..65_535) { "loopback peer has no port" }
        val proxies = ProxySelector.getDefault()?.select(loopback) ?: return
        check(proxies.isNotEmpty() && proxies.all { it.type() == java.net.Proxy.Type.DIRECT }) {
            "loopback traffic would use a proxy"
        }
    }

    companion object {
        const val EXPECTED_URL = "https://s318-loop.example.test/v1/chat/completions"
    }
}

internal class S318RecordingLogger : Logger {
    val records = CopyOnWriteArrayList<LogRecord>()

    override fun log(record: LogRecord) {
        records += record
    }
}

/** The isolated loop must never store a small result in this slice. */
internal class S318RejectingArtifacts : ToolArtifactSink {
    val stores = AtomicInteger()

    override suspend fun store(bytes: ByteArray): ToolArtifactRef {
        stores.incrementAndGet()
        error("unexpected artifact store in the HTTP slice")
    }
}

/**
 * Real App-side composition for one test: S317 SQLite/runtime/broker fixture, real dispatcher with
 * the add counter, real Chat Completions adapters over the loopback peers, and the real ToolLoop.
 */
internal class S318LoopLab(
    private val peers: List<ProviderReplayPeer>,
    root: File,
    val logger: S318RecordingLogger = S318RecordingLogger(),
    limits: ToolLoopLimits = ToolLoopLimits(),
) : AutoCloseable {
    val fixture = S317CapabilityFixture(root)
    val transport = S318RouteGuardTransport(peers)
    val calls = AtomicInteger()
    val artifacts = S318RejectingArtifacts()
    val selection = s318Selection()
    private val credentialReads = AtomicInteger()
    private val adapters = mainProviderAdapters(transport, logger, allowLoopback = false)
    private val access = ProviderCallAccess(
        {
            credentialReads.incrementAndGet()
            error("unexpected credential read")
        },
        adapters,
    )
    private val registry = ToolRegistry().apply {
        register(S316BuiltinToolCatalog.descriptor(S316BuiltinToolCatalog.ADD), fixture.countingAdd(calls))
        register(
            S316BuiltinToolCatalog.descriptor(S316BuiltinToolCatalog.ECHO),
            S316BuiltinToolCatalog.handlerFor(S316BuiltinToolCatalog.ECHO),
        )
    }
    private val dispatcher = ToolDispatcher(registry, ToolBindingResolver { _, _, _ -> fixture.binding() })
    private val loop = S318ProviderToolLoop(ProviderConfigResolver(), access, registry, dispatcher, artifacts, limits, logger)
    private val outcome = CompletableDeferred<Result<ToolLoopOutcome>>()

    fun credentialReads(): Int = credentialReads.get()

    fun start(): RuntimeController = fixture.start(
        RuntimeTaskHandler { context, _ ->
            try {
                outcome.complete(Result.success(run(context)))
            } catch (cancelled: CancellationException) {
                outcome.complete(Result.failure(cancelled))
                throw cancelled
            }
        },
    )

    suspend fun capture(index: Int): com.deepstudent.app.runtime.ProviderReplayCapture = peers[index].captured()

    suspend fun awaitOutcome(): Result<ToolLoopOutcome> = withTimeout(AWAIT_MILLIS) { outcome.await() }

    private suspend fun run(context: RuntimeTaskContext): ToolLoopOutcome = loop.run(
        S318ProviderToolTurn(
            selection = selection,
            sessionId = SESSION_ID,
            messageId = MESSAGE_ID,
            history = listOf(ProviderMessage(ProviderRole.USER, "question")),
            allowedNames = setOf(S316BuiltinToolCatalog.ADD, S316BuiltinToolCatalog.ECHO),
        ),
        caller = fixture.caller(),
        broker = fixture.broker,
        context = context,
    )

    override fun close() {
        var failure: Throwable? = null
        try {
            fixture.close()
        } catch (thrown: Throwable) {
            failure = thrown
        }
        try {
            transport.close()
        } catch (thrown: Throwable) {
            if (failure == null) failure = thrown else failure.addSuppressed(thrown)
        }
        peers.forEach { peer ->
            try {
                peer.close()
            } catch (thrown: Throwable) {
                if (failure == null) failure = thrown else failure.addSuppressed(thrown)
            }
        }
        failure?.let { throw it }
    }

    private companion object {
        const val AWAIT_MILLIS = 15_000L
        const val SESSION_ID = "sess-s318"
        const val MESSAGE_ID = "msg-s318"
    }
}

internal fun s318Selection(): ProviderSelection {
    val vendor = VendorConfig(
        identity = VendorIdentity("vendor-s318", "custom"),
        connection = VendorConnection("https://s318-loop.example.test/v1", AuthMode.NONE),
    )
    val profile = ModelProfile(
        id = "profile-s318",
        vendorId = vendor.id,
        model = "gpt-4o-mini",
        protocol = ProviderProtocol.OPENAI_CHAT_COMPLETIONS,
    )
    return ProviderSelection(
        vendor = vendor,
        profile = profile,
        runtime = ModelRuntime(capabilities = ModelCapabilities(tools = true)),
    )
}

/** The exact frozen tool list expected on the wire: add only, object schema preserved verbatim. */
internal fun expectedAdvertisedTools(): JsonValue {
    val add = S316BuiltinToolCatalog.descriptor(S316BuiltinToolCatalog.ADD)
    return JsonValue.array(
        listOf(
            JsonValue.obj(
                "type" to JsonValue.text("function"),
                "function" to JsonValue.obj(
                    "name" to JsonValue.text(add.name),
                    "description" to JsonValue.text(add.description),
                    "parameters" to add.input.json,
                ),
            ),
        ),
    )
}
