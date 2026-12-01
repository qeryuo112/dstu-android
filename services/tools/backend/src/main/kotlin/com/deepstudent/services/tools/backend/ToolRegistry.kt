package com.deepstudent.services.tools.backend

import com.deepstudent.services.tools.api.ToolCatalog
import com.deepstudent.services.tools.api.ToolDescriptor
import com.deepstudent.services.tools.api.ToolHandler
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

    fun register(descriptor: ToolDescriptor, handler: ToolHandler): ToolHandle = synchronized(lock) {
        require(!entries.containsKey(descriptor.name)) { "tool ${descriptor.name} is already registered" }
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

    /** Dispatcher-only identity port; never part of the public catalog. */
    internal class Entry(val handle: ToolHandle, val descriptor: ToolDescriptor, val handler: ToolHandler)
}
