package com.deepstudent.app.runtime.goal

import com.deepstudent.core.common.id.TaskId
import com.deepstudent.core.common.logging.Logger
import com.deepstudent.core.common.time.SystemWallClock
import com.deepstudent.features.chat.api.ChatGenerationIntent
import com.deepstudent.features.chat.api.ChatGenerationModel
import com.deepstudent.features.chat.api.ChatGenerationRequest
import com.deepstudent.features.chat.api.goal.ChatGoal
import com.deepstudent.features.chat.api.goal.ChatGoalOperations
import com.deepstudent.features.chat.api.goal.ChatGoalStatus
import com.deepstudent.features.chat.backend.application.RuntimeChatGeneration
import com.deepstudent.features.chat.backend.goal.ChatGoalCreation
import com.deepstudent.features.chat.backend.goal.ChatGoalRules
import com.deepstudent.features.chat.backend.goal.ChatGoalSubmissions
import com.deepstudent.features.chat.backend.goal.ChatGoalTurn
import com.deepstudent.features.chat.data.goal.SqlChatGoalStore
import com.deepstudent.platform.database.SqlDatabase
import com.deepstudent.services.runtime.api.RuntimeState
import com.deepstudent.services.runtime.api.TaskHandle
import com.deepstudent.services.runtime.backend.RuntimeController
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

internal class MainChatGoals(database: () -> SqlDatabase, private val logger: Logger) :
    ChatGoalOperations,
    ChatGoalSubmissions {
    val store = SqlChatGoalStore(database)
    val commands = com.deepstudent.features.chat.data.goal.SqlChatGoalCommands(database)
    private val locks = Array(32) { Mutex() }
    private val sessions = ConcurrentHashMap<String, LocalGoalSession>()
    private lateinit var handler: RuntimeChatGeneration
    private var host: GoalHost? = null

    fun attach(handler: RuntimeChatGeneration) {
        check(!this::handler.isInitialized) { "goal handler already attached" }
        this.handler = handler
    }

    fun bind(controller: RuntimeController, scope: CoroutineScope): ChatGoalOperations {
        synchronized(this) {
            val existing = host
            check(existing == null || existing.controller === controller) { "goal owner changed" }
            if (existing == null) host = GoalHost(controller, scope)
        }
        return this
    }

    override suspend fun get(sessionId: String) = store.get(sessionId)
    override fun observe(sessionId: String) = store.observe(sessionId)

    override suspend fun create(sessionId: String, objective: String, tokenBudget: Long?, model: ChatGenerationModel): ChatGoal =
        lock(sessionId).withLock {
            checkNotNull(host) { "goal owner is not bound" }
            val goal = store.create(sessionId, objective, tokenBudget, SystemWallClock.now())
            val state = state(sessionId)
            state.epoch = Math.addExact(state.epoch, 1L)
            state.model = model
            wake(goal, state)
            goal
        }

    override suspend fun edit(sessionId: String, goalId: String, revision: Long, objective: String, tokenBudget: Long?): ChatGoal =
        lock(sessionId).withLock {
            store.edit(sessionId, goalId, revision, objective, tokenBudget, SystemWallClock.now())
        }

    override suspend fun pause(sessionId: String, goalId: String, revision: Long): ChatGoal = lock(sessionId).withLock {
        val goal = store.pause(sessionId, goalId, revision, SystemWallClock.now())
        invalidate(sessionId)
        goal
    }

    override suspend fun resume(sessionId: String, goalId: String, revision: Long, model: ChatGenerationModel): ChatGoal =
        lock(sessionId).withLock {
            val host = checkNotNull(host) { "goal owner is not bound" }
            val state = state(sessionId)
            val snapshot = state.owned?.let { host.controller.snapshot(it.id) }
            val owned = snapshot?.takeIf { !it.state.terminal }?.let {
                com.deepstudent.services.runtime.api.RuntimeTaskGeneration(it.taskId, it.ownership.generation)
            }
            val goal = store.resume(sessionId, goalId, revision, SystemWallClock.now(), owned)
            state.epoch = Math.addExact(state.epoch, 1L)
            state.model = model
            wake(goal, state)
            goal
        }

    override suspend fun clear(sessionId: String, goalId: String, revision: Long) = lock(sessionId).withLock {
        store.clear(sessionId, goalId, revision)
        invalidate(sessionId)
    }

    override suspend fun submit(request: ChatGenerationRequest, allowedTokenBudget: Long?): TaskHandle {
        require(request.intent is ChatGenerationIntent.Send) { "goal creation authorization requires a Send" }
        val creation = ChatGoalCreation(allowedTokenBudget)
        return submitUser(request, creation) { turn -> handler.submitGoal(checkNotNull(host).controller, request, checkNotNull(turn)) }
    }

    override suspend fun submit(request: ChatGenerationRequest, enqueue: suspend (ChatGoalTurn?) -> TaskHandle): TaskHandle =
        submitUser(request, null, enqueue)

    private suspend fun submitUser(
        request: ChatGenerationRequest,
        creation: ChatGoalCreation?,
        enqueue: suspend (ChatGoalTurn?) -> TaskHandle,
    ): TaskHandle = lock(request.sessionId).withLock {
        val state = state(request.sessionId)
        val owned = state.owned
        if (owned != null && owned.requestId != request.requestId) {
            com.deepstudent.features.chat.api.chatConflict("CHAT_SESSION_STREAMING", "another turn is still streaming in this chat")
        }
        val goal = if (request.intent is ChatGenerationIntent.Send) {
            store.get(request.sessionId)?.takeIf { it.status == ChatGoalStatus.ACTIVE || it.status == ChatGoalStatus.WAITING_USER }
        } else {
            null
        }
        val turn = if (goal != null || creation != null) ChatGoalTurn(goal, false, creation) else null
        val task = enqueue(turn)
        if (turn != null && !task.deduplicated) {
            state.model = request.models.first().forContinuation()
            monitor(request.sessionId, task, false, state, request.requestId)
        }
        task
    }

    private suspend fun wake(goal: ChatGoal, state: LocalGoalSession) {
        if (state.owned != null) {
            state.requested = GoalWakeIntent(goal.goalId, state.epoch)
            return
        }
        state.requested = null
        if (ChatGoalRules.exhausted(goal)) {
            store.stop(goal, ChatGoalStatus.BUDGET_LIMITED, SystemWallClock.now())
            return
        }
        val host = checkNotNull(host)
        val model = checkNotNull(state.model)
        val request = ChatGenerationRequest(
            "goal_${UUID.randomUUID()}",
            goal.sessionId,
            null,
            ChatGenerationIntent.Send("继续推进当前会话目标。"),
            listOf(model),
        )
        val task = handler.submitGoal(host.controller, request, ChatGoalTurn(goal, true))
        state.model = model.forContinuation()
        if (!task.deduplicated) monitor(goal.sessionId, task, true, state, request.requestId)
    }

    private fun monitor(sessionId: String, task: TaskHandle, wake: Boolean, state: LocalGoalSession, requestId: String) {
        val host = checkNotNull(host)
        val owned = OwnedGoalTask(task.taskId, wake, state.epoch, requestId)
        state.owned = owned
        host.scope.launch {
            try {
                val terminal = host.controller.observeSnapshots(task.taskId).filterNotNull().first { it.state.terminal }
                afterTerminal(sessionId, owned, state, terminal)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                logger.warn(
                    "chat.goal",
                    fields = com.deepstudent.core.common.json.JsonValue.Object.Builder().put("stage", "terminal")
                        .put("result", "failed").put("session_id", sessionId).put("task_id", task.taskId.value).build(),
                )
            } finally {
                lock(sessionId).withLock { if (state.owned === owned) state.owned = null }
            }
        }
    }

    private suspend fun afterTerminal(
        sessionId: String,
        owned: OwnedGoalTask,
        state: LocalGoalSession,
        terminal: com.deepstudent.services.runtime.api.RuntimeSnapshot,
    ) = lock(sessionId).withLock {
        if (state.owned !== owned) return@withLock
        state.owned = null
        store.refresh()
        val goal = continuationGoal(sessionId, owned, state, terminal) ?: return@withLock
        wake(goal, state)
    }

    private suspend fun continuationGoal(
        sessionId: String,
        owned: OwnedGoalTask,
        state: LocalGoalSession,
        terminal: com.deepstudent.services.runtime.api.RuntimeSnapshot,
    ): ChatGoal? {
        val requested = state.requested
        state.requested = null
        val expected = if (requested != null) {
            if (requested.epoch != state.epoch) return null
            requested.goalId
        } else {
            if (state.epoch != owned.epoch || terminal.state != RuntimeState.COMPLETED) return null
            store.boundGoalId(terminal.taskId, terminal.ownership.generation) ?: return null
        }
        return store.get(sessionId)?.takeIf { it.goalId == expected && it.status == ChatGoalStatus.ACTIVE }
    }

    private suspend fun invalidate(sessionId: String) {
        val state = state(sessionId)
        state.epoch = Math.addExact(state.epoch, 1L)
        state.requested = null
        val task = state.owned?.takeIf { it.wake } ?: return
        val controller = checkNotNull(host).controller
        val snapshot = controller.snapshot(task.id) ?: return
        if (!snapshot.state.terminal) controller.cancelIfGeneration(task.id, snapshot.ownership.generation)
    }

    private fun lock(sessionId: String) = locks[(sessionId.hashCode() and Int.MAX_VALUE) % locks.size]
    private fun state(sessionId: String) = sessions.computeIfAbsent(sessionId) { LocalGoalSession() }
}

private class GoalHost(val controller: RuntimeController, val scope: CoroutineScope)
private class OwnedGoalTask(val id: TaskId, val wake: Boolean, val epoch: Long, val requestId: String)
private class GoalWakeIntent(val goalId: String, val epoch: Long)
private class LocalGoalSession {
    var requested: GoalWakeIntent? = null
    var epoch = 0L
    var model: ChatGenerationModel? = null
    var owned: OwnedGoalTask? = null
}

private fun ChatGenerationModel.forContinuation() = ChatGenerationModel(modelId, configId, route, budget, confirmation = confirmation)
