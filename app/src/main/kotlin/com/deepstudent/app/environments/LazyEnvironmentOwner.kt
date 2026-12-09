package com.deepstudent.app.environments

import com.deepstudent.features.environments.api.EnvironmentManager
import com.deepstudent.features.environments.api.EnvironmentPackagePlans
import com.deepstudent.features.environments.data.EnvironmentConsole
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

internal class OpenedEnvironment(
    val manager: EnvironmentManager,
    val console: EnvironmentConsole?,
    val packagePlans: EnvironmentPackagePlans?,
    val close: () -> Unit,
) {
    constructor(manager: EnvironmentManager, console: EnvironmentConsole? = null, close: () -> Unit) :
        this(manager, console, null, close)
}

/**
 * Construction and workspace restoration do no environment I/O. Owner survives panel/Activity recreation.
 * Tool probes reuse the resident environment and otherwise open only when [hasStoredEnvironment] already
 * finds one on disk; explicit [get] always opens.
 */
internal class LazyEnvironmentOwner(
    private val hasStoredEnvironment: () -> Boolean = { true },
    private val open: suspend () -> OpenedEnvironment,
) {
    private val mutex = Mutex()

    @Volatile private var resources: OpenedEnvironment? = null
    private var closed = false
    val isInitialized: Boolean get() = resources != null

    suspend fun get(): EnvironmentManager = opened().manager

    suspend fun console(): EnvironmentConsole? = residentOrStored { it.console }

    suspend fun packagePlans(): EnvironmentPackagePlans? = residentOrStored { it.packagePlans }

    private suspend fun opened(): OpenedEnvironment = mutex.withLock {
        check(!closed) { "environment owner is closed" }
        resources ?: open().also { resources = it }
    }

    private suspend fun <T> residentOrStored(select: (OpenedEnvironment) -> T?): T? = mutex.withLock {
        check(!closed) { "environment owner is closed" }
        val current = resources ?: if (hasStoredEnvironment()) open().also { resources = it } else null
        current?.let(select)
    }

    suspend fun close() = mutex.withLock {
        if (closed) return@withLock
        closed = true
        resources?.close?.invoke()
        resources = null
    }
}
