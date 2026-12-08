package com.deepstudent.app.scheduling.automation.ui

import com.deepstudent.app.runtime.automation.AutomationModelAuth
import com.deepstudent.app.runtime.automation.AutomationModelDraft
import com.deepstudent.core.common.error.DstuError
import com.deepstudent.core.common.error.DstuException
import com.deepstudent.features.workflow.api.AutomationAction
import com.deepstudent.features.workflow.api.AutomationAgent
import com.deepstudent.features.workflow.api.AutomationAttempt
import com.deepstudent.features.workflow.api.AutomationDefinition
import com.deepstudent.features.workflow.api.AutomationDelivery
import com.deepstudent.features.workflow.api.AutomationDraft
import com.deepstudent.features.workflow.api.AutomationOptions
import com.deepstudent.features.workflow.api.AutomationRun
import com.deepstudent.features.workflow.api.AutomationRunStatus
import com.deepstudent.features.workflow.api.AutomationRunTimes
import com.deepstudent.features.workflow.api.AutomationSchedule
import com.deepstudent.features.workflow.api.AutomationScheduleKind
import com.deepstudent.features.workflow.api.AutomationSessionMode
import com.deepstudent.features.workflow.api.AutomationTiming
import com.deepstudent.features.workflow.api.AutomationTrigger
import com.deepstudent.services.providers.api.AuthMode
import com.deepstudent.services.providers.api.ProviderProtocol
import java.time.Instant
import java.time.ZoneId
import java.util.concurrent.atomic.AtomicInteger

/** Observable fake of the narrow port; it records exactly which calls the UI boundary made. */
internal class FakeAutomationWorkspacePort(initial: List<AutomationDefinition> = emptyList()) : AutomationWorkspacePort {
    val definitions = initial.toMutableList()
    val calls = mutableListOf<String>()
    val runs = linkedMapOf<String, AutomationRun>()
    val authorized = mutableMapOf<Pair<String, Long>, Boolean>()
    var model: AutomationModelDraft? = null
    var failNext: Exception? = null
    var conflictOnUpdate = false
    var authorizeGrants = true
    var hideAuthorization = false
    private val counter = AtomicInteger()
    private val runCounter = AtomicInteger()

    /** One-shot gate awaited inside [record] before the call proceeds. */
    var gate: kotlinx.coroutines.CompletableDeferred<Unit>? = null

    /** Held model read: lets a test interleave another state change while the read is in flight. */
    var modelGate: kotlinx.coroutines.CompletableDeferred<Unit>? = null

    /** Observes one history read; a test measures whether the UI ever runs two of them at once. */
    var onRuns: (suspend () -> Unit)? = null

    private suspend fun <T> record(call: String, body: suspend () -> T): T {
        gate?.let { held ->
            gate = null
            held.await()
        }
        calls += call
        failNext?.let { failure ->
            failNext = null
            throw failure
        }
        return body()
    }

    override suspend fun list(): List<AutomationDefinition> = record("list") { definitions.toList() }

    override suspend fun create(draft: AutomationDraft): AutomationDefinition = record("create") {
        val created = AutomationDefinition("def-${counter.incrementAndGet()}", 1, draft, timing(FIXED_NOW), null)
        definitions += created
        created
    }

    /** Same fences as the real store: enabled goes through setEnabled, trusted policy is read-only. */
    override suspend fun update(id: String, expectedVersion: Long, draft: AutomationDraft): AutomationDefinition =
        record("update:$id@$expectedVersion") {
            if (conflictOnUpdate) conflict()
            val current = requireDefinition(id)
            if (current.version != expectedVersion) conflict()
            if (draft.enabled != current.draft.enabled) useEnableCommand()
            if (draft.agent?.trustedProfileJson != current.draft.agent?.trustedProfileJson) profileReadOnly()
            val updated = current.copy(version = current.version + 1, draft = draft, timing = timing(FIXED_NOW))
            definitions[definitions.indexOf(current)] = updated
            updated
        }

    override suspend fun setEnabled(id: String, expectedVersion: Long, enabled: Boolean): AutomationDefinition =
        record("enable:$id@$expectedVersion=$enabled") {
            val current = requireDefinition(id)
            if (current.version != expectedVersion) conflict()
            val updated = current.copy(version = current.version + 1, draft = current.draft.copy(enabled = enabled))
            definitions[definitions.indexOf(current)] = updated
            updated
        }

    override suspend fun delete(id: String, expectedVersion: Long): Unit = record("delete:$id@$expectedVersion") {
        definitions.removeIf { it.id == id && it.version == expectedVersion }
    }

    override suspend fun runNow(id: String, expectedVersion: Long) = record("run:$id@$expectedVersion") {
        val definition = requireDefinition(id)
        val runId = "run-${runCounter.incrementAndGet()}"
        val run = AutomationRun(
            id = runId,
            automationId = id,
            dedupeKey = "$id:$runId",
            trigger = AutomationTrigger.MANUAL,
            status = AutomationRunStatus.QUEUED,
            attempt = AutomationAttempt(1, definition.draft.options.maxRetries + 1, null, null, null, false),
            times = AutomationRunTimes(FIXED_NOW, FIXED_NOW, FIXED_NOW, null, null, null),
            delivery = AutomationDelivery(null, emptyList(), null, null),
        )
        runs[runId] = run
        Unit
    }

    override suspend fun listRuns(id: String): List<AutomationRun> = record("runs:$id") {
        onRuns?.invoke()
        runsNewestFirst(id)
    }

    override suspend fun cancel(runId: String): Boolean = record("cancel:$runId") {
        val run = runs[runId] ?: return@record false
        runs[runId] = run.copy(status = AutomationRunStatus.CANCELLED)
        true
    }

    override suspend fun currentModel(): AutomationModelDraft? = record("model") {
        modelGate?.let { held ->
            modelGate = null
            held.await()
        }
        model
    }

    /** Same normalization as MainAutomationModels, and the same rule: a changed binding drops every grant. */
    override suspend fun confirmModel(draft: AutomationModelDraft) = record("confirmModel:${draft.modelId}") {
        val candidate = normalized(draft)
        val keepGrants = model?.let { normalized(it) } == candidate
        model = candidate
        if (!keepGrants) authorized.clear()
    }

    override suspend fun clearModel() = record("clearModel") {
        model = null
        authorized.clear()
    }

    override suspend fun isAuthorized(id: String, version: Long): Boolean = record("isAuthorized:$id@$version") {
        authorized[id to version] == true
    }

    /** Mirrors the store fence: an allowance names exactly the version the user saw. */
    override suspend fun authorize(id: String, version: Long) = record("authorize:$id@$version") {
        val current = requireDefinition(id)
        if (current.version != version) conflict()
        if (authorizeGrants) authorized[id to version] = true
    }

    /** Mirrors MainAutomationModels.normalized: trim the endpoint and its trailing slash, trim ids, lower wire names. */
    private fun normalized(draft: AutomationModelDraft): AutomationModelDraft = draft.copy(
        endpoint = draft.endpoint.trim().trimEnd('/'),
        modelId = draft.modelId.trim(),
        auth = draft.auth.copy(
            protocol = draft.protocol.trim().lowercase(java.util.Locale.ROOT),
            authMode = draft.authMode.trim().lowercase(java.util.Locale.ROOT),
        ),
    )

    private fun requireDefinition(id: String): AutomationDefinition =
        definitions.firstOrNull { it.id == id } ?: throw DstuException(DstuError.notFound("AUTOMATION_NOT_FOUND", "missing"))

    private fun conflict(): Nothing = throw DstuException(DstuError.conflict("AUTOMATION_CONFLICT", "version changed"))

    private fun useEnableCommand(): Nothing = throw DstuException(
        DstuError.conflict("AUTOMATION_USE_ENABLE_COMMAND", "enabled must be changed through setEnabled"),
    )

    private fun profileReadOnly(): Nothing = throw DstuException(
        DstuError.unauthorized("AUTOMATION_PROFILE_READ_ONLY", "trusted profile is read-only on Android"),
    )

    fun bump(id: String, change: (AutomationDraft) -> AutomationDraft) {
        val index = definitions.indexOfFirst { it.id == id }
        val current = definitions[index]
        definitions[index] = current.copy(version = current.version + 1, draft = change(current.draft))
    }

    fun addRun(id: String, runId: String, status: AutomationRunStatus, scheduledFor: Instant = FIXED_NOW, error: String? = null) {
        val run = AutomationRun(
            runId,
            id,
            "$id:$runId",
            AutomationTrigger.SCHEDULE,
            status,
            AutomationAttempt(1, 3, null, null, null, false),
            AutomationRunTimes(scheduledFor, scheduledFor, scheduledFor, null, null, null),
            AutomationDelivery(null, emptyList(), null, error),
        )
        runs[runId] = run
    }

    /** Newest-first, like SqlAutomationRunStore: ORDER BY created_at DESC,id DESC. */
    fun runsNewestFirst(id: String, limit: Int = 50): List<AutomationRun> = runs.values.filter { it.automationId == id }
        .sortedWith(compareByDescending<AutomationRun> { it.times.createdAt }.thenByDescending { it.id })
        .take(limit)

    companion object {
        val FIXED_NOW: Instant = Instant.parse("2026-12-08T02:00:00Z")
        val FIXED_ZONE: ZoneId = ZoneId.of("Asia/Shanghai")

        fun definition(id: String, version: Long, draft: AutomationDraft = notifyDraft()): AutomationDefinition = AutomationDefinition(
            id = id,
            version = version,
            draft = draft,
            timing = AutomationTiming(FIXED_NOW, FIXED_NOW, null, Instant.parse("2026-12-08T01:30:00Z")),
            agentSessionId = null,
        )

        fun notifyDraft(
            name: String = "晨间摘要",
            enabled: Boolean = true,
            source: String = "session-keep",
            agent: AutomationAgent? = null,
            options: AutomationOptions = AutomationOptions(),
        ): AutomationDraft = AutomationDraft(
            name = name,
            schedule = AutomationSchedule(
                kind = AutomationScheduleKind.DAILY,
                time = "07:00",
                timezone = "Asia/Shanghai",
            ),
            prompt = "汇总昨日笔记",
            enabled = enabled,
            action = if (agent == null) AutomationAction.NOTIFY else AutomationAction.AGENT_TURN,
            agent = agent,
            options = options,
            sourceSessionId = source,
        )

        fun agentDraft(
            name: String = "夜间整理",
            enabled: Boolean = false,
            heartbeat: Boolean = true,
            trusted: String? = "{\"policy\":\"keep\"}",
            modelId: String? = "deepseek-chat",
        ): AutomationDraft = notifyDraft(
            name = name,
            enabled = enabled,
            agent = AutomationAgent(
                prompt = "整理笔记",
                sessionMode = AutomationSessionMode.NAMED,
                modelId = modelId,
                heartbeat = heartbeat,
                trustedProfileJson = trusted,
            ),
            options = AutomationOptions(maxRetries = 4, retryBackoffSeconds = 120, timeoutSeconds = 900),
        )

        fun timing(now: Instant): AutomationTiming = AutomationTiming(now, now, null, Instant.parse("2026-12-08T01:30:00Z"))

        fun modelDraft(model: String = "deepseek-chat"): AutomationModelDraft = AutomationModelDraft(
            profileId = "local-profile",
            endpoint = "https://s323.example.test/v1",
            modelId = model,
            window = 65536,
            auth = AutomationModelAuth(
                "deepseek",
                ProviderProtocol.OPENAI_CHAT_COMPLETIONS.wireName,
                AuthMode.BEARER_API_KEY.wireName,
                "provider.chat.local",
            ),
            inputLimit = 32768,
        )

        fun modelForm(model: String = "deepseek-chat"): AutomationModelForm = AutomationModelForm(
            auth = AutomationModelAuthForm(
                providerType = "deepseek",
                protocol = ProviderProtocol.OPENAI_CHAT_COMPLETIONS,
                authMode = AuthMode.BEARER_API_KEY,
                credentialReference = "provider.chat.local",
            ),
            endpoint = "https://s323.example.test/v1",
            profileId = "local-profile",
            modelId = model,
            window = "65536",
            inputLimit = "32768",
        )
    }
}
