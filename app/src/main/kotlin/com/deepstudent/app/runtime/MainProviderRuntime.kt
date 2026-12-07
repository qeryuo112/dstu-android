package com.deepstudent.app.runtime

import com.deepstudent.app.BuildConfig
import com.deepstudent.app.storage.AndroidOperationLogger
import com.deepstudent.features.chat.api.ChatContextHistoryReader
import com.deepstudent.features.chat.api.ChatRepository
import com.deepstudent.features.chat.api.ModelPlaygroundPorts
import com.deepstudent.features.chat.backend.context.ContextCompiler
import com.deepstudent.features.memory.backend.MemorySearchService
import com.deepstudent.features.memory.data.NotesMemorySearchAdapter
import com.deepstudent.platform.network.NetworkTransport
import com.deepstudent.platform.security.CredentialStore
import com.deepstudent.services.providers.api.ProviderCallAccess
import com.deepstudent.services.providers.api.ProviderConfigService
import com.deepstudent.services.providers.backend.ProviderConfigResolver
import com.deepstudent.services.providers.data.codex.CodexAuthSettingsPort
import com.deepstudent.services.providers.data.codex.CodexOAuthService
import com.deepstudent.services.providers.data.vendorModelListPort
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking

/** Provider and account ports for the main process; no UI or other process owns credentials. */
internal class MainProviderRuntime private constructor(
    val config: ProviderConfigService,
    val access: ProviderCallAccess,
    val conversations: MainProviderConversations,
    val context: MainCompiledChatContext,
    val modelPolicy: MainChatModelPolicy,
    private val lifetime: MainProviderLifetime,
    val playground: ModelPlaygroundPorts?,
) : AutoCloseable {
    val codex: CodexAuthSettingsPort get() = lifetime.codex
    val codexBrowser: MainCodexBrowserLogin get() = lifetime.codexBrowser

    override fun close() = lifetime.close()

    companion object {
        fun create(
            network: NetworkTransport,
            conversations: ChatRepository,
            contextHistory: ChatContextHistoryReader,
            storage: com.deepstudent.app.storage.MainStorageResources,
            credentials: suspend () -> CredentialStore?,
        ): MainProviderRuntime {
            val auth = CodexOAuthService(network, MainCodexSessionVault(credentials), logger = AndroidOperationLogger)
            val adapters = mainProviderAdapters(network, AndroidOperationLogger, BuildConfig.DEBUG, auth)
            val config = ProviderConfigResolver(allowLoopback = BuildConfig.DEBUG)
            val access = ProviderCallAccess(mainProviderCredentials(credentials), adapters)
            val lifetime = MainProviderLifetime(auth)
            val compaction = MainChatCompactionService(
                contextHistory,
                storage::chatDatabase,
                config,
                access,
                storage.memoryNotes,
                lifetime.compactionScope,
            )
            val context = MainCompiledChatContext(
                contextHistory,
                ContextCompiler(logger = AndroidOperationLogger),
                MemorySearchService(NotesMemorySearchAdapter(storage.memoryNotes)),
                compaction,
            )
            val policy = MainChatModelPolicy(
                com.deepstudent.services.providers.backend.FrozenModelCapabilityDirectory(),
                com.deepstudent.services.providers.backend.TiktokenTokenizer(),
            )
            val attachments = MainChatAttachments(storage, MainDeepSeekFiles(network, access.credentials))
            val chat = MainProviderConversations(conversations, config, access, context, attachments, policy)
            val playground = if (BuildConfig.DEBUG) {
                MainModelPlayground(chat, vendorModelListPort(network, AndroidOperationLogger), access.credentials, allowLoopback = true)
            } else {
                null
            }
            return MainProviderRuntime(config, access, chat, context, policy, lifetime, playground)
        }
    }
}

private class MainProviderLifetime(private val service: CodexOAuthService) : AutoCloseable {
    val compactionScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    val codex: CodexAuthSettingsPort get() = service
    val codexBrowser = MainCodexBrowserLogin(codex)

    override fun close() {
        runBlocking { compactionScope.coroutineContext[Job]?.cancelAndJoin() }
        codexBrowser.close()
        service.close()
    }
}
