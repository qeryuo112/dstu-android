package com.deepstudent.services.tools.backend

import com.deepstudent.core.common.json.JsonValue
import com.deepstudent.services.tools.api.ToolBinding
import com.deepstudent.services.tools.api.ToolCatalog
import com.deepstudent.services.tools.api.ToolDescriptor
import com.deepstudent.services.tools.api.ToolHandler
import com.deepstudent.services.tools.api.ToolOrigin
import com.deepstudent.services.tools.api.ToolSession
import java.util.IdentityHashMap
import java.util.TreeMap

/** Opaque registration identity; equality is reference identity only. */
class ToolHandle internal constructor()

/**
 * Versioned tool registry with atomic lookup, registration and unregistration.
 * A name can be registered once; only the current handle can remove an entry.
 */
class ToolRegistry : ToolCatalog {
    private val lock = Any()
    private val entries = TreeMap<String, Entry>()
    private val scoped = IdentityHashMap<ToolSession, Map<String, Entry>>()

    fun register(descriptor: ToolDescriptor, handler: ToolHandler): ToolHandle = synchronized(lock) {
        val name = descriptor.name
        require(name !in entries && scoped.values.none { name in it }) { "tool $name is already registered" }
        val handle = ToolHandle()
        entries[descriptor.name] = Entry(handle, descriptor, handler)
        handle
    }

    fun unregister(handle: ToolHandle): Boolean = synchronized(lock) {
        val match = entries.entries.firstOrNull { it.value.handle === handle } ?: return false
        entries.remove(match.key)
        true
    }

    override fun lookup(name: String): ToolDescriptor? = synchronized(lock) { entries[name]?.descriptor }

    override fun snapshot(): List<ToolDescriptor> = synchronized(lock) {
        entries.values.map { it.descriptor }
    }

    internal fun find(name: String): Entry? = synchronized(lock) { entries[name] }

    internal fun isCurrent(handle: ToolHandle): Boolean = synchronized(lock) {
        entries.values.any { it.handle === handle }
    }

    class ScopedTool(
        val descriptor: ToolDescriptor,
        val handler: ToolHandler,
        val binding: ToolBinding,
        val review: ((JsonValue) -> String)? = null,
    )

    /** The registration is visible only to this exact chat session, until the handle is closed. */
    fun registerScoped(session: ToolSession, tools: List<ScopedTool>): AutoCloseable {
        require(session.caller.origin == ToolOrigin.CHAT) { "scoped tools require a chat session" }
        val registration = tools.associate { tool ->
            tool.descriptor.name to Entry(ToolHandle(), tool.descriptor, tool.handler, tool.binding, tool.review)
        }
        require(registration.size == tools.size) { "duplicate scoped tool name" }
        synchronized(lock) {
            require(!scoped.containsKey(session)) { "chat session already has a tool scope" }
            require(registration.keys.none(entries::containsKey)) { "scoped tool conflicts with a global tool" }
            scoped[session] = registration
        }
        return AutoCloseable {
            synchronized(lock) {
                if (scoped[session] === registration) scoped.remove(session)
            }
        }
    }

    internal fun find(session: ToolSession, name: String): Entry? = synchronized(lock) {
        scoped[session]?.get(name) ?: entries[name]
    }

    /** Dispatcher-only identity port; never part of the public catalog. */
    internal class Entry(
        val handle: ToolHandle,
        val descriptor: ToolDescriptor,
        val handler: ToolHandler,
        val trustedBinding: ToolBinding? = null,
        val review: ((JsonValue) -> String)? = null,
    )
}
