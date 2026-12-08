package com.deepstudent.app.scheduling.automation.ui

import androidx.compose.runtime.MutableState
import androidx.compose.runtime.mutableStateOf
import com.deepstudent.features.workflow.api.AutomationRun
import com.deepstudent.features.workflow.api.AutomationRunStatus
import com.deepstudent.features.workflow.ui.ScheduleShapeFields
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** JVM proof of the UI boundary: only the fake narrow port is observed, never a real scheduler. */
class S325AutomationWorkspaceTest {

    private val job = SupervisorJob()
    private val uiScope = CoroutineScope(job + Dispatchers.Unconfined)

    @After
    fun tearDown() {
        uiScope.cancel()
    }

    /** Mirrors how the Compose section delivers controller state: a snapshot state read on the UI side. */
    private fun bind(controller: AutomationWorkspaceController): MutableState<AutomationSiteState> {
        val observed = mutableStateOf(controller.state)
        controller.updates = observed
        return observed
    }

    private fun panel(port: FakeAutomationWorkspacePort): Pair<AutomationWorkspaceController, MutableState<AutomationSiteState>> {
        val controller =
            AutomationWorkspaceController(port, now = {
                FakeAutomationWorkspacePort.FIXED_NOW
            }, zone = FakeAutomationWorkspacePort.FIXED_ZONE)
        return controller to bind(controller)
    }

    /** The UI launches actions on its own scope; this waits for that scope to publish the final state. */
    private fun await(controller: AutomationWorkspaceController, block: () -> Boolean) = runBlocking {
        repeat(400) {
            if (block()) return@runBlocking
            delay(5)
        }
        throw AssertionError("UI state did not settle: ${controller.state}")
    }

    /** Starts on the UI scope like a button click, then lets the caller wait while the action runs. */
    private fun onUi(controller: AutomationWorkspaceController, action: suspend AutomationWorkspaceController.() -> Unit) {
        uiScope.launch { controller.action() }
    }

    private fun shape(
        kind: com.deepstudent.features.workflow.api.AutomationScheduleKind,
        time: String = "08:00",
        weekday: String = "1",
        weekdays: String = "",
        month: String = "1",
        interval: String = "30",
        date: String = "",
        zone: String = "Asia/Shanghai",
    ) = ScheduleShapeFields(
        kind = kind,
        time = time,
        weekday = weekday,
        weekdays = weekdays,
        dayOfMonth = month,
        intervalMinutes = interval,
        date = date,
        timezone = zone,
    )

    @Test
    fun createOncePublishesToTheObservedUiStateOnlyAfterThePortWrites(): Unit = runBlocking {
        val port = FakeAutomationWorkspacePort()
        val (controller, observed) = panel(port)
        controller.refresh()
        controller.loadModel()
        controller.startCreate()
        controller.changeForm(
            AutomationForm(
                name = "周会提醒",
                prompt = "提醒我周会",
                schedule = shape(com.deepstudent.features.workflow.api.AutomationScheduleKind.ONCE, time = "23:50", date = "2026-12-08"),
            ),
        )
        assertEquals("周会提醒", observed.value.editing?.form?.name)
        onUi(controller) { save() }
        await(controller) { observed.value.definitions.isNotEmpty() }
        val saved = port.definitions.single().draft
        assertEquals(
            com.deepstudent.features.workflow.api.AutomationSchedule(
                com.deepstudent.features.workflow.api.AutomationScheduleKind.ONCE,
                "23:50",
                date = "2026-12-08",
                timezone = "Asia/Shanghai",
            ),
            saved.schedule,
        )
        assertTrue(saved.enabled)
        assertNull(observed.value.editing)
        assertEquals("周会提醒", observed.value.definitions.single().draft.name)
        assertEquals("notify", authorizationLabel(observed.value.definitions.single(), observed.value))
    }

    @Test
    fun invalidNumericInputNeverCallsThePortAndShowsAFieldMessage(): Unit = runBlocking {
        val port = FakeAutomationWorkspacePort()
        val (controller, observed) = panel(port)
        controller.refresh()
        listOf("abc", "3", "2000").forEach { bad ->
            controller.startCreate()
            controller.changeForm(
                AutomationForm(
                    name = "间隔",
                    prompt = "巡检",
                    schedule = shape(com.deepstudent.features.workflow.api.AutomationScheduleKind.INTERVAL, interval = bad, zone = ""),
                ),
            )
            onUi(controller) { save() }
            await(controller) { observed.value.message == AutomationMessage.INVALID_FORM }
            controller.dismissMessage()
        }
        assertEquals(0, port.calls.count { it.startsWith("create") })
        assertTrue(port.definitions.isEmpty())
    }

    @Test
    fun multiDayWeeklyKeepsEveryDayAndUsesSharedNormalization(): Unit = runBlocking {
        val port = FakeAutomationWorkspacePort()
        val (controller, _) = panel(port)
        controller.refresh()
        controller.startCreate()
        controller.changeForm(
            AutomationForm(
                name = "每周多日",
                prompt = "周报",
                schedule = shape(com.deepstudent.features.workflow.api.AutomationScheduleKind.WEEKLY, time = "09:15", weekdays = "5,1,3"),
            ),
        )
        controller.save()
        assertEquals("1,3,4,5", toggleDay("5,1,3", 4))
        assertEquals("3,5", toggleDay("5,1,3", 1))
        assertEquals(
            com.deepstudent.features.workflow.api.AutomationSchedule(
                com.deepstudent.features.workflow.api.AutomationScheduleKind.WEEKLY,
                "09:15",
                weekday = 1,
                weekdays = listOf(1, 3, 5),
                timezone = "Asia/Shanghai",
            ),
            port.definitions.single().draft.schedule,
        )
    }

    /** Storage contract: update never carries an enabled change; toggle is its own command. */
    @Test
    fun editingAnEnabledAgentKeepsItEnabledAndNeverTopplesThroughUpdate(): Unit = runBlocking {
        val port = FakeAutomationWorkspacePort()
        val original = FakeAutomationWorkspacePort.definition(
            "def-a",
            4,
            FakeAutomationWorkspacePort.agentDraft(name = "常驻整理", enabled = true),
        )
        port.definitions += original
        val (controller, observed) = panel(port)
        controller.refresh()
        controller.openEditor(original)
        val name = requireNotNull(observed.value.editing).form.name
        controller.changeForm(requireNotNull(observed.value.editing).form.copy(name = "$name 2"))
        controller.save()
        assertNull(observed.value.message)
        assertTrue(port.definitions.single().draft.enabled)
        assertEquals("$name 2", port.definitions.single().draft.name)
        assertTrue(port.calls.none { it.startsWith("create") })
        assertTrue(port.calls.none { it.startsWith("enable") })
    }

    @Test
    fun editingAnEnabledAgentWritesOnlyShownFieldsAndKeepsStoredShape(): Unit = runBlocking {
        val port = FakeAutomationWorkspacePort()
        val original = FakeAutomationWorkspacePort.definition(
            "def-a",
            4,
            FakeAutomationWorkspacePort.agentDraft(name = "常驻整理", enabled = true),
        )
        port.definitions += original
        val (controller, observed) = panel(port)
        controller.refresh()
        controller.openEditor(original)
        controller.changeForm(requireNotNull(observed.value.editing).form.copy(name = "常驻整理 2", prompt = "整理并归档"))
        controller.save()
        assertNull(observed.value.message)
        val saved = port.definitions.single().draft
        assertTrue(saved.enabled)
        assertEquals("常驻整理 2", saved.name)
        assertEquals("session-keep", saved.sourceSessionId)
        assertEquals(original.draft.options, saved.options)
        assertEquals("{\"policy\":\"keep\"}", saved.agent?.trustedProfileJson)
        assertTrue(saved.agent?.heartbeat == true)
        assertEquals(listOf("update:def-a@4"), port.calls.filter { it.startsWith("update") })
        assertTrue(port.calls.none { it.startsWith("create") })
        assertTrue(port.calls.none { it.startsWith("enable") })
    }

    @Test
    fun editingKeepsHiddenAgentPolicyEnabledSessionAndUntouchedOptions(): Unit = runBlocking {
        val port = FakeAutomationWorkspacePort()
        val original = FakeAutomationWorkspacePort.definition("def-a", 4, FakeAutomationWorkspacePort.agentDraft())
        port.definitions += original
        val (controller, observed) = panel(port)
        controller.refresh()
        controller.openEditor(original)
        assertEquals("整理笔记", observed.value.editing?.form?.prompt)
        assertFalse(requireNotNull(observed.value.editing).form.showOptions)
        controller.changeForm(requireNotNull(observed.value.editing).form.copy(name = "夜间整理 2", prompt = "整理并归档"))
        controller.save()
        val saved = port.definitions.single().draft
        val agent = requireNotNull(saved.agent)
        assertTrue(agent.heartbeat)
        assertEquals("{\"policy\":\"keep\"}", agent.trustedProfileJson)
        assertEquals("session-keep", saved.sourceSessionId)
        assertFalse(saved.enabled)
        assertEquals(original.draft.options, saved.options)
        assertEquals("整理并归档", agent.prompt)
        assertEquals(5L, observed.value.definitions.single().version)
    }

    /** The contract has three late policies; an untouched edit keeps the stored one, a chosen one reaches the port. */
    @Test
    fun catchUpPolicyIsShownAndPersistedWithoutTouchingOtherOptions(): Unit = runBlocking {
        val port = FakeAutomationWorkspacePort()
        val stored = FakeAutomationWorkspacePort.definition(
            "def-a",
            3,
            FakeAutomationWorkspacePort.notifyDraft().copy(
                options = com.deepstudent.features.workflow.api.AutomationOptions(
                    catchUp = com.deepstudent.features.workflow.api.AutomationCatchUp.CATCH_UP_ALL,
                    maxRetries = 4,
                    retryBackoffSeconds = 120,
                    timeoutSeconds = 900,
                ),
            ),
        )
        port.definitions += stored
        val (controller, observed) = panel(port)
        controller.refresh()
        controller.openEditor(stored)
        val form = requireNotNull(observed.value.editing).form
        assertEquals(com.deepstudent.features.workflow.api.AutomationCatchUp.CATCH_UP_ALL, form.options.catchUp)
        controller.changeForm(form.copy(name = "改名不动策略"))
        controller.save()
        assertEquals(
            com.deepstudent.features.workflow.api.AutomationCatchUp.CATCH_UP_ALL,
            port.definitions.single().draft.options.catchUp,
        )
        assertEquals(4, port.definitions.single().draft.options.maxRetries)

        controller.openEditor(port.definitions.single())
        val edited = requireNotNull(observed.value.editing).form
        controller.changeForm(
            edited.copy(options = edited.options.copy(catchUp = com.deepstudent.features.workflow.api.AutomationCatchUp.SKIP)),
        )
        controller.save()
        assertEquals(
            com.deepstudent.features.workflow.api.AutomationCatchUp.SKIP,
            port.definitions.single().draft.options.catchUp,
        )
        assertEquals(900, port.definitions.single().draft.options.timeoutSeconds)

        controller.startCreate()
        var created = AutomationForm.draftForm().copy(name = "新策略", prompt = "p")
        created = created.copy(
            schedule = shape(com.deepstudent.features.workflow.api.AutomationScheduleKind.DAILY, time = "23:30"),
            options = created.options.copy(catchUp = com.deepstudent.features.workflow.api.AutomationCatchUp.SKIP),
        )
        controller.changeForm(created)
        controller.save()
        val fresh = port.definitions.last().draft
        assertEquals(com.deepstudent.features.workflow.api.AutomationCatchUp.SKIP, fresh.options.catchUp)
    }

    @Test
    fun optionsEditValidatesAndOnlyShownChangesPersist(): Unit = runBlocking {
        val port = FakeAutomationWorkspacePort()
        val original = FakeAutomationWorkspacePort.definition("def-a", 4, FakeAutomationWorkspacePort.agentDraft())
        port.definitions += original
        val (controller, observed) = panel(port)
        controller.refresh()
        controller.openEditor(original)
        val form = requireNotNull(observed.value.editing).form
        controller.changeForm(form.copy(showOptions = true, options = form.options.copy(timeoutSeconds = "-5")))
        controller.save()
        assertEquals(AutomationMessage.INVALID_FORM, observed.value.message)
        assertTrue(port.calls.none { it.startsWith("update") })
        controller.changeForm(form.copy(showOptions = true, options = form.options.copy(timeoutSeconds = "1200", maxRetries = "1")))
        controller.save()
        val options = port.definitions.single().draft.options
        assertEquals(1200, options.timeoutSeconds)
        assertEquals(1, options.maxRetries)
        assertEquals(120, options.retryBackoffSeconds)
    }

    /** A dedicated heartbeat definition belongs to the runtime; this form must not retarget its action. */
    @Test
    fun aDedicatedHeartbeatDefinitionCannotChangeActionFromThisForm(): Unit = runBlocking {
        val port = FakeAutomationWorkspacePort()
        val original = FakeAutomationWorkspacePort.definition(
            "def-a",
            2,
            FakeAutomationWorkspacePort.agentDraft(name = "心跳", heartbeat = true, modelId = null),
        )
        port.definitions += original
        val (controller, observed) = panel(port)
        controller.refresh()
        controller.openEditor(original)
        val form = requireNotNull(observed.value.editing).form
        assertFalse(form.actionSwitchAllowed)
        controller.changeForm(form.copy(action = com.deepstudent.features.workflow.api.AutomationAction.NOTIFY))
        controller.save()
        assertEquals(com.deepstudent.features.workflow.api.AutomationAction.AGENT_TURN, port.definitions.single().draft.action)
        assertTrue(port.calls.none { it.startsWith("update") })
        assertEquals(AutomationMessage.INVALID_FORM, observed.value.message)
    }

    @Test
    fun switchingToNotifyDropsTheAgentAndAllowsEnabled(): Unit = runBlocking {
        val port = FakeAutomationWorkspacePort()
        val original = FakeAutomationWorkspacePort.definition(
            "def-a",
            2,
            FakeAutomationWorkspacePort.agentDraft(name = "夜间整理", heartbeat = false, trusted = null),
        )
        port.definitions += original
        val (controller, observed) = panel(port)
        controller.refresh()
        controller.openEditor(original)
        controller.changeForm(
            requireNotNull(
                observed.value.editing,
            ).form.copy(action = com.deepstudent.features.workflow.api.AutomationAction.NOTIFY, enabled = true),
        )
        controller.save()
        val saved = port.definitions.single().draft
        assertNull(saved.agent)
        // Enabling is a separate command: the edit keeps the stored disabled state and never toggles it.
        assertFalse(saved.enabled)
        assertEquals("整理笔记", saved.prompt)
        assertTrue(port.calls.contains("update:def-a@2"))
        assertTrue(port.calls.none { it.startsWith("enable") })
    }

    @Test
    fun conflictReloadsTheListButNeverRetriesOrRewritesTheFormVersion(): Unit = runBlocking {
        val port = FakeAutomationWorkspacePort()
        val original = FakeAutomationWorkspacePort.definition("def-a", 3)
        port.definitions += original
        val (controller, observed) = panel(port)
        controller.refresh()
        controller.openEditor(original)
        controller.changeForm(requireNotNull(observed.value.editing).form.copy(name = "我的新名字"))
        port.conflictOnUpdate = true
        port.bump("def-a") { it.copy(name = "另一台设备改名") }
        onUi(controller) { save() }
        await(controller) { observed.value.message == AutomationMessage.VERSION_CONFLICT }
        assertEquals(listOf("update:def-a@3"), port.calls.filter { it.startsWith("update") })
        assertEquals(4L, observed.value.definitions.single().version)
        assertEquals("另一台设备改名", observed.value.definitions.single().draft.name)
        assertEquals(3L, requireNotNull(observed.value.editing).version)
        assertEquals("我的新名字", requireNotNull(observed.value.editing).form.name)
    }

    @Test
    fun editingARowThatDisappearedReportsFailureAndNeverCreatesAnotherDefinition(): Unit = runBlocking {
        val port = FakeAutomationWorkspacePort()
        val original = FakeAutomationWorkspacePort.definition("def-a", 4)
        port.definitions += original
        val (controller, observed) = panel(port)
        controller.refresh()
        controller.openEditor(original)
        controller.changeForm(requireNotNull(observed.value.editing).form.copy(name = "被删后编辑"))
        port.definitions.removeIf { it.id == "def-a" }
        // A concurrent refresh drops the row from the visible list while the editor is still open.
        controller.refresh()
        assertTrue(observed.value.definitions.isEmpty())
        assertTrue(observed.value.editing != null)
        controller.save()
        assertTrue(port.calls.none { it.startsWith("create") })
        assertTrue(port.definitions.isEmpty())
        assertEquals(AutomationMessage.SAVE_FAILED, observed.value.message)
    }

    @Test
    fun toggleIsItsOwnVersionedActionAndAStaleToggleIsNotResent(): Unit = runBlocking {
        val port = FakeAutomationWorkspacePort()
        val original = FakeAutomationWorkspacePort.definition("def-a", 7)
        port.definitions += original
        val (controller, observed) = panel(port)
        controller.refresh()
        onUi(controller) { setEnabled(original, false) }
        await(controller) { !observed.value.definitions.single().draft.enabled }
        assertEquals(listOf("enable:def-a@7=false"), port.calls.filter { it.startsWith("enable") })
        assertNull(observed.value.editing)
        assertTrue(port.calls.none { it.startsWith("update") })
        val stale = observed.value.definitions.single()
        port.bump("def-a") { it.copy(name = "已改") }
        onUi(controller) { setEnabled(stale, true) }
        await(controller) { !observed.value.busy && observed.value.message != null }
        assertEquals(listOf("enable:def-a@7=false", "enable:def-a@8=true"), port.calls.filter { it.startsWith("enable") })
        assertTrue(port.calls.none { it == "enable:def-a@9=true" })
        assertEquals(AutomationMessage.VERSION_CONFLICT, observed.value.message)
        assertFalse(observed.value.definitions.single().draft.enabled)
    }

    @Test
    fun modelConfirmAuthorizesNothingAndOnlyTheShownVersionCanBeAllowed(): Unit = runBlocking {
        val port = FakeAutomationWorkspacePort()
        val original = FakeAutomationWorkspacePort.definition("def-a", 5, FakeAutomationWorkspacePort.agentDraft())
        port.definitions += original
        val (controller, observed) = panel(port)
        controller.refresh()
        assertEquals(AutomationAuthorization.UNAUTHORIZED, observed.value.authorization["def-a"])
        controller.confirmModel(FakeAutomationWorkspacePort.modelForm())
        assertEquals(AutomationMessage.MODEL_SAVED, observed.value.message)
        assertEquals("deepseek-chat", observed.value.model?.modelId)
        assertTrue(port.calls.none { it.startsWith("authorize") })
        assertEquals(AutomationAuthorization.UNAUTHORIZED, observed.value.authorization["def-a"])
        val prompt = requireNotNull(observed.value.pendingAuthorization(original))
        assertTrue(prompt.contains("version 5"))
        assertTrue(prompt.contains("deepseek-chat"))
        controller.runNow(original)
        assertEquals(AutomationMessage.CONFIRM_PENDING, observed.value.message)
        assertTrue(port.calls.none { it.startsWith("run:") })
        onUi(controller) { authorize(original) }
        await(controller) { observed.value.authorization["def-a"] == AutomationAuthorization.ALLOWED }
        assertTrue(port.calls.contains("authorize:def-a@5"))
        assertNull(observed.value.pendingAuthorization(original))
    }

    /** A changed binding clears grants in the real store; the UI must show the read-back, not the input draft. */
    @Test
    fun confirmingAnotherModelDropsTheOldAllowanceAndShowsTheReadBackBinding(): Unit = runBlocking {
        val port = FakeAutomationWorkspacePort()
        val original = FakeAutomationWorkspacePort.definition("def-a", 5, FakeAutomationWorkspacePort.agentDraft())
        port.definitions += original
        port.model = FakeAutomationWorkspacePort.modelDraft(model = "deepseek-chat")
        port.authorized["def-a" to 5L] = true
        val (controller, observed) = panel(port)
        controller.refresh()
        assertEquals(AutomationAuthorization.ALLOWED, observed.value.authorization["def-a"])
        // The typed endpoint carries a trailing slash the store strips: input and read-back differ visibly.
        controller.confirmModel(
            FakeAutomationWorkspacePort.modelForm(model = "other-model").copy(endpoint = "https://s323.example.test/v1/"),
        )
        assertEquals(AutomationMessage.MODEL_SAVED, observed.value.message)
        assertEquals("other-model", observed.value.model?.modelId)
        assertEquals("https://s323.example.test/v1", observed.value.model?.endpoint)
        assertEquals(AutomationAuthorization.UNAUTHORIZED, observed.value.authorization["def-a"])
        assertEquals(0, port.calls.count { it.startsWith("authorize") })
        controller.runNow(observed.value.definitions.single())
        assertEquals(AutomationMessage.CONFIRM_PENDING, observed.value.message)
        assertTrue(port.calls.none { it.startsWith("run:") })
    }

    /** The same normalized binding keeps the grant the store already holds. */
    @Test
    fun reconfirmingTheSameNormalizedBindingKeepsTheExistingAllowance(): Unit = runBlocking {
        val port = FakeAutomationWorkspacePort()
        val original = FakeAutomationWorkspacePort.definition("def-a", 5, FakeAutomationWorkspacePort.agentDraft())
        port.definitions += original
        port.model = FakeAutomationWorkspacePort.modelDraft()
        port.authorized["def-a" to 5L] = true
        val (controller, observed) = panel(port)
        controller.refresh()
        controller.confirmModel(
            FakeAutomationWorkspacePort.modelForm().copy(endpoint = "https://s323.example.test/v1/"),
        )
        assertEquals(AutomationMessage.MODEL_SAVED, observed.value.message)
        assertEquals(AutomationAuthorization.ALLOWED, observed.value.authorization["def-a"])
    }

    /** A model read that is still suspended must not overwrite definitions or allowances published meanwhile. */
    @Test
    fun aSlowModelReadNeverOverwritesDefinitionsOrAllowancesPublishedMeanwhile(): Unit = runBlocking {
        val port = FakeAutomationWorkspacePort()
        val original = FakeAutomationWorkspacePort.definition("def-a", 5, FakeAutomationWorkspacePort.agentDraft())
        port.definitions += original
        port.model = FakeAutomationWorkspacePort.modelDraft()
        port.authorized["def-a" to 5L] = true
        val (controller, observed) = panel(port)
        val held = kotlinx.coroutines.CompletableDeferred<Unit>()
        port.modelGate = held
        onUi(controller) { loadModel() }
        await(controller) { port.calls.contains("model") }
        // While the model read is suspended, the real list arrives.
        onUi(controller) { refresh() }
        await(controller) {
            observed.value.definitions.isNotEmpty() &&
                observed.value.authorization["def-a"] == AutomationAuthorization.ALLOWED
        }
        held.complete(Unit)
        await(controller) { observed.value.model != null }
        await(controller) { !port.calls.contains("model") || observed.value.model != null }
        Thread.sleep(50)
        assertEquals(1, observed.value.definitions.size)
        assertEquals(AutomationAuthorization.ALLOWED, observed.value.authorization["def-a"])
        assertEquals("deepseek-chat", observed.value.model?.modelId)
    }

    @Test
    fun newAgentDefinitionWaitsDisabledUntilTheVersionIsAllowed(): Unit = runBlocking {
        val port = FakeAutomationWorkspacePort()
        val (controller, observed) = panel(port)
        controller.confirmModel(FakeAutomationWorkspacePort.modelForm())
        controller.refresh()
        controller.startCreate()
        controller.changeForm(
            AutomationForm(
                name = "夜间整理",
                prompt = "整理笔记",
                action = com.deepstudent.features.workflow.api.AutomationAction.AGENT_TURN,
                enabled = true,
                schedule = shape(com.deepstudent.features.workflow.api.AutomationScheduleKind.DAILY, time = "23:00"),
                agent = AutomationAgentFields(
                    sessionMode = com.deepstudent.features.workflow.api.AutomationSessionMode.NAMED,
                    modelId = "deepseek-chat",
                ),
            ),
        )
        controller.save()
        val created = port.definitions.single()
        assertFalse(created.draft.enabled)
        assertEquals(com.deepstudent.features.workflow.api.AutomationSessionMode.NAMED, created.draft.agent?.sessionMode)
        assertEquals("deepseek-chat", created.draft.agent?.modelId)
        assertEquals(AutomationAuthorization.UNAUTHORIZED, observed.value.authorization[created.id])
        controller.runNow(created)
        assertTrue(port.calls.none { it.startsWith("run:") })
    }

    @Test
    fun changedVersionDropsTheOldAllowanceAfterRefresh(): Unit = runBlocking {
        val port = FakeAutomationWorkspacePort()
        val original = FakeAutomationWorkspacePort.definition("def-a", 5, FakeAutomationWorkspacePort.agentDraft())
        port.definitions += original
        val (controller, observed) = panel(port)
        controller.refresh()
        controller.confirmModel(FakeAutomationWorkspacePort.modelForm())
        controller.authorize(original)
        assertEquals(AutomationAuthorization.ALLOWED, observed.value.authorization["def-a"])
        port.bump("def-a") { it.copy(prompt = "整理并归档") }
        onUi(controller) { refresh() }
        await(controller) { observed.value.definitions.single().version == 6L }
        assertEquals(AutomationAuthorization.UNAUTHORIZED, observed.value.authorization["def-a"])
        controller.runNow(observed.value.definitions.single())
        assertEquals(AutomationMessage.CONFIRM_PENDING, observed.value.message)
        assertEquals(1, port.calls.count { it.startsWith("authorize") })
    }

    @Test
    fun approvalThatThePortDoesNotPersistStaysUnauthorized(): Unit = runBlocking {
        val port = FakeAutomationWorkspacePort()
        val original = FakeAutomationWorkspacePort.definition("def-a", 5, FakeAutomationWorkspacePort.agentDraft())
        port.definitions += original
        port.authorizeGrants = false
        val (controller, observed) = panel(port)
        controller.refresh()
        controller.confirmModel(FakeAutomationWorkspacePort.modelForm())
        controller.authorize(original)
        assertEquals(AutomationAuthorization.UNAUTHORIZED, observed.value.authorization["def-a"])
        assertFalse(observed.value.authorization.values.contains(AutomationAuthorization.ALLOWED))
    }

    @Test
    fun modelFailureKeepsTheOldBindingAndConfirmationState(): Unit = runBlocking {
        val port = FakeAutomationWorkspacePort()
        port.model = FakeAutomationWorkspacePort.modelDraft()
        val (controller, observed) = panel(port)
        controller.loadModel()
        val shown = requireNotNull(observed.value.model)
        val text = listOf(shown.toString(), observed.value.toString())
        assertTrue(text.none { it.contains("headers") })
        assertTrue(text.none { it.contains("provider.chat.local") })
        assertTrue(text.none { it.contains("bearer_api_key") || it.contains("baseUrl") })
        assertEquals("provider.chat.local", AutomationModelForm.of(shown).credentialReference)
        assertEquals(
            shown.toString(),
            observed.value.credentialsFor(
                FakeAutomationWorkspacePort.definition("x", 1, FakeAutomationWorkspacePort.agentDraft()),
            )?.toString(),
        )
        assertNull(observed.value.credentialsFor(FakeAutomationWorkspacePort.definition("y", 1)))
        port.failNext = IllegalStateException("store unavailable")
        controller.confirmModel(FakeAutomationWorkspacePort.modelForm(model = "other-model"))
        assertEquals(AutomationMessage.MODEL_FAILED, observed.value.message)
        assertEquals("deepseek-chat", observed.value.model?.modelId)
        assertEquals("deepseek-chat", port.model?.modelId)
        controller.clearModel()
        assertEquals(AutomationMessage.MODEL_CLEARED, observed.value.message)
        assertNull(observed.value.model)
        assertNull(port.model)
        assertEquals(1, port.calls.count { it == "clearModel" })
        assertEquals(0, port.calls.count { it.contains("credential") })
    }

    @Test
    fun plaintextCredentialOrNonHttpsEndpointIsRejectedBeforeConfirm(): Unit = runBlocking {
        val port = FakeAutomationWorkspacePort()
        val (controller, observed) = panel(port)
        val base = FakeAutomationWorkspacePort.modelForm()
        controller.confirmModel(base.copy(auth = base.auth.copy(credentialReference = "sk-live-secret")))
        assertEquals(AutomationMessage.MODEL_FAILED, observed.value.message)
        controller.confirmModel(FakeAutomationWorkspacePort.modelForm().copy(endpoint = "http://s323.example.test/v1"))
        assertEquals(AutomationMessage.MODEL_FAILED, observed.value.message)
        controller.confirmModel(base.copy(auth = base.auth.copy(credentialReference = "")))
        assertEquals(AutomationMessage.MODEL_FAILED, observed.value.message)
        assertEquals(0, port.calls.count { it.startsWith("confirmModel") })
        assertNull(port.model)
    }

    @Test
    fun modelWindowAndAuthContractMatchesTheOnDeviceStore(): Unit = runBlocking {
        val port = FakeAutomationWorkspacePort()
        val (controller, observed) = panel(port)
        val base = FakeAutomationWorkspacePort.modelForm()
        listOf("8191", "2000001", "0").forEach { bad ->
            controller.confirmModel(base.copy(window = bad))
            assertEquals(AutomationMessage.MODEL_FAILED, observed.value.message)
        }
        controller.confirmModel(base.copy(window = "8192", inputLimit = "8192"))
        assertEquals(AutomationMessage.MODEL_SAVED, observed.value.message)
        assertEquals(8192, port.model?.window)
        controller.confirmModel(
            base.copy(
                auth = base.auth.copy(authMode = com.deepstudent.services.providers.api.AuthMode.NONE, credentialReference = ""),
                window = "2000000",
                inputLimit = "",
            ),
        )
        assertEquals(AutomationMessage.MODEL_SAVED, observed.value.message)
        assertNull(port.model?.credentialReference)
        assertEquals(0, port.calls.count { it == "confirmModel:deepseek-chat" } - 2)
        assertTrue(port.calls.count { it.startsWith("confirmModel") } == 2)
    }

    @Test
    fun modelReferenceMustMatchTheOpaqueAliasContract(): Unit = runBlocking {
        val port = FakeAutomationWorkspacePort()
        val (controller, observed) = panel(port)
        val base = FakeAutomationWorkspacePort.modelForm()
        listOf(
            "provider.chat.",
            "provider.chat.bad/name",
            "sk-live-secret",
            "provider.other.x",
            "provider.chat." + "a".repeat(65),
        ).forEach { bad ->
            controller.confirmModel(base.copy(auth = base.auth.copy(credentialReference = bad)))
            assertEquals(AutomationMessage.MODEL_FAILED, observed.value.message)
            controller.dismissMessage()
        }
        controller.confirmModel(
            base.copy(auth = base.auth.copy(authMode = com.deepstudent.services.providers.api.AuthMode.NONE)),
        )
        assertEquals(AutomationMessage.MODEL_FAILED, observed.value.message)
        assertEquals(0, port.calls.count { it.startsWith("confirmModel") })
        assertNull(port.model)
    }

    @Test
    fun modelReadIsNotSwallowedWhenTheUiIsCancelled(): Unit = runBlocking {
        val port = FakeAutomationWorkspacePort()
        val (controller, _) = panel(port)
        port.failNext = kotlinx.coroutines.CancellationException("ui cancelled")
        try {
            controller.loadModel()
            throw AssertionError("cancellation swallowed")
        } catch (_: kotlinx.coroutines.CancellationException) {
            // expected
        }
        port.failNext = kotlinx.coroutines.CancellationException("ui cancelled")
        try {
            controller.refresh()
            throw AssertionError("cancellation swallowed")
        } catch (_: kotlinx.coroutines.CancellationException) {
            // expected: refresh reads authorization and history too
        }
    }

    /** listRuns is newest-first; the visible slice must be the newest ten, not the oldest ten. */
    @Test
    fun historyShowsTheNewestTenAndKeepsTheNewestRunningRunCancellable(): Unit = runBlocking {
        val port = FakeAutomationWorkspacePort()
        port.definitions += FakeAutomationWorkspacePort.definition("def-a", 1)
        repeat(12) { index ->
            val at = FakeAutomationWorkspacePort.FIXED_NOW.minusSeconds(index * 60L)
            val status = if (index == 0) AutomationRunStatus.RUNNING else AutomationRunStatus.SUCCESS
            port.addRun("def-a", "run-${index.toString().padStart(2, '0')}", status, scheduledFor = at)
        }
        val (controller, observed) = panel(port)
        controller.refresh()
        controller.refreshRuns("def-a")
        val shown = latestRuns(observed.value.history.getValue("def-a"))
        assertEquals(10, shown.size)
        assertEquals("run-00", shown.first().id)
        assertTrue(shown.first().status.inFlight)
        assertTrue(shown.none { it.id == "run-10" || it.id == "run-11" })
        val cancelled = controller.cancelRun(shown.first())
        assertTrue(cancelled)
        assertEquals(AutomationRunStatus.CANCELLED, port.runs.getValue("run-00").status)
    }

    /** Opening an empty history must keep observing: a run written later has to appear, and closing must not cancel it. */
    @Test
    fun openingEmptyHistoryKeepsObservingSoALaterRunAppears(): Unit = runBlocking {
        val port = FakeAutomationWorkspacePort()
        port.definitions += FakeAutomationWorkspacePort.definition("def-a", 1)
        val (controller, observed) = panel(port)
        controller.refresh()
        controller.refreshRuns("def-a")
        assertTrue(observed.value.historyOpenFor.contains("def-a"))
        assertTrue(observed.value.history.getValue("def-a").isEmpty())
        port.addRun("def-a", "run-later", AutomationRunStatus.RUNNING)
        controller.pollRuns("def-a")
        assertEquals(listOf("run-later"), observed.value.history.getValue("def-a").map { it.id })
        controller.closeHistory("def-a")
        assertFalse(observed.value.historyOpenFor.contains("def-a"))
        assertTrue(port.calls.none { it.startsWith("cancel") })
        assertEquals(AutomationRunStatus.RUNNING, port.runs.getValue("run-later").status)
    }

    @Test
    fun runningHistoryIsObservableAndOnlyAnExplicitCancelStopsIt(): Unit = runBlocking {
        val port = FakeAutomationWorkspacePort()
        port.definitions += FakeAutomationWorkspacePort.definition("def-a", 1)
        port.addRun("def-a", "run-live", com.deepstudent.features.workflow.api.AutomationRunStatus.RUNNING)
        port.addRun("def-a", "run-old", com.deepstudent.features.workflow.api.AutomationRunStatus.SUCCESS)
        val (controller, observed) = panel(port)
        controller.refresh()
        controller.refreshRuns("def-a")
        assertTrue(observed.value.historyOpenFor.contains("def-a"))
        assertEquals(
            com.deepstudent.features.workflow.api.AutomationRunStatus.RUNNING,
            observed.value.history.getValue("def-a").first {
                it.id ==
                    "run-live"
            }.status,
        )
        controller.closeHistory("def-a")
        assertFalse(observed.value.historyOpenFor.contains("def-a"))
        assertTrue(port.calls.none { it.startsWith("cancel") })
        assertEquals(com.deepstudent.features.workflow.api.AutomationRunStatus.RUNNING, port.runs.getValue("run-live").status)
        val cancelled = controller.cancelRun(observed.value.history.getValue("def-a").first { it.id == "run-live" })
        assertTrue(cancelled)
        assertEquals(com.deepstudent.features.workflow.api.AutomationRunStatus.CANCELLED, port.runs.getValue("run-live").status)
        assertEquals(
            com.deepstudent.features.workflow.api.AutomationRunStatus.CANCELLED,
            observed.value.history.getValue("def-a").first {
                it.id ==
                    "run-live"
            }.status,
        )
        assertTrue(port.calls.contains("cancel:run-live"))
    }

    @Test
    fun aSecondClickWhileSavingNeverReachesThePort(): Unit = runBlocking {
        val port = FakeAutomationWorkspacePort()
        val (controller, observed) = panel(port)
        controller.refresh()
        controller.startCreate()
        controller.changeForm(
            AutomationForm(
                name = "双击防护",
                prompt = "只应提交一次",
                schedule = shape(com.deepstudent.features.workflow.api.AutomationScheduleKind.DAILY, time = "23:40"),
            ),
        )
        val held = kotlinx.coroutines.CompletableDeferred<Unit>()
        port.gate = held
        onUi(controller) { save() }
        await(controller) { observed.value.busy }
        onUi(controller) { save() }
        await(controller) { observed.value.message == AutomationMessage.BUSY }
        held.complete(Unit)
        await(controller) { !observed.value.busy }
        assertEquals(1, port.calls.count { it.startsWith("create") })
        assertEquals(1, port.definitions.size)
    }

    @Test
    fun deleteUsesTheShownVersionAndDropsHistory(): Unit = runBlocking {
        val port = FakeAutomationWorkspacePort()
        val original = FakeAutomationWorkspacePort.definition("def-a", 9)
        port.definitions += original
        val (controller, observed) = panel(port)
        controller.refresh()
        controller.delete(original)
        assertTrue(port.calls.contains("delete:def-a@9"))
        assertTrue(observed.value.definitions.isEmpty())
        assertFalse(observed.value.history.containsKey("def-a"))
    }

    @Test
    fun businessCancellationPropagatesAndLoadFailureIsReported(): Unit = runBlocking {
        val port = FakeAutomationWorkspacePort()
        val (controller, observed) = panel(port)
        port.failNext = kotlinx.coroutines.CancellationException("business cancel")
        try {
            controller.refresh()
            throw AssertionError("cancellation swallowed")
        } catch (_: kotlinx.coroutines.CancellationException) {
            // expected: the UI layer never turns business cancellation into a generic failure
        }
        port.failNext = IllegalStateException("read failed")
        controller.refresh()
        assertEquals(AutomationMessage.LOAD_FAILED, observed.value.message)
        assertTrue(observed.value.definitions.isEmpty())
    }

    /**
     * A grant for a version that no longer is live is refused by the owner. The panel may only reload and
     * show the real newer version with the error still visible: it must never re-send the newer number.
     */
    @Test
    fun authorizeAgainstAMovedVersionReloadsAndNeverResendsTheNewerNumber(): Unit = runBlocking {
        val port = FakeAutomationWorkspacePort()
        val original = FakeAutomationWorkspacePort.definition("def-a", 4, FakeAutomationWorkspacePort.agentDraft())
        port.definitions += original
        val (controller, observed) = panel(port)
        controller.refresh()
        controller.confirmModel(FakeAutomationWorkspacePort.modelForm())
        // The owner already persisted v5 before the user pressed the approval of the v4 row.
        port.bump("def-a") { it.copy(prompt = "已被别的窗口编辑") }

        controller.authorize(original)

        assertEquals(listOf("authorize:def-a@4"), port.calls.filter { it.startsWith("authorize") })
        assertTrue(
            "the newer number must never be authorized automatically",
            port.calls.none { it.startsWith("authorize:") && it.endsWith("@5") },
        )
        assertEquals(5L, observed.value.definitions.single().version)
        assertEquals(AutomationMessage.VERSION_CONFLICT, observed.value.message)
        assertFalse(port.authorized.containsKey("def-a" to 5L))
        assertEquals(AutomationAuthorization.UNAUTHORIZED, observed.value.authorization["def-a"])
    }

    /** Two open histories are polled one after another on every tick; reads never stack up. */
    @Test
    fun openHistoriesArePolledSequentiallyAndNeverOverlap(): Unit = runBlocking {
        val port = FakeAutomationWorkspacePort()
        port.definitions += FakeAutomationWorkspacePort.definition("def-a", 1)
        port.definitions += FakeAutomationWorkspacePort.definition("def-b", 1)
        var active = 0
        var peak = 0
        port.onRuns = {
            active += 1
            peak = maxOf(peak, active)
            try {
                kotlinx.coroutines.delay(30)
            } finally {
                active -= 1
            }
        }
        val (controller, observed) = panel(port)
        controller.refresh()
        controller.refreshRuns("def-a")
        controller.refreshRuns("def-b")
        port.onRuns = null
        val before = port.calls.count { it.startsWith("runs:") }
        port.onRuns = {
            active += 1
            peak = maxOf(peak, active)
            try {
                kotlinx.coroutines.delay(30)
            } finally {
                active -= 1
            }
        }
        controller.pollSequentially(listOf("def-a", "def-b"))
        assertTrue("polled both open histories", port.calls.count { it.startsWith("runs:") } >= before + 2)
        assertEquals("a slower read must not start a second concurrent read", 1, peak)
        assertTrue(observed.value.historyOpenFor.containsAll(listOf("def-a", "def-b")))
        port.onRuns = null
    }
}
