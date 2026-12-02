package com.deepstudent.app.runtime.tools

import com.deepstudent.app.DstuApplication
import com.deepstudent.app.runtime.skills.isActiveSkillSession
import com.deepstudent.core.common.logging.Logger
import com.deepstudent.features.chat.api.ChatRepository
import com.deepstudent.services.runtime.api.RuntimeTaskQuery
import com.deepstudent.services.runtime.backend.RuntimeController
import com.deepstudent.services.script.data.SqlS321PtcReceiptStore
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicReference

internal suspend fun DstuApplication.agentPtc(): MainPtcHost = runtime().ptc.host

internal class MainPtcHost(private val chat: ChatRepository, private val authority: MainPtcAuthority) {
    suspend fun enable(sessionId: String): AutoCloseable {
        check(chat.load(sessionId)?.session.isActiveSkillSession(sessionId)) { "PTC requires an active chat session" }
        return authority.enable(sessionId)
    }
}

internal class MainPtcAuthority(chat: ChatRepository) {
    private data class Binding(val query: RuntimeTaskQuery, val tasks: MainPtcChildTasks)

    private val binding = AtomicReference<Binding>()
    private val enabled = ConcurrentHashMap<String, Any>()
    val host = MainPtcHost(chat, this)

    fun bind(controller: RuntimeController, receipts: SqlS321PtcReceiptStore, logger: Logger) {
        val ready = Binding(controller, MainPtcChildTasks(controller, receipts, logger = logger))
        check(binding.compareAndSet(null, ready)) { "PTC authority is already bound" }
    }

    fun parentTasks(): RuntimeTaskQuery = bound().query
    fun childTasks(): MainPtcChildTasks = bound().tasks
    fun isEnabled(sessionId: String): Boolean = enabled.containsKey(sessionId)

    fun enable(sessionId: String): AutoCloseable {
        bound()
        val key = Any()
        check(enabled.putIfAbsent(sessionId, key) == null) { "PTC is already enabled for this session" }
        return AutoCloseable { enabled.remove(sessionId, key) }
    }

    private fun bound(): Binding = checkNotNull(binding.get()) { "PTC runtime is not bound" }
}
