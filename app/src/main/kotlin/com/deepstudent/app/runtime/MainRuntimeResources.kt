package com.deepstudent.app.runtime

import android.os.Process
import com.deepstudent.app.execution.MainShellTasks
import com.deepstudent.app.execution.ShellRouter
import com.deepstudent.app.runtime.script.MainScriptResources
import com.deepstudent.app.runtime.skills.MainLocalSkills
import com.deepstudent.app.runtime.subagent.MainSubagentAuthority
import com.deepstudent.app.runtime.tools.MainPtcAuthority
import com.deepstudent.app.runtime.tools.MainPtcChildTasks
import com.deepstudent.app.runtime.tools.MainRuntimeTools
import com.deepstudent.app.storage.AndroidDatabaseLog
import com.deepstudent.app.storage.AndroidOperationLogger
import com.deepstudent.app.storage.MainStorageResources
import com.deepstudent.core.common.id.TaskId
import com.deepstudent.core.common.time.SystemWallClock
import com.deepstudent.features.chat.api.ChatTurnContract
import com.deepstudent.features.chat.backend.application.ChatGenerationTask
import com.deepstudent.features.chat.backend.application.ChatStreamHandler
import com.deepstudent.features.chat.backend.application.RuntimeChatStreams
import com.deepstudent.features.chat.data.NetworkChatStream
import com.deepstudent.features.notes.backend.application.NoteStreamImport
import com.deepstudent.platform.database.DatabaseRegistry
import com.deepstudent.platform.database.SqlDatabase
import com.deepstudent.platform.security.CredentialStore
import com.deepstudent.services.runtime.api.TaskKind
import com.deepstudent.services.runtime.backend.CapabilityBroker
import com.deepstudent.services.runtime.backend.HandlerRegistry
import com.deepstudent.services.runtime.backend.LeaseManager
import com.deepstudent.services.runtime.backend.RuntimeController
import com.deepstudent.services.runtime.backend.TaskIdSource
import com.deepstudent.services.runtime.backend.TaskSupervisor
import com.deepstudent.services.runtime.data.SqlTaskLedger
import com.deepstudent.services.tools.api.ToolCatalog
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import java.io.File
import java.time.Duration
import java.util.UUID

/** Application-owned execution. No Activity or observer owns the task jobs. */
internal class MainRuntimeResources private constructor(
    private val database: SqlDatabase,
    val script: MainScriptResources,
    val chat: MainChatRuntime,
    val conversation: MainChatConversationRuntime,
    val providers: MainProviderRuntime,
    private val composition: MainRuntimeComposition,
    private val processLock: RuntimeProcessLock,
) : AutoCloseable {
    val tools: MainRuntimeTools get() = composition.tools
    val toolCatalog: ToolCatalog get() = tools.catalog
    val scope: CoroutineScope get() = composition.scope
    val ledger: SqlTaskLedger get() = composition.ledger
    val supervisor: TaskSupervisor get() = composition.supervisor
    val controller: RuntimeController get() = composition.controller
    val completionSource: NotesCompletionSource get() = composition.completionSource
    val ptc: MainPtcAuthority get() = composition.ptc
    val subagents: MainSubagentAuthority get() = composition.subagents
    val ownerId: String get() = processLock.ownerId
    val capabilities: CapabilityBroker get() = tools.broker
    val shell get() = composition.shell
    val startup = RuntimeStartupRecovery(this)
    val chatStreams = RuntimeChatStreams(controller, controller, controller, ChatTurnContract.KIND, chat::persistedText)

    suspend fun prepare(): MainRuntimeResources = try {
        ledger.closePreviousCapabilityRequests(SystemWallClock.now())
        startup.recover()
        ledger.closePreviousForegroundDuties(SystemWallClock.now())
        this
    } catch (failure: Exception) {
        runCatching { close() }.onFailure(failure::addSuppressed)
        throw failure
    }

    override fun close() {
        var failure: Throwable? = null
        try {
            runBlocking { scope.coroutineContext[Job]?.cancelAndJoin() }
        } catch (thrown: Throwable) {
            failure = thrown
        }
        failure = closeResource(providers, failure)
        failure = closeResource(script, failure)
        failure = closeResource(database, failure)
        failure = closeResource(processLock, failure)
        failure?.let { throw it }
    }

    companion object {
        val NOTE_CREATE = TaskKind.parse("notes.create")
        val SCHEDULED_NOTE_CREATE = TaskKind.parse("notes.create_scheduled")
        val NOTE_IMPORT = TaskKind.parse("notes.import_stream")
        val LEASE_DURATION: Duration = Duration.ofSeconds(30)

        fun open(
            activeRoot: File,
            storage: MainStorageResources,
            shellRouter: ShellRouter = ShellRouter(emptyMap()),
            skills: MainLocalSkills? = null,
            credentials: suspend () -> CredentialStore? = { null },
        ): MainRuntimeResources {
            val parent = File(activeRoot, "databases")
            check(parent.isDirectory || parent.mkdirs()) { "private runtime directory unavailable" }
            val (processLock, database) = openProcessDatabase(parent)
            var script: MainScriptResources? = null
            var providers: MainProviderRuntime? = null
            try {
                val openedScript = MainScriptResources.open(parent)
                script = openedScript
                val openedProviders = MainProviderRuntime.create(
                    storage.network,
                    storage.chatRepository,
                    storage.chatContextHistory,
                    storage,
                    credentials,
                )
                providers = openedProviders
                val chat = MainChatRuntime.create(storage, openedProviders)
                val authority = MainRuntimeAuthority.create(database, storage)
                val conversation = MainChatConversationRuntime.create(
                    storage,
                    openedProviders,
                    chat.completion,
                    authority.tools,
                    authority.ptc,
                    authority.subagents,
                    skills,
                )
                val composition = MainRuntimeComposition.create(
                    authority,
                    processLock.ownerId,
                    storage,
                    openedScript,
                    shellRouter,
                    chat,
                    conversation,
                )
                return MainRuntimeResources(database, openedScript, chat, conversation, openedProviders, composition, processLock)
            } catch (failure: Exception) {
                var cleanupFailure: Throwable? = failure
                cleanupFailure = closeResource(providers, cleanupFailure)
                cleanupFailure = closeResource(script, cleanupFailure)
                cleanupFailure = closeResource(database, cleanupFailure)
                closeResource(processLock, cleanupFailure)
                throw failure
            }
        }
    }
}

private class MainRuntimeAuthority(
    val ledger: SqlTaskLedger,
    val tools: MainRuntimeTools,
    val ptc: MainPtcAuthority,
    val subagents: MainSubagentAuthority,
) {
    companion object {
        fun create(database: SqlDatabase, storage: MainStorageResources): MainRuntimeAuthority {
            val ledger = SqlTaskLedger(database, AndroidOperationLogger)
            val broker = CapabilityBroker(ledger, ledger, storage.capabilityEpochs, SystemWallClock)
            val tools = MainRuntimeTools(broker, Process.myUid())
            val ptc = MainPtcAuthority(storage.chatRepository)
            val subagents = MainSubagentAuthority(
                ledger,
                storage.agentWorkspace,
                storage::chatDatabase,
                SystemWallClock,
                AndroidOperationLogger,
            )
            return MainRuntimeAuthority(ledger, tools, ptc, subagents)
        }
    }
}

private class MainRuntimeComposition(
    val scope: CoroutineScope,
    private val authority: MainRuntimeAuthority,
    val supervisor: TaskSupervisor,
    val controller: RuntimeController,
    val completionSource: NotesCompletionSource,
    val shell: com.deepstudent.services.execution.api.ShellConsole,
) {
    val ledger get() = authority.ledger
    val tools get() = authority.tools
    val ptc get() = authority.ptc
    val subagents get() = authority.subagents

    companion object {
        fun create(
            authority: MainRuntimeAuthority,
            ownerId: String,
            storage: MainStorageResources,
            script: MainScriptResources,
            shellRouter: ShellRouter,
            chat: MainChatRuntime,
            conversation: MainChatConversationRuntime,
        ): MainRuntimeComposition {
            val ledger = authority.ledger
            val tools = authority.tools
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
            try {
                val shell = MainShellTasks(shellRouter, tools.broker)
                val source = NotesCompletionSource(storage.noteTasks, storage.noteCancellations)
                val registry = runtimeRegistry(storage, script, shell, source, chat, conversation, authority)
                val leases = LeaseManager(
                    ledger,
                    SystemWallClock,
                    ownerId,
                    MainRuntimeResources.LEASE_DURATION,
                )
                val supervisor = TaskSupervisor(
                    scope,
                    ledger,
                    leases,
                    registry,
                    SystemWallClock,
                    AndroidOperationLogger,
                )
                val controller = RuntimeController(
                    ledger,
                    supervisor,
                    TaskIdSource { TaskId.parse("task_${UUID.randomUUID()}") },
                    SystemWallClock,
                    resumableKinds = registry.resumableKinds,
                )
                authority.ptc.bind(controller, script.ptcReceipts, AndroidOperationLogger)
                conversation.goalPorts(controller, scope)
                return MainRuntimeComposition(scope, authority, supervisor, controller, source, shell.console(controller, scope))
            } catch (failure: Exception) {
                scope.coroutineContext[Job]?.cancel()
                throw failure
            }
        }
    }
}

private fun runtimeRegistry(
    storage: MainStorageResources,
    script: MainScriptResources,
    shell: MainShellTasks,
    source: NotesCompletionSource,
    chat: MainChatRuntime,
    conversation: MainChatConversationRuntime,
    authority: MainRuntimeAuthority,
): HandlerRegistry {
    val createNote = NoteCreationHandler(storage.noteTasks)
    val ptc = script.ptcHandler(authority.tools, authority.ptc::parentTasks)
    return HandlerRegistry(
        mapOf(
            MainRuntimeResources.NOTE_CREATE to createNote,
            MainRuntimeResources.SCHEDULED_NOTE_CREATE to
                NoteCreationHandler(storage.noteTasks, ScheduledNoteExecution::beforeWrite),
            MainRuntimeResources.NOTE_IMPORT to NoteStreamImport(
                storage.noteStreamReader(),
                NoteImportStorageAdapter(storage),
            ),
            RuntimeChatStreams.KIND to ChatStreamHandler(NetworkChatStream(storage.network), storage.chatRepository),
            ChatTurnContract.KIND to chat.handler,
            ChatGenerationTask.KIND to conversation.handler,
            MainScriptResources.KIND to script.handler(authority.tools),
            MainShellTasks.KIND to shell.handler,
            MainPtcChildTasks.KIND to ptc,
        ),
        mapOf(
            MainRuntimeResources.NOTE_CREATE to source,
            MainRuntimeResources.SCHEDULED_NOTE_CREATE to source,
            MainRuntimeResources.NOTE_IMPORT to source,
            MainScriptResources.KIND to script.completionSource,
            ChatTurnContract.KIND to chat.completion,
            ChatGenerationTask.KIND to conversation.completion,
            MainPtcChildTasks.KIND to script.completionSource,
        ),
        resumableKinds = setOf(MainRuntimeResources.SCHEDULED_NOTE_CREATE),
    )
}

private fun openProcessDatabase(parent: File): Pair<RuntimeProcessLock, SqlDatabase> {
    val processLock = RuntimeProcessLock.acquire(parent)
    return try {
        processLock to DatabaseRegistry.openLocal(File(parent, "runtime.db"), log = AndroidDatabaseLog)
    } catch (failure: Exception) {
        closeResource(processLock, failure)
        throw failure
    }
}

private fun closeResource(resource: AutoCloseable?, failure: Throwable?): Throwable? = try {
    resource?.close()
    failure
} catch (closeFailure: Throwable) {
    if (failure == null) {
        closeFailure
    } else {
        failure.addSuppressed(closeFailure)
        failure
    }
}
