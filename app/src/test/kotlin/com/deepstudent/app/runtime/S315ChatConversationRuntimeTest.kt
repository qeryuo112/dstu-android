package com.deepstudent.app.runtime

import com.deepstudent.core.common.id.TaskId
import com.deepstudent.core.common.json.JsonValue
import com.deepstudent.core.common.logging.NoopLogger
import com.deepstudent.core.common.time.SystemWallClock
import com.deepstudent.features.chat.api.ChatGenerationIntent
import com.deepstudent.features.chat.api.ChatGenerationModel
import com.deepstudent.features.chat.api.ChatGenerationRequest
import com.deepstudent.features.chat.api.ChatMessageTarget
import com.deepstudent.features.chat.backend.application.ChatGenerationTask
import com.deepstudent.features.chat.backend.context.ContextCompiler
import com.deepstudent.features.chat.data.SqlChatContextHistoryReader
import com.deepstudent.features.chat.data.SqlChatRepository
import com.deepstudent.features.chat.data.SqlChatTurnUsageReconciler
import com.deepstudent.platform.database.DatabaseFactory
import com.deepstudent.platform.database.MigrationSource
import com.deepstudent.platform.database.SharedDatabase
import com.deepstudent.platform.database.SqlDatabase
import com.deepstudent.platform.network.OkHttpNetworkTransport
import com.deepstudent.services.providers.api.ProviderCallAccess
import com.deepstudent.services.providers.backend.FrozenModelCapabilityDirectory
import com.deepstudent.services.providers.backend.ProviderConfigResolver
import com.deepstudent.services.providers.backend.TiktokenTokenizer
import com.deepstudent.services.runtime.api.RuntimeState
import com.deepstudent.services.runtime.backend.HandlerRegistry
import com.deepstudent.services.runtime.backend.LeaseManager
import com.deepstudent.services.runtime.backend.RuntimeController
import com.deepstudent.services.runtime.backend.TaskIdSource
import com.deepstudent.services.runtime.backend.TaskSupervisor
import com.deepstudent.services.runtime.data.SqlTaskLedger
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files
import java.time.Duration
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

class S315ChatConversationRuntimeTest {
    private val root = Files.createTempDirectory("s315-app").toFile()
    private val project = generateSequence(File(checkNotNull(System.getProperty("user.dir")))) { it.parentFile }
        .first { File(it, "config/schema/final-lock.json").isFile }
    private val migrations = MigrationSource { project.resolve(it).readBytes() }
    private val session = "sess_s315"

    @After fun cleanup() {
        root.deleteRecursively()
    }

    @Test fun twoProvidersStreamIndependentlyAndDuplicateSubmitDoesNotSendAgain() = runBlocking {
        ProviderReplayPeer(ProviderReplayReply.sse(listOf(textFrame("partial-a")), keepOpen = true)).use { a ->
            ProviderReplayPeer(ProviderReplayReply.sse(listOf(textFrame("full-b"), DONE))).use { b ->
                val peers = ConcurrentHashMap(mapOf(endpoint("a") to a, endpoint("b") to b))
                withRuntime(peers) { runtime, chat, usage ->
                    val request = ChatGenerationRequest(
                        "parallel",
                        session,
                        null,
                        ChatGenerationIntent.Send("private question"),
                        listOf(model("a", "cfg_a"), model("b", "cfg_b")),
                    )
                    val left = async { runtime.ports.generation.submit(request) }
                    val right = async { runtime.ports.generation.submit(request) }
                    val handles = listOf(left.await(), right.await())
                    assertEquals(1, handles.map { it.taskId }.distinct().size)
                    assertEquals(1, handles.count { it.deduplicated })
                    val task = handles.first().taskId
                    val live = eventually {
                        runtime.ports.history.snapshot(session)?.conversation?.takeIf {
                            it.blocks.any { block -> block.details.content == "partial-a" }
                        }
                    }
                    val assistant = live.messages.last()
                    val aId = assistant.variantItems()!!.first().id!!
                    assertFalse(runtime.ports.generation.cancelVariant(task, "sess_foreign", aId))
                    assertTrue(runtime.ports.generation.cancelVariant(task, session, aId))
                    assertTrue(a.disconnected())
                    assertEquals(RuntimeState.COMPLETED, runtime.await(task))
                    val final = runtime.ports.history.snapshot(session)!!.conversation.messages.last()
                    assertEquals(listOf("cancelled", "success"), final.variantItems()!!.map { it.status })
                    assertEquals(final.variantItems()!!.last().id, final.links.activeVariantId)
                    assertTrue(runtime.ports.generation.submit(request).deduplicated)
                    assertEquals(2, runtime.network.requests)
                    assertEquals(1L, chat.query("SELECT count(*) FROM chat_v2_messages WHERE role='user'") { it.long(0) }.single())
                    assertEquals(
                        listOf("cancelled", "success"),
                        usage.query("SELECT status FROM llm_usage_logs ORDER BY status") {
                            it.text(0)
                        },
                    )
                    assertEquals(0, SqlChatTurnUsageReconciler(chat, usage).reconcileVariants(task, 1))
                    assertTrue(a.captured().body.contains("private question"))
                    assertTrue(b.captured().body.contains("private question"))
                }
            }
        }
        open(SharedDatabase.CHAT_V2).use { db ->
            val persisted = SqlChatRepository(db).load(session)!!
            assertTrue(persisted.blocks.any { it.details.content == "partial-a" })
            assertTrue(persisted.blocks.any { it.details.content == "full-b" })
        }
    }

    @Test fun editingRewindsTheSourceButNotItsBranchAndRetryKeepsTheAssistantId() = runBlocking {
        withRuntime(ConcurrentHashMap()) { runtime, _, _ ->
            val first = send(runtime, "first", "original", "reply-original")
            val firstUser = first.messages.first()
            send(runtime, "later", "remove this", "remove reply")
            val view = runtime.ports.history.snapshot(session)!!
            val copied = runtime.ports.history.branch(ChatMessageTarget(session, view.conversation.messages.last().id, view.revision))
            val edit = generate(runtime, "edit", view.revision, ChatGenerationIntent.Edit(firstUser.id, "replacement"), "edited reply")
            assertEquals(listOf(firstUser.id, edit.messages.last().id), edit.messages.map { it.id })
            assertNotEquals(first.messages.last().id, edit.messages.last().id)
            val branch = runtime.ports.history.snapshot(copied.sessionId)!!.conversation
            assertEquals(4, branch.messages.size)
            assertEquals(listOf("original", "reply-original", "remove this", "remove reply"), branch.blocks.map { it.details.content })
            val revision = runtime.ports.history.snapshot(session)!!.revision
            val retry = generate(runtime, "retry", revision, ChatGenerationIntent.RetryMessage(edit.messages.last().id), "retried reply")
            assertEquals(edit.messages.map { it.id }, retry.messages.map { it.id })
            assertEquals(listOf("replacement", "retried reply"), retry.blocks.map { it.details.content })
        }
    }

    @Test fun variantRetryKeepsSiblingAndLaterTurnsAndDoesNotResendAfterReopen() = runBlocking {
        val prepared = withSeededVariants()
        ProviderReplayPeer(ProviderReplayReply.sse(listOf(textFrame("recovered variant"), DONE))).use { peer ->
            val request = ChatGenerationRequest(
                "retry-slot",
                session,
                prepared.revision,
                ChatGenerationIntent.RetryVariants(prepared.assistant),
                listOf(model("retry-slot", "cfg_replacement", prepared.variant)),
            )
            val peers = ConcurrentHashMap(mapOf(endpoint("retry-slot") to peer))
            val task = withRuntime(peers) { runtime, _, _ ->
                val task = runtime.ports.generation.submit(request).taskId
                assertEquals(RuntimeState.COMPLETED, runtime.await(task))
                val latest = runtime.ports.history.snapshot(session)!!.conversation
                assertEquals(prepared.messageIds, latest.messages.map { it.id })
                val answer = latest.messages.single { it.id == prepared.assistant }
                assertEquals(prepared.variant, answer.links.activeVariantId)
                assertEquals(listOf("success", "success"), answer.variantItems()!!.map { it.status })
                assertEquals(prepared.sibling, answer.variantItems()!!.last())
                assertTrue(latest.blocks.any { it.details.content == "recovered variant" })
                assertFalse(latest.blocks.any { it.details.content == "rejected partial" })
                assertTrue(peer.captured().body.contains("question to replay"))
                assertEquals(1, runtime.network.requests)
                task
            }
            withRuntime(ConcurrentHashMap()) { runtime, _, _ ->
                val duplicate = runtime.ports.generation.submit(request)
                assertEquals(task, duplicate.taskId)
                assertTrue(duplicate.deduplicated)
                assertEquals(RuntimeState.COMPLETED, runtime.await(task))
                assertEquals(0, runtime.network.requests)
                assertEquals(prepared.messageIds, runtime.ports.history.snapshot(session)!!.conversation.messages.map { it.id })
            }
        }
    }

    private suspend fun withSeededVariants(): RetrySeed {
        ProviderReplayPeer(ProviderReplayReply.sse(listOf(textFrame("rejected partial")), keepOpen = true)).use { a ->
            ProviderReplayPeer(ProviderReplayReply.sse(listOf(textFrame("sibling reply"), DONE))).use { b ->
                return withRuntime(ConcurrentHashMap(mapOf(endpoint("bad") to a, endpoint("good") to b))) { runtime, _, _ ->
                    val request = ChatGenerationRequest(
                        "variant-seed",
                        session,
                        null,
                        ChatGenerationIntent.Send("question to replay"),
                        listOf(model("bad", "cfg_bad"), model("good", "cfg_good")),
                    )
                    val task = runtime.ports.generation.submit(request).taskId
                    val live = eventually {
                        runtime.ports.history.snapshot(session)?.conversation?.takeIf { chat ->
                            chat.blocks.any { it.details.content == "rejected partial" }
                        }
                    }
                    val variantId = checkNotNull(live.messages.last().variantItems()!!.first().id)
                    assertTrue(runtime.ports.generation.cancelVariant(task, session, variantId))
                    assertTrue(a.disconnected())
                    assertEquals(RuntimeState.COMPLETED, runtime.await(task))
                    val prior = runtime.ports.history.snapshot(session)!!.conversation.messages.last()
                    send(runtime, "tail", "later question", "later answer")
                    val view = runtime.ports.history.snapshot(session)!!
                    RetrySeed(view.revision, prior.id, variantId, prior.variantItems()!!.last(), view.conversation.messages.map { it.id })
                }
            }
        }
    }

    private data class RetrySeed(
        val revision: String,
        val assistant: String,
        val variant: String,
        val sibling: com.deepstudent.features.chat.api.ChatVariant,
        val messageIds: List<String>,
    )

    @Test fun chatCancellationCannotCancelAnotherTaskKind() = runBlocking {
        withRuntime(ConcurrentHashMap()) { runtime, _, _ ->
            val foreign = TaskId.parse("task_foreign")
            val other = com.deepstudent.services.runtime.api.TaskKind.parse("notes.fixture")
            runtime.ledger.create(foreign, com.deepstudent.services.runtime.api.TaskSubmission(other), SystemWallClock.now())
            assertEquals(
                com.deepstudent.services.runtime.api.RuntimeCancelResult.NotFound(foreign),
                runtime.ports.generation.cancel(foreign),
            )
            assertEquals(RuntimeState.CREATED, runtime.controller.snapshot(foreign)?.state)
        }
    }

    @Test fun parentCancellationBeforeAdmissionSettlesWithoutSendingOrWritingChat() = runBlocking {
        val entered = kotlinx.coroutines.CompletableDeferred<Unit>()
        val prepare = MainGenerationAttachments { _, _ ->
            entered.complete(Unit)
            kotlinx.coroutines.awaitCancellation()
        }
        withRuntime(ConcurrentHashMap(), prepare) { runtime, _, _ ->
            val request = ChatGenerationRequest(
                "stop-preflight",
                session,
                null,
                ChatGenerationIntent.Send("not sent"),
                listOf(model("unused", "cfg_single")),
            )
            val task = runtime.ports.generation.submit(request).taskId
            withTimeout(5_000) { entered.await() }
            assertEquals(com.deepstudent.services.runtime.api.RuntimeCancelResult.Requested(task), runtime.ports.generation.cancel(task))
            assertEquals(RuntimeState.CANCELLED, runtime.await(task))
            assertEquals(null, runtime.ports.history.snapshot(session))
            assertEquals(0, runtime.network.requests)
            assertTrue(runtime.ports.generation.submit(request).deduplicated)
        }
    }

    private suspend fun send(runtime: RunningChat, id: String, prompt: String, reply: String) =
        generate(runtime, id, null, ChatGenerationIntent.Send(prompt), reply)

    private suspend fun generate(runtime: RunningChat, id: String, revision: String?, intent: ChatGenerationIntent, reply: String) =
        ProviderReplayPeer(ProviderReplayReply.sse(listOf(textFrame(reply), DONE))).use { peer ->
            runtime.peers[endpoint(id)] = peer
            val request = ChatGenerationRequest(id, session, revision, intent, listOf(model(id, "cfg_single")))
            val countBefore = runtime.network.requests
            val task = runtime.ports.generation.submit(request).taskId
            assertEquals(RuntimeState.COMPLETED, runtime.await(task))
            val body = peer.captured().body
            if (intent !is ChatGenerationIntent.Send) {
                assertFalse(body.contains("remove this"))
                assertFalse(body.contains("reply-original"))
                assertFalse(body.contains("edited reply"))
                assertTrue(body.contains("replacement"))
            }
            assertTrue(runtime.ports.generation.submit(request).deduplicated)
            assertEquals(countBefore + 1, runtime.network.requests)
            runtime.ports.history.snapshot(session)!!.conversation
        }

    private suspend fun <T> withRuntime(
        peers: MutableMap<String, ProviderReplayPeer>,
        attachments: MainGenerationAttachments = MainGenerationAttachments { _, _ -> null },
        run: suspend (RunningChat, SqlDatabase, SqlDatabase) -> T,
    ): T = open(SharedDatabase.CHAT_V2).use { chat ->
        open(SharedDatabase.LLM_USAGE).use { usage ->
            DatabaseFactory.openLocal(root.resolve("runtime.db")).use { runtimeDb ->
                ProviderReplayNetwork(peers, OkHttpNetworkTransport()).use { network ->
                    val config = ProviderConfigResolver()
                    val access =
                        ProviderCallAccess({ error("unexpected credential read") }, mainProviderAdapters(network, NoopLogger, false))
                    val context = MainCompiledChatContext(SqlChatContextHistoryReader { chat }, ContextCompiler())
                    val policy = MainChatModelPolicy(FrozenModelCapabilityDirectory(), TiktokenTokenizer())
                    val transport = MainChatGenerationTransport(config, access, context, policy, attachments)
                    val wiring = MainChatConversationRuntime.create({ chat }, { usage }, transport, NoopLogger)
                    val ledger = SqlTaskLedger(runtimeDb)
                    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
                    val clock = SystemWallClock
                    val registry =
                        HandlerRegistry(
                            mapOf(ChatGenerationTask.KIND to wiring.handler),
                            mapOf(ChatGenerationTask.KIND to wiring.completion),
                        )
                    val supervisor =
                        TaskSupervisor(
                            scope,
                            ledger,
                            LeaseManager(ledger, clock, "main:s315", Duration.ofSeconds(30)),
                            registry,
                            clock,
                            NoopLogger,
                        )
                    val controller =
                        RuntimeController(ledger, supervisor, TaskIdSource { TaskId.parse("task_${UUID.randomUUID()}") }, clock)
                    try {
                        run(RunningChat(controller, wiring.ports(controller), peers, network, ledger), chat, usage)
                    } finally {
                        scope.coroutineContext[Job]?.cancelAndJoin()
                    }
                }
            }
        }
    }

    private fun model(routeId: String, config: String, retryVariantId: String? = null): ChatGenerationModel {
        val origin = "https://s315-$routeId.example.test"
        val name = "gpt-4o-mini"
        val route = JsonValue.parseObject(
            """{
          "vendor":{"id":"vendor","providerType":"custom","name":"host fixture","baseUrl":"$origin/v1","authMode":"none","protocol":"openai_chat_completions","headers":{}},
          "profile":{"id":"$config","vendorId":"vendor","model":"$name","label":"$name","adapter":"general","protocol":"openai_chat_completions",
            "parameters":{"maxOutputTokens":512,"temperature":0,"extraBody":{}},"reasoning":{},"enabled":true,"status":"active","isBuiltin":false,
            "capabilities":{"text":true,"streaming":true,"tools":false,"images":false,"audio":false,"video":false},
            "features":{"reasoning":false,"embeddings":false,"imageGeneration":false,"reranking":false,"favorite":false}}}
            """.trimIndent(),
        )
        val confirmation = com.deepstudent.features.chat.api.ChatModelConfirmation("$origin/v1", name, 16_384)
        return ChatGenerationModel(name, config, route, confirmation = confirmation, retryVariantId = retryVariantId)
    }

    private fun open(kind: SharedDatabase) = DatabaseFactory.openShared(root.resolve("${kind.id}.db"), kind, migrations)
    private fun textFrame(text: String) = """{"choices":[{"delta":{"content":"$text"}}]}"""

    private fun endpoint(routeId: String) = "https://s315-$routeId.example.test/v1/chat/completions"

    private class RunningChat(
        val controller: RuntimeController,
        val ports: com.deepstudent.features.chat.api.ChatConversationPorts,
        val peers: MutableMap<String, ProviderReplayPeer>,
        val network: ProviderReplayNetwork,
        val ledger: SqlTaskLedger,
    ) {
        suspend fun await(id: TaskId) = eventually { controller.snapshot(id)?.state?.takeIf(RuntimeState::terminal) }
    }

    private companion object {
        const val DONE = "[DONE]"
        suspend fun <T : Any> eventually(read: suspend () -> T?): T = withTimeout(10_000) {
            var value = read()
            while (value == null) {
                delay(15)
                value = read()
            }
            value
        }
    }
}
