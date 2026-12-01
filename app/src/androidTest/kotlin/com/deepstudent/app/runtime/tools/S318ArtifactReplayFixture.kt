package com.deepstudent.app.runtime.tools

import android.os.Process
import androidx.test.platform.app.InstrumentationRegistry
import com.deepstudent.app.runtime.ProviderReplayPeer
import com.deepstudent.app.runtime.mainProviderAdapters
import com.deepstudent.core.common.json.JsonValue
import com.deepstudent.core.common.time.SystemWallClock
import com.deepstudent.features.chat.backend.application.tools.ToolLoopLimits
import com.deepstudent.features.chat.backend.application.tools.ToolLoopOutcome
import com.deepstudent.platform.database.BundledMigrationSource
import com.deepstudent.platform.database.DatabaseFactory
import com.deepstudent.platform.database.MigrationSource
import com.deepstudent.platform.database.SharedDatabase
import com.deepstudent.platform.database.SqlDatabase
import com.deepstudent.platform.network.NetworkRequest
import com.deepstudent.platform.network.NetworkTransport
import com.deepstudent.platform.network.ResponseHead
import com.deepstudent.platform.network.SseEnd
import com.deepstudent.platform.network.SseEvent
import com.deepstudent.platform.network.SseLimits
import com.deepstudent.services.providers.api.ProviderCallAccess
import com.deepstudent.services.providers.backend.ProviderConfigResolver
import com.deepstudent.services.resources.api.AttachmentMetadata
import com.deepstudent.services.resources.api.AttachmentStreams
import com.deepstudent.services.resources.api.StreamAttachmentRequest
import com.deepstudent.services.resources.backend.AttachmentService
import com.deepstudent.services.resources.data.SqlAttachmentRepository
import com.deepstudent.services.runtime.api.RuntimeTaskContext
import com.deepstudent.services.runtime.api.RuntimeTaskHandler
import com.deepstudent.services.runtime.backend.RuntimeController
import com.deepstudent.services.tools.api.ToolAccess
import com.deepstudent.services.tools.api.ToolBinding
import com.deepstudent.services.tools.api.ToolBindingResolver
import com.deepstudent.services.tools.api.ToolDescriptor
import com.deepstudent.services.tools.api.ToolHandler
import com.deepstudent.services.tools.api.ToolHandlerResult
import com.deepstudent.services.tools.api.ToolPolicy
import com.deepstudent.services.tools.api.ToolProvenance
import com.deepstudent.services.tools.api.ToolSchema
import com.deepstudent.services.tools.api.ToolSensitivity
import com.deepstudent.services.tools.api.ToolTarget
import com.deepstudent.services.tools.backend.ToolDispatcher
import com.deepstudent.services.tools.backend.ToolRegistry
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.withTimeout
import java.io.File
import java.io.InputStream
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

/** Fixed synthetic tool names and payloads for the artifact path. */
internal object S318ArtifactTools {
    const val SMALL = "fixture_artifact_small"
    const val BLOB = "fixture_artifact_blob"
    const val TOO_LARGE = "fixture_artifact_too_large"

    const val INLINE_N = 400
    const val BLOB_N = 149_795

    fun smallOutput(): JsonValue = JsonValue.obj("text" to JsonValue.text("粤𠮷".repeat(INLINE_N)))

    fun blobOutput(): JsonValue = JsonValue.obj("text" to JsonValue.text("粤𠮷".repeat(BLOB_N)))

    fun tooLargeOutput(): JsonValue = JsonValue.obj("text" to JsonValue.text("粤𠮷".repeat(BLOB_N) + "x"))

    fun descriptor(name: String): ToolDescriptor = ToolDescriptor(
        name = name,
        owner = "fixture-artifact",
        version = 1,
        description = "synthetic artifact payload",
        input = ToolSchema.signedIntegerPair("a", "b"),
        policy = ToolPolicy(
            capability = "test.artifact",
            targets = setOf(ToolTarget.APP),
            access = ToolAccess.NONE,
            sensitivity = ToolSensitivity.LOW,
            provenance = ToolProvenance.LOCAL,
        ),
    )

    fun handlers(counts: ConcurrentHashMap<String, AtomicInteger>): Map<String, ToolHandler> = mapOf(
        SMALL to handler(SMALL, counts) { smallOutput() },
        BLOB to handler(BLOB, counts) { blobOutput() },
        TOO_LARGE to handler(TOO_LARGE, counts) { tooLargeOutput() },
    )

    fun binding(): ToolBinding = ToolBinding(ToolTarget.APP, Process.myUid(), null, 8_000, 1_048_576)

    private fun handler(name: String, counts: ConcurrentHashMap<String, AtomicInteger>, output: () -> JsonValue): ToolHandler =
        ToolHandler { _ ->
            counts.getOrPut(name) { AtomicInteger() }.incrementAndGet()
            ToolHandlerResult.Success(output())
        }
}

/** Fixed synthetic SSE frames for the artifact loopback; the add-only HTTP frames stay untouched. */
internal object S318ArtifactFrames {
    const val DONE = "[DONE]"

    fun declaration(index: Int, id: String, name: String, arguments: String): String = JsonValue.obj(
        "choices" to JsonValue.array(
            listOf(
                JsonValue.obj(
                    "delta" to JsonValue.obj(
                        "tool_calls" to JsonValue.array(
                            listOf(
                                JsonValue.obj(
                                    "index" to JsonValue.integer(index.toLong()),
                                    "id" to JsonValue.text(id),
                                    "type" to JsonValue.text("function"),
                                    "function" to JsonValue.obj(
                                        "name" to JsonValue.text(name),
                                        "arguments" to JsonValue.text(arguments),
                                    ),
                                ),
                            ),
                        ),
                    ),
                ),
            ),
        ),
    ).literal()

    fun toolCallFinish(): String = """{"choices":[{"delta":{},"finish_reason":"tool_calls"}]}"""

    fun text(delta: String): String = JsonValue.obj(
        "choices" to JsonValue.array(listOf(JsonValue.obj("delta" to JsonValue.obj("content" to JsonValue.text(delta))))),
    ).literal()

    fun stop(): List<String> = listOf(text("done"), """{"choices":[{"delta":{},"finish_reason":"stop"}]}""", DONE)

    fun toolCalls(vararg calls: Triple<Int, Pair<String, String>, String>): List<String> = buildList {
        add(text("storing"))
        calls.forEach { (index, idName, arguments) ->
            add(declaration(index, idName.first, idName.second, arguments))
        }
        add(toolCallFinish())
        add(DONE)
    }
}

/** Counts real store attempts while delegating to the real attachment service. */
internal class S318CountingStreams(private val delegate: AttachmentStreams) : AttachmentStreams by delegate {
    val creates = AtomicInteger()

    override suspend fun createStream(
        request: StreamAttachmentRequest,
        input: InputStream,
        onProgress: (Long) -> Unit,
    ): AttachmentMetadata {
        creates.incrementAndGet()
        return delegate.createStream(request, input, onProgress)
    }
}

internal fun s318VfsMigrations(): MigrationSource = BundledMigrationSource(InstrumentationRegistry.getInstrumentation().targetContext)

internal fun s318OpenVfs(file: File): SqlDatabase = DatabaseFactory.openShared(file, SharedDatabase.VFS, s318VfsMigrations())

/**
 * Isolated test composition for the artifact slice: S317 SQLite/runtime/broker, real dispatcher
 * with three synthetic no-I/O handlers, real VFS attachment service on a temp root, real Chat
 * Completions adapters over predeclared loopback peers, and the real S318ProviderToolLoop.
 */
internal class S318ArtifactLab(
    private val peers: List<ProviderReplayPeer>,
    labRoot: File,
    vfsRoot: File,
    blobsRoot: File,
    val logger: S318RecordingLogger = S318RecordingLogger(),
    limits: ToolLoopLimits = ToolLoopLimits(),
    secondRequestCheck: ((NetworkRequest) -> Unit)? = null,
) : AutoCloseable {
    val fixture = S317CapabilityFixture(labRoot)
    val vfsFile = vfsRoot.resolve("vfs.db")
    val vfs: SqlDatabase = s318OpenVfs(vfsFile)
    val streams = S318CountingStreams(
        AttachmentService(SqlAttachmentRepository(vfs, blobsRoot, SystemWallClock)),
    )
    val sink = S318AttachmentArtifacts(streams)
    val transport = S318RouteGuardTransport(peers)
    val secondRequestChecks = AtomicInteger()
    private val hooked: NetworkTransport = if (secondRequestCheck == null) {
        transport
    } else {
        object : NetworkTransport by transport {
            override suspend fun streamSse(
                request: NetworkRequest,
                limits: SseLimits,
                onResponse: suspend (ResponseHead) -> Unit,
                onEvent: suspend (SseEvent) -> Unit,
            ): SseEnd {
                if (transport.attempts == 1) {
                    secondRequestChecks.incrementAndGet()
                    secondRequestCheck(request)
                }
                return transport.streamSse(request, limits, onResponse, onEvent)
            }
        }
    }
    val counts = ConcurrentHashMap<String, AtomicInteger>()
    val registry = ToolRegistry().apply {
        S318ArtifactTools.handlers(counts).forEach { (name, handler) ->
            register(S318ArtifactTools.descriptor(name), handler)
        }
    }
    private val dispatcher = ToolDispatcher(registry, ToolBindingResolver { _, _, _ -> S318ArtifactTools.binding() })
    private val access = ProviderCallAccess(
        { error("unexpected credential read") },
        mainProviderAdapters(hooked, logger, allowLoopback = false),
    )
    private val loop = S318ProviderToolLoop(
        ProviderConfigResolver(),
        access,
        registry,
        dispatcher,
        sink,
        limits,
        logger,
    )
    private val outcome = CompletableDeferred<Result<ToolLoopOutcome>>()
    private var vfsClosed = false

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

    fun handlerCount(name: String): Int = counts[name]?.get() ?: 0

    fun closeOwnerDatabase() {
        if (!vfsClosed) {
            vfs.close()
            vfsClosed = true
        }
    }

    private suspend fun run(context: RuntimeTaskContext): ToolLoopOutcome = loop.run(
        S318ProviderToolTurn(
            selection = s318Selection(),
            sessionId = "sess-s318-artifact",
            messageId = "msg-s318-artifact",
            history = listOf(
                com.deepstudent.services.providers.api.ProviderMessage(
                    com.deepstudent.services.providers.api.ProviderRole.USER,
                    "store payloads",
                ),
            ),
            allowedNames = linkedSetOf(S318ArtifactTools.SMALL, S318ArtifactTools.BLOB, S318ArtifactTools.TOO_LARGE),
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
            closeOwnerDatabase()
        } catch (thrown: Throwable) {
            if (failure == null) failure = thrown else failure.addSuppressed(thrown)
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
    }
}

/** Full reference set read from a captured second request's tool message. */
internal data class S318StoredReference(
    val callId: String,
    val text: String,
    val truncated: Boolean?,
    val attachmentId: String?,
    val resourceId: String?,
    val sha256: String?,
    val bytes: Long?,
    val preview: String?,
)

internal fun parseToolMessage(message: JsonValue): S318StoredReference {
    val objectValue = message as JsonValue.Object
    val callId = (objectValue["tool_call_id"] as? JsonValue.Text)?.value.orEmpty()
    val text = (objectValue["content"] as? JsonValue.Text)?.value.orEmpty()
    val parsed = runCatching { JsonValue.parseObject(text) }.getOrNull()
    return S318StoredReference(
        callId = callId,
        text = text,
        truncated = (parsed?.get("truncated") as? JsonValue.Bool)?.value,
        attachmentId = (parsed?.get("attachment_id") as? JsonValue.Text)?.value,
        resourceId = (parsed?.get("resource_id") as? JsonValue.Text)?.value,
        sha256 = (parsed?.get("sha256") as? JsonValue.Text)?.value,
        bytes = (parsed?.get("bytes") as? JsonValue.Number)?.asLongOrNull(),
        preview = (parsed?.get("preview") as? JsonValue.Text)?.value,
    )
}

internal fun toolMessageTexts(capture: com.deepstudent.app.runtime.ProviderReplayCapture): List<S318StoredReference> =
    toolMessageTexts(capture.body)

internal fun toolMessageTexts(body: String): List<S318StoredReference> {
    val messages = JsonValue.parseObject(body)["messages"] as JsonValue.Array
    return messages.values.drop(2).map { parseToolMessage(it) }
}

internal fun assistantCallIds(capture: com.deepstudent.app.runtime.ProviderReplayCapture): List<String> = assistantCallIds(capture.body)

internal fun assistantCallIds(body: String): List<String> {
    val messages = JsonValue.parseObject(body)["messages"] as JsonValue.Array
    val assistant = messages.values[1] as JsonValue.Object
    val calls = assistant["tool_calls"] as JsonValue.Array
    return calls.values.map { (it as JsonValue.Object).let { call -> ((call["id"]) as JsonValue.Text).value } }
}
