package com.deepstudent.app.scheduling.automation.ui

import androidx.compose.runtime.MutableState
import com.deepstudent.app.runtime.automation.AutomationModelAuth
import com.deepstudent.app.runtime.automation.AutomationModelDraft
import com.deepstudent.core.common.error.DstuErrorKind
import com.deepstudent.core.common.error.DstuException
import com.deepstudent.features.workflow.api.AutomationAction
import com.deepstudent.features.workflow.api.AutomationDefinition
import com.deepstudent.features.workflow.api.AutomationRun
import com.deepstudent.features.workflow.api.AutomationRunStatus
import com.deepstudent.services.providers.api.AuthMode
import com.deepstudent.services.providers.api.ProviderProtocol
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Mutex
import java.net.URI
import java.time.Instant
import java.time.ZoneId

internal const val AUTOMATION_ENDPOINT_LIMIT = 2048
internal const val AUTOMATION_MODEL_ID_MAX = 512
internal const val AUTOMATION_PROFILE_ID_MAX = 128
internal const val AUTOMATION_WINDOW_MIN = 8_192
internal const val AUTOMATION_WINDOW_MAX = 2_000_000
private const val DEFAULT_MODEL_WINDOW = 8192

/** Same opaque alias as the on-device model store; anything else is a secret or a foreign key. */
private val CREDENTIAL_REFERENCE = Regex("provider\\.chat\\.[A-Za-z0-9._-]{1,64}")

/** Addressing and credential choice of the local binding; an opaque reference only, never a key or header. */
internal data class AutomationModelAuthForm(
    val providerType: String = "",
    val protocol: ProviderProtocol = ProviderProtocol.OPENAI_CHAT_COMPLETIONS,
    val authMode: AuthMode = AuthMode.BEARER_API_KEY,
    val credentialReference: String = "",
)

/** Local model text, split so each part stays under the constructor parameter limit. */
internal data class AutomationModelForm(
    val auth: AutomationModelAuthForm = AutomationModelAuthForm(),
    val endpoint: String = "",
    val profileId: String = "",
    val modelId: String = "",
    val window: String = DEFAULT_MODEL_WINDOW.toString(),
    val inputLimit: String = "",
) {
    val providerType: String get() = auth.providerType
    val protocol: ProviderProtocol get() = auth.protocol
    val authMode: AuthMode get() = auth.authMode
    val credentialReference: String get() = auth.credentialReference

    /** Only the three auth modes the local store can satisfy without an interactive OAuth flow. */
    val selectableAuthModes: List<AuthMode> get() = listOf(AuthMode.NONE, AuthMode.BEARER_API_KEY, AuthMode.X_API_KEY)

    companion object {
        fun of(draft: AutomationModelDraft): AutomationModelForm = AutomationModelForm(
            auth = AutomationModelAuthForm(
                providerType = draft.providerType,
                protocol = ProviderProtocol.fromWire(draft.protocol) ?: ProviderProtocol.OPENAI_CHAT_COMPLETIONS,
                authMode = AuthMode.fromWire(draft.authMode) ?: AuthMode.BEARER_API_KEY,
                credentialReference = draft.credentialReference.orEmpty(),
            ),
            endpoint = draft.endpoint,
            profileId = draft.profileId,
            modelId = draft.modelId,
            window = draft.window.toString(),
            inputLimit = draft.inputLimit?.toString().orEmpty(),
        )
    }
}

internal enum class AutomationModelError { PROVIDER, ENDPOINT, PROFILE, MODEL, CREDENTIAL, WINDOW, INPUT_LIMIT }

internal class AutomationModelException(val error: AutomationModelError) : Exception(error.name)

/** Builds a confirmable local binding; no network probe and no secret text enters the draft. */
internal object AutomationModelMapper {

    fun draft(form: AutomationModelForm): AutomationModelDraft = AutomationModelDraft(
        profileId = required(form.profileId, AUTOMATION_PROFILE_ID_MAX, AutomationModelError.PROFILE),
        endpoint = endpoint(form.endpoint),
        modelId = required(form.modelId, AUTOMATION_MODEL_ID_MAX, AutomationModelError.MODEL),
        window = window(form.window),
        auth = auth(form),
        inputLimit = inputLimit(form),
    )

    private fun required(raw: String, max: Int, error: AutomationModelError): String = raw.trim().also {
        if (it.isEmpty() || it.length > max) throw AutomationModelException(error)
    }

    private fun endpoint(raw: String): String = raw.trim().also {
        if (!isHttpsEndpoint(it)) throw AutomationModelException(AutomationModelError.ENDPOINT)
    }

    /** HTTPS only, no credentials in the URL, no query or fragment, and a real path segment. */
    private fun isHttpsEndpoint(endpoint: String): Boolean {
        if (endpoint.length > AUTOMATION_ENDPOINT_LIMIT) return false
        val uri = runCatching { URI(endpoint) }.getOrNull() ?: return false
        return uri.scheme.equals("https", ignoreCase = true) &&
            !uri.host.isNullOrEmpty() &&
            uri.userInfo == null &&
            uri.rawQuery == null &&
            uri.fragment == null &&
            !uri.path.isNullOrEmpty()
    }

    private fun window(raw: String): Int = raw.trim().toIntOrNull()?.takeIf { it in AUTOMATION_WINDOW_MIN..AUTOMATION_WINDOW_MAX }
        ?: throw AutomationModelException(AutomationModelError.WINDOW)

    private fun auth(form: AutomationModelForm): AutomationModelAuth {
        val provider = form.providerType.trim()
        if (provider.isEmpty() || provider.any { it.isWhitespace() }) throw AutomationModelException(AutomationModelError.PROVIDER)
        val reference = form.credentialReference.trim().takeIf { it.isNotEmpty() }
        if (reference != null && !isOpaqueReference(reference)) throw AutomationModelException(AutomationModelError.CREDENTIAL)
        requireReferenceForMode(form.authMode, reference)
        return AutomationModelAuth(provider, form.protocol.wireName, form.authMode.wireName, reference)
    }

    /** The store contract is bidirectional: a reference exists exactly when the selected mode needs one. */
    private fun requireReferenceForMode(mode: AuthMode, reference: String?) {
        val needs = needsReference(mode)
        if (needs == (reference != null) && (needs || mode == AuthMode.NONE)) return
        throw AutomationModelException(AutomationModelError.CREDENTIAL)
    }

    /** Input limit is optional; when given it must fit the confirmed window. */
    private fun inputLimit(form: AutomationModelForm): Int? {
        if (form.inputLimit.isBlank()) return null
        val window = window(form.window)
        return form.inputLimit.trim().toIntOrNull()?.takeIf { it in 1..window }
            ?: throw AutomationModelException(AutomationModelError.INPUT_LIMIT)
    }

    private fun needsReference(mode: AuthMode) = mode == AuthMode.BEARER_API_KEY || mode == AuthMode.X_API_KEY

    /** Accepts only a provider chat alias such as `provider.chat.profile`; never an inline secret. */
    fun isOpaqueReference(reference: String): Boolean = CREDENTIAL_REFERENCE.matches(reference)
}

/** Where the current version stands locally; every change of id or version requires a fresh allowance. */
internal enum class AutomationAuthorization { UNKNOWN, LOADING, ALLOWED, UNAUTHORIZED }

internal data class AutomationSiteState(
    val definitions: List<AutomationDefinition> = emptyList(),
    val authorization: Map<String, AutomationAuthorization> = emptyMap(),
    val editing: AutomationEditing? = null,
    val history: Map<String, List<AutomationRun>> = emptyMap(),
    val historyOpenFor: Set<String> = emptySet(),
    val model: AutomationModelDraft? = null,
    val message: AutomationMessage? = null,
    val busy: Boolean = false,
) {
    val hasRunningRun: Boolean get() = definitions.any { definition ->
        history[definition.id].orEmpty().any {
            it.status == AutomationRunStatus.QUEUED || it.status == AutomationRunStatus.RUNNING ||
                it.status == AutomationRunStatus.RETRYING
        }
    }

    /** Pending approval text for one definition: exact model and version, only while unallowed. */
    fun pendingAuthorization(definition: AutomationDefinition): String? {
        if (authorization[definition.id] == AutomationAuthorization.ALLOWED) return null
        val bound = credentialsFor(definition) ?: return null
        return "Allow version ${definition.version} of “${definition.draft.name}” to run with model ${bound.modelId}"
    }

    fun credentialsFor(definition: AutomationDefinition) = model.takeIf { definition.draft.action == AutomationAction.AGENT_TURN }
}

internal enum class AutomationMessage {
    LOAD_FAILED,
    SAVE_FAILED,
    VERSION_CONFLICT,
    INVALID_FORM,
    ENABLE_FAILED,
    DISABLE_FAILED,
    DELETE_FAILED,
    RUN_FAILED,
    CANCEL_FAILED,
    MODEL_SAVED,
    MODEL_CLEARED,
    MODEL_FAILED,
    AUTHORIZE_FAILED,
    CONFIRM_PENDING,
    RUNS_FAILED,
    BUSY,
}

/**
 * UI-facing controller over the narrow port. One operation at a time, no retry with a newer version,
 * and a version change always drops the previous allowance instead of carrying it forward.
 */
internal class AutomationWorkspaceController(
    private val port: AutomationWorkspacePort,
    private val now: () -> Instant = Instant::now,
    private val zone: ZoneId = ZoneId.systemDefault(),
) {
    /** Compose publishes through this snapshot state; the section attaches it before any action. */
    var updates: MutableState<AutomationSiteState>? = null

    private var internal = AutomationSiteState()

    val state: AutomationSiteState get() = updates?.value ?: internal

    /** Called when the panel goes away: the panel stops observing, it never cancels a durable run. */
    fun detach() {
        updates = null
    }

    /**
     * One coherent read for startup and pull-to-refresh: the model first, then definitions with their
     * allowances and history, merged into whatever the state holds at completion. No second state owner
     * and no stale snapshot can overwrite a newer list.
     */
    suspend fun load() = guarded(AutomationMessage.LOAD_FAILED) {
        val model = readOr(AutomationMessage.LOAD_FAILED) { port.currentModel() }
        val definitions = port.list()
        val authorization = definitions.associate { it.id to loadAuthorization(it) }
        val history = loadHistories(definitions)
        publish(
            state.copy(
                model = model,
                definitions = definitions,
                authorization = authorization,
                history = history,
                editing = state.editing?.takeIf { edit -> edit.id == NEW_DEFINITION_ID || definitions.any { it.id == edit.id } },
            ),
        )
    }

    suspend fun refresh() = guarded(AutomationMessage.LOAD_FAILED) {
        val definitions = port.list()
        publish(
            state.copy(
                definitions = definitions,
                authorization = definitions.associate { it.id to loadAuthorization(it) },
                history = loadHistories(definitions),
            ),
        )
    }

    suspend fun loadModel() = guarded(AutomationMessage.LOAD_FAILED) {
        val model = readOr(AutomationMessage.LOAD_FAILED) { port.currentModel() }
        publish(state.copy(model = model))
    }

    suspend fun openEditor(definition: AutomationDefinition) {
        publish(state.copy(editing = AutomationEditing(definition.id, definition.version, AutomationFormMapper.formOf(definition))))
    }

    fun startCreate() {
        publish(state.copy(editing = AutomationEditing(id = NEW_DEFINITION_ID, version = 0, form = AutomationForm.draftForm())))
    }

    fun cancelEditing() {
        publish(state.copy(editing = null))
    }

    fun changeForm(form: AutomationForm) {
        val editing = state.editing ?: return
        publish(state.copy(editing = editing.copy(form = form)))
    }

    /**
     * Save sends exactly the version the user saw. A conflict reloads and asks for a fresh action;
     * it never re-renders the accepted definition into the form or retries with a newer version.
     */
    suspend fun save() {
        val editing = state.editing ?: return
        val current = state.definitions.firstOrNull { it.id == editing.id }
        val isNew = editing.id == NEW_DEFINITION_ID
        if (!isNew && current == null) {
            // The row was deleted or a concurrent refresh dropped it: editing it may never create a second definition.
            publish(state.copy(message = AutomationMessage.SAVE_FAILED))
            reloadDefinitions()
            return
        }
        val draft = try {
            AutomationFormMapper.draft(editing.form, current, now(), zone)
        } catch (_: AutomationFormException) {
            publish(state.copy(message = AutomationMessage.INVALID_FORM))
            return
        }
        val written = mutate(if (isNew) AutomationMessage.SAVE_FAILED else AutomationMessage.VERSION_CONFLICT) {
            val saved = if (current == null) port.create(draft) else port.update(current.id, editing.version, draft)
            publish(state.copy(editing = null).withSaved(saved))
        }
        if (written || !isNew) reloadDefinitions()
    }

    suspend fun setEnabled(definition: AutomationDefinition, enabled: Boolean) {
        val written = mutate(if (enabled) AutomationMessage.ENABLE_FAILED else AutomationMessage.DISABLE_FAILED) {
            publish(state.withSaved(port.setEnabled(definition.id, definition.version, enabled)))
        }
        if (written) reloadDefinitions()
    }

    suspend fun delete(definition: AutomationDefinition) {
        mutate(AutomationMessage.DELETE_FAILED) {
            port.delete(definition.id, definition.version)
            publish(
                state.copy(
                    definitions = state.definitions.filterNot { it.id == definition.id },
                    history = state.history - definition.id,
                    historyOpenFor = state.historyOpenFor - definition.id,
                ),
            )
        }
        reloadDefinitions()
    }

    /** Manual request only; the formal admission still decides whether a durable slot starts. */
    suspend fun runNow(definition: AutomationDefinition) {
        if (definition.draft.action == AutomationAction.AGENT_TURN &&
            state.authorization[definition.id] != AutomationAuthorization.ALLOWED
        ) {
            publish(state.copy(message = AutomationMessage.CONFIRM_PENDING))
            return
        }
        mutate(AutomationMessage.RUN_FAILED) { port.runNow(definition.id, definition.version) }
        reloadDefinitions()
        refreshRuns(definition.id)
    }

    suspend fun refreshRuns(id: String) = guarded(AutomationMessage.RUNS_FAILED) {
        publish(state.copy(historyOpenFor = state.historyOpenFor + id))
        val runs = port.listRuns(id)
        publish(state.copy(history = state.history + (id to runs)))
    }

    fun closeHistory(id: String) {
        publish(state.copy(historyOpenFor = state.historyOpenFor - id))
    }

    suspend fun cancelRun(run: AutomationRun): Boolean {
        var cancelled = false
        mutate(AutomationMessage.CANCEL_FAILED) { cancelled = port.cancel(run.id) }
        refreshRuns(run.automationId)
        return cancelled
    }

    /**
     * Confirms, then reads the real stored binding back. The UI never shows the typed draft as if it were
     * saved, and a changed binding drops the previous allowance: only the read-back id/version is allowed.
     */
    suspend fun confirmModel(form: AutomationModelForm) {
        val draft = try {
            AutomationModelMapper.draft(form)
        } catch (_: AutomationModelException) {
            publish(state.copy(message = AutomationMessage.MODEL_FAILED))
            return
        }
        val written = mutate(AutomationMessage.MODEL_FAILED) {
            port.confirmModel(draft)
            val stored = readModelOrNull()
            val allowed = revalidated(stored, state.authorization)
            if (stored == null) {
                publish(state.copy(message = AutomationMessage.MODEL_FAILED, model = null, authorization = allowed))
                return@mutate
            }
            publish(state.copy(model = stored, message = AutomationMessage.MODEL_SAVED, authorization = allowed))
        }
        if (!written) {
            // A failed write may still have changed the store; re-read instead of keeping the old binding.
            val stored = readModelOrNull()
            publish(
                state.copy(
                    model = stored,
                    message = state.message ?: AutomationMessage.MODEL_FAILED,
                    authorization = revalidated(stored, state.authorization),
                ),
            )
        }
    }

    /** Drops only the local binding and allowance; the provider credential record is untouched. */
    suspend fun clearModel() {
        mutate(AutomationMessage.MODEL_FAILED) {
            port.clearModel()
            val stored = readModelOrNull()
            if (stored != null) {
                publish(
                    state.copy(
                        model = stored,
                        message = AutomationMessage.MODEL_FAILED,
                        authorization = revalidated(stored, state.authorization),
                    ),
                )
                return@mutate
            }
            publish(state.copy(model = null, message = AutomationMessage.MODEL_CLEARED, authorization = emptyMap()))
        }
    }

    /** Reads the binding back; a failed read must not be presented as a confirmed binding. */
    private suspend fun readModelOrNull(): AutomationModelDraft? = readOr(null) { port.currentModel() }

    /** Re-reads every visible agent allowance against its exact id/version; a missing binding allows nothing. */
    private suspend fun revalidated(
        model: AutomationModelDraft?,
        previous: Map<String, AutomationAuthorization>,
    ): Map<String, AutomationAuthorization> {
        if (model == null) return state.definitions.associate { it.id to AutomationAuthorization.UNAUTHORIZED }
        return state.definitions.associate { definition ->
            if (definition.draft.action != AutomationAction.AGENT_TURN) {
                definition.id to (previous[definition.id] ?: AutomationAuthorization.UNAUTHORIZED)
            } else {
                definition.id to loadAuthorization(definition)
            }
        }
    }

    /**
     * Only an explicit user action for the exact version; success is re-read from the port. A version that
     * moved under the panel is never retried with the newer number: the list is reloaded, the old grant is
     * not reused, and the conflict stays visible.
     */
    suspend fun authorize(definition: AutomationDefinition) {
        val written = mutate(AutomationMessage.AUTHORIZE_FAILED) {
            port.authorize(definition.id, definition.version)
            val allowed = port.isAuthorized(definition.id, definition.version)
            publish(state.copy(authorization = state.authorization + (definition.id to allow(allowed))))
        }
        if (!written && state.message == AutomationMessage.VERSION_CONFLICT) reloadDefinitions()
    }

    fun dismissMessage() {
        publish(state.copy(message = null))
    }

    /** Re-reads versions and allowances without keeping an edit the user no longer owns. */
    private suspend fun reloadDefinitions() = guarded(AutomationMessage.LOAD_FAILED) {
        val definitions = port.list()
        publish(
            state.copy(
                definitions = definitions,
                authorization = definitions.associate { it.id to loadAuthorization(it) },
                editing = state.editing?.takeIf { edit -> definitions.any { it.id == edit.id } },
            ),
        )
    }

    private suspend fun loadAuthorization(definition: AutomationDefinition): AutomationAuthorization =
        allow(readOr(AutomationMessage.LOAD_FAILED) { port.isAuthorized(definition.id, definition.version) } ?: false)

    private fun allow(allowed: Boolean) = if (allowed) AutomationAuthorization.ALLOWED else AutomationAuthorization.UNAUTHORIZED

    private suspend fun loadHistories(definitions: List<AutomationDefinition>): Map<String, List<AutomationRun>> =
        definitions.mapNotNull { definition ->
            readOr(AutomationMessage.LOAD_FAILED) { port.listRuns(definition.id) }?.let { definition.id to it }
        }.toMap()

    /**
     * One action at a time. A click that overlaps a running action is reported and dropped: the lock is
     * attempted, never queued, so a stale request can not land after a newer list refresh. The port owns
     * its own I/O thread; the UI keeps no dispatcher hop here.
     */
    private suspend fun mutate(failed: AutomationMessage, action: suspend () -> Unit): Boolean {
        if (!actionLock.tryLock()) {
            publish(state.copy(message = AutomationMessage.BUSY))
            return false
        }
        publish(state.copy(busy = true, message = null))
        return try {
            action()
            true
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            publish(state.copy(message = classify(failure) ?: failed))
            false
        } finally {
            actionLock.unlock()
            publish(state.copy(busy = false))
        }
    }

    private suspend fun guarded(failed: AutomationMessage, action: suspend () -> Unit) = try {
        action()
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (failure: Exception) {
        publish(state.copy(message = classify(failure) ?: failed))
    }

    private fun classify(failure: Exception): AutomationMessage? = when ((failure as? DstuException)?.error?.kind) {
        DstuErrorKind.CONFLICT -> AutomationMessage.VERSION_CONFLICT
        DstuErrorKind.NOT_FOUND -> AutomationMessage.SAVE_FAILED
        DstuErrorKind.VALIDATION -> AutomationMessage.INVALID_FORM
        DstuErrorKind.UNAUTHORIZED -> AutomationMessage.CONFIRM_PENDING
        else -> null
    }

    private fun AutomationSiteState.withSaved(saved: AutomationDefinition): AutomationSiteState {
        val definitions = if (definitions.any { it.id == saved.id }) {
            definitions.map { if (it.id == saved.id) saved else it }
        } else {
            definitions + saved
        }
        val authorization = if (authorization[saved.id] == null && saved.draft.action != AutomationAction.AGENT_TURN) {
            authorization
        } else {
            authorization + (saved.id to AutomationAuthorization.LOADING)
        }
        return copy(definitions = definitions, authorization = authorization)
    }

    private val actionLock = Mutex()

    /**
     * Polls an open, in-flight history without reporting errors; closing the panel stops polling. The
     * section calls this for each open history, one after another, so a slow read delays the next tick
     * instead of stacking a second query on top of it.
     */
    suspend fun pollRuns(id: String) {
        val runs = readOr(null) { port.listRuns(id) } ?: return
        publish(state.copy(history = state.history + (id to runs)))
    }

    /** One sequential pass over the open histories; the Compose effect loops over exactly this. */
    suspend fun pollSequentially(ids: List<String>) {
        for (id in ids) pollRuns(id)
    }

    /**
     * Reads through the port without swallowing cancellation. A failed read returns null and, when a
     * message is supplied, is reported; cancellation always propagates to the caller.
     */
    private suspend fun <T> readOr(failed: AutomationMessage?, read: suspend () -> T): T? = try {
        read()
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: Exception) {
        failed?.let { publish(state.copy(message = it)) }
        null
    }

    private fun publish(value: AutomationSiteState) {
        internal = value
        updates?.value = value
    }

    companion object {
        const val NEW_DEFINITION_ID: String = ""
    }
}
