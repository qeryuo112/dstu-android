package com.deepstudent.app.runtime

import com.deepstudent.app.BuildConfig
import com.deepstudent.app.DstuApplication
import com.deepstudent.app.execution.ShellRouter
import com.deepstudent.app.runtime.agent.MainWorkspaceTurnSource
import com.deepstudent.app.runtime.skills.MainLocalSkills
import com.deepstudent.app.runtime.skills.MainSkillChatSource
import com.deepstudent.app.runtime.skills.MainSkillHost
import com.deepstudent.app.runtime.subagent.MainSubagentTurnSource
import com.deepstudent.app.runtime.terminal.MainAgentDevicePorts
import com.deepstudent.app.runtime.terminal.MainShellTurnSource
import com.deepstudent.app.runtime.tools.MainMemoryTurnSource
import com.deepstudent.app.runtime.tools.MainProviderToolRound
import com.deepstudent.app.runtime.tools.MainPtcTurnSource
import com.deepstudent.app.runtime.tools.S318AttachmentArtifacts
import com.deepstudent.app.runtime.tools.S318ProviderToolLoop
import com.deepstudent.app.storage.AndroidOperationLogger
import com.deepstudent.app.storage.MainStorageResources
import com.deepstudent.core.common.logging.Logger
import com.deepstudent.core.common.time.SystemWallClock
import com.deepstudent.features.chat.api.ChatConversationPorts
import com.deepstudent.features.chat.backend.application.ChatGenerationTransport
import com.deepstudent.features.chat.backend.application.ChatRunBudgetPolicy
import com.deepstudent.features.chat.backend.application.RuntimeChatGeneration
import com.deepstudent.features.chat.data.ChatBranchAssetCopies
import com.deepstudent.features.chat.data.SqlChatConversationMutations
import com.deepstudent.features.chat.data.SqlChatGenerationStore
import com.deepstudent.features.chat.data.SqlChatHistoryAttachments
import com.deepstudent.features.chat.data.SqlChatTurnStore
import com.deepstudent.features.chat.data.SqlChatTurnUsageReconciler
import com.deepstudent.platform.database.SqlDatabase
import com.deepstudent.services.runtime.api.BusinessCompletionSource
import com.deepstudent.services.runtime.api.RecoveryDecision
import com.deepstudent.services.runtime.api.RecoveryHandler
import com.deepstudent.services.runtime.backend.RuntimeController

internal suspend fun DstuApplication.chatConversation(): ChatConversationPorts = runtime().let {
    it.conversation.ports(it.controller)
}

internal class MainChatConversationRuntime private constructor(
    private val mutations: SqlChatConversationMutations,
    val handler: RuntimeChatGeneration,
    val completion: BusinessCompletionSource,
    val recovery: RecoveryHandler,
    val skillHost: MainSkillHost?,
    private val goals: com.deepstudent.app.runtime.goal.MainChatGoals,
) {
    fun ports(controller: RuntimeController): ChatConversationPorts =
        ChatConversationPorts(mutations, handler.operations(controller, controller, controller, controller))

    fun goalPorts(controller: RuntimeController, scope: kotlinx.coroutines.CoroutineScope) = goals.bind(controller, scope)

    companion object {
        fun create(
            storage: MainStorageResources,
            provider: MainProviderRuntime,
            completion: BusinessCompletionSource,
            authority: MainRuntimeAuthority,
            skills: MainLocalSkills?,
            shellRouter: ShellRouter,
            devicePorts: MainAgentDevicePorts? = null,
        ): MainChatConversationRuntime {
            val tools = authority.tools
            val attachments = MainChatAttachments(storage, MainDeepSeekFiles(storage.network, provider.access.credentials))
            val replay = MainGenerationAttachmentReplay(
                storage.attachments,
                SqlChatHistoryAttachments(storage::chatDatabase),
                attachments,
            )
            val loop = S318ProviderToolLoop(
                provider.config,
                provider.access,
                tools.catalog,
                tools.dispatcher,
                S318AttachmentArtifacts(storage.attachmentStreams),
                logger = AndroidOperationLogger,
            )
            val workspace = MainWorkspaceTurnSource(storage.agentWorkspace)
            val source = skills?.let { MainSkillChatSource(workspace, it, AndroidOperationLogger) } ?: workspace
            val memorySource = MainMemoryTurnSource(source, storage.memoryNotes)
            val ptcSource = MainPtcTurnSource(memorySource, authority.ptc, AndroidOperationLogger)
            val shell = MainShellTurnSource(ptcSource, shellRouter, AndroidOperationLogger)
            val scoped = devicePorts?.appendTo(shell, AndroidOperationLogger) ?: shell
            val subagentSource = MainSubagentTurnSource(authority.subagents, provider.config, provider.access)
            val transport = MainChatGenerationTransport(
                provider.config,
                provider.access,
                provider.context,
                provider.modelPolicy,
                replay,
                MainProviderToolRound(loop, tools, scoped, subagentSource),
                allowUnauthenticatedTestLoopback = BuildConfig.DEBUG && BuildConfig.APPLICATION_ID == "com.deepstudent.app.s2device",
            )
            return create(
                storage::chatDatabase,
                storage::chatUsageDatabase,
                transport,
                AndroidOperationLogger,
                completion,
                skills?.let { MainSkillHost(it, storage.chatRepository) },
                MainChatBranchAssetCopies(storage.activeRoot),
            )
        }

        fun create(
            chat: () -> SqlDatabase,
            usage: () -> SqlDatabase,
            transport: ChatGenerationTransport,
            logger: Logger,
            completion: BusinessCompletionSource = UsageReconciledChatCompletion(
                SqlChatTurnStore(chat, logger = logger),
                SqlChatTurnUsageReconciler(chat, usage, logger = logger),
            ),
            skillHost: MainSkillHost? = null,
            branchAssetCopies: ChatBranchAssetCopies? = null,
        ): MainChatConversationRuntime {
            val store = SqlChatGenerationStore(chat, ChatRunBudgetPolicy)
            val recovery = RecoveryHandler { task ->
                store.interrupt(task.taskId, task.ownership.generation, SystemWallClock.now())
                RecoveryDecision.Interrupted
            }
            val goals = com.deepstudent.app.runtime.goal.MainChatGoals(chat, logger)
            if (transport is MainChatGenerationTransport) transport.attachGoals(goals)
            val handler = RuntimeChatGeneration(store, transport, logger, goalSubmissions = goals)
            goals.attach(handler)
            return MainChatConversationRuntime(
                SqlChatConversationMutations(chat, logger, branchAssetCopies = branchAssetCopies),
                handler,
                completion,
                recovery,
                skillHost,
                goals,
            )
        }
    }
}
