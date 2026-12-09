package com.deepstudent.app.runtime.tools

import com.deepstudent.app.runtime.agent.MainScopedChatTool
import com.deepstudent.app.storage.AndroidOperationLogger
import com.deepstudent.core.common.id.Digests
import com.deepstudent.core.common.json.JsonValue
import com.deepstudent.core.common.logging.Logger
import com.deepstudent.features.chat.backend.application.ChatGenerationRunScope
import com.deepstudent.features.plugins.api.LocalPluginPolicy
import com.deepstudent.features.plugins.api.PluginOwnerId
import com.deepstudent.services.runtime.api.RuntimeTaskContext
import com.deepstudent.services.runtime.backend.CapabilityBroker
import com.deepstudent.services.script.api.ScriptLimits
import com.deepstudent.services.tools.api.ToolBinding
import com.deepstudent.services.tools.api.ToolBindingResolver
import com.deepstudent.services.tools.api.ToolCaller
import com.deepstudent.services.tools.api.ToolCatalog
import com.deepstudent.services.tools.api.ToolDescriptor
import com.deepstudent.services.tools.api.ToolDispatchPort
import com.deepstudent.services.tools.api.ToolHandler
import com.deepstudent.services.tools.api.ToolOrigin
import com.deepstudent.services.tools.api.ToolProvenance
import com.deepstudent.services.tools.api.ToolSensitivity
import com.deepstudent.services.tools.api.ToolSession
import com.deepstudent.services.tools.api.ToolTarget
import com.deepstudent.services.tools.api.ToolTurnState
import com.deepstudent.services.tools.backend.ToolDispatcher
import com.deepstudent.services.tools.backend.ToolRegistry
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Mutex

/** Process-owned tool assembly; only trusted App code gets the loader and dispatch ports. */
internal class MainRuntimeTools(val broker: CapabilityBroker, appUid: Int, private val logger: Logger = AndroidOperationLogger) {
    private val registry = S316BuiltinToolCatalog.registry()
    private val builtins = registry.snapshot().associateBy { it.name }
    private val appBinding = ToolBinding(
        ToolTarget.APP,
        appUid,
        resourceKey = null,
        durationMillis = MAX_EXECUTION_MILLIS,
        outputBytes = ScriptLimits.DEFAULT_MAX_RESULT_BYTES,
    )
    private val pluginLock = Any()
    private val pluginBindings = mutableMapOf<String, PluginContribution>()

    val dispatcher: ToolDispatchPort = ToolDispatcher(registry, ToolBindingResolver(::resolve), logger)
    val catalog: ToolCatalog = object : ToolCatalog {
        override fun lookup(name: String): ToolDescriptor? = registry.lookup(name)?.takeIf(::visible)

        override fun snapshot(): List<ToolDescriptor> = registry.snapshot().filter(::visible)
    }

    fun chatTurn(context: RuntimeTaskContext, approvalLane: Mutex = Mutex()): MainToolTurn =
        MainToolTurn(dispatcher, broker, context, approvalLane, logger)

    fun registerChatTools(session: ToolSession, scope: ChatGenerationRunScope, tools: List<MainScopedChatTool>): AutoCloseable? {
        if (tools.isEmpty()) return null
        return registry.registerScoped(
            session,
            tools.map { tool ->
                val binding = tool.trustedBinding ?: appBinding.copy(
                    resourceKey = tool.resourceKey,
                    durationMillis = tool.durationMillis ?: appBinding.durationMillis,
                )
                ToolRegistry.ScopedTool(tool.descriptor, tool.handler(scope), binding, tool.review)
            },
        )
    }

    fun registerPlugin(owner: PluginOwnerId, policy: LocalPluginPolicy, descriptor: ToolDescriptor, handler: ToolHandler): AutoCloseable {
        require(descriptor.owner == owner.value) { "descriptor owner does not match the plugin" }
        require(descriptor.policy.targets == setOf(ToolTarget.APP)) { "plugin tools must target APP only" }
        require(descriptor.policy.sensitivity != ToolSensitivity.LOW && descriptor.policy.provenance == ToolProvenance.EXTERNAL) {
            "plugin tools must be external and at least medium sensitivity"
        }
        // A replacement needs a new binding identity even if the loader reuses the descriptor.
        val registered =
            ToolDescriptor(
                descriptor.name,
                descriptor.owner,
                descriptor.version,
                descriptor.description,
                descriptor.input,
                descriptor.policy,
            )
        val binding = appBinding.copy(resourceKey = owner.value)
        val resolver = S317PluginBindingResolver(owner, policy, setOf(registered.name)) { _, _, arguments ->
            binding.takeIf { arguments is JsonValue.Object }
        }
        require(policy.inspect().ownerId == owner) { "local policy owner does not match the plugin" }
        val contribution = PluginContribution(registered, resolver)
        val handle = synchronized(pluginLock) {
            registry.register(registered, handler).also { pluginBindings[registered.name] = contribution }
        }
        return AutoCloseable {
            synchronized(pluginLock) {
                if (registry.unregister(handle)) pluginBindings.remove(registered.name)
            }
        }
    }

    private fun resolve(caller: ToolCaller, descriptor: ToolDescriptor, arguments: JsonValue): ToolBinding? = when (caller.origin) {
        ToolOrigin.CHAT, ToolOrigin.SCRIPT -> appBinding.takeIf { isBuiltin(descriptor) }
        ToolOrigin.PLUGIN -> resolvePlugin(caller, descriptor, arguments)
    }

    private fun isBuiltin(descriptor: ToolDescriptor): Boolean = builtins[descriptor.name] === descriptor

    private fun resolvePlugin(caller: ToolCaller, descriptor: ToolDescriptor, arguments: JsonValue): ToolBinding? {
        val contribution = synchronized(pluginLock) { pluginBindings[descriptor.name] } ?: return null
        if (contribution.descriptor !== descriptor) return null
        val binding = contribution.resolver.resolve(caller, descriptor, arguments) ?: return null
        // The local policy read does not hold the registration lock. Refuse changes during it.
        return synchronized(pluginLock) { binding.takeIf { pluginBindings[descriptor.name] === contribution } }
    }

    private fun visible(descriptor: ToolDescriptor): Boolean {
        if (isBuiltin(descriptor)) return true
        return try {
            val caller = ToolCaller(ToolOrigin.PLUGIN, descriptor.owner)
            resolvePlugin(caller, descriptor, JsonValue.Object.EMPTY) != null
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            false
        }
    }

    private class PluginContribution(val descriptor: ToolDescriptor, val resolver: S317PluginBindingResolver)

    private companion object {
        const val MAX_EXECUTION_MILLIS = 15_000L
    }
}

/** One turn on its real parent task; plugin sessions share the chat session's gate and taint. */
internal class MainToolTurn(
    val dispatcher: ToolDispatchPort,
    broker: CapabilityBroker,
    context: RuntimeTaskContext,
    approvalLane: Mutex,
    logger: Logger,
) {
    private val gate = S317CapabilityGate(broker, context, approvalLane, logger)
    private val turn = ToolTurnState()
    val chat: ToolSession = ToolSession(
        ToolCaller(ToolOrigin.CHAT, "chat." + Digests.sha256HexUtf8("${context.taskId.value}\u0000${context.generation}")),
        gate,
        turn,
    )

    fun plugin(owner: PluginOwnerId): ToolSession = ToolSession(ToolCaller(ToolOrigin.PLUGIN, owner.value), gate, turn)
}
