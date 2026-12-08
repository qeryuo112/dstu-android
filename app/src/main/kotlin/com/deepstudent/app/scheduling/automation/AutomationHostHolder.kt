package com.deepstudent.app.scheduling.automation

import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * One lazily opened automation owner per Application (never shared across process instances).
 * Opening runs the startup recovery exactly once, after the runtime owns the process lock.
 */
internal class AutomationHostHolder {
    private val lock = Mutex()

    @Volatile private var owner: MainAutomationSchedules? = null

    suspend fun get(open: suspend () -> MainAutomationSchedules): MainAutomationSchedules = lock.withLock {
        owner ?: open().also { created ->
            created.recoverInterrupted()
            created.replanAll()
            owner = created
        }
    }
}
