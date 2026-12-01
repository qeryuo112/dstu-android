package com.deepstudent.features.chat.backend.application

import com.deepstudent.core.common.id.TaskId
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import java.util.concurrent.ConcurrentHashMap

internal data class ChatVariantAddress(val taskId: TaskId, val sessionId: String, val variantId: String)

internal class ChatVariantLifecycle {
    private val live = ConcurrentHashMap<ChatVariantAddress, Registration>()

    fun register(address: ChatVariantAddress): Registration {
        val entry = Registration { live.remove(address, it) }
        check(live.putIfAbsent(address, entry) == null) { "variant execution already owned" }
        return entry
    }

    fun cancel(address: ChatVariantAddress): Boolean = live[address]?.cancel() ?: false

    class Registration(private val release: (Registration) -> Unit) : AutoCloseable {
        private var job: Job? = null
        private var cancelled = false
        private var closed = false

        suspend fun execute(run: suspend (() -> Boolean) -> Unit) {
            val owner = checkNotNull(currentCoroutineContext()[Job])
            synchronized(this) {
                check(!closed && job == null) { "variant execution already owned" }
                job = owner
            }
            run(::wasCancelled)
        }

        @Synchronized
        private fun wasCancelled() = cancelled

        fun cancel(): Boolean {
            val running = synchronized(this) {
                if (closed || cancelled || job?.isCompleted == true) return false
                cancelled = true
                job
            }
            running?.cancel()
            return true
        }

        override fun close() {
            synchronized(this) {
                closed = true
            }
            release(this)
        }
    }
}
