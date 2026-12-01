package com.deepstudent.app.runtime.tools

import android.os.Process
import com.deepstudent.core.common.json.JsonValue
import com.deepstudent.features.plugins.api.LocalPluginInstallState
import com.deepstudent.features.plugins.api.LocalPluginPolicy
import com.deepstudent.features.plugins.api.PluginOwnerId
import com.deepstudent.features.plugins.api.PluginTrust
import com.deepstudent.services.runtime.api.RuntimeTaskContext
import com.deepstudent.services.tools.api.ToolAccess
import com.deepstudent.services.tools.api.ToolBinding
import com.deepstudent.services.tools.api.ToolBindingResolver
import com.deepstudent.services.tools.api.ToolCaller
import com.deepstudent.services.tools.api.ToolDescriptor
import com.deepstudent.services.tools.api.ToolHandler
import com.deepstudent.services.tools.api.ToolHandlerResult
import com.deepstudent.services.tools.api.ToolOrigin
import com.deepstudent.services.tools.api.ToolPolicy
import com.deepstudent.services.tools.api.ToolProvenance
import com.deepstudent.services.tools.api.ToolSchema
import com.deepstudent.services.tools.api.ToolSensitivity
import com.deepstudent.services.tools.api.ToolSession
import com.deepstudent.services.tools.api.ToolTarget
import com.deepstudent.services.tools.api.ToolTurnState
import com.deepstudent.services.tools.backend.ToolDispatcher
import com.deepstudent.services.tools.backend.ToolRegistry
import kotlinx.coroutines.runBlocking
import java.io.File
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

/**
 * Test-only wiring for one synthetic, trusted local plugin contribution over the real runtime/chat
 * SQLite and the real capability broker. There is no install, network, file or system tool here.
 */
internal class S317PluginFixture(root: File = s317DeviceTempDirectory("s317-plugin-")) : AutoCloseable {
    val base = S317CapabilityFixture(root)
    val owner: PluginOwnerId = PluginOwnerId.parse(OWNER)
    val state: AtomicReference<LocalPluginInstallState> = AtomicReference(installedState())
    val policy: LocalPluginPolicy = FakeLocalPolicy(state)
    val pluginCalls = AtomicInteger()
    val highCalls = AtomicInteger()

    val registry: ToolRegistry = ToolRegistry().apply {
        register(pluginDescriptor(PLUGIN_READ, ToolSensitivity.MEDIUM), pluginHandler())
        register(pluginDescriptor(PLUGIN_EXTRA, ToolSensitivity.MEDIUM), pluginHandler())
        register(pluginDescriptor(PLUGIN_LOW, ToolSensitivity.LOW), pluginHandler())
        register(pluginDescriptor(WRONG_OWNER, ToolSensitivity.MEDIUM, OTHER_OWNER), pluginHandler())
        register(highDescriptor(), highHandler())
        register(
            S316BuiltinToolCatalog.descriptor(S316BuiltinToolCatalog.ADD),
            S316BuiltinToolCatalog.handlerFor(S316BuiltinToolCatalog.ADD),
        )
    }

    private val delegate = ToolBindingResolver { caller, descriptor, _ ->
        when (descriptor.name) {
            PLUGIN_READ, PLUGIN_EXTRA, PLUGIN_LOW, WRONG_OWNER -> pluginBinding()
            HIGH, S316BuiltinToolCatalog.ADD -> hostBinding()
            else -> null
        }
    }

    fun dispatcher(contributions: Set<String> = CONTRIBUTIONS): ToolDispatcher =
        ToolDispatcher(registry, S317PluginBindingResolver(owner, policy, contributions, delegate))

    fun gate(context: RuntimeTaskContext): S317CapabilityGate = S317CapabilityGate(base.broker, context)

    fun pluginCaller(principal: String = owner.value): ToolCaller = ToolCaller(ToolOrigin.PLUGIN, principal)

    fun hostCaller(): ToolCaller = ToolCaller(ToolOrigin.CHAT, "host-chat")

    fun installedState(
        ownerId: PluginOwnerId = owner,
        installed: Boolean = true,
        enabled: Boolean = true,
        trusted: Boolean = true,
        trust: PluginTrust = PluginTrust.RESTRICTED,
        fullTrust: Boolean = false,
    ): LocalPluginInstallState = LocalPluginInstallState(ownerId, installed, enabled, trusted, trust, fullTrust)

    fun args(): JsonValue = JsonValue.obj("a" to JsonValue.integer(1), "b" to JsonValue.integer(2))

    fun start(handler: com.deepstudent.services.runtime.api.RuntimeTaskHandler) = base.start(handler)

    suspend fun terminal(controller: com.deepstudent.services.runtime.backend.RuntimeController) = base.terminal(controller)

    suspend fun auditCodes(task: com.deepstudent.services.runtime.api.RuntimeTaskGeneration) = base.auditCodes(task)

    suspend fun approvals(task: com.deepstudent.services.runtime.api.RuntimeTaskGeneration) = base.ledger.approvals(task, null, 20)

    suspend fun ticket() = base.ticket()

    suspend fun ticketCleared() = base.ticketCleared()

    override fun close() {
        base.close()
    }

    private fun pluginDescriptor(name: String, sensitivity: ToolSensitivity, ownerValue: String = owner.value): ToolDescriptor =
        ToolDescriptor(
            name = name,
            owner = ownerValue,
            version = 1,
            description = "synthetic plugin contribution",
            input = ToolSchema.signedIntegerPair("a", "b"),
            policy = ToolPolicy(
                capability = "plugin.s317-fixture",
                targets = setOf(ToolTarget.APP),
                access = ToolAccess.READ,
                sensitivity = sensitivity,
                provenance = ToolProvenance.EXTERNAL,
            ),
        )

    private fun highDescriptor(): ToolDescriptor = ToolDescriptor(
        name = HIGH,
        owner = "script",
        version = 1,
        description = "synthetic host high tool",
        input = ToolSchema.signedIntegerPair("a", "b"),
        policy = ToolPolicy(
            capability = "script.pure",
            targets = setOf(ToolTarget.APP),
            access = ToolAccess.NONE,
            sensitivity = ToolSensitivity.HIGH,
            provenance = ToolProvenance.LOCAL,
        ),
    )

    private fun pluginHandler(): ToolHandler = ToolHandler {
        pluginCalls.incrementAndGet()
        ToolHandlerResult.Success(JsonValue.obj("value" to JsonValue.text("synthetic-plugin")))
    }

    private fun highHandler(): ToolHandler = ToolHandler {
        highCalls.incrementAndGet()
        ToolHandlerResult.Success(JsonValue.obj("ok" to JsonValue.bool(true)))
    }

    private fun pluginBinding(): ToolBinding = ToolBinding(ToolTarget.APP, APP_UID, owner.value, DURATION_MILLIS, OUTPUT_BYTES)

    private fun hostBinding(): ToolBinding = ToolBinding(ToolTarget.APP, APP_UID, null, DURATION_MILLIS, OUTPUT_BYTES)

    private class FakeLocalPolicy(private val state: AtomicReference<LocalPluginInstallState>) : LocalPluginPolicy {
        override fun inspect(): LocalPluginInstallState = state.get()

        override fun setLocalInstall(
            installed: Boolean?,
            enabled: Boolean?,
            trusted: Boolean?,
            trust: PluginTrust?,
        ): LocalPluginInstallState = error("test policy is read-only")

        override fun uninstall(authorized: Boolean, deleteData: Boolean) = error("test policy is read-only")
    }

    companion object {
        const val OWNER = "plugin.s317-fixture"
        const val PLUGIN_READ = "plugin_s317_fixture_read"
        const val PLUGIN_EXTRA = "plugin_s317_fixture_extra"
        const val PLUGIN_LOW = "plugin_s317_fixture_low"
        const val WRONG_OWNER = "plugin_s317_fixture_wrong_owner"
        const val OTHER_OWNER = "plugin.other-fixture"
        const val HIGH = "s317_fixture_high"
        val APP_UID: Int get() = Process.myUid()
        const val DURATION_MILLIS = 8_000L
        const val OUTPUT_BYTES = 65_536
        val CONTRIBUTIONS = setOf(PLUGIN_READ, PLUGIN_LOW, WRONG_OWNER)
    }
}
