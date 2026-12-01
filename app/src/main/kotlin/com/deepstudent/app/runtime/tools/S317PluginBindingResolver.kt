package com.deepstudent.app.runtime.tools

import com.deepstudent.core.common.json.JsonValue
import com.deepstudent.features.plugins.api.LocalPluginPolicy
import com.deepstudent.features.plugins.api.PluginOwnerId
import com.deepstudent.features.plugins.api.PluginTrust
import com.deepstudent.services.tools.api.ToolBinding
import com.deepstudent.services.tools.api.ToolBindingResolver
import com.deepstudent.services.tools.api.ToolCaller
import com.deepstudent.services.tools.api.ToolDescriptor
import com.deepstudent.services.tools.api.ToolOrigin
import com.deepstudent.services.tools.api.ToolSensitivity
import java.util.Collections

/**
 * Trust admission for the isolated host's synthetic plugin contributions. Only the exact
 * registered contribution of one `plugin.*` owner may reach the trusted host delegate; plugin
 * artifacts never fall through to the ordinary host path, and host tools are never reachable from
 * `ToolOrigin.PLUGIN`. Current `LocalPluginPolicy.inspect()` state decides admission on every
 * resolve; the host delegate still supplies the actual machine binding.
 */
internal class S317PluginBindingResolver(
    private val owner: PluginOwnerId,
    private val localPolicy: LocalPluginPolicy,
    contributionNames: Set<String>,
    private val delegate: ToolBindingResolver,
) : ToolBindingResolver {
    private val contributions: Set<String> = Collections.unmodifiableSet(LinkedHashSet(contributionNames))

    init {
        require(owner.ownerKind == PLUGIN_KIND) { "plugin binding resolver requires a plugin.* owner" }
        require(contributions.size <= MAX_CONTRIBUTIONS) { "plugin contribution table is too large" }
        require(contributions.all { it.startsWith(CONTRIBUTION_PREFIX) && ToolDescriptor.NAME_PATTERN.matches(it) }) {
            "plugin contributions must be safe provider_ qualified names"
        }
    }

    override fun resolve(caller: ToolCaller, descriptor: ToolDescriptor, arguments: JsonValue): ToolBinding? = when {
        isPluginArtifact(descriptor) -> pluginArtifact(caller, descriptor, arguments)
        caller.origin == ToolOrigin.PLUGIN -> null
        else -> delegate.resolve(caller, descriptor, arguments)
    }

    private fun pluginArtifact(caller: ToolCaller, descriptor: ToolDescriptor, arguments: JsonValue): ToolBinding? {
        if (!isOwnContribution(caller, descriptor)) return null
        if (descriptor.policy.sensitivity == ToolSensitivity.LOW) return null
        if (!trustedNow()) return null
        return delegate.resolve(caller, descriptor, arguments)
    }

    private fun isOwnContribution(caller: ToolCaller, descriptor: ToolDescriptor): Boolean = caller.origin == ToolOrigin.PLUGIN &&
        caller.principal == owner.value &&
        descriptor.owner == owner.value &&
        descriptor.name in contributions

    private fun trustedNow(): Boolean {
        val state = localPolicy.inspect()
        return state.ownerId == owner &&
            state.installed &&
            state.enabled &&
            state.trusted &&
            state.trust != PluginTrust.UNTRUSTED
    }

    private fun isPluginArtifact(descriptor: ToolDescriptor): Boolean = descriptor.name.startsWith(CONTRIBUTION_PREFIX) ||
        descriptor.owner.startsWith("$PLUGIN_KIND.") ||
        descriptor.owner.startsWith("skill.")

    private companion object {
        const val PLUGIN_KIND = "plugin"
        const val CONTRIBUTION_PREFIX = "plugin_"
        const val MAX_CONTRIBUTIONS = 256
    }
}
